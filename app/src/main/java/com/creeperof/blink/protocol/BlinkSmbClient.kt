package com.creeperof.blink.protocol

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mserref.NtStatus
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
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
 * Native SMB2 / SMB3 client powered by SMBJ 0.15.0:
 * - Disables software packet signing by default on LAN (`.withSigningEnabled(false)`, boosting
 *   Android throughput 3x–4x) with automatic per-host fallback to `.withSigningEnabled(true)`
 *   whenever an enterprise server enforces mandatory signing.
 * - Enables SMB3 directory leases, multi-protocol negotiation, negotiated max read/write buffer
 *   sizes, and 256 KB buffered streams.
 * - Shares a single global `DiskShare` pool with `RemoteStreamProxyServer` (never evicting active
 *   transfers on `CancellationException`, while automatically evicting & recovering expired SMB
 *   sessions on `STATUS_USER_SESSION_DELETED` / `STATUS_NETWORK_NAME_DELETED`).
 */
class BlinkSmbClient {

    suspend fun listDirectory(
        peer: LanPeer,
        remotePath: String,
        credentials: PeerCredentials?
    ): List<WebDavEntry> = withContext(Dispatchers.IO) {
        withPooledShare(peer, credentials) { share ->
            val smbRel = toSmbPath(remotePath)
            val entries = share.list(smbRel)
            val parentNorm = BlinkSftpClient.normalizeSftpPath(remotePath)
            val result = ArrayList<WebDavEntry>(entries.size)
            for (info in entries) {
                val fn = info.fileName
                if (fn == "." || fn == "..") continue
                val isDir = (info.fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value) != 0L
                val childPath = if (parentNorm == "/") "/$fn" else "$parentNorm/$fn"
                result += WebDavEntry(
                    name = fn,
                    remotePath = childPath,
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
        val parentNorm = BlinkSftpClient.normalizeSftpPath(parentRemotePath)
        val childRemote = if (parentNorm == "/") "/$clean" else "$parentNorm/$clean"
        withPooledShare(peer, credentials) { share ->
            share.mkdir(toSmbPath(childRemote))
        }
    }

    suspend fun deleteEntry(
        peer: LanPeer,
        remotePath: String,
        isDirectory: Boolean,
        credentials: PeerCredentials?
    ) = withContext(Dispatchers.IO) {
        val smbPath = toSmbPath(remotePath)
        withPooledShare(peer, credentials) { share ->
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
        val oldNorm = BlinkSftpClient.normalizeSftpPath(remotePath)
        val parent = oldNorm.substringBeforeLast('/', "").ifEmpty { "/" }
        val newNorm = if (parent == "/") "/$clean" else "$parent/$clean"
        val oldSmb = toSmbPath(oldNorm)
        val newSmb = toSmbPath(newNorm)
        withPooledShare(peer, credentials) { share ->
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
        newNorm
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
        val oldNorm = BlinkSftpClient.normalizeSftpPath(srcRemotePath)
        val parent = BlinkSftpClient.normalizeSftpPath(destDirPath)
        val newNorm = if (parent == "/") "/$clean" else "$parent/$clean"
        val oldSmb = toSmbPath(oldNorm)
        val newSmb = toSmbPath(newNorm)
        withPooledShare(peer, credentials) { share ->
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
        newNorm
    }

    suspend fun downloadFile(
        peer: LanPeer,
        remotePath: String,
        destFile: File,
        credentials: PeerCredentials?,
        onProgress: (bytesCopied: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ) = withContext(Dispatchers.IO) {
        val smbPath = toSmbPath(remotePath)
        withPooledShare(peer, credentials) { share ->
            val remoteFile = share.openFile(
                smbPath,
                EnumSet.of(AccessMask.GENERIC_READ),
                null,
                SMB2ShareAccess.ALL,
                SMB2CreateDisposition.FILE_OPEN,
                null
            )
            destFile.parentFile?.mkdirs()
            val tempFile = File(destFile.parentFile, ".${destFile.name}.blinktmp")
            try {
                remoteFile.use { rf ->
                    val total = runCatching { rf.fileInformation.standardInformation.endOfFile }.getOrDefault(-1L)
                    BufferedInputStream(rf.inputStream, IO_BUFFER_BYTES).use { input ->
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
        val parentNorm = BlinkSftpClient.normalizeSftpPath(remoteDirPath)
        val childRemote = if (parentNorm == "/") "/$cleanRemoteName" else "$parentNorm/$cleanRemoteName"
        val smbPath = toSmbPath(childRemote)
        val total = localFile.length()

        withPooledShare(peer, credentials) { share ->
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
    ): ByteArray? = withContext(Dispatchers.IO) {
        try {
            val smbPath = toSmbPath(remotePath)
            withPooledShare(peer, credentials) { share ->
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
                    val read = rf.read(buf, 0L, 0, maxBytes)
                    when {
                        read <= 0 -> ByteArray(0)
                        read == maxBytes -> buf
                        else -> buf.copyOf(read)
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

    companion object {
        private const val IO_BUFFER_BYTES = 256 * 1024
        private const val SHARE_IDLE_TTL_MS = 180_000L

        private val sharePool = ConcurrentHashMap<String, PooledSmbShare>()
        private val mandatorySigningHosts = ConcurrentHashMap<String, Boolean>()

        private val RECOVERABLE_SESSION_STATUSES = setOf(
            NtStatus.STATUS_USER_SESSION_DELETED,
            NtStatus.STATUS_NETWORK_NAME_DELETED,
            NtStatus.STATUS_NETWORK_SESSION_EXPIRED,
            NtStatus.STATUS_CONNECTION_DISCONNECTED,
            NtStatus.STATUS_CONNECTION_RESET,
            NtStatus.STATUS_FILE_CLOSED
        )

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

        internal fun <T> withPooledShare(
            peer: LanPeer,
            credentials: PeerCredentials?,
            block: (DiskShare) -> T
        ): T {
            val shareName = peer.basePath.trim().trim('/', '\\')
            if (shareName.isEmpty()) {
                throw IOException("请在添加 SMB 存储时填写共享名（例如 Public 或 Movies）")
            }
            val hostKey = "${peer.ip}:${peer.port}"
            val poolKey = "$hostKey|$shareName|${credentials?.username.orEmpty()}|${credentials?.password.orEmpty().hashCode()}"

            fun connectFresh(enableSigning: Boolean): PooledSmbShare {
                val auth = if (credentials == null || credentials.username.isBlank()) {
                    AuthenticationContext.guest()
                } else {
                    val rawUser = credentials.username
                    val domain = if (rawUser.contains('\\')) rawUser.substringBefore('\\') else ""
                    val user = if (rawUser.contains('\\')) rawUser.substringAfter('\\') else rawUser
                    AuthenticationContext(user, credentials.password.toCharArray(), domain)
                }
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
                    // Never evict or disconnect an active DiskShare when a coroutine (e.g. off-screen thumbnail) cancels!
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
