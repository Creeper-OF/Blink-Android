package com.creeperof.blink.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.Charset
import java.util.Locale
import java.util.zip.ZipFile

data class ZipVirtualEntry(
    val name: String,
    val entryPath: String,
    val isDirectory: Boolean,
    val sizeBytes: Long = 0L,
    val lastModified: Long = 0L
) {
    val extension: String
        get() = name.substringAfterLast('.', "").lowercase(Locale.ROOT)

    val isImage: Boolean get() = !isDirectory && extension in LocalFileItem.IMAGE_EXTS
    val isVideo: Boolean get() = !isDirectory && extension in LocalFileItem.VIDEO_EXTS
    val isAudio: Boolean get() = !isDirectory && extension in LocalFileItem.AUDIO_EXTS
}

object ZipArchiveBrowser {

    private val GBK_CHARSET: Charset = runCatching { Charset.forName("GBK") }.getOrDefault(Charsets.UTF_8)

    /**
     * Opens a ZIP file with UTF-8 first, automatically falling back to GBK when Windows-created
     * archives contain GBK-encoded CJK entry names (which throw IllegalArgumentException: MALFORMED
     * or produce replacement chars under strict UTF-8).
     */
    internal fun openZipWithCharsetFallback(zipFile: File): ZipFile {
        val utf8Attempt = runCatching {
            val zf = ZipFile(zipFile, Charsets.UTF_8)
            val entries = zf.entries()
            var hasReplacement = false
            while (entries.hasMoreElements()) {
                val e = entries.nextElement()
                if (e.name.indexOf('\uFFFD') >= 0) {
                    hasReplacement = true
                    break
                }
            }
            if (hasReplacement) {
                zf.close()
                null
            } else {
                zf
            }
        }.getOrNull()
        if (utf8Attempt != null) return utf8Attempt
        return ZipFile(zipFile, GBK_CHARSET)
    }

    suspend fun listZipDirectory(zipFile: File, innerDir: String = ""): List<ZipVirtualEntry> = withContext(Dispatchers.IO) {
        if (!zipFile.exists() || !zipFile.isFile) throw IOException("压缩包不存在")
        val prefix = normalizeInnerDir(innerDir)
        val dirs = LinkedHashMap<String, ZipVirtualEntry>()
        val files = mutableListOf<ZipVirtualEntry>()

        openZipWithCharsetFallback(zipFile).use { zf ->
            val entries = zf.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                val raw = entry.name.replace('\\', '/').trimStart('/')
                if (raw.isEmpty() || raw.contains("../")) continue

                if (prefix.isNotEmpty() && !raw.startsWith(prefix)) continue
                val remainder = raw.removePrefix(prefix)
                if (remainder.isEmpty()) continue

                val slashIdx = remainder.indexOf('/')
                if (slashIdx >= 0) {
                    val dirName = remainder.substring(0, slashIdx)
                    if (dirName.isNotEmpty()) {
                        val dirPath = "$prefix$dirName"
                        dirs.putIfAbsent(
                            dirPath,
                            ZipVirtualEntry(
                                name = dirName,
                                entryPath = dirPath,
                                isDirectory = true,
                                sizeBytes = 0L,
                                lastModified = entry.time.coerceAtLeast(0L)
                            )
                        )
                    }
                } else if (!entry.isDirectory) {
                    files += ZipVirtualEntry(
                        name = remainder,
                        entryPath = raw,
                        isDirectory = false,
                        sizeBytes = entry.size.coerceAtLeast(0L),
                        lastModified = entry.time.coerceAtLeast(0L)
                    )
                }
            }
        }

        val sortedDirs = dirs.values.sortedBy { it.name.lowercase(Locale.ROOT) }
        val sortedFiles = files.sortedBy { it.name.lowercase(Locale.ROOT) }
        sortedDirs + sortedFiles
    }

    suspend fun extractEntryToFile(zipFile: File, entryPath: String, destFile: File): File = withContext(Dispatchers.IO) {
        openZipWithCharsetFallback(zipFile).use { zf ->
            val target = zf.getEntry(entryPath) ?: throw IOException("压缩包内未找到：$entryPath")
            destFile.parentFile?.mkdirs()
            zf.getInputStream(target).use { input ->
                FileOutputStream(destFile).use { output ->
                    input.copyTo(output)
                }
            }
        }
        destFile
    }

    suspend fun extractSelectedEntries(zipFile: File, entryPaths: Set<String>, destDir: File): Int = withContext(Dispatchers.IO) {
        destDir.mkdirs()
        val destCanonical = destDir.canonicalPath + File.separator
        var count = 0
        openZipWithCharsetFallback(zipFile).use { zf ->
            val entries = zf.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                val norm = entry.name.replace('\\', '/').trimStart('/').trimEnd('/')
                val matched = entryPaths.any { sel ->
                    val s = sel.trimStart('/').trimEnd('/')
                    norm == s || norm.startsWith("$s/")
                }
                if (!matched) continue
                val outFile = File(destDir, norm)
                if (!outFile.canonicalPath.startsWith(destCanonical) && outFile.canonicalPath != destDir.canonicalPath) {
                    continue
                }
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    zf.getInputStream(entry).use { input ->
                        FileOutputStream(outFile).use { output -> input.copyTo(output) }
                    }
                    count++
                }
            }
        }
        count
    }

    fun normalizeInnerDir(innerDir: String): String {
        val clean = innerDir.replace('\\', '/').trim('/')
        return if (clean.isEmpty()) "" else "$clean/"
    }

    fun stepUpInnerDir(innerDir: String): String? {
        val clean = innerDir.replace('\\', '/').trim('/')
        if (clean.isEmpty()) return null
        val idx = clean.lastIndexOf('/')
        return if (idx <= 0) "" else clean.substring(0, idx)
    }
}
