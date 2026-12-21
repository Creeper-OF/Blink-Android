package com.creeperof.blink.protocol

import androidx.media3.common.PlaybackException
import com.creeperof.blink.ui.viewer.BlinkVideoPlayerEngine
import com.creeperof.blink.ui.viewer.PlayerDecodeMode
import com.creeperof.blink.ui.viewer.VideoPlaybackCoordinator
import okhttp3.Request
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Proxy
import java.net.URI

class VideoPlaybackAndStreamingTest {

    @Test
    fun loopbackProxySelector_neverRoutesLocalhostStreamProxyThroughSystemProxy() {
        assertTrue(LanNetworkUtils.isLoopbackHost("127.0.0.1"))
        assertTrue(LanNetworkUtils.isLoopbackHost("127.0.1.1"))
        assertTrue(LanNetworkUtils.isLoopbackHost("localhost"))
        assertTrue(LanNetworkUtils.isLoopbackHost("::1"))
        assertTrue(LanNetworkUtils.isLoopbackHost("[::1]"))
        assertFalse(LanNetworkUtils.isLoopbackHost("192.168.1.10"))

        val proxies = LanNetworkUtils.lanAwareProxySelector.select(URI("http://127.0.0.1:41235/stream/abc/movie.mkv"))
        assertEquals(listOf(Proxy.NO_PROXY), proxies)
    }

    @Test
    fun remoteStreamProxy_deterministicTokensRemainValidAcrossHundredsOfRegistrations() {
        val peer = LanPeer(
            deviceName = "Home-NAS",
            ip = "192.168.1.88",
            port = 52440,
            protocol = RemoteProtocol.WEBDAV,
            deviceId = "nas-001"
        )
        val creds = PeerCredentials("blink", "secret")

        val urlA1 = RemoteStreamProxyServer.registerStream(peer, "/Videos/ep01.mkv", "ep01.mkv", 1024L, creds)
        val urlA2 = RemoteStreamProxyServer.registerStream(peer, "/Videos/ep01.mkv", "ep01.mkv", 1024L, creds)
        assertEquals("Identical stream registrations must reuse deterministic token", urlA1, urlA2)

        // Register > 300 distinct streams and ensure an active test stream still serves 206 Partial Content cleanly
        val samplePayload = ByteArray(4096) { idx -> (idx % 251).toByte() }
        val activeTestUrl = RemoteStreamProxyServer.registerLocalBytesForTest("clip_4k_hevc.mp4", samplePayload)
        for (i in 1..350) {
            RemoteStreamProxyServer.registerStream(peer, "/Videos/batch_$i.mp4", "batch_$i.mp4", i * 1000L, creds)
        }

        val req = Request.Builder()
            .url(activeTestUrl)
            .header("Range", "bytes=500-899")
            .get()
            .build()
        BlinkWebDavClient.sharedStreamingHttpClient.newCall(req).execute().use { resp ->
            assertEquals(206, resp.code)
            assertEquals("video/mp4", resp.header("Content-Type"))
            assertEquals("bytes 500-899/4096", resp.header("Content-Range"))
            val bodyBytes = resp.body!!.bytes()
            assertEquals(400, bodyBytes.size)
            assertArrayEquals(samplePayload.copyOfRange(500, 900), bodyBytes)
        }
    }

    @Test
    fun remoteStreamProxy_parsesContentRangeAndUnknownLengthRangesCleanly() {
        assertEquals(987_654_321L, RemoteStreamProxyServer.parseTotalFromContentRange("bytes 0-0/987654321"))
        assertEquals(-1L, RemoteStreamProxyServer.parseTotalFromContentRange("bytes 0-100/*"))
        assertEquals(-1L, RemoteStreamProxyServer.parseTotalFromContentRange(null))

        val (s1, e1, p1) = RemoteStreamProxyServer.parseRange("bytes=1048576-", totalLength = 2_000_000L)
        assertEquals(1048576L, s1)
        assertEquals(1999999L, e1)
        assertTrue(p1)

        // When totalLength is initially unknown (0L), non-zero start offset is still preserved for upstream Range forwarding
        val (s2, _, p2) = RemoteStreamProxyServer.parseRange("bytes=65536-", totalLength = 0L)
        assertEquals(65536L, s2)
        assertTrue(p2)
    }

    @Test
    fun playerEngine_autoSwitchesFromHwPlusToSwFfmpegOnDecoderOrAudioSinkFailuresOnlyOnce() {
        val decoderErrors = listOf(
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
            PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
            PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED
        )
        for (code in decoderErrors) {
            assertTrue(
                "HW_PLUS must auto-fallback on errorCode=$code",
                BlinkVideoPlayerEngine.shouldAutoFallbackToSoftware(PlayerDecodeMode.HW_PLUS, code)
            )
            assertFalse(
                "SW_FFMPEG must not infinite-loop on errorCode=$code",
                BlinkVideoPlayerEngine.shouldAutoFallbackToSoftware(PlayerDecodeMode.SW_FFMPEG, code)
            )
        }

        // Pure network timeout must not falsely trigger software decode switch
        assertFalse(
            BlinkVideoPlayerEngine.shouldAutoFallbackToSoftware(
                PlayerDecodeMode.HW_PLUS,
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
            )
        )
    }

    @Test
    fun playbackCoordinator_tracksActivePlayerReferenceCountCleanly() {
        while (VideoPlaybackCoordinator.isPlaybackActive) {
            VideoPlaybackCoordinator.onPlayerClosed()
        }
        assertFalse(VideoPlaybackCoordinator.isPlaybackActive)
        VideoPlaybackCoordinator.onPlayerOpened()
        assertTrue(VideoPlaybackCoordinator.isPlaybackActive)
        VideoPlaybackCoordinator.onPlayerClosed()
        assertFalse(VideoPlaybackCoordinator.isPlaybackActive)
    }
}
