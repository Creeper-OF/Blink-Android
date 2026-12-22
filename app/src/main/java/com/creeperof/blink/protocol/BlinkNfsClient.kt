package com.creeperof.blink.protocol

import com.emc.ecs.nfsclient.nfs.NfsDirectoryPlusEntry
import com.emc.ecs.nfsclient.nfs.NfsType
import com.emc.ecs.nfsclient.nfs.io.Nfs3File
import com.emc.ecs.nfsclient.nfs.io.NfsFileOutputStream
import com.emc.ecs.nfsclient.nfs.nfs3.Nfs3
import com.emc.ecs.nfsclient.rpc.CredentialUnix
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Native NFSv3 client powered by EMC pure-Java nfs-client (`v0.9.7` Zero-Path Auto-Export + Resume Edition):
 * - Uses batched NFSv3 `READDIRPLUS` RPC to fetch filenames & attributes in 1 round-trip.
 * - Supports zero-path NFS server discovery: when `peer.basePath` is blank, opening `"/"`
 *   queries `MOUNTPROC3_EXPORT` automatically and exposes exported mount points as virtual roots!
 * - Supports byte-offset download resumption (`remoteFile.read(offset, ...)`) and `readRangeBytes`.
 */
class BlinkNfsClient {

    suspend fun listServerExports(peer: LanPeer): List<String> = withContext(Dispatchers.IO) {
        enumerateExportsBlocking(peer.ip)
    }

    suspend fun listDirectory(
        peer: LanPeer,
        remotePath: String
    ): List<WebDavEntry> = withContext(Dispatchers.IO) {
        val norm = BlinkSftpClient.normalizeSftpPath(remotePath)
        if (peer.basePath.isBlank()) {
            val exports = enumerateExportsBlocking(peer.ip)
            // If `norm` does not yet reach or equal any exported mount path, render virtual ancestor folders!
            val matchingExport = findLongestMatchingExport(exports, norm)
            if (matchingExport == null) {
                val prefix = if (norm == "/") "/" else "$norm/"
                val virtualChildren = LinkedHashSet<String>()
                for (exp in exports) {
                    if (exp == "/") {
                        // Root itself is exported; fall through below if norm == "/"
                        continue
                    }
                    if (norm == "/" || exp.startsWith(prefix)) {
                        val rem = if (norm == "/") exp.removePrefix("/") else exp.removePrefix(prefix)
                        val nextSeg = rem.substringBefore('/').trim()
                        if (nextSeg.isNotEmpty()) virtualChildren += nextSeg
                    }
                }
                if (virtualChildren.isNotEmpty() || exports.none { it == "/" }) {
                    return@withContext virtualChildren.sortedBy { it.lowercase(Locale.ROOT) }.map { seg ->
                        val childPath = if (norm == "/") "/$seg" else "$norm/$seg"
                        WebDavEntry(
                            name = seg,
                            remotePath = childPath,
                            isDirectory = true,
                            sizeBytes = 0L,
                            lastModified = 0L
                        )
                    }
                }
            }
        }

        withPooledNfs3ForPath(peer, norm) { nfs, subPath, virtualPrefix ->
            val dir = Nfs3File(nfs, subPath)
            val entries = readDirPlusFast(dir, subPath, virtualPrefix) ?: readDirFallback(dir, subPath, virtualPrefix)
            entries.sortWith(
                compareByDescending<WebDavEntry> { it.isDirectory }
                    .thenBy { it.name.lowercase(Locale.ROOT) }
            )
            entries
        }
    }

    private fun readDirPlusFast(dir: Nfs3File, subParent: String, virtualPrefix: String): ArrayList<WebDavEntry>? {
        return runCatching {
            val rawEntries = ArrayList<NfsDirectoryPlusEntry>(64)
            var cookie = 0L
            var cookieVerf = 0L
            var guard = 0
            while (guard < 1024) {
                guard++
                val page = ArrayList<NfsDirectoryPlusEntry>(64)
                val resp = dir.readdirplus(cookie, cookieVerf, READDIRPLUS_DIRCOUNT, READDIRPLUS_MAXCOUNT, page)
                rawEntries.addAll(page)
                if (resp.isEof || page.isEmpty()) break
                val nextCookie = page.last().cookie
                if (nextCookie == cookie) break
                cookie = nextCookie
                cookieVerf = resp.cookieverf
            }

            val mapped = ArrayList<WebDavEntry>(rawEntries.size)
            val seen = HashSet<String>(rawEntries.size)
            for (item in rawEntries) {
                val fn = item.fileName ?: continue
                if (fn == "." || fn == ".." || !seen.add(fn)) continue
                val attrs = item.attributes
                val relChild = if (subParent == "/") "/$fn" else "$subParent/$fn"
                val fullPath = if (virtualPrefix.isEmpty()) relChild else "$virtualPrefix$relChild"
                if (attrs != null && attrs.type != null) {
                    val isDir = attrs.type == NfsType.NFS_DIR
                    val size = if (isDir) 0L else attrs.size.coerceAtLeast(0L)
                    val mtime = attrs.mtime?.timeInMillis ?: 0L
                    mapped += WebDavEntry(
                        name = fn,
                        remotePath = fullPath,
                        isDirectory = isDir,
                        sizeBytes = size,
                        lastModified = mtime
                    )
                } else {
                    val child = dir.getChildFile(fn)
                    val isDir = child.isDirectory
                    mapped += WebDavEntry(
                        name = fn,
                        remotePath = fullPath,
                        isDirectory = isDir,
                        sizeBytes = if (isDir) 0L else child.length().coerceAtLeast(0L),
                        lastModified = runCatching { child.lastModified() }.getOrDefault(0L)
                    )
                }
            }
            mapped
        }.getOrNull()
    }

    private fun readDirFallback(dir: Nfs3File, subParent: String, virtualPrefix: String): ArrayList<WebDavEntry> {
        val children = dir.listFiles() ?: emptyList()
        val result = ArrayList<WebDavEntry>(children.size)
        for (child in children) {
            val fn = child.name
            if (fn == "." || fn == "..") continue
            val isDir = child.isDirectory
            val relChild = if (subParent == "/") "/$fn" else "$subParent/$fn"
            val fullPath = if (virtualPrefix.isEmpty()) relChild else "$virtualPrefix$relChild"
            result += WebDavEntry(
                name = fn,
                remotePath = fullPath,
                isDirectory = isDir,
                sizeBytes = if (isDir) 0L else child.length().coerceAtLeast(0L),
                lastModified = runCatching { child.lastModified() }.getOrDefault(0L)
            )
        }
        return result
    }

    suspend fun createDirectory(
        peer: LanPeer,
        parentRemotePath: String,
        folderName: String
    ) = withContext(Dispatchers.IO) {
        val clean = folderName.trim().replace('/', '_').replace('\\', '_')
        require(clean.isNotEmpty()) { "文件夹名称不能为空" }
        withPooledNfs3ForPath(peer, parentRemotePath) { nfs, subParent, _ ->
            val targetPath = if (subParent == "/") "/$clean" else "$subParent/$clean"
            Nfs3File(nfs, targetPath).mkdir()
        }
    }

    suspend fun deleteEntry(
        peer: LanPeer,
        remotePath: String,
        isDirectory: Boolean
    ) = withContext(Dispatchers.IO) {
        withPooledNfs3ForPath(peer, remotePath) { nfs, subPath, _ ->
            require(subPath != "/") { "不能删除 NFS 根挂载点" }
            val target = Nfs3File(nfs, subPath)
            if (isDirectory) {
                deleteRecursive(target)
            } else {
                target.delete()
            }
        }
    }

    suspend fun renameEntry(
        peer: LanPeer,
        remotePath: String,
        newName: String
    ): String = withContext(Dispatchers.IO) {
        val clean = newName.trim().replace('/', '_').replace('\\', '_')
        require(clean.isNotEmpty() && clean != "." && clean != "..") { "名称不合法" }
        withPooledNfs3ForPath(peer, remotePath) { nfs, oldSub, virtualPrefix ->
            require(oldSub != "/") { "不能重命名 NFS 根挂载点" }
            val parent = oldSub.substringBeforeLast('/', "").ifEmpty { "/" }
            val newSub = if (parent == "/") "/$clean" else "$parent/$clean"
            Nfs3File(nfs, oldSub).rename(Nfs3File(nfs, newSub))
            if (virtualPrefix.isEmpty()) newSub else "$virtualPrefix$newSub"
        }
    }

    suspend fun moveEntry(
        peer: LanPeer,
        srcRemotePath: String,
        destDirPath: String,
        destName: String
    ): String = withContext(Dispatchers.IO) {
        val clean = destName.trim().replace('/', '_').replace('\\', '_')
        require(clean.isNotEmpty() && clean != "." && clean != "..") { "名称不合法" }
        val (srcEff, srcSub, _) = resolveEffectiveExport(peer, srcRemotePath)
        val (dstEff, dstParentSub, dstPrefix) = resolveEffectiveExport(peer, destDirPath)
        if (srcEff.basePath != dstEff.basePath) {
            throw IOException("跨不同 NFS 导出挂载点移动请使用复制后删除")
        }
        val newSub = if (dstParentSub == "/") "/$clean" else "$dstParentSub/$clean"
        withPooledNfs3(srcEff) { nfs ->
            Nfs3File(nfs, srcSub).rename(Nfs3File(nfs, newSub))
        }
        if (dstPrefix.isEmpty()) newSub else "$dstPrefix$newSub"
    }

    suspend fun downloadFile(
        peer: LanPeer,
        remotePath: String,
        destFile: File,
        onProgress: (bytesCopied: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ) = withContext(Dispatchers.IO) {
        destFile.parentFile?.mkdirs()
        val resumeFiles = DownloadResumeTracker.filesFor(destFile)
        var knownTotal = -1L

        withPooledNfs3ForPath(peer, remotePath) { nfs, subPath, _ ->
            val remoteFile = Nfs3File(nfs, subPath)
            knownTotal = runCatching { remoteFile.length() }.getOrDefault(-1L)
            val mtimeMs = runCatching { remoteFile.lastModified() }.getOrDefault(0L)
            val resumeOffset = DownloadResumeTracker.prepareResumeOffset(
                files = resumeFiles,
                remoteTotalBytes = knownTotal,
                remoteMtimeMs = mtimeMs
            )
            try {
                BufferedOutputStream(FileOutputStream(resumeFiles.tempFile, resumeOffset > 0L), IO_BUFFER_BYTES).use { output ->
                    val buf = ByteArray(IO_BUFFER_BYTES)
                    var offset = resumeOffset
                    if (offset > 0L) onProgress(offset, knownTotal)
                    while (true) {
                        val resp = remoteFile.read(offset, buf.size, buf, 0)
                        val read = resp.bytesRead
                        if (read <= 0) break
                        output.write(buf, 0, read)
                        offset += read
                        onProgress(offset, knownTotal)
                        if (resp.isEof) break
                    }
                    output.flush()
                }
                DownloadResumeTracker.commitCompleted(resumeFiles, destFile)
            } catch (e: Throwable) {
                DownloadResumeTracker.handleFailureCleanup(resumeFiles, knownTotal)
                throw e
            }
        }
    }

    suspend fun uploadFile(
        peer: LanPeer,
        remoteDirPath: String,
        localFile: File,
        onProgress: (bytesSent: Long, totalBytes: Long) -> Unit = { _, _ -> },
        remoteFileName: String = localFile.name
    ) = withContext(Dispatchers.IO) {
        require(localFile.exists() && localFile.isFile) { "本地文件不存在" }
        val cleanRemoteName = remoteFileName.trim().ifEmpty { localFile.name }
        val total = localFile.length()
        withPooledNfs3ForPath(peer, remoteDirPath) { nfs, parentSub, _ ->
            val targetPath = if (parentSub == "/") "/$cleanRemoteName" else "$parentSub/$cleanRemoteName"
            val remoteFile = Nfs3File(nfs, targetPath)
            NfsFileOutputStream(remoteFile).use { output ->
                BufferedInputStream(FileInputStream(localFile), IO_BUFFER_BYTES).use { fis ->
                    val buf = ByteArray(IO_BUFFER_BYTES)
                    var sent = 0L
                    while (true) {
                        val read = fis.read(buf)
                        if (read <= 0) break
                        output.write(buf, 0, read)
                        sent += read
                        onProgress(sent, total)
                    }
                    output.flush()
                }
            }
        }
    }

    private fun deleteRecursive(dir: Nfs3File) {
        dir.listFiles()?.forEach { child ->
            if (child.name == "." || child.name == "..") return@forEach
            if (child.isDirectory) deleteRecursive(child) else child.delete()
        }
        dir.delete()
    }

    suspend fun readHeadBytes(
        peer: LanPeer,
        remotePath: String,
        maxBytes: Int
    ): ByteArray? = readRangeBytes(peer, remotePath, 0L, maxBytes)

    suspend fun readRangeBytes(
        peer: LanPeer,
        remotePath: String,
        offset: Long,
        maxBytes: Int
    ): ByteArray? = withContext(Dispatchers.IO) {
        if (offset < 0L || maxBytes <= 0) return@withContext ByteArray(0)
        try {
            withPooledNfs3ForPath(peer, remotePath) { nfs, subPath, _ ->
                val remoteFile = Nfs3File(nfs, subPath)
                val buf = ByteArray(maxBytes)
                var got = 0
                while (got < maxBytes) {
                    val resp = remoteFile.read(offset + got.toLong(), maxBytes - got, buf, got)
                    val r = resp.bytesRead
                    if (r <= 0) break
                    got += r
                    if (resp.isEof) break
                }
                when {
                    got <= 0 -> ByteArray(0)
                    got == maxBytes -> buf
                    else -> buf.copyOf(got)
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
    }

    private data class CachedExportList(
        val exports: List<String>,
        val fetchedAtMs: Long
    )

    companion object {
        private const val IO_BUFFER_BYTES = 256 * 1024
        private const val READDIRPLUS_DIRCOUNT = 8 * 1024
        private const val READDIRPLUS_MAXCOUNT = 64 * 1024
        private const val EXPORT_CACHE_TTL_MS = 60_000L

        private val nfsPool = ConcurrentHashMap<String, Nfs3>()
        private val exportsCache = ConcurrentHashMap<String, CachedExportList>()

        internal fun enumerateExportsBlocking(ip: String): List<String> {
            val cleanIp = ip.trim()
            val now = System.currentTimeMillis()
            exportsCache[cleanIp]?.let { cached ->
                if (now - cached.fetchedAtMs <= EXPORT_CACHE_TTL_MS && cached.exports.isNotEmpty()) {
                    return cached.exports
                }
            }
            val exports = SmbNfsShareDiscovery.discoverNfsExports(cleanIp)
            if (exports.isEmpty()) {
                throw IOException("未探测到该主机的 NFS 导出挂载点，请确认 NFS 服务已开启或手动填写导出路径")
            }
            exportsCache[cleanIp] = CachedExportList(exports, System.currentTimeMillis())
            return exports
        }

        internal fun findLongestMatchingExport(exports: List<String>, normRemotePath: String): String? {
            var best: String? = null
            for (rawExp in exports) {
                val exp = BlinkSftpClient.normalizeSftpPath(rawExp)
                val matches = if (exp == "/") {
                    true
                } else {
                    normRemotePath == exp || normRemotePath.startsWith("$exp/")
                }
                if (matches && (best == null || exp.length > best.length)) {
                    best = exp
                }
            }
            return best
        }

        internal fun resolveEffectiveExport(
            peer: LanPeer,
            remotePath: String,
            knownExports: List<String>? = null
        ): Triple<LanPeer, String, String> {
            val norm = BlinkSftpClient.normalizeSftpPath(remotePath)
            val explicitExport = peer.basePath.trim().let {
                if (it.isEmpty()) "" else BlinkSftpClient.normalizeSftpPath(it)
            }
            if (explicitExport.isNotEmpty()) {
                return Triple(peer.copy(basePath = explicitExport), norm, "")
            }

            val exports = knownExports ?: enumerateExportsBlocking(peer.ip)
            val matched = findLongestMatchingExport(exports, norm)
                ?: throw IOException("请先进入具体的 NFS 导出挂载目录")
            val subPath = if (matched == "/") {
                norm
            } else {
                norm.removePrefix(matched).ifEmpty { "/" }
            }
            val virtualPrefix = if (matched == "/") "" else matched
            return Triple(peer.copy(basePath = matched), BlinkSftpClient.normalizeSftpPath(subPath), virtualPrefix)
        }

        internal fun <T> withPooledNfs3ForPath(
            peer: LanPeer,
            remotePath: String,
            block: (nfs: Nfs3, subPath: String, virtualPrefix: String) -> T
        ): T {
            val (effectivePeer, subPath, prefix) = resolveEffectiveExport(peer, remotePath)
            return withPooledNfs3(effectivePeer) { nfs ->
                block(nfs, subPath, prefix)
            }
        }

        internal fun <T> withPooledNfs3(peer: LanPeer, block: (Nfs3) -> T): T {
            val exportPath = peer.basePath.trim().let {
                if (it.isEmpty()) "" else if (it.startsWith("/")) it else "/$it"
            }
            if (exportPath.isEmpty()) {
                throw IOException("请先选择具体的 NFS 导出挂载点")
            }
            val key = "${peer.ip}|$exportPath"
            var attempt = 0
            while (true) {
                var borrowed: Nfs3? = null
                try {
                    val nfs = nfsPool.computeIfAbsent(key) {
                        Nfs3(peer.ip, exportPath, CredentialUnix(0, 0, null), 3)
                    }
                    borrowed = nfs
                    return block(nfs)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    if (borrowed != null) {
                        nfsPool.remove(key, borrowed)
                    } else {
                        nfsPool.remove(key)
                    }
                    if (attempt == 0) {
                        attempt++
                        continue
                    }
                    throw e
                }
            }
        }
    }
}
