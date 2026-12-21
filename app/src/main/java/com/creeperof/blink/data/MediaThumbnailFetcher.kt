package com.creeperof.blink.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import android.media.MediaMetadataRetriever
import android.media.ThumbnailUtils
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.provider.MediaStore
import android.util.Size
import coil.ImageLoader
import coil.decode.DataSource
import coil.decode.ImageSource
import coil.fetch.DrawableResult
import coil.fetch.FetchResult
import coil.fetch.Fetcher
import coil.fetch.SourceResult
import coil.request.Options
import coil.size.pxOrElse
import com.creeperof.blink.ui.viewer.VideoPlaybackCoordinator
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okio.buffer
import okio.source
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import kotlin.coroutines.resume

/**
 * High-performance thumbnail fetcher for Blink Android:
 * 1. For MediaStore content://media/... thumbnails (images & videos) on Android 10+ (API 29+),
 *    hits Android's pre-generated system thumbnail cache via ContentResolver.loadThumbnail().
 * 2. For local video files (e.g. browsed via Main Storage), maintains a persistent JPEG disk
 *    cache under cacheDir/blink_video_thumbs, pauses while ExoPlayer is actively playing so
 *    thumbnails never steal hardware MediaCodec decoders, and caps concurrent video frame
 *    decoding to 2 permits without falling through to Coil's unbounded VideoFrameDecoder.
 */
class MediaThumbnailFetcher(
    private val context: Context,
    private val uri: Uri?,
    private val file: File?,
    private val options: Options
) : Fetcher {

    override suspend fun fetch(): FetchResult {
        val targetW = options.size.width.pxOrElse { 320 }.coerceIn(64, MAX_THUMB_PX)
        val targetH = options.size.height.pxOrElse { 320 }.coerceIn(64, MAX_THUMB_PX)

        // 1. Fast path: Android 10+ system MediaStore thumbnail cache
        if (uri != null) {
            val isMediaVideoUri = uri.toString().contains("/video/", ignoreCase = true)
            if (isMediaVideoUri) {
                VideoPlaybackCoordinator.waitUntilPlaybackIdle()
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val bitmap = loadSystemThumbnail(context, uri, targetW, targetH)
                if (bitmap != null) {
                    return DrawableResult(
                        drawable = BitmapDrawable(context.resources, bitmap),
                        isSampled = true,
                        dataSource = DataSource.DISK
                    )
                }
            }
            if (isMediaVideoUri) {
                throw IOException("系统视频缩略图不可用：$uri")
            }
            val stream = checkNotNull(context.contentResolver.openInputStream(uri)) {
                "Unable to open $uri"
            }
            return SourceResult(
                source = ImageSource(stream.source().buffer(), context),
                mimeType = context.contentResolver.getType(uri),
                dataSource = DataSource.DISK
            )
        }

        // 2. Local APK real app icon extraction via PackageManager
        val targetFile = checkNotNull(file)
        if (isApkFile(targetFile)) {
            val pm = context.packageManager
            @Suppress("DEPRECATION")
            val pkgInfo = runCatching { pm.getPackageArchiveInfo(targetFile.absolutePath, 0) }.getOrNull()
            val appInfo = pkgInfo?.applicationInfo
            if (appInfo != null) {
                appInfo.sourceDir = targetFile.absolutePath
                appInfo.publicSourceDir = targetFile.absolutePath
                val iconDrawable = runCatching { appInfo.loadIcon(pm) }.getOrNull()
                if (iconDrawable != null) {
                    return DrawableResult(
                        drawable = iconDrawable,
                        isSampled = false,
                        dataSource = DataSource.DISK
                    )
                }
            }
            throw IOException("无法解析 APK 图标")
        }

        val cacheDir = File(context.cacheDir, CACHE_DIR_NAME).apply { mkdirs() }
        val key = videoCacheKey(targetFile.absolutePath, targetFile.lastModified(), maxOf(targetW, targetH))
        val cacheFile = File(cacheDir, "$key.jpg")

        // Disk cache hit (~1 ms)
        if (cacheFile.exists() && cacheFile.length() > 0L) {
            val cached = runCatching { BitmapFactory.decodeFile(cacheFile.absolutePath) }.getOrNull()
            if (cached != null) {
                return DrawableResult(
                    drawable = BitmapDrawable(context.resources, cached),
                    isSampled = true,
                    dataSource = DataSource.DISK
                )
            }
        }

        // Yield hardware MediaCodec slots while ExoPlayer is actively opening/playing a video
        VideoPlaybackCoordinator.waitUntilPlaybackIdle()

        // Disk cache miss: decode at most 2 videos concurrently & persist JPEG thumbnail
        val decoded = videoDecodeSemaphore.withPermit {
            VideoPlaybackCoordinator.waitUntilPlaybackIdle()
            if (cacheFile.exists() && cacheFile.length() > 0L) {
                runCatching { BitmapFactory.decodeFile(cacheFile.absolutePath) }.getOrNull()
            } else {
                decodeVideoThumbnail(targetFile, targetW, targetH)?.also { bmp ->
                    persistThumbnail(bmp, cacheFile)
                }
            }
        } ?: throw IOException("无法提取视频缩略图：${targetFile.name}")

        return DrawableResult(
            drawable = BitmapDrawable(context.resources, decoded),
            isSampled = true,
            dataSource = DataSource.DISK
        )
    }

    private suspend fun loadSystemThumbnail(
        ctx: Context,
        contentUri: Uri,
        width: Int,
        height: Int
    ): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        return suspendCancellableCoroutine { cont ->
            val signal = CancellationSignal()
            cont.invokeOnCancellation { runCatching { signal.cancel() } }
            val result = runCatching {
                ctx.contentResolver.loadThumbnail(contentUri, Size(width, height), signal)
            }.getOrNull()
            if (cont.isActive) cont.resume(result)
        }
    }

    private fun decodeVideoThumbnail(videoFile: File, width: Int, height: Int): Bitmap? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val fromUtils = runCatching {
                ThumbnailUtils.createVideoThumbnail(videoFile, Size(width, height), null)
            }.getOrNull()
            if (fromUtils != null) return fromUtils
        }
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(videoFile.absolutePath)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                retriever.getScaledFrameAtTime(
                    -1L,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    width,
                    height
                )
            } else {
                retriever.getFrameAtTime(-1L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            }
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun persistThumbnail(bitmap: Bitmap, dest: File) {
        runCatching {
            val tmp = File(dest.parentFile, "${dest.name}.tmp")
            FileOutputStream(tmp).use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 82, out)
            }
            if (!tmp.renameTo(dest)) {
                tmp.delete()
            }
        }
    }

    class Factory(private val context: Context) : Fetcher.Factory<Any> {
        override fun create(data: Any, options: Options, imageLoader: ImageLoader): Fetcher? {
            val maxDim = maxOf(
                options.size.width.pxOrElse { Int.MAX_VALUE },
                options.size.height.pxOrElse { Int.MAX_VALUE }
            )
            // Only intercept bounded thumbnail requests; leave full-screen ImageViewer untouched
            if (maxDim > MAX_THUMB_PX) return null

            return when (data) {
                is Uri -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                        data.scheme == "content" &&
                        data.authority == MediaStore.AUTHORITY
                    ) {
                        MediaThumbnailFetcher(context, uri = data, file = null, options = options)
                    } else null
                }
                is File -> {
                    if (isVideoFile(data) || isApkFile(data)) {
                        MediaThumbnailFetcher(context, uri = null, file = data, options = options)
                    } else null
                }
                else -> null
            }
        }
    }

    companion object {
        const val MAX_THUMB_PX = 640
        private const val CACHE_DIR_NAME = "blink_video_thumbs"
        internal val videoDecodeSemaphore = Semaphore(permits = 2)

        fun isVideoFile(file: File): Boolean {
            val ext = file.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
            return ext in LocalFileItem.VIDEO_EXTS
        }

        fun isApkFile(file: File): Boolean = file.name.endsWith(".apk", ignoreCase = true)

        fun videoCacheKey(path: String, lastModified: Long, maxDim: Int): String {
            val raw = "$path|$lastModified|$maxDim"
            val digest = MessageDigest.getInstance("SHA-1").digest(raw.toByteArray())
            return digest.joinToString("") { "%02x".format(it) }
        }
    }
}
