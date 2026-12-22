package com.creeperof.blink.ui.workspace

import android.app.Application
import android.content.ClipboardManager
import android.content.Context
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.creeperof.blink.data.AppSettingsStore
import com.creeperof.blink.data.AppThemeMode
import com.creeperof.blink.data.BookmarkStore
import com.creeperof.blink.data.CacheManager
import com.creeperof.blink.data.CategoryFolderGroup
import com.creeperof.blink.data.ClipboardFileNaming
import com.creeperof.blink.data.ConflictPolicy
import com.creeperof.blink.data.FastFileSorter
import com.creeperof.blink.data.RemoteDirectoryCache
import com.creeperof.blink.data.FileCategory
import com.creeperof.blink.data.FileGroupMode
import com.creeperof.blink.data.FolderChildCountCache
import com.creeperof.blink.data.FolderTreeSizeCache
import com.creeperof.blink.data.FolderViewPrefs
import com.creeperof.blink.data.LocalFileItem
import com.creeperof.blink.data.LocalFileRepository
import com.creeperof.blink.data.RemoteBookmark
import com.creeperof.blink.data.RemoteSavedRegistry
import com.creeperof.blink.data.SavedPeerStore
import com.creeperof.blink.data.SortField
import com.creeperof.blink.data.SortSpec
import com.creeperof.blink.data.TransferTask
import com.creeperof.blink.data.ViewApplyScope
import com.creeperof.blink.data.ViewLayoutMode
import com.creeperof.blink.data.WaterfallOrientation
import com.creeperof.blink.data.RemoteZipArchiveBrowser
import com.creeperof.blink.data.ZipArchiveBrowser
import com.creeperof.blink.data.ZipVirtualEntry
import com.creeperof.blink.protocol.BlinkNfsClient
import com.creeperof.blink.protocol.BlinkRemoteException
import com.creeperof.blink.protocol.BlinkSftpClient
import com.creeperof.blink.protocol.BlinkSmbClient
import com.creeperof.blink.protocol.BlinkWebDavClient
import com.creeperof.blink.protocol.LanDiscoveryClient
import com.creeperof.blink.protocol.LanPeer
import com.creeperof.blink.protocol.PeerCredentials
import com.creeperof.blink.protocol.RemoteProtocol
import com.creeperof.blink.protocol.WebDavEntry
import com.creeperof.blink.service.ClipboardSyncManager
import com.creeperof.blink.service.TransferManager
import com.creeperof.blink.ui.components.BatchRenameEntry
import com.creeperof.blink.ui.components.RemoteBatchRenameEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap



/**
 * One-tap paste of system clipboard Image (screenshot URI / `BLINK_CLIP_IMG_V1` cached PNG)
 * or Plain Text directly into the active Local or Remote directory as:
 * - `截图_YYYYMMDD_HHMMSS.png` (same-second collision -> `截图_YYYYMMDD_HHMMSS (2).png`)
 * - `剪贴板_YYYYMMDD_HHMMSS.txt` (same-second collision -> `剪贴板_YYYYMMDD_HHMMSS (2).txt`)
 */
fun WorkspaceViewModel.pasteSystemClipboardAsFile(paneId: PaneId = _uiState.value.activePane) {
    val app = getApplication<Application>()
    val pane = _uiState.value.pane(paneId)
    val mode = pane.mode
    if (mode !is PaneMode.LocalDir && mode !is PaneMode.RemoteDir) {
        showMessage("请先进入本地目录或远端共享目录，再粘贴剪贴板为文件")
        return
    }
    if (mode is PaneMode.RemoteDir && mode.peer.isVirtualShareRoot(mode.remotePath)) {
        showMessage("请先进入具体共享目录再粘贴为文件")
        return
    }

    // Read primaryClip on Main thread while Blink has foreground window focus
    val cm = app.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    val clip = runCatching { cm?.primaryClip }.getOrNull()
    var clipImageUri: Uri? = null
    var clipPlainText: String? = null

    if (clip != null && clip.itemCount > 0) {
        for (i in 0 until clip.itemCount) {
            val item = clip.getItemAt(i) ?: continue
            val u = item.uri
            if (u != null) {
                val mime = runCatching { app.contentResolver.getType(u) }.getOrNull().orEmpty().lowercase(Locale.ROOT)
                val descHasImg = (0 until clip.description.mimeTypeCount).any { idx ->
                    clip.description.getMimeType(idx).lowercase(Locale.ROOT).startsWith("image/")
                }
                val pathLower = u.toString().lowercase(Locale.ROOT)
                val looksLikeImg = mime.startsWith("image/") || descHasImg ||
                    pathLower.contains("clipboard_images") ||
                    LocalFileItem.IMAGE_EXTS.any { pathLower.endsWith(".$it") }
                if (looksLikeImg) {
                    clipImageUri = u
                    break
                }
            }
        }
        if (clipImageUri == null) {
            for (i in 0 until clip.itemCount) {
                val item = clip.getItemAt(i) ?: continue
                val directText = item.text?.toString()
                if (!directText.isNullOrEmpty()) {
                    clipPlainText = directText
                    break
                }
            }
        }
    }

    val fallbackSyncedImgPath = if (clipImageUri == null && clipPlainText == null) {
        ClipboardSyncManager.state.value.latestReceivedImagePath?.takeIf { File(it).isFile }
    } else null

    if (clipImageUri == null && clipPlainText == null && fallbackSyncedImgPath == null) {
        showMessage("系统剪贴板当前没有可保存的图片或文本")
        return
    }

    viewModelScope.launch(Dispatchers.IO) {
        val nowMs = System.currentTimeMillis()
        val preparedResult = runCatching {
            when {
                clipImageUri != null -> {
                    val pngBytes = encodeUriImageToPngBytes(app, clipImageUri!!)
                    true to pngBytes
                }
                fallbackSyncedImgPath != null -> {
                    val pngBytes = encodeFileImageToPngBytes(File(fallbackSyncedImgPath))
                    true to pngBytes
                }
                else -> {
                    false to clipPlainText!!.toByteArray(Charsets.UTF_8)
                }
            }
        }

        val (isImage, payloadBytes) = preparedResult.getOrElse { err ->
            showMessage(err.message ?: "读取剪贴板内容失败")
            return@launch
        }
        val kindLabel = if (isImage) "图片" else "文本"

        when (mode) {
            is PaneMode.LocalDir -> {
                runCatching {
                    val dir = File(mode.path)
                    if (!dir.exists() || !dir.isDirectory) throw IOException("目标本地目录不存在")
                    val existing = dir.list()?.toList().orEmpty()
                    val fileName = if (isImage) {
                        ClipboardFileNaming.nextImageFileName(existing, nowMs)
                    } else {
                        ClipboardFileNaming.nextTextFileName(existing, nowMs)
                    }
                    val outFile = File(dir, fileName)
                    FileOutputStream(outFile).use { it.write(payloadBytes) }
                    FolderChildCountCache.invalidate(dir.absolutePath)
                    FolderTreeSizeCache.invalidateAncestors(dir.absolutePath)
                    runCatching {
                        MediaScannerConnection.scanFile(app, arrayOf(outFile.absolutePath), null, null)
                    }
                    invalidateMediaCaches()
                    outFile
                }.fold(
                    onSuccess = { outFile ->
                        withContext(Dispatchers.Main) {
                            showMessage("已将剪贴板${kindLabel}保存为 ${outFile.name}")
                            locateLocalTarget(outFile.absolutePath, paneId)
                        }
                    },
                    onFailure = { err ->
                        showMessage(err.message ?: "剪贴板落盘失败")
                    }
                )
            }

            is PaneMode.RemoteDir -> {
                val existing = pane.remoteEntries.map { it.name }
                val fileName = if (isImage) {
                    ClipboardFileNaming.nextImageFileName(existing, nowMs)
                } else {
                    ClipboardFileNaming.nextTextFileName(existing, nowMs)
                }
                val tempDir = File(app.cacheDir, "blink_clip_files").apply { mkdirs() }
                val tempFile = File(tempDir, "clip_${UUID.randomUUID().toString().take(8)}.tmp")
                runCatching { FileOutputStream(tempFile).use { it.write(payloadBytes) } }.onFailure { err ->
                    tempFile.delete()
                    showMessage(err.message ?: "无法创建剪贴板临时文件")
                    return@launch
                }
                TransferManager.enqueueUpload(
                    context = app,
                    peer = mode.peer,
                    remoteDirPath = mode.remotePath,
                    localFile = tempFile,
                    credentials = pane.credentials,
                    conflictPolicy = ConflictPolicy.AUTO_RENAME,
                    explicitRemoteName = fileName
                ) { res ->
                    tempFile.delete()
                    invalidateRemoteCache(mode.peer.id)
                    res.fold(
                        onSuccess = {
                            viewModelScope.launch(Dispatchers.Main) {
                                val targetRemote = BlinkWebDavClient.joinRemotePath(mode.remotePath, fileName)
                                showMessage("已将剪贴板${kindLabel}保存至远端：$fileName")
                                locateRemoteTarget(mode.peer, targetRemote, paneId)
                            }
                        },
                        onFailure = { err -> showMessage(err.message ?: "上传剪贴板文件失败") }
                    )
                }
            }

            else -> Unit
        }
    }
}

private fun WorkspaceViewModel.encodeUriImageToPngBytes(app: Application, uri: Uri): ByteArray {
    val rawBytes = app.contentResolver.openInputStream(uri)?.use { it.readBytes() }
        ?: throw IOException("无法读取剪贴板图片数据")
    return ensurePngBytes(rawBytes)
}

private fun WorkspaceViewModel.encodeFileImageToPngBytes(file: File): ByteArray {
    val rawBytes = file.readBytes()
    return ensurePngBytes(rawBytes)
}

private fun WorkspaceViewModel.ensurePngBytes(rawBytes: ByteArray): ByteArray {
    if (rawBytes.isEmpty()) throw IOException("剪贴板图片内容为空")
    // Fast path: already lossless PNG (89 50 4E 47 0D 0A 1A 0A)
    if (rawBytes.size >= 8 &&
        rawBytes[0] == 0x89.toByte() &&
        rawBytes[1] == 0x50.toByte() &&
        rawBytes[2] == 0x4E.toByte() &&
        rawBytes[3] == 0x47.toByte()
    ) {
        return rawBytes
    }
    val bmp = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size)
        ?: throw IOException("无法解码剪贴板图片格式")
    return try {
        val baos = ByteArrayOutputStream()
        if (!bmp.compress(Bitmap.CompressFormat.PNG, 100, baos)) {
            throw IOException("PNG 编码失败")
        }
        baos.toByteArray()
    } finally {
        bmp.recycle()
    }
}


fun WorkspaceViewModel.startClipboard(op: ClipboardOp) {
    val paneId = _uiState.value.activePane
    val pane = _uiState.value.pane(paneId)
    when (val mode = pane.mode) {
        is PaneMode.LocalDir, is PaneMode.LocalCategory -> {
            val files = pane.localItems.filter { it.path in pane.selectedKeys }.map { it.file }
            if (files.isEmpty()) return
            _uiState.update {
                it.copy(
                    clipboard = PendingClipboard(files = files, op = op),
                    message = "已${if (op == ClipboardOp.COPY) "复制" else "剪切"} ${files.size} 项，可粘贴到本地或远端目录"
                )
            }
            clearSelection(paneId)
        }
        is PaneMode.LocalZip -> {
            val entries = pane.selectedKeys
            if (entries.isEmpty()) return
            _uiState.update {
                it.copy(
                    clipboard = PendingClipboard(
                        op = ClipboardOp.COPY,
                        zipSourcePath = mode.zipPath,
                        zipEntryPaths = entries
                    ),
                    message = "已复制压缩包内 ${entries.size} 项，可粘贴提取到任意本地或远端目录"
                )
            }
            clearSelection(paneId)
        }
        is PaneMode.RemoteZip -> {
            val entries = pane.selectedKeys
            if (entries.isEmpty()) return
            _uiState.update {
                it.copy(
                    clipboard = PendingClipboard(
                        op = ClipboardOp.COPY,
                        remotePeer = mode.peer,
                        remoteZipEntry = mode.zipEntry,
                        remoteCredentials = pane.credentials,
                        zipEntryPaths = entries
                    ),
                    message = "已复制远端压缩包内 ${entries.size} 项，可按需直提粘贴到本地或远端目录"
                )
            }
            clearSelection(paneId)
        }
        is PaneMode.RemoteDir -> {
            val entries = pane.remoteEntries.filter { it.remotePath in pane.selectedKeys }
            if (entries.isEmpty()) return
            _uiState.update {
                it.copy(
                    clipboard = PendingClipboard(
                        op = op,
                        remotePeer = mode.peer,
                        remoteEntries = entries,
                        remoteCredentials = pane.credentials
                    ),
                    message = "已${if (op == ClipboardOp.COPY) "复制" else "剪切"}远端 ${entries.size} 项，可粘贴到本地或远端目录"
                )
            }
            clearSelection(paneId)
        }
        else -> Unit
    }
}

fun WorkspaceViewModel.cancelClipboard() {
    _uiState.update { it.copy(clipboard = null) }
}

fun WorkspaceViewModel.findClipboardConflictsInActivePane(): List<String> {
    val clip = _uiState.value.clipboard ?: return emptyList()
    if (clip.isZip) return emptyList()
    val pane = _uiState.value.activePaneState
    val srcNames = if (clip.isRemote) {
        clip.remoteEntries.map { it.name }
    } else {
        clip.files.map { it.name }
    }
    return when (val mode = pane.mode) {
        is PaneMode.LocalDir -> {
            val destDir = File(mode.path)
            srcNames.filter { File(destDir, it).exists() }
        }
        is PaneMode.RemoteDir -> {
            val existing = pane.remoteEntries.map { it.name }.toSet()
            srcNames.filter { it in existing }
        }
        else -> emptyList()
    }
}

fun WorkspaceViewModel.pasteClipboardToActivePane(conflictPolicy: ConflictPolicy = ConflictPolicy.AUTO_RENAME) {
    val clip = _uiState.value.clipboard ?: return
    val paneId = _uiState.value.activePane
    val pane = _uiState.value.pane(paneId)
    val app = getApplication<Application>()

    when (val destMode = pane.mode) {
        is PaneMode.LocalDir -> {
            val destDir = File(destMode.path)
            when {
                clip.isZip -> {
                    _uiState.update { it.copy(clipboard = null) }
                    val zipTitle = if (clip.isRemoteZip) clip.remoteZipEntry!!.name else File(clip.zipSourcePath!!).name
                    TransferManager.enqueueLocalOperation(
                        context = app,
                        title = "提取 $zipTitle (${clip.zipEntryPaths.size}项)",
                        destinationLabel = "已提取到 ${destDir.name}",
                        locateLocalPath = destDir.absolutePath,
                        block = { onProgress ->
                            if (clip.isRemoteZip) {
                                RemoteZipArchiveBrowser.extractSelectedRemoteEntries(
                                    peer = clip.remotePeer!!,
                                    zipEntry = clip.remoteZipEntry!!,
                                    credentials = clip.remoteCredentials,
                                    entryPaths = clip.zipEntryPaths,
                                    destDir = destDir,
                                    onProgress = onProgress
                                )
                            } else {
                                ZipArchiveBrowser.extractSelectedEntries(File(clip.zipSourcePath!!), clip.zipEntryPaths, destDir)
                            }
                        },
                        onFinished = { res ->
                            res.fold(
                                onSuccess = {
                                    FolderTreeSizeCache.invalidateAncestors(destDir.absolutePath)
                                    invalidateMediaCaches()
                                    showMessage("已提取压缩包内容到 ${destDir.name}")
                                    refreshPane(paneId, silent = true)
                                },
                                onFailure = { showMessage(it.message ?: "提取失败") }
                            )
                        }
                    )
                }
                !clip.isRemote -> {
                    val isMove = clip.op == ClipboardOp.MOVE
                    val firstFileTarget = clip.files.firstOrNull()?.let { File(destDir, it.name).absolutePath }
                    _uiState.update { it.copy(clipboard = null) }
                    TransferManager.enqueueLocalOperation(
                        context = app,
                        title = "${if (isMove) "移动" else "复制"} ${clip.files.size} 项",
                        destinationLabel = "已${if (isMove) "移动" else "复制"}到 ${destDir.name}",
                        locateLocalPath = firstFileTarget ?: destDir.absolutePath,
                        block = { onProgress ->
                            if (isMove) localRepo.moveFiles(clip.files, destDir, conflictPolicy, onProgress)
                            else localRepo.copyFiles(clip.files, destDir, conflictPolicy, onProgress)
                        },
                        onFinished = { res ->
                            res.fold(
                                onSuccess = {
                                    if (isMove) {
                                        RemoteSavedRegistry.purgeDeletedLocalPaths(app, clip.files.map { it.absolutePath })
                                    }
                                    invalidateMediaCaches()
                                    showMessage(if (isMove) "移动完成" else "复制完成")
                                    refreshPane(paneId, silent = true)
                                },
                                onFailure = { showMessage(it.message ?: "粘贴失败") }
                            )
                        }
                    )
                }
                else -> {
                    val srcPeer = clip.remotePeer ?: return
                    val srcCreds = clip.remoteCredentials
                    _uiState.update { it.copy(clipboard = null, message = "开始从远端${if (clip.op == ClipboardOp.MOVE) "移动" else "复制"} ${clip.remoteEntries.size} 项到本地") }
                    for (entry in clip.remoteEntries) {
                        val onDone: (Result<File>) -> Unit = { res ->
                            val savedFile = res.getOrNull()
                            if (savedFile != null) {
                                invalidateMediaCaches()
                                if (clip.op == ClipboardOp.MOVE) {
                                    viewModelScope.launch {
                                        runCatching {
                                            when (srcPeer.protocol) {
                                                RemoteProtocol.WEBDAV -> webDavClient.deleteEntry(srcPeer, entry.remotePath, srcCreds)
                                                RemoteProtocol.SFTP -> sftpClient.deleteEntry(srcPeer, entry.remotePath, entry.isDirectory, srcCreds)
                                                RemoteProtocol.SMB -> smbClient.deleteEntry(srcPeer, entry.remotePath, entry.isDirectory, srcCreds)
                                                RemoteProtocol.NFS -> nfsClient.deleteEntry(srcPeer, entry.remotePath, entry.isDirectory)
                                            }
                                        }
                                        invalidateRemoteCache(srcPeer.id)
                                    }
                                }
                                refreshPane(paneId, silent = true)
                            }
                        }
                        if (entry.isDirectory) {
                            TransferManager.enqueueDownloadDirectory(
                                context = app,
                                peer = srcPeer,
                                remoteDirPath = entry.remotePath,
                                folderName = entry.name,
                                destParentDir = destDir,
                                credentials = srcCreds,
                                conflictPolicy = conflictPolicy,
                                recordSavedRegistry = clip.op == ClipboardOp.COPY,
                                onFinished = onDone
                            )
                        } else {
                            TransferManager.enqueueDownload(
                                context = app,
                                peer = srcPeer,
                                remotePath = entry.remotePath,
                                fileName = entry.name,
                                destFile = File(destDir, entry.name),
                                credentials = srcCreds,
                                conflictPolicy = conflictPolicy,
                                remoteEntrySnapshot = entry,
                                recordSavedRegistry = clip.op == ClipboardOp.COPY,
                                onFinished = onDone
                            )
                        }
                    }
                }
            }
        }

        is PaneMode.RemoteDir -> {
            if (destMode.peer.isVirtualShareRoot(destMode.remotePath)) {
                showMessage("请先进入具体共享目录再粘贴")
                return
            }
            when {
                clip.isZip -> {
                    _uiState.update { it.copy(clipboard = null, message = "正在从压缩包按需提取并上传到远端...") }
                    viewModelScope.launch(Dispatchers.IO) {
                        val relayDir = File(app.cacheDir, "blink_relay_${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
                        runCatching {
                            if (clip.isRemoteZip) {
                                RemoteZipArchiveBrowser.extractSelectedRemoteEntries(
                                    peer = clip.remotePeer!!,
                                    zipEntry = clip.remoteZipEntry!!,
                                    credentials = clip.remoteCredentials,
                                    entryPaths = clip.zipEntryPaths,
                                    destDir = relayDir
                                )
                            } else {
                                ZipArchiveBrowser.extractSelectedEntries(File(clip.zipSourcePath!!), clip.zipEntryPaths, relayDir)
                            }
                            val extractedChildren = relayDir.listFiles().orEmpty().toList()
                            if (extractedChildren.isEmpty()) return@runCatching
                            var remaining = extractedChildren.size
                            for (child in extractedChildren) {
                                val doneCallback: (Result<Unit>) -> Unit = {
                                    synchronized(relayDir) {
                                        remaining--
                                        if (remaining <= 0) relayDir.deleteRecursively()
                                    }
                                    invalidateRemoteCache(destMode.peer.id)
                                    refreshPane(paneId, silent = true)
                                }
                                if (child.isDirectory) {
                                    TransferManager.enqueueUploadDirectory(app, destMode.peer, destMode.remotePath, child, pane.credentials, conflictPolicy, doneCallback)
                                } else {
                                    TransferManager.enqueueUpload(app, destMode.peer, destMode.remotePath, child, pane.credentials, conflictPolicy, onFinished = doneCallback)
                                }
                            }
                        }.onFailure {
                            relayDir.deleteRecursively()
                            showMessage(it.message ?: "提取上传失败")
                        }
                    }
                }
                !clip.isRemote -> {
                    _uiState.update { it.copy(clipboard = null, message = "开始${if (clip.op == ClipboardOp.MOVE) "移动" else "上传"} ${clip.files.size} 项到远端") }
                    for (file in clip.files) {
                        val onDone: (Result<Unit>) -> Unit = { res ->
                            if (res.isSuccess) {
                                if (clip.op == ClipboardOp.MOVE) {
                                    viewModelScope.launch(Dispatchers.IO) {
                                        runCatching {
                                            if (file.isDirectory) file.deleteRecursively() else file.delete()
                                        }
                                        FolderTreeSizeCache.invalidateAncestors(file.absolutePath)
                                        RemoteSavedRegistry.purgeDeletedLocalPaths(app, listOf(file.absolutePath))
                                        invalidateMediaCaches()
                                    }
                                }
                                invalidateRemoteCache(destMode.peer.id)
                                refreshPane(paneId, silent = true)
                            }
                        }
                        if (file.isDirectory) {
                            TransferManager.enqueueUploadDirectory(
                                context = app,
                                peer = destMode.peer,
                                remoteParentDirPath = destMode.remotePath,
                                localDir = file,
                                credentials = pane.credentials,
                                conflictPolicy = conflictPolicy,
                                onFinished = onDone
                            )
                        } else {
                            TransferManager.enqueueUpload(
                                context = app,
                                peer = destMode.peer,
                                remoteDirPath = destMode.remotePath,
                                localFile = file,
                                credentials = pane.credentials,
                                conflictPolicy = conflictPolicy,
                                onFinished = onDone
                            )
                        }
                    }
                }
                else -> {
                    val srcPeer = clip.remotePeer ?: return
                    val isMove = clip.op == ClipboardOp.MOVE
                    _uiState.update { it.copy(clipboard = null, message = "正在远端${if (isMove) "移动" else "复制"} ${clip.remoteEntries.size} 项...") }
                    TransferManager.enqueueRemoteToRemote(
                        context = app,
                        srcPeer = srcPeer,
                        srcCreds = clip.remoteCredentials,
                        entries = clip.remoteEntries,
                        destPeer = destMode.peer,
                        destDirPath = destMode.remotePath,
                        destCreds = pane.credentials,
                        isMove = isMove,
                        conflictPolicy = conflictPolicy,
                        onFinished = { res ->
                            invalidateRemoteCache(srcPeer.id)
                            invalidateRemoteCache(destMode.peer.id)
                            refreshPane(paneId, silent = true)
                            res.fold(
                                onSuccess = { count -> showMessage("远端${if (isMove) "移动" else "复制"}完成（$count 项）") },
                                onFailure = { showMessage(it.message ?: "远端粘贴失败") }
                            )
                        }
                    )
                }
            }
        }

        else -> showMessage("请先进入本地或远端目录再粘贴")
    }
}

suspend fun WorkspaceViewModel.cacheRemoteFileForExternal(
    peer: LanPeer,
    entry: WebDavEntry,
    credentials: PeerCredentials?
): Result<File> = withContext(Dispatchers.IO) {
    val app = getApplication<Application>()
    RemoteSavedRegistry.resolveValidLocalFile(app, peer.id, entry)?.let { return@withContext Result.success(it) }
    downloadRemoteToCache(peer, entry, credentials, subDir = "blink_remote_preview")
}

// ---- Dual-pane direct cross-pane Copy / Move / Upload / Download / Zip Extract ----

fun WorkspaceViewModel.findDualPaneTransferConflicts(): List<String> {
    val state = _uiState.value
    if (!state.isDualPane) return emptyList()
    val srcPane = state.activePaneState
    val dstPane = state.otherPaneState
    val srcNames: List<String> = when (srcPane.mode) {
        is PaneMode.LocalDir, is PaneMode.LocalCategory ->
            srcPane.localItems.filter { it.path in srcPane.selectedKeys }.map { it.name }
        is PaneMode.RemoteDir ->
            srcPane.remoteEntries.filter { it.remotePath in srcPane.selectedKeys }.map { it.name }
        else -> return emptyList()
    }
    return when (val dstMode = dstPane.mode) {
        is PaneMode.LocalDir -> {
            val destDir = File(dstMode.path)
            srcNames.filter { File(destDir, it).exists() }
        }
        is PaneMode.RemoteDir -> {
            val existing = dstPane.remoteEntries.map { it.name }.toSet()
            srcNames.filter { it in existing }
        }
        else -> emptyList()
    }
}

fun WorkspaceViewModel.transferToOtherPane(move: Boolean, conflictPolicy: ConflictPolicy = ConflictPolicy.AUTO_RENAME) {
    val state = _uiState.value
    if (!state.isDualPane) return
    val srcId = state.activePane
    val dstId = srcId.opposite()
    val srcPane = state.pane(srcId)
    val dstPane = state.pane(dstId)
    val app = getApplication<Application>()

    val srcMode = srcPane.mode
    val dstMode = dstPane.mode

    if ((srcMode is PaneMode.LocalZip || srcMode is PaneMode.RemoteZip) && dstMode is PaneMode.LocalDir) {
        val selected = srcPane.selectedKeys
        if (selected.isEmpty()) return
        val destDir = File(dstMode.path)
        val zipLabel = when (srcMode) {
            is PaneMode.LocalZip -> File(srcMode.zipPath).name
            is PaneMode.RemoteZip -> srcMode.zipEntry.name
            else -> "Archive.zip"
        }
        val srcCreds = srcPane.credentials
        clearSelection(srcId)
        TransferManager.enqueueLocalOperation(
            context = app,
            title = "提取 $zipLabel 到另一侧",
            destinationLabel = "已提取到 ${destDir.name}",
            locateLocalPath = destDir.absolutePath,
            block = { onProgress ->
                when (srcMode) {
                    is PaneMode.LocalZip -> ZipArchiveBrowser.extractSelectedEntries(File(srcMode.zipPath), selected, destDir)
                    is PaneMode.RemoteZip -> RemoteZipArchiveBrowser.extractSelectedRemoteEntries(srcMode.peer, srcMode.zipEntry, srcCreds, selected, destDir, onProgress)
                    else -> 0
                }
            },
            onFinished = { res ->
                res.fold(
                    onSuccess = {
                        FolderTreeSizeCache.invalidateAncestors(destDir.absolutePath)
                        invalidateMediaCaches()
                        showMessage("已提取选中内容到另一侧窗口")
                        refreshPane(dstId, silent = true)
                    },
                    onFailure = { showMessage(it.message ?: "提取失败") }
                )
            }
        )
        return
    }

    if ((srcMode is PaneMode.LocalDir || srcMode is PaneMode.LocalCategory) && dstMode is PaneMode.LocalDir) {
        val files = srcPane.localItems.filter { it.path in srcPane.selectedKeys }.map { it.file }
        if (files.isEmpty()) return
        val destDir = File(dstMode.path)
        val firstTarget = files.firstOrNull()?.let { File(destDir, it.name).absolutePath }
        clearSelection(srcId)
        TransferManager.enqueueLocalOperation(
            context = app,
            title = "${if (move) "移动" else "复制"} ${files.size} 项到另一侧",
            destinationLabel = "已${if (move) "移动" else "复制"}到 ${destDir.name}",
            locateLocalPath = firstTarget ?: destDir.absolutePath,
            block = { onProgress ->
                if (move) localRepo.moveFiles(files, destDir, conflictPolicy, onProgress)
                else localRepo.copyFiles(files, destDir, conflictPolicy, onProgress)
            },
            onFinished = { res ->
                res.fold(
                    onSuccess = {
                        if (move) {
                            RemoteSavedRegistry.purgeDeletedLocalPaths(app, files.map { it.absolutePath })
                        }
                        invalidateMediaCaches()
                        showMessage(if (move) "已移动 ${files.size} 项到另一侧" else "已复制 ${files.size} 项到另一侧")
                        refreshPane(srcId, silent = true)
                        refreshPane(dstId, silent = true)
                    },
                    onFailure = { showMessage(it.message ?: "操作失败") }
                )
            }
        )
        return
    }

    if ((srcMode is PaneMode.LocalDir || srcMode is PaneMode.LocalCategory) && dstMode is PaneMode.RemoteDir) {
        if (dstMode.peer.isVirtualShareRoot(dstMode.remotePath)) {
            showMessage("请先在另一侧进入具体共享目录再上传")
            return
        }
        val files = srcPane.localItems
            .filter { it.path in srcPane.selectedKeys }
            .map { it.file }
        if (files.isEmpty()) {
            showMessage("请选择本地文件或文件夹进行上传")
            return
        }
        clearSelection(srcId)
        for (file in files) {
            if (file.isDirectory) {
                TransferManager.enqueueUploadDirectory(
                    context = app,
                    peer = dstMode.peer,
                    remoteParentDirPath = dstMode.remotePath,
                    localDir = file,
                    credentials = dstPane.credentials,
                    conflictPolicy = conflictPolicy
                ) { res ->
                    res.fold(
                        onSuccess = {
                            if (move) {
                                viewModelScope.launch(Dispatchers.IO) {
                                    runCatching { file.deleteRecursively() }
                                    FolderTreeSizeCache.invalidateAncestors(file.absolutePath)
                                    RemoteSavedRegistry.purgeDeletedLocalPaths(app, listOf(file.absolutePath))
                                    invalidateMediaCaches()
                                    refreshPane(srcId, silent = true)
                                }
                            }
                            invalidateRemoteCache(dstMode.peer.id)
                            showMessage(if (move) "已移动文件夹 ${file.name} 到 ${dstMode.peer.deviceName}" else "已上传文件夹 ${file.name} 到 ${dstMode.peer.deviceName}")
                            refreshPane(dstId, silent = true)
                        },
                        onFailure = { err -> showMessage(err.message ?: "目录上传失败") }
                    )
                }
            } else {
                TransferManager.enqueueUpload(
                    context = app,
                    peer = dstMode.peer,
                    remoteDirPath = dstMode.remotePath,
                    localFile = file,
                    credentials = dstPane.credentials,
                    conflictPolicy = conflictPolicy
                ) { res ->
                    res.fold(
                        onSuccess = {
                            if (move) {
                                viewModelScope.launch(Dispatchers.IO) {
                                    runCatching { file.delete() }
                                    FolderTreeSizeCache.invalidateAncestors(file.absolutePath)
                                    RemoteSavedRegistry.purgeDeletedLocalPaths(app, listOf(file.absolutePath))
                                    invalidateMediaCaches()
                                    refreshPane(srcId, silent = true)
                                }
                            }
                            invalidateRemoteCache(dstMode.peer.id)
                            showMessage(if (move) "已移动 ${file.name} 到 ${dstMode.peer.deviceName}" else "已上传 ${file.name} 到 ${dstMode.peer.deviceName}")
                            refreshPane(dstId, silent = true)
                        },
                        onFailure = { err -> showMessage(err.message ?: "上传失败") }
                    )
                }
            }
        }
        return
    }

    if (srcMode is PaneMode.RemoteDir && dstMode is PaneMode.LocalDir) {
        val entries = srcPane.remoteEntries.filter { it.remotePath in srcPane.selectedKeys }
        if (entries.isEmpty()) {
            showMessage("请选择远端文件或文件夹进行下载")
            return
        }
        clearSelection(srcId)
        for (entry in entries) {
            if (entry.isDirectory) {
                TransferManager.enqueueDownloadDirectory(
                    context = app,
                    peer = srcMode.peer,
                    remoteDirPath = entry.remotePath,
                    folderName = entry.name,
                    destParentDir = File(dstMode.path),
                    credentials = srcPane.credentials,
                    conflictPolicy = conflictPolicy,
                    recordSavedRegistry = !move
                ) { res ->
                    res.fold(
                        onSuccess = {
                            invalidateMediaCaches()
                            if (move) {
                                viewModelScope.launch {
                                    runCatching {
                                        when (srcMode.peer.protocol) {
                                            RemoteProtocol.WEBDAV -> webDavClient.deleteEntry(srcMode.peer, entry.remotePath, srcPane.credentials)
                                            RemoteProtocol.SFTP -> sftpClient.deleteEntry(srcMode.peer, entry.remotePath, true, srcPane.credentials)
                                            RemoteProtocol.SMB -> smbClient.deleteEntry(srcMode.peer, entry.remotePath, true, srcPane.credentials)
                                            RemoteProtocol.NFS -> nfsClient.deleteEntry(srcMode.peer, entry.remotePath, true)
                                        }
                                    }
                                    invalidateRemoteCache(srcMode.peer.id)
                                    refreshPane(srcId, silent = true)
                                }
                            }
                            showMessage(if (move) "已移动远端文件夹 ${entry.name} 到本地" else "已下载文件夹 ${entry.name}")
                            refreshPane(dstId, silent = true)
                        },
                        onFailure = { err -> showMessage(err.message ?: "目录下载失败") }
                    )
                }
            } else {
                val destFile = File(dstMode.path, entry.name)
                TransferManager.enqueueDownload(
                    context = app,
                    peer = srcMode.peer,
                    remotePath = entry.remotePath,
                    fileName = entry.name,
                    destFile = destFile,
                    credentials = srcPane.credentials,
                    conflictPolicy = conflictPolicy,
                    remoteEntrySnapshot = entry,
                    recordSavedRegistry = !move
                ) { res ->
                    res.fold(
                        onSuccess = {
                            invalidateMediaCaches()
                            if (move) {
                                viewModelScope.launch {
                                    runCatching {
                                        when (srcMode.peer.protocol) {
                                            RemoteProtocol.WEBDAV -> webDavClient.deleteEntry(srcMode.peer, entry.remotePath, srcPane.credentials)
                                            RemoteProtocol.SFTP -> sftpClient.deleteEntry(srcMode.peer, entry.remotePath, false, srcPane.credentials)
                                            RemoteProtocol.SMB -> smbClient.deleteEntry(srcMode.peer, entry.remotePath, false, srcPane.credentials)
                                            RemoteProtocol.NFS -> nfsClient.deleteEntry(srcMode.peer, entry.remotePath, false)
                                        }
                                    }
                                    invalidateRemoteCache(srcMode.peer.id)
                                    refreshPane(srcId, silent = true)
                                }
                            }
                            showMessage(if (move) "已移动远端 ${entry.name} 到本地" else "已下载 ${entry.name}")
                            refreshPane(dstId, silent = true)
                        },
                        onFailure = { err -> showMessage(err.message ?: "下载失败") }
                    )
                }
            }
        }
        return
    }

    if (srcMode is PaneMode.RemoteDir && dstMode is PaneMode.RemoteDir) {
        if (dstMode.peer.isVirtualShareRoot(dstMode.remotePath)) {
            showMessage("请先在另一侧进入具体共享目录")
            return
        }
        val entries = srcPane.remoteEntries.filter { it.remotePath in srcPane.selectedKeys }
        if (entries.isEmpty()) return
        clearSelection(srcId)
        TransferManager.enqueueRemoteToRemote(
            context = app,
            srcPeer = srcMode.peer,
            srcCreds = srcPane.credentials,
            entries = entries,
            destPeer = dstMode.peer,
            destDirPath = dstMode.remotePath,
            destCreds = dstPane.credentials,
            isMove = move,
            conflictPolicy = conflictPolicy,
            onFinished = { res ->
                invalidateRemoteCache(srcMode.peer.id)
                invalidateRemoteCache(dstMode.peer.id)
                refreshPane(srcId, silent = true)
                refreshPane(dstId, silent = true)
                res.fold(
                    onSuccess = { count -> showMessage(if (move) "已移动 $count 项到另一侧远端" else "已复制 $count 项到另一侧远端") },
                    onFailure = { err -> showMessage(err.message ?: "跨远端传输失败") }
                )
            }
        )
        return
    }

    showMessage("请先将另一侧窗口打开为本地目录或远端存储目录")
}

fun WorkspaceViewModel.resolveSavedLocalFile(peerId: String, entry: WebDavEntry): File? {
    return RemoteSavedRegistry.resolveValidLocalFile(getApplication(), peerId, entry)
}

fun WorkspaceViewModel.defaultBlinkDownloadDir(): File = File(
    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
    "Blink"
)

internal fun WorkspaceViewModel.resolveUniqueLocalFile(dir: File, name: String): File {
    var candidate = File(dir, name)
    if (!candidate.exists()) return candidate
    val dot = name.lastIndexOf('.')
    val base = if (dot > 0) name.substring(0, dot) else name
    val ext = if (dot > 0) name.substring(dot) else ""
    var idx = 1
    while (candidate.exists()) {
        candidate = File(dir, "$base ($idx)$ext")
        idx++
    }
    return candidate
}

/**
 * Downloads one or more remote entries into `Download/Blink`, automatically registering every
 * downloaded file in `RemoteSavedRegistry` (lighting up the bottom-right saved badge!), and
 * invokes `onSaved` on the Main thread when a single file completes!
 */
fun WorkspaceViewModel.downloadRemoteEntryToDefaultDir(
    paneId: PaneId,
    entry: WebDavEntry,
    onSaved: ((File) -> Unit)? = null
) {
    val pane = _uiState.value.pane(paneId)
    val mode = pane.mode as? PaneMode.RemoteDir ?: return
    val app = getApplication<Application>()
    val destDir = defaultBlinkDownloadDir()
    if (entry.isDirectory) {
        TransferManager.enqueueDownloadDirectory(
            context = app,
            peer = mode.peer,
            remoteDirPath = entry.remotePath,
            folderName = entry.name,
            destParentDir = destDir,
            credentials = pane.credentials,
            recordSavedRegistry = true
        ) { res ->
            res.fold(
                onSuccess = { savedDir ->
                    invalidateMediaCaches()
                    showMessage("已保存文件夹到 Download/Blink/${savedDir.name}")
                },
                onFailure = { err -> showMessage(err.message ?: "目录下载失败") }
            )
        }
    } else {
        TransferManager.enqueueDownload(
            context = app,
            peer = mode.peer,
            remotePath = entry.remotePath,
            fileName = entry.name,
            destFile = File(destDir, entry.name),
            credentials = pane.credentials,
            remoteEntrySnapshot = entry,
            recordSavedRegistry = true
        ) { res ->
            res.fold(
                onSuccess = { savedFile ->
                    invalidateMediaCaches()
                    if (onSaved != null) {
                        viewModelScope.launch(Dispatchers.Main) { onSaved(savedFile) }
                    } else {
                        showMessage("已保存到 Download/Blink/${savedFile.name}")
                    }
                },
                onFailure = { err -> showMessage(err.message ?: "下载失败") }
            )
        }
    }
}

fun WorkspaceViewModel.downloadSelectedRemoteToDefaultDir(paneId: PaneId = _uiState.value.activePane) {
    val pane = _uiState.value.pane(paneId)
    if (pane.mode !is PaneMode.RemoteDir) return
    val targets = pane.remoteEntries.filter { it.remotePath in pane.selectedKeys }
    if (targets.isEmpty()) return
    clearSelection(paneId)
    for (entry in targets) {
        downloadRemoteEntryToDefaultDir(paneId, entry)
    }
}

fun WorkspaceViewModel.uploadUriToActiveRemotePane(uri: Uri) {
    val paneId = _uiState.value.activePane
    val pane = _uiState.value.pane(paneId)
    val mode = pane.mode as? PaneMode.RemoteDir ?: return
    if (mode.peer.isVirtualShareRoot(mode.remotePath)) {
        showMessage("请先进入一个具体的共享目录再上传")
        return
    }
    val app = getApplication<Application>()
    viewModelScope.launch {
        val (tempFile, displayName) = withContext(Dispatchers.IO) { copyUriToTempFile(app, uri) } ?: run {
            showMessage("无法读取所选本地文件")
            return@launch
        }
        TransferManager.enqueueUpload(
            context = app,
            peer = mode.peer,
            remoteDirPath = mode.remotePath,
            localFile = tempFile,
            credentials = pane.credentials,
            explicitRemoteName = displayName
        ) { res ->
            tempFile.delete()
            invalidateRemoteCache(mode.peer.id)
            res.fold(
                onSuccess = {
                    viewModelScope.launch(Dispatchers.Main) {
                        val targetRemote = BlinkWebDavClient.joinRemotePath(mode.remotePath, displayName)
                        showMessage("已上传：$displayName")
                        locateRemoteTarget(mode.peer, targetRemote, paneId)
                    }
                },
                onFailure = { err -> showMessage(err.message ?: "上传失败") }
            )
        }
    }
}


private fun WorkspaceViewModel.copyUriToTempFile(app: Application, uri: Uri): Pair<File, String>? {
    return runCatching {
        var name: String? = null
        app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) name = c.getString(idx)
            }
        }
        val finalName = (name ?: uri.lastPathSegment?.substringAfterLast('/') ?: "upload_${System.currentTimeMillis()}")
            .replace('/', '_').replace('\\', '_')
        val cacheDir = File(app.cacheDir, "blink_uploads").apply { mkdirs() }
        val outFile = File(cacheDir, "saf_${UUID.randomUUID().toString().take(8)}.tmp")
        app.contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(outFile).use { output -> input.copyTo(output) }
        } ?: return null
        outFile to finalName
    }.getOrNull()
}

