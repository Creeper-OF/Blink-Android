package com.creeperof.blink.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Manages ALL Blink disk caches (Coil `blink_thumb_cache`, local/remote video & EXIF thumbnails,
 * remote preview/edit staging, ZIP preview cache, clipboard screenshot cache, SAF upload temp
 * files, relay folders, and downloaded self-update APKs) with accurate byte accounting, 1-tap
 * cleanup, startup orphan sweeping, and automatic LRU eviction under 256 MB.
 */
object CacheManager {
    private val MANAGED_CACHE_DIRS = listOf(
        "blink_thumb_cache",
        "blink_remote_thumbs",
        "blink_video_thumbs",
        "blink_remote_preview",
        "blink_remote_edit",
        "blink_zip_preview",
        "clipboard_images",
        "blink_uploads",
        "blink_upload_rename",
        "blink_new_file",
        "image_cache"
    )

    private val TRANSIENT_ORPHAN_DIRS = listOf(
        "blink_uploads",
        "blink_upload_rename",
        "blink_new_file"
    )

    const val DEFAULT_MAX_CACHE_BYTES = 256L * 1024L * 1024L // 256 MB

    private fun collectManagedTargets(cacheRoot: File): List<File> {
        val targets = ArrayList<File>()
        for (dirName in MANAGED_CACHE_DIRS) {
            val dir = File(cacheRoot, dirName)
            if (dir.exists()) targets += dir
        }
        cacheRoot.listFiles()?.forEach { child ->
            val name = child.name
            if (name.startsWith("blink_relay_") || (name.startsWith("blink_update_") && name.endsWith(".apk"))) {
                targets += child
            }
        }
        return targets
    }

    suspend fun computeTotalCacheBytes(context: Context): Long = withContext(Dispatchers.IO) {
        var total = 0L
        for (target in collectManagedTargets(context.cacheDir)) {
            total += if (target.isDirectory) directorySize(target) else target.length()
        }
        total
    }

    suspend fun clearAllCaches(context: Context): Long = withContext(Dispatchers.IO) {
        var freed = 0L
        for (target in collectManagedTargets(context.cacheDir)) {
            freed += if (target.isDirectory) directorySize(target) else target.length()
            runCatching {
                if (target.isDirectory) target.deleteRecursively() else target.delete()
            }
        }
        freed
    }

    /**
     * Sweeps transient relay/upload staging leftovers from previous app runs, prunes expired (>24h)
     * clipboard screenshot cache items, and enforces the 256 MB LRU ceiling across persistent caches.
     */
    suspend fun cleanupStartupOrphansAndEnforceLru(
        context: Context,
        maxBytes: Long = DEFAULT_MAX_CACHE_BYTES
    ): Long = withContext(Dispatchers.IO) {
        var freed = 0L
        val root = context.cacheDir
        for (dirName in TRANSIENT_ORPHAN_DIRS) {
            val dir = File(root, dirName)
            if (dir.exists()) {
                freed += directorySize(dir)
                runCatching { dir.deleteRecursively() }
            }
        }
        val clipDir = File(root, "clipboard_images")
        if (clipDir.isDirectory) {
            val now = System.currentTimeMillis()
            clipDir.listFiles()?.forEach { f ->
                if (f.isFile && f.name != ".nomedia" && now - f.lastModified() > 24L * 3600L * 1000L) {
                    val len = f.length()
                    if (runCatching { f.delete() }.getOrDefault(false)) {
                        freed += len
                    }
                }
            }
        }
        root.listFiles()?.forEach { child ->
            val name = child.name
            val isRelay = name.startsWith("blink_relay_")
            val isOldApk = name.startsWith("blink_update_") && name.endsWith(".apk") &&
                (System.currentTimeMillis() - child.lastModified() > 24L * 3600L * 1000L)
            if (isRelay || isOldApk) {
                freed += if (child.isDirectory) directorySize(child) else child.length()
                runCatching { if (child.isDirectory) child.deleteRecursively() else child.delete() }
            }
        }
        freed + enforceLruLimit(context, maxBytes)
    }

    suspend fun enforceLruLimit(
        context: Context,
        maxBytes: Long = DEFAULT_MAX_CACHE_BYTES
    ): Long = withContext(Dispatchers.IO) {
        val files = mutableListOf<File>()
        var total = 0L
        for (target in collectManagedTargets(context.cacheDir)) {
            if (target.isDirectory) {
                target.walkTopDown().filter { it.isFile }.forEach { f ->
                    files += f
                    total += f.length()
                }
            } else if (target.isFile) {
                files += target
                total += target.length()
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
