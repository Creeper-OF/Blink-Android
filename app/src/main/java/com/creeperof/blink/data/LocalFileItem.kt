package com.creeperof.blink.data

import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

enum class FileCategory(val label: String) {
    IMAGE("图像"),
    AUDIO("音频"),
    VIDEO("视频"),
    DOCUMENT("文档"),
    APK("应用"),
    RECENT("最近文件"),
    ARCHIVE("压缩包"),
    DOWNLOAD("下载")
}

/**
 * Asynchronous in-memory directory item-count cache so `listDirectory` never calls `file.list()`
 * synchronously on every child folder (eliminating 100ms–800ms FUSE directory open stalls),
 * with seamless active-root-session fallback for protected directories (`/data`, `/storage`, `/mnt`).
 */
object FolderChildCountCache {
    private val VIRTUAL_PSEUDO_DIRS = setOf("/proc", "/sys", "/dev")
    private val cache = ConcurrentHashMap<String, Pair<Long, Int>>()

    fun peek(pathWithHiddenKey: String, lastModified: Long): Int? {
        val pipeIdx = pathWithHiddenKey.lastIndexOf('|')
        val normKey = if (pipeIdx > 0) {
            val normPath = BlinkRootShell.normalizePath(pathWithHiddenKey.substring(0, pipeIdx))
            "$normPath${pathWithHiddenKey.substring(pipeIdx)}"
        } else {
            BlinkRootShell.normalizePath(pathWithHiddenKey)
        }
        val hit = cache[normKey] ?: return null
        return if (hit.first == lastModified) hit.second else null
    }

    fun resolve(
        dir: File,
        showHidden: Boolean = true,
        knownLastModified: Long = dir.lastModified()
    ): Int {
        val normPath = BlinkRootShell.normalizePath(dir.absolutePath)
        if (VIRTUAL_PSEUDO_DIRS.any { normPath == it || normPath.startsWith("$it/") }) {
            return -1
        }
        val key = "$normPath|$showHidden"
        val hit = cache[key]
        if (hit != null && hit.first == knownLastModified) return hit.second

        val preferRoot = LocalFileRepository.requiresRootFirst(normPath)
        val javaNames = if (!preferRoot) runCatching { dir.list() }.getOrNull() else null
        if (javaNames != null) {
            val count = if (showHidden) javaNames.size else javaNames.count { !it.startsWith(".") }
            if (cache.size > 4096) cache.clear()
            cache[key] = knownLastModified to count
            return count
        }

        if (BlinkRootShell.hasActiveRootSession()) {
            val rootCount = BlinkRootShell.countDirectoryChildren(normPath, showHidden)
            if (rootCount != null) {
                if (cache.size > 4096) cache.clear()
                cache[key] = knownLastModified to rootCount
                return rootCount
            }
        }

        val fallbackNames = if (preferRoot) runCatching { dir.list() }.getOrNull() else null
        if (fallbackNames != null && (fallbackNames.isNotEmpty() || !preferRoot)) {
            val count = if (showHidden) fallbackNames.size else fallbackNames.count { !it.startsWith(".") }
            if (cache.size > 4096) cache.clear()
            cache[key] = knownLastModified to count
            return count
        }

        // Protected directory unreadable without root: return -1 ("文件夹") rather than false "0 项"
        return -1
    }

    fun invalidate(path: String? = null) {
        if (path == null) {
            cache.clear()
        } else {
            val norm = BlinkRootShell.normalizePath(path)
            if (norm == "/") {
                cache.clear()
            } else {
                cache.keys.removeIf { it.startsWith("$norm|") || it.startsWith("$norm/") }
            }
        }
    }
}

data class LocalFileItem(
    val file: File,
    val name: String = file.name,
    val path: String = file.absolutePath,
    val isDirectory: Boolean = file.isDirectory,
    val sizeBytes: Long = if (file.isDirectory) 0L else file.length(),
    val lastModified: Long = file.lastModified(),
    val childCount: Int = if (file.isDirectory) -1 else 0,
    val contentUri: String? = null,
    val width: Int = 0,
    val height: Int = 0,
    val durationMs: Long = 0L
) {
    val formattedDuration: String?
        get() {
            if (durationMs <= 0L) return null
            val totalSec = durationMs / 1000L
            val h = totalSec / 3600L
            val m = (totalSec % 3600L) / 60L
            val sec = totalSec % 60L
            return if (h > 0L) String.format(Locale.US, "%d:%02d:%02d", h, m, sec)
            else String.format(Locale.US, "%02d:%02d", m, sec)
        }

    /** Prefer MediaStore content:// URI for fast thumbnail decoding when available. */
    val thumbnailModel: Any
        get() = contentUri ?: file

    /** Real aspect ratio (width/height) clamped to [0.45, 2.2] for balanced waterfall tiles. */
    val aspectRatio: Float?
        get() = if (width > 0 && height > 0) (width.toFloat() / height.toFloat()).coerceIn(0.45f, 2.2f) else null

    val extension: String
        get() = name.substringAfterLast('.', "").lowercase(Locale.ROOT)

    val isImage: Boolean
        get() = !isDirectory && extension in IMAGE_EXTS

    val isVideo: Boolean
        get() = !isDirectory && extension in VIDEO_EXTS

    val isAudio: Boolean
        get() = !isDirectory && extension in AUDIO_EXTS

    val isArchive: Boolean
        get() = !isDirectory && extension in ARCHIVE_EXTS

    val isZip: Boolean
        get() = !isDirectory && extension == "zip"

    val isApk: Boolean
        get() = !isDirectory && extension == "apk"

    val isDocument: Boolean
        get() = !isDirectory && extension in DOC_EXTS

    companion object {
        val IMAGE_EXTS = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "avif")
        val VIDEO_EXTS = setOf(
            "mp4", "mkv", "webm", "mov", "avi", "m4v", "ts", "m2ts", "mts",
            "flv", "f4v", "3gp", "3g2", "mpg", "mpeg", "vob", "ogv"
        )
        val AUDIO_EXTS = setOf("mp3", "flac", "wav", "m4a", "aac", "ogg", "opus", "amr", "alac", "mp2")
        val DOC_EXTS = setOf("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "md", "csv", "rtf", "epub", "wps", "et", "dps", "odt", "ods", "odp")
        val ARCHIVE_EXTS = setOf("zip", "rar", "7z", "tar", "gz", "bz2", "xz")

        fun fromFile(file: File): LocalFileItem {
            val isDir = file.isDirectory
            return LocalFileItem(
                file = file,
                name = file.name,
                path = file.absolutePath,
                isDirectory = isDir,
                sizeBytes = if (isDir) 0L else file.length(),
                lastModified = file.lastModified(),
                childCount = if (isDir) -1 else 0
            )
        }
    }
}

fun formatFileSize(bytes: Long): String {
    if (bytes < 0) return "0 B"
    val kb = 1024.0
    val mb = kb * 1024.0
    val gb = mb * 1024.0
    return when {
        bytes >= gb -> String.format(Locale.US, "%.2f GB", bytes / gb)
        bytes >= mb -> String.format(Locale.US, "%.1f MB", bytes / mb)
        bytes >= kb -> String.format(Locale.US, "%.1f KB", bytes / kb)
        else -> "$bytes B"
    }
}
