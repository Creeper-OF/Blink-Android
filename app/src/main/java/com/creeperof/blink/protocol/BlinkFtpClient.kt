package com.creeperof.blink.protocol

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.apache.commons.net.ftp.FTP
import org.apache.commons.net.ftp.FTPClient
import org.apache.commons.net.ftp.FTPReply
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException

/**
 * Native FTP client supporting Windows Blink FTP (default port 2121) and third-party FTP servers.
 */
class BlinkFtpClient {

    suspend fun listDirectory(
        peer: LanPeer,
        remotePath: String,
        credentials: PeerCredentials?
    ): List<WebDavEntry> = withContext(Dispatchers.IO) {
        withFtpClient(peer, credentials) { ftp ->
            val target = BlinkSftpClient.normalizeSftpPath(remotePath)
            val files = ftp.listFiles(target) ?: emptyArray()
            files.asSequence()
                .filter { it.name != "." && it.name != ".." }
                .map { f ->
                    val childPath = if (target == "/") "/${f.name}" else "$target/${f.name}"
                    WebDavEntry(
                        name = f.name,
                        remotePath = childPath,
                        isDirectory = f.isDirectory,
                        sizeBytes = if (f.isDirectory) 0L else f.size.coerceAtLeast(0L)
                    )
                }
                .sortedWith(
                    compareByDescending<WebDavEntry> { it.isDirectory }
                        .thenBy { it.name.lowercase() }
                )
                .toList()
        }
    }

    suspend fun createDirectory(
        peer: LanPeer,
        parentRemotePath: String,
        folderName: String,
        credentials: PeerCredentials?
    ) = withContext(Dispatchers.IO) {
        val clean = folderName.trim().replace('/', '_').replace('\\', '_')
        require(clean.isNotEmpty()) { "文件夹名称不能为空" }
        val base = BlinkSftpClient.normalizeSftpPath(parentRemotePath)
        val target = if (base == "/") "/$clean" else "$base/$clean"
        withFtpClient(peer, credentials) { ftp ->
            if (!ftp.makeDirectory(target)) {
                throw IOException("FTP 创建文件夹失败：${ftp.replyString.trim()}")
            }
        }
    }

    suspend fun deleteEntry(
        peer: LanPeer,
        remotePath: String,
        isDirectory: Boolean,
        credentials: PeerCredentials?
    ) = withContext(Dispatchers.IO) {
        val target = BlinkSftpClient.normalizeSftpPath(remotePath)
        withFtpClient(peer, credentials) { ftp ->
            val ok = if (isDirectory) deleteRecursive(ftp, target) else ftp.deleteFile(target)
            if (!ok) throw IOException("FTP 删除失败：${ftp.replyString.trim()}")
        }
    }

    suspend fun downloadFile(
        peer: LanPeer,
        remotePath: String,
        destFile: File,
        credentials: PeerCredentials?,
        onProgress: (bytesCopied: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ) = withContext(Dispatchers.IO) {
        val target = BlinkSftpClient.normalizeSftpPath(remotePath)
        withFtpClient(peer, credentials) { ftp ->
            val total = runCatching { ftp.mlistFile(target)?.size ?: -1L }.getOrDefault(-1L)
            destFile.parentFile?.mkdirs()
            val tempFile = File(destFile.parentFile, ".${destFile.name}.blinktmp")
            try {
                val stream = ftp.retrieveFileStream(target)
                    ?: throw IOException("无法下载文件：${ftp.replyString.trim()}")
                stream.use { input ->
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
                    }
                }
                if (!ftp.completePendingCommand()) {
                    throw IOException("FTP 下载未完整结束")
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
        credentials: PeerCredentials?,
        onProgress: (bytesSent: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ) = withContext(Dispatchers.IO) {
        require(localFile.exists() && localFile.isFile) { "本地文件不存在" }
        val base = BlinkSftpClient.normalizeSftpPath(remoteDirPath)
        val target = if (base == "/") "/${localFile.name}" else "$base/${localFile.name}"
        val total = localFile.length()
        withFtpClient(peer, credentials) { ftp ->
            val output = ftp.storeFileStream(target)
                ?: throw IOException("无法上传文件：${ftp.replyString.trim()}")
            output.use { out ->
                FileInputStream(localFile).use { fis ->
                    val buf = ByteArray(64 * 1024)
                    var sent = 0L
                    while (true) {
                        val read = fis.read(buf)
                        if (read <= 0) break
                        out.write(buf, 0, read)
                        sent += read
                        onProgress(sent, total)
                    }
                    out.flush()
                }
            }
            if (!ftp.completePendingCommand()) {
                throw IOException("FTP 上传未完整结束")
            }
        }
    }

    private fun deleteRecursive(ftp: FTPClient, path: String): Boolean {
        val children = ftp.listFiles(path) ?: emptyArray()
        for (c in children) {
            if (c.name == "." || c.name == "..") continue
            val childPath = if (path == "/") "/${c.name}" else "$path/${c.name}"
            if (c.isDirectory) deleteRecursive(ftp, childPath) else ftp.deleteFile(childPath)
        }
        return ftp.removeDirectory(path)
    }

    private fun <T> withFtpClient(
        peer: LanPeer,
        credentials: PeerCredentials?,
        block: (FTPClient) -> T
    ): T {
        val ftp = FTPClient().apply {
            controlEncoding = "UTF-8"
            connectTimeout = 10_000
            defaultTimeout = 20_000
        }
        try {
            ftp.connect(peer.ip, peer.port)
            if (!FTPReply.isPositiveCompletion(ftp.replyCode)) {
                throw IOException("FTP 服务器拒绝连接 (${ftp.replyCode})")
            }
            val user = credentials?.username?.takeIf { it.isNotBlank() } ?: "anonymous"
            val pass = credentials?.password.orEmpty()
            if (!ftp.login(user, pass)) {
                throw BlinkRemoteException.AuthRequired()
            }
            ftp.enterLocalPassiveMode()
            ftp.setFileType(FTP.BINARY_FILE_TYPE)
            return block(ftp)
        } finally {
            runCatching { if (ftp.isConnected) { ftp.logout(); ftp.disconnect() } }
        }
    }
}
