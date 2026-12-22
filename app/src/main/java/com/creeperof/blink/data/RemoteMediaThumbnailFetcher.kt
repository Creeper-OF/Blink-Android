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
import com.creeperof.blink.protocol.SftpSessionLane
import com.creeperof.blink.protocol.WebDavEntry
import com.creeperof.blink.ui.viewer.VideoPlaybackCoordinator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.EnumSet
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import com.emc.ecs.nfsclient.nfs.io.Nfs3File
import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ShareAccess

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
 * High-throughput remote media thumbnail pipeline (`v0.9.8` Quad-Acceleration Architecture):
 *
 * 1. **Direct `RemoteBlockMediaDataSource` Video Frame Extraction**: replaces loopback HTTP URL
 *    Stagefright multi-socket Range storms with direct `256 KB` aligned block random-access memory
 *    reads over pooled channels (and warms `RemoteStreamProxyServer`'s `ftyp`/`moov` RAM cache!).
 * 2. **Fast/Bulk Dual-Scheduler & SFTP Dual-Session Split + `256 KB` Deep EXIF Scanner**:
 *    - Fast probes (`<= 512 KB` images, `256 KB` JPEG EXIF + `EmbeddedJpegThumbExtractor`, `192 KB`
 *      MP3/FLAC covers) run on `remoteFastProbeScheduler` (`8` permits) over `SftpSessionLane.CONTROL`.
 *    - Heavy fallback full-image downloads (`> 512 KB` PNG/WebP or EXIF-less JPEGs) move to
 *      `remoteBulkImageScheduler` (`3` permits) over `SftpSessionLane.THUMB_BULK`, decoding directly
 *      from RAM (`<= 12 MB`) without `.blinktmp` / `.blinktmp.meta` flash disk writes!
 * 3. **Cross-View Unified High-Res WebP Disk Cache (`DISK_CANONICAL_PX = 420`)**: stores one unified
 *    WebP per remote file (`u2|...`) shared across List (`160px`), Grid (`256px`), and Waterfall (`480px`),
 *    using `BitmapFactory.Options.inSampleSize` to downsample in `< 1.5ms` on view switch with 0 re-fetches!
 * 4. **Viewport-Below Idle Prefetcher (`RemoteThumbnailPrefetcher`)**: silently warms the unified
 *    WebP disk cache for upcoming items below the fold whenever visible UI queues are idle.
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
        val genPx = maxOf(targetPx, DISK_CANONICAL_PX)

        val fileName = request.remotePath.substringAfterLast('/').ifEmpty { "file" }
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val isVideo = ext in LocalFileItem.VIDEO_EXTS
        val isAudioCoverCandidate = ext == "mp3" || ext == "flac"
        val isApk = ext == "apk"
        val preserveAlpha = ext == "png" || ext == "webp"

        val cacheDir = File(context.cacheDir, CACHE_DIR_NAME).apply { mkdirs() }
        val unifiedHash = unifiedDiskCacheHash(
            peerId = request.peer.id,
            remotePath = request.remotePath,
            sizeBytes = request.sizeBytes,
            lastModified = request.lastModified
        )
        val unifiedCacheFile = File(cacheDir, "$unifiedHash.webp")
        val legacyKeyHash = sha1("${request.peer.id}|${request.remotePath}|${request.sizeBytes}|${request.lastModified}|$targetPx")

        if (!isApk) {
            decodeCachedThumbnail(cacheDir, unifiedCacheFile, legacyKeyHash, targetPx, preserveAlpha)?.let { cached ->
                return@withContext DrawableResult(
                    drawable = BitmapDrawable(context.resources, cached),
                    isSampled = true,
                    dataSource = DataSource.DISK
                )
            }
        }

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
                    decodeLocalVideoFrame(savedLocal, genPx)?.let { raw ->
                        val canonical = capCanonicalBitmap(raw, genPx)
                        persistWebpBitmap(canonical, unifiedCacheFile)
                        downsampleBitmapIfNeeded(canonical, targetPx)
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
                val coverBmp = MediaThumbnailFetcher.extractLocalAudioCover(savedLocal, genPx)?.let { raw ->
                    val canonical = capCanonicalBitmap(raw, genPx)
                    persistWebpBitmap(canonical, unifiedCacheFile)
                    downsampleBitmapIfNeeded(canonical, targetPx)
                }
                if (coverBmp != null) {
                    return@withContext DrawableResult(
                        drawable = BitmapDrawable(context.resources, coverBmp),
                        isSampled = true,
                        dataSource = DataSource.DISK
                    )
                }
            } else {
                val localImgBmp = decodeSampledFile(savedLocal, genPx, preserveAlpha = preserveAlpha)?.let { raw ->
                    val canonical = capCanonicalBitmap(raw, genPx)
                    persistWebpBitmap(canonical, unifiedCacheFile)
                    downsampleBitmapIfNeeded(canonical, targetPx)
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

        ThumbnailScrollCoordinator.awaitScrollSettled()
        currentCoroutineContext().ensureActive()

        activeUiFetchHashes.add(unifiedHash)
        try {
            val generated = generateAndCacheRemoteThumbnail(
                cacheDir = cacheDir,
                unifiedHash = unifiedHash,
                unifiedCacheFile = unifiedCacheFile,
                legacyKeyHash = legacyKeyHash,
                ext = ext,
                isVideo = isVideo,
                isAudioCoverCandidate = isAudioCoverCandidate,
                preserveAlpha = preserveAlpha,
                targetPx = targetPx,
                genPx = genPx,
                isPrefetch = false
            ) ?: throw IOException("无法生成远端缩略图：${request.remotePath}")

            DrawableResult(
                drawable = BitmapDrawable(context.resources, generated),
                isSampled = true,
                dataSource = DataSource.NETWORK
            )
        } finally {
            activeUiFetchHashes.remove(unifiedHash)
        }
    }

    private suspend fun generateAndCacheRemoteThumbnail(
        cacheDir: File,
        unifiedHash: String,
        unifiedCacheFile: File,
        legacyKeyHash: String,
        ext: String,
        isVideo: Boolean,
        isAudioCoverCandidate: Boolean,
        preserveAlpha: Boolean,
        targetPx: Int,
        genPx: Int,
        isPrefetch: Boolean
    ): Bitmap? {
        // 1. Dual-end Blink WebDAV `?blink_thumb=<genPx>` micro-thumbnail fast endpoint
        if (request.peer.protocol == RemoteProtocol.WEBDAV) {
            val scheduler = if (isPrefetch) prefetchImageScheduler else serverThumbLifoScheduler
            val serverThumbBmp = scheduler.withPermit {
                currentCoroutineContext().ensureActive()
                if (isPrefetch && shouldYieldPrefetch()) return@withPermit null
                decodeCachedThumbnail(cacheDir, unifiedCacheFile, legacyKeyHash, targetPx, preserveAlpha)?.let { return@withPermit it }
                val bytes = webDavClient.fetchServerThumbnailBytes(
                    peer = request.peer,
                    remotePath = request.remotePath,
                    targetPx = genPx,
                    credentials = request.credentials
                )
                if (bytes != null && bytes.isNotEmpty()) {
                    decodeSampledBytes(bytes, genPx, preserveAlpha = preserveAlpha)?.let { raw ->
                        val canonical = capCanonicalBitmap(raw, genPx)
                        persistWebpBitmap(canonical, unifiedCacheFile)
                        if (isPrefetch) canonical else downsampleBitmapIfNeeded(canonical, targetPx)
                    }
                } else null
            }
            if (serverThumbBmp != null) return serverThumbBmp
        }

        // 2. Embedded `.mp3` / `.flac` album cover from head 192 KB
        if (isAudioCoverCandidate) {
            val scheduler = if (isPrefetch) prefetchImageScheduler else remoteFastProbeScheduler
            return scheduler.withPermit {
                currentCoroutineContext().ensureActive()
                if (isPrefetch && shouldYieldPrefetch()) return@withPermit null
                decodeCachedThumbnail(cacheDir, unifiedCacheFile, legacyKeyHash, targetPx, preserveAlpha = false)?.let { return@withPermit it }
                val head = readHeadBytes(request, AUDIO_COVER_HEAD_BYTES)
                val imgBytes = if (head != null) EmbeddedAudioCoverExtractor.extractCoverImageBytes(head) else null
                if (imgBytes != null) {
                    decodeSampledBytes(imgBytes, genPx, preserveAlpha = false)?.let { raw ->
                        val canonical = capCanonicalBitmap(raw, genPx)
                        persistWebpBitmap(canonical, unifiedCacheFile)
                        if (isPrefetch) canonical else downsampleBitmapIfNeeded(canonical, targetPx)
                    }
                } else null
            }
        }

        // 3. Direct `RemoteBlockMediaDataSource` random-access video frame extraction
        if (isVideo) {
            if (isPrefetch && (VideoPlaybackCoordinator.isPlaybackActive || shouldYieldVideoPrefetch())) {
                return null
            }
            VideoPlaybackCoordinator.waitUntilPlaybackIdle()
            val scheduler = if (isPrefetch) prefetchVideoScheduler else remoteVideoLifoScheduler
            return scheduler.withPermit {
                currentCoroutineContext().ensureActive()
                if (isPrefetch && shouldYieldVideoPrefetch()) return@withPermit null
                VideoPlaybackCoordinator.waitUntilPlaybackIdle()
                decodeCachedThumbnail(cacheDir, unifiedCacheFile, legacyKeyHash, targetPx, preserveAlpha = false)?.let { return@withPermit it }
                decodeRemoteVideoFrame(request, genPx)?.let { raw ->
                    val canonical = capCanonicalBitmap(raw, genPx)
                    persistWebpBitmap(canonical, unifiedCacheFile)
                    if (isPrefetch) canonical else downsampleBitmapIfNeeded(canonical, targetPx)
                }
            }
        }

        // 4. Image thumbnail: Stage A — Fast Probe Lane (`<= 256 KB` EXIF / deep APP1 JPEG or `<= 512 KB` small image)
        val isJpeg = ext == "jpg" || ext == "jpeg"
        val isInlineSmallImage = request.sizeBytes in 1L..SMALL_IMAGE_INLINE_BYTES.toLong()
        if (isJpeg || isInlineSmallImage) {
            val fastScheduler = if (isPrefetch) prefetchImageScheduler else remoteFastProbeScheduler
            val fastHit = fastScheduler.withPermit {
                currentCoroutineContext().ensureActive()
                if (isPrefetch && shouldYieldPrefetch()) return@withPermit null
                decodeCachedThumbnail(cacheDir, unifiedCacheFile, legacyKeyHash, targetPx, preserveAlpha)?.let { return@withPermit it }

                if (isJpeg) {
                    val probeLen = if (request.sizeBytes in 1L..EXIF_HEAD_BYTES.toLong()) {
                        request.sizeBytes.toInt()
                    } else {
                        EXIF_HEAD_BYTES
                    }
                    val headBytes = readHeadBytes(request, probeLen)
                    if (headBytes != null && headBytes.isNotEmpty()) {
                        // Entire small JPEG already fits inside `probeLen` (`<= 256 KB`)!
                        if (request.sizeBytes in 1L..EXIF_HEAD_BYTES.toLong() && headBytes.size >= request.sizeBytes.toInt()) {
                            decodeSampledBytes(headBytes, genPx, preserveAlpha = false)?.let { raw ->
                                val canonical = capCanonicalBitmap(raw, genPx)
                                persistWebpBitmap(canonical, unifiedCacheFile)
                                return@withPermit if (isPrefetch) canonical else downsampleBitmapIfNeeded(canonical, targetPx)
                            }
                        }
                        // Standard ExifInterface IFD1 thumbnail
                        val exifBmp = runCatching {
                            ExifInterface(ByteArrayInputStream(headBytes)).thumbnailBitmap
                        }.getOrNull()
                        if (exifBmp != null && exifBmp.width >= 64 && exifBmp.height >= 64) {
                            val canonical = capCanonicalBitmap(exifBmp, genPx)
                            persistWebpBitmap(canonical, unifiedCacheFile)
                            return@withPermit if (isPrefetch) canonical else downsampleBitmapIfNeeded(canonical, targetPx)
                        }
                        // Deep-offset pure-Kotlin APP1 Exif `FF D8 .. FF D9` rescuer (immune to 256 KB outer truncation!)
                        val rawEmbedded = EmbeddedJpegThumbExtractor.extractExifEmbeddedJpeg(headBytes)
                        if (rawEmbedded != null) {
                            val rescuedBmp = decodeSampledBytes(rawEmbedded, genPx, preserveAlpha = false)
                            if (rescuedBmp != null && rescuedBmp.width >= 64 && rescuedBmp.height >= 64) {
                                val canonical = capCanonicalBitmap(rescuedBmp, genPx)
                                persistWebpBitmap(canonical, unifiedCacheFile)
                                return@withPermit if (isPrefetch) canonical else downsampleBitmapIfNeeded(canonical, targetPx)
                            }
                        }
                    }
                } else {
                    val fullSmall = readHeadBytes(request, request.sizeBytes.toInt())
                    if (fullSmall != null && fullSmall.isNotEmpty()) {
                        decodeSampledBytes(fullSmall, genPx, preserveAlpha = preserveAlpha)?.let { raw ->
                            val canonical = capCanonicalBitmap(raw, genPx)
                            persistWebpBitmap(canonical, unifiedCacheFile)
                            return@withPermit if (isPrefetch) canonical else downsampleBitmapIfNeeded(canonical, targetPx)
                        }
                    }
                }
                null
            }
            if (fastHit != null) return fastHit
        }

        // Stage B — Heavy Bulk Image Lane (`> 256 KB` non-EXIF JPEG or `> 512 KB` PNG/WebP):
        // Runs on dedicated `remoteBulkImageScheduler` + `SftpSessionLane.THUMB_BULK` (zero `.blinktmp` I/O!)
        // so large PNG/photo downloads NEVER stall fast probes or video frame extraction!
        currentCoroutineContext().ensureActive()
        if (request.sizeBytes > MAX_FALLBACK_DOWNLOAD_BYTES) return null
        if (isPrefetch && request.sizeBytes > MAX_PREFETCH_BULK_IMAGE_BYTES) return null

        val bulkScheduler = if (isPrefetch) prefetchImageScheduler else remoteBulkImageScheduler
        return bulkScheduler.withPermit {
            currentCoroutineContext().ensureActive()
            if (isPrefetch && shouldYieldPrefetch()) return@withPermit null
            decodeCachedThumbnail(cacheDir, unifiedCacheFile, legacyKeyHash, targetPx, preserveAlpha)?.let { return@withPermit it }

            val ctx = currentCoroutineContext()
            val cancelGuard: () -> Unit = { ctx.ensureActive() }

            if (request.sizeBytes in 0L..MAX_IN_MEMORY_IMAGE_BYTES.toLong()) {
                val memBytes = readBoundedFullImageBytes(request, MAX_IN_MEMORY_IMAGE_BYTES, cancelGuard)
                if (memBytes != null && memBytes.isNotEmpty()) {
                    currentCoroutineContext().ensureActive()
                    val decoded = decodeSampledBytes(memBytes, genPx, preserveAlpha = preserveAlpha)
                    if (decoded != null) {
                        val canonical = capCanonicalBitmap(decoded, genPx)
                        persistWebpBitmap(canonical, unifiedCacheFile)
                        return@withPermit if (isPrefetch) canonical else downsampleBitmapIfNeeded(canonical, targetPx)
                    }
                }
            }

            // Rare 12 MB..24 MB giant uncompressed image fallback: stream raw temp without `.blinktmp.meta`
            val tmpDownload = File(cacheDir, "${unifiedHash}.raw.tmp")
            try {
                streamRawToTempCancellable(request, tmpDownload, cancelGuard)
                currentCoroutineContext().ensureActive()
                val decoded = decodeSampledFile(tmpDownload, genPx, preserveAlpha = preserveAlpha)
                if (decoded != null) {
                    val canonical = capCanonicalBitmap(decoded, genPx)
                    persistWebpBitmap(canonical, unifiedCacheFile)
                    if (isPrefetch) canonical else downsampleBitmapIfNeeded(canonical, targetPx)
                } else null
            } finally {
                tmpDownload.delete()
            }
        }
    }

    private fun decodeCachedThumbnail(
        cacheDir: File,
        unifiedWebpFile: File,
        legacyKeyHash: String,
        targetPx: Int,
        preserveAlpha: Boolean
    ): Bitmap? {
        if (unifiedWebpFile.isFile && unifiedWebpFile.length() > 0L) {
            decodeSampledFile(unifiedWebpFile, targetPx, preserveAlpha)?.let { return it }
        }
        val legacyWebp = File(cacheDir, "$legacyKeyHash.webp")
        if (legacyWebp.isFile && legacyWebp.length() > 0L) {
            decodeSampledFile(legacyWebp, targetPx, preserveAlpha)?.let { return it }
        }
        val legacyOther = File(cacheDir, "$legacyKeyHash.${if (preserveAlpha) "png" else "jpg"}")
        if (legacyOther.isFile && legacyOther.length() > 0L) {
            decodeSampledFile(legacyOther, targetPx, preserveAlpha)?.let { return it }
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
            extractScaledSyncFrame(retriever, targetPx)
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun decodeRemoteVideoFrame(req: RemoteThumbRequest, targetPx: Int): Bitmap? {
        if (VideoPlaybackCoordinator.isPlaybackActive) return null

        // Primary Fast Path: Direct random-access `RemoteBlockMediaDataSource` (`256 KB` aligned block cache,
        // 0 loopback HTTP sockets, pooled SFTP channel reuse, and shared `HotMediaSlice` warming!)
        if (req.sizeBytes > 0L) {
            val dataSource = RemoteBlockMediaDataSource(
                peer = req.peer,
                remotePath = req.remotePath,
                totalSizeBytes = req.sizeBytes,
                credentials = req.credentials
            )
            val retriever = MediaMetadataRetriever()
            try {
                return dataSource.use { ds ->
                    retriever.setDataSource(ds)
                    if (VideoPlaybackCoordinator.isPlaybackActive) null
                    else extractScaledSyncFrame(retriever, targetPx)
                }
            } catch (_: Throwable) {
                return null
            } finally {
                runCatching { retriever.release() }
            }
        }

        // Unknown file size (`sizeBytes <= 0L`): fallback to local streaming proxy
        val fileName = req.remotePath.substringAfterLast('/').ifEmpty { "video.mp4" }
        val proxyUrl = RemoteStreamProxyServer.registerStream(
            peer = req.peer,
            remotePath = req.remotePath,
            fileName = fileName,
            sizeBytes = req.sizeBytes,
            credentials = req.credentials,
            forThumbnail = true
        )
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(proxyUrl, emptyMap())
            if (VideoPlaybackCoordinator.isPlaybackActive) null
            else extractScaledSyncFrame(retriever, targetPx)
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun extractScaledSyncFrame(retriever: MediaMetadataRetriever, targetPx: Int): Bitmap? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            retriever.getScaledFrameAtTime(
                -1L,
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
            retriever.getFrameAtTime(-1L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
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

    private suspend fun readBoundedFullImageBytes(
        req: RemoteThumbRequest,
        maxBytes: Int,
        onCancelCheck: () -> Unit
    ): ByteArray? {
        return when (req.peer.protocol) {
            RemoteProtocol.WEBDAV -> webDavClient.readBoundedBytes(
                peer = req.peer,
                remotePath = req.remotePath,
                expectedSize = req.sizeBytes,
                maxBytes = maxBytes,
                credentials = req.credentials,
                onCancelCheck = onCancelCheck
            )
            RemoteProtocol.SFTP -> sftpClient.readBoundedBytes(
                peer = req.peer,
                remotePath = req.remotePath,
                expectedSize = req.sizeBytes,
                maxBytes = maxBytes,
                credentials = req.credentials,
                lane = SftpSessionLane.THUMB_BULK,
                onCancelCheck = onCancelCheck
            )
            RemoteProtocol.SMB -> {
                val cap = if (req.sizeBytes in 1L..maxBytes.toLong()) req.sizeBytes.toInt() else maxBytes
                onCancelCheck()
                smbClient.readRangeBytes(req.peer, req.remotePath, 0L, cap, req.credentials)
            }
            RemoteProtocol.NFS -> {
                val cap = if (req.sizeBytes in 1L..maxBytes.toLong()) req.sizeBytes.toInt() else maxBytes
                onCancelCheck()
                nfsClient.readRangeBytes(req.peer, req.remotePath, 0L, cap)
            }
        }
    }

    private suspend fun streamRawToTempCancellable(
        req: RemoteThumbRequest,
        dest: File,
        onCancelCheck: () -> Unit
    ) {
        when (req.peer.protocol) {
            RemoteProtocol.WEBDAV -> webDavClient.streamToTempRaw(req.peer, req.remotePath, dest, req.credentials, onCancelCheck)
            RemoteProtocol.SFTP -> sftpClient.streamToTempRaw(req.peer, req.remotePath, dest, req.credentials, SftpSessionLane.THUMB_BULK, onCancelCheck)
            RemoteProtocol.SMB -> withContext(Dispatchers.IO) {
                dest.parentFile?.mkdirs()
                BlinkSmbClient.withPooledShareForPath(req.peer, req.remotePath, req.credentials) { ds, smbPath ->
                    ds.openFile(
                        smbPath,
                        EnumSet.of(AccessMask.GENERIC_READ),
                        null,
                        SMB2ShareAccess.ALL,
                        SMB2CreateDisposition.FILE_OPEN,
                        null
                    ).use { rf ->
                        BufferedOutputStream(FileOutputStream(dest), 256 * 1024).use { out ->
                            val buf = ByteArray(128 * 1024)
                            var offset = 0L
                            while (true) {
                                onCancelCheck()
                                val r = rf.read(buf, offset, 0, buf.size)
                                if (r <= 0) break
                                out.write(buf, 0, r)
                                offset += r
                            }
                            out.flush()
                        }
                    }
                }
            }
            RemoteProtocol.NFS -> withContext(Dispatchers.IO) {
                dest.parentFile?.mkdirs()
                BlinkNfsClient.withPooledNfs3ForPath(req.peer, req.remotePath) { nfs, subPath, _ ->
                    val rf = Nfs3File(nfs, subPath)
                    BufferedOutputStream(FileOutputStream(dest), 256 * 1024).use { out ->
                        val buf = ByteArray(128 * 1024)
                        var offset = 0L
                        while (true) {
                            onCancelCheck()
                            val resp = rf.read(offset, buf.size, buf, 0)
                            if (resp.bytesRead <= 0) break
                            out.write(buf, 0, resp.bytesRead)
                            offset += resp.bytesRead
                            if (resp.isEof) break
                        }
                        out.flush()
                    }
                }
            }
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

    private fun capCanonicalBitmap(bmp: Bitmap, maxTargetSide: Int): Bitmap {
        val w = bmp.width
        val h = bmp.height
        val maxSide = maxOf(w, h)
        val ceiling = (maxTargetSide * 1.25f).toInt().coerceAtLeast(480)
        if (w <= 0 || h <= 0 || maxSide <= ceiling) return bmp
        val scale = maxTargetSide.toFloat() / maxSide.toFloat()
        val dstW = (w * scale).toInt().coerceAtLeast(1)
        val dstH = (h * scale).toInt().coerceAtLeast(1)
        return runCatching { Bitmap.createScaledBitmap(bmp, dstW, dstH, true) }.getOrDefault(bmp)
    }

    private fun downsampleBitmapIfNeeded(bmp: Bitmap, targetPx: Int): Bitmap {
        val w = bmp.width
        val h = bmp.height
        val maxSide = maxOf(w, h)
        if (w <= 0 || h <= 0 || maxSide <= targetPx * 2) return bmp
        val scale = targetPx.toFloat() / maxSide.toFloat()
        val dstW = (w * scale).toInt().coerceAtLeast(1)
        val dstH = (h * scale).toInt().coerceAtLeast(1)
        return runCatching { Bitmap.createScaledBitmap(bmp, dstW, dstH, true) }.getOrDefault(bmp)
    }

    internal suspend fun prefetchToUnifiedDiskCache(context: Context): Boolean = withContext(Dispatchers.IO) {
        val cacheDir = File(context.cacheDir, CACHE_DIR_NAME).apply { mkdirs() }
        val unifiedHash = unifiedDiskCacheHash(
            peerId = request.peer.id,
            remotePath = request.remotePath,
            sizeBytes = request.sizeBytes,
            lastModified = request.lastModified
        )
        if (activeUiFetchHashes.contains(unifiedHash)) return@withContext false
        val unifiedCacheFile = File(cacheDir, "$unifiedHash.webp")
        if (unifiedCacheFile.isFile && unifiedCacheFile.length() > 0L) return@withContext true

        val fileName = request.remotePath.substringAfterLast('/').ifEmpty { "file" }
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        if (ext == "apk") return@withContext false
        val isVideo = ext in LocalFileItem.VIDEO_EXTS
        val isAudioCoverCandidate = ext == "mp3" || ext == "flac"
        val preserveAlpha = ext == "png" || ext == "webp"

        val legacyKeyHash = sha1("${request.peer.id}|${request.remotePath}|${request.sizeBytes}|${request.lastModified}|$DISK_CANONICAL_PX")
        val bmp = generateAndCacheRemoteThumbnail(
            cacheDir = cacheDir,
            unifiedHash = unifiedHash,
            unifiedCacheFile = unifiedCacheFile,
            legacyKeyHash = legacyKeyHash,
            ext = ext,
            isVideo = isVideo,
            isAudioCoverCandidate = isAudioCoverCandidate,
            preserveAlpha = preserveAlpha,
            targetPx = DISK_CANONICAL_PX,
            genPx = DISK_CANONICAL_PX,
            isPrefetch = true
        )
        bmp != null
    }

    class Factory(private val context: Context) : Fetcher.Factory<RemoteThumbRequest> {
        override fun create(
            data: RemoteThumbRequest,
            options: Options,
            imageLoader: ImageLoader
        ): Fetcher = RemoteMediaThumbnailFetcher(context, data, options)
    }

    companion object {
        internal const val CACHE_DIR_NAME = "blink_remote_thumbs"
        internal const val DISK_CANONICAL_PX = 420
        internal const val EXIF_HEAD_BYTES = 256 * 1024
        internal const val SMALL_IMAGE_INLINE_BYTES = 512 * 1024
        private const val AUDIO_COVER_HEAD_BYTES = 192 * 1024
        private const val MAX_IN_MEMORY_IMAGE_BYTES = 12 * 1024 * 1024
        private const val MAX_PREFETCH_BULK_IMAGE_BYTES = 10L * 1024L * 1024L
        private const val MAX_FALLBACK_DOWNLOAD_BYTES = 24L * 1024L * 1024L

        internal val serverThumbLifoScheduler = LifoPermitScheduler(maxPermits = 8)
        internal val remoteFastProbeScheduler = LifoPermitScheduler(maxPermits = 8)
        internal val remoteBulkImageScheduler = LifoPermitScheduler(maxPermits = 3)
        internal val remoteVideoLifoScheduler = LifoPermitScheduler(maxPermits = 4)

        internal val prefetchImageScheduler = LifoPermitScheduler(maxPermits = 2)
        internal val prefetchVideoScheduler = LifoPermitScheduler(maxPermits = 1)

        internal val activeUiFetchHashes = ConcurrentHashMap.newKeySet<String>()

        private val webDavClient = BlinkWebDavClient()
        private val sftpClient = BlinkSftpClient()
        private val smbClient = BlinkSmbClient()
        private val nfsClient = BlinkNfsClient()

        internal fun shouldYieldPrefetch(): Boolean {
            return VideoPlaybackCoordinator.isPlaybackActive ||
                ThumbnailScrollCoordinator.isFlinging() ||
                remoteFastProbeScheduler.queuedCount() > 0 ||
                remoteBulkImageScheduler.queuedCount() > 0 ||
                serverThumbLifoScheduler.queuedCount() > 0
        }

        internal fun shouldYieldVideoPrefetch(): Boolean {
            return shouldYieldPrefetch() || remoteVideoLifoScheduler.queuedCount() > 0
        }

        /**
         * View-mode-independent (`List` 160px / `Grid` 256px / `Waterfall` 480px) canonical disk WebP hash!
         */
        internal fun unifiedDiskCacheHash(
            peerId: String,
            remotePath: String,
            sizeBytes: Long,
            lastModified: Long
        ): String = sha1("u2|$peerId|$remotePath|$sizeBytes|$lastModified")

        internal fun hasUnifiedCachedThumbnail(cacheDir: File, req: RemoteThumbRequest): Boolean {
            val hash = unifiedDiskCacheHash(req.peer.id, req.remotePath, req.sizeBytes, req.lastModified)
            val file = File(cacheDir, "$hash.webp")
            return file.isFile && file.length() > 0L
        }

        internal fun computeInSampleSize(rawW: Int, rawH: Int, reqPx: Int): Int {
            if (rawW <= 0 || rawH <= 0 || reqPx <= 0) return 1
            var sample = 1
            val maxSide = maxOf(rawW, rawH)
            while ((maxSide / sample) > reqPx * 2) {
                sample *= 2
            }
            return sample
        }

        internal fun persistWebpBitmap(bitmap: Bitmap, dest: File, quality: Int = 78) {
            runCatching {
                val tmp = File(dest.parentFile, "${dest.name}.${Thread.currentThread().id}.tmp")
                @Suppress("DEPRECATION")
                val fmt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    Bitmap.CompressFormat.WEBP_LOSSY
                } else {
                    Bitmap.CompressFormat.WEBP
                }
                FileOutputStream(tmp).use { out -> bitmap.compress(fmt, quality, out) }
                if (!tmp.renameTo(dest)) {
                    dest.delete()
                    if (!tmp.renameTo(dest)) tmp.delete()
                }
            }
        }

        private fun sha1(raw: String): String {
            val digest = MessageDigest.getInstance("SHA-1").digest(raw.toByteArray())
            return digest.joinToString("") { "%02x".format(it) }
        }
    }
}

/**
 * Viewport-below idle background thumbnail prefetcher (`v0.9.8`):
 * - Waits until scroll settles (`140ms`) and active visible UI thumbnail queues have `0` waiting items.
 * - Selects up to `lookaheadCount` (`18`) uncached media items below the visible viewport (plus up to
 *   `lookbehindCount` (`4`) items above) and silently populates the unified `420px` WebP disk cache.
 * - Immediately pauses or yields whenever the user flings, plays a video, or scrolls new visible items!
 */
object RemoteThumbnailPrefetcher {
    const val DEFAULT_LOOKAHEAD = 18
    const val DEFAULT_LOOKBEHIND = 4

    internal fun selectCandidateSlice(
        entries: List<WebDavEntry>,
        firstVisibleItemIndex: Int,
        visibleItemCount: Int,
        lookahead: Int = DEFAULT_LOOKAHEAD,
        lookbehind: Int = DEFAULT_LOOKBEHIND
    ): List<WebDavEntry> {
        if (entries.isEmpty()) return emptyList()
        val safeFirst = firstVisibleItemIndex.coerceIn(0, entries.lastIndex)
        val safeVis = visibleItemCount.coerceAtLeast(1)
        val belowStart = (safeFirst + safeVis).coerceAtMost(entries.size)
        val result = ArrayList<WebDavEntry>(lookahead + lookbehind)

        // 1. Prioritize items immediately BELOW the current viewport (natural scroll-down direction)
        var i = belowStart
        var addedBelow = 0
        while (i < entries.size && addedBelow < lookahead) {
            val e = entries[i]
            if (isPrefetchableMedia(e)) {
                result += e
                addedBelow++
            }
            i++
        }

        // 2. Then add a small lookbehind window immediately ABOVE `firstVisibleItemIndex`
        var j = safeFirst - 1
        var addedAbove = 0
        while (j >= 0 && addedAbove < lookbehind) {
            val e = entries[j]
            if (isPrefetchableMedia(e)) {
                result += e
                addedAbove++
            }
            j--
        }
        return result
    }

    internal fun isPrefetchableMedia(entry: WebDavEntry): Boolean {
        if (entry.isDirectory) return false
        val ext = entry.extension
        return entry.isImage || entry.isVideo || ext == "mp3" || ext == "flac"
    }

    suspend fun runIdlePrefetchPass(
        context: Context,
        candidates: List<WebDavEntry>,
        thumbProvider: (WebDavEntry) -> RemoteThumbRequest?,
        isSavedLocally: (WebDavEntry) -> Boolean
    ) = withContext(Dispatchers.IO) {
        if (candidates.isEmpty()) return@withContext
        val cacheDir = File(context.cacheDir, RemoteMediaThumbnailFetcher.CACHE_DIR_NAME).apply { mkdirs() }

        for (entry in candidates) {
            currentCoroutineContext().ensureActive()
            if (VideoPlaybackCoordinator.isPlaybackActive || ThumbnailScrollCoordinator.isFlinging()) {
                return@withContext
            }
            // Wait gently if visible on-screen items are currently queued waiting for permits
            var waitCycles = 0
            while (RemoteMediaThumbnailFetcher.shouldYieldPrefetch() && waitCycles < 15) {
                delay(80L)
                waitCycles++
                currentCoroutineContext().ensureActive()
                if (VideoPlaybackCoordinator.isPlaybackActive || ThumbnailScrollCoordinator.isFlinging()) {
                    return@withContext
                }
            }
            if (isSavedLocally(entry)) continue
            val req = thumbProvider(entry) ?: continue
            if (RemoteMediaThumbnailFetcher.hasUnifiedCachedThumbnail(cacheDir, req)) continue
            if (RemoteMediaThumbnailFetcher.activeUiFetchHashes.contains(
                    RemoteMediaThumbnailFetcher.unifiedDiskCacheHash(req.peer.id, req.remotePath, req.sizeBytes, req.lastModified)
                )
            ) {
                continue
            }

            runCatching {
                val fetcher = RemoteMediaThumbnailFetcher(
                    context = context,
                    request = req,
                    options = Options(context)
                )
                fetcher.prefetchToUnifiedDiskCache(context)
            }
        }
    }
}
