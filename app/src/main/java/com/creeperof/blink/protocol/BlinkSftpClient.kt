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
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.util.Properties
import java.util.Vector
import java.util.concurrent.ConcurrentHashMap

internal object LanJschSocketFactory : com.jcraft.jsch.SocketFactory {
    override fun createSocket(host: String, port: Int): Socket =
        LanNetworkUtils.lanAwareSocketFactory.createSocket(host, port)

    override fun getInputStream(socket: Socket): InputStream = socket.getInputStream()

    override fun getOutputStream(socket: Socket): OutputStream = socket.getOutputStream()
}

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

    suspend fun moveEntry(
        peer: LanPeer,
        srcRemotePath: String,
        destDirPath: String,
        destName: String,
        credentials: PeerCredentials?
    ): String = withContext(Dispatchers.IO) {
        val clean = destName.trim().replace('/', '_').replace('\\', '_')
        require(clean.isNotEmpty() && clean != "." && clean != "..") { "名称不合法" }
        val oldTarget = normalizeSftpPath(srcRemotePath)
        val parent = normalizeSftpPath(destDirPath)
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
        onProgress: (bytesSent: Long, totalBytes: Long) -> Unit = { _, _ -> },
        remoteFileName: String = localFile.name
    ) = withContext(Dispatchers.IO) {
        require(localFile.exists() && localFile.isFile) { "本地文件不存在" }
        val cleanRemoteName = remoteFileName.trim().ifEmpty { localFile.name }
        val base = normalizeSftpPath(remoteDirPath)
        val target = if (base == "/") "/$cleanRemoteName" else "$base/$cleanRemoteName"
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

    suspend fun readHeadBytes(
        peer: LanPeer,
        remotePath: String,
        maxBytes: Int,
        credentials: PeerCredentials?
    ): ByteArray? = withContext(Dispatchers.IO) {
        runCatching {
            val target = normalizeSftpPath(remotePath)
            withSftpChannel(peer, credentials) { sftp ->
                sftp.get(target).use { input ->
                    val buf = ByteArray(maxBytes)
                    var total = 0
                    while (total < maxBytes) {
                        val read = input.read(buf, total, maxBytes - total)
                        if (read <= 0) break
                        total += read
                    }
                    if (total == maxBytes) buf else buf.copyOf(total)
                }
            }
        }.getOrNull()
    }

    private fun <T> withSftpChannel(
        peer: LanPeer,
        credentials: PeerCredentials?,
        block: (ChannelSftp) -> T
    ): T {
        val creds = when {
            credentials != null && credentials.username.isNotBlank() -> credentials
            !peer.requireAuth -> PeerCredentials(username = "blink", password = "")
            else -> throw BlinkRemoteException.AuthRequired()
        }
        val poolKey = "${peer.ip}:${peer.port}|${creds.username}|${creds.password.hashCode()}"

        fun acquireSession(): Session {
            val existing = sessionPool[poolKey]
            if (existing != null && existing.isConnected) return existing
            val jsch = JSch()
            val fresh = jsch.getSession(creds.username, peer.ip, peer.port).apply {
                setSocketFactory(LanJschSocketFactory)
                setPassword(creds.password)
                setConfig(
                    Properties().apply {
                        put("StrictHostKeyChecking", "no")
                        put("PreferredAuthentications", "none,password,keyboard-interactive")
                    }
                )
                serverAliveInterval = 30_000
                connect(8_000)
            }
            sessionPool[poolKey] = fresh
            return fresh
        }

        var attempt = 0
        while (true) {
            var channel: ChannelSftp? = null
            try {
                val session = synchronized(sessionPool) { acquireSession() }
                channel = (session.openChannel("sftp") as ChannelSftp).apply {
                    connect(8_000)
                }
                return block(channel)
            } catch (e: JSchException) {
                val msg = e.message.orEmpty()
                if (msg.contains("Auth fail", ignoreCase = true) || msg.contains("Auth cancel", ignoreCase = true)) {
                    evictSession(poolKey)
                    throw BlinkRemoteException.AuthRequired()
                }
                evictSession(poolKey)
                if (attempt == 0) {
                    attempt++
                    continue
                }
                throw IOException("SFTP 连接失败：${e.message ?: "无法连接到主机"}", e)
            } catch (e: Exception) {
                if (attempt == 0 && e !is BlinkRemoteException) {
                    evictSession(poolKey)
                    attempt++
                    continue
                }
                throw e
            } finally {
                runCatching { channel?.disconnect() }
            }
        }
    }

    companion object {
        private val sessionPool = ConcurrentHashMap<String, Session>()

        private fun evictSession(key: String) {
            sessionPool.remove(key)?.let { runCatching { it.disconnect() } }
        }
        fun normalizeSftpPath(path: String): String {
            val cleaned = path.trim().replace(Regex("/+"), "/")
            if (cleaned.isEmpty() || cleaned == "/") return "/"
            val withLeading = if (cleaned.startsWith("/")) cleaned else "/$cleaned"
            return withLeading.trimEnd('/')
        }
    }
}
