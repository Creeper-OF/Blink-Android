package com.creeperof.blink.protocol

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.media.ThumbnailUtils
import android.os.Build
import android.util.Size
import com.creeperof.blink.data.EmbeddedAudioCoverExtractor
import com.creeperof.blink.data.LocalFileItem
import com.creeperof.blink.data.RemoteMediaThumbnailFetcher
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.util.LinkedHashMap
import java.util.Locale

/**
 * Server-side fast micro-thumbnail generator for `BlinkLocalWebDavServer` (`GET /dav/...?blink_thumb=<px>`).
 * Keeps an in-memory 12 MB / 128-item LRU cache so repeated grid scrolls from peer devices (Windows Blink
 * or another Android Blink) serve in < 1 ms with zero disk re-decode.
 */
object BlinkServerThumbnailProducer {
    private const val MAX_CACHE_ITEMS = 128
    private const val MAX_CACHE_BYTES = 12 * 1024 * 1024
    private const val AUDIO_HEAD_BYTES = 192 * 1024

    data class ThumbPayload(
        val mimeType: String,
        val bytes: ByteArray
    )

    private val lock = Any()
    private var totalCachedBytes = 0
    private val cache = LinkedHashMap<String, ThumbPayload>(64, 0.75f, true)

    fun extractBlinkThumbPx(rawRequestTarget: String): Int? {
        val qIdx = rawRequestTarget.indexOf('?')
        if (qIdx < 0 || qIdx == rawRequestTarget.lastIndex) return null
        val query = rawRequestTarget.substring(qIdx + 1).substringBefore('#')
        for (part in query.split('&')) {
            val eq = part.indexOf('=')
            if (eq <= 0) continue
            val k = part.substring(0, eq)
            if (k == "blink_thumb") {
                val parsed = part.substring(eq + 1).toIntOrNull() ?: return null
                return parsed.coerceIn(64, 512)
            }
        }
        return null
    }

    fun produce(
        file: File,
        targetPx: Int,
        customGenerator: ((File, Int) -> ByteArray?)? = null
    ): ThumbPayload? {
        if (!file.exists() || !file.isFile) return null
        val clampedPx = targetPx.coerceIn(64, 512)
        val cacheKey = "${file.absolutePath}|${file.length()}|${file.lastModified()}|$clampedPx"
        synchronized(lock) {
            cache[cacheKey]?.let { return it }
        }

        val generated = generateUncached(file, clampedPx, customGenerator) ?: return null
        if (generated.bytes.isEmpty() || generated.bytes.size > 1024 * 1024) return generated

        synchronized(lock) {
            cache.remove(cacheKey)?.let { totalCachedBytes -= it.bytes.size }
            cache[cacheKey] = generated
            totalCachedBytes += generated.bytes.size
            val iter = cache.entries.iterator()
            while (iter.hasNext() && (cache.size > MAX_CACHE_ITEMS || totalCachedBytes > MAX_CACHE_BYTES)) {
                val evicted = iter.next()
                totalCachedBytes -= evicted.value.bytes.size
                iter.remove()
            }
        }
        return generated
    }

    private fun generateUncached(
        file: File,
        targetPx: Int,
        customGenerator: ((File, Int) -> ByteArray?)?
    ): ThumbPayload? {
        if (customGenerator != null) {
            val custom = runCatching { customGenerator(file, targetPx) }.getOrNull()
            if (custom != null && custom.isNotEmpty()) {
                return ThumbPayload(sniffImageMime(custom), custom)
            }
        }

        val ext = file.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return when {
            ext == "mp3" || ext == "flac" -> produceAudioCover(file, targetPx)
            ext in LocalFileItem.IMAGE_EXTS -> produceImageThumb(file, ext, targetPx)
            ext in LocalFileItem.VIDEO_EXTS -> produceVideoThumb(file, targetPx)
            else -> null
        }
    }

    private fun produceAudioCover(file: File, targetPx: Int): ThumbPayload? = runCatching {
        val len = minOf(file.length(), AUDIO_HEAD_BYTES.toLong()).toInt()
        if (len < 32) return null
        val head = ByteArray(len)
        var got = 0
        FileInputStream(file).use { fis ->
            while (got < len) {
                val r = fis.read(head, got, len - got)
                if (r <= 0) break
                got += r
            }
        }
        val slice = if (got == len) head else head.copyOf(got)
        val rawCover = EmbeddedAudioCoverExtractor.extractCoverImageBytes(slice) ?: return null
        val resampled = encodeDownsampledWebp(rawCover, targetPx, preserveAlpha = false)
        if (resampled != null) {
            ThumbPayload("image/webp", resampled)
        } else {
            // Pure-JVM unit test fallback (returns raw embedded JPEG/PNG cover bytes directly!)
            ThumbPayload(sniffImageMime(rawCover), rawCover)
        }
    }.getOrNull()

    private fun produceImageThumb(file: File, ext: String, targetPx: Int): ThumbPayload? = runCatching {
        if (ext == "jpg" || ext == "jpeg") {
            val exifThumb = runCatching { ExifInterface(file.absolutePath).thumbnailBitmap }.getOrNull()
            if (exifThumb != null && exifThumb.width >= 96 && exifThumb.height >= 96) {
                compressWebp(exifThumb)?.let { return ThumbPayload("image/webp", it) }
            }
        }
        val preserveAlpha = ext == "png" || ext == "webp"
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val sample = RemoteMediaThumbnailFetcher.computeInSampleSize(bounds.outWidth, bounds.outHeight, targetPx)
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = if (preserveAlpha) Bitmap.Config.ARGB_8888 else Bitmap.Config.RGB_565
        }
        val bmp = BitmapFactory.decodeFile(file.absolutePath, opts) ?: return null
        val scaled = scaleDownIfOversized(bmp, targetPx)
        val encoded = compressWebp(scaled) ?: return null
        ThumbPayload("image/webp", encoded)
    }.getOrNull()

    private fun produceVideoThumb(file: File, targetPx: Int): ThumbPayload? = runCatching {
        var bmp: Bitmap? = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            bmp = runCatching {
                ThumbnailUtils.createVideoThumbnail(file, Size(targetPx, targetPx), null)
            }.getOrNull()
        }
        if (bmp == null) {
            val retriever = MediaMetadataRetriever()
            bmp = try {
                retriever.setDataSource(file.absolutePath)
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
        val valid = bmp ?: return null
        val encoded = compressWebp(scaleDownIfOversized(valid, targetPx)) ?: return null
        ThumbPayload("image/webp", encoded)
    }.getOrNull()

    private fun encodeDownsampledWebp(bytes: ByteArray, targetPx: Int, preserveAlpha: Boolean): ByteArray? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val sample = RemoteMediaThumbnailFetcher.computeInSampleSize(bounds.outWidth, bounds.outHeight, targetPx)
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = if (preserveAlpha) Bitmap.Config.ARGB_8888 else Bitmap.Config.RGB_565
        }
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
        compressWebp(scaleDownIfOversized(bmp, targetPx))
    }.getOrNull()

    private fun scaleDownIfOversized(bmp: Bitmap, targetPx: Int): Bitmap {
        val maxSide = maxOf(bmp.width, bmp.height)
        if (maxSide <= (targetPx * 5) / 4 || maxSide <= 0) return bmp
        val ratio = targetPx.toFloat() / maxSide.toFloat()
        val nw = (bmp.width * ratio).toInt().coerceAtLeast(1)
        val nh = (bmp.height * ratio).toInt().coerceAtLeast(1)
        return runCatching { Bitmap.createScaledBitmap(bmp, nw, nh, true) }.getOrDefault(bmp)
    }

    private fun compressWebp(bitmap: Bitmap): ByteArray? = runCatching {
        val baos = ByteArrayOutputStream(16 * 1024)
        @Suppress("DEPRECATION")
        val fmt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Bitmap.CompressFormat.WEBP_LOSSY
        } else {
            Bitmap.CompressFormat.WEBP
        }
        val ok = bitmap.compress(fmt, 80, baos)
        if (ok && baos.size() > 0) baos.toByteArray() else null
    }.getOrNull()

    private fun sniffImageMime(bytes: ByteArray): String {
        if (bytes.size >= 12 &&
            bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte()
        ) return "image/webp"
        if (bytes.size >= 4 &&
            (bytes[0].toInt() and 0xFF) == 0x89 && bytes[1] == 'P'.code.toByte()
        ) return "image/png"
        return "image/jpeg"
    }
}
