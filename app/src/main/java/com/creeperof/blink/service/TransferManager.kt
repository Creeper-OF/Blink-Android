package com.creeperof.blink.service

import android.content.Context
import android.content.Intent
import android.os.Build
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
        onFinished: (Result<File>) -> Unit = {}
    ) {
        val taskId = UUID.randomUUID().toString()
        retryHandlers[taskId] = {
            enqueueDownload(context, peer, remotePath, fileName, destFile, credentials, onFinished)
        }
        addTask(TransferTask(id = taskId, fileName = fileName, direction = TransferDirection.DOWNLOAD))
        startForegroundIfNeeded(context)

        val job = scope.launch {
            val result = runCatching {
                val onProgress: (Long, Long) -> Unit = { copied, total ->
                    updateTask(taskId) { it.copy(bytesTransferred = copied, totalBytes = total) }
                }
                downloadSingle(peer, remotePath, destFile, credentials, onProgress)
                destFile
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
        onFinished: (Result<File>) -> Unit = {}
    ) {
        val taskId = UUID.randomUUID().toString()
        retryHandlers[taskId] = {
            enqueueDownloadDirectory(context, peer, remoteDirPath, folderName, destParentDir, credentials, onFinished)
        }
        addTask(TransferTask(id = taskId, fileName = "$folderName/", direction = TransferDirection.DOWNLOAD))
        startForegroundIfNeeded(context)

        val job = scope.launch {
            val result = runCatching {
                val targetDir = File(destParentDir, folderName).apply { mkdirs() }
                var copiedTotal = 0L
                suspend fun walk(curRemote: String, curLocal: File) {
                    val entries = when (peer.protocol) {
                        RemoteProtocol.WEBDAV -> webDavClient.listDirectory(peer, curRemote, credentials)
                        RemoteProtocol.SFTP -> sftpClient.listDirectory(peer, curRemote, credentials)
                        RemoteProtocol.SMB -> smbClient.listDirectory(peer, curRemote, credentials)
                        RemoteProtocol.NFS -> nfsClient.listDirectory(peer, curRemote)
                    }
                    for (entry in entries) {
                        if (entry.isDirectory) {
                            val subLocal = File(curLocal, entry.name).apply { mkdirs() }
                            walk(entry.remotePath, subLocal)
                        } else {
                            val destFile = File(curLocal, entry.name)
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
        onFinished: (Result<Unit>) -> Unit = {}
    ) {
        val taskId = UUID.randomUUID().toString()
        retryHandlers[taskId] = {
            enqueueUpload(context, peer, remoteDirPath, localFile, credentials, onFinished)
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
                val onProgress: (Long, Long) -> Unit = { sent, total ->
                    updateTask(taskId) { it.copy(bytesTransferred = sent, totalBytes = total) }
                }
                uploadSingle(peer, remoteDirPath, localFile, credentials, onProgress)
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
        onFinished: (Result<Unit>) -> Unit = {}
    ) {
        val taskId = UUID.randomUUID().toString()
        retryHandlers[taskId] = {
            enqueueUploadDirectory(context, peer, remoteParentDirPath, localDir, credentials, onFinished)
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
                    runCatching {
                        when (peer.protocol) {
                            RemoteProtocol.WEBDAV -> webDavClient.createDirectory(peer, curRemoteParent, curLocal.name, credentials)
                            RemoteProtocol.SFTP -> sftpClient.createDirectory(peer, curRemoteParent, curLocal.name, credentials)
                            RemoteProtocol.SMB -> smbClient.createDirectory(peer, curRemoteParent, curLocal.name, credentials)
                            RemoteProtocol.NFS -> nfsClient.createDirectory(peer, curRemoteParent, curLocal.name)
                        }
                    }
                    val targetRemote = BlinkWebDavClient.joinRemotePath(curRemoteParent, curLocal.name)
                    val children = curLocal.listFiles().orEmpty()
                    for (child in children) {
                        if (child.isDirectory) {
                            walk(child, targetRemote)
                        } else if (child.isFile) {
                            val baseSent = sentTotal
                            uploadSingle(peer, targetRemote, child, credentials) { sent, _ ->
                                updateTask(taskId) { it.copy(bytesTransferred = baseSent + sent) }
                            }
                            sentTotal += child.length()
                            updateTask(taskId) { it.copy(bytesTransferred = sentTotal) }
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
