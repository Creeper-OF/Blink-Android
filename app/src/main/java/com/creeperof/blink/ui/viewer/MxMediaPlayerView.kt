package com.creeperof.blink.ui.viewer

import android.app.Activity
import android.content.Context
import android.content.pm.ActivityInfo
import android.media.AudioManager
import android.net.Uri
import android.view.ViewGroup
import android.view.WindowManager
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.AspectRatio
import androidx.compose.material.icons.rounded.Brightness6
import androidx.compose.material.icons.rounded.FastForward
import androidx.compose.material.icons.rounded.FastRewind
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.ScreenRotation
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material.icons.rounded.Subtitles
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

private object PlaybackPositionCache {
    val positions = ConcurrentHashMap<String, Long>()
}

@OptIn(UnstableApi::class)
private enum class MxScaleMode(val label: String, val resizeMode: Int) {
    FIT("适应", AspectRatioFrameLayout.RESIZE_MODE_FIT),
    ZOOM("铺满", AspectRatioFrameLayout.RESIZE_MODE_ZOOM),
    FILL("拉伸", AspectRatioFrameLayout.RESIZE_MODE_FILL);

    fun next(): MxScaleMode = entries[(ordinal + 1) % entries.size]
}

private data class TrackOption(
    val label: String,
    val groupIndex: Int,
    val trackIndex: Int,
    val selected: Boolean
)

/**
 * Bilibili-style 3-layer video progress bar (`v0.9.9`):
 * - Layer 1 (Base): Dark translucent unbuffered track (`White 22%`)
 * - Layer 2 (Buffer): Gray-white semi-transparent buffered track (`#E5E7EB 62%`)
 * - Layer 3 (Played): Primary accent played track + expanding white thumb with touch halo
 * - Operates on full-duration `[0.0 .. 1.0]` macro percentage, completely decoupled from
 *   the screen's `9.dp = 1s` fine horizontal swipe gesture!
 */
@Composable
private fun BiliBufferedSeekBar(
    playedFraction: Float,
    bufferedFraction: Float,
    isHighlighted: Boolean,
    activeColor: Color,
    onScrubFractionChange: (Float) -> Unit,
    onScrubFinished: () -> Unit,
    modifier: Modifier = Modifier
) {
    var isDraggingBar by remember { mutableStateOf(false) }
    val expanded = isDraggingBar || isHighlighted
    val trackHeight by animateDpAsState(targetValue = if (expanded) 6.dp else 3.5.dp, label = "bili_track_h")
    val thumbRadius by animateDpAsState(targetValue = if (expanded) 8.dp else 5.5.dp, label = "bili_thumb_r")

    Canvas(
        modifier = modifier
            .height(32.dp)
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    val widthPx = size.width.toFloat().coerceAtLeast(1f)
                    val padPx = 8.dp.toPx()
                    val usableWidth = (widthPx - padPx * 2f).coerceAtLeast(1f)

                    fun xToFraction(x: Float): Float = ((x - padPx) / usableWidth).coerceIn(0f, 1f)

                    isDraggingBar = true
                    onScrubFractionChange(xToFraction(down.position.x))
                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val activePointer = event.changes.firstOrNull { it.id == down.id }
                                ?: event.changes.firstOrNull { it.pressed }
                            if (activePointer == null || !activePointer.pressed) {
                                activePointer?.consume()
                                break
                            }
                            onScrubFractionChange(xToFraction(activePointer.position.x))
                            activePointer.consume()
                        }
                    } finally {
                        isDraggingBar = false
                        onScrubFinished()
                    }
                }
            }
    ) {
        val padPx = 8.dp.toPx()
        val trackW = (size.width - padPx * 2f).coerceAtLeast(1f)
        val trackH = trackHeight.toPx()
        val topY = (size.height - trackH) / 2f
        val corner = CornerRadius(trackH / 2f, trackH / 2f)

        // 1. Base unbuffered track
        drawRoundRect(
            color = Color.White.copy(alpha = 0.22f),
            topLeft = Offset(padPx, topY),
            size = Size(trackW, trackH),
            cornerRadius = corner
        )

        // 2. Gray-white semi-transparent buffered track (`bufferedPosition`)
        val bufW = (trackW * bufferedFraction.coerceIn(0f, 1f))
        if (bufW > 0.5f) {
            drawRoundRect(
                color = Color(0xFFE5E7EB).copy(alpha = 0.62f),
                topLeft = Offset(padPx, topY),
                size = Size(bufW, trackH),
                cornerRadius = corner
            )
        }

        // 3. Played / preview active track
        val clampedPlayed = playedFraction.coerceIn(0f, 1f)
        val playedW = trackW * clampedPlayed
        if (playedW > 0.5f) {
            drawRoundRect(
                color = activeColor,
                topLeft = Offset(padPx, topY),
                size = Size(playedW, trackH),
                cornerRadius = corner
            )
        }

        // 4. Thumb + active halo
        val thumbCenter = Offset(padPx + playedW, size.height / 2f)
        val rPx = thumbRadius.toPx()
        if (expanded) {
            drawCircle(
                color = activeColor.copy(alpha = 0.30f),
                radius = rPx * 1.65f,
                center = thumbCenter
            )
        }
        drawCircle(
            color = Color.White,
            radius = rPx,
            center = thumbCenter
        )
    }
}

/**
 * Bilibili-style bottom-edge `2.5.dp` mini progress + gray-white buffered strip shown when
 * full player controls auto-hide during immersive playback.
 */
@Composable
private fun BiliMiniBottomProgressStrip(
    playedFraction: Float,
    bufferedFraction: Float,
    activeColor: Color,
    modifier: Modifier = Modifier
) {
    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(2.5.dp)
    ) {
        val w = size.width
        val h = size.height
        drawRect(color = Color.White.copy(alpha = 0.14f), size = Size(w, h))
        val bufW = w * bufferedFraction.coerceIn(0f, 1f)
        if (bufW > 0.5f) {
            drawRect(color = Color(0xFFE5E7EB).copy(alpha = 0.54f), size = Size(bufW, h))
        }
        val playW = w * playedFraction.coerceIn(0f, 1f)
        if (playW > 0.5f) {
            drawRect(color = activeColor.copy(alpha = 0.92f), size = Size(playW, h))
        }
    }
}

@OptIn(UnstableApi::class)
@Composable
fun MxMediaPlayerView(
    payload: MediaViewerPayload,
    onOpenExternal: (MediaViewerPayload) -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val activity = context as? Activity
    val density = LocalDensity.current.density

    val playlist = remember(payload) {
        if (payload.galleryItems.isNotEmpty()) payload.galleryItems else listOf(payload)
    }
    var currentIndex by remember(payload) {
        mutableIntStateOf(payload.initialIndex.coerceIn(0, (playlist.size - 1).coerceAtLeast(0)))
    }
    val currentItem = playlist[currentIndex.coerceIn(0, playlist.lastIndex)]
    val mediaKey = currentItem.localFile?.absolutePath ?: currentItem.remoteUrl ?: currentItem.title

    var decodeMode by remember(currentItem) { mutableStateOf(PlayerDecodeMode.HW_PLUS) }
    var preferSoftwareAudio by remember(currentItem) { mutableStateOf(false) }
    var retryNonce by remember(currentItem) { mutableIntStateOf(0) }

    var controlsVisible by remember { mutableStateOf(true) }
    var isLocked by remember { mutableStateOf(false) }
    var isPlaying by remember { mutableStateOf(true) }
    var isBuffering by remember { mutableStateOf(true) }
    var durationMs by remember(currentItem) { mutableLongStateOf(0L) }
    var livePositionMs by remember(currentItem) { mutableLongStateOf(0L) }
    var previewPositionMs by remember(currentItem) { mutableLongStateOf(0L) }
    var bufferedPositionMs by remember(currentItem) { mutableLongStateOf(0L) }

    var isBarScrubbing by remember { mutableStateOf(false) }
    var isGestureSeeking by remember { mutableStateOf(false) }
    var isGestureDragging by remember { mutableStateOf(false) }
    var isSeekCancelledBySwipeUp by remember { mutableStateOf(false) }
    var fineSeekDeltaSec by remember { mutableLongStateOf(0L) }

    val isAnyScrubbing = isBarScrubbing || isGestureSeeking
    val displayPositionMs = if (isAnyScrubbing && !isSeekCancelledBySwipeUp) previewPositionMs else livePositionMs

    var speed by remember { mutableFloatStateOf(1.0f) }
    var isTempBoost by remember { mutableStateOf(false) }
    var scaleMode by remember { mutableStateOf(MxScaleMode.FIT) }
    var isLandscape by remember { mutableStateOf(false) }
    var errorText by remember(currentItem, decodeMode, preferSoftwareAudio, retryNonce) { mutableStateOf<String?>(null) }
    var hudText by remember { mutableStateOf<String?>(null) }
    var hudType by remember { mutableStateOf(BiliGestureMode.NONE) }
    var showTracksDialog by remember { mutableStateOf(false) }
    var containerSize by remember { mutableStateOf(IntSize.Zero) }
    var clockText by remember { mutableStateOf(formatClockNow()) }

    DisposableEffect(Unit) {
        VideoPlaybackCoordinator.onPlayerOpened(context)
        onDispose {
            VideoPlaybackCoordinator.onPlayerClosed()
        }
    }

    DisposableEffect(activity) {
        val window = activity?.window
        if (window != null) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            val controller = WindowCompat.getInsetsController(window, window.decorView)
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        }
        onDispose {
            if (window != null) {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                val controller = WindowCompat.getInsetsController(window, window.decorView)
                controller.show(WindowInsetsCompat.Type.systemBars())
            }
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    var activePlayer by remember { mutableStateOf<ExoPlayer?>(null) }

    DisposableEffect(currentItem, decodeMode, preferSoftwareAudio, retryNonce) {
        errorText = null
        isBuffering = true
        val created = BlinkVideoPlayerEngine.createExoPlayer(
            context = context,
            item = currentItem,
            decodeMode = decodeMode,
            preferSoftwareAudio = preferSoftwareAudio
        ).apply {
            addListener(object : Player.Listener {
                override fun onIsPlayingChanged(playing: Boolean) {
                    isPlaying = playing
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    isBuffering = playbackState == Player.STATE_BUFFERING
                    bufferedPositionMs = bufferedPosition.coerceAtLeast(0L)
                    if (playbackState == Player.STATE_READY) {
                        durationMs = duration.coerceAtLeast(0L)
                        errorText = null
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    val action = BlinkVideoPlayerEngine.resolveFallbackAction(
                        currentMode = decodeMode,
                        preferSoftwareAudio = preferSoftwareAudio,
                        errorCode = error.errorCode,
                        isAudioTrackFailure = BlinkVideoPlayerEngine.isAudioRendererException(error)
                    )
                    when (action) {
                        DecodeFallbackAction.RETRY_HW_VIDEO_SW_AUDIO -> {
                            val resumePos = currentPosition.coerceAtLeast(livePositionMs)
                            if (resumePos > 0L) {
                                PlaybackPositionCache.positions[mediaKey] = resumePos
                            }
                            errorText = null
                            isBuffering = true
                            preferSoftwareAudio = true
                            hudType = BiliGestureMode.NONE
                            hudText = "音轨已切 FFmpeg 软解，视频保持硬解+"
                            return
                        }
                        DecodeFallbackAction.FALLBACK_FULL_SOFTWARE -> {
                            val resumePos = currentPosition.coerceAtLeast(livePositionMs)
                            if (resumePos > 0L) {
                                PlaybackPositionCache.positions[mediaKey] = resumePos
                            }
                            errorText = null
                            isBuffering = true
                            preferSoftwareAudio = false
                            decodeMode = PlayerDecodeMode.SW_FFMPEG
                            hudType = BiliGestureMode.NONE
                            hudText = "硬解受限，已自动切换 FFmpeg 软解"
                            return
                        }
                        DecodeFallbackAction.NONE -> Unit
                    }
                    isBuffering = false
                    errorText = BlinkVideoPlayerEngine.formatPlaybackErrorMessage(
                        errorCode = error.errorCode,
                        errorCodeName = error.errorCodeName,
                        causeMessage = error.cause?.message ?: error.message,
                        decodeMode = decodeMode
                    )
                }
            })

            val uri = currentItem.localFile?.let { Uri.fromFile(it) } ?: Uri.parse(currentItem.remoteUrl)
            val mediaItemBuilder = MediaItem.Builder().setUri(uri)
            if (currentItem.externalSubtitles.isNotEmpty()) {
                val subConfigs = currentItem.externalSubtitles.map { sub ->
                    MediaItem.SubtitleConfiguration.Builder(Uri.parse(sub.uri))
                        .setMimeType(sub.mimeType)
                        .setLabel(sub.label)
                        .setSelectionFlags(if (sub.isDefault) C.SELECTION_FLAG_DEFAULT else 0)
                        .build()
                }
                mediaItemBuilder.setSubtitleConfigurations(subConfigs)
            }
            setMediaItem(mediaItemBuilder.build())
            val savedPos = PlaybackPositionCache.positions[mediaKey] ?: 0L
            if (savedPos > 1_000L) seekTo(savedPos)
            playbackParameters = PlaybackParameters(speed)
            prepare()
            playWhenReady = true
        }
        activePlayer = created

        onDispose {
            val pos = created.currentPosition
            val dur = created.duration
            if (dur > 0L && pos > 1_500L && pos < dur - 4_000L) {
                PlaybackPositionCache.positions[mediaKey] = pos
            } else if (dur > 0L && pos >= dur - 4_000L) {
                PlaybackPositionCache.positions.remove(mediaKey)
            }
            if (activePlayer === created) {
                activePlayer = null
            }
            runCatching { created.clearVideoSurface() }
            runCatching { created.release() }
        }
    }

    // 200ms responsive sync for playback position AND secondary buffered headway
    LaunchedEffect(activePlayer) {
        val player = activePlayer ?: return@LaunchedEffect
        var tick = 0
        while (isActive) {
            livePositionMs = player.currentPosition.coerceAtLeast(0L)
            bufferedPositionMs = player.bufferedPosition.coerceAtLeast(0L)
            val d = player.duration
            if (d > 0L) durationMs = d
            if (!isAnyScrubbing) {
                previewPositionMs = livePositionMs
            }
            if (tick % 5 == 0) {
                clockText = formatClockNow()
            }
            tick++
            delay(200L)
        }
    }

    LaunchedEffect(controlsVisible, isPlaying, isAnyScrubbing, isLocked) {
        if (controlsVisible && isPlaying && !isAnyScrubbing && !isLocked) {
            delay(3500L)
            controlsVisible = false
        }
    }

    LaunchedEffect(hudText, hudType, isBarScrubbing) {
        if (hudText != null && hudType == BiliGestureMode.NONE && !isBarScrubbing) {
            delay(1200L)
            hudText = null
        }
    }

    val (playedFraction, bufferedFraction) = BiliPlayerGestureMath.computeProgressAndBufferFractions(
        displayPositionMs = displayPositionMs,
        livePlaybackPositionMs = livePositionMs,
        bufferedPositionMs = bufferedPositionMs,
        durationMs = durationMs
    )
    val primaryColor = MaterialTheme.colorScheme.primary

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .onSizeChanged { containerSize = it }
    ) {
        key(mediaKey, decodeMode, retryNonce) {
            AndroidView(
                factory = { ctx ->
                    PlayerView(ctx).apply {
                        player = activePlayer
                        useController = false
                        resizeMode = scaleMode.resizeMode
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                    }
                },
                update = { view ->
                    if (view.player !== activePlayer) {
                        view.player = activePlayer
                    }
                    view.resizeMode = scaleMode.resizeMode
                },
                onRelease = { view ->
                    view.player = null
                },
                modifier = Modifier.fillMaxSize()
            )
        }

        // Bilibili-style gesture surface:
        // - Single tap: toggle top/bottom control bars
        // - Double tap ANYWHERE on screen: toggle Play / Pause ONLY (zero accidental ±10s jumps!)
        // - Long press: temporary 2.0x speed boost until release
        // - Left vertical drag: Brightness (with 20.dp/24.dp system edge guard)
        // - Right vertical drag: Volume (symmetric floating-point step + edge guard)
        // - Horizontal drag ANYWHERE: fine-grained `9.dp = 1s` second-unit seek + `56.dp` swipe-up to cancel!
        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(isLocked, containerSize, activePlayer) {
                    detectTapGestures(
                        onTap = {
                            controlsVisible = !controlsVisible
                        },
                        onDoubleTap = {
                            val player = activePlayer ?: return@detectTapGestures
                            if (isLocked) return@detectTapGestures
                            val willPlay = !player.isPlaying
                            if (willPlay) player.play() else player.pause()
                            isPlaying = willPlay
                            hudType = BiliGestureMode.NONE
                            hudText = if (willPlay) "继续播放" else "已暂停"
                        },
                        onLongPress = {
                            val player = activePlayer ?: return@detectTapGestures
                            if (isLocked || isGestureDragging) return@detectTapGestures
                            isTempBoost = true
                            player.playbackParameters = PlaybackParameters(2.0f)
                        },
                        onPress = {
                            tryAwaitRelease()
                            if (isTempBoost) {
                                isTempBoost = false
                                activePlayer?.playbackParameters = PlaybackParameters(speed)
                            }
                        }
                    )
                }
                .pointerInput(isLocked, containerSize, activePlayer, density) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val player = activePlayer
                        if (isLocked || player == null || containerSize.width == 0 || containerSize.height == 0) {
                            return@awaitEachGesture
                        }
                        val startPos = down.position
                        if (!BiliPlayerGestureMath.isInsideSafeGestureZone(
                                startX = startPos.x,
                                startY = startPos.y,
                                containerWidthPx = containerSize.width,
                                containerHeightPx = containerSize.height,
                                density = density
                            )
                        ) {
                            return@awaitEachGesture
                        }

                        var mode = BiliGestureMode.NONE
                        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                        val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                        val startVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat()
                        val win = activity?.window
                        val startBright = (win?.attributes?.screenBrightness ?: 0.5f).let { if (it < 0f) 0.5f else it }
                        val startSeekPos = player.currentPosition.coerceAtLeast(0L)
                        var pendingSeekPos = startSeekPos
                        var seekCancelled = false

                        try {
                            while (true) {
                                val event = awaitPointerEvent()
                                val pressed = event.changes.filter { it.pressed }
                                if (pressed.isEmpty()) break
                                if (pressed.size >= 2) break
                                val change = pressed.first()
                                val dx = change.position.x - startPos.x
                                val dy = change.position.y - startPos.y

                                if (mode == BiliGestureMode.NONE) {
                                    val classified = BiliPlayerGestureMath.classifyDragGesture(
                                        startX = startPos.x,
                                        dx = dx,
                                        dy = dy,
                                        containerWidthPx = containerSize.width,
                                        density = density
                                    )
                                    if (classified != BiliGestureMode.NONE) {
                                        mode = classified
                                        hudType = classified
                                        isGestureDragging = true
                                        if (isTempBoost) {
                                            isTempBoost = false
                                            player.playbackParameters = PlaybackParameters(speed)
                                        }
                                        if (classified == BiliGestureMode.FINE_SEEK) {
                                            isGestureSeeking = true
                                            isSeekCancelledBySwipeUp = false
                                            previewPositionMs = startSeekPos
                                            fineSeekDeltaSec = 0L
                                        }
                                    }
                                }

                                when (mode) {
                                    BiliGestureMode.BRIGHTNESS -> {
                                        val (nextBright, pct) = BiliPlayerGestureMath.computeBrightnessStep(
                                            startBrightness = startBright,
                                            dyPx = dy,
                                            containerHeightPx = containerSize.height
                                        )
                                        win?.attributes = win?.attributes?.apply { screenBrightness = nextBright }
                                        hudText = "亮度 $pct%"
                                        change.consume()
                                    }
                                    BiliGestureMode.VOLUME -> {
                                        val (nextIdx, pct) = BiliPlayerGestureMath.computeVolumeStep(
                                            startVolume = startVol,
                                            dyPx = dy,
                                            containerHeightPx = containerSize.height,
                                            maxVolume = maxVol
                                        )
                                        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, nextIdx, 0)
                                        hudText = "音量 $pct%"
                                        change.consume()
                                    }
                                    BiliGestureMode.FINE_SEEK -> {
                                        val dur = player.duration.coerceAtLeast(durationMs).coerceAtLeast(0L)
                                        val calc = BiliPlayerGestureMath.computeFineSeek(
                                            startPositionMs = startSeekPos,
                                            durationMs = dur,
                                            dxPx = dx,
                                            dyPx = dy,
                                            density = density
                                        )
                                        pendingSeekPos = calc.targetPositionMs
                                        seekCancelled = calc.isCancelledBySwipeUp
                                        isSeekCancelledBySwipeUp = seekCancelled
                                        fineSeekDeltaSec = calc.deltaSeconds
                                        previewPositionMs = pendingSeekPos
                                        val sign = if (calc.deltaSeconds >= 0L) "+" else "-"
                                        hudText = if (seekCancelled) {
                                            "松开取消跳转"
                                        } else {
                                            "${formatPlayerTime(pendingSeekPos)} / ${formatPlayerTime(dur)}  ($sign${abs(calc.deltaSeconds)}s)"
                                        }
                                        change.consume()
                                    }
                                    BiliGestureMode.NONE -> Unit
                                }
                            }
                        } finally {
                            isGestureDragging = false
                            if (mode == BiliGestureMode.FINE_SEEK) {
                                if (!seekCancelled && pendingSeekPos != startSeekPos) {
                                    player.seekTo(pendingSeekPos)
                                    livePositionMs = pendingSeekPos
                                }
                                isGestureSeeking = false
                                isSeekCancelledBySwipeUp = false
                            }
                            if (mode != BiliGestureMode.NONE) {
                                hudType = BiliGestureMode.NONE
                                hudText = null
                            }
                        }
                    }
                }
        )

        if (isBuffering && errorText == null) {
            CircularProgressIndicator(
                color = Color.White,
                modifier = Modifier.align(Alignment.Center)
            )
        }

        if (isTempBoost) {
            Surface(
                color = Color.Black.copy(alpha = 0.68f),
                shape = RoundedCornerShape(20.dp),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 24.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)
                ) {
                    Icon(Icons.Rounded.FastForward, contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp))
                    Text("2.0x 倍速播放中", color = Color.White, fontSize = 12.sp)
                }
            }
        }

        if (hudText != null) {
            val isCancelling = hudType == BiliGestureMode.FINE_SEEK && isSeekCancelledBySwipeUp
            Surface(
                color = if (isCancelling) Color(0xFF7F1D1D).copy(alpha = 0.86f) else Color.Black.copy(alpha = 0.76f),
                shape = RoundedCornerShape(14.dp),
                border = if (hudType == BiliGestureMode.FINE_SEEK) {
                    BorderStroke(1.dp, Color.White.copy(alpha = 0.18f))
                } else null,
                modifier = Modifier.align(Alignment.Center)
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.padding(horizontal = 18.dp, vertical = 12.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        when {
                            hudType == BiliGestureMode.BRIGHTNESS ->
                                Icon(Icons.Rounded.Brightness6, null, tint = Color.White)
                            hudType == BiliGestureMode.VOLUME ->
                                Icon(Icons.AutoMirrored.Rounded.VolumeUp, null, tint = Color.White)
                            hudType == BiliGestureMode.FINE_SEEK && isCancelling ->
                                Icon(Icons.AutoMirrored.Rounded.Undo, null, tint = Color(0xFFFCA5A5))
                            hudType == BiliGestureMode.FINE_SEEK && fineSeekDeltaSec >= 0L ->
                                Icon(Icons.Rounded.FastForward, null, tint = primaryColor)
                            hudType == BiliGestureMode.FINE_SEEK ->
                                Icon(Icons.Rounded.FastRewind, null, tint = primaryColor)
                        }
                        Text(
                            text = hudText!!,
                            color = Color.White,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                    if (hudType == BiliGestureMode.FINE_SEEK && !isCancelling) {
                        Spacer(Modifier.height(3.dp))
                        Text(
                            text = "上滑取消跳转 · 按秒精调",
                            color = Color.White.copy(alpha = 0.62f),
                            fontSize = 10.sp
                        )
                    }
                }
            }
        }

        AnimatedVisibility(
            visible = isLocked && controlsVisible,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.CenterStart)
                .padding(start = 20.dp)
        ) {
            IconButton(
                onClick = { isLocked = false },
                modifier = Modifier
                    .size(46.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.65f))
            ) {
                Icon(Icons.Rounded.Lock, contentDescription = "解锁屏幕", tint = Color.White)
            }
        }

        AnimatedVisibility(
            visible = !isLocked && controlsVisible,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.TopCenter)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.78f), Color.Transparent))
                    )
                    .padding(horizontal = 8.dp, vertical = 10.dp)
            ) {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回", tint = Color.White)
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = currentItem.title,
                        color = Color.White,
                        fontSize = 15.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = if (playlist.size > 1) "$clockText · ${currentIndex + 1}/${playlist.size}" else clockText,
                        color = Color.White.copy(alpha = 0.72f),
                        fontSize = 11.sp
                    )
                }

                val isSw = decodeMode == PlayerDecodeMode.SW_FFMPEG
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = if (isSw) Color(0xFF0284C7).copy(alpha = 0.85f) else Color.White.copy(alpha = 0.16f),
                    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.42f)),
                    modifier = Modifier
                        .padding(horizontal = 4.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable {
                            val resumePos = (activePlayer?.currentPosition ?: 0L).coerceAtLeast(livePositionMs)
                            if (resumePos > 0L) {
                                PlaybackPositionCache.positions[mediaKey] = resumePos
                            }
                            preferSoftwareAudio = false
                            val nextMode = decodeMode.toggled()
                            decodeMode = nextMode
                            hudType = BiliGestureMode.NONE
                            hudText = "已切换：${nextMode.hudDescription}"
                        }
                ) {
                    Text(
                        text = decodeMode.badgeLabel,
                        color = Color.White,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }

                IconButton(onClick = { showTracksDialog = true }) {
                    Icon(Icons.Rounded.Subtitles, contentDescription = "音轨与字幕", tint = Color.White)
                }
                IconButton(onClick = { onOpenExternal(currentItem) }) {
                    Icon(Icons.AutoMirrored.Rounded.OpenInNew, contentDescription = "外部播放器", tint = Color.White)
                }
            }
        }

        // Full bottom controls bar with 3-layer BiliBufferedSeekBar (Macro percentage seek)
        AnimatedVisibility(
            visible = !isLocked && controlsVisible,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.84f)))
                    )
                    .padding(horizontal = 12.dp, vertical = 10.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(formatPlayerTime(displayPositionMs), color = Color.White, fontSize = 11.sp)
                    BiliBufferedSeekBar(
                        playedFraction = playedFraction,
                        bufferedFraction = bufferedFraction,
                        isHighlighted = isGestureSeeking,
                        activeColor = primaryColor,
                        onScrubFractionChange = { frac ->
                            isBarScrubbing = true
                            val target = (frac * durationMs).toLong().coerceIn(0L, durationMs.coerceAtLeast(0L))
                            previewPositionMs = target
                            hudType = BiliGestureMode.NONE
                            hudText = "${formatPlayerTime(target)} / ${formatPlayerTime(durationMs)}"
                        },
                        onScrubFinished = {
                            if (durationMs > 0L) {
                                activePlayer?.seekTo(previewPositionMs)
                                livePositionMs = previewPositionMs
                            }
                            isBarScrubbing = false
                            hudText = null
                        },
                        modifier = Modifier.weight(1f)
                    )
                    Text(formatPlayerTime(durationMs), color = Color.White, fontSize = 11.sp)
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    IconButton(onClick = { isLocked = true }) {
                        Icon(Icons.Rounded.LockOpen, contentDescription = "锁定屏幕", tint = Color.White)
                    }

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (playlist.size > 1) {
                            IconButton(
                                enabled = currentIndex > 0,
                                onClick = { currentIndex = (currentIndex - 1).coerceAtLeast(0) }
                            ) {
                                Icon(
                                    Icons.Rounded.SkipPrevious,
                                    contentDescription = "上一个",
                                    tint = if (currentIndex > 0) Color.White else Color.White.copy(alpha = 0.35f)
                                )
                            }
                        }
                        IconButton(onClick = {
                            activePlayer?.let { p ->
                                val willPlay = !p.isPlaying
                                if (willPlay) p.play() else p.pause()
                                isPlaying = willPlay
                            }
                        }) {
                            Icon(
                                if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                contentDescription = if (isPlaying) "暂停" else "播放",
                                tint = Color.White,
                                modifier = Modifier.size(32.dp)
                            )
                        }
                        if (playlist.size > 1) {
                            IconButton(
                                enabled = currentIndex < playlist.lastIndex,
                                onClick = { currentIndex = (currentIndex + 1).coerceAtMost(playlist.lastIndex) }
                            ) {
                                Icon(
                                    Icons.Rounded.SkipNext,
                                    contentDescription = "下一个",
                                    tint = if (currentIndex < playlist.lastIndex) Color.White else Color.White.copy(alpha = 0.35f)
                                )
                            }
                        }
                    }

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(
                            onClick = {
                                val speeds = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
                                val nextIdx = (speeds.indexOf(speed) + 1) % speeds.size
                                speed = speeds[nextIdx]
                                activePlayer?.playbackParameters = PlaybackParameters(speed)
                                hudType = BiliGestureMode.NONE
                                hudText = "倍速 ${speed}x"
                            }
                        ) {
                            Text("${speed}x", color = Color.White, fontSize = 12.sp)
                        }
                        IconButton(
                            onClick = {
                                scaleMode = scaleMode.next()
                                hudType = BiliGestureMode.NONE
                                hudText = "画面：${scaleMode.label}"
                            }
                        ) {
                            Icon(Icons.Rounded.AspectRatio, contentDescription = "画面比例", tint = Color.White)
                        }
                        IconButton(
                            onClick = {
                                isLandscape = !isLandscape
                                activity?.requestedOrientation = if (isLandscape) {
                                    ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                                } else {
                                    ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                                }
                            }
                        ) {
                            Icon(Icons.Rounded.ScreenRotation, contentDescription = "横竖屏切换", tint = Color.White)
                        }
                    }
                }
            }
        }

        // Immersive bottom-edge `2.5.dp` mini progress + gray-white buffered strip when controls are hidden
        AnimatedVisibility(
            visible = (!controlsVisible || isLocked) && errorText == null && durationMs > 0L,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter)
        ) {
            BiliMiniBottomProgressStrip(
                playedFraction = playedFraction,
                bufferedFraction = bufferedFraction,
                activeColor = primaryColor
            )
        }

        if (errorText != null) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.88f))
                    .padding(24.dp)
            ) {
                Text(text = errorText!!, color = Color.White, style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(14.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    TextButton(onClick = onBack) { Text("返回", color = Color.White) }
                    OutlinedButton(
                        onClick = {
                            if (livePositionMs > 0L) {
                                PlaybackPositionCache.positions[mediaKey] = livePositionMs
                            }
                            if (decodeMode == PlayerDecodeMode.HW_PLUS) {
                                preferSoftwareAudio = false
                                decodeMode = PlayerDecodeMode.SW_FFMPEG
                            } else {
                                retryNonce++
                            }
                        }
                    ) {
                        Text(
                            if (decodeMode == PlayerDecodeMode.HW_PLUS) "切换 FFmpeg 软解重试" else "重新加载",
                            color = Color.White
                        )
                    }
                    Button(onClick = { onOpenExternal(currentItem) }) {
                        Text("外部播放器")
                    }
                }
            }
        }
    }

    val tracksPlayer = activePlayer
    if (showTracksDialog && tracksPlayer != null) {
        val currentTracks = tracksPlayer.currentTracks
        val audioTracks = mutableListOf<TrackOption>()
        val textTracks = mutableListOf<TrackOption>()

        currentTracks.groups.forEachIndexed { gIdx, group ->
            for (tIdx in 0 until group.length) {
                val fmt = group.getTrackFormat(tIdx)
                val lang = fmt.language?.uppercase(Locale.ROOT) ?: "未知"
                val label = fmt.label?.takeIf { it.isNotBlank() } ?: "$lang (#${tIdx + 1})"
                when (group.type) {
                    C.TRACK_TYPE_AUDIO -> audioTracks += TrackOption(label, gIdx, tIdx, group.isTrackSelected(tIdx))
                    C.TRACK_TYPE_TEXT -> textTracks += TrackOption(label, gIdx, tIdx, group.isTrackSelected(tIdx))
                }
            }
        }

        AlertDialog(
            onDismissRequest = { showTracksDialog = false },
            title = { Text("音轨与内嵌字幕", style = MaterialTheme.typography.titleMedium) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("音轨", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    if (audioTracks.isEmpty()) {
                        Text("仅单条默认音轨", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else {
                        audioTracks.forEach { opt ->
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                RadioButton(
                                    selected = opt.selected,
                                    onClick = {
                                        val grp = currentTracks.groups[opt.groupIndex].mediaTrackGroup
                                        tracksPlayer.trackSelectionParameters = tracksPlayer.trackSelectionParameters
                                            .buildUpon()
                                            .setOverrideForType(TrackSelectionOverride(grp, opt.trackIndex))
                                            .build()
                                        showTracksDialog = false
                                    }
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(opt.label, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }

                    Text("内嵌字幕", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    if (textTracks.isEmpty()) {
                        Text("该视频未检测到内嵌字幕轨", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            val subDisabled = tracksPlayer.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)
                            RadioButton(
                                selected = subDisabled,
                                onClick = {
                                    tracksPlayer.trackSelectionParameters = tracksPlayer.trackSelectionParameters
                                        .buildUpon()
                                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                                        .build()
                                    showTracksDialog = false
                                }
                            )
                            Text("关闭字幕", style = MaterialTheme.typography.bodySmall)
                        }
                        textTracks.forEach { opt ->
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                RadioButton(
                                    selected = opt.selected && !tracksPlayer.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT),
                                    onClick = {
                                        val grp = currentTracks.groups[opt.groupIndex].mediaTrackGroup
                                        tracksPlayer.trackSelectionParameters = tracksPlayer.trackSelectionParameters
                                            .buildUpon()
                                            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                                            .setOverrideForType(TrackSelectionOverride(grp, opt.trackIndex))
                                            .build()
                                        showTracksDialog = false
                                    }
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(opt.label, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showTracksDialog = false }) { Text("关闭") }
            }
        )
    }
}

private fun formatPlayerTime(ms: Long): String {
    if (ms <= 0L) return "00:00"
    val totalSec = ms / 1000L
    val h = totalSec / 3600L
    val m = (totalSec % 3600L) / 60L
    val s = totalSec % 60L
    return if (h > 0L) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
    else String.format(Locale.US, "%02d:%02d", m, s)
}

private fun formatClockNow(): String = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
