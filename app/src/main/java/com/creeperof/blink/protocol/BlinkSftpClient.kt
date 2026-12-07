package com.creeperof.blink.protocol

import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Session
import com.jcraft.jsch.SftpProgressMonitor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.Properties
import java.util.Vector

class BlinkSftpClient {

    suspend fun listDirectory(
        peer: LanPeer,
        remotePath: String,
        credentials: PeerCredentials?
    ): List<WebDavEntry> = withContext(Dispatchers.IO) {
        withSftpChannel(peer, credentials) { sftp ->
            val target = normalizeSftpPath(remotePath)
            @Suppress("UNCHECKED_CAST")
            val entries = sftp.ls(target) as Vector<ChannelSftp.LsEntry>
            entries.asSequence()
                .filter { it.filename != "." && it.filename != ".." }
                .map { entry ->
                    val isDir = entry.attrs.isDir
                    val childPath = if (target == "/") "/${entry.filename}" else "$target/${entry.filename}"
                    WebDavEntry(
                        name = entry.filename,
                        remotePath = childPath,
                        isDirectory = isDir,
                        sizeBytes = if (isDir) 0L else entry.attrs.size.coerceAtLeast(0L),
                        lastModified = entry.attrs.mTime.toLong() * 1000L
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
        val base = normalizeSftpPath(parentRemotePath)
        val target = if (base == "/") "/$clean" else "$base/$clean"
        withSftpChannel(peer, credentials) { sftp ->
            sftp.mkdir(target)
        }
    }

    suspend fun deleteEntry(
        peer: LanPeer,
        remotePath: String,
        isDirectory: Boolean,
        credentials: PeerCredentials?
    ) = withContext(Dispatchers.IO) {
        val target = normalizeSftpPath(remotePath)
        withSftpChannel(peer, credentials) { sftp ->
            if (isDirectory) {
                deleteRecursive(sftp, target)
            } else {
                sftp.rm(target)
            }
        }
    }

    suspend fun renameEntry(
        peer: LanPeer,
        remotePath: String,
        newName: String,
        credentials: PeerCredentials?
    ): String = withContext(Dispatchers.IO) {
        val clean = newName.trim().replace('/', '_').replace('\\', '_')
        require(clean.isNotEmpty() && clean != "." && clean != "..") { "名称不合法" }
        val oldTarget = normalizeSftpPath(remotePath)
        val parent = oldTarget.substringBeforeLast('/', "").ifEmpty { "/" }
        val newTarget = if (parent == "/") "/$clean" else "$parent/$clean"
        withSftpChannel(peer, credentials) { sftp ->
            sftp.rename(oldTarget, newTarget)
        }
        newTarget
    }

    suspend fun downloadFile(
        peer: LanPeer,
        remotePath: String,
        destFile: File,
        credentials: PeerCredentials?,
        onProgress: (bytesCopied: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ) = withContext(Dispatchers.IO) {
        val target = normalizeSftpPath(remotePath)
        withSftpChannel(peer, credentials) { sftp ->
            val total = runCatching { sftp.lstat(target).size }.getOrDefault(-1L)
            destFile.parentFile?.mkdirs()
            val tempFile = File(destFile.parentFile, ".${destFile.name}.blinktmp")
            try {
                FileOutputStream(tempFile).use { fos ->
                    sftp.get(target, fos, progressMonitor(total, onProgress))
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
        val base = normalizeSftpPath(remoteDirPath)
        val target = if (base == "/") "/${localFile.name}" else "$base/${localFile.name}"
        val total = localFile.length()
        withSftpChannel(peer, credentials) { sftp ->
            FileInputStream(localFile).use { fis ->
                sftp.put(fis, target, progressMonitor(total, onProgress), ChannelSftp.OVERWRITE)
            }
        }
    }

    private fun deleteRecursive(sftp: ChannelSftp, path: String) {
        @Suppress("UNCHECKED_CAST")
        val children = sftp.ls(path) as Vector<ChannelSftp.LsEntry>
        for (child in children) {
            if (child.filename == "." || child.filename == "..") continue
            val childPath = if (path == "/") "/${child.filename}" else "$path/${child.filename}"
            if (child.attrs.isDir) {
                deleteRecursive(sftp, childPath)
            } else {
                sftp.rm(childPath)
            }
        }
        sftp.rmdir(path)
    }

    private fun progressMonitor(
        totalBytes: Long,
        onProgress: (Long, Long) -> Unit
    ): SftpProgressMonitor = object : SftpProgressMonitor {
        private var transferred = 0L
        override fun init(op: Int, src: String?, dest: String?, max: Long) {
            transferred = 0L
        }

        override fun count(count: Long): Boolean {
            transferred += count
            onProgress(transferred, totalBytes)
            return true
        }

        override fun end() {
            if (totalBytes > 0) onProgress(totalBytes, totalBytes)
        }
    }

    private fun <T> withSftpChannel(
        peer: LanPeer,
        credentials: PeerCredentials?,
        block: (ChannelSftp) -> T
    ): T {
        val creds = credentials?.takeIf { it.username.isNotBlank() }
            ?: throw BlinkRemoteException.AuthRequired()
        var session: Session? = null
        var channel: ChannelSftp? = null
        try {
            val jsch = JSch()
            session = jsch.getSession(creds.username, peer.ip, peer.port).apply {
                setPassword(creds.password)
                setConfig(
                    Properties().apply {
                        put("StrictHostKeyChecking", "no")
                        put("PreferredAuthentications", "password,keyboard-interactive")
                    }
                )
                connect(8_000)
            }
            channel = (session.openChannel("sftp") as ChannelSftp).apply {
                connect(8_000)
            }
            return block(channel)
        } catch (e: JSchException) {
            val msg = e.message.orEmpty()
            if (msg.contains("Auth fail", ignoreCase = true) || msg.contains("Auth cancel", ignoreCase = true)) {
                throw BlinkRemoteException.AuthRequired()
            }
            throw IOException("SFTP 连接失败：${e.message ?: "无法连接到主机"}", e)
        } finally {
            runCatching { channel?.disconnect() }
            runCatching { session?.disconnect() }
        }
    }

    companion object {
        fun normalizeSftpPath(path: String): String {
            val cleaned = path.trim().replace(Regex("/+"), "/")
            if (cleaned.isEmpty() || cleaned == "/") return "/"
            val withLeading = if (cleaned.startsWith("/")) cleaned else "/$cleaned"
            return withLeading.trimEnd('/')
        }
    }
}
