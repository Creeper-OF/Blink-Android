package com.creeperof.blink.ui.viewer

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.media.ExifInterface
import android.net.Uri
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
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
import androidx.core.content.FileProvider
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.creeperof.blink.data.formatFileSize
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit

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
    onLocalFileDeleted: (File) -> Unit = {},
    onBack: () -> Unit
) {
    BackHandler(enabled = true) { onBack() }

    val context = LocalContext.current
    val isImageGallery = !payload.isVideo && !payload.isAudio
    val gallery = remember(payload) {
        val initial = if (isImageGallery && payload.galleryItems.isNotEmpty()) payload.galleryItems else listOf(payload)
        mutableStateListOf<MediaViewerPayload>().apply { addAll(initial) }
    }
    val safeInitialIndex = remember(payload) {
        payload.initialIndex.coerceIn(0, (gallery.size - 1).coerceAtLeast(0))
    }
    val pagerState = rememberPagerState(initialPage = safeInitialIndex, pageCount = { gallery.size.coerceAtLeast(1) })
    var currentZoomed by remember { mutableStateOf(false) }
    var barsVisible by remember { mutableStateOf(true) }
    var showInfoDialog by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }

    LaunchedEffect(pagerState.currentPage) {
        currentZoomed = false
    }

    val activeItem = if (isImageGallery && gallery.isNotEmpty()) {
        gallery[pagerState.currentPage.coerceIn(0, gallery.lastIndex)]
    } else {
        payload
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        if (payload.isVideo || payload.isAudio) {
            MediaStreamPlayer(
                payload = payload,
                onOpenExternal = { openInExternalPlayer(context, payload) }
            )
        } else if (gallery.isNotEmpty()) {
            HorizontalPager(
                state = pagerState,
                userScrollEnabled = !currentZoomed,
                beyondViewportPageCount = 1,
                modifier = Modifier.fillMaxSize()
            ) { page ->
                val item = gallery.getOrNull(page) ?: return@HorizontalPager
                ZoomableImagePage(
                    payload = item,
                    isCurrentPage = page == pagerState.currentPage,
                    onSingleTap = { barsVisible = !barsVisible },
                    onZoomStateChange = { zoomed ->
                        if (page == pagerState.currentPage) {
                            currentZoomed = zoomed
                        }
                    }
                )
            }
        }

        // Top overlay bar (auto-hides in immersive photo mode)
        AnimatedVisibility(
            visible = barsVisible || payload.isVideo || payload.isAudio,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.TopCenter)
        ) {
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
                            text = "${(pagerState.currentPage + 1).coerceAtMost(gallery.size)}/${gallery.size}",
                            color = Color.White.copy(alpha = 0.85f),
                            fontSize = 12.sp,
                            modifier = Modifier.padding(end = 4.dp)
                        )
                    }
                    if (payload.isVideo || payload.isAudio) {
                        IconButton(onClick = { openInExternalPlayer(context, payload) }) {
                            Icon(Icons.Rounded.OpenInNew, contentDescription = "外部播放器", tint = Color.White)
                        }
                    }
                    if (isImageGallery && activeItem.localFile != null) {
                        IconButton(onClick = { showInfoDialog = true }) {
                            Icon(Icons.Rounded.Info, contentDescription = "图片详情", tint = Color.White)
                        }
                        IconButton(onClick = { shareSingleFile(context, activeItem.localFile) }) {
                            Icon(Icons.Rounded.Share, contentDescription = "分享", tint = Color.White)
                        }
                        IconButton(onClick = { showDeleteConfirm = true }) {
                            Icon(Icons.Rounded.Delete, contentDescription = "删除", tint = Color.White)
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Color.Black.copy(alpha = 0.65f)
                )
            )
        }
    }

    if (showInfoDialog && activeItem.localFile != null) {
        val file = activeItem.localFile
        val infoLines = remember(file) { readPhotoMetadataLines(file) }
        AlertDialog(
            onDismissRequest = { showInfoDialog = false },
            title = { Text("图片详情", style = MaterialTheme.typography.titleMedium) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    infoLines.forEach { (k, v) ->
                        Text("$k：$v", style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showInfoDialog = false }) { Text("关闭") }
            }
        )
    }

    if (showDeleteConfirm && activeItem.localFile != null) {
        val targetFile = activeItem.localFile
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text("删除图片") },
            text = { Text("确定永久删除「${targetFile.name}」吗？") },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) { Text("取消") }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDeleteConfirm = false
                        val deleted = runCatching { targetFile.delete() }.getOrDefault(false)
                        if (deleted) {
                            onLocalFileDeleted(targetFile)
                            val idx = pagerState.currentPage.coerceIn(0, gallery.lastIndex)
                            gallery.removeAt(idx)
                            if (gallery.isEmpty()) onBack()
                        } else {
                            Toast.makeText(context, "删除失败", Toast.LENGTH_SHORT).show()
                        }
                    }
                ) { Text("删除") }
            }
        )
    }
}

private fun readPhotoMetadataLines(file: File): List<Pair<String, String>> {
    val lines = mutableListOf<Pair<String, String>>()
    lines += "名称" to file.name
    lines += "大小" to formatFileSize(file.length())
    lines += "路径" to (file.parent ?: "/")
    runCatching {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, opts)
        if (opts.outWidth > 0 && opts.outHeight > 0) {
            lines += "分辨率" to "${opts.outWidth} × ${opts.outHeight}"
        }
    }
    runCatching {
        val exif = ExifInterface(file.absolutePath)
        exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)?.takeIf { it.isNotBlank() }?.let {
            lines += "拍摄时间" to it
        }
        val make = exif.getAttribute(ExifInterface.TAG_MAKE).orEmpty().trim()
        val model = exif.getAttribute(ExifInterface.TAG_MODEL).orEmpty().trim()
        val device = listOf(make, model).filter { it.isNotBlank() }.distinct().joinToString(" ")
        if (device.isNotBlank()) lines += "设备" to device
    }
    return lines
}

private fun shareSingleFile(context: Context, file: File) {
    runCatching {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "image/*"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "分享图片"))
    }
}

private fun openInExternalPlayer(context: Context, payload: MediaViewerPayload) {
    runCatching {
        val uri = when {
            payload.localFile != null -> FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", payload.localFile)
            !payload.remoteUrl.isNullOrBlank() -> Uri.parse(payload.remoteUrl)
            else -> return
        }
        val mime = if (payload.isAudio) "audio/*" else "video/*"
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "选择外部播放器"))
    }.onFailure {
        Toast.makeText(context, "未找到可用的外部播放器", Toast.LENGTH_SHORT).show()
    }
}

@Composable
private fun ZoomableImagePage(
    payload: MediaViewerPayload,
    isCurrentPage: Boolean,
    onSingleTap: () -> Unit,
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
                    onTap = { onSingleTap() },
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
private fun MediaStreamPlayer(
    payload: MediaViewerPayload,
    onOpenExternal: () -> Unit
) {
    val context = LocalContext.current
    var errorText by remember(payload) { mutableStateOf<String?>(null) }

    val exoPlayer = remember(payload) {
        val builder = ExoPlayer.Builder(context)
        if (payload.remoteUrl != null) {
            val httpClient = OkHttpClient.Builder()
                .connectTimeout(12, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                .build()
            val dataSourceFactory = OkHttpDataSource.Factory(httpClient)
            if (!payload.authHeader.isNullOrBlank()) {
                dataSourceFactory.setDefaultRequestProperties(
                    mapOf("Authorization" to payload.authHeader)
                )
            }
            builder.setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
        }
        builder.build().apply {
            addListener(object : Player.Listener {
                override fun onPlayerError(error: PlaybackException) {
                    errorText = "播放失败（${error.errorCodeName}）：可能是编码格式不受系统内置解码器支持，或网络连接中断。"
                }
            })
            val uri = payload.localFile?.let { Uri.fromFile(it) } ?: Uri.parse(payload.remoteUrl)
            setMediaItem(MediaItem.fromUri(uri))
            prepare()
            playWhenReady = true
        }
    }

    DisposableEffect(exoPlayer) {
        onDispose { exoPlayer.release() }
    }

    Box(modifier = Modifier.fillMaxSize().padding(top = 56.dp)) {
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
        if (errorText != null) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.85f))
                    .padding(24.dp)
            ) {
                Text(text = errorText!!, color = Color.White, style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(14.dp))
                Button(onClick = onOpenExternal) {
                    Text("用外部播放器打开（MX / VLC 等）")
                }
            }
        }
    }
}
