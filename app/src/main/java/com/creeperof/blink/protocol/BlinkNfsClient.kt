package com.creeperof.blink.protocol

import com.emc.ecs.nfsclient.nfs.io.Nfs3File
import com.emc.ecs.nfsclient.nfs.io.NfsFileInputStream
import com.emc.ecs.nfsclient.nfs.io.NfsFileOutputStream
import com.emc.ecs.nfsclient.nfs.nfs3.Nfs3
import com.emc.ecs.nfsclient.rpc.CredentialUnix
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Native NFSv3 client powered by EMC pure-Java nfs-client.
 * Expects `peer.basePath` to hold the NFS export path (e.g. "/volume1/share").
 */
class BlinkNfsClient {

    suspend fun listDirectory(
        peer: LanPeer,
        remotePath: String
    ): List<WebDavEntry> = withContext(Dispatchers.IO) {
        val nfs = openNfs3(peer)
        val norm = BlinkSftpClient.normalizeSftpPath(remotePath)
        val dir = Nfs3File(nfs, norm)
        val children = dir.listFiles() ?: emptyList()
        children.asSequence()
            .filter { it.name != "." && it.name != ".." }
            .map { child ->
                val isDir = child.isDirectory
                val childPath = if (norm == "/") "/${child.name}" else "$norm/${child.name}"
                WebDavEntry(
                    name = child.name,
                    remotePath = childPath,
                    isDirectory = isDir,
                    sizeBytes = if (isDir) 0L else child.length().coerceAtLeast(0L),
                    lastModified = runCatching { child.lastModified() }.getOrDefault(0L)
                )
            }
            .sortedWith(
                compareByDescending<WebDavEntry> { it.isDirectory }
                    .thenBy { it.name.lowercase() }
            )
            .toList()
    }

    suspend fun createDirectory(
        peer: LanPeer,
        parentRemotePath: String,
        folderName: String
    ) = withContext(Dispatchers.IO) {
        val clean = folderName.trim().replace('/', '_').replace('\\', '_')
        require(clean.isNotEmpty()) { "文件夹名称不能为空" }
        val nfs = openNfs3(peer)
        val parentNorm = BlinkSftpClient.normalizeSftpPath(parentRemotePath)
        val targetPath = if (parentNorm == "/") "/$clean" else "$parentNorm/$clean"
        val dir = Nfs3File(nfs, targetPath)
        dir.mkdir()
    }

    suspend fun deleteEntry(
        peer: LanPeer,
        remotePath: String,
        isDirectory: Boolean
    ) = withContext(Dispatchers.IO) {
        val nfs = openNfs3(peer)
        val target = Nfs3File(nfs, BlinkSftpClient.normalizeSftpPath(remotePath))
        if (isDirectory) {
            deleteRecursive(target)
        } else {
            target.delete()
        }
    }

    suspend fun renameEntry(
        peer: LanPeer,
        remotePath: String,
        newName: String
    ): String = withContext(Dispatchers.IO) {
        val clean = newName.trim().replace('/', '_').replace('\\', '_')
        require(clean.isNotEmpty() && clean != "." && clean != "..") { "名称不合法" }
        val nfs = openNfs3(peer)
        val oldNorm = BlinkSftpClient.normalizeSftpPath(remotePath)
        val parent = oldNorm.substringBeforeLast('/', "").ifEmpty { "/" }
        val newNorm = if (parent == "/") "/$clean" else "$parent/$clean"
        val srcFile = Nfs3File(nfs, oldNorm)
        val dstFile = Nfs3File(nfs, newNorm)
        srcFile.rename(dstFile)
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
        val nfs = openNfs3(peer)
        val oldNorm = BlinkSftpClient.normalizeSftpPath(srcRemotePath)
        val parent = BlinkSftpClient.normalizeSftpPath(destDirPath)
        val newNorm = if (parent == "/") "/$clean" else "$parent/$clean"
        val srcFile = Nfs3File(nfs, oldNorm)
        val dstFile = Nfs3File(nfs, newNorm)
        srcFile.rename(dstFile)
        newNorm
    }

    suspend fun downloadFile(
        peer: LanPeer,
        remotePath: String,
        destFile: File,
        onProgress: (bytesCopied: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ) = withContext(Dispatchers.IO) {
        val nfs = openNfs3(peer)
        val remoteFile = Nfs3File(nfs, BlinkSftpClient.normalizeSftpPath(remotePath))
        val total = runCatching { remoteFile.length() }.getOrDefault(-1L)
        destFile.parentFile?.mkdirs()
        val tempFile = File(destFile.parentFile, ".${destFile.name}.blinktmp")
        try {
            NfsFileInputStream(remoteFile).use { input ->
                FileOutputStream(tempFile).use { output ->
                    val buf = ByteArray(64 * 1024)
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

    suspend fun uploadFile(
        peer: LanPeer,
        remoteDirPath: String,
        localFile: File,
        onProgress: (bytesSent: Long, totalBytes: Long) -> Unit = { _, _ -> },
        remoteFileName: String = localFile.name
    ) = withContext(Dispatchers.IO) {
        require(localFile.exists() && localFile.isFile) { "本地文件不存在" }
        val cleanRemoteName = remoteFileName.trim().ifEmpty { localFile.name }
        val nfs = openNfs3(peer)
        val parentNorm = BlinkSftpClient.normalizeSftpPath(remoteDirPath)
        val targetPath = if (parentNorm == "/") "/$cleanRemoteName" else "$parentNorm/$cleanRemoteName"
        val remoteFile = Nfs3File(nfs, targetPath)
        val total = localFile.length()
        NfsFileOutputStream(remoteFile).use { output ->
            FileInputStream(localFile).use { fis ->
                val buf = ByteArray(64 * 1024)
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
        runCatching {
            val nfs = openNfs3(peer)
            val remoteFile = Nfs3File(nfs, BlinkSftpClient.normalizeSftpPath(remotePath))
            NfsFileInputStream(remoteFile).use { input ->
                val buf = ByteArray(maxBytes)
                var total = 0
                while (total < maxBytes) {
                    val read = input.read(buf, total, maxBytes - total)
                    if (read <= 0) break
                    total += read
                }
                if (total == maxBytes) buf else buf.copyOf(total)
            }
        }.getOrNull()
    }

    private fun openNfs3(peer: LanPeer): Nfs3 {
        val exportPath = peer.basePath.trim().let {
            if (it.isEmpty()) "" else if (it.startsWith("/")) it else "/$it"
        }
        if (exportPath.isEmpty()) {
            throw IOException("请在添加 NFS 存储时填写导出路径（例如 /volume1/share）")
        }
        val key = "${peer.ip}|$exportPath"
        return nfsPool.computeIfAbsent(key) {
            Nfs3(peer.ip, exportPath, CredentialUnix(0, 0, null), 3)
        }
    }

    companion object {
        private val nfsPool = ConcurrentHashMap<String, Nfs3>()
    }
}
