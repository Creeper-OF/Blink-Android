package com.creeperof.blink.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.os.Build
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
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
 * All-protocol remote image & video thumbnail fetcher (WebDAV / SFTP / SMB / NFS):
 * 1. Persistent JPEG disk cache under cacheDir/blink_remote_thumbs (~1ms hit on revisit/restart).
 * 2. Concurrency capped at 3 simultaneous image fetches (and 2 simultaneous video frame decodes)
 *    so browsing large NAS media folders never floods the NAS or stalls directory navigation.
 * 3. For JPEG photos, reads only the first 64 KB to extract the embedded EXIF thumbnail first.
 * 4. For videos, extracts a single keyframe over HTTP Range streaming (direct WebDAV or localhost
 *    RemoteStreamProxyServer for SFTP/SMB/NFS) without downloading the full video file.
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

        val cacheDir = File(context.cacheDir, CACHE_DIR_NAME).apply { mkdirs() }
        val keyHash = sha1("${request.peer.id}|${request.remotePath}|${request.sizeBytes}|${request.lastModified}|$targetPx")
        val cacheFile = File(cacheDir, "$keyHash.jpg")

        // 1. Persistent disk cache hit (~1 ms)
        if (cacheFile.exists() && cacheFile.length() > 0L) {
            val cached = runCatching { BitmapFactory.decodeFile(cacheFile.absolutePath) }.getOrNull()
            if (cached != null) {
                return@withContext DrawableResult(
                    drawable = BitmapDrawable(context.resources, cached),
                    isSampled = true,
                    dataSource = DataSource.DISK
                )
            }
        }

        val ext = request.remotePath.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val isVideo = ext in LocalFileItem.VIDEO_EXTS

        // 2a. Remote video thumbnail via HTTP Range stream + MediaMetadataRetriever (2-permit cap)
        if (isVideo) {
            val videoBmp = remoteVideoThumbSemaphore.withPermit {
                if (cacheFile.exists() && cacheFile.length() > 0L) {
                    return@withPermit runCatching { BitmapFactory.decodeFile(cacheFile.absolutePath) }.getOrNull()
                }
                decodeRemoteVideoFrame(request, targetPx)?.also { persistJpeg(it, cacheFile) }
            } ?: throw IOException("无法生成远端视频缩略图：${request.remotePath}")

            return@withContext DrawableResult(
                drawable = BitmapDrawable(context.resources, videoBmp),
                isSampled = true,
                dataSource = DataSource.NETWORK
            )
        }

        // 2b. Network image fetch under 3-permit semaphore
        val bitmap = remoteThumbSemaphore.withPermit {
            if (cacheFile.exists() && cacheFile.length() > 0L) {
                return@withPermit runCatching { BitmapFactory.decodeFile(cacheFile.absolutePath) }.getOrNull()
            }

            val isJpeg = ext == "jpg" || ext == "jpeg"

            // Fast EXIF path: read only first 64 KB for embedded JPEG thumbnail
            if (isJpeg) {
                val headBytes = readHeadBytes(request, EXIF_HEAD_BYTES)
                if (headBytes != null && headBytes.isNotEmpty()) {
                    val exifBmp = runCatching {
                        ExifInterface(ByteArrayInputStream(headBytes)).thumbnailBitmap
                    }.getOrNull()
                    if (exifBmp != null && exifBmp.width >= 64 && exifBmp.height >= 64) {
                        persistJpeg(exifBmp, cacheFile)
                        return@withPermit exifBmp
                    }
                    // If the entire JPEG itself fits inside the 64 KB read, decode directly!
                    if (request.sizeBytes in 1L..EXIF_HEAD_BYTES.toLong()) {
                        val direct = decodeSampledBytes(headBytes, targetPx)
                        if (direct != null) {
                            persistJpeg(direct, cacheFile)
                            return@withPermit direct
                        }
                    }
                }
            }

            // Fallback: download small/medium image (<= 12 MB) into temp file & decode downsampled
            if (request.sizeBytes > MAX_FALLBACK_DOWNLOAD_BYTES) return@withPermit null
            val tmpDownload = File(cacheDir, "${keyHash}.dl.tmp")
            try {
                downloadToTemp(request, tmpDownload)
                val decoded = decodeSampledFile(tmpDownload, targetPx)
                if (decoded != null) {
                    persistJpeg(decoded, cacheFile)
                }
                decoded
            } catch (_: Throwable) {
                null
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

    private fun decodeRemoteVideoFrame(req: RemoteThumbRequest, targetPx: Int): Bitmap? {
        val fileName = req.remotePath.substringAfterLast('/').ifEmpty { "video.mp4" }
        val (url, headers) = if (req.peer.protocol == RemoteProtocol.WEBDAV) {
            val u = webDavClient.buildDavUrl(req.peer, req.remotePath, isDirectory = false)
            val auth = webDavClient.buildAuthHeader(req.credentials)
            val h = if (auth != null) mapOf("Authorization" to auth) else emptyMap()
            u to h
        } else {
            val proxyUrl = RemoteStreamProxyServer.registerStream(
                peer = req.peer,
                remotePath = req.remotePath,
                fileName = fileName,
                sizeBytes = req.sizeBytes,
                credentials = req.credentials
            )
            proxyUrl to emptyMap()
        }

        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(url, headers)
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

    private suspend fun downloadToTemp(req: RemoteThumbRequest, dest: File) {
        when (req.peer.protocol) {
            RemoteProtocol.WEBDAV -> webDavClient.downloadFile(req.peer, req.remotePath, dest, req.credentials)
            RemoteProtocol.SFTP -> sftpClient.downloadFile(req.peer, req.remotePath, dest, req.credentials)
            RemoteProtocol.SMB -> smbClient.downloadFile(req.peer, req.remotePath, dest, req.credentials)
            RemoteProtocol.NFS -> nfsClient.downloadFile(req.peer, req.remotePath, dest)
        }
    }

    private fun decodeSampledBytes(bytes: ByteArray, targetPx: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val sample = computeInSampleSize(bounds.outWidth, bounds.outHeight, targetPx)
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        return runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) }.getOrNull()
    }

    private fun decodeSampledFile(file: File, targetPx: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val sample = computeInSampleSize(bounds.outWidth, bounds.outHeight, targetPx)
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        return runCatching { BitmapFactory.decodeFile(file.absolutePath, opts) }.getOrNull()
    }

    private fun computeInSampleSize(rawW: Int, rawH: Int, reqPx: Int): Int {
        if (rawW <= 0 || rawH <= 0) return 1
        var sample = 1
        val maxSide = maxOf(rawW, rawH)
        while ((maxSide / sample) > reqPx * 2) {
            sample *= 2
        }
        return sample
    }

    private fun persistJpeg(bitmap: Bitmap, dest: File) {
        runCatching {
            val tmp = File(dest.parentFile, "${dest.name}.tmp")
            FileOutputStream(tmp).use { out -> bitmap.compress(Bitmap.CompressFormat.JPEG, 82, out) }
            if (!tmp.renameTo(dest)) tmp.delete()
        }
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
        private const val MAX_FALLBACK_DOWNLOAD_BYTES = 12L * 1024L * 1024L

        private val remoteThumbSemaphore = Semaphore(permits = 3)
        private val remoteVideoThumbSemaphore = Semaphore(permits = 2)
        private val webDavClient = BlinkWebDavClient()
        private val sftpClient = BlinkSftpClient()
        private val smbClient = BlinkSmbClient()
        private val nfsClient = BlinkNfsClient()

        private fun sha1(raw: String): String {
            val digest = MessageDigest.getInstance("SHA-1").digest(raw.toByteArray())
            return digest.joinToString("") { "%02x".format(it) }
        }
    }
}
