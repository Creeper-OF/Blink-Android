package com.creeperof.blink

import com.creeperof.blink.data.SavedPeerStore
import com.creeperof.blink.protocol.ClipboardStormGuard
import com.creeperof.blink.protocol.ClipboardSyncProtocol
import com.creeperof.blink.protocol.LanInterfaceInfo
import java.net.Inet4Address
import java.net.Socket
import com.creeperof.blink.data.ConflictPolicy
import com.creeperof.blink.data.LocalFileRepository
import com.creeperof.blink.data.RemoteSavedRegistry
import com.creeperof.blink.data.SavedRemoteRecord
import com.creeperof.blink.data.ZipArchiveBrowser
import com.creeperof.blink.protocol.BlinkLocalWebDavServer
import com.creeperof.blink.protocol.BlinkWebDavClient
import com.creeperof.blink.protocol.LanDiscoveryClient
import com.creeperof.blink.protocol.LanNetworkUtils
import com.creeperof.blink.protocol.PhoneShareConfig
import com.creeperof.blink.protocol.LanPeer
import com.creeperof.blink.protocol.RemoteProtocol
import com.creeperof.blink.protocol.RemoteStreamProxyServer
import com.creeperof.blink.protocol.WebDavEntry
import com.creeperof.blink.ui.components.BatchRenameMode
import com.creeperof.blink.ui.components.BatchRenamePlanner
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URL
import java.nio.charset.Charset
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread

/**
 * VM-executable loopback integration tests covering:
 * 1. Real HTTP/1.1 206 Partial Content Range streaming via RemoteStreamProxyServer.
 * 2. Real TCP loopback WebDAV PROPFIND / MOVE / COPY requests via BlinkWebDavClient.
 * 3. Windows GBK-encoded CJK ZIP browsing & extraction via ZipArchiveBrowser & LocalFileRepository.
 * 4. Local file creation and conflict policies (AUTO_RENAME, OVERWRITE, SKIP).
 */
class BlinkIntegrationTest {

    @Test
    fun remoteStreamProxyServesFullAnd206RangeAnd416() {
        val payload = ByteArray(1024) { i -> (i % 251).toByte() }
        val url = RemoteStreamProxyServer.registerLocalBytesForTest("测试视频.mp4", payload)

        // 1. Full GET -> 200 OK
        val fullConn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 5000
            readTimeout = 5000
        }
        assertEquals(200, fullConn.responseCode)
        val fullBody = fullConn.inputStream.use { it.readBytes() }
        assertArrayEquals(payload, fullBody)
        fullConn.disconnect()

        // 2. Partial Range GET -> 206 Partial Content
        val rangeConn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            setRequestProperty("Range", "bytes=100-299")
            connectTimeout = 5000
            readTimeout = 5000
        }
        assertEquals(206, rangeConn.responseCode)
        assertEquals("bytes 100-299/1024", rangeConn.getHeaderField("Content-Range"))
        val slice = rangeConn.inputStream.use { it.readBytes() }
        assertArrayEquals(payload.copyOfRange(100, 300), slice)
        rangeConn.disconnect()

        // 3. Out-of-bounds Range -> 416
        val badRangeConn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            setRequestProperty("Range", "bytes=2048-4096")
            connectTimeout = 5000
            readTimeout = 5000
        }
        assertEquals(416, badRangeConn.responseCode)
        badRangeConn.disconnect()
    }

    @Test
    fun webDavClientMoveAndCopyOverLoopback() = runBlocking {
        val receivedMethods = mutableListOf<String>()
        val receivedDestinations = mutableListOf<String>()

        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { ss ->
            val port = ss.localPort
            val serverThread = thread(start = true) {
                repeat(2) {
                    val sock = ss.accept()
                    sock.use { s ->
                        val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
                        val reqLine = reader.readLine().orEmpty()
                        receivedMethods += reqLine.substringBefore(' ')
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            if (line.startsWith("Destination:", ignoreCase = true)) {
                                receivedDestinations += line.substringAfter(':').trim()
                            }
                        }
                        val resp = "HTTP/1.1 201 Created\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                        s.getOutputStream().write(resp.toByteArray(Charsets.US_ASCII))
                        s.getOutputStream().flush()
                    }
                }
            }

            val peer = LanPeer(
                deviceName = "TestDAV",
                ip = "127.0.0.1",
                port = port,
                protocol = RemoteProtocol.WEBDAV
            )
            val client = BlinkWebDavClient()
            val movedPath = client.moveEntry(peer, "/docs/报告.txt", "/archive", "报告.txt", isDirectory = false)
            assertEquals("/archive/报告.txt", movedPath)

            val copiedPath = client.copyEntry(peer, "/archive/报告.txt", "/backup", "副本.txt", isDirectory = false)
            assertEquals("/backup/副本.txt", copiedPath)

            serverThread.join(5000)
        }

        assertEquals(listOf("MOVE", "COPY"), receivedMethods)
        assertEquals(2, receivedDestinations.size)
        assertTrue(receivedDestinations[0].contains("/dav/archive/"))
        assertTrue(receivedDestinations[1].contains("/dav/backup/"))
    }

    @Test
    fun gbkZipArchiveBrowsingAndExtraction() = runBlocking {
        val tempRoot = Files.createTempDirectory("blink_gbk_zip_test").toFile()
        try {
            val zipFile = File(tempRoot, "windows_gbk.zip")
            val gbk = Charset.forName("GBK")
            ZipOutputStream(FileOutputStream(zipFile), gbk).use { zos ->
                zos.putNextEntry(ZipEntry("中文目录/测试文档.txt"))
                zos.write("你好 Blink Android".toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }

            val rootEntries = ZipArchiveBrowser.listZipDirectory(zipFile, "")
            assertEquals(1, rootEntries.size)
            assertEquals("中文目录", rootEntries[0].name)
            assertTrue(rootEntries[0].isDirectory)

            val innerEntries = ZipArchiveBrowser.listZipDirectory(zipFile, "中文目录")
            assertEquals(1, innerEntries.size)
            assertEquals("测试文档.txt", innerEntries[0].name)

            val outDir = File(tempRoot, "unzipped")
            val repo = LocalFileRepository()
            repo.unzipFile(zipFile, outDir)
            val extracted = File(outDir, "中文目录/测试文档.txt")
            assertTrue(extracted.exists())
            assertEquals("你好 Blink Android", extracted.readText(Charsets.UTF_8))
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun localCreateFileAndConflictPolicies() = runBlocking {
        val tempRoot = Files.createTempDirectory("blink_conflict_test").toFile()
        try {
            val srcDir = File(tempRoot, "src").apply { mkdirs() }
            val dstDir = File(tempRoot, "dst").apply { mkdirs() }
            val repo = LocalFileRepository()

            val created = repo.createFile(srcDir, "hello.txt")
            assertTrue(created.exists() && created.isFile)
            created.writeText("NEW")

            val existing = File(dstDir, "hello.txt").apply { writeText("OLD") }

            // 1. SKIP preserves OLD
            repo.copyFiles(listOf(created), dstDir, ConflictPolicy.SKIP)
            assertEquals("OLD", existing.readText())

            // 2. AUTO_RENAME creates hello (1).txt while keeping OLD
            repo.copyFiles(listOf(created), dstDir, ConflictPolicy.AUTO_RENAME)
            assertEquals("OLD", existing.readText())
            val renamed = File(dstDir, "hello (1).txt")
            assertTrue(renamed.exists())
            assertEquals("NEW", renamed.readText())

            // 3. OVERWRITE replaces OLD with NEW
            repo.copyFiles(listOf(created), dstDir, ConflictPolicy.OVERWRITE)
            assertEquals("NEW", existing.readText())
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun remoteBatchRenamePlannerWorks() {
        val entries = listOf(
            WebDavEntry(name = "clipA.mp4", remotePath = "/v/clipA.mp4", isDirectory = false, sizeBytes = 100L),
            WebDavEntry(name = "clipB.mp4", remotePath = "/v/clipB.mp4", isDirectory = false, sizeBytes = 200L)
        )
        val seq = BatchRenamePlanner.planRemote(entries, BatchRenameMode.SEQUENCE, "Trip", "")
        assertEquals("Trip_001.mp4", seq[0].newName)
        assertEquals("Trip_002.mp4", seq[1].newName)

        val rep = BatchRenamePlanner.planRemote(entries, BatchRenameMode.FIND_REPLACE, "clip", "video")
        assertEquals("videoA.mp4", rep[0].newName)
        assertEquals("videoB.mp4", rep[1].newName)
    }

    @Test
    fun lanDiscoveryProtocolAndNicFilteringWorks() {
        // 1. Virtual / VPN / cellular interfaces must be excluded
        assertTrue(LanNetworkUtils.isVirtualOrCellularInterface("tun0"))
        assertTrue(LanNetworkUtils.isVirtualOrCellularInterface("rmnet_data0"))
        assertTrue(LanNetworkUtils.isVirtualOrCellularInterface("ccmni1"))
        assertTrue(!LanNetworkUtils.isVirtualOrCellularInterface("wlan0"))

        // 2. Clash FakeIP 198.18.0.1 must NOT be treated as private LAN
        val fakeIp = InetAddress.getByName("198.18.0.1") as java.net.Inet4Address
        val lanIp = InetAddress.getByName("192.168.1.88") as java.net.Inet4Address
        assertTrue(!LanNetworkUtils.isPrivateLanIpv4(fakeIp))
        assertTrue(LanNetworkUtils.isPrivateLanIpv4(lanIp))

        // 3. Parse Windows WebDAV peer & pure SFTP peer
        val davPeer = LanDiscoveryClient.parseAnnouncePayload(
            "BLINK_PEER_V1|52440|1|1|3|My-PC|192.168.1.50|1|2222",
            "192.168.1.50"
        )!!
        assertEquals(RemoteProtocol.WEBDAV, davPeer.protocol)
        assertEquals(52440, davPeer.port)
        assertEquals("My-PC", davPeer.deviceName)

        val sftpOnlyPeer = LanDiscoveryClient.parseAnnouncePayload(
            "BLINK_PEER_V1|52440|1|0|2|NAS-SFTP|192.168.1.60|1|2222",
            "192.168.1.60"
        )!!
        assertEquals(RemoteProtocol.SFTP, sftpOnlyPeer.protocol)
        assertEquals(2222, sftpOnlyPeer.port)

        // 4. Reusable UDP socket can close & rebind immediately without Address already in use
        val sock1 = LanNetworkUtils.createReusableUdpSocket(0, soTimeoutMs = 200)
        val boundPort = sock1.localPort
        sock1.close()
        val sock2 = LanNetworkUtils.createReusableUdpSocket(boundPort, soTimeoutMs = 200)
        assertEquals(boundPort, sock2.localPort)
        sock2.close()
    }

    @Test
    fun remoteSavedRegistryStrictMatchingAndInvalidation() {
        val tempRoot = Files.createTempDirectory("blink_saved_reg_test").toFile()
        try {
            val savedApk = File(tempRoot, "app.apk").apply { writeBytes(ByteArray(256) { 7 }) }
            val entryA = WebDavEntry(
                name = "app.apk",
                remotePath = "/folderA/app.apk",
                isDirectory = false,
                sizeBytes = 256L,
                lastModified = 1700000000000L
            )
            val entryB = WebDavEntry(
                name = "app.apk",
                remotePath = "/folderB/app.apk",
                isDirectory = false,
                sizeBytes = 256L,
                lastModified = 1700000000000L
            )

            // 1. Different folders with identical filename MUST have distinct keys
            val keyA = RemoteSavedRegistry.keyOf("smb:192.168.1.2:445:", entryA.remotePath)
            val keyB = RemoteSavedRegistry.keyOf("smb:192.168.1.2:445:", entryB.remotePath)
            assertTrue(keyA != keyB)

            val rec = SavedRemoteRecord(
                remoteKey = keyA,
                localPath = savedApk.absolutePath,
                remoteSizeBytes = entryA.sizeBytes,
                remoteLastModified = entryA.lastModified,
                localSizeBytes = savedApk.length(),
                localLastModified = savedApk.lastModified()
            )

            // 2. Valid when local exists and remote size/mtime match
            assertEquals(savedApk.absolutePath, RemoteSavedRegistry.validateRecord(rec, entryA)?.absolutePath)

            // 3. Invalidated if remote file size or lastModified changed (server file replaced)
            val updatedRemote = entryA.copy(sizeBytes = 512L)
            assertEquals(null, RemoteSavedRegistry.validateRecord(rec, updatedRemote))
            val newerRemote = entryA.copy(lastModified = 1700000099999L)
            assertEquals(null, RemoteSavedRegistry.validateRecord(rec, newerRemote))

            // 4. Invalidated if local file is modified/corrupted
            savedApk.writeBytes(ByteArray(128) { 1 })
            assertEquals(null, RemoteSavedRegistry.validateRecord(rec, entryA))

            // 5. Invalidated if local file is deleted
            savedApk.delete()
            assertEquals(null, RemoteSavedRegistry.validateRecord(rec, entryA))
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun lanDiscovery9FieldDeviceIdAndCrossSubnetSourceIpPreference() {
        val localIfaces = listOf(
            LanInterfaceInfo(
                name = "wlan0",
                ip = InetAddress.getByName("192.168.10.25") as Inet4Address,
                broadcast = InetAddress.getByName("192.168.10.255"),
                prefixLength = 24,
                priority = 0
            )
        )
        val peer9 = LanDiscoveryClient.parseAnnouncePayload(
            "BLINK_PEER_V1|52440|1|1|2|Win-PC|192.168.10.88|1|2222|a1b2c3d4e5f60708",
            "192.168.10.88",
            localIfaces
        )!!
        assertEquals("a1b2c3d4e5f60708", peer9.deviceId)
        assertEquals("192.168.10.88", peer9.ip)

        val dualNicPeer = LanDiscoveryClient.parseAnnouncePayload(
            "BLINK_PEER_V1|52440|0|1|1|DualNIC-PC|10.0.50.2|0|2222|deadbeef00112233",
            "192.168.10.99",
            localIfaces
        )!!
        assertEquals("192.168.10.99", dualNicPeer.ip)
        assertEquals("deadbeef00112233", dualNicPeer.deviceId)

        val legacyPeer = LanDiscoveryClient.parseAnnouncePayload(
            "BLINK_PEER_V1|52440|1|1|1|Legacy-PC|192.168.10.77|0|2222",
            "192.168.10.77",
            localIfaces
        )!!
        assertEquals("", legacyPeer.deviceId)
        assertEquals("192.168.10.77", legacyPeer.ip)
    }

    @Test
    fun realSubnetMaskBroadcastAndSameSubnetChecks() {
        val ip16 = InetAddress.getByName("10.20.3.5") as Inet4Address
        assertEquals("10.20.255.255", LanNetworkUtils.deriveBroadcastAddress(ip16, 16)?.hostAddress)
        assertTrue(LanNetworkUtils.isSameSubnet("10.20.3.5", "10.20.99.42", 16))
        assertTrue(!LanNetworkUtils.isSameSubnet("10.20.3.5", "10.21.3.5", 16))

        val ip22 = InetAddress.getByName("172.16.5.12") as Inet4Address
        assertEquals("172.16.7.255", LanNetworkUtils.deriveBroadcastAddress(ip22, 22)?.hostAddress)
        assertTrue(LanNetworkUtils.isSameSubnet("172.16.5.12", "172.16.7.200", 22))
        assertTrue(!LanNetworkUtils.isSameSubnet("172.16.5.12", "172.16.8.1", 22))

        val ip20 = InetAddress.getByName("192.168.20.8") as Inet4Address
        assertEquals("192.168.31.255", LanNetworkUtils.deriveBroadcastAddress(ip20, 20)?.hostAddress)

        assertTrue(!LanNetworkUtils.isVirtualOrCellularInterface("softap0"))
        assertTrue(!LanNetworkUtils.isVirtualOrCellularInterface("swlan0"))
        assertTrue(!LanNetworkUtils.isVirtualOrCellularInterface("ap0"))
        assertTrue(!LanNetworkUtils.isVirtualOrCellularInterface("rndis0"))
        assertTrue(LanNetworkUtils.interfacePriority("softap0", ip20) < LanNetworkUtils.interfacePriority("eth0", ip20))
    }

    @Test
    fun dhcpIpChangeReconcilesSavedPeerAndReturnsMigrationPair() {
        val oldSaved = LanPeer(
            deviceName = "Office-PC",
            ip = "192.168.1.100",
            port = 52440,
            requireAuth = true,
            protocol = RemoteProtocol.WEBDAV,
            deviceId = "0123456789abcdef",
            isManual = false
        )
        val discoveredAfterDhcp = LanPeer(
            deviceName = "Office-PC",
            ip = "192.168.1.188",
            port = 52445,
            requireAuth = false,
            protocol = RemoteProtocol.WEBDAV,
            deviceId = "0123456789abcdef"
        )
        val (reconciled, migrations) = SavedPeerStore.reconcileDiscoveredPeers(
            listOf(oldSaved),
            listOf(discoveredAfterDhcp)
        )
        assertEquals(1, reconciled.size)
        assertEquals("192.168.1.188", reconciled[0].ip)
        assertEquals(52445, reconciled[0].port)
        assertEquals(false, reconciled[0].requireAuth)
        assertEquals(listOf(oldSaved.id to reconciled[0].id), migrations)
    }

    @Test
    fun localWebDavServerSupportsMoveCopyLastModifiedChunkedPutAnd416() {
        val tempRoot = Files.createTempDirectory("blink_local_dav_v088").toFile()
        val freePort = ServerSocket(0).use { it.localPort }
        val server = BlinkLocalWebDavServer(
            PhoneShareConfig(
                rootDir = tempRoot,
                shareAlias = "Phone",
                deviceName = "TestPhone",
                port = freePort,
                readOnly = false,
                requireAuth = false,
                deviceId = "fedcba9876543210"
            )
        )
        try {
            val announce = server.buildAnnouncePayload()
            val fields = announce.removePrefix(LanDiscoveryClient.REPLY_PREFIX).split('|')
            assertEquals(9, fields.size)
            assertEquals("fedcba9876543210", fields[8])

            server.start()
            Thread.sleep(150)

            fun rawHttp(requestText: String): String {
                Socket("127.0.0.1", freePort).use { sock ->
                    sock.soTimeout = 5000
                    sock.getOutputStream().write(requestText.toByteArray(Charsets.UTF_8))
                    sock.getOutputStream().flush()
                    return sock.getInputStream().readBytes().toString(Charsets.UTF_8)
                }
            }

            val optResp = rawHttp("OPTIONS /dav/ HTTP/1.1\r\nHost: 127.0.0.1:$freePort\r\n\r\n")
            assertTrue(optResp.contains("200 OK"))
            assertTrue(optResp.contains("MOVE") && optResp.contains("COPY"))

            val chunk1 = "Hello "
            val chunk2 = "Blink Chunked!"
            val chunkedReq = "PUT /dav/Phone/chunked.txt HTTP/1.1\r\n" +
                "Host: 127.0.0.1:$freePort\r\n" +
                "Transfer-Encoding: chunked\r\n\r\n" +
                "${chunk1.length.toString(16)}\r\n$chunk1\r\n" +
                "${chunk2.length.toString(16)}\r\n$chunk2\r\n" +
                "0\r\n\r\n"
            val putResp = rawHttp(chunkedReq)
            assertTrue(putResp.contains("201 Created"))
            val uploaded = File(tempRoot, "chunked.txt")
            assertEquals("Hello Blink Chunked!", uploaded.readText(Charsets.UTF_8))

            val propResp = rawHttp("PROPFIND /dav/Phone/ HTTP/1.1\r\nHost: 127.0.0.1:$freePort\r\nDepth: 1\r\n\r\n")
            assertTrue(propResp.contains("207 Multi-Status"))
            assertTrue(propResp.contains("<D:getlastmodified>") && propResp.contains("GMT</D:getlastmodified>"))

            val copyReq = "COPY /dav/Phone/chunked.txt HTTP/1.1\r\n" +
                "Host: 127.0.0.1:$freePort\r\n" +
                "Destination: http://127.0.0.1:$freePort/dav/Phone/copied.txt\r\n" +
                "Overwrite: F\r\n\r\n"
            assertTrue(rawHttp(copyReq).contains("201 Created"))
            assertEquals("Hello Blink Chunked!", File(tempRoot, "copied.txt").readText(Charsets.UTF_8))
            assertTrue(rawHttp(copyReq).contains("412 Precondition Failed"))

            val copyOverwriteReq = copyReq.replace("Overwrite: F", "Overwrite: T")
            assertTrue(rawHttp(copyOverwriteReq).contains("204 No Content"))

            val moveReq = "MOVE /dav/Phone/copied.txt HTTP/1.1\r\n" +
                "Host: 127.0.0.1:$freePort\r\n" +
                "Destination: http://127.0.0.1:$freePort/dav/Phone/moved.txt\r\n" +
                "Overwrite: F\r\n\r\n"
            assertTrue(rawHttp(moveReq).contains("201 Created"))
            assertTrue(!File(tempRoot, "copied.txt").exists())
            assertEquals("Hello Blink Chunked!", File(tempRoot, "moved.txt").readText(Charsets.UTF_8))

            val range416 = rawHttp("GET /dav/Phone/moved.txt HTTP/1.1\r\nHost: 127.0.0.1:$freePort\r\nRange: bytes=9999-\r\n\r\n")
            assertTrue(range416.contains("416 Range Not Satisfiable"))
            assertTrue(range416.contains("Content-Range: bytes */20"))
        } finally {
            server.stop()
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun clipboardTcpLargePacketLoopbackAndStormGuard() {
        val guardA = ClipboardStormGuard("aaaa1111bbbb2222")
        val guardB = ClipboardStormGuard("cccc3333dddd4444")

        val largeText = buildString {
            repeat(2048) { idx -> append("Blink大文本TCP通道测试#$idx|中文内容\n") }
        }
        val utf8Size = largeText.toByteArray(Charsets.UTF_8).size
        assertTrue(utf8Size > 60_000 && utf8Size <= ClipboardSyncProtocol.MAX_CLIP_TEXT_BYTES)

        val (seq, sha) = guardA.shouldBroadcastLocal(largeText, nowMs = 10_000L)!!
        assertEquals(null, guardA.shouldBroadcastLocal(largeText, nowMs = 15_000L))

        val wirePacket = ClipboardSyncProtocol.buildClipPacket(
            originId = guardA.localDeviceId,
            seq = seq,
            sha256 = sha,
            roomKey = "secret-room",
            senderName = "Pixel-Test",
            utf8Text = largeText
        )
        val frame = ClipboardSyncProtocol.encodeTcpFrame(wirePacket)

        var receivedRaw: String? = null
        ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { ss ->
            val port = ss.localPort
            val receiver = thread(start = true) {
                ss.accept().use { client ->
                    receivedRaw = ClipboardSyncProtocol.readTcpFrame(client.getInputStream())
                }
            }
            Socket("127.0.0.1", port).use { sender ->
                sender.getOutputStream().write(frame)
                sender.getOutputStream().flush()
            }
            receiver.join(5000)
        }

        val parsed = ClipboardSyncProtocol.parseClipPacket(receivedRaw!!)!!
        assertEquals(largeText, parsed.text)
        assertEquals(ClipboardSyncProtocol.roomHash("secret-room"), parsed.roomHash)
        assertTrue(guardB.shouldAcceptRemote(parsed.originId, parsed.seq, parsed.sha256, nowMs = 10_100L))
        assertTrue(!guardB.shouldAcceptRemote(parsed.originId, parsed.seq, parsed.sha256, nowMs = 10_200L))
        assertEquals(null, guardB.shouldBroadcastLocal(parsed.text, nowMs = 10_500L))
    }
}
