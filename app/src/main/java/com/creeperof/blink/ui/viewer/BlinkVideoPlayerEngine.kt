package com.creeperof.blink.ui.viewer

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.video.VideoRendererEventListener
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.mp4.Mp4Extractor
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.extractor.ts.TsExtractor
import com.creeperof.blink.protocol.BlinkWebDavClient
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegAudioRenderer
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegVideoRenderer
import kotlinx.coroutines.delay
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * Coordinates hardware MediaCodec & remote NAS bandwidth between active video playback and
 * background folder thumbnail generation so thumbnail retrievers never starve ExoPlayer.
 */
object VideoPlaybackCoordinator {
    private val activePlayers = AtomicInteger(0)
    private val wifiLockGuard = Any()
    private var playbackWifiLock: WifiManager.WifiLock? = null

    val isPlaybackActive: Boolean
        get() = activePlayers.get() > 0

    internal val activePlayerCount: Int
        get() = activePlayers.get()

    @Suppress("DEPRECATION")
    fun onPlayerOpened(context: Context? = null) {
        val count = activePlayers.incrementAndGet()
        if (count >= 1 && context != null) {
            synchronized(wifiLockGuard) {
                if (playbackWifiLock?.isHeld != true) {
                    runCatching {
                        val appCtx = context.applicationContext
                        val wm = appCtx.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                        if (wm != null) {
                            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                            } else {
                                WifiManager.WIFI_MODE_FULL_HIGH_PERF
                            }
                            playbackWifiLock = wm.createWifiLock(mode, "blink:video_playback_low_latency").apply {
                                setReferenceCounted(false)
                                acquire()
                            }
                        }
                    }
                }
            }
        }
    }

    fun onPlayerClosed() {
        val remaining = activePlayers.updateAndGet { cur -> (cur - 1).coerceAtLeast(0) }
        if (remaining == 0) {
            synchronized(wifiLockGuard) {
                runCatching {
                    if (playbackWifiLock?.isHeld == true) {
                        playbackWifiLock?.release()
                    }
                }
                playbackWifiLock = null
            }
        }
    }

    suspend fun waitUntilPlaybackIdle(maxWaitMs: Long = 15_000L) {
        var waited = 0L
        while (isPlaybackActive && waited < maxWaitMs) {
            delay(250L)
            waited += 250L
        }
    }
}

enum class PlayerDecodeMode(val badgeLabel: String, val hudDescription: String) {
    HW_PLUS("硬解+", "硬解优先 + FFmpeg 软解兜底"),
    SW_FFMPEG("软解", "FFmpeg 软解优先（高兼容模式）");

    fun toggled(): PlayerDecodeMode = if (this == HW_PLUS) SW_FFMPEG else HW_PLUS
}

enum class DecodeFallbackAction {
    NONE,
    RETRY_HW_VIDEO_SW_AUDIO,
    FALLBACK_FULL_SOFTWARE
}

/**
 * Hybrid Hardware + FFmpeg (`libavcodec` + `libswscale` + `libswresample`) RenderersFactory:
 * - `HW_PLUS`: tries hardware MediaCodec first with `enableDecoderFallback = true`, Dolby Vision
 *   -> HEVC base-layer fallback, and FFmpeg video/audio extension renderers (`MODE_ON`).
 *   When `preferSoftwareAudio = true`, places `FfmpegAudioRenderer` ahead of hardware audio codecs
 *   while keeping hardware `MediaCodecVideoRenderer` active for 4K/8K video!
 * - `SW_FFMPEG`: places `FfmpegVideoRenderer` & `FfmpegAudioRenderer` ahead of hardware MediaCodec
 *   (`MODE_PREFER`) and prioritizes Google software `c2.android.*` codecs over vendor hardware.
 */
@OptIn(UnstableApi::class)
class BlinkMediaRenderersFactory(
    context: Context,
    private val decodeMode: PlayerDecodeMode,
    private val preferSoftwareAudio: Boolean = false
) : DefaultRenderersFactory(context) {

    init {
        setEnableDecoderFallback(true)
        setAllowedVideoJoiningTimeMs(5_000L)
        setExtensionRendererMode(
            if (decodeMode == PlayerDecodeMode.SW_FFMPEG) {
                EXTENSION_RENDERER_MODE_PREFER
            } else {
                EXTENSION_RENDERER_MODE_ON
            }
        )
        setMediaCodecSelector(buildMediaCodecSelector(decodeMode))
    }

    override fun buildVideoRenderers(
        context: Context,
        extensionRendererMode: Int,
        mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean,
        eventHandler: Handler,
        eventListener: VideoRendererEventListener,
        allowedVideoJoiningTimeMs: Long,
        out: ArrayList<Renderer>
    ) {
        super.buildVideoRenderers(
            context,
            extensionRendererMode,
            mediaCodecSelector,
            enableDecoderFallback,
            eventHandler,
            eventListener,
            allowedVideoJoiningTimeMs,
            out
        )
        if (extensionRendererMode == EXTENSION_RENDERER_MODE_OFF) return

        var insertionIndex = out.size
        if (extensionRendererMode == EXTENSION_RENDERER_MODE_PREFER && insertionIndex > 0) {
            insertionIndex--
        }
        runCatching {
            val ffmpegVideo = FfmpegVideoRenderer(
                allowedVideoJoiningTimeMs,
                eventHandler,
                eventListener,
                MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY
            )
            out.add(insertionIndex, ffmpegVideo)
        }
    }

    override fun buildAudioRenderers(
        context: Context,
        extensionRendererMode: Int,
        mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean,
        audioSink: AudioSink,
        eventHandler: Handler,
        eventListener: AudioRendererEventListener,
        out: ArrayList<Renderer>
    ) {
        super.buildAudioRenderers(
            context,
            extensionRendererMode,
            mediaCodecSelector,
            enableDecoderFallback,
            audioSink,
            eventHandler,
            eventListener,
            out
        )
        if (extensionRendererMode == EXTENSION_RENDERER_MODE_OFF) return

        val preferSwAudio = extensionRendererMode == EXTENSION_RENDERER_MODE_PREFER || preferSoftwareAudio
        var insertionIndex = out.size
        if (preferSwAudio && insertionIndex > 0) {
            insertionIndex = 0
        }
        runCatching {
            val ffmpegAudio = FfmpegAudioRenderer(eventHandler, eventListener, audioSink)
            out.add(insertionIndex, ffmpegAudio)
        }
    }

    companion object {
        private fun buildMediaCodecSelector(mode: PlayerDecodeMode): MediaCodecSelector {
            return MediaCodecSelector { mimeType, requiresSecureDecoder, requiresTunnelingDecoder ->
                var decoders = MediaCodecSelector.DEFAULT.getDecoderInfos(
                    mimeType,
                    requiresSecureDecoder,
                    requiresTunnelingDecoder
                )
                // Fallback Dolby Vision to HEVC (H.265) base-layer decoders on non-DV devices
                if (decoders.isEmpty() && mimeType.equals(MimeTypes.VIDEO_DOLBY_VISION, ignoreCase = true)) {
                    decoders = MediaCodecSelector.DEFAULT.getDecoderInfos(
                        MimeTypes.VIDEO_H265,
                        requiresSecureDecoder,
                        requiresTunnelingDecoder
                    )
                }
                if (mode == PlayerDecodeMode.SW_FFMPEG && decoders.size > 1) {
                    decoders.sortedByDescending { info -> isGoogleSoftwareCodec(info) }
                } else {
                    decoders
                }
            }
        }

        private fun isGoogleSoftwareCodec(info: MediaCodecInfo): Boolean {
            if (info.softwareOnly) return true
            val name = info.name.lowercase(Locale.ROOT)
            return name.startsWith("c2.android.") ||
                name.startsWith("omx.google.") ||
                name.contains(".sw.")
        }
    }
}

object BlinkVideoPlayerEngine {

    private val AUDIO_ONLY_ERROR_CODES = setOf(
        PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
        PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED
    )

    private val AUTO_SW_FALLBACK_ERROR_CODES = setOf(
        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
        PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
        PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
        PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED
    )

    fun shouldAutoFallbackToSoftware(currentMode: PlayerDecodeMode, errorCode: Int): Boolean {
        return currentMode == PlayerDecodeMode.HW_PLUS && errorCode in AUTO_SW_FALLBACK_ERROR_CODES
    }

    /**
     * Decouples audio-track decoder failures from video hardware decoding:
     * if only the audio renderer failed while in `HW_PLUS` and `preferSoftwareAudio` is not yet set,
     * switches audio to `FfmpegAudioRenderer` while keeping hardware `MediaCodecVideoRenderer`!
     */
    @OptIn(UnstableApi::class)
    fun resolveFallbackAction(
        currentMode: PlayerDecodeMode,
        preferSoftwareAudio: Boolean,
        errorCode: Int,
        isAudioTrackFailure: Boolean = false
    ): DecodeFallbackAction {
        if (currentMode != PlayerDecodeMode.HW_PLUS) return DecodeFallbackAction.NONE
        if (errorCode !in AUTO_SW_FALLBACK_ERROR_CODES) return DecodeFallbackAction.NONE
        if (!preferSoftwareAudio && (isAudioTrackFailure || errorCode in AUDIO_ONLY_ERROR_CODES)) {
            return DecodeFallbackAction.RETRY_HW_VIDEO_SW_AUDIO
        }
        return DecodeFallbackAction.FALLBACK_FULL_SOFTWARE
    }

    @OptIn(UnstableApi::class)
    fun isAudioRendererException(error: PlaybackException): Boolean {
        if (error.errorCode in AUDIO_ONLY_ERROR_CODES) return true
        val exoErr = error as? ExoPlaybackException ?: return false
        if (exoErr.type != ExoPlaybackException.TYPE_RENDERER) return false
        val mime = exoErr.rendererFormat?.sampleMimeType.orEmpty()
        if (mime.startsWith("audio/", ignoreCase = true)) return true
        return exoErr.rendererName?.contains("Audio", ignoreCase = true) == true
    }

    fun formatPlaybackErrorMessage(
        errorCode: Int,
        errorCodeName: String,
        causeMessage: String?,
        decodeMode: PlayerDecodeMode
    ): String {
        val cleanDetail = causeMessage?.lineSequence()?.firstOrNull()?.trim()?.take(96).orEmpty()
        val detailSuffix = if (cleanDetail.isNotEmpty()) "\n详情：$cleanDetail" else ""
        return when (errorCode) {
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
            PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND ->
                "远端或本地视频读取失败（$errorCodeName）：请确认远端连接在线、账号权限有效且文件仍存在。$detailSuffix"

            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ->
                "网络流连接超时或中断（$errorCodeName）：请检查局域网 / 云端连接后重试。$detailSuffix"

            in 2000..2999 ->
                "视频数据读取中断（$errorCodeName）：存储或网络流无法继续读取。$detailSuffix"

            PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ->
                "视频容器封装异常或文件未传输完整（$errorCodeName）。$detailSuffix"

            else -> {
                val modeTag = decodeMode.badgeLabel
                "解码播放失败 [$modeTag]（$errorCodeName）：可尝试切换软/硬解或使用外部播放器打开。$detailSuffix"
            }
        }
    }

    @OptIn(UnstableApi::class)
    fun createExoPlayer(
        context: Context,
        item: MediaViewerPayload,
        decodeMode: PlayerDecodeMode,
        preferSoftwareAudio: Boolean = false
    ): ExoPlayer {
        val httpClient = if (item.allowSelfSigned || item.remotePeer?.allowSelfSigned == true) {
            BlinkWebDavClient.sharedSelfSignedStreamingHttpClient
        } else {
            BlinkWebDavClient.sharedStreamingHttpClient
        }
        val okHttpFactory = OkHttpDataSource.Factory(httpClient)
        if (!item.authHeader.isNullOrBlank()) {
            okHttpFactory.setDefaultRequestProperties(mapOf("Authorization" to item.authHeader))
        }
        val unifiedDataSourceFactory = DefaultDataSource.Factory(context, okHttpFactory)

        val extractorsFactory = DefaultExtractorsFactory()
            .setConstantBitrateSeekingEnabled(true)
            .setConstantBitrateSeekingAlwaysEnabled(true)
            .setMp4ExtractorFlags(Mp4Extractor.FLAG_WORKAROUND_IGNORE_EDIT_LISTS)
            .setTsExtractorFlags(
                DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES or
                    DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS
            )
            .setTsExtractorTimestampSearchBytes(1500 * TsExtractor.TS_PACKET_SIZE)

        val mediaSourceFactory = DefaultMediaSourceFactory(unifiedDataSourceFactory, extractorsFactory)
            .setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy(/* minimumLoadableRetryCount = */ 4))

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ 15_000,
                /* maxBufferMs = */ 50_000,
                /* bufferForPlaybackMs = */ 1_200,
                /* bufferForPlaybackAfterRebufferMs = */ 2_500
            )
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()

        val trackSelector = DefaultTrackSelector(context).apply {
            setParameters(
                buildUponParameters()
                    .setExceedVideoConstraintsIfNecessary(true)
                    .setExceedRendererCapabilitiesIfNecessary(true)
                    .setExceedAudioConstraintsIfNecessary(true)
            )
        }

        val renderersFactory = BlinkMediaRenderersFactory(
            context = context,
            decodeMode = decodeMode,
            preferSoftwareAudio = preferSoftwareAudio
        )

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()

        return ExoPlayer.Builder(context, renderersFactory)
            .setTrackSelector(trackSelector)
            .setMediaSourceFactory(mediaSourceFactory)
            .setLoadControl(loadControl)
            .setAudioAttributes(audioAttributes, /* handleAudioFocus = */ true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
    }
}
