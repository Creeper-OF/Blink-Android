package com.creeperof.blink

import com.creeperof.blink.data.CredentialVault
import com.creeperof.blink.data.RemoteZipArchiveBrowser
import com.creeperof.blink.data.SavedPeerStore
import com.creeperof.blink.data.ThumbnailScrollCoordinator
import com.creeperof.blink.protocol.BlinkNfsClient
import com.creeperof.blink.protocol.BlinkSftpClient
import com.creeperof.blink.protocol.BlinkSmbClient
import com.creeperof.blink.protocol.BlinkWebDavClient
import com.creeperof.blink.protocol.DownloadResumeTracker
import com.creeperof.blink.protocol.LanPeer
import com.creeperof.blink.protocol.PeerCredentials
import com.creeperof.blink.protocol.RemoteProtocol
import com.creeperof.blink.protocol.RemoteStreamProxyServer
import com.creeperof.blink.protocol.SftpHostFingerprintRegistry
import com.creeperof.blink.protocol.SftpSessionLane
import com.creeperof.blink.protocol.SmbNfsShareDiscovery
import com.creeperof.blink.ui.viewer.BlinkVideoPlayerEngine
import com.creeperof.blink.ui.viewer.VideoPlaybackCoordinator
import com.jcraft.jsch.JSch
import com.jcraft.jsch.KeyPair
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStreamReader
import java.net.Socket
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class V097StreamingZipResumeAndAuthTest {

    @After
    fun tearDown() {
        while (VideoPlaybackCoordinator.isPlaybackActive) {
            VideoPlaybackCoordinator.onPlayerClosed()
        }
        RemoteStreamProxyServer.abortActiveThumbnailStreams()
        RemoteStreamProxyServer.clearHotCacheForTest()
        RemoteZipArchiveBrowser.clearCacheForTest()
    }

    @Test
    fun `fast-start player thresholds and scroll quiet window match v0_9_7 targets`() {
        assertEquals(300, BlinkVideoPlayerEngine.FAST_START_BUFFER_FOR_PLAYBACK_MS)
        assertEquals(1_200, BlinkVideoPlayerEngine.FAST_REBUFFER_FOR_PLAYBACK_MS)
        assertEquals(55L, ThumbnailScrollCoordinator.FLING_QUIET_WINDOW_MS)
    }

    @Test
    fun `RemoteStreamProxyServer reuses HTTP Keep-Alive socket and populates head-tail hot RAM cache`() {
        val fakeVideo = ByteArray(1_200_000) { idx -> ((idx * 31 + 7) and 0xFF).toByte() }
        val streamUrl = RemoteStreamProxyServer.registerLocalBytesForTest("movie_4k.mp4", fakeVideo)
        val uri = URI.create(streamUrl)

        Socket(uri.host, uri.port).use { sock ->
            sock.soTimeout = 5_000
            val out = sock.getOutputStream()
            val reader = sock.getInputStream()

            // Request 1: Head ftyp probe (0..4095) over persistent Keep-Alive connection
            val req1 = "GET ${uri.rawPath} HTTP/1.1\r\nHost: 127.0.0.1\r\nRange: bytes=0-4095\r\nConnection: keep-alive\r\n\r\n"
            out.write(req1.toByteArray(Charsets.US_ASCII))
            out.flush()
            val (headers1, body1) = readSingleHttpResponse(reader, 4096)
            assertTrue(headers1.contains("206 Partial Content"))
            assertTrue(headers1.lowercase().contains("connection: keep-alive"))
            assertArrayEquals(fakeVideo.copyOfRange(0, 4096), body1)

            // Request 2 on THE EXACT SAME TCP SOCKET: Tail moov probe (last 16 KB)
            val tailStart = fakeVideo.size - 16384
            val tailEnd = fakeVideo.size - 1
            val req2 = "GET ${uri.rawPath} HTTP/1.1\r\nHost: 127.0.0.1\r\nRange: bytes=$tailStart-$tailEnd\r\nConnection: close\r\n\r\n"
            out.write(req2.toByteArray(Charsets.US_ASCII))
            out.flush()
            val (headers2, body2) = readSingleHttpResponse(reader, 16384)
            assertTrue(headers2.contains("206 Partial Content"))
            assertArrayEquals(fakeVideo.copyOfRange(tailStart, fakeVideo.size), body2)
        }

        val hot = RemoteStreamProxyServer.peekHotSliceForUrl(streamUrl)
        assertNotNull("Head/Tail hot slice must be cached in RAM after thumbnail/probe access", hot)
        assertEquals(RemoteStreamProxyServer.HEAD_HOT_BYTES, hot!!.headBytes?.size)
        assertEquals(RemoteStreamProxyServer.TAIL_HOT_BYTES, hot.tailBytes?.size)
    }

    @Test
    fun `VideoPlaybackCoordinator preempts thumbnail proxy streams immediately while playback is active`() {
        val sample = ByteArray(65536) { (it and 0xFF).toByte() }
        val thumbUrl = RemoteStreamProxyServer.registerLocalBytesForTest("clip.mp4", sample, forThumbnail = true)
        val playUrl = RemoteStreamProxyServer.registerLocalBytesForTest("clip.mp4", sample, forThumbnail = false)

        VideoPlaybackCoordinator.onPlayerOpened(null)
        assertTrue(VideoPlaybackCoordinator.isPlaybackActive)

        val client = OkHttpClient()
        // Thumbnail stream must be rejected in 0ms with HTTP 503 while playback is active
        client.newCall(Request.Builder().url(thumbUrl).header("Range", "bytes=0-1023").build()).execute().use { resp ->
            assertEquals(503, resp.code)
        }
        // Actual playback stream must succeed with HTTP 206 at full priority!
        client.newCall(Request.Builder().url(playUrl).header("Range", "bytes=0-1023").build()).execute().use { resp ->
            assertEquals(206, resp.code)
            assertEquals(1024, resp.body?.bytes()?.size)
        }
    }

    @Test
    fun `SFTP dual-session lanes, JSch RSA private key identity loading, and TOFU SHA256 fingerprint work`() {
        val peer = LanPeer(deviceName = "VPS", ip = "10.0.0.8", port = 22, protocol = RemoteProtocol.SFTP)

        // Generate a real RSA private key via JSch in memory (never hardcoded secrets)
        val jsch = JSch()
        val kp = KeyPair.genKeyPair(jsch, KeyPair.RSA, 1024)
        val pemBaos = ByteArrayOutputStream()
        kp.writePrivateKey(pemBaos)
        kp.dispose()
        val pemWithCrLf = pemBaos.toString("UTF-8").replace("\n", "\r\n")

        val credsKeyA = PeerCredentials(username = "ubuntu", privateKeyPem = pemWithCrLf)
        val credsKeyB = PeerCredentials(username = "ubuntu", privateKeyPem = pemWithCrLf, privateKeyPassphrase = "pass")

        val controlKey = BlinkSftpClient.poolKeyFor(peer, credsKeyA, SftpSessionLane.CONTROL)
        val streamKey = BlinkSftpClient.poolKeyFor(peer, credsKeyA, SftpSessionLane.STREAMING)
        assertNotEquals("CONTROL and STREAMING SFTP sessions must be physically isolated", controlKey, streamKey)
        assertNotEquals(controlKey, BlinkSftpClient.poolKeyFor(peer, credsKeyB, SftpSessionLane.CONTROL))

        // Verify normalized PEM bytes load cleanly into JSch identity repository
        val normalized = BlinkSftpClient.normalizePemBytes(pemWithCrLf)
        val verifyJsch = JSch()
        verifyJsch.addIdentity("blink-key", normalized, null, null)
        assertTrue(verifyJsch.identityNames.contains("blink-key"))

        val fakeHostKey = ByteArray(64) { (it * 3).toByte() }
        SftpHostFingerprintRegistry.check("10.0.0.8", fakeHostKey)
        val fp = SftpHostFingerprintRegistry.getFingerprintFor("10.0.0.8")
        assertNotNull(fp)
        assertTrue(fp!!.startsWith("SHA256:"))
    }

    @Test
    fun `RemoteZipArchiveBrowser lists 6MB remote ZIP reading under 2 percent tail bytes and extracts single file on demand`() = runBlocking {
        val gbk = runCatching { Charset.forName("GBK") }.getOrDefault(Charsets.UTF_8)
        val bigFiller = ByteArray(4 * 1024 * 1024) { (it % 251).toByte() } // 4 MB untouched front entry
        val targetMultiChunk = ByteArray(900_000) { ((it * 17 + 5) and 0xFF).toByte() } // 900 KB (> 3 x 256KB chunks)
        val cjkNote = "远端压缩包尾部索引秒开测试 OK！".toByteArray(Charsets.UTF_8)

        val zipBytes = ByteArrayOutputStream(5 * 1024 * 1024).also { baos ->
            ZipOutputStream(baos, gbk).use { zos ->
                zos.putNextEntry(ZipEntry("front_giant.bin"))
                zos.write(bigFiller)
                zos.closeEntry()

                zos.putNextEntry(ZipEntry("资料夹/说明文档.txt"))
                zos.write(cjkNote)
                zos.closeEntry()

                zos.putNextEntry(ZipEntry("资料夹/sub/payload.dat"))
                zos.write(targetMultiChunk)
                zos.closeEntry()
            }
        }.toByteArray()

        val bytesReadFromNetwork = AtomicLong(0L)
        val trackedReader = RemoteZipArchiveBrowser.ByteRangeReader { offset, maxBytes ->
            val safeStart = offset.toInt().coerceIn(0, zipBytes.size)
            val safeEnd = (safeStart + maxBytes).coerceIn(safeStart, zipBytes.size)
            val len = safeEnd - safeStart
            bytesReadFromNetwork.addAndGet(len.toLong())
            zipBytes.copyOfRange(safeStart, safeEnd)
        }

        val index = RemoteZipArchiveBrowser.loadOrParseIndex(
            cacheKey = "test_remote_zip_6mb",
            totalArchiveBytes = zipBytes.size.toLong(),
            reader = trackedReader
        )
        // Listing the root & nested directory must have read ONLY the tail 64 KB probe (<= 66 KB out of > 4 MB)!
        assertTrue(
            "Expected tail-only read (< 70 KB), got ${bytesReadFromNetwork.get()} bytes",
            bytesReadFromNetwork.get() < 70_000L
        )

        val rootItems = RemoteZipArchiveBrowser.listDirectoryFromIndex(index, "")
        assertEquals(listOf("资料夹", "front_giant.bin"), rootItems.map { it.name })
        assertTrue(rootItems.first().isDirectory)

        val innerItems = RemoteZipArchiveBrowser.listDirectoryFromIndex(index, "资料夹")
        assertEquals(listOf("sub", "说明文档.txt"), innerItems.map { it.name })

        val tempDir = Files.createTempDirectory("blink_rzip_test").toFile()
        try {
            bytesReadFromNetwork.set(0L)
            val outDir = File(tempDir, "extracted")
            val count = RemoteZipArchiveBrowser.extractSelectedFromIndex(
                index = index,
                entryPaths = setOf("资料夹"),
                reader = trackedReader,
                destDir = outDir
            )
            assertEquals(2, count)
            assertArrayEquals(cjkNote, File(outDir, "资料夹/说明文档.txt").readBytes())
            assertArrayEquals(targetMultiChunk, File(outDir, "资料夹/sub/payload.dat").readBytes())
            // Must NOT have downloaded the 4 MB `front_giant.bin`!
            assertTrue(
                "Selective extraction read ${bytesReadFromNetwork.get()} bytes, expected << 4 MB",
                bytesReadFromNetwork.get() < 1_200_000L
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `BlinkWebDavClient resumes interrupted download from blinktmp via HTTP 206 Range and invalidates on size change`() = runBlocking {
        val fullPayload = ByteArray(600_000) { ((it * 13 + 9) and 0xFF).toByte() }
        val splitPoint = 250_000
        var rangeHeaderReceived: String? = null

        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range")
                rangeHeaderReceived = range
                return if (range != null && range.startsWith("bytes=$splitPoint-")) {
                    val slice = fullPayload.copyOfRange(splitPoint, fullPayload.size)
                    MockResponse()
                        .setResponseCode(206)
                        .setHeader("Content-Range", "bytes $splitPoint-${fullPayload.size - 1}/${fullPayload.size}")
                        .setHeader("Content-Length", slice.size)
                        .setBody(Buffer().write(slice))
                } else {
                    MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Length", fullPayload.size)
                        .setBody(Buffer().write(fullPayload))
                }
            }
        }
        server.start()

        val tempDir = Files.createTempDirectory("blink_resume_test").toFile()
        try {
            val destFile = File(tempDir, "ubuntu.iso")
            val resumeFiles = DownloadResumeTracker.filesFor(destFile)
            // Simulate first interrupted transfer that saved 250 KB into `.ubuntu.iso.blinktmp`
            resumeFiles.tempFile.writeBytes(fullPayload.copyOfRange(0, splitPoint))
            DownloadResumeTracker.writeMeta(resumeFiles.metaFile, fullPayload.size.toLong(), 1700000000000L)

            val peer = LanPeer(
                deviceName = "NAS",
                ip = server.hostName,
                port = server.port,
                protocol = RemoteProtocol.WEBDAV,
                basePath = "/dav"
            )
            val progressSnapshots = ArrayList<Long>()
            BlinkWebDavClient().downloadFile(peer, "/ubuntu.iso", destFile, null) { copied, _ ->
                progressSnapshots += copied
            }

            assertEquals("bytes=$splitPoint-", rangeHeaderReceived)
            assertTrue(destFile.isFile)
            assertFalse(resumeFiles.tempFile.exists())
            assertFalse(resumeFiles.metaFile.exists())
            assertArrayEquals(fullPayload, destFile.readBytes())
            assertTrue("First progress tick should start >= $splitPoint", progressSnapshots.first() >= splitPoint.toLong())

            // Verify stale `.blinktmp` is discarded automatically if remote total size changes
            val dest2 = File(tempDir, "changed.bin")
            val rf2 = DownloadResumeTracker.filesFor(dest2)
            rf2.tempFile.writeBytes(ByteArray(1024) { 0x7F })
            DownloadResumeTracker.writeMeta(rf2.metaFile, 4096L, 1000L)
            val offsetAfterRemoteResize = DownloadResumeTracker.prepareResumeOffset(rf2, remoteTotalBytes = 8192L, remoteMtimeMs = 2000L)
            assertEquals(0L, offsetAfterRemoteResize)
            assertFalse(rf2.tempFile.exists())
        } finally {
            server.shutdown()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `SMB srvsvc NetrShareEnum NDR parser and zero-path virtual share routing handle CJK and filter admin shares`() {
        val bindPdu = SmbNfsShareDiscovery.buildSrvsvcBindPdu(callId = 7)
        assertEquals(72, bindPdu.size)
        assertEquals(11, bindPdu[2].toInt() and 0xFF)

        // Build realistic DCE/RPC NetrShareEnum Level 1 NDR response stub with 4 shares:
        // "Movies", "影视库", "IPC$" (STYPE_IPC), "ADMIN$" (STYPE_DISKTREE | STYPE_SPECIAL)
        val entries = listOf(
            Triple("Movies", 0, "4K Films"),
            Triple("影视库", 0, "NAS Media"),
            Triple("IPC$", 3 or -0x80000000, "Remote IPC"),
            Triple("ADMIN$", 0 or -0x80000000, "Remote Admin")
        )
        val stubBuf = ByteBuffer.allocate(1024).order(ByteOrder.LITTLE_ENDIAN)
        stubBuf.putInt(1) // Level = 1
        stubBuf.putInt(1) // Switch = 1
        stubBuf.putInt(0x00020000) // CtrPtr
        stubBuf.putInt(entries.size) // EntriesRead
        stubBuf.putInt(0x00020004) // BufferPtr
        stubBuf.putInt(entries.size) // Conformant array max_count

        var refId = 0x00020008
        for ((_, type, _) in entries) {
            stubBuf.putInt(refId).also { refId += 4 } // namePtr
            stubBuf.putInt(type)
            stubBuf.putInt(refId).also { refId += 4 } // remarkPtr
        }
        fun writeNdrStr(s: String) {
            while (stubBuf.position() % 4 != 0) stubBuf.put(0)
            val chars = s.length + 1
            stubBuf.putInt(chars)
            stubBuf.putInt(0)
            stubBuf.putInt(chars)
            for (c in s) stubBuf.putShort(c.code.toShort())
            stubBuf.putShort(0)
        }
        for ((name, _, remark) in entries) {
            writeNdrStr(name)
            writeNdrStr(remark)
        }
        while (stubBuf.position() % 4 != 0) stubBuf.put(0)
        stubBuf.putInt(entries.size) // TotalEntries
        stubBuf.putInt(0) // ResumeHandle NULL
        stubBuf.putInt(0) // NERR_Success

        val stubBytes = stubBuf.array().copyOf(stubBuf.position())
        val parsedShares = SmbNfsShareDiscovery.parseNetrShareEnumStub(stubBytes)
        assertEquals(listOf("Movies", "影视库"), parsedShares)

        val zeroPathSmb = LanPeer(deviceName = "fnOS", ip = "192.168.1.20", port = 445, protocol = RemoteProtocol.SMB, basePath = "")
        assertTrue(zeroPathSmb.isVirtualShareRoot("/"))
        assertFalse(zeroPathSmb.isVirtualShareRoot("/影视库"))
        val (effPeer, subPath, prefix) = BlinkSmbClient.resolveEffectiveShare(zeroPathSmb, "/影视库/番剧/01.mkv")
        assertEquals("影视库", effPeer.basePath)
        assertEquals("/番剧/01.mkv", subPath)
        assertEquals("/影视库", prefix)
    }

    @Test
    fun `NFS MOUNTPROC3_EXPORT XDR parser and longest-prefix virtual export routing work`() {
        val xid = 0x55AA1234
        val xdr = ByteBuffer.allocate(512).order(ByteOrder.BIG_ENDIAN)
        xdr.putInt(xid)
        xdr.putInt(1) // REPLY
        xdr.putInt(0) // MSG_ACCEPTED
        xdr.putInt(0) // AUTH_NONE flavor
        xdr.putInt(0) // AUTH_NONE len
        xdr.putInt(0) // SUCCESS

        fun putXdrStr(s: String) {
            val raw = s.toByteArray(Charsets.UTF_8)
            xdr.putInt(raw.size)
            xdr.put(raw)
            val pad = (4 - (raw.size and 3)) and 3
            repeat(pad) { xdr.put(0) }
        }

        // Export 1: /volume1/video (with 1 group "192.168.1.0/24")
        xdr.putInt(1)
        putXdrStr("/volume1/video")
        xdr.putInt(1)
        putXdrStr("192.168.1.0/24")
        xdr.putInt(0) // end groups

        // Export 2: /volume1/video/4k (nested export, 0 groups)
        xdr.putInt(1)
        putXdrStr("/volume1/video/4k/")
        xdr.putInt(0)

        xdr.putInt(0) // end exports

        val replyBytes = xdr.array().copyOf(xdr.position())
        val exports = SmbNfsShareDiscovery.parseMountExportReply(replyBytes, xid)
        assertEquals(listOf("/volume1/video", "/volume1/video/4k"), exports)

        val zeroPathNfs = LanPeer(deviceName = "Synology", ip = "192.168.1.30", port = 2049, protocol = RemoteProtocol.NFS, basePath = "")
        val (effPeer, subPath, prefix) = BlinkNfsClient.resolveEffectiveExport(
            peer = zeroPathNfs,
            remotePath = "/volume1/video/4k/demo.mp4",
            knownExports = exports
        )
        assertEquals("/volume1/video/4k", effPeer.basePath)
        assertEquals("/demo.mp4", subPath)
        assertEquals("/volume1/video/4k", prefix)
    }

    @Test
    fun `CredentialVault encrypts SSH private keys with AES-256-GCM and rejects tampered ciphertext`() {
        val original = PeerCredentials(
            username = "deploy",
            password = "fallbackSecret!9",
            privateKeyPem = "-----BEGIN OPENSSH PRIVATE KEY-----\nb3BlbnNzaC1rZXktdjEAAAAABG5vbmU=\n-----END OPENSSH PRIVATE KEY-----",
            privateKeyPassphrase = "keyPassphrase#2026"
        )
        val plainJson = SavedPeerStore.serializeCredentialsJson(original)
        val enc1 = CredentialVault.encrypt(plainJson)
        val enc2 = CredentialVault.encrypt(plainJson)

        assertTrue(CredentialVault.isEncryptedPayload(enc1))
        assertNotEquals("Randomized GCM IV must produce distinct ciphertexts", enc1, enc2)
        assertFalse("Ciphertext must not leak plaintext key material", enc1.contains("OPENSSH"))

        val decryptedJson = CredentialVault.decrypt(enc1)
        assertEquals(plainJson, decryptedJson)
        assertEquals(original, SavedPeerStore.parseCredentialsJson(decryptedJson!!))

        // Flip last character of Base64 GCM auth tag -> must fail authentication and return null
        val flippedChar = if (enc1.last() == 'A') 'B' else 'A'
        val tampered = enc1.dropLast(1) + flippedChar
        assertNull("AES-GCM authentication tag must reject tampered payload", CredentialVault.decrypt(tampered))
    }

    private fun readSingleHttpResponse(input: java.io.InputStream, expectedBodyLen: Int): Pair<String, ByteArray> {
        val headerSb = StringBuilder()
        var state = 0
        while (true) {
            val b = input.read()
            if (b < 0) break
            headerSb.append(b.toChar())
            state = when {
                state == 0 && b == '\r'.code -> 1
                state == 1 && b == '\n'.code -> 2
                state == 2 && b == '\r'.code -> 3
                state == 3 && b == '\n'.code -> 4
                b == '\r'.code -> 1
                else -> 0
            }
            if (state == 4) break
        }
        val body = ByteArray(expectedBodyLen)
        var got = 0
        while (got < expectedBodyLen) {
            val r = input.read(body, got, expectedBodyLen - got)
            if (r <= 0) break
            got += r
        }
        assertEquals(expectedBodyLen, got)
        return headerSb.toString() to body
    }
}
