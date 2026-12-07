package com.creeperof.blink.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Manages Blink's disk caches (local/remote thumbnails, remote file preview cache, ZIP preview cache, Coil disk cache)
 * with size inspection, 1-tap cleanup, and automatic LRU eviction to prevent unbounded storage growth.
 */
object CacheManager {
    private val MANAGED_CACHE_DIRS = listOf(
        "blink_remote_thumbs",
        "blink_video_thumbs",
        "blink_remote_preview",
        "blink_zip_preview",
        "image_cache"
    )

    const val DEFAULT_MAX_CACHE_BYTES = 256L * 1024L * 1024L // 256 MB

    suspend fun computeTotalCacheBytes(context: Context): Long = withContext(Dispatchers.IO) {
        var total = 0L
        for (dirName in MANAGED_CACHE_DIRS) {
            val dir = File(context.cacheDir, dirName)
            if (dir.exists()) {
                total += directorySize(dir)
            }
        }
        total
    }

    suspend fun clearAllCaches(context: Context): Long = withContext(Dispatchers.IO) {
        var freed = 0L
        for (dirName in MANAGED_CACHE_DIRS) {
            val dir = File(context.cacheDir, dirName)
            if (dir.exists()) {
                freed += directorySize(dir)
                runCatching { dir.deleteRecursively() }
            }
        }
        freed
    }

    suspend fun enforceLruLimit(
        context: Context,
        maxBytes: Long = DEFAULT_MAX_CACHE_BYTES
    ): Long = withContext(Dispatchers.IO) {
        val files = mutableListOf<File>()
        var total = 0L
        for (dirName in MANAGED_CACHE_DIRS) {
            val dir = File(context.cacheDir, dirName)
            if (!dir.exists()) continue
            dir.walkTopDown().filter { it.isFile }.forEach { f ->
                files += f
                total += f.length()
            }
        }
        if (total <= maxBytes) return@withContext 0L
        val targetBytes = (maxBytes * 80L) / 100L
        files.sortBy { it.lastModified() }
        var freed = 0L
        for (f in files) {
            if (total <= targetBytes) break
            val len = f.length()
            if (runCatching { f.delete() }.getOrDefault(false)) {
                total -= len
                freed += len
            }
        }
        freed
    }

    private fun directorySize(dir: File): Long {
        var sum = 0L
        dir.walkTopDown().filter { it.isFile }.forEach { sum += it.length() }
        return sum
    }
}
