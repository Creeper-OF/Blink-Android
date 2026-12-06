package com.creeperof.blink.ui.workspace

import android.app.Application
import android.net.Uri
import android.os.Environment
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.creeperof.blink.data.AppSettingsStore
import com.creeperof.blink.data.AppThemeMode
import com.creeperof.blink.data.FileCategory
import com.creeperof.blink.data.LocalFileRepository
import com.creeperof.blink.data.SavedPeerStore
import com.creeperof.blink.data.SortOrder
import com.creeperof.blink.protocol.BlinkRemoteException
import com.creeperof.blink.protocol.BlinkFtpClient
import com.creeperof.blink.protocol.BlinkSftpClient
import com.creeperof.blink.protocol.BlinkWebDavClient
import com.creeperof.blink.protocol.LanDiscoveryClient
import com.creeperof.blink.protocol.LanPeer
import com.creeperof.blink.protocol.PeerCredentials
import com.creeperof.blink.protocol.RemoteProtocol
import com.creeperof.blink.protocol.WebDavEntry
import com.creeperof.blink.service.TransferManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

class WorkspaceViewModel(application: Application) : AndroidViewModel(application) {
    private val localRepo = LocalFileRepository()
    private val webDavClient = BlinkWebDavClient()
    private val sftpClient = BlinkSftpClient()
    private val ftpClient = BlinkFtpClient()
    private val peerStore = SavedPeerStore(application)
    private val settingsStore = AppSettingsStore(application)

    val internalStoragePath: String = Environment.getExternalStorageDirectory().absolutePath

    private val _uiState = MutableStateFlow(
        WorkspaceUiState(
            showSystemStorage = settingsStore.showSystemStorage,
            showHiddenFiles = settingsStore.showHiddenFiles,
            themeMode = settingsStore.themeMode,
            storageSpace = AppSettingsStore.queryStorageSpace(Environment.getExternalStorageDirectory()),
            savedPeers = peerStore.loadSavedPeers()
        )
    )
    val uiState: StateFlow<WorkspaceUiState> = _uiState.asStateFlow()

    init {
        scanLanPeers()
    }

    fun setActivePane(id: PaneId) {
        if (_uiState.value.activePane != id) {
            _uiState.update { it.copy(activePane = id, searchQuery = "") }
        }
    }

    fun toggleDualPane() {
        _uiState.update { state ->
            if (!state.isDualPane) {
                state.copy(
                    isDualPane = true,
                    rightPane = PaneState(mode = PaneMode.Home),
                    searchQuery = ""
                )
            } else {
                state.copy(
                    isDualPane = false,
                    activePane = PaneId.LEFT,
                    searchQuery = ""
                )
            }
        }
    }

    fun setShowSystemStorage(enabled: Boolean) {
        settingsStore.showSystemStorage = enabled
        _uiState.update { it.copy(showSystemStorage = enabled) }
    }

    fun setThemeMode(mode: AppThemeMode) {
        settingsStore.themeMode = mode
        _uiState.update { it.copy(themeMode = mode) }
    }

    fun setShowHiddenFiles(enabled: Boolean) {
        settingsStore.showHiddenFiles = enabled
        _uiState.update { it.copy(showHiddenFiles = enabled) }
        refreshPane(PaneId.LEFT)
        if (_uiState.value.isDualPane) refreshPane(PaneId.RIGHT)
    }

    fun setSortOrder(order: SortOrder) {
        _uiState.update { it.copy(sortOrder = order) }
        refreshPane(PaneId.LEFT)
        if (_uiState.value.isDualPane) refreshPane(PaneId.RIGHT)
    }

    fun toggleGridView() {
        _uiState.update { it.copy(isGridView = !it.isGridView) }
    }

    fun setSearchQuery(q: String) {
        _uiState.update { it.copy(searchQuery = q) }
    }

    fun refreshStorageSpace() {
        val info = AppSettingsStore.queryStorageSpace(File(internalStoragePath))
        _uiState.update { it.copy(storageSpace = info) }
    }

    // ---- Navigation ----

    fun navigateHome(paneId: PaneId = _uiState.value.activePane) {
        updatePane(paneId) { PaneState(mode = PaneMode.Home) }
        refreshStorageSpace()
    }

    fun openLocalDir(path: String, paneId: PaneId = _uiState.value.activePane) {
        setActivePane(paneId)
        updatePane(paneId) {
            it.copy(
                mode = PaneMode.LocalDir(path),
                selectedKeys = emptySet(),
                error = null,
                needsAuth = false
            )
        }
        refreshPane(paneId)
    }

    fun openCategory(category: FileCategory, paneId: PaneId = _uiState.value.activePane) {
        setActivePane(paneId)
        updatePane(paneId) {
            it.copy(
                mode = PaneMode.LocalCategory(category),
                selectedKeys = emptySet(),
                error = null,
                needsAuth = false
            )
        }
        refreshPane(paneId)
    }

    fun openRemoteHub(paneId: PaneId = _uiState.value.activePane) {
        setActivePane(paneId)
        updatePane(paneId) { PaneState(mode = PaneMode.RemoteHub) }
        scanLanPeers()
    }

    fun openCloudPlaceholder(paneId: PaneId = _uiState.value.activePane) {
        setActivePane(paneId)
        updatePane(paneId) { PaneState(mode = PaneMode.CloudPlaceholder) }
    }

    fun openRemotePeer(peer: LanPeer, remotePath: String = "/", paneId: PaneId = _uiState.value.activePane) {
        setActivePane(paneId)
        val savedCreds = peerStore.getCredentials(peer.id)
        updatePane(paneId) {
            val prevPeer = (it.mode as? PaneMode.RemoteDir)?.peer
            val creds = if (prevPeer?.id == peer.id && it.credentials != null) it.credentials else savedCreds
            it.copy(
                mode = PaneMode.RemoteDir(peer, remotePath),
                credentials = creds,
                selectedKeys = emptySet(),
                error = null,
                needsAuth = false
            )
        }
        refreshPane(paneId)
    }

    fun stepUp(paneId: PaneId = _uiState.value.activePane): Boolean {
        val pane = _uiState.value.pane(paneId)
        if (pane.isSelectionMode) {
            clearSelection(paneId)
            return true
        }
        return when (val mode = pane.mode) {
            is PaneMode.LocalDir -> {
                val parent = stepUpLocalPath(mode.path) ?: return false
                openLocalDir(parent, paneId)
                true
            }
            is PaneMode.RemoteDir -> {
                if (mode.remotePath == "/") {
                    openRemoteHub(paneId)
                } else {
                    val parent = mode.remotePath.substringBeforeLast('/', "").ifEmpty { "/" }
                    openRemotePeer(mode.peer, parent, paneId)
                }
                true
            }
            is PaneMode.LocalCategory, PaneMode.RemoteHub, PaneMode.CloudPlaceholder -> {
                navigateHome(paneId)
                true
            }
            PaneMode.Home -> false
        }
    }

    fun refreshPane(paneId: PaneId = _uiState.value.activePane) {
        val state = _uiState.value
        val pane = state.pane(paneId)
        when (val mode = pane.mode) {
            PaneMode.Home -> refreshStorageSpace()
            PaneMode.RemoteHub -> scanLanPeers()
            PaneMode.CloudPlaceholder -> Unit
            is PaneMode.LocalDir -> {
                viewModelScope.launch {
                    updatePane(paneId) { it.copy(isLoading = true, error = null) }
                    val res = runCatching {
                        localRepo.listDirectory(File(mode.path), state.showHiddenFiles, state.sortOrder)
                    }
                    res.fold(
                        onSuccess = { list ->
                            updatePane(paneId) { it.copy(localItems = list, isLoading = false, selectedKeys = emptySet()) }
                        },
                        onFailure = { err ->
                            updatePane(paneId) { it.copy(isLoading = false, error = err.message ?: "无法读取该目录（可能无权限）") }
                        }
                    )
                }
            }
            is PaneMode.LocalCategory -> {
                viewModelScope.launch {
                    updatePane(paneId) { it.copy(isLoading = true, error = null) }
                    val res = runCatching {
                        localRepo.scanByCategory(File(internalStoragePath), mode.category)
                    }
                    res.fold(
                        onSuccess = { list ->
                            updatePane(paneId) { it.copy(localItems = list, isLoading = false, selectedKeys = emptySet()) }
                        },
                        onFailure = { err ->
                            updatePane(paneId) { it.copy(isLoading = false, error = err.message ?: "扫描失败") }
                        }
                    )
                }
            }
            is PaneMode.RemoteDir -> {
                viewModelScope.launch {
                    updatePane(paneId) { it.copy(isLoading = true, error = null, needsAuth = false) }
                    val creds = _uiState.value.pane(paneId).credentials
                    val res = runCatching {
                        when (mode.peer.protocol) {
                            RemoteProtocol.WEBDAV -> webDavClient.listDirectory(mode.peer, mode.remotePath, creds)
                            RemoteProtocol.SFTP -> sftpClient.listDirectory(mode.peer, mode.remotePath, creds)
                            RemoteProtocol.FTP -> ftpClient.listDirectory(mode.peer, mode.remotePath, creds)
                        }
                    }
                    res.fold(
                        onSuccess = { list ->
                            if (creds != null) peerStore.saveCredentials(mode.peer.id, creds)
                            updatePane(paneId) { it.copy(remoteEntries = list, isLoading = false, selectedKeys = emptySet()) }
                        },
                        onFailure = { err ->
                            if (err is BlinkRemoteException.AuthRequired) {
                                updatePane(paneId) { it.copy(isLoading = false, needsAuth = true) }
                            } else {
                                updatePane(paneId) { it.copy(isLoading = false, error = err.message ?: "无法连接远端存储") }
                            }
                        }
                    )
                }
            }
        }
    }

    // ---- Saved & Discovered Peers (with priority + long-press reorder) ----

    fun scanLanPeers() {
        viewModelScope.launch {
            _uiState.update { it.copy(isScanningPeers = true) }
            val found = runCatching {
                LanDiscoveryClient.discoverPeers(getApplication(), timeoutMs = 1500)
            }.getOrDefault(emptyList())
            _uiState.update {
                it.copy(
                    discoveredPeers = found,
                    savedPeers = peerStore.loadSavedPeers(),
                    isScanningPeers = false
                )
            }
        }
    }

    fun addManualPeer(peer: LanPeer, initialCredentials: PeerCredentials? = null) {
        val updated = peerStore.savePeer(peer.copy(isManual = true))
        if (initialCredentials != null && initialCredentials.username.isNotBlank()) {
            peerStore.saveCredentials(peer.id, initialCredentials)
        }
        _uiState.update { it.copy(savedPeers = updated, message = "已添加远端存储：${peer.deviceName}") }
    }

    fun saveDiscoveredPeer(peer: LanPeer) {
        val updated = peerStore.savePeer(peer.copy(isManual = false))
        _uiState.update { it.copy(savedPeers = updated, message = "已将 ${peer.deviceName} 添加到远端存储列表") }
    }

    fun removeSavedPeer(peerId: String) {
        val updated = peerStore.removePeer(peerId)
        _uiState.update { it.copy(savedPeers = updated, message = "已移除该远端存储") }
    }

    fun moveSavedPeerUp(peerId: String) {
        val updated = peerStore.movePeer(peerId, -1)
        _uiState.update { it.copy(savedPeers = updated) }
    }

    fun moveSavedPeerDown(peerId: String) {
        val updated = peerStore.movePeer(peerId, +1)
        _uiState.update { it.copy(savedPeers = updated) }
    }

    fun pinSavedPeerToTop(peerId: String) {
        val updated = peerStore.pinPeerToTop(peerId)
        _uiState.update { it.copy(savedPeers = updated) }
    }

    fun submitCredentials(paneId: PaneId, credentials: PeerCredentials) {
        updatePane(paneId) { it.copy(credentials = credentials, needsAuth = false) }
        refreshPane(paneId)
    }

    fun dismissAuth(paneId: PaneId) {
        updatePane(paneId) { it.copy(needsAuth = false) }
    }

    // ---- Selection & File Operations ----

    fun toggleSelection(paneId: PaneId, key: String) {
        setActivePane(paneId)
        updatePane(paneId) { pane ->
            val next = pane.selectedKeys.toMutableSet()
            if (!next.add(key)) next.remove(key)
            pane.copy(selectedKeys = next)
        }
    }

    fun clearSelection(paneId: PaneId = _uiState.value.activePane) {
        updatePane(paneId) { it.copy(selectedKeys = emptySet()) }
    }

    fun createFolderInActivePane(name: String) {
        val paneId = _uiState.value.activePane
        val pane = _uiState.value.pane(paneId)
        when (val mode = pane.mode) {
            is PaneMode.LocalDir -> {
                viewModelScope.launch {
                    runCatching { localRepo.createFolder(File(mode.path), name) }.fold(
                        onSuccess = {
                            showMessage("已创建文件夹：$name")
                            refreshPane(paneId)
                        },
                        onFailure = { showMessage(it.message ?: "创建失败") }
                    )
                }
            }
            is PaneMode.RemoteDir -> {
                if (mode.peer.protocol == RemoteProtocol.WEBDAV && mode.peer.basePath.isBlank() && mode.remotePath == "/") {
                    showMessage("请先进入电脑端具体共享目录再新建文件夹")
                    return
                }
                viewModelScope.launch {
                    runCatching {
                        when (mode.peer.protocol) {
                            RemoteProtocol.WEBDAV -> webDavClient.createDirectory(mode.peer, mode.remotePath, name, pane.credentials)
                            RemoteProtocol.SFTP -> sftpClient.createDirectory(mode.peer, mode.remotePath, name, pane.credentials)
                            RemoteProtocol.FTP -> ftpClient.createDirectory(mode.peer, mode.remotePath, name, pane.credentials)
                        }
                    }.fold(
                        onSuccess = {
                            showMessage("已在远端创建文件夹：$name")
                            refreshPane(paneId)
                        },
                        onFailure = { showMessage(it.message ?: "创建失败") }
                    )
                }
            }
            else -> showMessage("当前页面不支持新建文件夹")
        }
    }

    fun renameLocalFile(target: File, newName: String, paneId: PaneId = _uiState.value.activePane) {
        viewModelScope.launch {
            runCatching { localRepo.renameFile(target, newName) }.fold(
                onSuccess = {
                    showMessage("已重命名为 $newName")
                    refreshPane(paneId)
                },
                onFailure = { showMessage(it.message ?: "重命名失败") }
            )
        }
    }

    fun deleteSelectedInActivePane(explicitLocal: List<File>? = null, explicitRemote: WebDavEntry? = null) {
        val paneId = _uiState.value.activePane
        val pane = _uiState.value.pane(paneId)
        when (val mode = pane.mode) {
            is PaneMode.LocalDir, is PaneMode.LocalCategory -> {
                val targets = explicitLocal ?: pane.localItems.filter { it.path in pane.selectedKeys }.map { it.file }
                if (targets.isEmpty()) return
                viewModelScope.launch {
                    runCatching { localRepo.deleteFiles(targets) }.fold(
                        onSuccess = {
                            showMessage("已删除 ${targets.size} 项")
                            refreshPane(paneId)
                        },
                        onFailure = { showMessage(it.message ?: "删除失败") }
                    )
                }
            }
            is PaneMode.RemoteDir -> {
                val targets = explicitRemote?.let { listOf(it) }
                    ?: pane.remoteEntries.filter { it.remotePath in pane.selectedKeys }
                if (targets.isEmpty()) return
                viewModelScope.launch {
                    var failed: String? = null
                    for (entry in targets) {
                        runCatching {
                            when (mode.peer.protocol) {
                                RemoteProtocol.WEBDAV -> webDavClient.deleteEntry(mode.peer, entry.remotePath, pane.credentials)
                                RemoteProtocol.SFTP -> sftpClient.deleteEntry(mode.peer, entry.remotePath, entry.isDirectory, pane.credentials)
                                RemoteProtocol.FTP -> ftpClient.deleteEntry(mode.peer, entry.remotePath, entry.isDirectory, pane.credentials)
                            }
                        }.onFailure { failed = it.message }
                    }
                    showMessage(failed ?: "已删除 ${targets.size} 项")
                    refreshPane(paneId)
                }
            }
            else -> Unit
        }
    }

    fun zipSelectedInActivePane(archiveName: String) {
        val paneId = _uiState.value.activePane
        val pane = _uiState.value.pane(paneId)
        val dirPath = (pane.mode as? PaneMode.LocalDir)?.path ?: return
        val targets = pane.localItems.filter { it.path in pane.selectedKeys }.map { it.file }
        if (targets.isEmpty()) return
        val finalName = if (archiveName.lowercase().endsWith(".zip")) archiveName else "$archiveName.zip"
        viewModelScope.launch {
            runCatching { localRepo.zipFiles(targets, File(dirPath, finalName)) }.fold(
                onSuccess = {
                    showMessage("已压缩为 $finalName")
                    refreshPane(paneId)
                },
                onFailure = { showMessage(it.message ?: "压缩失败") }
            )
        }
    }

    fun unzipLocalFile(zipFile: File, paneId: PaneId = _uiState.value.activePane) {
        val destDir = File(zipFile.parentFile ?: File(internalStoragePath), zipFile.nameWithoutExtension)
        viewModelScope.launch {
            runCatching { localRepo.unzipFile(zipFile, destDir) }.fold(
                onSuccess = {
                    showMessage("已解压到 ${destDir.name}")
                    refreshPane(paneId)
                },
                onFailure = { showMessage(it.message ?: "解压失败") }
            )
        }
    }

    // ---- Single-pane clipboard ----

    fun startClipboard(op: ClipboardOp) {
        val pane = _uiState.value.activePaneState
        val files = pane.localItems.filter { it.path in pane.selectedKeys }.map { it.file }
        if (files.isEmpty()) return
        _uiState.update {
            it.copy(
                clipboard = PendingClipboard(files, op),
                message = "已选择 ${files.size} 项，请进入目标目录粘贴"
            )
        }
        clearSelection(_uiState.value.activePane)
    }

    fun cancelClipboard() {
        _uiState.update { it.copy(clipboard = null) }
    }

    fun pasteClipboardToActivePane() {
        val clip = _uiState.value.clipboard ?: return
        val paneId = _uiState.value.activePane
        val destPath = (_uiState.value.pane(paneId).mode as? PaneMode.LocalDir)?.path ?: return
        viewModelScope.launch {
            runCatching {
                when (clip.op) {
                    ClipboardOp.COPY -> localRepo.copyFiles(clip.files, File(destPath))
                    ClipboardOp.MOVE -> localRepo.moveFiles(clip.files, File(destPath))
                }
            }.fold(
                onSuccess = {
                    _uiState.update { it.copy(clipboard = null, message = if (clip.op == ClipboardOp.COPY) "复制完成" else "移动完成") }
                    refreshPane(paneId)
                },
                onFailure = { showMessage(it.message ?: "粘贴失败") }
            )
        }
    }

    // ---- Dual-pane direct cross-pane Copy / Move / Upload / Download ----

    fun transferToOtherPane(move: Boolean) {
        val state = _uiState.value
        if (!state.isDualPane) return
        val srcId = state.activePane
        val dstId = srcId.opposite()
        val srcPane = state.pane(srcId)
        val dstPane = state.pane(dstId)

        val srcMode = srcPane.mode
        val dstMode = dstPane.mode

        // 1. Local -> Local
        if ((srcMode is PaneMode.LocalDir || srcMode is PaneMode.LocalCategory) && dstMode is PaneMode.LocalDir) {
            val files = srcPane.localItems.filter { it.path in srcPane.selectedKeys }.map { it.file }
            if (files.isEmpty()) return
            viewModelScope.launch {
                runCatching {
                    if (move) localRepo.moveFiles(files, File(dstMode.path))
                    else localRepo.copyFiles(files, File(dstMode.path))
                }.fold(
                    onSuccess = {
                        showMessage(if (move) "已移动 ${files.size} 项到另一侧" else "已复制 ${files.size} 项到另一侧")
                        refreshPane(srcId)
                        refreshPane(dstId)
                    },
                    onFailure = { showMessage(it.message ?: "操作失败") }
                )
            }
            return
        }

        // 2. Local -> Remote (WebDAV or SFTP)
        if ((srcMode is PaneMode.LocalDir || srcMode is PaneMode.LocalCategory) && dstMode is PaneMode.RemoteDir) {
            if (dstMode.peer.protocol == RemoteProtocol.WEBDAV && dstMode.peer.basePath.isBlank() && dstMode.remotePath == "/") {
                showMessage("请先在另一侧进入具体共享目录再上传")
                return
            }
            val files = srcPane.localItems
                .filter { it.path in srcPane.selectedKeys && !it.isDirectory }
                .map { it.file }
            if (files.isEmpty()) {
                showMessage("请选择本地文件进行上传")
                return
            }
            val app = getApplication<Application>()
            clearSelection(srcId)
            for (file in files) {
                TransferManager.enqueueUpload(
                    context = app,
                    peer = dstMode.peer,
                    remoteDirPath = dstMode.remotePath,
                    localFile = file,
                    credentials = dstPane.credentials
                ) { res ->
                    res.fold(
                        onSuccess = {
                            showMessage("已上传 ${file.name} 到 ${dstMode.peer.deviceName}")
                            refreshPane(dstId)
                        },
                        onFailure = { err -> showMessage(err.message ?: "上传失败") }
                    )
                }
            }
            return
        }

        // 3. Remote (WebDAV or SFTP) -> Local
        if (srcMode is PaneMode.RemoteDir && dstMode is PaneMode.LocalDir) {
            val entries = srcPane.remoteEntries.filter { it.remotePath in srcPane.selectedKeys && !it.isDirectory }
            if (entries.isEmpty()) {
                showMessage("请选择远端文件进行下载")
                return
            }
            val app = getApplication<Application>()
            clearSelection(srcId)
            for (entry in entries) {
                val destFile = File(dstMode.path, entry.name)
                TransferManager.enqueueDownload(
                    context = app,
                    peer = srcMode.peer,
                    remotePath = entry.remotePath,
                    fileName = entry.name,
                    destFile = destFile,
                    credentials = srcPane.credentials
                ) { res ->
                    res.fold(
                        onSuccess = {
                            showMessage("已下载 ${entry.name}")
                            refreshPane(dstId)
                        },
                        onFailure = { err -> showMessage(err.message ?: "下载失败") }
                    )
                }
            }
            return
        }

        showMessage("请先将另一侧窗口打开为本地目录或远端存储目录")
    }

    fun downloadRemoteEntryToDefaultDir(paneId: PaneId, entry: WebDavEntry) {
        val pane = _uiState.value.pane(paneId)
        val mode = pane.mode as? PaneMode.RemoteDir ?: return
        val app = getApplication<Application>()
        val destDir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            "Blink"
        )
        TransferManager.enqueueDownload(
            context = app,
            peer = mode.peer,
            remotePath = entry.remotePath,
            fileName = entry.name,
            destFile = File(destDir, entry.name),
            credentials = pane.credentials
        ) { res ->
            res.fold(
                onSuccess = { showMessage("已下载到 Download/Blink/${entry.name}") },
                onFailure = { err -> showMessage(err.message ?: "下载失败") }
            )
        }
    }

    fun uploadUriToActiveRemotePane(uri: Uri) {
        val paneId = _uiState.value.activePane
        val pane = _uiState.value.pane(paneId)
        val mode = pane.mode as? PaneMode.RemoteDir ?: return
        if (mode.peer.protocol == RemoteProtocol.WEBDAV && mode.peer.basePath.isBlank() && mode.remotePath == "/") {
            showMessage("请先进入一个具体的共享目录再上传")
            return
        }
        val app = getApplication<Application>()
        viewModelScope.launch {
            val tempFile = withContext(Dispatchers.IO) { copyUriToTempFile(app, uri) }
            if (tempFile == null) {
                showMessage("无法读取所选本地文件")
                return@launch
            }
            TransferManager.enqueueUpload(
                context = app,
                peer = mode.peer,
                remoteDirPath = mode.remotePath,
                localFile = tempFile,
                credentials = pane.credentials
            ) { res ->
                tempFile.delete()
                res.fold(
                    onSuccess = {
                        showMessage("已上传：${tempFile.name}")
                        refreshPane(paneId)
                    },
                    onFailure = { err -> showMessage(err.message ?: "上传失败") }
                )
            }
        }
    }

    fun buildRemoteMediaUrl(peer: LanPeer, entry: WebDavEntry): String =
        webDavClient.buildDavUrl(peer, entry.remotePath, isDirectory = false)

    fun buildAuthHeader(credentials: PeerCredentials?): String? =
        webDavClient.buildAuthHeader(credentials)

    fun clearMessage() {
        _uiState.update { it.copy(message = null) }
    }

    private fun showMessage(msg: String) {
        _uiState.update { it.copy(message = msg) }
    }

    private fun updatePane(id: PaneId, transform: (PaneState) -> PaneState) {
        _uiState.update { state ->
            if (id == PaneId.LEFT) state.copy(leftPane = transform(state.leftPane))
            else state.copy(rightPane = transform(state.rightPane))
        }
    }

    private fun copyUriToTempFile(app: Application, uri: Uri): File? {
        return runCatching {
            var name: String? = null
            app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) name = c.getString(idx)
                }
            }
            val finalName = name ?: uri.lastPathSegment?.substringAfterLast('/') ?: "upload_${System.currentTimeMillis()}"
            val cacheDir = File(app.cacheDir, "blink_uploads").apply { mkdirs() }
            val outFile = File(cacheDir, finalName)
            app.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(outFile).use { output -> input.copyTo(output) }
            } ?: return null
            outFile
        }.getOrNull()
    }
}
