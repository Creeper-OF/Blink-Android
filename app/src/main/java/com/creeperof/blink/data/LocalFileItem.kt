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
 * synchronously on every child folder (eliminating 100ms–800ms FUSE directory open stalls).
 */
object FolderChildCountCache {
    private val cache = ConcurrentHashMap<String, Pair<Long, Int>>()

    fun peek(path: String, lastModified: Long): Int? {
        val hit = cache[path] ?: return null
        return if (hit.first == lastModified) hit.second else null
    }

    fun resolve(dir: File, showHidden: Boolean = true): Int {
        val mod = dir.lastModified()
        val key = "${dir.absolutePath}|$showHidden"
        val hit = cache[key]
        if (hit != null && hit.first == mod) return hit.second
        val names = runCatching { dir.list() }.getOrNull()
        val count = if (names == null) {
            0
        } else if (showHidden) {
            names.size
        } else {
            names.count { !it.startsWith(".") }
        }
        if (cache.size > 4096) cache.clear()
        cache[key] = mod to count
        return count
    }

    fun invalidate(path: String? = null) {
        if (path == null) {
            cache.clear()
        } else {
            val prefix = path.trimEnd('/')
            cache.keys.removeIf { it.startsWith(prefix) }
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
