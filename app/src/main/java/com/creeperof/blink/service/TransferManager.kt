package com.creeperof.blink.service

import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.os.Build
import com.creeperof.blink.data.ConflictPolicy
import com.creeperof.blink.data.FolderChildCountCache
import com.creeperof.blink.data.FolderTreeSizeCache
import com.creeperof.blink.data.RemoteSavedRegistry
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
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

object TransferManager {
    private const val PROGRESS_THROTTLE_MS = 100L
    const val MAX_CONCURRENT_REMOTE_TRANSFERS = 4
    private const val UPLOAD_DIR_SNAPSHOT_TTL_MS = 10_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val remoteTransferSemaphore = Semaphore(MAX_CONCURRENT_REMOTE_TRANSFERS)
    private val localOperationSemaphore = Semaphore(2)

    private val webDavClient = BlinkWebDavClient()
    private val sftpClient = BlinkSftpClient()
    private val smbClient = BlinkSmbClient()
    private val nfsClient = BlinkNfsClient()

    private val runningJobs = ConcurrentHashMap<String, Job>()
    private val retryHandlers = ConcurrentHashMap<String, () -> Unit>()
    private val lastProgressMs = ConcurrentHashMap<String, Long>()

    private data class UploadDirNameSnapshot(
        val mutex: Mutex = Mutex(),
        var fetchedAtMs: Long = 0L,
        val names: MutableSet<String> = HashSet()
    )

    private val uploadDirSnapshots = ConcurrentHashMap<String, UploadDirNameSnapshot>()

    private val _tasks = MutableStateFlow<List<TransferTask>>(emptyList())
    val tasks: StateFlow<List<TransferTask>> = _tasks.asStateFlow()

    fun invalidateUploadDirSnapshot(peerId: String? = null) {
        if (peerId == null) {
            uploadDirSnapshots.clear()
        } else {
            val prefix = "$peerId|"
            uploadDirSnapshots.keys.removeIf { it.startsWith(prefix) }
        }
    }

    fun cancelTask(taskId: String, context: Context? = null) {
        runningJobs.remove(taskId)?.cancel()
        lastProgressMs.remove(taskId)
        updateTask(taskId) {
            if (it.status == TransferStatus.RUNNING) {
                it.copy(status = TransferStatus.CANCELLED, errorMessage = "已取消")
            } else it
        }
        if (context != null) stopForegroundIfIdle(context)
    }

    fun cancelAllRunning(context: Context? = null) {
        val ids = runningJobs.keys.toList()
        for (id in ids) {
            runningJobs.remove(id)?.cancel()
            lastProgressMs.remove(id)
        }
        _tasks.update { list ->
            list.map {
                if (it.status == TransferStatus.RUNNING) {
                    it.copy(status = TransferStatus.CANCELLED, errorMessage = "已取消")
                } else it
            }
        }
        if (context != null) stopForegroundIfIdle(context)
    }

    fun retryTask(taskId: String) {
        val action = retryHandlers.remove(taskId) ?: return
        lastProgressMs.remove(taskId)
        _tasks.update { list -> list.filterNot { it.id == taskId } }
        action()
    }

    private fun updateTaskProgressThrottled(taskId: String, bytesTransferred: Long, totalBytes: Long = -1L) {
        val now = System.currentTimeMillis()
        val prev = lastProgressMs[taskId] ?: 0L
        val isComplete = totalBytes > 0L && bytesTransferred >= totalBytes
        if (!isComplete && now - prev < PROGRESS_THROTTLE_MS) return
        lastProgressMs[taskId] = now
        updateTask(taskId) {
            it.copy(
                bytesTransferred = bytesTransferred,
                totalBytes = if (totalBytes > 0L) totalBytes else it.totalBytes
            )
        }
    }

    fun enqueueLocalOperation(
        context: Context,
        title: String,
        destinationLabel: String = "操作完成",
        locateLocalPath: String? = null,
        block: suspend (onProgress: (Long, Long) -> Unit) -> Unit,
        onFinished: (Result<Unit>) -> Unit = {}
    ) {
        val appCtx = context.applicationContext
        val taskId = UUID.randomUUID().toString()
        retryHandlers[taskId] = {
            enqueueLocalOperation(appCtx, title, destinationLabel, locateLocalPath, block, onFinished)
        }
        addTask(
            TransferTask(
                id = taskId,
                fileName = title,
                direction = TransferDirection.LOCAL,
                destinationLabel = destinationLabel,
                locateLocalPath = locateLocalPath
            )
        )
        startForegroundIfNeeded(appCtx)

        val job = scope.launch {
            val result = runCatching {
                localOperationSemaphore.withPermit {
                    ensureActive()
                    block { done, total ->
                        updateTaskProgressThrottled(taskId, done, total)
                    }
                }
            }
            runningJobs.remove(taskId)
            lastProgressMs.remove(taskId)
            finishTask(taskId, result, "本地操作失败")
            stopForegroundIfIdle(appCtx)
            if (result.exceptionOrNull() !is CancellationException) {
                onFinished(result)
            }
        }
        runningJobs[taskId] = job
    }

    fun enqueueDownload(
        context: Context,
        peer: LanPeer,
        remotePath: String,
        fileName: String,
        destFile: File,
        credentials: PeerCredentials?,
        conflictPolicy: ConflictPolicy = ConflictPolicy.AUTO_RENAME,
        remoteEntrySnapshot: WebDavEntry? = null,
        recordSavedRegistry: Boolean = true,
        onFinished: (Result<File>) -> Unit = {}
    ) {
        val appCtx = context.applicationContext
        val taskId = UUID.randomUUID().toString()
        val destFolderName = destFile.parentFile?.name ?: "本地目录"
        retryHandlers[taskId] = {
            enqueueDownload(
                appCtx, peer, remotePath, fileName, destFile, credentials,
                conflictPolicy, remoteEntrySnapshot, recordSavedRegistry, onFinished
            )
        }
        addTask(
            TransferTask(
                id = taskId,
                fileName = fileName,
                direction = TransferDirection.DOWNLOAD,
                totalBytes = remoteEntrySnapshot?.sizeBytes?.takeIf { it > 0L } ?: -1L,
                destinationLabel = "已保存到 $destFolderName",
                locateLocalPath = destFile.absolutePath
            )
        )
        startForegroundIfNeeded(appCtx)

        val job = scope.launch {
            val result = runCatching {
                remoteTransferSemaphore.withPermit {
                    ensureActive()
                    val resolvedDest = synchronized(localDestLock) {
                        resolveLocalDest(destFile, conflictPolicy)?.also { reserved ->
                            if (!reserved.exists()) {
                                reserved.parentFile?.mkdirs()
                                runCatching { reserved.createNewFile() }
                            }
                        }
                    } ?: return@withPermit destFile

                    val onProgress: (Long, Long) -> Unit = { copied, total ->
                        ensureActive()
                        updateTaskProgressThrottled(taskId, copied, total)
                    }
                    try {
                        downloadSingle(peer, remotePath, resolvedDest, credentials, onProgress)
                    } catch (t: Throwable) {
                        if (resolvedDest.exists() && resolvedDest.length() == 0L) {
                            runCatching { resolvedDest.delete() }
                        }
                        throw t
                    }
                    updateTask(taskId) { it.copy(locateLocalPath = resolvedDest.absolutePath) }
                    FolderChildCountCache.invalidate(resolvedDest.parentFile?.absolutePath)
                    FolderTreeSizeCache.invalidateAncestors(resolvedDest.parentFile?.absolutePath)
                    runCatching {
                        MediaScannerConnection.scanFile(appCtx, arrayOf(resolvedDest.absolutePath), null, null)
                    }
                    if (recordSavedRegistry && resolvedDest.exists()) {
                        val snap = remoteEntrySnapshot ?: WebDavEntry(
                            name = fileName,
                            remotePath = remotePath,
                            isDirectory = false,
                            sizeBytes = resolvedDest.length(),
                            lastModified = 0L
                        )
                        RemoteSavedRegistry.recordSaved(appCtx, peer.id, snap, resolvedDest)
                    }
                    resolvedDest
                }
            }
            runningJobs.remove(taskId)
            lastProgressMs.remove(taskId)
            finishTask(taskId, result, "下载失败")
            stopForegroundIfIdle(appCtx)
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
        recordSavedRegistry: Boolean = true,
        onFinished: (Result<File>) -> Unit = {}
    ) {
        val appCtx = context.applicationContext
        val taskId = UUID.randomUUID().toString()
        val initialTargetDir = File(destParentDir, folderName)
        retryHandlers[taskId] = {
            enqueueDownloadDirectory(
                appCtx, peer, remoteDirPath, folderName, destParentDir,
                credentials, conflictPolicy, recordSavedRegistry, onFinished
            )
        }
        addTask(
            TransferTask(
                id = taskId,
                fileName = "$folderName/",
                direction = TransferDirection.DOWNLOAD,
                destinationLabel = "已下载文件夹到 ${destParentDir.name}",
                locateLocalPath = initialTargetDir.absolutePath
            )
        )
        startForegroundIfNeeded(appCtx)

        val job = scope.launch {
            val result = runCatching {
                remoteTransferSemaphore.withPermit {
                    ensureActive()
                    val targetDir = initialTargetDir.apply { mkdirs() }
                    var copiedTotal = 0L
                    val scannedPaths = ArrayList<String>()

                    suspend fun walk(curRemote: String, curLocal: File) {
                        ensureActive()
                        val entries = listRemoteDir(peer, curRemote, credentials)
                        for (entry in entries) {
                            ensureActive()
                            if (entry.isDirectory) {
                                val subLocal = File(curLocal, entry.name).apply { mkdirs() }
                                walk(entry.remotePath, subLocal)
                            } else {
                                val rawDest = File(curLocal, entry.name)
                                val destFile = resolveLocalDest(rawDest, conflictPolicy) ?: continue
                                val baseCopied = copiedTotal
                                downloadSingle(peer, entry.remotePath, destFile, credentials) { copied, _ ->
                                    ensureActive()
                                    updateTaskProgressThrottled(taskId, baseCopied + copied, -1L)
                                }
                                copiedTotal += destFile.length()
                                updateTaskProgressThrottled(taskId, copiedTotal, -1L)
                                scannedPaths += destFile.absolutePath
                                if (recordSavedRegistry && destFile.exists()) {
                                    RemoteSavedRegistry.recordSaved(appCtx, peer.id, entry, destFile)
                                }
                            }
                        }
                    }
                    walk(remoteDirPath, targetDir)
                    FolderChildCountCache.invalidate(destParentDir.absolutePath)
                    FolderTreeSizeCache.invalidateAncestors(destParentDir.absolutePath)
                    if (scannedPaths.isNotEmpty()) {
                        runCatching {
                            MediaScannerConnection.scanFile(
                                appCtx,
                                scannedPaths.take(128).toTypedArray(),
                                null,
                                null
                            )
                        }
                    }
                    targetDir
                }
            }
            runningJobs.remove(taskId)
            lastProgressMs.remove(taskId)
            finishTask(taskId, result, "目录下载失败")
            stopForegroundIfIdle(appCtx)
            if (result.exceptionOrNull() !is CancellationException) {
                onFinished(result)
            }
        }
        runningJobs[taskId] = job
    }

    /**
     * Bounded-concurrency, single-PROPFIND-coalesced upload:
     * - Caps concurrent transfers at `MAX_CONCURRENT_REMOTE_TRANSFERS` (4) so multi-selecting 50+
     *   files never floods SFTP `MaxSessions` or exhausts buffers.
     * - Coalesces remote directory name snapshots across batch uploads to the same `(peer, dir)`
     *   and atomically reserves auto-renamed filenames so 50 queued uploads perform ONLY ONE
     *   `PROPFIND` / `ls` instead of 50!
     */
    fun enqueueUpload(
        context: Context,
        peer: LanPeer,
        remoteDirPath: String,
        localFile: File,
        credentials: PeerCredentials?,
        conflictPolicy: ConflictPolicy = ConflictPolicy.AUTO_RENAME,
        explicitRemoteName: String? = null,
        onFinished: (Result<Unit>) -> Unit = {}
    ) {
        val appCtx = context.applicationContext
        val taskId = UUID.randomUUID().toString()
        val desiredName = explicitRemoteName?.takeIf { it.isNotBlank() } ?: localFile.name
        retryHandlers[taskId] = {
            enqueueUpload(appCtx, peer, remoteDirPath, localFile, credentials, conflictPolicy, explicitRemoteName, onFinished)
        }
        addTask(
            TransferTask(
                id = taskId,
                fileName = desiredName,
                direction = TransferDirection.UPLOAD,
                totalBytes = localFile.length(),
                destinationLabel = "已上传到 ${peer.deviceName}",
                locateRemotePeer = peer,
                locateRemotePath = BlinkWebDavClient.joinRemotePath(remoteDirPath, desiredName)
            )
        )
        startForegroundIfNeeded(appCtx)

        val job = scope.launch {
            val result = runCatching {
                remoteTransferSemaphore.withPermit {
                    ensureActive()
                    val targetRemoteName = resolveAndReserveUploadRemoteName(
                        peer = peer,
                        remoteDirPath = remoteDirPath,
                        desiredName = desiredName,
                        creds = credentials,
                        policy = conflictPolicy
                    ) ?: return@withPermit
                    val onProgress: (Long, Long) -> Unit = { sent, total ->
                        ensureActive()
                        updateTaskProgressThrottled(taskId, sent, total)
                    }
                    try {
                        uploadSingle(peer, remoteDirPath, localFile, credentials, onProgress, remoteFileName = targetRemoteName)
                    } catch (t: Throwable) {
                        releaseReservedUploadName(peer, remoteDirPath, targetRemoteName)
                        throw t
                    }
                    updateTask(taskId) {
                        it.copy(
                            locateRemotePeer = peer,
                            locateRemotePath = BlinkWebDavClient.joinRemotePath(remoteDirPath, targetRemoteName)
                        )
                    }
                }
            }
            runningJobs.remove(taskId)
            lastProgressMs.remove(taskId)
            finishTask(taskId, result, "上传失败")
            stopForegroundIfIdle(appCtx)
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
        val appCtx = context.applicationContext
        val taskId = UUID.randomUUID().toString()
        retryHandlers[taskId] = {
            enqueueUploadDirectory(appCtx, peer, remoteParentDirPath, localDir, credentials, conflictPolicy, onFinished)
        }
        val totalSize = localDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        addTask(
            TransferTask(
                id = taskId,
                fileName = "${localDir.name}/",
                direction = TransferDirection.UPLOAD,
                totalBytes = totalSize,
                destinationLabel = "已上传文件夹到 ${peer.deviceName}",
                locateRemotePeer = peer,
                locateRemotePath = BlinkWebDavClient.joinRemotePath(remoteParentDirPath, localDir.name)
            )
        )
        startForegroundIfNeeded(appCtx)

        val job = scope.launch {
            val result = runCatching {
                remoteTransferSemaphore.withPermit {
                    ensureActive()
                    var sentTotal = 0L
                    suspend fun walk(curLocal: File, curRemoteParent: String) {
                        ensureActive()
                        runCatching { createRemoteDir(peer, curRemoteParent, curLocal.name, credentials) }
                        val targetRemote = BlinkWebDavClient.joinRemotePath(curRemoteParent, curLocal.name)
                        val existingNames = if (conflictPolicy != ConflictPolicy.OVERWRITE) {
                            runCatching { listRemoteDir(peer, targetRemote, credentials).map { it.name }.toMutableSet() }.getOrDefault(mutableSetOf())
                        } else {
                            mutableSetOf()
                        }
                        val children = curLocal.listFiles().orEmpty()
                        for (child in children) {
                            ensureActive()
                            if (child.isDirectory) {
                                walk(child, targetRemote)
                            } else if (child.isFile) {
                                val remoteName = resolveRemoteName(child.name, existingNames, conflictPolicy) ?: continue
                                existingNames.add(remoteName)
                                val baseSent = sentTotal
                                uploadSingle(peer, targetRemote, child, credentials, onProgress = { sent, _ ->
                                    ensureActive()
                                    updateTaskProgressThrottled(taskId, baseSent + sent, totalSize)
                                }, remoteFileName = remoteName)
                                sentTotal += child.length()
                                updateTaskProgressThrottled(taskId, sentTotal, totalSize)
                            }
                        }
                    }
                    walk(localDir, remoteParentDirPath)
                    invalidateUploadDirSnapshot(peer.id)
                }
            }
            runningJobs.remove(taskId)
            lastProgressMs.remove(taskId)
            finishTask(taskId, result, "目录上传失败")
            stopForegroundIfIdle(appCtx)
            if (result.exceptionOrNull() !is CancellationException) {
                onFinished(result)
            }
        }
        runningJobs[taskId] = job
    }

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
        val appCtx = context.applicationContext
        val taskId = UUID.randomUUID().toString()
        val label = if (entries.size == 1) entries.first().name else "${entries.size} 项"
        addTask(
            TransferTask(
                id = taskId,
                fileName = if (isMove) "移动 $label" else "复制 $label",
                direction = TransferDirection.UPLOAD,
                destinationLabel = "已完成远端传输（${destPeer.deviceName}）",
                locateRemotePeer = destPeer,
                locateRemotePath = entries.firstOrNull()?.let { BlinkWebDavClient.joinRemotePath(destDirPath, it.name) }
            )
        )
        startForegroundIfNeeded(appCtx)

        val job = scope.launch {
            val result = runCatching {
                remoteTransferSemaphore.withPermit {
                    ensureActive()
                    val existingNames = runCatching {
                        listRemoteDir(destPeer, destDirPath, destCreds).map { it.name }.toMutableSet()
                    }.getOrDefault(mutableSetOf())
                    var processed = 0
                    var firstCreatedPath: String? = null
                    val samePeer = srcPeer.id == destPeer.id

                    for (entry in entries) {
                        ensureActive()
                        val targetName = resolveRemoteName(entry.name, existingNames, conflictPolicy) ?: continue
                        val targetPath = BlinkWebDavClient.joinRemotePath(destDirPath, targetName)
                        if (samePeer && entry.remotePath.trimEnd('/') == targetPath.trimEnd('/')) {
                            if (isMove) continue
                        }

                        if (samePeer && isMove) {
                            val overwrite = conflictPolicy == ConflictPolicy.OVERWRITE
                            moveRemoteEntry(destPeer, entry.remotePath, destDirPath, targetName, entry.isDirectory, overwrite, destCreds)
                            existingNames.add(targetName)
                            if (firstCreatedPath == null) firstCreatedPath = targetPath
                            processed++
                            continue
                        }

                        if (samePeer && destPeer.protocol == RemoteProtocol.WEBDAV && !isMove) {
                            val overwrite = conflictPolicy == ConflictPolicy.OVERWRITE
                            webDavClient.copyEntry(destPeer, entry.remotePath, destDirPath, targetName, entry.isDirectory, overwrite, destCreds)
                            existingNames.add(targetName)
                            if (firstCreatedPath == null) firstCreatedPath = targetPath
                            processed++
                            continue
                        }

                        val relayRoot = File(appCtx.cacheDir, "blink_relay_${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
                        try {
                            if (entry.isDirectory) {
                                relayDirectory(srcPeer, srcCreds, entry.remotePath, targetName, destPeer, destDirPath, destCreds, relayRoot, taskId)
                            } else {
                                val tempFile = File(relayRoot, "relay.tmp")
                                downloadSingle(srcPeer, entry.remotePath, tempFile, srcCreds) { copied, total ->
                                    ensureActive()
                                    updateTaskProgressThrottled(taskId, copied, total)
                                }
                                uploadSingle(destPeer, destDirPath, tempFile, destCreds, onProgress = { sent, total ->
                                    ensureActive()
                                    updateTaskProgressThrottled(taskId, sent, total)
                                }, remoteFileName = targetName)
                            }
                            if (isMove) {
                                deleteRemoteEntry(srcPeer, entry.remotePath, entry.isDirectory, srcCreds)
                            }
                            existingNames.add(targetName)
                            if (firstCreatedPath == null) firstCreatedPath = targetPath
                            processed++
                        } finally {
                            relayRoot.deleteRecursively()
                        }
                    }
                    invalidateUploadDirSnapshot(destPeer.id)
                    if (isMove) invalidateUploadDirSnapshot(srcPeer.id)
                    if (firstCreatedPath != null) {
                        updateTask(taskId) { it.copy(locateRemotePeer = destPeer, locateRemotePath = firstCreatedPath) }
                    }
                    processed
                }
            }
            runningJobs.remove(taskId)
            lastProgressMs.remove(taskId)
            finishTask(taskId, result, if (isMove) "远端移动失败" else "远端复制失败")
            stopForegroundIfIdle(appCtx)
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
                val tmp = File(relayRoot, "relay_child.tmp")
                try {
                    downloadSingle(srcPeer, child.remotePath, tmp, srcCreds) { copied, total ->
                        updateTaskProgressThrottled(taskId, copied, total)
                    }
                    uploadSingle(destPeer, targetRemoteDir, tmp, destCreds, onProgress = { sent, total ->
                        updateTaskProgressThrottled(taskId, sent, total)
                    }, remoteFileName = child.name)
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

    private val localDestLock = Any()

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

    private fun snapshotKey(peer: LanPeer, remoteDirPath: String): String {
        val norm = BlinkSftpClient.normalizeSftpPath(remoteDirPath)
        return "${peer.id}|$norm"
    }

    internal suspend fun resolveAndReserveUploadRemoteName(
        peer: LanPeer,
        remoteDirPath: String,
        desiredName: String,
        creds: PeerCredentials?,
        policy: ConflictPolicy,
        dirLoader: suspend () -> List<WebDavEntry> = { listRemoteDir(peer, remoteDirPath, creds) }
    ): String? {
        if (policy == ConflictPolicy.OVERWRITE) return desiredName
        val key = snapshotKey(peer, remoteDirPath)
        val snap = uploadDirSnapshots.computeIfAbsent(key) { UploadDirNameSnapshot() }
        return snap.mutex.withLock {
            val now = System.currentTimeMillis()
            if (now - snap.fetchedAtMs > UPLOAD_DIR_SNAPSHOT_TTL_MS) {
                val fresh = runCatching { dirLoader().map { it.name } }.getOrDefault(emptyList())
                snap.names.clear()
                snap.names.addAll(fresh)
                snap.fetchedAtMs = now
            }
            val resolved = resolveRemoteName(desiredName, snap.names, policy)
            if (resolved != null) {
                snap.names.add(resolved)
                snap.fetchedAtMs = System.currentTimeMillis()
            }
            resolved
        }
    }

    private suspend fun releaseReservedUploadName(peer: LanPeer, remoteDirPath: String, reservedName: String) {
        val snap = uploadDirSnapshots[snapshotKey(peer, remoteDirPath)] ?: return
        snap.mutex.withLock {
            snap.names.remove(reservedName)
        }
    }

    internal fun resolveRemoteName(name: String, existingNames: Set<String>, policy: ConflictPolicy): String? {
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
        onProgress: (Long, Long) -> Unit,
        remoteFileName: String = localFile.name
    ) {
        when (peer.protocol) {
            RemoteProtocol.WEBDAV -> webDavClient.uploadFile(peer, remoteDirPath, localFile, credentials, onProgress, remoteFileName)
            RemoteProtocol.SFTP -> sftpClient.uploadFile(peer, remoteDirPath, localFile, credentials, onProgress, remoteFileName)
            RemoteProtocol.SMB -> smbClient.uploadFile(peer, remoteDirPath, localFile, credentials, onProgress, remoteFileName)
            RemoteProtocol.NFS -> nfsClient.uploadFile(peer, remoteDirPath, localFile, onProgress, remoteFileName)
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
        _tasks.update { list -> (listOf(task) + list).take(32) }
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
