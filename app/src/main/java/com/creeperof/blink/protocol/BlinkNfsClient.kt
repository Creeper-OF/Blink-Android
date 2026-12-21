package com.creeperof.blink.protocol

import com.emc.ecs.nfsclient.nfs.NfsDirectoryPlusEntry
import com.emc.ecs.nfsclient.nfs.NfsType
import com.emc.ecs.nfsclient.nfs.io.Nfs3File
import com.emc.ecs.nfsclient.nfs.io.NfsFileInputStream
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
 * Native NFSv3 client powered by EMC pure-Java nfs-client:
 * - Uses batched NFSv3 `READDIRPLUS` RPC (`dir.readdirplus`) to retrieve all filenames and
 *   `NfsGetAttributes` in 1 round-trip per page instead of `2N + 1` sequential `GETATTR` calls!
 * - Shares a global recoverable `Nfs3` client pool with `RemoteStreamProxyServer` and uses
 *   256 KB buffered transfers.
 */
class BlinkNfsClient {

    suspend fun listDirectory(
        peer: LanPeer,
        remotePath: String
    ): List<WebDavEntry> = withContext(Dispatchers.IO) {
        withPooledNfs3(peer) { nfs ->
            val norm = BlinkSftpClient.normalizeSftpPath(remotePath)
            val dir = Nfs3File(nfs, norm)
            val entries = readDirPlusFast(dir, norm) ?: readDirFallback(dir, norm)
            entries.sortWith(
                compareByDescending<WebDavEntry> { it.isDirectory }
                    .thenBy { it.name.lowercase(Locale.ROOT) }
            )
            entries
        }
    }

    private fun readDirPlusFast(dir: Nfs3File, normParent: String): ArrayList<WebDavEntry>? {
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
                val childPath = if (normParent == "/") "/$fn" else "$normParent/$fn"
                if (attrs != null && attrs.type != null) {
                    val isDir = attrs.type == NfsType.NFS_DIR
                    val size = if (isDir) 0L else attrs.size.coerceAtLeast(0L)
                    val mtime = attrs.mtime?.timeInMillis ?: 0L
                    mapped += WebDavEntry(
                        name = fn,
                        remotePath = childPath,
                        isDirectory = isDir,
                        sizeBytes = size,
                        lastModified = mtime
                    )
                } else {
                    val child = dir.getChildFile(fn)
                    val isDir = child.isDirectory
                    mapped += WebDavEntry(
                        name = fn,
                        remotePath = childPath,
                        isDirectory = isDir,
                        sizeBytes = if (isDir) 0L else child.length().coerceAtLeast(0L),
                        lastModified = runCatching { child.lastModified() }.getOrDefault(0L)
                    )
                }
            }
            mapped
        }.getOrNull()
    }

    private fun readDirFallback(dir: Nfs3File, normParent: String): ArrayList<WebDavEntry> {
        val children = dir.listFiles() ?: emptyList()
        val result = ArrayList<WebDavEntry>(children.size)
        for (child in children) {
            val fn = child.name
            if (fn == "." || fn == "..") continue
            val isDir = child.isDirectory
            val childPath = if (normParent == "/") "/$fn" else "$normParent/$fn"
            result += WebDavEntry(
                name = fn,
                remotePath = childPath,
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
        withPooledNfs3(peer) { nfs ->
            val parentNorm = BlinkSftpClient.normalizeSftpPath(parentRemotePath)
            val targetPath = if (parentNorm == "/") "/$clean" else "$parentNorm/$clean"
            Nfs3File(nfs, targetPath).mkdir()
        }
    }

    suspend fun deleteEntry(
        peer: LanPeer,
        remotePath: String,
        isDirectory: Boolean
    ) = withContext(Dispatchers.IO) {
        withPooledNfs3(peer) { nfs ->
            val target = Nfs3File(nfs, BlinkSftpClient.normalizeSftpPath(remotePath))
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
        val oldNorm = BlinkSftpClient.normalizeSftpPath(remotePath)
        val parent = oldNorm.substringBeforeLast('/', "").ifEmpty { "/" }
        val newNorm = if (parent == "/") "/$clean" else "$parent/$clean"
        withPooledNfs3(peer) { nfs ->
            val srcFile = Nfs3File(nfs, oldNorm)
            val dstFile = Nfs3File(nfs, newNorm)
            srcFile.rename(dstFile)
        }
        newNorm
    }

    suspend fun moveEntry(
        peer: LanPeer,
        srcRemotePath: String,
        destDirPath: String,
        destName: String
    ): String = withContext(Dispatchers.IO) {
        val clean = destName.trim().replace('/', '_').replace('\\', '_')
        require(clean.isNotEmpty() && clean != "." && clean != "..") { "名称不合法" }
        val oldNorm = BlinkSftpClient.normalizeSftpPath(srcRemotePath)
        val parent = BlinkSftpClient.normalizeSftpPath(destDirPath)
        val newNorm = if (parent == "/") "/$clean" else "$parent/$clean"
        withPooledNfs3(peer) { nfs ->
            val srcFile = Nfs3File(nfs, oldNorm)
            val dstFile = Nfs3File(nfs, newNorm)
            srcFile.rename(dstFile)
        }
        newNorm
    }

    suspend fun downloadFile(
        peer: LanPeer,
        remotePath: String,
        destFile: File,
        onProgress: (bytesCopied: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ) = withContext(Dispatchers.IO) {
        withPooledNfs3(peer) { nfs ->
            val remoteFile = Nfs3File(nfs, BlinkSftpClient.normalizeSftpPath(remotePath))
            val total = runCatching { remoteFile.length() }.getOrDefault(-1L)
            destFile.parentFile?.mkdirs()
            val tempFile = File(destFile.parentFile, ".${destFile.name}.blinktmp")
            try {
                NfsFileInputStream(remoteFile, IO_BUFFER_BYTES).use { input ->
                    BufferedOutputStream(FileOutputStream(tempFile), IO_BUFFER_BYTES).use { output ->
                        val buf = ByteArray(IO_BUFFER_BYTES)
                        var copied = 0L
                        while (true) {
                            val read = input.read(buf)
                            if (read <= 0) break
                            output.write(buf, 0, read)
                            copied += read
                            onProgress(copied, total)
                        }
                        output.flush()
                    }
                }
                if (destFile.exists()) destFile.delete()
                if (!tempFile.renameTo(destFile)) {
                    tempFile.copyTo(destFile, overwrite = true)
                    tempFile.delete()
                }
            } catch (e: Exception) {
                tempFile.delete()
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
        val parentNorm = BlinkSftpClient.normalizeSftpPath(remoteDirPath)
        val targetPath = if (parentNorm == "/") "/$cleanRemoteName" else "$parentNorm/$cleanRemoteName"
        val total = localFile.length()
        withPooledNfs3(peer) { nfs ->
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
    ): ByteArray? = withContext(Dispatchers.IO) {
        try {
            withPooledNfs3(peer) { nfs ->
                val remoteFile = Nfs3File(nfs, BlinkSftpClient.normalizeSftpPath(remotePath))
                val buf = ByteArray(maxBytes)
                val resp = remoteFile.read(0L, maxBytes, buf, 0)
                val got = resp.bytesRead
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

    companion object {
        private const val IO_BUFFER_BYTES = 256 * 1024
        private const val READDIRPLUS_DIRCOUNT = 8 * 1024
        private const val READDIRPLUS_MAXCOUNT = 64 * 1024
        private val nfsPool = ConcurrentHashMap<String, Nfs3>()

        internal fun <T> withPooledNfs3(peer: LanPeer, block: (Nfs3) -> T): T {
            val exportPath = peer.basePath.trim().let {
                if (it.isEmpty()) "" else if (it.startsWith("/")) it else "/$it"
            }
            if (exportPath.isEmpty()) {
                throw IOException("请在添加 NFS 存储时填写导出路径（例如 /volume1/share）")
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
