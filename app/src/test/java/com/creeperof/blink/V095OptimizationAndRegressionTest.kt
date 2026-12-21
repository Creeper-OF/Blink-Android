package com.creeperof.blink

import androidx.media3.common.PlaybackException
import com.creeperof.blink.data.ConflictPolicy
import com.creeperof.blink.data.EmbeddedAudioCoverExtractor
import com.creeperof.blink.data.FastFileSorter
import com.creeperof.blink.data.LifoPermitScheduler
import com.creeperof.blink.data.LocalFileItem
import com.creeperof.blink.data.RemoteDirectoryCache
import com.creeperof.blink.data.SortField
import com.creeperof.blink.data.SortSpec
import com.creeperof.blink.protocol.BlinkLocalWebDavServer
import com.creeperof.blink.protocol.BlinkServerThumbCapability
import com.creeperof.blink.protocol.BlinkServerThumbnailProducer
import com.creeperof.blink.protocol.BlinkWebDavClient
import com.creeperof.blink.protocol.LanPeer
import com.creeperof.blink.protocol.PeerCredentials
import com.creeperof.blink.protocol.PhoneShareConfig
import com.creeperof.blink.protocol.RemoteProtocol
import com.creeperof.blink.protocol.WebDavEntry
import com.creeperof.blink.protocol.WebDavXmlParser
import com.creeperof.blink.service.TransferManager
import com.creeperof.blink.ui.viewer.BlinkVideoPlayerEngine
import com.creeperof.blink.ui.viewer.DecodeFallbackAction
import com.creeperof.blink.ui.viewer.PlayerDecodeMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.ServerSocket
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

class V095OptimizationAndRegressionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    // =========================================================================
    // Stage A1: Video / Audio Decoder Fallback Decoupling & Bidirectional Mode Toggle
    // =========================================================================
    @Test
    fun playerEngineDecouplesAudioOnlyFailureFromHardwareVideoAndTogglesBidirectionally() {
        // Bidirectional toggle cycle: HW_PLUS -> SW_FFMPEG -> HW_PLUS
        val start = PlayerDecodeMode.HW_PLUS
        val sw = start.toggled()
        val backToHw = sw.toggled()
        assertEquals(PlayerDecodeMode.SW_FFMPEG, sw)
        assertEquals(PlayerDecodeMode.HW_PLUS, backToHw)

        // Audio-only failure in HW_PLUS should retry with HW video + FFmpeg SW audio first
        val audioFirstAction = BlinkVideoPlayerEngine.resolveFallbackAction(
            currentMode = PlayerDecodeMode.HW_PLUS,
            preferSoftwareAudio = false,
            errorCode = PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            isAudioTrackFailure = true
        )
        assertEquals(DecodeFallbackAction.RETRY_HW_VIDEO_SW_AUDIO, audioFirstAction)

        // AudioSink init failure also keeps HW video active first
        val sinkAction = BlinkVideoPlayerEngine.resolveFallbackAction(
            currentMode = PlayerDecodeMode.HW_PLUS,
            preferSoftwareAudio = false,
            errorCode = PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
            isAudioTrackFailure = false
        )
        assertEquals(DecodeFallbackAction.RETRY_HW_VIDEO_SW_AUDIO, sinkAction)

        // If preferSoftwareAudio was already attempted and it still fails -> fallback to full SW_FFMPEG
        val secondAudioAction = BlinkVideoPlayerEngine.resolveFallbackAction(
            currentMode = PlayerDecodeMode.HW_PLUS,
            preferSoftwareAudio = true,
            errorCode = PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            isAudioTrackFailure = true
        )
        assertEquals(DecodeFallbackAction.FALLBACK_FULL_SOFTWARE, secondAudioAction)

        // Video hardware decoder failure immediately falls back to full SW_FFMPEG
        val videoFailureAction = BlinkVideoPlayerEngine.resolveFallbackAction(
            currentMode = PlayerDecodeMode.HW_PLUS,
            preferSoftwareAudio = false,
            errorCode = PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            isAudioTrackFailure = false
        )
        assertEquals(DecodeFallbackAction.FALLBACK_FULL_SOFTWARE, videoFailureAction)

        // Network IO error never falsely triggers decoder fallback
        val networkIoAction = BlinkVideoPlayerEngine.resolveFallbackAction(
            currentMode = PlayerDecodeMode.HW_PLUS,
            preferSoftwareAudio = false,
            errorCode = PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            isAudioTrackFailure = false
        )
        assertEquals(DecodeFallbackAction.NONE, networkIoAction)
    }

    // =========================================================================
    // Stage A4: Batch Upload Single-PROPFIND Coalescing & Atomic Name Reservation
    // =========================================================================
    @Test
    fun batchUploadCoalescesDirectoryListingToSingleCallAndReservesUniqueNamesConcurrently() = runBlocking {
        val peer = LanPeer(
            deviceName = "BatchNAS",
            ip = "192.168.1.99",
            port = 52440,
            protocol = RemoteProtocol.WEBDAV
        )
        TransferManager.invalidateUploadDirSnapshot(peer.id)

        val propfindCount = AtomicInteger(0)
        val initialRemote = listOf(
            WebDavEntry("shot.png", "/Albums/shot.png", isDirectory = false, sizeBytes = 1024L, lastModified = 1L),
            WebDavEntry("shot (1).png", "/Albums/shot (1).png", isDirectory = false, sizeBytes = 1024L, lastModified = 1L)
        )

        // Simulate 40 concurrent uploads of "shot.png" into "/Albums"
        val resolvedNames = (1..40).map {
            async(Dispatchers.Default) {
                TransferManager.resolveAndReserveUploadRemoteName(
                    peer = peer,
                    remoteDirPath = "/Albums",
                    desiredName = "shot.png",
                    creds = null,
                    policy = ConflictPolicy.AUTO_RENAME,
                    dirLoader = {
                        propfindCount.incrementAndGet()
                        delay(20L)
                        initialRemote
                    }
                )
            }
        }.awaitAll().filterNotNull()

        // Must execute ONLY 1 directory listing across all 40 concurrent uploads!
        assertEquals(1, propfindCount.get())
        // Every single upload must receive a distinct collision-free name ("shot (2).png" .. "shot (41).png")
        assertEquals(40, resolvedNames.size)
        assertEquals(40, resolvedNames.toSet().size)
        assertFalse("shot.png" in resolvedNames)
        assertFalse("shot (1).png" in resolvedNames)
        assertTrue("shot (2).png" in resolvedNames)
        assertTrue("shot (41).png" in resolvedNames)
    }

    // =========================================================================
    // Stage B1: SWR RemoteDirectoryCache & Schwartzian FastFileSorter
    // =========================================================================
    @Test
    fun swrRemoteDirectoryCacheServesHotAndStaleSnapshotsWithLruEviction() {
        val cache = RemoteDirectoryCache(maxEntries = 3, hotTtlMs = 4_000L, staleMaxAgeMs = 60_000L)
        val sample = listOf(WebDavEntry("Movie.mkv", "/Videos/Movie.mkv", false, 100L, 50L))

        cache.put("peerA", "/Videos/", sample, nowMs = 1_000L)

        // 1. Within 4s hot window -> instant hit, no background revalidate needed
        val hot = cache.lookup("peerA", "/Videos", nowMs = 3_500L)
        assertNotNull(hot)
        assertFalse(hot!!.needsBackgroundRevalidate)
        assertEquals(sample, hot.entries)

        // 2. At 15s (between 4s and 60s) -> SWR instant render + background revalidate flagged
        val stale = cache.lookup("peerA", "/Videos", nowMs = 16_000L)
        assertNotNull(stale)
        assertTrue(stale!!.needsBackgroundRevalidate)
        assertEquals(sample, stale.entries)

        // 3. Past 60s -> expired & purged
        assertNull(cache.lookup("peerA", "/Videos", nowMs = 70_000L))

        // 4. Bounded LRU eviction (maxEntries = 3)
        cache.put("peerA", "/d1", sample, nowMs = 100L)
        cache.put("peerA", "/d2", sample, nowMs = 101L)
        cache.put("peerA", "/d3", sample, nowMs = 102L)
        // Touch /d1 so /d2 becomes eldest
        assertNotNull(cache.lookup("peerA", "/d1", nowMs = 103L))
        cache.put("peerB", "/d4", sample, nowMs = 104L)
        assertEquals(3, cache.size())
        assertNull(cache.lookup("peerA", "/d2", nowMs = 105L))
        assertNotNull(cache.lookup("peerA", "/d1", nowMs = 105L))

        // 5. Peer invalidation
        cache.invalidatePeer("peerA")
        assertNull(cache.lookup("peerA", "/d1", nowMs = 106L))
        assertNotNull(cache.lookup("peerB", "/d4", nowMs = 106L))
    }

    @Test
    fun fastFileSorterSortsThousandsOfEntriesAccuratelyKeepingDirectoriesFirst() {
        val dummyRoot = tempFolder.root
        val entries = (1..2000).map { i ->
            WebDavEntry(
                name = if (i % 5 == 0) "Folder_$i" else "File_${2000 - i}.${if (i % 2 == 0) "mp4" else "jpg"}",
                remotePath = "/item_$i",
                isDirectory = (i % 5 == 0),
                sizeBytes = (i * 137L) % 9973L,
                lastModified = (i * 1000L) % 50_000L
            )
        }

        for (field in SortField.entries) {
            for (asc in listOf(true, false)) {
                val sorted = FastFileSorter.sortRemoteEntries(entries, SortSpec(field, asc))
                assertEquals(2000, sorted.size)
                // Verify every directory precedes every file regardless of ascending/descending!
                val lastDirIdx = sorted.indexOfLast { it.isDirectory }
                val firstFileIdx = sorted.indexOfFirst { !it.isDirectory }
                assertTrue(lastDirIdx < firstFileIdx)
            }
        }

        val localSample = listOf(
            LocalFileItem(File(dummyRoot, "z.txt"), name = "z.txt", path = "/z.txt", isDirectory = false, sizeBytes = 50L, lastModified = 10L),
            LocalFileItem(File(dummyRoot, "Alpha"), name = "Alpha", path = "/Alpha", isDirectory = true, sizeBytes = 0L, lastModified = 1L),
            LocalFileItem(File(dummyRoot, "A.apk"), name = "A.apk", path = "/A.apk", isDirectory = false, sizeBytes = 900L, lastModified = 30L)
        )
        val bySizeDesc = FastFileSorter.sortLocalItems(localSample, SortSpec(SortField.SIZE, ascending = false))
        assertEquals(listOf("Alpha", "A.apk", "z.txt"), bySizeDesc.map { it.name })
    }

    // =========================================================================
    // Stage B2: Minimal 4-Property PROPFIND, Legacy 400 Fallback & Large Streaming SAX
    // =========================================================================
    @Test
    fun webDavClientSendsMinimal4PropXmlAndFallsBackOnLegacy400AndStreams1500EntriesFast() = runTest {
        val mock = MockWebServer()
        mock.start()
        try {
            val client = BlinkWebDavClient()
            val peer = LanPeer(
                deviceName = "LegacyDav",
                ip = mock.hostName,
                port = mock.port,
                protocol = RemoteProtocol.WEBDAV
            )

            // 1st call returns 400 Bad Request to minimal XML body -> client must auto-fallback to empty body!
            mock.enqueue(MockResponse().setResponseCode(400))
            val bigXml = buildString(260_000) {
                append("<?xml version=\"1.0\" encoding=\"utf-8\"?><D:multistatus xmlns:D=\"DAV:\">")
                append("<D:response><D:href>/dav/Big/</D:href><D:propstat><D:prop><D:resourcetype><D:collection/></D:resourcetype></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>")
                for (i in 1..1500) {
                    append("<D:response><D:href>/dav/Big/IMG_")
                    append(String.format("%04d", i))
                    append(".JPG</D:href>")
                    // Include a 404 propstat to ensure streaming SAX ignores non-200 propstats cleanly
                    append("<D:propstat><D:prop><D:displayname>WRONG_404</D:displayname></D:prop><D:status>HTTP/1.1 404 Not Found</D:status></D:propstat>")
                    append("<D:propstat><D:prop><D:displayname>IMG_")
                    append(String.format("%04d", i))
                    append(".JPG</D:displayname><D:getcontentlength>")
                    append(i * 4096)
                    append("</D:getcontentlength><D:getlastmodified>Mon, 21 Dec 2026 10:15:30 GMT</D:getlastmodified><D:resourcetype/></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>")
                }
                append("</D:multistatus>")
            }
            mock.enqueue(MockResponse().setResponseCode(207).setBody(bigXml))

            val t0 = System.nanoTime()
            val parsed = client.listDirectory(peer, "/Big")
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000L

            val req1 = mock.takeRequest()
            val req2 = mock.takeRequest()
            assertEquals("PROPFIND", req1.method)
            val body1 = req1.body.readUtf8()
            assertTrue(body1.contains("<D:resourcetype/>") && body1.contains("<D:getcontentlength/>"))
            assertEquals("PROPFIND", req2.method)
            assertEquals(0L, req2.bodySize) // Fallback used empty body!

            assertEquals(1500, parsed.size)
            assertEquals("IMG_0001.JPG", parsed.first().name)
            assertEquals(4096L, parsed.first().sizeBytes)
            assertTrue("Expected fast streaming SAX parse (< 800ms), got ${elapsedMs}ms", elapsedMs < 800L)
            assertTrue(WebDavXmlParser.parseHttpDateMillis("2026-12-21T10:15:30Z") > 0L)
        } finally {
            mock.shutdown()
        }
    }

    // =========================================================================
    // Stage C1: LIFO Viewport-First Scheduler & MP3/FLAC Embedded Cover Art
    // =========================================================================
    @Test
    fun lifoPermitSchedulerPrioritizesNewestVisibleItemsAndPurgesCancelledOnes() = runBlocking {
        val scheduler = LifoPermitScheduler(maxPermits = 1)
        val gate = CompletableDeferred<Unit>()
        val executionOrder = Collections.synchronizedList(mutableListOf<Int>())

        // Hold the single permit initially with item #0
        val holder = launch(Dispatchers.Default) {
            scheduler.withPermit {
                executionOrder += 0
                gate.await()
            }
        }
        while (scheduler.activeCount() < 1) delay(5L)

        // Enqueue items 1..6 sequentially while user scrolls down
        val waiters = (1..6).map { idx ->
            val job = launch(Dispatchers.Default) {
                scheduler.withPermit {
                    executionOrder += idx
                }
            }
            while (scheduler.queuedCount() < idx) delay(5L)
            job
        }

        // User scrolls past items #2 and #4 -> Compose cancels them while queued!
        waiters[1].cancel() // cancels idx = 2
        waiters[3].cancel() // cancels idx = 4
        waiters[1].join()
        waiters[3].join()
        assertEquals(4, scheduler.queuedCount())

        // Release holder -> remaining items MUST execute in strict LIFO order: 6, 5, 3, 1!
        gate.complete(Unit)
        holder.join()
        waiters.forEach { it.join() }

        assertEquals(listOf(0, 6, 5, 3, 1), executionOrder.toList())
        assertEquals(0, scheduler.activeCount())
        assertEquals(0, scheduler.queuedCount())
    }

    @Test
    fun extractsEmbeddedCoverArtFromMp3Id3v2AndFlacPictureBlocks() {
        // Fake 64-byte JPEG payload starting with FF D8 FF E0
        val fakeJpeg = ByteArray(64) { i ->
            when (i) {
                0 -> 0xFF.toByte()
                1 -> 0xD8.toByte()
                2 -> 0xFF.toByte()
                3 -> 0xE0.toByte()
                else -> (i * 7).toByte()
            }
        }

        // 1. Build ID3v2.3 tag with APIC frame
        val apicBody = ByteArrayOutputStream().apply {
            write(0) // ISO-8859-1 encoding
            write("image/jpeg".toByteArray(Charsets.ISO_8859_1))
            write(0) // MIME NUL
            write(3) // Front cover
            write("Cover".toByteArray(Charsets.ISO_8859_1))
            write(0) // Description NUL
            write(fakeJpeg)
        }.toByteArray()

        val id3Stream = ByteArrayOutputStream().apply {
            write("ID3".toByteArray(Charsets.ISO_8859_1))
            write(3) // v2.3
            write(0)
            write(0) // flags
            val totalTag = 10 + apicBody.size
            write((totalTag ushr 21) and 0x7F)
            write((totalTag ushr 14) and 0x7F)
            write((totalTag ushr 7) and 0x7F)
            write(totalTag and 0x7F)
            write("APIC".toByteArray(Charsets.ISO_8859_1))
            write((apicBody.size ushr 24) and 0xFF)
            write((apicBody.size ushr 16) and 0xFF)
            write((apicBody.size ushr 8) and 0xFF)
            write(apicBody.size and 0xFF)
            write(0)
            write(0)
            write(apicBody)
        }.toByteArray()

        val extractedMp3 = EmbeddedAudioCoverExtractor.extractCoverImageBytes(id3Stream)
        assertNotNull(extractedMp3)
        assertArrayEquals(fakeJpeg, extractedMp3)

        // 2. Build FLAC stream with METADATA_BLOCK_PICTURE (type 6)
        val picBlock = ByteArrayOutputStream().apply {
            fun writeU32(v: Int) {
                write((v ushr 24) and 0xFF)
                write((v ushr 16) and 0xFF)
                write((v ushr 8) and 0xFF)
                write(v and 0xFF)
            }
            writeU32(3) // Front cover
            val mime = "image/jpeg".toByteArray(Charsets.ISO_8859_1)
            writeU32(mime.size)
            write(mime)
            writeU32(0) // empty description
            writeU32(300) // width
            writeU32(300) // height
            writeU32(24)  // depth
            writeU32(0)   // colors
            writeU32(fakeJpeg.size)
            write(fakeJpeg)
        }.toByteArray()

        val flacStream = ByteArrayOutputStream().apply {
            write("fLaC".toByteArray(Charsets.ISO_8859_1))
            write(0x80 or 6) // isLast=true, blockType=6 (PICTURE)
            write((picBlock.size ushr 16) and 0xFF)
            write((picBlock.size ushr 8) and 0xFF)
            write(picBlock.size and 0xFF)
            write(picBlock)
        }.toByteArray()

        val extractedFlac = EmbeddedAudioCoverExtractor.extractCoverImageBytes(flacStream)
        assertNotNull(extractedFlac)
        assertArrayEquals(fakeJpeg, extractedFlac)
    }

    // =========================================================================
    // Stage D1 + D2: Dual-End `?blink_thumb=<px>` Live Server + 3rd-Party Circuit-Breaker
    // =========================================================================
    @Test
    fun blinkLocalWebDavServerServesMicroThumbnailsAndClientCircuitBreaksThirdPartyServers() = runBlocking {
        assertEquals(320, BlinkServerThumbnailProducer.extractBlinkThumbPx("/dav/Phone/a.png?blink_thumb=320"))
        assertEquals(512, BlinkServerThumbnailProducer.extractBlinkThumbPx("/dav/Phone/a.png?foo=1&blink_thumb=9999"))
        assertNull(BlinkServerThumbnailProducer.extractBlinkThumbPx("/dav/Phone/a.png"))

        // 1. Live BlinkLocalWebDavServer <-> BlinkWebDavClient end-to-end test
        val shareRoot = tempFolder.newFolder("PhoneRoot")
        val bigPng = File(shareRoot, "huge_screenshot.png").apply {
            writeBytes(ByteArray(512 * 1024) { (it % 251).toByte() })
        }
        File(shareRoot, "readme.txt").writeText("Plain text has no thumbnail")

        val fakeWebpThumb = byteArrayOf(
            'R'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), 'F'.code.toByte(),
            12, 0, 0, 0,
            'W'.code.toByte(), 'E'.code.toByte(), 'B'.code.toByte(), 'P'.code.toByte(),
            1, 2, 3, 4
        )
        val genCalls = AtomicInteger(0)
        val freePort = ServerSocket(0).use { it.localPort }
        val liveServer = BlinkLocalWebDavServer(
            PhoneShareConfig(
                rootDir = shareRoot,
                shareAlias = "Phone",
                port = freePort,
                requireAuth = true,
                username = "blink",
                password = "pw123",
                thumbGenerator = { file, _ ->
                    if (file.name == bigPng.name) {
                        genCalls.incrementAndGet()
                        fakeWebpThumb
                    } else null
                }
            )
        )
        liveServer.start()
        try {
            val client = BlinkWebDavClient()
            val blinkPeer = LanPeer(
                deviceName = "PeerBlinkPhone",
                ip = "127.0.0.1",
                port = freePort,
                protocol = RemoteProtocol.WEBDAV,
                requireAuth = true
            )
            val creds = PeerCredentials("blink", "pw123")
            BlinkWebDavClient.serverThumbCapabilities.remove(blinkPeer.baseUrl)

            // Fetch micro-thumbnail for 512 KB PNG -> gets 16-byte WebP thumb + marks SUPPORTED
            val thumb1 = client.fetchServerThumbnailBytes(blinkPeer, "/Phone/huge_screenshot.png", 320, creds)
            assertNotNull(thumb1)
            assertArrayEquals(fakeWebpThumb, thumb1)
            assertEquals(BlinkServerThumbCapability.SUPPORTED, BlinkWebDavClient.serverThumbCapabilities[blinkPeer.baseUrl])

            // Second fetch for same file + size hits BlinkServerThumbnailProducer's memory LRU cache!
            val thumb2 = client.fetchServerThumbnailBytes(blinkPeer, "/Phone/huge_screenshot.png", 320, creds)
            assertArrayEquals(fakeWebpThumb, thumb2)
            assertEquals(1, genCalls.get())

            // Text file returns 404 with X-Blink-Thumb: 0 -> keeps peer marked SUPPORTED!
            val txtThumb = client.fetchServerThumbnailBytes(blinkPeer, "/Phone/readme.txt", 320, creds)
            assertNull(txtThumb)
            assertEquals(BlinkServerThumbCapability.SUPPORTED, BlinkWebDavClient.serverThumbCapabilities[blinkPeer.baseUrl])
        } finally {
            liveServer.stop()
        }

        // 2. Third-party WebDAV server (ignores ?blink_thumb and sends 200 OK raw file without X-Blink-Thumb)
        val thirdParty = MockWebServer()
        thirdParty.start()
        try {
            val client = BlinkWebDavClient()
            val nasPeer = LanPeer(
                deviceName = "ThirdPartyNAS",
                ip = thirdParty.hostName,
                port = thirdParty.port,
                protocol = RemoteProtocol.WEBDAV
            )
            BlinkWebDavClient.serverThumbCapabilities.remove(nasPeer.baseUrl)

            thirdParty.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "image/png")
                    .setBody("RAW_FULL_IMAGE_PAYLOAD_WITHOUT_BLINK_HEADER")
            )

            // First probe sees missing X-Blink-Thumb -> immediately returns null & marks UNSUPPORTED
            val firstProbe = client.fetchServerThumbnailBytes(nasPeer, "/Photos/a.png", 256, null)
            assertNull(firstProbe)
            assertEquals(BlinkServerThumbCapability.UNSUPPORTED, BlinkWebDavClient.serverThumbCapabilities[nasPeer.baseUrl])
            assertEquals(1, thirdParty.requestCount)

            // Subsequent calls short-circuit in 0ms with ZERO network requests!
            val secondProbe = client.fetchServerThumbnailBytes(nasPeer, "/Photos/b.png", 256, null)
            assertNull(secondProbe)
            assertEquals(1, thirdParty.requestCount)
        } finally {
            thirdParty.shutdown()
        }
    }
}
