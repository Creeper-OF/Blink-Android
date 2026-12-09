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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.EnumSet
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Native SMB2 / SMB3 client powered by SMBJ.
 * Expects `peer.basePath` to hold the SMB share name (e.g. "Movies" or "Public").
 */
class BlinkSmbClient {

    suspend fun listDirectory(
        peer: LanPeer,
        remotePath: String,
        credentials: PeerCredentials?
    ): List<WebDavEntry> = withContext(Dispatchers.IO) {
        withDiskShare(peer, credentials) { share ->
            val smbRel = toSmbPath(remotePath)
            val entries = share.list(smbRel)
            val parentNorm = BlinkSftpClient.normalizeSftpPath(remotePath)
            entries.asSequence()
                .filter { it.fileName != "." && it.fileName != ".." }
                .map { info ->
                    val isDir = (info.fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value) != 0L
                    val childPath = if (parentNorm == "/") "/${info.fileName}" else "$parentNorm/${info.fileName}"
                    WebDavEntry(
                        name = info.fileName,
                        remotePath = childPath,
                        isDirectory = isDir,
                        sizeBytes = if (isDir) 0L else info.endOfFile.coerceAtLeast(0L),
                        lastModified = runCatching { info.lastWriteTime.toEpochMillis() }.getOrDefault(0L)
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
        val parentNorm = BlinkSftpClient.normalizeSftpPath(parentRemotePath)
        val childRemote = if (parentNorm == "/") "/$clean" else "$parentNorm/$clean"
        withDiskShare(peer, credentials) { share ->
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
        withDiskShare(peer, credentials) { share ->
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
        withDiskShare(peer, credentials) { share ->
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
        withDiskShare(peer, credentials) { share ->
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
        withDiskShare(peer, credentials) { share ->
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
                    rf.inputStream.use { input ->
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

        withDiskShare(peer, credentials) { share ->
            val remoteFile = share.openFile(
                smbPath,
                EnumSet.of(AccessMask.GENERIC_WRITE),
                EnumSet.of(FileAttributes.FILE_ATTRIBUTE_NORMAL),
                SMB2ShareAccess.ALL,
                SMB2CreateDisposition.FILE_OVERWRITE_IF,
                null
            )
            remoteFile.use { rf ->
                rf.outputStream.use { output ->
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
        }
    }

    suspend fun readHeadBytes(
        peer: LanPeer,
        remotePath: String,
        maxBytes: Int,
        credentials: PeerCredentials?
    ): ByteArray? = withContext(Dispatchers.IO) {
        runCatching {
            val smbPath = toSmbPath(remotePath)
            withDiskShare(peer, credentials) { share ->
                val remoteFile = share.openFile(
                    smbPath,
                    EnumSet.of(AccessMask.GENERIC_READ),
                    null,
                    SMB2ShareAccess.ALL,
                    SMB2CreateDisposition.FILE_OPEN,
                    null
                )
                remoteFile.use { rf ->
                    rf.inputStream.use { input ->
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
            }
        }.getOrNull()
    }

    private class PooledSmbShare(
        val client: SMBClient,
        val connection: Connection,
        val session: Session,
        val share: DiskShare
    ) {
        fun isAlive(): Boolean = connection.isConnected && share.isConnected
        fun closeQuietly() {
            runCatching { share.close() }
            runCatching { session.close() }
            runCatching { connection.close() }
            runCatching { client.close() }
        }
    }

    private fun <T> withDiskShare(
        peer: LanPeer,
        credentials: PeerCredentials?,
        block: (DiskShare) -> T
    ): T {
        val shareName = peer.basePath.trim().trim('/', '\\')
        if (shareName.isEmpty()) {
            throw IOException("请在添加 SMB 存储时填写共享名（例如 Public 或 Movies）")
        }
        val poolKey = "${peer.ip}:${peer.port}|$shareName|${credentials?.username.orEmpty()}|${credentials?.password.orEmpty().hashCode()}"

        fun acquireShare(): DiskShare {
            val existing = sharePool[poolKey]
            if (existing != null && existing.isAlive()) return existing.share
            existing?.closeQuietly()

            val config = SmbConfig.builder()
                .withSocketFactory(LanNetworkUtils.lanAwareSocketFactory)
                .withTimeout(10, TimeUnit.SECONDS)
                .withSoTimeout(15, TimeUnit.SECONDS)
                .build()
            val auth = if (credentials == null || credentials.username.isBlank()) {
                AuthenticationContext.guest()
            } else {
                val rawUser = credentials.username
                val domain = if (rawUser.contains('\\')) rawUser.substringBefore('\\') else ""
                val user = if (rawUser.contains('\\')) rawUser.substringAfter('\\') else rawUser
                AuthenticationContext(user, credentials.password.toCharArray(), domain)
            }
            val client = SMBClient(config)
            try {
                val conn = client.connect(peer.ip, peer.port)
                val session = conn.authenticate(auth)
                val share = session.connectShare(shareName) as? DiskShare
                    ?: throw IOException("SMB 共享「$shareName」不是有效的文件共享")
                sharePool[poolKey] = PooledSmbShare(client, conn, session, share)
                return share
            } catch (e: Throwable) {
                runCatching { client.close() }
                throw e
            }
        }

        var attempt = 0
        while (true) {
            try {
                val share = synchronized(sharePool) { acquireShare() }
                return block(share)
            } catch (e: SMBApiException) {
                if (e.status == NtStatus.STATUS_LOGON_FAILURE || e.status == NtStatus.STATUS_ACCESS_DENIED) {
                    evictShare(poolKey)
                    throw BlinkRemoteException.AuthRequired()
                }
                throw IOException("SMB 错误：${e.message ?: e.status}", e)
            } catch (e: Exception) {
                evictShare(poolKey)
                if (attempt == 0 && e !is BlinkRemoteException) {
                    attempt++
                    continue
                }
                throw e
            }
        }
    }

    companion object {
        private val sharePool = ConcurrentHashMap<String, PooledSmbShare>()

        private fun evictShare(key: String) {
            sharePool.remove(key)?.closeQuietly()
        }
        fun toSmbPath(remotePath: String): String {
            val cleaned = BlinkSftpClient.normalizeSftpPath(remotePath).trim('/')
            return cleaned.replace('/', '\\')
        }
    }
}
