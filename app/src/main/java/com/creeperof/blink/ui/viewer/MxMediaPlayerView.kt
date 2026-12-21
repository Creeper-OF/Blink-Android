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
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.AspectRatio
import androidx.compose.material.icons.rounded.Brightness6
import androidx.compose.material.icons.rounded.FastForward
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
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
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

private enum class MxGestureKind { NONE, BRIGHTNESS, VOLUME, SEEK }

private data class TrackOption(
    val label: String,
    val groupIndex: Int,
    val trackIndex: Int,
    val selected: Boolean
)

@OptIn(UnstableApi::class)
@Composable
fun MxMediaPlayerView(
    payload: MediaViewerPayload,
    onOpenExternal: (MediaViewerPayload) -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val activity = context as? Activity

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
    var positionMs by remember(currentItem) { mutableLongStateOf(0L) }
    var isScrubbing by remember { mutableStateOf(false) }
    var speed by remember { mutableFloatStateOf(1.0f) }
    var isTempBoost by remember { mutableStateOf(false) }
    var scaleMode by remember { mutableStateOf(MxScaleMode.FIT) }
    var isLandscape by remember { mutableStateOf(false) }
    var errorText by remember(currentItem, decodeMode, preferSoftwareAudio, retryNonce) { mutableStateOf<String?>(null) }
    var hudText by remember { mutableStateOf<String?>(null) }
    var hudType by remember { mutableStateOf(MxGestureKind.NONE) }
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

    // Managed via DisposableEffect so old ExoPlayer ALWAYS detaches & releases its Surface and
    // hardware codec BEFORE the new ExoPlayer is created on decodeMode / item transitions.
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
                            val resumePos = currentPosition.coerceAtLeast(positionMs)
                            if (resumePos > 0L) {
                                PlaybackPositionCache.positions[mediaKey] = resumePos
                            }
                            errorText = null
                            isBuffering = true
                            preferSoftwareAudio = true
                            hudType = MxGestureKind.NONE
                            hudText = "音轨已切 FFmpeg 软解，视频保持硬解+"
                            return
                        }
                        DecodeFallbackAction.FALLBACK_FULL_SOFTWARE -> {
                            val resumePos = currentPosition.coerceAtLeast(positionMs)
                            if (resumePos > 0L) {
                                PlaybackPositionCache.positions[mediaKey] = resumePos
                            }
                            errorText = null
                            isBuffering = true
                            preferSoftwareAudio = false
                            decodeMode = PlayerDecodeMode.SW_FFMPEG
                            hudType = MxGestureKind.NONE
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

    LaunchedEffect(activePlayer) {
        val player = activePlayer ?: return@LaunchedEffect
        while (isActive) {
            if (!isScrubbing) {
                positionMs = player.currentPosition.coerceAtLeast(0L)
                val d = player.duration
                if (d > 0L) durationMs = d
            }
            clockText = formatClockNow()
            delay(400L)
        }
    }

    LaunchedEffect(controlsVisible, isPlaying, isScrubbing, isLocked) {
        if (controlsVisible && isPlaying && !isScrubbing && !isLocked) {
            delay(3500L)
            controlsVisible = false
        }
    }

    LaunchedEffect(hudText) {
        if (hudText != null && hudType == MxGestureKind.NONE) {
            delay(1300L)
            hudText = null
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .onSizeChanged { containerSize = it }
    ) {
        // Keying AndroidView on (mediaKey, decodeMode, retryNonce) forces a brand-new SurfaceView
        // whenever switching between FFmpeg SW (CPU ANativeWindow_lock) and MediaCodec HW+!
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

        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(isLocked, containerSize, activePlayer) {
                    detectTapGestures(
                        onTap = {
                            controlsVisible = !controlsVisible
                        },
                        onDoubleTap = { offset ->
                            val player = activePlayer ?: return@detectTapGestures
                            if (isLocked) return@detectTapGestures
                            val w = containerSize.width.coerceAtLeast(1)
                            when {
                                offset.x < w * 0.33f -> {
                                    val target = (player.currentPosition - 10_000L).coerceAtLeast(0L)
                                    player.seekTo(target)
                                    positionMs = target
                                    hudType = MxGestureKind.NONE
                                    hudText = "快退 10 秒"
                                }
                                offset.x > w * 0.67f -> {
                                    val maxDur = player.duration.coerceAtLeast(0L)
                                    val target = (player.currentPosition + 10_000L).coerceAtMost(maxDur)
                                    player.seekTo(target)
                                    positionMs = target
                                    hudType = MxGestureKind.NONE
                                    hudText = "快进 10 秒"
                                }
                                else -> {
                                    if (player.isPlaying) player.pause() else player.play()
                                    hudType = MxGestureKind.NONE
                                    hudText = if (player.isPlaying) "播放" else "暂停"
                                }
                            }
                        },
                        onLongPress = {
                            val player = activePlayer ?: return@detectTapGestures
                            if (isLocked) return@detectTapGestures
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
                .pointerInput(isLocked, containerSize, activePlayer) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val player = activePlayer
                        if (isLocked || player == null || containerSize.width == 0 || containerSize.height == 0) {
                            return@awaitEachGesture
                        }
                        val startPos = down.position
                        var mode = MxGestureKind.NONE

                        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                        val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                        val startVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat()
                        val win = activity?.window
                        val startBright = (win?.attributes?.screenBrightness ?: 0.5f).let { if (it < 0f) 0.5f else it }
                        val startSeekPos = player.currentPosition.coerceAtLeast(0L)
                        var pendingSeekPos = startSeekPos

                        try {
                            while (true) {
                                val event = awaitPointerEvent()
                                val pressed = event.changes.filter { it.pressed }
                                if (pressed.isEmpty()) break
                                if (pressed.size >= 2) break
                                val change = pressed.first()
                                val dx = change.position.x - startPos.x
                                val dy = change.position.y - startPos.y

                                if (mode == MxGestureKind.NONE) {
                                    if (abs(dx) > 28f && abs(dx) > abs(dy) * 1.25f) {
                                        mode = MxGestureKind.SEEK
                                        hudType = MxGestureKind.SEEK
                                        isScrubbing = true
                                    } else if (abs(dy) > 28f && abs(dy) > abs(dx) * 1.25f) {
                                        mode = if (startPos.x < containerSize.width / 2f) {
                                            MxGestureKind.BRIGHTNESS
                                        } else {
                                            MxGestureKind.VOLUME
                                        }
                                        hudType = mode
                                    }
                                }

                                when (mode) {
                                    MxGestureKind.BRIGHTNESS -> {
                                        val delta = (-dy / (containerSize.height * 0.65f))
                                        val next = (startBright + delta).coerceIn(0.02f, 1.0f)
                                        win?.attributes = win?.attributes?.apply { screenBrightness = next }
                                        hudText = "亮度 ${(next * 100).toInt()}%"
                                        change.consume()
                                    }
                                    MxGestureKind.VOLUME -> {
                                        val delta = (-dy / (containerSize.height * 0.65f)) * maxVol
                                        val next = (startVol + delta).toInt().coerceIn(0, maxVol)
                                        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, next, 0)
                                        hudText = "音量 ${(next * 100 / maxVol)}%"
                                        change.consume()
                                    }
                                    MxGestureKind.SEEK -> {
                                        val dur = player.duration.coerceAtLeast(0L)
                                        val spanMs = minOf(dur.coerceAtLeast(60_000L), 180_000L)
                                        val deltaMs = ((dx / containerSize.width.toFloat()) * spanMs).toLong()
                                        pendingSeekPos = (startSeekPos + deltaMs).coerceIn(0L, dur.coerceAtLeast(0L))
                                        positionMs = pendingSeekPos
                                        val sign = if (deltaMs >= 0L) "+" else "-"
                                        hudText = "${formatPlayerTime(pendingSeekPos)} / ${formatPlayerTime(dur)} ($sign${abs(deltaMs) / 1000}s)"
                                        change.consume()
                                    }
                                    MxGestureKind.NONE -> Unit
                                }
                            }
                        } finally {
                            if (mode == MxGestureKind.SEEK) {
                                player.seekTo(pendingSeekPos)
                                isScrubbing = false
                            }
                            if (mode != MxGestureKind.NONE) {
                                hudType = MxGestureKind.NONE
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
            Surface(
                color = Color.Black.copy(alpha = 0.72f),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.align(Alignment.Center)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(horizontal = 18.dp, vertical = 12.dp)
                ) {
                    when (hudType) {
                        MxGestureKind.BRIGHTNESS -> Icon(Icons.Rounded.Brightness6, null, tint = Color.White)
                        MxGestureKind.VOLUME -> Icon(Icons.AutoMirrored.Rounded.VolumeUp, null, tint = Color.White)
                        else -> Unit
                    }
                    Text(text = hudText!!, color = Color.White, fontSize = 15.sp)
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

                // MX-style 1-tap [硬解+] / [软解] decoder switch pill
                val isSw = decodeMode == PlayerDecodeMode.SW_FFMPEG
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = if (isSw) Color(0xFF0284C7).copy(alpha = 0.85f) else Color.White.copy(alpha = 0.16f),
                    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.42f)),
                    modifier = Modifier
                        .padding(horizontal = 4.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable {
                            val resumePos = (activePlayer?.currentPosition ?: 0L).coerceAtLeast(positionMs)
                            if (resumePos > 0L) {
                                PlaybackPositionCache.positions[mediaKey] = resumePos
                            }
                            preferSoftwareAudio = false
                            val nextMode = decodeMode.toggled()
                            decodeMode = nextMode
                            hudType = MxGestureKind.NONE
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
                        Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.82f)))
                    )
                    .padding(horizontal = 12.dp, vertical = 10.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(formatPlayerTime(positionMs), color = Color.White, fontSize = 11.sp)
                    Slider(
                        value = if (durationMs > 0L) (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f) else 0f,
                        onValueChange = { frac ->
                            isScrubbing = true
                            positionMs = (frac * durationMs).toLong()
                        },
                        onValueChangeFinished = {
                            activePlayer?.seekTo(positionMs)
                            isScrubbing = false
                        },
                        colors = SliderDefaults.colors(
                            thumbColor = Color.White,
                            activeTrackColor = MaterialTheme.colorScheme.primary,
                            inactiveTrackColor = Color.White.copy(alpha = 0.3f)
                        ),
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
                            activePlayer?.let { p -> if (p.isPlaying) p.pause() else p.play() }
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
                                hudType = MxGestureKind.NONE
                                hudText = "倍速 ${speed}x"
                            }
                        ) {
                            Text("${speed}x", color = Color.White, fontSize = 12.sp)
                        }
                        IconButton(
                            onClick = {
                                scaleMode = scaleMode.next()
                                hudType = MxGestureKind.NONE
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
                            if (positionMs > 0L) {
                                PlaybackPositionCache.positions[mediaKey] = positionMs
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
