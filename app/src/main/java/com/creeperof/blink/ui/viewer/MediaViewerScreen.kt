package com.creeperof.blink.ui.viewer

import android.net.Uri
import android.view.ViewGroup
import androidx.activity.compose.BackHandler
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import coil.request.ImageRequest
import okhttp3.OkHttpClient
import java.io.File

data class MediaViewerPayload(
    val title: String,
    val localFile: File? = null,
    val remoteUrl: String? = null,
    val authHeader: String? = null,
    val isVideo: Boolean = false,
    val isAudio: Boolean = false,
    val galleryItems: List<MediaViewerPayload> = emptyList(),
    val initialIndex: Int = 0,
    val lazyFileLoader: (suspend () -> File?)? = null
)

@kotlin.OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MediaViewerScreen(
    payload: MediaViewerPayload,
    onBack: () -> Unit
) {
    BackHandler(enabled = true) { onBack() }

    val isImageGallery = !payload.isVideo && !payload.isAudio
    val gallery = remember(payload) {
        if (isImageGallery && payload.galleryItems.isNotEmpty()) payload.galleryItems else listOf(payload)
    }
    val safeInitialIndex = remember(payload, gallery) {
        payload.initialIndex.coerceIn(0, (gallery.size - 1).coerceAtLeast(0))
    }
    val pagerState = rememberPagerState(initialPage = safeInitialIndex, pageCount = { gallery.size })
    var currentZoomed by remember { mutableStateOf(false) }

    LaunchedEffect(pagerState.currentPage) {
        currentZoomed = false
    }

    val activeItem = if (isImageGallery) {
        gallery.getOrElse(pagerState.currentPage) { payload }
    } else {
        payload
    }

    Scaffold(
        containerColor = Color.Black,
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = activeItem.title,
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = "返回",
                            tint = Color.White
                        )
                    }
                },
                actions = {
                    if (isImageGallery && gallery.size > 1) {
                        Text(
                            text = "${pagerState.currentPage + 1} / ${gallery.size}",
                            color = Color.White.copy(alpha = 0.85f),
                            fontSize = 13.sp,
                            modifier = Modifier.padding(end = 14.dp)
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Color.Black.copy(alpha = 0.72f)
                )
            )
        }
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
                .padding(padding),
            contentAlignment = Alignment.Center
        ) {
            if (payload.isVideo || payload.isAudio) {
                MediaStreamPlayer(payload = payload)
            } else {
                HorizontalPager(
                    state = pagerState,
                    userScrollEnabled = !currentZoomed,
                    beyondViewportPageCount = 1,
                    modifier = Modifier.fillMaxSize()
                ) { page ->
                    val item = gallery[page]
                    ZoomableImagePage(
                        payload = item,
                        isCurrentPage = page == pagerState.currentPage,
                        onZoomStateChange = { zoomed ->
                            if (page == pagerState.currentPage) {
                                currentZoomed = zoomed
                            }
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun ZoomableImagePage(
    payload: MediaViewerPayload,
    isCurrentPage: Boolean,
    onZoomStateChange: (Boolean) -> Unit
) {
    val context = LocalContext.current
    var scale by remember(payload) { mutableFloatStateOf(1f) }
    var offset by remember(payload) { mutableStateOf(Offset.Zero) }
    var containerSize by remember { mutableStateOf(IntSize.Zero) }

    LaunchedEffect(isCurrentPage) {
        if (!isCurrentPage && scale != 1f) {
            scale = 1f
            offset = Offset.Zero
        }
    }

    val resolvedFile by produceState<File?>(initialValue = payload.localFile, key1 = payload) {
        if (payload.localFile == null && payload.remoteUrl == null && payload.lazyFileLoader != null) {
            value = payload.lazyFileLoader.invoke()
        }
    }

    val modelData: Any? = resolvedFile ?: payload.remoteUrl
    val imageRequest = remember(payload, modelData) {
        if (modelData == null) null
        else {
            val builder = ImageRequest.Builder(context)
                .data(modelData)
                .crossfade(120)
            if (!payload.authHeader.isNullOrBlank()) {
                builder.addHeader("Authorization", payload.authHeader)
            }
            builder.build()
        }
    }

    fun clampOffset(raw: Offset, currentScale: Float): Offset {
        if (currentScale <= 1.02f || containerSize.width == 0 || containerSize.height == 0) {
            return Offset.Zero
        }
        val maxX = (containerSize.width * (currentScale - 1f)) / 2f
        val maxY = (containerSize.height * (currentScale - 1f)) / 2f
        return Offset(
            x = raw.x.coerceIn(-maxX, maxX),
            y = raw.y.coerceIn(-maxY, maxY)
        )
    }

    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .fillMaxSize()
            .onSizeChanged { containerSize = it }
            .pointerInput(payload) {
                detectTapGestures(
                    onDoubleTap = {
                        if (scale > 1.05f) {
                            scale = 1f
                            offset = Offset.Zero
                            onZoomStateChange(false)
                        } else {
                            scale = 2.5f
                            offset = Offset.Zero
                            onZoomStateChange(true)
                        }
                    }
                )
            }
            .pointerInput(payload) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    do {
                        val event = awaitPointerEvent()
                        val pressedCount = event.changes.count { it.pressed }
                        if (pressedCount >= 2) {
                            val zoomChange = event.calculateZoom()
                            val panChange = event.calculatePan()
                            val nextScale = (scale * zoomChange).coerceIn(1f, 5f)
                            scale = nextScale
                            offset = clampOffset(offset + panChange, nextScale)
                            onZoomStateChange(nextScale > 1.02f)
                            event.changes.forEach { it.consume() }
                        } else if (pressedCount == 1 && scale > 1.02f) {
                            val panChange = event.calculatePan()
                            if (panChange != Offset.Zero) {
                                offset = clampOffset(offset + panChange, scale)
                                event.changes.forEach { it.consume() }
                            }
                        }
                        // When pressedCount == 1 && scale <= 1.02f: leave unconsumed so HorizontalPager swipes smoothly!
                    } while (event.changes.any { it.pressed })
                }
            }
    ) {
        if (imageRequest == null) {
            CircularProgressIndicator(color = Color.White)
        } else {
            AsyncImage(
                model = imageRequest,
                contentDescription = payload.title,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer(
                        scaleX = scale,
                        scaleY = scale,
                        translationX = offset.x,
                        translationY = offset.y
                    )
            )
        }
    }
}

@OptIn(UnstableApi::class)
@Composable
private fun MediaStreamPlayer(payload: MediaViewerPayload) {
    val context = LocalContext.current
    val exoPlayer = remember(payload) {
        val builder = ExoPlayer.Builder(context)
        if (payload.remoteUrl != null) {
            val dataSourceFactory = OkHttpDataSource.Factory(OkHttpClient())
            if (!payload.authHeader.isNullOrBlank()) {
                dataSourceFactory.setDefaultRequestProperties(
                    mapOf("Authorization" to payload.authHeader)
                )
            }
            builder.setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
        }
        builder.build().apply {
            val uri = payload.localFile?.let { Uri.fromFile(it) } ?: Uri.parse(payload.remoteUrl)
            setMediaItem(MediaItem.fromUri(uri))
            prepare()
            playWhenReady = true
        }
    }

    DisposableEffect(exoPlayer) {
        onDispose { exoPlayer.release() }
    }

    AndroidView(
        factory = { ctx ->
            PlayerView(ctx).apply {
                player = exoPlayer
                useController = true
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            }
        },
        modifier = Modifier.fillMaxSize()
    )
}
