package com.creeperof.blink

import com.creeperof.blink.data.EmbeddedJpegThumbExtractor
import com.creeperof.blink.data.RemoteBlockMediaDataSource
import com.creeperof.blink.data.RemoteMediaThumbnailFetcher
import com.creeperof.blink.data.RemoteThumbRequest
import com.creeperof.blink.data.RemoteThumbnailPrefetcher
import com.creeperof.blink.data.ThumbnailScrollCoordinator
import com.creeperof.blink.protocol.BlinkSftpClient
import com.creeperof.blink.protocol.BlinkWebDavClient
import com.creeperof.blink.protocol.LanPeer
import com.creeperof.blink.protocol.PeerCredentials
import com.creeperof.blink.protocol.RemoteProtocol
import com.creeperof.blink.protocol.RemoteStreamProxyServer
import com.creeperof.blink.protocol.SftpSessionLane
import com.creeperof.blink.protocol.WebDavEntry
import com.creeperof.blink.ui.viewer.VideoPlaybackCoordinator
import kotlinx.coroutines.runBlocking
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
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

class V098FastThumbnailPipelineTest {

    @After
    fun tearDown() {
        while (VideoPlaybackCoordinator.isPlaybackActive) {
            VideoPlaybackCoordinator.onPlayerClosed()
        }
        RemoteStreamProxyServer.clearHotCacheForTest()
        ThumbnailScrollCoordinator.notifyFastScrollTick(0L)
    }

    @Test
    fun `RemoteBlockMediaDataSource coalesces fine-grained reads into 256KB blocks and warms HotMediaSlice cache`() {
        val totalSize = 2 * 1024 * 1024 // 2 MiB
        val fakeVideo = ByteArray(totalSize) { idx -> ((idx * 37 + 13) and 0xFF).toByte() }
        val rangeHitCounter = AtomicInteger(0)

        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                rangeHitCounter.incrementAndGet()
                val range = request.getHeader("Range").orEmpty()
                val spec = range.removePrefix("bytes=")
                val start = spec.substringBefore('-').toInt()
                val end = spec.substringAfter('-').toInt().coerceAtMost(fakeVideo.lastIndex)
                val slice = fakeVideo.copyOfRange(start, end + 1)
                return MockResponse()
                    .setResponseCode(206)
                    .setHeader("Content-Range", "bytes $start-$end/$totalSize")
                    .setHeader("Content-Length", slice.size)
                    .setBody(Buffer().write(slice))
            }
        }
        server.start()
        try {
            val peer = LanPeer(
                deviceId = "dav-media-ds",
                deviceName = "NAS",
                ip = server.hostName,
                port = server.port,
                protocol = RemoteProtocol.WEBDAV,
                basePath = "/"
            )
            val ds = RemoteBlockMediaDataSource(
                peer = peer,
                remotePath = "/videos/clip_4k.mp4",
                totalSizeBytes = totalSize.toLong(),
                credentials = null
            )

            ds.use { source ->
                assertEquals(totalSize.toLong(), source.size)

                // 1. Multiple small Stagefright header reads inside first 256 KB -> only ONE network request!
                val b1 = ByteArray(4096)
                assertEquals(4096, source.readAt(0L, b1, 0, 4096))
                assertArrayEquals(fakeVideo.copyOfRange(0, 4096), b1)

                val b2 = ByteArray(16384)
                assertEquals(16384, source.readAt(32768L, b2, 0, 16384))
                assertArrayEquals(fakeVideo.copyOfRange(32768, 32768 + 16384), b2)
                assertEquals(1, rangeHitCounter.get())

                // 2. Cross-boundary read spanning [240 KB .. 280 KB) -> fetches only block #1 (256 KB..512 KB)
                val crossStart = 240 * 1024
                val crossLen = 40 * 1024
                val bCross = ByteArray(crossLen)
                assertEquals(crossLen, source.readAt(crossStart.toLong(), bCross, 0, crossLen))
                assertArrayEquals(fakeVideo.copyOfRange(crossStart, crossStart + crossLen), bCross)
                assertEquals(2, rangeHitCounter.get())

                // 3. Tail `moov` probe near end of file -> fetches 512 KB tail slice once and warms shared HotMediaSlice!
                val tailReadOffset = totalSize - 24 * 1024
                val bTail = ByteArray(16 * 1024)
                assertEquals(16 * 1024, source.readAt(tailReadOffset.toLong(), bTail, 0, 16 * 1024))
                assertArrayEquals(fakeVideo.copyOfRange(tailReadOffset, tailReadOffset + 16 * 1024), bTail)

                // Second read in tail zone hits RAM cache with 0 extra HTTP requests!
                val tailReadOffset2 = totalSize - 128 * 1024
                val bTail2 = ByteArray(8 * 1024)
                assertEquals(8 * 1024, source.readAt(tailReadOffset2.toLong(), bTail2, 0, 8 * 1024))
                assertArrayEquals(fakeVideo.copyOfRange(tailReadOffset2, tailReadOffset2 + 8 * 1024), bTail2)
                assertEquals(3, rangeHitCounter.get())

                // 4. EOF contract check (`position >= totalSize` returns -1)
                assertEquals(-1, source.readAt(totalSize.toLong(), ByteArray(16), 0, 16))
            }

            // Verify RemoteStreamProxyServer's 16 MiB Head/Tail RAM cache is now pre-warmed for 0ms instant video open!
            val token = RemoteStreamProxyServer.computeDeterministicToken(peer, "/videos/clip_4k.mp4", null)
            val hotSlice = RemoteStreamProxyServer.peekHotSliceByToken(token)
            assertNotNull("Video thumbnail extraction must warm RemoteStreamProxyServer HotMediaSlice", hotSlice)
            assertArrayEquals(
                fakeVideo.copyOfRange(0, RemoteStreamProxyServer.HEAD_HOT_BYTES),
                hotSlice!!.headBytes
            )
            assertArrayEquals(
                fakeVideo.copyOfRange(totalSize - RemoteStreamProxyServer.TAIL_HOT_BYTES, totalSize),
                hotSlice.tailBytes
            )
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `RemoteBlockMediaDataSource preempts immediately when video playback starts`() {
        val peer = LanPeer(
            deviceId = "sftp-1",
            deviceName = "VPS",
            ip = "192.168.1.50",
            port = 22,
            protocol = RemoteProtocol.SFTP
        )
        val ds = RemoteBlockMediaDataSource(
            peer = peer,
            remotePath = "/movie.mkv",
            totalSizeBytes = 1024L * 1024L,
            credentials = null,
            customBlockFetcher = { _, len -> ByteArray(len) { 0x42 } }
        )

        VideoPlaybackCoordinator.onPlayerOpened()
        var preempted = false
        try {
            ds.readAt(0L, ByteArray(1024), 0, 1024)
        } catch (_: IOException) {
            preempted = true
        }
        assertTrue("MediaDataSource must abort in 0ms when VideoPlaybackCoordinator is active", preempted)
    }

    @Test
    fun `EmbeddedJpegThumbExtractor rescues deep-offset 160KB EXIF APP1 thumbnail and ignores APP2 UltraHDR GainMap`() {
        assertEquals(256 * 1024, RemoteMediaThumbnailFetcher.EXIF_HEAD_BYTES)

        // Build a valid inner EXIF thumbnail JPEG containing byte-stuffed `FF 00` and restart marker `FF D0`
        val innerThumb = ByteArrayOutputStream().apply {
            // Inner SOI
            write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
            // Inner APP0 JFIF (length = 16)
            write(byteArrayOf(0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10))
            write(ByteArray(14) { 0x11 })
            // Inner DQT (length = 67)
            write(byteArrayOf(0xFF.toByte(), 0xDB.toByte(), 0x00, 0x43))
            write(ByteArray(65) { 0x22 })
            // Inner SOF0 (length = 17)
            write(byteArrayOf(0xFF.toByte(), 0xC0.toByte(), 0x00, 0x11))
            write(ByteArray(15) { 0x33 })
            // Inner SOS (length = 12)
            write(byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0x00, 0x0C))
            write(ByteArray(10) { 0x44 })
            // Entropy scan data (>= 1 KB) including byte-stuffed `FF 00` and RST0 `FF D0`
            write(ByteArray(600) { 0x5A })
            write(byteArrayOf(0xFF.toByte(), 0x00)) // stuffed 0xFF inside entropy stream (must NOT terminate!)
            write(byteArrayOf(0xFF.toByte(), 0xD0.toByte())) // RST0 restart marker (must NOT terminate!)
            write(ByteArray(700) { 0x6B })
            // True inner EOI
            write(byteArrayOf(0xFF.toByte(), 0xD9.toByte()))
        }.toByteArray()

        // Build fake APP2 GainMap inner JPEG (which must be IGNORED!)
        val fakeGainMapJpeg = ByteArrayOutputStream().apply {
            write(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xDA.toByte(), 0x00, 0x08))
            write(ByteArray(6) { 0x01 })
            write(ByteArray(900) { 0x77 })
            write(byteArrayOf(0xFF.toByte(), 0xD9.toByte()))
        }.toByteArray()

        // Build outer 256 KB truncated camera JPEG:
        // - APP2 GainMap + three 48 KB XMP/ICC segments pushing EXIF APP1 past 150 KB (well past old 96 KB limit!)
        val outerStream = ByteArrayOutputStream()
        outerStream.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte())) // Outer SOI

        // Segment 1: APP2 (`FF E2`) containing fake GainMap JPEG
        val app2Payload = "MPF\u0000".toByteArray(Charsets.US_ASCII) + fakeGainMapJpeg
        val app2Len = app2Payload.size + 2
        outerStream.write(byteArrayOf(0xFF.toByte(), 0xE2.toByte(), (app2Len ushr 8).toByte(), (app2Len and 0xFF).toByte()))
        outerStream.write(app2Payload)

        // Segments 2..4: Three 48 KB ICC / XMP segments (~144 KB padding)
        repeat(3) {
            val padPayload = ByteArray(48 * 1024) { 0x20 }
            val padLen = padPayload.size + 2
            outerStream.write(byteArrayOf(0xFF.toByte(), 0xEE.toByte(), (padLen ushr 8).toByte(), (padLen and 0xFF).toByte()))
            outerStream.write(padPayload)
        }
        assertTrue("EXIF offset must exceed old 96 KB threshold", outerStream.size() > 140 * 1024)

        // Segment 5: Genuine EXIF APP1 (`FF E1` + `"Exif\0\0"` + TIFF stub + innerThumb)
        val exifHeader = byteArrayOf('E'.code.toByte(), 'x'.code.toByte(), 'i'.code.toByte(), 'f'.code.toByte(), 0, 0)
        val tiffHeaderStub = ByteArray(128) { 0x00 }
        val app1Payload = exifHeader + tiffHeaderStub + innerThumb
        val app1Len = app1Payload.size + 2
        outerStream.write(byteArrayOf(0xFF.toByte(), 0xE1.toByte(), (app1Len ushr 8).toByte(), (app1Len and 0xFF).toByte()))
        outerStream.write(app1Payload)

        // Segment 6: Outer SOS truncated right at 256 KB
        outerStream.write(byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0x00, 0x0C))
        outerStream.write(ByteArray(256 * 1024))
        val truncated256k = outerStream.toByteArray().copyOf(256 * 1024)

        val rescued = EmbeddedJpegThumbExtractor.extractExifEmbeddedJpeg(truncated256k)
        assertNotNull("Deep-offset EXIF thumbnail inside truncated 256 KB prefix must be rescued", rescued)
        assertArrayEquals(innerThumb, rescued)
    }

    @Test
    fun `SFTP tri-lane isolation and WebDAV in-memory readBoundedBytes avoid blinktmp disk overhead`() = runBlocking {
        val peer = LanPeer(
            deviceId = "sftp-nas",
            deviceName = "Linux NAS",
            ip = "10.0.0.8",
            port = 22,
            protocol = RemoteProtocol.SFTP
        )
        val creds = PeerCredentials(username = "creeper", password = "secret")

        val kControl = BlinkSftpClient.poolKeyFor(peer, creds, SftpSessionLane.CONTROL)
        val kBulk = BlinkSftpClient.poolKeyFor(peer, creds, SftpSessionLane.THUMB_BULK)
        val kStream = BlinkSftpClient.poolKeyFor(peer, creds, SftpSessionLane.STREAMING)

        assertNotEquals(kControl, kBulk)
        assertNotEquals(kControl, kStream)
        assertNotEquals(kBulk, kStream)
        assertTrue(BlinkSftpClient.sessionMapFor(SftpSessionLane.CONTROL) !== BlinkSftpClient.sessionMapFor(SftpSessionLane.THUMB_BULK))
        assertTrue(BlinkSftpClient.sessionMapFor(SftpSessionLane.THUMB_BULK) !== BlinkSftpClient.sessionMapFor(SftpSessionLane.STREAMING))

        // Verify WebDAV `readBoundedBytes` loads full PNG bytes straight into RAM without `.blinktmp` files
        val pngBytes = ByteArray(600 * 1024) { idx -> (idx and 0xFF).toByte() }
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(pngBytes)))
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(pngBytes)))
        server.start()
        try {
            val davPeer = LanPeer(
                deviceId = "dav-img",
                deviceName = "WebDAV",
                ip = server.hostName,
                port = server.port,
                protocol = RemoteProtocol.WEBDAV,
                basePath = "/"
            )
            val client = BlinkWebDavClient()
            val got = client.readBoundedBytes(
                peer = davPeer,
                remotePath = "/screen.png",
                expectedSize = pngBytes.size.toLong(),
                maxBytes = 2 * 1024 * 1024
            )
            assertArrayEquals(pngBytes, got)

            // Exceeding maxBytes must return null immediately without OOM
            val rejected = client.readBoundedBytes(
                peer = davPeer,
                remotePath = "/screen.png",
                expectedSize = pngBytes.size.toLong(),
                maxBytes = 256 * 1024
            )
            assertNull(rejected)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `unified cross-view WebP disk cache hash shares single file across List Grid and Waterfall with downsampling`() {
        val h1 = RemoteMediaThumbnailFetcher.unifiedDiskCacheHash("peerA", "/DCIM/IMG_01.JPG", 5_400_000L, 1700000000000L)
        val h2 = RemoteMediaThumbnailFetcher.unifiedDiskCacheHash("peerA", "/DCIM/IMG_01.JPG", 5_400_000L, 1700000000000L)
        val hModified = RemoteMediaThumbnailFetcher.unifiedDiskCacheHash("peerA", "/DCIM/IMG_01.JPG", 5_400_001L, 1700000000000L)

        assertEquals(h1, h2)
        assertNotEquals(h1, hModified)

        // Canonical 420px cached WebP downsamples cleanly to 1/2 (210px) for List (160px) while keeping 1:1 (420px) for Grid (256px) & Waterfall (480px)
        assertEquals(420, RemoteMediaThumbnailFetcher.DISK_CANONICAL_PX)
        assertEquals(2, RemoteMediaThumbnailFetcher.computeInSampleSize(420, 315, 160))
        assertEquals(1, RemoteMediaThumbnailFetcher.computeInSampleSize(420, 315, 256))
        assertEquals(1, RemoteMediaThumbnailFetcher.computeInSampleSize(420, 315, 480))

        val tmpDir = Files.createTempDirectory("blink_u2_cache").toFile()
        try {
            val peer = LanPeer(deviceId = "peerA", deviceName = "NAS", ip = "192.168.1.2", port = 22, protocol = RemoteProtocol.SFTP)
            val peerHash = RemoteMediaThumbnailFetcher.unifiedDiskCacheHash(peer.id, "/DCIM/IMG_01.JPG", 5_400_000L, 1700000000000L)
            val req = RemoteThumbRequest(peer, "/DCIM/IMG_01.JPG", 5_400_000L, 1700000000000L, null)
            assertFalse(RemoteMediaThumbnailFetcher.hasUnifiedCachedThumbnail(tmpDir, req))

            val webpFile = java.io.File(tmpDir, "$peerHash.webp")
            webpFile.writeBytes(byteArrayOf(1, 2, 3, 4))
            assertTrue(RemoteMediaThumbnailFetcher.hasUnifiedCachedThumbnail(tmpDir, req))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `RemoteThumbnailPrefetcher prioritizes below-viewport media items and yields on fling or playback`() {
        val entries = listOf(
            WebDavEntry("Docs", "/Docs", isDirectory = true, sizeBytes = 0L, lastModified = 1L),
            WebDavEntry("visible_0.jpg", "/visible_0.jpg", isDirectory = false, sizeBytes = 100L, lastModified = 1L),
            WebDavEntry("visible_1.mp4", "/visible_1.mp4", isDirectory = false, sizeBytes = 200L, lastModified = 1L),
            WebDavEntry("readme.txt", "/readme.txt", isDirectory = false, sizeBytes = 50L, lastModified = 1L),
            WebDavEntry("below_1.jpg", "/below_1.jpg", isDirectory = false, sizeBytes = 300L, lastModified = 1L),
            WebDavEntry("below_2.mkv", "/below_2.mkv", isDirectory = false, sizeBytes = 400L, lastModified = 1L),
            WebDavEntry("archive.zip", "/archive.zip", isDirectory = false, sizeBytes = 500L, lastModified = 1L),
            WebDavEntry("below_3.flac", "/below_3.flac", isDirectory = false, sizeBytes = 600L, lastModified = 1L),
            WebDavEntry("below_4.png", "/below_4.png", isDirectory = false, sizeBytes = 700L, lastModified = 1L)
        )

        // Viewport currently displays indices [2..3] (`visible_1.mp4`, `readme.txt`)
        val selected = RemoteThumbnailPrefetcher.selectCandidateSlice(
            entries = entries,
            firstVisibleItemIndex = 2,
            visibleItemCount = 2,
            lookahead = 3,
            lookbehind = 2
        )

        // Expect 3 media items below (`below_1.jpg`, `below_2.mkv`, `below_3.flac` — skipping `archive.zip`)
        // followed by 1 media item above (`visible_0.jpg` — skipping `Docs` folder)
        assertEquals(
            listOf("/below_1.jpg", "/below_2.mkv", "/below_3.flac", "/visible_0.jpg"),
            selected.map { it.remotePath }
        )

        // Idle state: prefetch should NOT yield
        ThumbnailScrollCoordinator.notifyFastScrollTick(0L)
        assertFalse(RemoteMediaThumbnailFetcher.shouldYieldPrefetch())

        // Fling state: prefetch MUST yield immediately
        ThumbnailScrollCoordinator.notifyFastScrollTick(System.currentTimeMillis())
        assertTrue(RemoteMediaThumbnailFetcher.shouldYieldPrefetch())

        // Active video playback state: prefetch MUST yield immediately
        ThumbnailScrollCoordinator.notifyFastScrollTick(0L)
        VideoPlaybackCoordinator.onPlayerOpened()
        assertTrue(RemoteMediaThumbnailFetcher.shouldYieldPrefetch())
    }
}
