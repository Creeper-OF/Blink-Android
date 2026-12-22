package com.creeperof.blink.protocol

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mserref.NtStatus
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ImpersonationLevel
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import com.hierynomus.smbj.share.PipeShare
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.EnumSet
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Native SMB2 / SMB3 client powered by SMBJ 0.15.0 (`v0.9.7` Zero-Path Auto-Share + Resume Edition):
 * - Supports zero-path host browsing: when `peer.basePath` is blank, opening `"/"` automatically
 *   enumerates all disk shares on the server via `IPC$` + DCE/RPC `\pipe\srvsvc` `NetrShareEnum`
 *   (Level 1), and entering `/Movies/4K` transparently routes to share `Movies` subpath `/4K`!
 * - Byte-offset download resumption via explicit `rf.read(buf, fileOffset, 0, chunk)` + `.blinktmp`.
 * - Exact range slicing (`readRangeBytes`) for hot-block video caching and online remote `.zip` browsing.
 */
class BlinkSmbClient {

    suspend fun listServerShares(
        peer: LanPeer,
        credentials: PeerCredentials?
    ): List<String> = withContext(Dispatchers.IO) {
        enumerateSharesBlocking(peer, credentials)
    }

    suspend fun listDirectory(
        peer: LanPeer,
        remotePath: String,
        credentials: PeerCredentials?
    ): List<WebDavEntry> = withContext(Dispatchers.IO) {
        val norm = BlinkSftpClient.normalizeSftpPath(remotePath)
        if (peer.basePath.isBlank() && norm == "/") {
            val shares = enumerateSharesBlocking(peer, credentials)
            return@withContext shares.map { shareName ->
                WebDavEntry(
                    name = shareName,
                    remotePath = "/$shareName",
                    isDirectory = true,
                    sizeBytes = 0L,
                    lastModified = 0L
                )
            }
        }

        val (effectivePeer, subPath, virtualPrefix) = resolveEffectiveShare(peer, norm)
        withPooledShare(effectivePeer, credentials) { share ->
            val smbRel = toSmbPath(subPath)
            val entries = share.list(smbRel)
            val result = ArrayList<WebDavEntry>(entries.size)
            for (info in entries) {
                val fn = info.fileName
                if (fn == "." || fn == "..") continue
                val isDir = (info.fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value) != 0L
                val relChild = if (subPath == "/") "/$fn" else "$subPath/$fn"
                val fullRemotePath = if (virtualPrefix.isEmpty()) relChild else "$virtualPrefix$relChild"
                result += WebDavEntry(
                    name = fn,
                    remotePath = fullRemotePath,
                    isDirectory = isDir,
                    sizeBytes = if (isDir) 0L else info.endOfFile.coerceAtLeast(0L),
                    lastModified = runCatching { info.lastWriteTime.toEpochMillis() }.getOrDefault(0L)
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
        val (effectivePeer, subParent, _) = resolveEffectiveShare(peer, parentRemotePath)
        val childSub = if (subParent == "/") "/$clean" else "$subParent/$clean"
        withPooledShare(effectivePeer, credentials) { share ->
            share.mkdir(toSmbPath(childSub))
        }
    }

    suspend fun deleteEntry(
        peer: LanPeer,
        remotePath: String,
        isDirectory: Boolean,
        credentials: PeerCredentials?
    ) = withContext(Dispatchers.IO) {
        val (effectivePeer, subPath, _) = resolveEffectiveShare(peer, remotePath)
        require(subPath != "/") { "不能直接删除 SMB 根共享目录" }
        val smbPath = toSmbPath(subPath)
        withPooledShare(effectivePeer, credentials) { share ->
            if (isDirectory) {
                share.rmdir(smbPath, true)
            } else {
                share.rm(smbPath)
            }
        }
    }

    suspend fun renameEntry(
        peer: LanPeer,
        remotePath: String,
        newName: String,
        isDirectory: Boolean,
        credentials: PeerCredentials?
    ): String = withContext(Dispatchers.IO) {
        val clean = newName.trim().replace('/', '_').replace('\\', '_')
        require(clean.isNotEmpty() && clean != "." && clean != "..") { "名称不合法" }
        val (effectivePeer, subOld, virtualPrefix) = resolveEffectiveShare(peer, remotePath)
        require(subOld != "/") { "不能重命名 SMB 根共享名" }
        val parentSub = subOld.substringBeforeLast('/', "").ifEmpty { "/" }
        val subNew = if (parentSub == "/") "/$clean" else "$parentSub/$clean"
        val oldSmb = toSmbPath(subOld)
        val newSmb = toSmbPath(subNew)
        withPooledShare(effectivePeer, credentials) { share ->
            val entry = if (isDirectory) {
                share.openDirectory(
                    oldSmb,
                    EnumSet.of(AccessMask.DELETE, AccessMask.GENERIC_READ),
                    null,
                    SMB2ShareAccess.ALL,
                    SMB2CreateDisposition.FILE_OPEN,
                    null
                )
            } else {
                share.openFile(
                    oldSmb,
                    EnumSet.of(AccessMask.DELETE, AccessMask.GENERIC_READ),
                    null,
                    SMB2ShareAccess.ALL,
                    SMB2CreateDisposition.FILE_OPEN,
                    null
                )
            }
            entry.use { it.rename(newSmb, false) }
        }
        if (virtualPrefix.isEmpty()) subNew else "$virtualPrefix$subNew"
    }

    suspend fun moveEntry(
        peer: LanPeer,
        srcRemotePath: String,
        destDirPath: String,
        destName: String,
        isDirectory: Boolean,
        overwrite: Boolean = false,
        credentials: PeerCredentials?
    ): String = withContext(Dispatchers.IO) {
        val clean = destName.trim().replace('/', '_').replace('\\', '_')
        require(clean.isNotEmpty() && clean != "." && clean != "..") { "名称不合法" }
        val (srcEffPeer, srcSub, _) = resolveEffectiveShare(peer, srcRemotePath)
        val (dstEffPeer, dstSubParent, dstPrefix) = resolveEffectiveShare(peer, destDirPath)
        if (!srcEffPeer.basePath.equals(dstEffPeer.basePath, ignoreCase = true)) {
            throw IOException("跨不同 SMB 共享目录移动请使用复制后删除")
        }
        val dstSub = if (dstSubParent == "/") "/$clean" else "$dstSubParent/$clean"
        val oldSmb = toSmbPath(srcSub)
        val newSmb = toSmbPath(dstSub)
        withPooledShare(srcEffPeer, credentials) { share ->
            val entry = if (isDirectory) {
                share.openDirectory(
                    oldSmb,
                    EnumSet.of(AccessMask.DELETE, AccessMask.GENERIC_READ),
                    null,
                    SMB2ShareAccess.ALL,
                    SMB2CreateDisposition.FILE_OPEN,
                    null
                )
            } else {
                share.openFile(
                    oldSmb,
                    EnumSet.of(AccessMask.DELETE, AccessMask.GENERIC_READ),
                    null,
                    SMB2ShareAccess.ALL,
                    SMB2CreateDisposition.FILE_OPEN,
                    null
                )
            }
            entry.use { it.rename(newSmb, overwrite) }
        }
        if (dstPrefix.isEmpty()) dstSub else "$dstPrefix$dstSub"
    }

    suspend fun downloadFile(
        peer: LanPeer,
        remotePath: String,
        destFile: File,
        credentials: PeerCredentials?,
        onProgress: (bytesCopied: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ) = withContext(Dispatchers.IO) {
        val (effectivePeer, subPath, _) = resolveEffectiveShare(peer, remotePath)
        val smbPath = toSmbPath(subPath)
        destFile.parentFile?.mkdirs()
        val resumeFiles = DownloadResumeTracker.filesFor(destFile)
        var knownTotal = -1L

        withPooledShare(effectivePeer, credentials) { share ->
            val remoteFile = share.openFile(
                smbPath,
                EnumSet.of(AccessMask.GENERIC_READ),
                null,
                SMB2ShareAccess.ALL,
                SMB2CreateDisposition.FILE_OPEN,
                null
            )
            try {
                remoteFile.use { rf ->
                    val info = runCatching { rf.fileInformation }.getOrNull()
                    knownTotal = info?.standardInformation?.endOfFile?.takeIf { it > 0L } ?: -1L
                    val mtimeMs = runCatching { info?.basicInformation?.lastWriteTime?.toEpochMillis() ?: 0L }.getOrDefault(0L)
                    val resumeOffset = DownloadResumeTracker.prepareResumeOffset(
                        files = resumeFiles,
                        remoteTotalBytes = knownTotal,
                        remoteMtimeMs = mtimeMs
                    )
                    BufferedOutputStream(FileOutputStream(resumeFiles.tempFile, resumeOffset > 0L), IO_BUFFER_BYTES).use { output ->
                        val buf = ByteArray(IO_BUFFER_BYTES)
                        var offset = resumeOffset
                        if (offset > 0L) onProgress(offset, knownTotal)
                        while (true) {
                            val read = rf.read(buf, offset, 0, buf.size)
                            if (read <= 0) break
                            output.write(buf, 0, read)
                            offset += read
                            onProgress(offset, knownTotal)
                        }
                        output.flush()
                    }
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
        val (effectivePeer, subDir, _) = resolveEffectiveShare(peer, remoteDirPath)
        val childSub = if (subDir == "/") "/$cleanRemoteName" else "$subDir/$cleanRemoteName"
        val smbPath = toSmbPath(childSub)
        val total = localFile.length()

        withPooledShare(effectivePeer, credentials) { share ->
            val remoteFile = share.openFile(
                smbPath,
                EnumSet.of(AccessMask.GENERIC_WRITE),
                EnumSet.of(FileAttributes.FILE_ATTRIBUTE_NORMAL),
                SMB2ShareAccess.ALL,
                SMB2CreateDisposition.FILE_OVERWRITE_IF,
                null
            )
            remoteFile.use { rf ->
                BufferedOutputStream(rf.outputStream, IO_BUFFER_BYTES).use { output ->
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
    }

    suspend fun readHeadBytes(
        peer: LanPeer,
        remotePath: String,
        maxBytes: Int,
        credentials: PeerCredentials?
    ): ByteArray? = readRangeBytes(peer, remotePath, 0L, maxBytes, credentials)

    suspend fun readRangeBytes(
        peer: LanPeer,
        remotePath: String,
        offset: Long,
        maxBytes: Int,
        credentials: PeerCredentials?
    ): ByteArray? = withContext(Dispatchers.IO) {
        if (offset < 0L || maxBytes <= 0) return@withContext ByteArray(0)
        try {
            val (effectivePeer, subPath, _) = resolveEffectiveShare(peer, remotePath)
            val smbPath = toSmbPath(subPath)
            withPooledShare(effectivePeer, credentials) { share ->
                val remoteFile = share.openFile(
                    smbPath,
                    EnumSet.of(AccessMask.GENERIC_READ),
                    null,
                    SMB2ShareAccess.ALL,
                    SMB2CreateDisposition.FILE_OPEN,
                    null
                )
                remoteFile.use { rf ->
                    val buf = ByteArray(maxBytes)
                    var got = 0
                    while (got < maxBytes) {
                        val read = rf.read(buf, offset + got.toLong(), got, maxBytes - got)
                        if (read <= 0) break
                        got += read
                    }
                    when {
                        got <= 0 -> ByteArray(0)
                        got == maxBytes -> buf
                        else -> buf.copyOf(got)
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
    }

    private class PooledSmbShare(
        val client: SMBClient,
        val connection: Connection,
        val session: Session,
        val share: DiskShare,
        @Volatile var lastUsedMs: Long = System.currentTimeMillis()
    ) {
        fun isAlive(now: Long = System.currentTimeMillis()): Boolean =
            (now - lastUsedMs) <= SHARE_IDLE_TTL_MS && connection.isConnected && share.isConnected

        fun touch() {
            lastUsedMs = System.currentTimeMillis()
        }

        fun closeQuietly() {
            runCatching { share.close() }
            runCatching { session.close() }
            runCatching { connection.close() }
            runCatching { client.close() }
        }
    }

    private data class CachedShareList(
        val shares: List<String>,
        val fetchedAtMs: Long
    )

    companion object {
        private const val IO_BUFFER_BYTES = 256 * 1024
        private const val SHARE_IDLE_TTL_MS = 180_000L
        private const val SHARE_LIST_CACHE_TTL_MS = 30_000L

        private val sharePool = ConcurrentHashMap<String, PooledSmbShare>()
        private val mandatorySigningHosts = ConcurrentHashMap<String, Boolean>()
        private val discoveredSharesCache = ConcurrentHashMap<String, CachedShareList>()

        private val RECOVERABLE_SESSION_STATUSES = setOf(
            NtStatus.STATUS_USER_SESSION_DELETED,
            NtStatus.STATUS_NETWORK_NAME_DELETED,
            NtStatus.STATUS_NETWORK_SESSION_EXPIRED,
            NtStatus.STATUS_CONNECTION_DISCONNECTED,
            NtStatus.STATUS_CONNECTION_RESET,
            NtStatus.STATUS_FILE_CLOSED
        )

        /**
         * Resolves virtual share routing when `peer.basePath` is blank:
         * - If `peer.basePath` is `"Movies"`, returns `(peer, "/Anime/1.mp4", "")`.
         * - If `peer.basePath` is `""` and `remotePath` is `"/Movies/Anime/1.mp4"`, returns
         *   `(peer.copy(basePath = "Movies"), "/Anime/1.mp4", "/Movies")`!
         */
        internal fun resolveEffectiveShare(
            peer: LanPeer,
            remotePath: String
        ): Triple<LanPeer, String, String> {
            val norm = BlinkSftpClient.normalizeSftpPath(remotePath)
            val explicitShare = peer.basePath.trim().trim('/', '\\')
            if (explicitShare.isNotEmpty()) {
                return Triple(peer, norm, "")
            }
            val stripped = norm.trimStart('/')
            if (stripped.isEmpty()) {
                throw IOException("请先选择一个 SMB 共享文件夹")
            }
            val slash = stripped.indexOf('/')
            val shareName = if (slash < 0) stripped else stripped.substring(0, slash)
            val subPath = if (slash < 0) "/" else "/${stripped.substring(slash + 1)}"
            return Triple(peer.copy(basePath = shareName), BlinkSftpClient.normalizeSftpPath(subPath), "/$shareName")
        }

        private fun buildAuthContext(credentials: PeerCredentials?): AuthenticationContext {
            return if (credentials == null || credentials.username.isBlank()) {
                AuthenticationContext.guest()
            } else {
                val rawUser = credentials.username
                val domain = if (rawUser.contains('\\')) rawUser.substringBefore('\\') else ""
                val user = if (rawUser.contains('\\')) rawUser.substringAfter('\\') else rawUser
                AuthenticationContext(user, credentials.password.toCharArray(), domain)
            }
        }

        internal fun enumerateSharesBlocking(peer: LanPeer, credentials: PeerCredentials?): List<String> {
            val hostKey = "${peer.ip}:${peer.port}"
            val cacheKey = "$hostKey|${credentials?.username.orEmpty()}|${credentials?.password.orEmpty().hashCode()}"
            val now = System.currentTimeMillis()
            discoveredSharesCache[cacheKey]?.let { cached ->
                if (now - cached.fetchedAtMs <= SHARE_LIST_CACHE_TTL_MS && cached.shares.isNotEmpty()) {
                    return cached.shares
                }
            }

            fun runRpcOnce(enableSigning: Boolean): List<String> {
                val client = SMBClient(buildSmbConfig(enableSigning))
                try {
                    client.connect(peer.ip, peer.port).use { conn ->
                        conn.authenticate(buildAuthContext(credentials)).use { session ->
                            val ipc = session.connectShare("IPC$") as? PipeShare
                                ?: throw IOException("无法连接 SMB IPC$ 管道以枚举共享目录")
                            ipc.use { pipeShare ->
                                val pipe = pipeShare.open(
                                    "srvsvc",
                                    SMB2ImpersonationLevel.Impersonation,
                                    EnumSet.of(AccessMask.GENERIC_READ, AccessMask.GENERIC_WRITE),
                                    null,
                                    SMB2ShareAccess.ALL,
                                    SMB2CreateDisposition.FILE_OPEN,
                                    null
                                )
                                pipe.use { srvsvc ->
                                    val bindAck = srvsvc.transact(SmbNfsShareDiscovery.buildSrvsvcBindPdu(callId = 1))
                                    if (!SmbNfsShareDiscovery.isValidBindAck(bindAck)) {
                                        throw IOException("SMB srvsvc RPC 绑定失败")
                                    }
                                    val req = SmbNfsShareDiscovery.buildNetrShareEnumRequestPdu(peer.ip, callId = 2)
                                    val firstResp = srvsvc.transact(req)
                                    val stub = SmbNfsShareDiscovery.extractReassembledRpcStub(
                                        firstChunk = firstResp,
                                        firstLen = firstResp.size,
                                        readMore = {
                                            val extra = ByteArray(4280)
                                            val r = runCatching { srvsvc.read(extra) }.getOrDefault(-1)
                                            if (r > 0) extra.copyOf(r) else null
                                        }
                                    )
                                    return SmbNfsShareDiscovery.parseNetrShareEnumStub(stub)
                                }
                            }
                        }
                    }
                } finally {
                    runCatching { client.close() }
                }
            }

            val mustSign = mandatorySigningHosts.containsKey(hostKey)
            val shares = try {
                runRpcOnce(enableSigning = mustSign)
            } catch (e: SMBApiException) {
                if (e.status == NtStatus.STATUS_LOGON_FAILURE) {
                    throw BlinkRemoteException.AuthRequired()
                }
                if (!mustSign) {
                    mandatorySigningHosts[hostKey] = true
                    try {
                        runRpcOnce(enableSigning = true)
                    } catch (e2: SMBApiException) {
                        if (e2.status == NtStatus.STATUS_LOGON_FAILURE || e2.status == NtStatus.STATUS_ACCESS_DENIED) {
                            throw BlinkRemoteException.AuthRequired()
                        }
                        throw IOException("SMB 共享枚举失败：${e2.message ?: e2.status}", e2)
                    }
                } else if (e.status == NtStatus.STATUS_ACCESS_DENIED) {
                    throw BlinkRemoteException.AuthRequired()
                } else {
                    throw IOException("SMB 共享枚举失败：${e.message ?: e.status}", e)
                }
            }

            if (shares.isNotEmpty()) {
                discoveredSharesCache[cacheKey] = CachedShareList(shares, System.currentTimeMillis())
            }
            return shares
        }

        private fun evictShare(key: String, expected: DiskShare? = null) {
            synchronized(sharePool) {
                val cur = sharePool[key] ?: return
                if (expected == null || cur.share === expected) {
                    sharePool.remove(key)?.closeQuietly()
                }
            }
        }

        private fun buildSmbConfig(enableSigning: Boolean): SmbConfig {
            return SmbConfig.builder()
                .withSocketFactory(LanNetworkUtils.lanAwareSocketFactory)
                .withMultiProtocolNegotiate(true)
                .withSigningEnabled(enableSigning)
                .withDirectoryLeasingEnabled(true)
                .withNegotiatedBufferSize()
                .withTimeout(12, TimeUnit.SECONDS)
                .withSoTimeout(20, TimeUnit.SECONDS)
                .build()
        }

        internal fun prewarmShare(peer: LanPeer, credentials: PeerCredentials?) {
            if (peer.basePath.isBlank()) return
            runCatching {
                withPooledShare(peer, credentials) { /* touch warm share */ }
            }
        }

        internal fun <T> withPooledShareForPath(
            peer: LanPeer,
            remotePath: String,
            credentials: PeerCredentials?,
            block: (DiskShare, String) -> T
        ): T {
            val (effectivePeer, subPath, _) = resolveEffectiveShare(peer, remotePath)
            return withPooledShare(effectivePeer, credentials) { ds ->
                block(ds, toSmbPath(subPath))
            }
        }

        internal fun <T> withPooledShare(
            peer: LanPeer,
            credentials: PeerCredentials?,
            block: (DiskShare) -> T
        ): T {
            val shareName = peer.basePath.trim().trim('/', '\\')
            if (shareName.isEmpty()) {
                throw IOException("请先进入具体的 SMB 共享文件夹")
            }
            val hostKey = "${peer.ip}:${peer.port}"
            val poolKey = "$hostKey|$shareName|${credentials?.username.orEmpty()}|${credentials?.password.orEmpty().hashCode()}"

            fun connectFresh(enableSigning: Boolean): PooledSmbShare {
                val auth = buildAuthContext(credentials)
                val client = SMBClient(buildSmbConfig(enableSigning))
                try {
                    val conn = client.connect(peer.ip, peer.port)
                    val session = conn.authenticate(auth)
                    val share = session.connectShare(shareName) as? DiskShare
                        ?: throw IOException("SMB 共享「$shareName」不是有效的文件共享")
                    return PooledSmbShare(client, conn, session, share)
                } catch (e: Throwable) {
                    runCatching { client.close() }
                    throw e
                }
            }

            fun acquireShare(): DiskShare {
                val now = System.currentTimeMillis()
                val existing = sharePool[poolKey]
                if (existing != null && existing.isAlive(now)) {
                    existing.touch()
                    return existing.share
                }
                existing?.closeQuietly()

                val mustSign = mandatorySigningHosts.containsKey(hostKey)
                val pooled = try {
                    connectFresh(enableSigning = mustSign)
                } catch (e: SMBApiException) {
                    if (!mustSign && e.status != NtStatus.STATUS_LOGON_FAILURE) {
                        mandatorySigningHosts[hostKey] = true
                        connectFresh(enableSigning = true)
                    } else {
                        throw e
                    }
                }
                sharePool[poolKey] = pooled
                return pooled.share
            }

            var attempt = 0
            while (true) {
                var borrowedShare: DiskShare? = null
                try {
                    val share = synchronized(sharePool) { acquireShare() }
                    borrowedShare = share
                    val res = block(share)
                    sharePool[poolKey]?.touch()
                    return res
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: SMBApiException) {
                    if (e.status == NtStatus.STATUS_LOGON_FAILURE) {
                        evictShare(poolKey, borrowedShare)
                        throw BlinkRemoteException.AuthRequired()
                    }
                    if (e.status == NtStatus.STATUS_ACCESS_DENIED) {
                        if (!mandatorySigningHosts.containsKey(hostKey) && attempt == 0) {
                            mandatorySigningHosts[hostKey] = true
                            evictShare(poolKey, borrowedShare)
                            attempt++
                            continue
                        }
                        throw BlinkRemoteException.AuthRequired()
                    }
                    if (e.status in RECOVERABLE_SESSION_STATUSES || borrowedShare?.isConnected == false) {
                        evictShare(poolKey, borrowedShare)
                        if (attempt == 0) {
                            attempt++
                            continue
                        }
                    }
                    throw IOException("SMB 错误：${e.message ?: e.status}", e)
                } catch (e: Exception) {
                    if (e is BlinkRemoteException) throw e
                    evictShare(poolKey, borrowedShare)
                    if (attempt == 0) {
                        attempt++
                        continue
                    }
                    throw e
                }
            }
        }

        fun toSmbPath(remotePath: String): String {
            val cleaned = BlinkSftpClient.normalizeSftpPath(remotePath).trim('/')
            return cleaned.replace('/', '\\')
        }
    }
}
