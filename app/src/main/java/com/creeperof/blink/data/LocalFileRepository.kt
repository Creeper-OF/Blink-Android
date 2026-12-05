package com.creeperof.blink.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

enum class SortOrder(val label: String) {
    NAME_ASC("名称 A-Z"),
    TIME_DESC("最新修改"),
    SIZE_DESC("从大到小")
}

class LocalFileRepository {

    suspend fun listDirectory(
        dir: File,
        showHidden: Boolean = false,
        sortOrder: SortOrder = SortOrder.NAME_ASC
    ): List<LocalFileItem> = withContext(Dispatchers.IO) {
        if (!dir.exists() || !dir.isDirectory) return@withContext emptyList()
        val raw = dir.listFiles()?.asSequence().orEmpty()
            .filter { showHidden || !it.name.startsWith(".") }
            .map { LocalFileItem.fromFile(it) }
            .toList()
        sortItems(raw, sortOrder)
    }

    suspend fun scanByCategory(
        rootDir: File,
        category: FileCategory,
        maxResults: Int = 500
    ): List<LocalFileItem> = withContext(Dispatchers.IO) {
        if (category == FileCategory.DOWNLOAD) {
            val dlDir = File(rootDir, "Download")
            return@withContext listDirectory(dlDir, showHidden = false, sortOrder = SortOrder.TIME_DESC)
        }
        if (category == FileCategory.RECENT) {
            return@withContext scanRecentFiles(rootDir, maxResults = 150)
        }

        val matches = mutableListOf<LocalFileItem>()
        val stack = ArrayDeque<File>()
        if (rootDir.exists() && rootDir.isDirectory) stack.add(rootDir)

        while (stack.isNotEmpty() && matches.size < maxResults) {
            val current = stack.removeLast()
            val children = current.listFiles() ?: continue
            for (child in children) {
                if (child.name.startsWith(".")) continue
                if (child.isDirectory) {
                    val lower = child.name.lowercase()
                    if (lower == "android" && current == rootDir) continue
                    stack.add(child)
                } else {
                    val item = LocalFileItem.fromFile(child)
                    val hit = when (category) {
                        FileCategory.IMAGE -> item.isImage
                        FileCategory.VIDEO -> item.isVideo
                        FileCategory.AUDIO -> item.isAudio
                        FileCategory.DOCUMENT -> item.isDocument
                        FileCategory.ARCHIVE -> item.isArchive
                        FileCategory.APK -> item.isApk
                        FileCategory.DOWNLOAD, FileCategory.RECENT -> false
                    }
                    if (hit) {
                        matches += item
                        if (matches.size >= maxResults) break
                    }
                }
            }
        }
        matches.sortedByDescending { it.lastModified }
    }

    suspend fun scanRecentFiles(
        rootDir: File,
        maxResults: Int = 150
    ): List<LocalFileItem> = withContext(Dispatchers.IO) {
        val collected = mutableListOf<LocalFileItem>()
        val stack = ArrayDeque<File>()
        if (rootDir.exists() && rootDir.isDirectory) stack.add(rootDir)

        while (stack.isNotEmpty() && collected.size < 2000) {
            val current = stack.removeLast()
            val children = current.listFiles() ?: continue
            for (child in children) {
                if (child.name.startsWith(".")) continue
                if (child.isDirectory) {
                    val lower = child.name.lowercase()
                    if (lower == "android" && current == rootDir) continue
                    stack.add(child)
                } else {
                    collected += LocalFileItem.fromFile(child)
                }
            }
        }
        collected.sortedByDescending { it.lastModified }.take(maxResults)
    }

    suspend fun createFolder(parent: File, name: String): File = withContext(Dispatchers.IO) {
        val clean = sanitizeName(name)
        val target = File(parent, clean)
        if (target.exists()) throw IOException("同名文件或文件夹已存在：$clean")
        if (!target.mkdirs()) throw IOException("无法创建文件夹：$clean")
        target
    }

    suspend fun renameFile(target: File, newName: String): File = withContext(Dispatchers.IO) {
        val clean = sanitizeName(newName)
        val dest = File(target.parentFile, clean)
        if (dest.exists()) throw IOException("目标名称已存在：$clean")
        if (!target.renameTo(dest)) throw IOException("重命名失败")
        dest
    }

    suspend fun deleteFiles(targets: List<File>) = withContext(Dispatchers.IO) {
        for (file in targets) {
            if (!file.exists()) continue
            val ok = if (file.isDirectory) file.deleteRecursively() else file.delete()
            if (!ok) throw IOException("删除失败：${file.name}")
        }
    }

    suspend fun copyFiles(sources: List<File>, destDir: File) = withContext(Dispatchers.IO) {
        require(destDir.exists() && destDir.isDirectory) { "目标目录不存在" }
        for (src in sources) {
            if (!src.exists()) continue
            val target = resolveUniqueDestination(destDir, src.name)
            if (src.isDirectory) {
                if (target.canonicalPath.startsWith(src.canonicalPath + File.separator)) {
                    throw IOException("不能将文件夹复制到其自身子目录中")
                }
                src.copyRecursively(target, overwrite = false)
            } else {
                src.copyTo(target, overwrite = false)
            }
        }
    }

    suspend fun moveFiles(sources: List<File>, destDir: File) = withContext(Dispatchers.IO) {
        require(destDir.exists() && destDir.isDirectory) { "目标目录不存在" }
        for (src in sources) {
            if (!src.exists()) continue
            if (src.parentFile?.canonicalPath == destDir.canonicalPath) continue
            val target = resolveUniqueDestination(destDir, src.name)
            if (src.isDirectory && target.canonicalPath.startsWith(src.canonicalPath + File.separator)) {
                throw IOException("不能将文件夹移动到其自身子目录中")
            }
            if (!src.renameTo(target)) {
                if (src.isDirectory) {
                    src.copyRecursively(target, overwrite = false)
                    src.deleteRecursively()
                } else {
                    src.copyTo(target, overwrite = false)
                    src.delete()
                }
            }
        }
    }

    suspend fun zipFiles(sources: List<File>, destZip: File): File = withContext(Dispatchers.IO) {
        require(sources.isNotEmpty()) { "未选择要压缩的文件" }
        destZip.parentFile?.mkdirs()
        ZipOutputStream(BufferedOutputStream(FileOutputStream(destZip))).use { zos ->
            for (src in sources) {
                if (!src.exists()) continue
                addToZip(zos, src, src.name)
            }
        }
        destZip
    }

    suspend fun unzipFile(zipFile: File, destDir: File): File = withContext(Dispatchers.IO) {
        require(zipFile.exists() && zipFile.isFile) { "压缩包不存在" }
        destDir.mkdirs()
        val destCanonical = destDir.canonicalPath + File.separator
        ZipInputStream(BufferedInputStream(FileInputStream(zipFile))).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                val outFile = File(destDir, entry.name)
                if (!outFile.canonicalPath.startsWith(destCanonical) && outFile.canonicalPath != destDir.canonicalPath) {
                    throw IOException("压缩包包含不安全路径：${entry.name}")
                }
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    FileOutputStream(outFile).use { fos ->
                        zis.copyTo(fos)
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        destDir
    }

    private fun addToZip(zos: ZipOutputStream, file: File, entryName: String) {
        if (file.isDirectory) {
            val dirEntryName = if (entryName.endsWith("/")) entryName else "$entryName/"
            zos.putNextEntry(ZipEntry(dirEntryName))
            zos.closeEntry()
            file.listFiles()?.forEach { child ->
                addToZip(zos, child, "$dirEntryName${child.name}")
            }
        } else {
            zos.putNextEntry(ZipEntry(entryName))
            FileInputStream(file).use { fis ->
                fis.copyTo(zos)
            }
            zos.closeEntry()
        }
    }

    private fun resolveUniqueDestination(destDir: File, fileName: String): File {
        var candidate = File(destDir, fileName)
        if (!candidate.exists()) return candidate
        val dot = fileName.lastIndexOf('.')
        val stem = if (dot > 0) fileName.substring(0, dot) else fileName
        val ext = if (dot > 0) fileName.substring(dot) else ""
        var index = 1
        while (candidate.exists()) {
            candidate = File(destDir, "$stem ($index)$ext")
            index++
        }
        return candidate
    }

    private fun sanitizeName(raw: String): String {
        val clean = raw.trim()
        require(clean.isNotEmpty() && clean != "." && clean != ".." && !clean.contains('/') && !clean.contains('\\')) {
            "名称不合法"
        }
        return clean
    }

    private fun sortItems(items: List<LocalFileItem>, order: SortOrder): List<LocalFileItem> {
        val comparator = when (order) {
            SortOrder.NAME_ASC -> compareByDescending<LocalFileItem> { it.isDirectory }
                .thenBy { it.name.lowercase() }
            SortOrder.TIME_DESC -> compareByDescending<LocalFileItem> { it.isDirectory }
                .thenByDescending { it.lastModified }
            SortOrder.SIZE_DESC -> compareByDescending<LocalFileItem> { it.isDirectory }
                .thenByDescending { it.sizeBytes }
                .thenBy { it.name.lowercase() }
        }
        return items.sortedWith(comparator)
    }
}
