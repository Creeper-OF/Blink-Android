package com.creeperof.blink.protocol

import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Session
import com.jcraft.jsch.SftpProgressMonitor
import com.jcraft.jsch.UserInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.Properties
import java.util.Vector
import java.util.concurrent.ConcurrentHashMap

internal object LanJschSocketFactory : com.jcraft.jsch.SocketFactory {
    override fun createSocket(host: String, port: Int): Socket =
        LanNetworkUtils.lanAwareSocketFactory.createSocket(host, port).apply {
            runCatching { tcpNoDelay = true }
            runCatching { receiveBufferSize = maxOf(receiveBufferSize, 512 * 1024) }
        }

    override fun getInputStream(socket: Socket): InputStream = socket.getInputStream()

    override fun getOutputStream(socket: Socket): OutputStream = socket.getOutputStream()
}

/**
 * Physical SSH TCP session 3-lane separation (`v0.9.8` Fast/Bulk Thumbnail + Streaming Isolation):
 * - [CONTROL]: Fast lane for directory `ls`, file ops, `<= 256 KB` EXIF/audio/small-image probes,
 *   and `RemoteBlockMediaDataSource` `256 KB` video frame slices. Never blocked by multi-MB downloads!
 * - [THUMB_BULK]: Dedicated slow/heavy lane for multi-MB fallback full-image thumbnail downloads
 *   (non-EXIF PNGs/WebPs/large JPEGs) so large image streams never stall fast probes on [CONTROL].
 * - [STREAMING]: Dedicated exclusively to active `ExoPlayer` video/audio playback in
 *   `RemoteStreamProxyServer`, completely eliminating single-TCP head-of-line blocking!
 */
enum class SftpSessionLane {
    CONTROL,
    THUMB_BULK,
    STREAMING
}

/**
 * Trust-On-First-Use (TOFU) host key fingerprint tracker for SFTP connections:
 * - Computes and caches standard OpenSSH `SHA256:<base64>` host key fingerprints on connect
 *   so UI/diagnostics can inspect server identity while remaining zero-friction across LAN DHCP.
 */
object SftpHostFingerprintRegistry : HostKeyRepository {
    private val knownFingerprints = ConcurrentHashMap<String, String>()
    private val knownHostKeys = ConcurrentHashMap<String, HostKey>()

    fun computeSha256Fingerprint(keyBytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(keyBytes)
        return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest)
    }

    fun getFingerprintFor(host: String): String? = knownFingerprints[host]

    override fun check(host: String, key: ByteArray): Int {
        val fp = computeSha256Fingerprint(key)
        knownFingerprints[host] = fp
        return HostKeyRepository.OK
    }

    override fun add(hostkey: HostKey, ui: UserInfo?) {
        knownHostKeys[hostkey.host] = hostkey
    }

    override fun remove(host: String, type: String?) {
        knownFingerprints.remove(host)
        knownHostKeys.remove(host)
    }

    override fun remove(host: String, type: String?, key: ByteArray?) {
        knownFingerprints.remove(host)
        knownHostKeys.remove(host)
    }

    override fun getKnownHostsRepositoryID(): String = "blink-tofu-memory"

    override fun getHostKey(): Array<HostKey> = knownHostKeys.values.toTypedArray()

    override fun getHostKey(host: String?, type: String?): Array<HostKey> {
        val hk = if (host != null) knownHostKeys[host] else null
        return if (hk != null) arrayOf(hk) else emptyArray()
    }
}

/**
 * Native SFTP client powered by `mwiede:jsch 2.28.9` (`v0.9.8` Tri-Lane Zero-Handshake Architecture):
 * - Three physically isolated SSH session pools (`CONTROL` vs `THUMB_BULK` vs `STREAMING`) +
 *   per-lane idle `ChannelSftp` pool (`MAX_IDLE_CHANNELS_PER_HOST = 6`).
 * - Reuses warm pooled `ChannelSftp` channels for `readRangeBytesBlocking` (`256 KB` `MediaDataSource`
 *   blocks & `256 KB` EXIF probes), eliminating 6-RTT `openChannel("sftp")` / `disconnect()` storms!
 * - Supports zero-`.blinktmp` in-memory bounded reads (`readBoundedBytes`) on `THUMB_BULK` for
 *   non-EXIF images, `ChannelSftp.RESUME` byte-offset download resumption, and PEM/OpenSSH private keys.
 */
class BlinkSftpClient {

    suspend fun listDirectory(
        peer: LanPeer,
        remotePath: String,
        credentials: PeerCredentials?
    ): List<WebDavEntry> = withContext(Dispatchers.IO) {
        withPooledChannel(peer, credentials, bulkRequests = LIGHT_BULK_REQUESTS, lane = SftpSessionLane.CONTROL) { sftp ->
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

    /**
     * Byte-offset resumable SFTP download (`ChannelSftp.RESUME`):
     * - Checks `.blinktmp` + `.blinktmp.meta` against remote `lstat` (`size` & `mTime`).
     * - Appends directly from `resumeOffset` without re-transferring already saved gigabytes!
     */
    suspend fun downloadFile(
        peer: LanPeer,
        remotePath: String,
        destFile: File,
        credentials: PeerCredentials?,
        onProgress: (bytesCopied: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ) = withContext(Dispatchers.IO) {
        val target = normalizeSftpPath(remotePath)
        destFile.parentFile?.mkdirs()
        val resumeFiles = DownloadResumeTracker.filesFor(destFile)
        var knownTotal = -1L

        withPooledChannel(peer, credentials, bulkRequests = TRANSFER_BULK_REQUESTS) { sftp ->
            val attrs = runCatching { sftp.lstat(target) }.getOrNull()
            knownTotal = attrs?.size?.takeIf { it > 0L } ?: -1L
            val remoteMtimeMs = (attrs?.mTime?.toLong() ?: 0L) * 1000L
            val resumeOffset = DownloadResumeTracker.prepareResumeOffset(
                files = resumeFiles,
                remoteTotalBytes = knownTotal,
                remoteMtimeMs = remoteMtimeMs
            )
            try {
                BufferedOutputStream(FileOutputStream(resumeFiles.tempFile, resumeOffset > 0L), IO_BUFFER_BYTES).use { fos ->
                    val mode = if (resumeOffset > 0L) ChannelSftp.RESUME else ChannelSftp.OVERWRITE
                    sftp.get(target, fos, progressMonitor(knownTotal, onProgress), mode, resumeOffset)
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
    ): ByteArray? = readRangeBytes(peer, remotePath, 0L, maxBytes, credentials, SftpSessionLane.CONTROL)

    /**
     * Reads up to `maxBytes` of an image/file directly into RAM over `SftpSessionLane.THUMB_BULK`
     * with ZERO `.blinktmp` / `.blinktmp.meta` temporary disk writes and immediate cancellation!
     */
    suspend fun readBoundedBytes(
        peer: LanPeer,
        remotePath: String,
        expectedSize: Long,
        maxBytes: Int,
        credentials: PeerCredentials?,
        lane: SftpSessionLane = SftpSessionLane.THUMB_BULK,
        onCancelCheck: () -> Unit = {}
    ): ByteArray? = withContext(Dispatchers.IO) {
        if (maxBytes <= 0 || expectedSize > maxBytes.toLong()) return@withContext null
        try {
            val target = normalizeSftpPath(remotePath)
            withPooledChannel(
                peer = peer,
                credentials = credentials,
                bulkRequests = BULK_THUMB_REQUESTS,
                requireAuthCheck = true,
                lane = lane
            ) { sftp ->
                sftp.get(target, null, 0L).use { input ->
                    if (expectedSize in 1L..maxBytes.toLong()) {
                        val exact = expectedSize.toInt()
                        val buf = ByteArray(exact)
                        var total = 0
                        while (total < exact) {
                            onCancelCheck()
                            val chunk = minOf(64 * 1024, exact - total)
                            val r = input.read(buf, total, chunk)
                            if (r <= 0) break
                            total += r
                        }
                        if (total == exact) buf else buf.copyOf(total)
                    } else {
                        val out = ByteArrayOutputStream(256 * 1024)
                        val scratch = ByteArray(64 * 1024)
                        var total = 0
                        while (total <= maxBytes) {
                            onCancelCheck()
                            val r = input.read(scratch)
                            if (r <= 0) break
                            total += r
                            if (total > maxBytes) return@use null
                            out.write(scratch, 0, r)
                        }
                        out.toByteArray()
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Lightweight raw stream-to-temp for rare 12..24 MB giant images without `DownloadResumeTracker`
     * `.blinktmp.meta` disk I/O, routed on `THUMB_BULK` so `CONTROL` probes never stall.
     */
    suspend fun streamToTempRaw(
        peer: LanPeer,
        remotePath: String,
        destFile: File,
        credentials: PeerCredentials?,
        lane: SftpSessionLane = SftpSessionLane.THUMB_BULK,
        onCancelCheck: () -> Unit = {}
    ) = withContext(Dispatchers.IO) {
        val target = normalizeSftpPath(remotePath)
        destFile.parentFile?.mkdirs()
        withPooledChannel(
            peer = peer,
            credentials = credentials,
            bulkRequests = BULK_THUMB_REQUESTS,
            requireAuthCheck = true,
            lane = lane
        ) { sftp ->
            sftp.get(target, null, 0L).use { input ->
                BufferedOutputStream(FileOutputStream(destFile), IO_BUFFER_BYTES).use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        onCancelCheck()
                        val r = input.read(buf)
                        if (r <= 0) break
                        out.write(buf, 0, r)
                    }
                    out.flush()
                }
            }
        }
    }

    /**
     * Reads an exact byte slice `[offset, offset + maxBytes)` from SFTP reusing a pooled
     * `ChannelSftp` (`0` channel open/close handshakes!) with pipelined `bulkRequests` (`8` = `256 KB`
     * single-RTT burst for `MediaDataSource` & EXIF `256 KB` probes).
     */
    suspend fun readRangeBytes(
        peer: LanPeer,
        remotePath: String,
        offset: Long,
        maxBytes: Int,
        credentials: PeerCredentials?,
        lane: SftpSessionLane = SftpSessionLane.CONTROL
    ): ByteArray? = withContext(Dispatchers.IO) {
        readRangeBytesBlocking(peer, remotePath, offset, maxBytes, credentials, lane, requireAuthCheck = true)
    }

    private data class IdleSftpChannel(
        val session: Session,
        val channel: ChannelSftp,
        val lastUsedMs: Long
    )

    companion object {
        private const val IO_BUFFER_BYTES = 256 * 1024
        private const val PROBE_BULK_REQUESTS = 2
        private const val LIGHT_BULK_REQUESTS = 4
        private const val BLOCK_256K_BULK_REQUESTS = 8
        private const val BULK_THUMB_REQUESTS = 24
        private const val TRANSFER_BULK_REQUESTS = 32
        private const val MAX_IDLE_CHANNELS_PER_HOST = 6
        private const val CHANNEL_IDLE_TTL_MS = 90_000L

        private val poolLock = Any()
        private val controlSessionPool = ConcurrentHashMap<String, Session>()
        private val thumbBulkSessionPool = ConcurrentHashMap<String, Session>()
        private val streamingSessionPool = ConcurrentHashMap<String, Session>()
        private val idleChannels = HashMap<String, ArrayDeque<IdleSftpChannel>>()

        internal fun sessionMapFor(lane: SftpSessionLane): ConcurrentHashMap<String, Session> = when (lane) {
            SftpSessionLane.CONTROL -> controlSessionPool
            SftpSessionLane.THUMB_BULK -> thumbBulkSessionPool
            SftpSessionLane.STREAMING -> streamingSessionPool
        }

        private fun resolveCredentials(peer: LanPeer, credentials: PeerCredentials?): PeerCredentials {
            return when {
                credentials != null && (credentials.username.isNotBlank() || credentials.hasPrivateKey) -> {
                    if (credentials.username.isBlank()) credentials.copy(username = "root") else credentials
                }
                !peer.requireAuth -> PeerCredentials(username = "blink", password = "")
                else -> throw BlinkRemoteException.AuthRequired()
            }
        }

        internal fun poolKeyFor(
            peer: LanPeer,
            credentials: PeerCredentials?,
            lane: SftpSessionLane = SftpSessionLane.CONTROL
        ): String {
            val creds = when {
                credentials != null && (credentials.username.isNotBlank() || credentials.hasPrivateKey) -> {
                    if (credentials.username.isBlank()) credentials.copy(username = "root") else credentials
                }
                else -> PeerCredentials(username = "blink", password = "")
            }
            return "${lane.name}|${peer.ip}:${peer.port}|${creds.username}|${creds.password.hashCode()}|${creds.privateKeyPem.hashCode()}|${creds.privateKeyPassphrase.hashCode()}"
        }

        internal fun prewarmControlSession(peer: LanPeer, credentials: PeerCredentials?) {
            runCatching {
                acquireOrConnectSession(peer, credentials, requireAuthCheck = true, lane = SftpSessionLane.CONTROL)
            }
        }

        internal fun acquireOrConnectSession(
            peer: LanPeer,
            credentials: PeerCredentials?,
            requireAuthCheck: Boolean = true,
            lane: SftpSessionLane = SftpSessionLane.CONTROL
        ): Session {
            val creds = if (requireAuthCheck) {
                resolveCredentials(peer, credentials)
            } else {
                credentials?.takeIf { it.username.isNotBlank() || it.hasPrivateKey }?.let {
                    if (it.username.isBlank()) it.copy(username = "root") else it
                } ?: PeerCredentials(username = "blink", password = "")
            }
            val key = poolKeyFor(peer, creds, lane)
            val targetMap = sessionMapFor(lane)

            synchronized(poolLock) {
                val existing = targetMap[key]
                if (existing != null && existing.isConnected) return existing
                targetMap.remove(key)
                clearIdleChannelsLocked(key)
            }

            val jsch = JSch().apply {
                hostKeyRepository = SftpHostFingerprintRegistry
                if (creds.hasPrivateKey) {
                    val keyBytes = normalizePemBytes(creds.privateKeyPem)
                    val passBytes = creds.privateKeyPassphrase
                        .takeIf { it.isNotEmpty() }
                        ?.toByteArray(Charsets.UTF_8)
                    try {
                        addIdentity("blink-key", keyBytes, null, passBytes)
                    } catch (e: JSchException) {
                        throw BlinkRemoteException.AuthRequired()
                    }
                }
            }

            val prefAuth = if (creds.hasPrivateKey) {
                "publickey,password,keyboard-interactive,none"
            } else {
                "none,password,keyboard-interactive"
            }

            val fresh = jsch.getSession(creds.username, peer.ip, peer.port).apply {
                setSocketFactory(LanJschSocketFactory)
                if (creds.password.isNotEmpty() || !creds.hasPrivateKey) {
                    setPassword(creds.password.toByteArray(Charsets.UTF_8))
                }
                setConfig(
                    Properties().apply {
                        put("StrictHostKeyChecking", "no")
                        put("PreferredAuthentications", prefAuth)
                    }
                )
                serverAliveInterval = 30_000
                serverAliveCountMax = 3
                connect(8_000)
            }

            runCatching {
                fresh.hostKey?.let { hk -> SftpHostFingerprintRegistry.add(hk, null) }
            }

            var winner = fresh
            var discard: Session? = null
            synchronized(poolLock) {
                val raced = targetMap[key]
                if (raced != null && raced.isConnected) {
                    winner = raced
                    discard = fresh
                } else {
                    targetMap[key] = fresh
                }
            }
            discard?.let { runCatching { it.disconnect() } }
            return winner
        }

        internal fun normalizePemBytes(rawPem: String): ByteArray {
            val trimmed = rawPem.trim().replace("\r\n", "\n").replace('\r', '\n')
            val withTrailingNewline = if (trimmed.endsWith("\n")) trimmed else "$trimmed\n"
            return withTrailingNewline.toByteArray(Charsets.UTF_8)
        }

        private fun clearIdleChannelsLocked(key: String) {
            val q = idleChannels.remove(key) ?: return
            while (q.isNotEmpty()) {
                val item = q.removeFirst()
                runCatching { item.channel.disconnect() }
            }
        }

        internal fun evictSessionIfMatches(
            key: String,
            failedSession: Session?,
            lane: SftpSessionLane = SftpSessionLane.CONTROL
        ) {
            val targetMap = sessionMapFor(lane)
            var toClose: Session? = null
            synchronized(poolLock) {
                val cur = targetMap[key]
                if (cur != null && (failedSession == null || cur === failedSession || !cur.isConnected)) {
                    toClose = targetMap.remove(key)
                    clearIdleChannelsLocked(key)
                }
            }
            toClose?.let { runCatching { it.disconnect() } }
        }

        private fun borrowChannel(
            peer: LanPeer,
            credentials: PeerCredentials?,
            bulkRequests: Int,
            requireAuthCheck: Boolean = true,
            lane: SftpSessionLane = SftpSessionLane.CONTROL
        ): Triple<String, Session, ChannelSftp> {
            val key = poolKeyFor(peer, credentials, lane)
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
            val session = acquireOrConnectSession(peer, credentials, requireAuthCheck, lane)
            val channel = (session.openChannel("sftp") as ChannelSftp).apply {
                runCatching { setBulkRequests(bulkRequests) }
                connect(8_000)
            }
            return Triple(key, session, channel)
        }

        private fun recycleChannel(
            key: String,
            session: Session,
            channel: ChannelSftp,
            lane: SftpSessionLane
        ) {
            if (!session.isConnected || !channel.isConnected || channel.isClosed) {
                runCatching { channel.disconnect() }
                return
            }
            val now = System.currentTimeMillis()
            val targetMap = sessionMapFor(lane)
            var overflow: ChannelSftp? = null
            synchronized(poolLock) {
                if (targetMap[key] !== session) {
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
            lane: SftpSessionLane = SftpSessionLane.CONTROL,
            block: (ChannelSftp) -> T
        ): T {
            var attempt = 0
            while (true) {
                var key = ""
                var session: Session? = null
                var channel: ChannelSftp? = null
                var reusable = false
                try {
                    val borrowed = borrowChannel(peer, credentials, bulkRequests, requireAuthCheck, lane)
                    key = borrowed.first
                    session = borrowed.second
                    channel = borrowed.third
                    val result = block(channel)
                    reusable = true
                    return result
                } catch (ce: CancellationException) {
                    reusable = false
                    throw ce
                } catch (e: JSchException) {
                    reusable = false
                    val msg = e.message.orEmpty()
                    if (msg.contains("Auth fail", ignoreCase = true) ||
                        msg.contains("Auth cancel", ignoreCase = true) ||
                        msg.contains("USERAUTH fail", ignoreCase = true)
                    ) {
                        if (key.isNotEmpty()) evictSessionIfMatches(key, session, lane)
                        throw BlinkRemoteException.AuthRequired()
                    }
                    if (session?.isConnected == false && key.isNotEmpty()) {
                        evictSessionIfMatches(key, session, lane)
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
                        evictSessionIfMatches(key, session, lane)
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
                            recycleChannel(key, sess, ch, lane)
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
            lane: SftpSessionLane = SftpSessionLane.CONTROL,
            block: (ChannelSftp) -> T
        ): T {
            var attempt = 0
            while (true) {
                val key = poolKeyFor(peer, credentials, lane)
                var session: Session? = null
                var channel: ChannelSftp? = null
                try {
                    session = acquireOrConnectSession(peer, credentials, requireAuthCheck, lane)
                    channel = (session.openChannel("sftp") as ChannelSftp).apply {
                        runCatching { setBulkRequests(bulkRequests) }
                        connect(8_000)
                    }
                    return block(channel)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: JSchException) {
                    val msg = e.message.orEmpty()
                    if (msg.contains("Auth fail", ignoreCase = true) ||
                        msg.contains("Auth cancel", ignoreCase = true) ||
                        msg.contains("USERAUTH fail", ignoreCase = true)
                    ) {
                        evictSessionIfMatches(key, session, lane)
                        throw BlinkRemoteException.AuthRequired()
                    }
                    if (session?.isConnected == false) {
                        evictSessionIfMatches(key, session, lane)
                    }
                    if (attempt == 0) {
                        attempt++
                        continue
                    }
                    throw IOException("SFTP 连接失败：${e.message ?: "无法连接到主机"}", e)
                } catch (e: Exception) {
                    if (e is BlinkRemoteException) throw e
                    if (session?.isConnected == false) {
                        evictSessionIfMatches(key, session, lane)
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

        /**
         * Zero-channel-handshake slice reader:
         * - For `CONTROL` / `THUMB_BULK`, borrows a warm `ChannelSftp` from `idleChannels`, reads
         *   exact `[offset, offset + maxBytes)`, cleanly drains/closes the SFTP file handle via `.use`,
         *   and recycles the channel back to `idleChannels` (eliminating 6-RTT channel setup per slice!).
         * - For `STREAMING` (ExoPlayer tail `moov` fetch), uses `withPooledChannel` on `STREAMING` too
         *   so ExoPlayer's `head` + `tail` probes share one warm `STREAMING` channel!
         */
        internal fun readRangeBytesBlocking(
            peer: LanPeer,
            remotePath: String,
            offset: Long,
            maxBytes: Int,
            credentials: PeerCredentials?,
            lane: SftpSessionLane = SftpSessionLane.CONTROL,
            requireAuthCheck: Boolean = false
        ): ByteArray? {
            if (offset < 0L || maxBytes <= 0) return ByteArray(0)
            val bulk = when {
                maxBytes <= 64 * 1024 -> PROBE_BULK_REQUESTS
                maxBytes <= 256 * 1024 -> BLOCK_256K_BULK_REQUESTS
                else -> 16
            }
            return try {
                val target = normalizeSftpPath(remotePath)
                withPooledChannel(
                    peer = peer,
                    credentials = credentials,
                    bulkRequests = bulk,
                    requireAuthCheck = requireAuthCheck,
                    lane = lane
                ) { sftp ->
                    sftp.get(target, null, offset).use { input ->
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

        fun normalizeSftpPath(path: String): String {
            val cleaned = path.trim().replace(MULTI_SLASH_REGEX, "/")
            if (cleaned.isEmpty() || cleaned == "/") return "/"
            val withLeading = if (cleaned.startsWith("/")) cleaned else "/$cleaned"
            return withLeading.trimEnd('/')
        }

        private val MULTI_SLASH_REGEX = Regex("/+")
    }
}
