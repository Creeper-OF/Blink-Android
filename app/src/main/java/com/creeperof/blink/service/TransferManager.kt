package com.creeperof.blink.service

import android.content.Context
import android.content.Intent
import android.os.Build
import com.creeperof.blink.data.ConflictPolicy
import com.creeperof.blink.data.TransferDirection
import com.creeperof.blink.data.TransferStatus
import com.creeperof.blink.data.TransferTask
import com.creeperof.blink.protocol.BlinkNfsClient
import com.creeperof.blink.protocol.BlinkSftpClient
import com.creeperof.blink.protocol.BlinkSmbClient
import com.creeperof.blink.protocol.BlinkWebDavClient
import com.creeperof.blink.protocol.LanPeer
import com.creeperof.blink.protocol.PeerCredentials
import com.creeperof.blink.protocol.RemoteProtocol
import com.creeperof.blink.protocol.WebDavEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

object TransferManager {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val webDavClient = BlinkWebDavClient()
    private val sftpClient = BlinkSftpClient()
    private val smbClient = BlinkSmbClient()
    private val nfsClient = BlinkNfsClient()

    private val runningJobs = ConcurrentHashMap<String, Job>()
    private val retryHandlers = ConcurrentHashMap<String, () -> Unit>()

    private val _tasks = MutableStateFlow<List<TransferTask>>(emptyList())
    val tasks: StateFlow<List<TransferTask>> = _tasks.asStateFlow()

    fun cancelTask(taskId: String, context: Context? = null) {
        runningJobs.remove(taskId)?.cancel()
        updateTask(taskId) {
            if (it.status == TransferStatus.RUNNING) {
                it.copy(status = TransferStatus.CANCELLED, errorMessage = "已取消")
            } else it
        }
        if (context != null) stopForegroundIfIdle(context)
    }

    fun retryTask(taskId: String) {
        val action = retryHandlers.remove(taskId) ?: return
        _tasks.update { list -> list.filterNot { it.id == taskId } }
        action()
    }

    fun enqueueDownload(
        context: Context,
        peer: LanPeer,
        remotePath: String,
        fileName: String,
        destFile: File,
        credentials: PeerCredentials?,
        conflictPolicy: ConflictPolicy = ConflictPolicy.AUTO_RENAME,
        onFinished: (Result<File>) -> Unit = {}
    ) {
        val taskId = UUID.randomUUID().toString()
        retryHandlers[taskId] = {
            enqueueDownload(context, peer, remotePath, fileName, destFile, credentials, conflictPolicy, onFinished)
        }
        addTask(TransferTask(id = taskId, fileName = fileName, direction = TransferDirection.DOWNLOAD))
        startForegroundIfNeeded(context)

        val job = scope.launch {
            val result = runCatching {
                val resolvedDest = resolveLocalDest(destFile, conflictPolicy)
                if (resolvedDest == null) {
                    return@runCatching destFile
                }
                val onProgress: (Long, Long) -> Unit = { copied, total ->
                    updateTask(taskId) { it.copy(bytesTransferred = copied, totalBytes = total) }
                }
                downloadSingle(peer, remotePath, resolvedDest, credentials, onProgress)
                resolvedDest
            }
            runningJobs.remove(taskId)
            finishTask(taskId, result, "下载失败")
            stopForegroundIfIdle(context)
            if (result.exceptionOrNull() !is CancellationException) {
                onFinished(result)
            }
        }
        runningJobs[taskId] = job
    }

    fun enqueueDownloadDirectory(
        context: Context,
        peer: LanPeer,
        remoteDirPath: String,
        folderName: String,
        destParentDir: File,
        credentials: PeerCredentials?,
        conflictPolicy: ConflictPolicy = ConflictPolicy.AUTO_RENAME,
        onFinished: (Result<File>) -> Unit = {}
    ) {
        val taskId = UUID.randomUUID().toString()
        retryHandlers[taskId] = {
            enqueueDownloadDirectory(context, peer, remoteDirPath, folderName, destParentDir, credentials, conflictPolicy, onFinished)
        }
        addTask(TransferTask(id = taskId, fileName = "$folderName/", direction = TransferDirection.DOWNLOAD))
        startForegroundIfNeeded(context)

        val job = scope.launch {
            val result = runCatching {
                val targetDir = File(destParentDir, folderName).apply { mkdirs() }
                var copiedTotal = 0L
                suspend fun walk(curRemote: String, curLocal: File) {
                    val entries = listRemoteDir(peer, curRemote, credentials)
                    for (entry in entries) {
                        if (entry.isDirectory) {
                            val subLocal = File(curLocal, entry.name).apply { mkdirs() }
                            walk(entry.remotePath, subLocal)
                        } else {
                            val rawDest = File(curLocal, entry.name)
                            val destFile = resolveLocalDest(rawDest, conflictPolicy) ?: continue
                            val baseCopied = copiedTotal
                            downloadSingle(peer, entry.remotePath, destFile, credentials) { copied, _ ->
                                updateTask(taskId) { it.copy(bytesTransferred = baseCopied + copied) }
                            }
                            copiedTotal += destFile.length()
                            updateTask(taskId) { it.copy(bytesTransferred = copiedTotal) }
                        }
                    }
                }
                walk(remoteDirPath, targetDir)
                targetDir
            }
            runningJobs.remove(taskId)
            finishTask(taskId, result, "目录下载失败")
            stopForegroundIfIdle(context)
            if (result.exceptionOrNull() !is CancellationException) {
                onFinished(result)
            }
        }
        runningJobs[taskId] = job
    }

    fun enqueueUpload(
        context: Context,
        peer: LanPeer,
        remoteDirPath: String,
        localFile: File,
        credentials: PeerCredentials?,
        conflictPolicy: ConflictPolicy = ConflictPolicy.AUTO_RENAME,
        onFinished: (Result<Unit>) -> Unit = {}
    ) {
        val taskId = UUID.randomUUID().toString()
        retryHandlers[taskId] = {
            enqueueUpload(context, peer, remoteDirPath, localFile, credentials, conflictPolicy, onFinished)
        }
        addTask(
            TransferTask(
                id = taskId,
                fileName = localFile.name,
                direction = TransferDirection.UPLOAD,
                totalBytes = localFile.length()
            )
        )
        startForegroundIfNeeded(context)

        val job = scope.launch {
            val result = runCatching {
                val uploadFile = prepareUploadFileForConflict(context, peer, remoteDirPath, localFile, credentials, conflictPolicy)
                    ?: return@runCatching
                try {
                    val onProgress: (Long, Long) -> Unit = { sent, total ->
                        updateTask(taskId) { it.copy(bytesTransferred = sent, totalBytes = total) }
                    }
                    uploadSingle(peer, remoteDirPath, uploadFile, credentials, onProgress)
                } finally {
                    if (uploadFile.absolutePath != localFile.absolutePath) {
                        uploadFile.delete()
                    }
                }
            }
            runningJobs.remove(taskId)
            finishTask(taskId, result, "上传失败")
            stopForegroundIfIdle(context)
            if (result.exceptionOrNull() !is CancellationException) {
                onFinished(result)
            }
        }
        runningJobs[taskId] = job
    }

    fun enqueueUploadDirectory(
        context: Context,
        peer: LanPeer,
        remoteParentDirPath: String,
        localDir: File,
        credentials: PeerCredentials?,
        conflictPolicy: ConflictPolicy = ConflictPolicy.AUTO_RENAME,
        onFinished: (Result<Unit>) -> Unit = {}
    ) {
        val taskId = UUID.randomUUID().toString()
        retryHandlers[taskId] = {
            enqueueUploadDirectory(context, peer, remoteParentDirPath, localDir, credentials, conflictPolicy, onFinished)
        }
        val totalSize = localDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        addTask(
            TransferTask(
                id = taskId,
                fileName = "${localDir.name}/",
                direction = TransferDirection.UPLOAD,
                totalBytes = totalSize
            )
        )
        startForegroundIfNeeded(context)

        val job = scope.launch {
            val result = runCatching {
                var sentTotal = 0L
                suspend fun walk(curLocal: File, curRemoteParent: String) {
                    runCatching { createRemoteDir(peer, curRemoteParent, curLocal.name, credentials) }
                    val targetRemote = BlinkWebDavClient.joinRemotePath(curRemoteParent, curLocal.name)
                    val existingNames = if (conflictPolicy != ConflictPolicy.OVERWRITE) {
                        runCatching { listRemoteDir(peer, targetRemote, credentials).map { it.name }.toSet() }.getOrDefault(emptySet())
                    } else {
                        emptySet()
                    }
                    val children = curLocal.listFiles().orEmpty()
                    for (child in children) {
                        if (child.isDirectory) {
                            walk(child, targetRemote)
                        } else if (child.isFile) {
                            val fileToUpload = resolveUploadAgainstSet(context, child, existingNames, conflictPolicy) ?: continue
                            try {
                                val baseSent = sentTotal
                                uploadSingle(peer, targetRemote, fileToUpload, credentials) { sent, _ ->
                                    updateTask(taskId) { it.copy(bytesTransferred = baseSent + sent) }
                                }
                                sentTotal += child.length()
                                updateTask(taskId) { it.copy(bytesTransferred = sentTotal) }
                            } finally {
                                if (fileToUpload.absolutePath != child.absolutePath) {
                                    fileToUpload.delete()
                                }
                            }
                        }
                    }
                }
                walk(localDir, remoteParentDirPath)
            }
            runningJobs.remove(taskId)
            finishTask(taskId, result, "目录上传失败")
            stopForegroundIfIdle(context)
            if (result.exceptionOrNull() !is CancellationException) {
                onFinished(result)
            }
        }
        runningJobs[taskId] = job
    }

    /**
     * Unified Remote -> Remote copy or move:
     * - Same peer + MOVE: instant server-side rename/MOVE across all 4 protocols.
     * - Same peer WebDAV + COPY: native server-side WebDAV COPY.
     * - Otherwise (same peer SFTP/SMB/NFS COPY, or cross-peer COPY/MOVE): streams via temporary
     *   cache relay (and deletes source after confirmed upload when isMove == true).
     */
    fun enqueueRemoteToRemote(
        context: Context,
        srcPeer: LanPeer,
        srcCreds: PeerCredentials?,
        entries: List<WebDavEntry>,
        destPeer: LanPeer,
        destDirPath: String,
        destCreds: PeerCredentials?,
        isMove: Boolean,
        conflictPolicy: ConflictPolicy = ConflictPolicy.AUTO_RENAME,
        onFinished: (Result<Int>) -> Unit = {}
    ) {
        val taskId = UUID.randomUUID().toString()
        val label = if (entries.size == 1) entries.first().name else "${entries.size} 项"
        addTask(
            TransferTask(
                id = taskId,
                fileName = if (isMove) "移动 $label" else "复制 $label",
                direction = TransferDirection.UPLOAD
            )
        )
        startForegroundIfNeeded(context)

        val job = scope.launch {
            val result = runCatching {
                val existingNames = runCatching {
                    listRemoteDir(destPeer, destDirPath, destCreds).map { it.name }.toMutableSet()
                }.getOrDefault(mutableSetOf())
                var processed = 0
                val samePeer = srcPeer.id == destPeer.id

                for (entry in entries) {
                    val targetName = resolveRemoteName(entry.name, existingNames, conflictPolicy) ?: continue
                    val targetPath = BlinkWebDavClient.joinRemotePath(destDirPath, targetName)
                    if (samePeer && entry.remotePath.trimEnd('/') == targetPath.trimEnd('/')) {
                        if (isMove) continue
                    }

                    // Fast path 1: Same peer MOVE -> server-side moveEntry
                    if (samePeer && isMove) {
                        val overwrite = conflictPolicy == ConflictPolicy.OVERWRITE
                        moveRemoteEntry(destPeer, entry.remotePath, destDirPath, targetName, entry.isDirectory, overwrite, destCreds)
                        existingNames.add(targetName)
                        processed++
                        continue
                    }

                    // Fast path 2: Same peer WebDAV COPY -> server-side COPY
                    if (samePeer && destPeer.protocol == RemoteProtocol.WEBDAV && !isMove) {
                        val overwrite = conflictPolicy == ConflictPolicy.OVERWRITE
                        webDavClient.copyEntry(destPeer, entry.remotePath, destDirPath, targetName, entry.isDirectory, overwrite, destCreds)
                        existingNames.add(targetName)
                        processed++
                        continue
                    }

                    // General path: streaming relay through temp cache directory
                    val relayRoot = File(context.cacheDir, "blink_relay_${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
                    try {
                        if (entry.isDirectory) {
                            relayDirectory(srcPeer, srcCreds, entry.remotePath, targetName, destPeer, destDirPath, destCreds, relayRoot, taskId)
                        } else {
                            val tempFile = File(relayRoot, targetName)
                            downloadSingle(srcPeer, entry.remotePath, tempFile, srcCreds) { copied, total ->
                                updateTask(taskId) { it.copy(bytesTransferred = copied, totalBytes = total) }
                            }
                            uploadSingle(destPeer, destDirPath, tempFile, destCreds) { sent, total ->
                                updateTask(taskId) { it.copy(bytesTransferred = sent, totalBytes = total) }
                            }
                        }
                        if (isMove) {
                            deleteRemoteEntry(srcPeer, entry.remotePath, entry.isDirectory, srcCreds)
                        }
                        existingNames.add(targetName)
                        processed++
                    } finally {
                        relayRoot.deleteRecursively()
                    }
                }
                processed
            }
            runningJobs.remove(taskId)
            finishTask(taskId, result, if (isMove) "远端移动失败" else "远端复制失败")
            stopForegroundIfIdle(context)
            if (result.exceptionOrNull() !is CancellationException) {
                onFinished(result)
            }
        }
        runningJobs[taskId] = job
    }

    private suspend fun relayDirectory(
        srcPeer: LanPeer,
        srcCreds: PeerCredentials?,
        srcDirPath: String,
        destFolderName: String,
        destPeer: LanPeer,
        destParentPath: String,
        destCreds: PeerCredentials?,
        relayRoot: File,
        taskId: String
    ) {
        runCatching { createRemoteDir(destPeer, destParentPath, destFolderName, destCreds) }
        val targetRemoteDir = BlinkWebDavClient.joinRemotePath(destParentPath, destFolderName)
        val children = listRemoteDir(srcPeer, srcDirPath, srcCreds)
        for (child in children) {
            if (child.isDirectory) {
                relayDirectory(srcPeer, srcCreds, child.remotePath, child.name, destPeer, targetRemoteDir, destCreds, relayRoot, taskId)
            } else {
                val tmp = File(relayRoot, child.name)
                try {
                    downloadSingle(srcPeer, child.remotePath, tmp, srcCreds) { copied, total ->
                        updateTask(taskId) { it.copy(bytesTransferred = copied, totalBytes = total) }
                    }
                    uploadSingle(destPeer, targetRemoteDir, tmp, destCreds) { sent, total ->
                        updateTask(taskId) { it.copy(bytesTransferred = sent, totalBytes = total) }
                    }
                } finally {
                    tmp.delete()
                }
            }
        }
    }

    private suspend fun listRemoteDir(peer: LanPeer, remotePath: String, creds: PeerCredentials?): List<WebDavEntry> {
        return when (peer.protocol) {
            RemoteProtocol.WEBDAV -> webDavClient.listDirectory(peer, remotePath, creds)
            RemoteProtocol.SFTP -> sftpClient.listDirectory(peer, remotePath, creds)
            RemoteProtocol.SMB -> smbClient.listDirectory(peer, remotePath, creds)
            RemoteProtocol.NFS -> nfsClient.listDirectory(peer, remotePath)
        }
    }

    private suspend fun createRemoteDir(peer: LanPeer, parentPath: String, name: String, creds: PeerCredentials?) {
        when (peer.protocol) {
            RemoteProtocol.WEBDAV -> webDavClient.createDirectory(peer, parentPath, name, creds)
            RemoteProtocol.SFTP -> sftpClient.createDirectory(peer, parentPath, name, creds)
            RemoteProtocol.SMB -> smbClient.createDirectory(peer, parentPath, name, creds)
            RemoteProtocol.NFS -> nfsClient.createDirectory(peer, parentPath, name)
        }
    }

    private suspend fun deleteRemoteEntry(peer: LanPeer, remotePath: String, isDir: Boolean, creds: PeerCredentials?) {
        when (peer.protocol) {
            RemoteProtocol.WEBDAV -> webDavClient.deleteEntry(peer, remotePath, creds)
            RemoteProtocol.SFTP -> sftpClient.deleteEntry(peer, remotePath, isDir, creds)
            RemoteProtocol.SMB -> smbClient.deleteEntry(peer, remotePath, isDir, creds)
            RemoteProtocol.NFS -> nfsClient.deleteEntry(peer, remotePath, isDir)
        }
    }

    private suspend fun moveRemoteEntry(
        peer: LanPeer,
        srcPath: String,
        destDirPath: String,
        destName: String,
        isDir: Boolean,
        overwrite: Boolean,
        creds: PeerCredentials?
    ) {
        when (peer.protocol) {
            RemoteProtocol.WEBDAV -> webDavClient.moveEntry(peer, srcPath, destDirPath, destName, isDir, overwrite, creds)
            RemoteProtocol.SFTP -> sftpClient.moveEntry(peer, srcPath, destDirPath, destName, creds)
            RemoteProtocol.SMB -> smbClient.moveEntry(peer, srcPath, destDirPath, destName, isDir, overwrite, creds)
            RemoteProtocol.NFS -> nfsClient.moveEntry(peer, srcPath, destDirPath, destName)
        }
    }

    private fun resolveLocalDest(destFile: File, policy: ConflictPolicy): File? {
        if (!destFile.exists()) return destFile
        return when (policy) {
            ConflictPolicy.OVERWRITE -> destFile
            ConflictPolicy.SKIP -> null
            ConflictPolicy.AUTO_RENAME -> {
                val parent = destFile.parentFile ?: return destFile
                val base = destFile.nameWithoutExtension
                val ext = destFile.extension
                var idx = 1
                var candidate = destFile
                while (candidate.exists()) {
                    val nextName = if (ext.isEmpty()) "$base ($idx)" else "$base ($idx).$ext"
                    candidate = File(parent, nextName)
                    idx++
                }
                candidate
            }
        }
    }

    private suspend fun prepareUploadFileForConflict(
        context: Context,
        peer: LanPeer,
        remoteDirPath: String,
        localFile: File,
        creds: PeerCredentials?,
        policy: ConflictPolicy
    ): File? {
        if (policy == ConflictPolicy.OVERWRITE) return localFile
        val existingNames = runCatching {
            listRemoteDir(peer, remoteDirPath, creds).map { it.name }.toSet()
        }.getOrDefault(emptySet())
        return resolveUploadAgainstSet(context, localFile, existingNames, policy)
    }

    private fun resolveUploadAgainstSet(
        context: Context,
        localFile: File,
        existingNames: Set<String>,
        policy: ConflictPolicy
    ): File? {
        if (localFile.name !in existingNames) return localFile
        return when (policy) {
            ConflictPolicy.OVERWRITE -> localFile
            ConflictPolicy.SKIP -> null
            ConflictPolicy.AUTO_RENAME -> {
                val nextName = resolveRemoteName(localFile.name, existingNames, ConflictPolicy.AUTO_RENAME) ?: return null
                val tmpDir = File(context.cacheDir, "blink_upload_rename").apply { mkdirs() }
                val renamedCopy = File(tmpDir, nextName)
                localFile.copyTo(renamedCopy, overwrite = true)
                renamedCopy
            }
        }
    }

    private fun resolveRemoteName(name: String, existingNames: Set<String>, policy: ConflictPolicy): String? {
        if (name !in existingNames) return name
        return when (policy) {
            ConflictPolicy.OVERWRITE -> name
            ConflictPolicy.SKIP -> null
            ConflictPolicy.AUTO_RENAME -> {
                val dot = name.lastIndexOf('.')
                val base = if (dot > 0) name.substring(0, dot) else name
                val ext = if (dot > 0) name.substring(dot) else ""
                var idx = 1
                var candidate = "$base ($idx)$ext"
                while (candidate in existingNames) {
                    idx++
                    candidate = "$base ($idx)$ext"
                }
                candidate
            }
        }
    }

    private suspend fun downloadSingle(
        peer: LanPeer,
        remotePath: String,
        destFile: File,
        credentials: PeerCredentials?,
        onProgress: (Long, Long) -> Unit
    ) {
        when (peer.protocol) {
            RemoteProtocol.WEBDAV -> webDavClient.downloadFile(peer, remotePath, destFile, credentials, onProgress)
            RemoteProtocol.SFTP -> sftpClient.downloadFile(peer, remotePath, destFile, credentials, onProgress)
            RemoteProtocol.SMB -> smbClient.downloadFile(peer, remotePath, destFile, credentials, onProgress)
            RemoteProtocol.NFS -> nfsClient.downloadFile(peer, remotePath, destFile, onProgress)
        }
    }

    private suspend fun uploadSingle(
        peer: LanPeer,
        remoteDirPath: String,
        localFile: File,
        credentials: PeerCredentials?,
        onProgress: (Long, Long) -> Unit
    ) {
        when (peer.protocol) {
            RemoteProtocol.WEBDAV -> webDavClient.uploadFile(peer, remoteDirPath, localFile, credentials, onProgress)
            RemoteProtocol.SFTP -> sftpClient.uploadFile(peer, remoteDirPath, localFile, credentials, onProgress)
            RemoteProtocol.SMB -> smbClient.uploadFile(peer, remoteDirPath, localFile, credentials, onProgress)
            RemoteProtocol.NFS -> nfsClient.uploadFile(peer, remoteDirPath, localFile, onProgress)
        }
    }

    private fun <T> finishTask(taskId: String, result: Result<T>, fallbackError: String) {
        result.fold(
            onSuccess = {
                retryHandlers.remove(taskId)
                updateTask(taskId) {
                    it.copy(
                        status = TransferStatus.COMPLETED,
                        bytesTransferred = if (it.totalBytes > 0) it.totalBytes else it.bytesTransferred
                    )
                }
            },
            onFailure = { err ->
                if (err is CancellationException) {
                    updateTask(taskId) { it.copy(status = TransferStatus.CANCELLED, errorMessage = "已取消") }
                } else {
                    updateTask(taskId) {
                        it.copy(status = TransferStatus.FAILED, errorMessage = err.message ?: fallbackError)
                    }
                }
            }
        )
    }

    fun dismissCompleted() {
        _tasks.update { list -> list.filter { it.status == TransferStatus.RUNNING } }
    }

    private fun addTask(task: TransferTask) {
        _tasks.update { list -> (listOf(task) + list).take(20) }
    }

    private fun updateTask(id: String, transform: (TransferTask) -> TransferTask) {
        _tasks.update { list -> list.map { if (it.id == id) transform(it) else it } }
    }

    private fun startForegroundIfNeeded(context: Context) {
        runCatching {
            val intent = Intent(context.applicationContext, TransferForegroundService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.applicationContext.startForegroundService(intent)
            } else {
                context.applicationContext.startService(intent)
            }
        }
    }

    private fun stopForegroundIfIdle(context: Context) {
        val hasRunning = _tasks.value.any { it.status == TransferStatus.RUNNING }
        if (!hasRunning) {
            runCatching {
                context.applicationContext.stopService(
                    Intent(context.applicationContext, TransferForegroundService::class.java)
                )
            }
        }
    }
}
