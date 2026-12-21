package com.creeperof.blink.protocol

import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Session
import com.jcraft.jsch.SftpProgressMonitor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.util.Locale
import java.util.Properties
import java.util.Vector
import java.util.concurrent.ConcurrentHashMap

internal object LanJschSocketFactory : com.jcraft.jsch.SocketFactory {
    override fun createSocket(host: String, port: Int): Socket =
        LanNetworkUtils.lanAwareSocketFactory.createSocket(host, port).apply {
            runCatching { tcpNoDelay = true }
        }

    override fun getInputStream(socket: Socket): InputStream = socket.getInputStream()

    override fun getOutputStream(socket: Socket): OutputStream = socket.getOutputStream()
}

/**
 * Native SFTP client powered by `mwiede:jsch 2.28.9`:
 * - Unified thread-safe SSH session + idle `ChannelSftp` pool shared between directory operations,
 *   thumbnail probes, file transfers, and `RemoteStreamProxyServer`.
 * - Dynamically tunes `ChannelSftp.setBulkRequests` (2 for lightweight directory/stat/head reads vs
 *   32 for bulk file downloads/uploads) to cut per-channel memory while maximizing throughput.
 * - Never disconnects a shared SSH `Session` on coroutine `CancellationException` (e.g. off-screen
 *   scrolled thumbnails), protecting concurrent background file downloads/uploads.
 */
class BlinkSftpClient {

    suspend fun listDirectory(
        peer: LanPeer,
        remotePath: String,
        credentials: PeerCredentials?
    ): List<WebDavEntry> = withContext(Dispatchers.IO) {
        withPooledChannel(peer, credentials, bulkRequests = LIGHT_BULK_REQUESTS) { sftp ->
            val target = normalizeSftpPath(remotePath)
            @Suppress("UNCHECKED_CAST")
            val entries = sftp.ls(target) as Vector<ChannelSftp.LsEntry>
            val result = ArrayList<WebDavEntry>(entries.size)
            for (entry in entries) {
                val fn = entry.filename
                if (fn == "." || fn == "..") continue
                val isDir = entry.attrs.isDir
                val childPath = if (target == "/") "/$fn" else "$target/$fn"
                result += WebDavEntry(
                    name = fn,
                    remotePath = childPath,
                    isDirectory = isDir,
                    sizeBytes = if (isDir) 0L else entry.attrs.size.coerceAtLeast(0L),
                    lastModified = entry.attrs.mTime.toLong() * 1000L
                )
            }
            result.sortWith(
                compareByDescending<WebDavEntry> { it.isDirectory }
                    .thenBy { it.name.lowercase(Locale.ROOT) }
            )
            result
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
        withPooledChannel(peer, credentials, bulkRequests = LIGHT_BULK_REQUESTS) { sftp ->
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
        withPooledChannel(peer, credentials, bulkRequests = LIGHT_BULK_REQUESTS) { sftp ->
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
        withPooledChannel(peer, credentials, bulkRequests = LIGHT_BULK_REQUESTS) { sftp ->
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
        withPooledChannel(peer, credentials, bulkRequests = LIGHT_BULK_REQUESTS) { sftp ->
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
        withPooledChannel(peer, credentials, bulkRequests = TRANSFER_BULK_REQUESTS) { sftp ->
            val total = runCatching { sftp.lstat(target).size }.getOrDefault(-1L)
            destFile.parentFile?.mkdirs()
            val tempFile = File(destFile.parentFile, ".${destFile.name}.blinktmp")
            try {
                BufferedOutputStream(FileOutputStream(tempFile), IO_BUFFER_BYTES).use { fos ->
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
        withPooledChannel(peer, credentials, bulkRequests = TRANSFER_BULK_REQUESTS) { sftp ->
            BufferedInputStream(FileInputStream(localFile), IO_BUFFER_BYTES).use { fis ->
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
        try {
            val target = normalizeSftpPath(remotePath)
            // Reading only prefix bytes closes InputStream early (sending SSH_FXP_CLOSE), so use a
            // dedicated lightweight channel (bulkRequests=2) on the pooled SSH session!
            withFreshChannelOnPooledSession(peer, credentials, bulkRequests = LIGHT_BULK_REQUESTS) { sftp ->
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
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
    }

    private data class IdleSftpChannel(
        val session: Session,
        val channel: ChannelSftp,
        val lastUsedMs: Long
    )

    companion object {
        private const val IO_BUFFER_BYTES = 256 * 1024
        private const val LIGHT_BULK_REQUESTS = 4
        private const val TRANSFER_BULK_REQUESTS = 32
        private const val MAX_IDLE_CHANNELS_PER_HOST = 3
        private const val CHANNEL_IDLE_TTL_MS = 45_000L

        private val poolLock = Any()
        private val sessionPool = ConcurrentHashMap<String, Session>()
        private val idleChannels = HashMap<String, ArrayDeque<IdleSftpChannel>>()

        private fun resolveCredentials(peer: LanPeer, credentials: PeerCredentials?): PeerCredentials {
            return when {
                credentials != null && credentials.username.isNotBlank() -> credentials
                !peer.requireAuth -> PeerCredentials(username = "blink", password = "")
                else -> throw BlinkRemoteException.AuthRequired()
            }
        }

        internal fun poolKeyFor(peer: LanPeer, credentials: PeerCredentials?): String {
            val creds = when {
                credentials != null && credentials.username.isNotBlank() -> credentials
                else -> PeerCredentials(username = "blink", password = "")
            }
            return "${peer.ip}:${peer.port}|${creds.username}|${creds.password.hashCode()}"
        }

        internal fun acquireOrConnectSession(peer: LanPeer, credentials: PeerCredentials?, requireAuthCheck: Boolean = true): Session {
            val creds = if (requireAuthCheck) {
                resolveCredentials(peer, credentials)
            } else {
                credentials?.takeIf { it.username.isNotBlank() } ?: PeerCredentials(username = "blink", password = "")
            }
            val key = "${peer.ip}:${peer.port}|${creds.username}|${creds.password.hashCode()}"
            synchronized(poolLock) {
                val existing = sessionPool[key]
                if (existing != null && existing.isConnected) return existing
                sessionPool.remove(key)
                clearIdleChannelsLocked(key)
            }
            val fresh = JSch().getSession(creds.username, peer.ip, peer.port).apply {
                setSocketFactory(LanJschSocketFactory)
                setPassword(creds.password.toByteArray(Charsets.UTF_8))
                setConfig(
                    Properties().apply {
                        put("StrictHostKeyChecking", "no")
                        put("PreferredAuthentications", "none,password,keyboard-interactive")
                    }
                )
                serverAliveInterval = 30_000
                connect(8_000)
            }
            var winner = fresh
            var discard: Session? = null
            synchronized(poolLock) {
                val raced = sessionPool[key]
                if (raced != null && raced.isConnected) {
                    winner = raced
                    discard = fresh
                } else {
                    sessionPool[key] = fresh
                }
            }
            discard?.let { runCatching { it.disconnect() } }
            return winner
        }

        private fun clearIdleChannelsLocked(key: String) {
            val q = idleChannels.remove(key) ?: return
            while (q.isNotEmpty()) {
                val item = q.removeFirst()
                runCatching { item.channel.disconnect() }
            }
        }

        internal fun evictSessionIfMatches(key: String, failedSession: Session?) {
            var toClose: Session? = null
            synchronized(poolLock) {
                val cur = sessionPool[key]
                if (cur != null && (failedSession == null || cur === failedSession || !cur.isConnected)) {
                    toClose = sessionPool.remove(key)
                    clearIdleChannelsLocked(key)
                }
            }
            toClose?.let { runCatching { it.disconnect() } }
        }

        private fun borrowChannel(
            peer: LanPeer,
            credentials: PeerCredentials?,
            bulkRequests: Int,
            requireAuthCheck: Boolean = true
        ): Triple<String, Session, ChannelSftp> {
            val creds = if (requireAuthCheck) {
                resolveCredentials(peer, credentials)
            } else {
                credentials?.takeIf { it.username.isNotBlank() } ?: PeerCredentials(username = "blink", password = "")
            }
            val key = "${peer.ip}:${peer.port}|${creds.username}|${creds.password.hashCode()}"
            val now = System.currentTimeMillis()
            synchronized(poolLock) {
                val q = idleChannels[key]
                while (q != null && q.isNotEmpty()) {
                    val item = q.removeFirst()
                    val alive = (now - item.lastUsedMs) <= CHANNEL_IDLE_TTL_MS &&
                        item.session.isConnected &&
                        item.channel.isConnected &&
                        !item.channel.isClosed
                    if (alive) {
                        runCatching { item.channel.bulkRequests = bulkRequests }
                        return Triple(key, item.session, item.channel)
                    } else {
                        runCatching { item.channel.disconnect() }
                    }
                }
            }
            val session = acquireOrConnectSession(peer, credentials, requireAuthCheck)
            val channel = (session.openChannel("sftp") as ChannelSftp).apply {
                runCatching { setBulkRequests(bulkRequests) }
                connect(8_000)
            }
            return Triple(key, session, channel)
        }

        private fun recycleChannel(key: String, session: Session, channel: ChannelSftp) {
            if (!session.isConnected || !channel.isConnected || channel.isClosed) {
                runCatching { channel.disconnect() }
                return
            }
            val now = System.currentTimeMillis()
            var overflow: ChannelSftp? = null
            synchronized(poolLock) {
                if (sessionPool[key] !== session) {
                    overflow = channel
                } else {
                    val q = idleChannels.getOrPut(key) { ArrayDeque() }
                    q.removeIf { entry ->
                        val stale = (now - entry.lastUsedMs) > CHANNEL_IDLE_TTL_MS ||
                            !entry.channel.isConnected || entry.channel.isClosed
                        if (stale) runCatching { entry.channel.disconnect() }
                        stale
                    }
                    if (q.size >= MAX_IDLE_CHANNELS_PER_HOST) {
                        overflow = q.removeLast().channel
                    }
                    q.addFirst(IdleSftpChannel(session, channel, now))
                }
            }
            overflow?.let { runCatching { it.disconnect() } }
        }

        internal fun <T> withPooledChannel(
            peer: LanPeer,
            credentials: PeerCredentials?,
            bulkRequests: Int = LIGHT_BULK_REQUESTS,
            requireAuthCheck: Boolean = true,
            block: (ChannelSftp) -> T
        ): T {
            var attempt = 0
            while (true) {
                var key = ""
                var session: Session? = null
                var channel: ChannelSftp? = null
                var reusable = false
                try {
                    val borrowed = borrowChannel(peer, credentials, bulkRequests, requireAuthCheck)
                    key = borrowed.first
                    session = borrowed.second
                    channel = borrowed.third
                    val result = block(channel)
                    reusable = true
                    return result
                } catch (ce: CancellationException) {
                    // Coroutine cancelled: close ONLY this channel, NEVER kill the shared SSH session!
                    reusable = false
                    throw ce
                } catch (e: JSchException) {
                    reusable = false
                    val msg = e.message.orEmpty()
                    if (msg.contains("Auth fail", ignoreCase = true) || msg.contains("Auth cancel", ignoreCase = true)) {
                        if (key.isNotEmpty()) evictSessionIfMatches(key, session)
                        throw BlinkRemoteException.AuthRequired()
                    }
                    if (session?.isConnected == false && key.isNotEmpty()) {
                        evictSessionIfMatches(key, session)
                    }
                    if (attempt == 0) {
                        attempt++
                        continue
                    }
                    throw IOException("SFTP 连接失败：${e.message ?: "无法连接到主机"}", e)
                } catch (e: Exception) {
                    reusable = false
                    if (e is BlinkRemoteException) throw e
                    if (session?.isConnected == false && key.isNotEmpty()) {
                        evictSessionIfMatches(key, session)
                    }
                    if (attempt == 0) {
                        attempt++
                        continue
                    }
                    throw e
                } finally {
                    val ch = channel
                    val sess = session
                    if (ch != null) {
                        if (reusable && sess != null && key.isNotEmpty()) {
                            recycleChannel(key, sess, ch)
                        } else {
                            runCatching { ch.disconnect() }
                        }
                    }
                }
            }
        }

        internal fun <T> withFreshChannelOnPooledSession(
            peer: LanPeer,
            credentials: PeerCredentials?,
            bulkRequests: Int = TRANSFER_BULK_REQUESTS,
            requireAuthCheck: Boolean = true,
            block: (ChannelSftp) -> T
        ): T {
            var attempt = 0
            while (true) {
                val key = poolKeyFor(peer, credentials)
                var session: Session? = null
                var channel: ChannelSftp? = null
                try {
                    session = acquireOrConnectSession(peer, credentials, requireAuthCheck)
                    channel = (session.openChannel("sftp") as ChannelSftp).apply {
                        runCatching { setBulkRequests(bulkRequests) }
                        connect(8_000)
                    }
                    return block(channel)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: JSchException) {
                    val msg = e.message.orEmpty()
                    if (msg.contains("Auth fail", ignoreCase = true) || msg.contains("Auth cancel", ignoreCase = true)) {
                        evictSessionIfMatches(key, session)
                        throw BlinkRemoteException.AuthRequired()
                    }
                    if (session?.isConnected == false) {
                        evictSessionIfMatches(key, session)
                    }
                    if (attempt == 0) {
                        attempt++
                        continue
                    }
                    throw IOException("SFTP 连接失败：${e.message ?: "无法连接到主机"}", e)
                } catch (e: Exception) {
                    if (e is BlinkRemoteException) throw e
                    if (session?.isConnected == false) {
                        evictSessionIfMatches(key, session)
                    }
                    if (attempt == 0) {
                        attempt++
                        continue
                    }
                    throw e
                } finally {
                    runCatching { channel?.disconnect() }
                }
            }
        }

        fun normalizeSftpPath(path: String): String {
            val cleaned = path.trim().replace(MULTI_SLASH_REGEX, "/")
            if (cleaned.isEmpty() || cleaned == "/") return "/"
            val withLeading = if (cleaned.startsWith("/")) cleaned else "/$cleaned"
            return withLeading.trimEnd('/')
        }

        private val MULTI_SLASH_REGEX = Regex("/+")
    }
}
