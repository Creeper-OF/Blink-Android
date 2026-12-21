package com.creeperof.blink.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.media.ThumbnailUtils
import android.os.Build
import android.util.Size
import coil.ImageLoader
import coil.decode.DataSource
import coil.fetch.DrawableResult
import coil.fetch.FetchResult
import coil.fetch.Fetcher
import coil.request.Options
import coil.size.pxOrElse
import com.creeperof.blink.protocol.BlinkNfsClient
import com.creeperof.blink.protocol.BlinkSftpClient
import com.creeperof.blink.protocol.BlinkSmbClient
import com.creeperof.blink.protocol.BlinkWebDavClient
import com.creeperof.blink.protocol.LanPeer
import com.creeperof.blink.protocol.PeerCredentials
import com.creeperof.blink.protocol.RemoteProtocol
import com.creeperof.blink.protocol.RemoteStreamProxyServer
import com.creeperof.blink.protocol.WebDavEntry
import com.creeperof.blink.ui.viewer.VideoPlaybackCoordinator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale

data class RemoteThumbRequest(
    val peer: LanPeer,
    val remotePath: String,
    val sizeBytes: Long,
    val lastModified: Long,
    val credentials: PeerCredentials?
) {
    val cacheKey: String
        get() = "rthumb_${peer.id}_${remotePath}_${sizeBytes}_${lastModified}"
}

/**
 * All-protocol remote image, video, audio cover & locally-saved APK thumbnail fetcher
 * (WebDAV / SFTP / SMB / NFS):
 * 0. Persistent WebP disk cache under `cacheDir/blink_remote_thumbs` (~1ms hit, backward-compatible
 *    with legacy `.jpg`/`.png` entries, zero double-caching).
 * 1. Zero-network fast path when remote entry is already saved locally (`RemoteSavedRegistry`).
 * 2. Blink dual-end server-side `?blink_thumb=<px>` fast path for WebDAV peers (fetches ~15 KB
 *    pre-sampled WebP thumbnail in 1 request even for 50 MB PNGs or 4 GB 4K videos, with instant
 *    `X-Blink-Thumb` header circuit-breaker on third-party WebDAV servers!).
 * 3. LIFO (Last-In-First-Out) viewport-first schedulers + fling throttling so items currently on
 *    screen ALWAYS load ahead of scrolled-past items.
 * 4. Embedded ID3v2 / FLAC `METADATA_BLOCK_PICTURE` album cover extraction from first 192 KB.
 */
class RemoteMediaThumbnailFetcher(
    private val context: Context,
    private val request: RemoteThumbRequest,
    private val options: Options
) : Fetcher {

    override suspend fun fetch(): FetchResult = withContext(Dispatchers.IO) {
        val targetPx = maxOf(
            options.size.width.pxOrElse { 256 },
            options.size.height.pxOrElse { 256 }
        ).coerceIn(96, 480)

        val fileName = request.remotePath.substringAfterLast('/').ifEmpty { "file" }
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val isVideo = ext in LocalFileItem.VIDEO_EXTS
        val isAudioCoverCandidate = ext == "mp3" || ext == "flac"
        val isApk = ext == "apk"
        val preserveAlpha = ext == "png" || ext == "webp"

        val cacheDir = File(context.cacheDir, CACHE_DIR_NAME).apply { mkdirs() }
        val keyHash = sha1("${request.peer.id}|${request.remotePath}|${request.sizeBytes}|${request.lastModified}|$targetPx")
        val cacheFile = File(cacheDir, "$keyHash.webp")

        // 0. Check persistent WebP (or legacy .jpg/.png) disk cache first (~1 ms, zero network or fling delay)
        if (!isApk) {
            decodeCachedThumbnail(cacheDir, keyHash, cacheFile, preserveAlpha)?.let { cached ->
                return@withContext DrawableResult(
                    drawable = BitmapDrawable(context.resources, cached),
                    isSampled = true,
                    dataSource = DataSource.DISK
                )
            }
        }

        // 1. Zero-network fast path when remote file is already saved locally!
        val savedLocal = RemoteSavedRegistry.resolveValidLocalFile(
            context,
            request.peer.id,
            WebDavEntry(
                name = fileName,
                remotePath = request.remotePath,
                isDirectory = false,
                sizeBytes = request.sizeBytes,
                lastModified = request.lastModified
            )
        )
        if (savedLocal != null && savedLocal.exists()) {
            if (isApk) {
                val pm = context.packageManager
                @Suppress("DEPRECATION")
                val pkgInfo = runCatching { pm.getPackageArchiveInfo(savedLocal.absolutePath, 0) }.getOrNull()
                val appInfo = pkgInfo?.applicationInfo
                if (appInfo != null) {
                    appInfo.sourceDir = savedLocal.absolutePath
                    appInfo.publicSourceDir = savedLocal.absolutePath
                    val icon = runCatching { appInfo.loadIcon(pm) }.getOrNull()
                    if (icon != null) {
                        return@withContext DrawableResult(
                            drawable = icon,
                            isSampled = false,
                            dataSource = DataSource.DISK
                        )
                    }
                }
            } else if (isVideo) {
                VideoPlaybackCoordinator.waitUntilPlaybackIdle()
                val localVideoBmp = MediaThumbnailFetcher.videoLifoScheduler.withPermit {
                    currentCoroutineContext().ensureActive()
                    VideoPlaybackCoordinator.waitUntilPlaybackIdle()
                    decodeLocalVideoFrame(savedLocal, targetPx)?.also {
                        persistWebpBitmap(it, cacheFile)
                    }
                }
                if (localVideoBmp != null) {
                    return@withContext DrawableResult(
                        drawable = BitmapDrawable(context.resources, localVideoBmp),
                        isSampled = true,
                        dataSource = DataSource.DISK
                    )
                }
            } else if (isAudioCoverCandidate) {
                val coverBmp = MediaThumbnailFetcher.extractLocalAudioCover(savedLocal, targetPx)?.also {
                    persistWebpBitmap(it, cacheFile)
                }
                if (coverBmp != null) {
                    return@withContext DrawableResult(
                        drawable = BitmapDrawable(context.resources, coverBmp),
                        isSampled = true,
                        dataSource = DataSource.DISK
                    )
                }
            } else {
                val localImgBmp = decodeSampledFile(savedLocal, targetPx, preserveAlpha = preserveAlpha)?.also {
                    persistWebpBitmap(it, cacheFile)
                }
                if (localImgBmp != null) {
                    return@withContext DrawableResult(
                        drawable = BitmapDrawable(context.resources, localImgBmp),
                        isSampled = true,
                        dataSource = DataSource.DISK
                    )
                }
            }
        }

        if (isApk) {
            throw IOException("远端未保存 APK 不预拉取整包图标")
        }

        // Wait briefly if user is actively flinging at high velocity so transient off-screen rows cancel cleanly
        ThumbnailScrollCoordinator.awaitScrollSettled()
        currentCoroutineContext().ensureActive()

        // 2. Blink dual-end ultra-fast server-side `?blink_thumb=<px>` endpoint (WebDAV peers)
        if (request.peer.protocol == RemoteProtocol.WEBDAV) {
            val serverThumbBmp = serverThumbLifoScheduler.withPermit {
                currentCoroutineContext().ensureActive()
                decodeCachedThumbnail(cacheDir, keyHash, cacheFile, preserveAlpha)?.let { return@withPermit it }
                val bytes = webDavClient.fetchServerThumbnailBytes(
                    peer = request.peer,
                    remotePath = request.remotePath,
                    targetPx = targetPx,
                    credentials = request.credentials
                )
                if (bytes != null && bytes.isNotEmpty()) {
                    decodeSampledBytes(bytes, targetPx, preserveAlpha = preserveAlpha)?.also {
                        persistWebpBitmap(it, cacheFile)
                    }
                } else null
            }
            if (serverThumbBmp != null) {
                return@withContext DrawableResult(
                    drawable = BitmapDrawable(context.resources, serverThumbBmp),
                    isSampled = true,
                    dataSource = DataSource.NETWORK
                )
            }
        }

        // 3a. Embedded audio album cover (`.mp3` ID3v2 APIC / `.flac` METADATA_BLOCK_PICTURE)
        if (isAudioCoverCandidate) {
            val audioCoverBmp = remoteImageLifoScheduler.withPermit {
                currentCoroutineContext().ensureActive()
                decodeCachedThumbnail(cacheDir, keyHash, cacheFile, preserveAlpha = false)?.let { return@withPermit it }
                val head = readHeadBytes(request, AUDIO_COVER_HEAD_BYTES)
                val imgBytes = if (head != null) EmbeddedAudioCoverExtractor.extractCoverImageBytes(head) else null
                if (imgBytes != null) {
                    decodeSampledBytes(imgBytes, targetPx, preserveAlpha = false)?.also {
                        persistWebpBitmap(it, cacheFile)
                    }
                } else null
            } ?: throw IOException("未检测到远端音频内嵌封面：${request.remotePath}")

            return@withContext DrawableResult(
                drawable = BitmapDrawable(context.resources, audioCoverBmp),
                isSampled = true,
                dataSource = DataSource.NETWORK
            )
        }

        // 3b. Remote video thumbnail via unified localhost RemoteStreamProxyServer (all 4 protocols, LIFO prioritized!)
        if (isVideo) {
            VideoPlaybackCoordinator.waitUntilPlaybackIdle()
            val videoBmp = remoteVideoLifoScheduler.withPermit {
                currentCoroutineContext().ensureActive()
                VideoPlaybackCoordinator.waitUntilPlaybackIdle()
                decodeCachedThumbnail(cacheDir, keyHash, cacheFile, preserveAlpha = false)?.let { return@withPermit it }
                decodeRemoteVideoFrame(request, targetPx)?.also { persistWebpBitmap(it, cacheFile) }
            } ?: throw IOException("无法生成远端视频缩略图：${request.remotePath}")

            return@withContext DrawableResult(
                drawable = BitmapDrawable(context.resources, videoBmp),
                isSampled = true,
                dataSource = DataSource.NETWORK
            )
        }

        // 3c. Network image fetch under 4-permit LIFO scheduler
        val bitmap = remoteImageLifoScheduler.withPermit {
            currentCoroutineContext().ensureActive()
            decodeCachedThumbnail(cacheDir, keyHash, cacheFile, preserveAlpha)?.let { return@withPermit it }

            val isJpeg = ext == "jpg" || ext == "jpeg"
            if (isJpeg) {
                val headBytes = readHeadBytes(request, EXIF_HEAD_BYTES)
                if (headBytes != null && headBytes.isNotEmpty()) {
                    val exifBmp = runCatching {
                        ExifInterface(ByteArrayInputStream(headBytes)).thumbnailBitmap
                    }.getOrNull()
                    if (exifBmp != null && exifBmp.width >= 64 && exifBmp.height >= 64) {
                        persistWebpBitmap(exifBmp, cacheFile)
                        return@withPermit exifBmp
                    }
                    if (request.sizeBytes in 1L..EXIF_HEAD_BYTES.toLong()) {
                        val direct = decodeSampledBytes(headBytes, targetPx, preserveAlpha = false)
                        if (direct != null) {
                            persistWebpBitmap(direct, cacheFile)
                            return@withPermit direct
                        }
                    }
                }
            } else if (request.sizeBytes in 1L..SMALL_IMAGE_INLINE_BYTES.toLong()) {
                val fullSmall = readHeadBytes(request, request.sizeBytes.toInt())
                if (fullSmall != null && fullSmall.isNotEmpty()) {
                    val direct = decodeSampledBytes(fullSmall, targetPx, preserveAlpha = preserveAlpha)
                    if (direct != null) {
                        persistWebpBitmap(direct, cacheFile)
                        return@withPermit direct
                    }
                }
            }

            currentCoroutineContext().ensureActive()
            if (request.sizeBytes > MAX_FALLBACK_DOWNLOAD_BYTES) return@withPermit null
            val tmpDownload = File(cacheDir, "${keyHash}.dl.tmp")
            try {
                downloadToTempCancellable(request, tmpDownload)
                currentCoroutineContext().ensureActive()
                val decoded = decodeSampledFile(tmpDownload, targetPx, preserveAlpha = preserveAlpha)
                if (decoded != null) {
                    persistWebpBitmap(decoded, cacheFile)
                }
                decoded
            } finally {
                tmpDownload.delete()
            }
        } ?: throw IOException("无法生成远端缩略图：${request.remotePath}")

        DrawableResult(
            drawable = BitmapDrawable(context.resources, bitmap),
            isSampled = true,
            dataSource = DataSource.NETWORK
        )
    }

    private fun decodeCachedThumbnail(
        cacheDir: File,
        keyHash: String,
        webpFile: File,
        preserveAlpha: Boolean
    ): Bitmap? {
        val opts = BitmapFactory.Options().apply {
            inPreferredConfig = if (preserveAlpha) Bitmap.Config.ARGB_8888 else Bitmap.Config.RGB_565
        }
        if (webpFile.exists() && webpFile.length() > 0L) {
            runCatching { BitmapFactory.decodeFile(webpFile.absolutePath, opts) }.getOrNull()?.let { return it }
        }
        val legacyFile = File(cacheDir, "$keyHash.${if (preserveAlpha) "png" else "jpg"}")
        if (legacyFile.exists() && legacyFile.length() > 0L) {
            runCatching { BitmapFactory.decodeFile(legacyFile.absolutePath, opts) }.getOrNull()?.let { return it }
        }
        return null
    }

    private fun decodeLocalVideoFrame(videoFile: File, targetPx: Int): Bitmap? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val bmp = runCatching {
                ThumbnailUtils.createVideoThumbnail(videoFile, Size(targetPx, targetPx), null)
            }.getOrNull()
            if (bmp != null) return bmp
        }
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(videoFile.absolutePath)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                retriever.getScaledFrameAtTime(-1L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, targetPx, targetPx)
            } else {
                retriever.getFrameAtTime(-1L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            }
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun decodeRemoteVideoFrame(req: RemoteThumbRequest, targetPx: Int): Bitmap? {
        val fileName = req.remotePath.substringAfterLast('/').ifEmpty { "video.mp4" }
        val proxyUrl = RemoteStreamProxyServer.registerStream(
            peer = req.peer,
            remotePath = req.remotePath,
            fileName = fileName,
            sizeBytes = req.sizeBytes,
            credentials = req.credentials
        )

        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(proxyUrl, emptyMap())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                retriever.getScaledFrameAtTime(
                    1_000_000L,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    targetPx,
                    targetPx
                ) ?: retriever.getScaledFrameAtTime(
                    0L,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    targetPx,
                    targetPx
                )
            } else {
                retriever.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    ?: retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            }
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private suspend fun readHeadBytes(req: RemoteThumbRequest, maxBytes: Int): ByteArray? {
        return when (req.peer.protocol) {
            RemoteProtocol.WEBDAV -> webDavClient.readHeadBytes(req.peer, req.remotePath, maxBytes, req.credentials)
            RemoteProtocol.SFTP -> sftpClient.readHeadBytes(req.peer, req.remotePath, maxBytes, req.credentials)
            RemoteProtocol.SMB -> smbClient.readHeadBytes(req.peer, req.remotePath, maxBytes, req.credentials)
            RemoteProtocol.NFS -> nfsClient.readHeadBytes(req.peer, req.remotePath, maxBytes)
        }
    }

    private suspend fun downloadToTempCancellable(req: RemoteThumbRequest, dest: File) {
        val ctx = currentCoroutineContext()
        val guard: (Long, Long) -> Unit = { _, _ -> ctx.ensureActive() }
        when (req.peer.protocol) {
            RemoteProtocol.WEBDAV -> webDavClient.downloadFile(req.peer, req.remotePath, dest, req.credentials, guard)
            RemoteProtocol.SFTP -> sftpClient.downloadFile(req.peer, req.remotePath, dest, req.credentials, guard)
            RemoteProtocol.SMB -> smbClient.downloadFile(req.peer, req.remotePath, dest, req.credentials, guard)
            RemoteProtocol.NFS -> nfsClient.downloadFile(req.peer, req.remotePath, dest, guard)
        }
    }

    private fun decodeSampledBytes(bytes: ByteArray, targetPx: Int, preserveAlpha: Boolean = false): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val sample = computeInSampleSize(bounds.outWidth, bounds.outHeight, targetPx)
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = if (preserveAlpha) Bitmap.Config.ARGB_8888 else Bitmap.Config.RGB_565
        }
        return runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) }.getOrNull()
    }

    private fun decodeSampledFile(file: File, targetPx: Int, preserveAlpha: Boolean = false): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val sample = computeInSampleSize(bounds.outWidth, bounds.outHeight, targetPx)
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = if (preserveAlpha) Bitmap.Config.ARGB_8888 else Bitmap.Config.RGB_565
        }
        return runCatching { BitmapFactory.decodeFile(file.absolutePath, opts) }.getOrNull()
    }

    class Factory(private val context: Context) : Fetcher.Factory<RemoteThumbRequest> {
        override fun create(
            data: RemoteThumbRequest,
            options: Options,
            imageLoader: ImageLoader
        ): Fetcher = RemoteMediaThumbnailFetcher(context, data, options)
    }

    companion object {
        private const val CACHE_DIR_NAME = "blink_remote_thumbs"
        private const val EXIF_HEAD_BYTES = 64 * 1024
        private const val SMALL_IMAGE_INLINE_BYTES = 256 * 1024
        private const val AUDIO_COVER_HEAD_BYTES = 192 * 1024
        private const val MAX_FALLBACK_DOWNLOAD_BYTES = 24L * 1024L * 1024L

        private val serverThumbLifoScheduler = LifoPermitScheduler(maxPermits = 6)
        private val remoteImageLifoScheduler = LifoPermitScheduler(maxPermits = 4)
        private val remoteVideoLifoScheduler = LifoPermitScheduler(maxPermits = 3)

        private val webDavClient = BlinkWebDavClient()
        private val sftpClient = BlinkSftpClient()
        private val smbClient = BlinkSmbClient()
        private val nfsClient = BlinkNfsClient()

        internal fun computeInSampleSize(rawW: Int, rawH: Int, reqPx: Int): Int {
            if (rawW <= 0 || rawH <= 0) return 1
            var sample = 1
            val maxSide = maxOf(rawW, rawH)
            while ((maxSide / sample) > reqPx * 2) {
                sample *= 2
            }
            return sample
        }

        internal fun persistWebpBitmap(bitmap: Bitmap, dest: File, quality: Int = 80) {
            runCatching {
                val tmp = File(dest.parentFile, "${dest.name}.tmp")
                @Suppress("DEPRECATION")
                val fmt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    Bitmap.CompressFormat.WEBP_LOSSY
                } else {
                    Bitmap.CompressFormat.WEBP
                }
                FileOutputStream(tmp).use { out -> bitmap.compress(fmt, quality, out) }
                if (!tmp.renameTo(dest)) tmp.delete()
            }
        }

        private fun sha1(raw: String): String {
            val digest = MessageDigest.getInstance("SHA-1").digest(raw.toByteArray())
            return digest.joinToString("") { "%02x".format(it) }
        }
    }
}
