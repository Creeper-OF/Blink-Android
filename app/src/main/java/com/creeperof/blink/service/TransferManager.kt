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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID

object TransferManager {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val webDavClient = BlinkWebDavClient()
    private val sftpClient = BlinkSftpClient()
    private val smbClient = BlinkSmbClient()
    private val nfsClient = BlinkNfsClient()

    private val _tasks = MutableStateFlow<List<TransferTask>>(emptyList())
    val tasks: StateFlow<List<TransferTask>> = _tasks.asStateFlow()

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
        addTask(TransferTask(id = taskId, fileName = fileName, direction = TransferDirection.DOWNLOAD))
        startForegroundIfNeeded(context)

        scope.launch {
            val result = runCatching {
                val onProgress: (Long, Long) -> Unit = { copied, total ->
                    updateTask(taskId) { it.copy(bytesTransferred = copied, totalBytes = total) }
                }
                when (peer.protocol) {
                    RemoteProtocol.WEBDAV -> webDavClient.downloadFile(peer, remotePath, destFile, credentials, onProgress)
                    RemoteProtocol.SFTP -> sftpClient.downloadFile(peer, remotePath, destFile, credentials, onProgress)
                    RemoteProtocol.SMB -> smbClient.downloadFile(peer, remotePath, destFile, credentials, onProgress)
                    RemoteProtocol.NFS -> nfsClient.downloadFile(peer, remotePath, destFile, onProgress)
                }
                destFile
            }
            result.fold(
                onSuccess = {
                    updateTask(taskId) {
                        it.copy(
                            status = TransferStatus.COMPLETED,
                            bytesTransferred = if (it.totalBytes > 0) it.totalBytes else it.bytesTransferred
                        )
                    }
                },
                onFailure = { err ->
                    updateTask(taskId) {
                        it.copy(status = TransferStatus.FAILED, errorMessage = err.message ?: "下载失败")
                    }
                }
            )
            stopForegroundIfIdle(context)
            onFinished(result)
        }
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
        addTask(
            TransferTask(
                id = taskId,
                fileName = localFile.name,
                direction = TransferDirection.UPLOAD,
                totalBytes = localFile.length()
            )
        )
        startForegroundIfNeeded(context)

        scope.launch {
            val result = runCatching {
                val onProgress: (Long, Long) -> Unit = { sent, total ->
                    updateTask(taskId) { it.copy(bytesTransferred = sent, totalBytes = total) }
                }
                when (peer.protocol) {
                    RemoteProtocol.WEBDAV -> webDavClient.uploadFile(peer, remoteDirPath, localFile, credentials, onProgress)
                    RemoteProtocol.SFTP -> sftpClient.uploadFile(peer, remoteDirPath, localFile, credentials, onProgress)
                    RemoteProtocol.SMB -> smbClient.uploadFile(peer, remoteDirPath, localFile, credentials, onProgress)
                    RemoteProtocol.NFS -> nfsClient.uploadFile(peer, remoteDirPath, localFile, onProgress)
                }
            }
            result.fold(
                onSuccess = {
                    updateTask(taskId) {
                        it.copy(status = TransferStatus.COMPLETED, bytesTransferred = it.totalBytes)
                    }
                },
                onFailure = { err ->
                    updateTask(taskId) {
                        it.copy(status = TransferStatus.FAILED, errorMessage = err.message ?: "上传失败")
                    }
                }
            )
            stopForegroundIfIdle(context)
            onFinished(result)
        }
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
