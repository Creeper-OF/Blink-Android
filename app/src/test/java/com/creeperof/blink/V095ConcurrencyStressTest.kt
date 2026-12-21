package com.creeperof.blink

import com.creeperof.blink.data.EmbeddedAudioCoverExtractor
import com.creeperof.blink.data.LifoPermitScheduler
import com.creeperof.blink.protocol.BlinkLocalWebDavServer
import com.creeperof.blink.protocol.BlinkWebDavClient
import com.creeperof.blink.protocol.LanPeer
import com.creeperof.blink.protocol.PeerCredentials
import com.creeperof.blink.protocol.PhoneShareConfig
import com.creeperof.blink.protocol.RemoteProtocol
import com.creeperof.blink.protocol.RemoteStreamProxyServer
import com.creeperof.blink.protocol.WebDavXmlParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger

class V095ConcurrencyStressTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun concurrentWebDavPropfindThumbnailsAndProxyTailRangeSeeksUnderLoad(): Unit = runBlocking {
        val shareRoot = tempFolder.newFolder("StressShare")
        val mediaDir = File(shareRoot, "Movies").apply { mkdirs() }

        // Create 20 files including a 1 MB synthetic MP4 with deterministic tail-index signature
        val mp4Size = 1024 * 1024
        val mp4Bytes = ByteArray(mp4Size) { idx -> ((idx * 31 + 17) and 0xFF).toByte() }
        val mp4File = File(mediaDir, "4K_Sample.mp4").apply { writeBytes(mp4Bytes) }
        for (i in 1..15) {
            File(mediaDir, "Poster_$i.png").writeBytes(ByteArray(2048) { (it + i).toByte() })
        }

        val thumbStub = byteArrayOf(
            'R'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), 'F'.code.toByte(),
            8, 0, 0, 0, 'W'.code.toByte(), 'E'.code.toByte(), 'B'.code.toByte(), 'P'.code.toByte()
        )
        val port = ServerSocket(0).use { it.localPort }
        val server = BlinkLocalWebDavServer(
            PhoneShareConfig(
                rootDir = shareRoot,
                shareAlias = "Phone",
                port = port,
                requireAuth = true,
                username = "blink",
                password = "secret",
                thumbGenerator = { f, _ -> if (f.extension == "png") thumbStub else null }
            )
        )
        server.start()
        try {
            val peer = LanPeer(
                deviceName = "StressPeer",
                ip = "127.0.0.1",
                port = port,
                protocol = RemoteProtocol.WEBDAV,
                requireAuth = true
            )
            val creds = PeerCredentials("blink", "secret")
            val davClient = BlinkWebDavClient()
            BlinkWebDavClient.serverThumbCapabilities.remove(peer.baseUrl)

            val proxyUrl = RemoteStreamProxyServer.registerStream(
                peer = peer,
                remotePath = "/Phone/Movies/${mp4File.name}",
                fileName = mp4File.name,
                sizeBytes = -1L, // Force dynamic Content-Length discovery under concurrency!
                credentials = creds
            )

            // Fire 36 concurrent mixed tasks: 12 directory listings, 12 ?blink_thumb fetches, 12 tail/mid Range seeks!
            val jobs = (0 until 36).map { idx ->
                async(Dispatchers.IO) {
                    when (idx % 3) {
                        0 -> {
                            val list = davClient.listDirectory(peer, "/Phone/Movies", creds)
                            assertEquals(16, list.size)
                        }
                        1 -> {
                            val pIdx = (idx % 15) + 1
                            val tb = davClient.fetchServerThumbnailBytes(peer, "/Phone/Movies/Poster_$pIdx.png", 256, creds)
                            assertNotNull(tb)
                            assertArrayEquals(thumbStub, tb)
                        }
                        else -> {
                            // Tail moov seek (last 32 KB) or mid-file seek through RemoteStreamProxyServer!
                            val tailLen = 32 * 1024
                            val start = mp4Size - tailLen
                            val req = Request.Builder()
                                .url(proxyUrl)
                                .get()
                                .header("Range", "bytes=$start-${mp4Size - 1}")
                                .build()
                            BlinkWebDavClient.sharedStreamingHttpClient.newCall(req).execute().use { resp ->
                                assertEquals(206, resp.code)
                                val got = resp.body!!.bytes()
                                assertEquals(tailLen, got.size)
                                assertArrayEquals(mp4Bytes.copyOfRange(start, mp4Size), got)
                            }
                        }
                    }
                }
            }
            jobs.awaitAll()
            Unit
        } finally {
            server.stop()
        }
    }

    @Test
    fun lifoCancellationStormNeverLeaksPermitsOrDeadlocks(): Unit = runBlocking {
        val scheduler = LifoPermitScheduler(maxPermits = 3)
        val completed = AtomicInteger(0)

        val jobs = (1..60).map { i ->
            launch(Dispatchers.Default) {
                scheduler.withPermit {
                    delay(8L)
                    completed.incrementAndGet()
                }
            }
        }
        delay(12L)
        // Cancel every even-indexed job mid-flight / mid-queue to simulate rapid fling scrolling
        jobs.forEachIndexed { idx, job ->
            if (idx % 2 == 0) job.cancel()
        }
        jobs.forEach { it.join() }

        assertEquals(0, scheduler.activeCount())
        assertEquals(0, scheduler.queuedCount())
        assertTrue(completed.get() >= 25)
    }

    @Test
    fun malformedAudioHeadersAndTruncatedXmlReturnCleanlyWithoutCrashing() {
        // Truncated / corrupt ID3v2 and FLAC buffers must return null safely without IndexOutOfBoundsException
        assertNull(EmbeddedAudioCoverExtractor.extractCoverImageBytes(ByteArray(0)))
        assertNull(EmbeddedAudioCoverExtractor.extractCoverImageBytes("ID3\u0003\u0000\u0000\u007f\u007f\u007f\u007fAPIC".toByteArray()))
        assertNull(EmbeddedAudioCoverExtractor.extractCoverImageBytes("fLaC\u0086\u0000\u00ff\u00ffshort".toByteArray(Charsets.ISO_8859_1)))

        // Empty / whitespace WebDAV XML returns emptyList cleanly
        assertTrue(WebDavXmlParser.parsePropfindResponse("   ", "/").isEmpty())
    }
}
