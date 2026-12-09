package com.creeperof.blink.ui.workspace

import android.app.Application
import android.database.ContentObserver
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
import com.creeperof.blink.data.ConflictPolicy
import com.creeperof.blink.data.RemoteBookmark
import com.creeperof.blink.data.RemoteSavedRegistry
import com.creeperof.blink.data.CategoryFolderGroup
import com.creeperof.blink.data.FileCategory
import com.creeperof.blink.data.FolderViewPrefs
import com.creeperof.blink.data.ViewApplyScope
import com.creeperof.blink.data.LocalFileItem
import com.creeperof.blink.data.LocalFileRepository
import com.creeperof.blink.data.SavedPeerStore
import com.creeperof.blink.data.SortField
import com.creeperof.blink.data.SortSpec
import com.creeperof.blink.data.ViewLayoutMode
import com.creeperof.blink.data.WaterfallOrientation
import com.creeperof.blink.data.ZipArchiveBrowser
import com.creeperof.blink.data.ZipVirtualEntry
import com.creeperof.blink.ui.components.BatchRenameEntry
import com.creeperof.blink.ui.components.RemoteBatchRenameEntry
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
import com.creeperof.blink.service.TransferManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap

class WorkspaceViewModel(application: Application) : AndroidViewModel(application) {
    private val localRepo = LocalFileRepository(application)
    private val webDavClient = BlinkWebDavClient()
    private val sftpClient = BlinkSftpClient()
    private val smbClient = BlinkSmbClient()
    private val nfsClient = BlinkNfsClient()
    private val peerStore = SavedPeerStore(application)
    private val settingsStore = AppSettingsStore(application)
    private val bookmarkStore = BookmarkStore(application)

    val internalStoragePath: String = Environment.getExternalStorageDirectory().absolutePath

    private val _uiState = MutableStateFlow(
        WorkspaceUiState(
            leftPane = PaneState(mode = PaneMode.Home, viewPrefs = settingsStore.globalViewPrefs()),
            rightPane = PaneState(mode = PaneMode.Home, viewPrefs = settingsStore.globalViewPrefs()),
            homeTileOrder = settingsStore.homeTileOrder,
            showSystemStorage = settingsStore.showSystemStorage,
            showHiddenFiles = settingsStore.showHiddenFiles,
            themeMode = settingsStore.themeMode,
            viewLayoutMode = settingsStore.viewLayoutMode,
            gridColumns = settingsStore.gridColumns,
            waterfallColumns = settingsStore.waterfallColumns,
            categoryGrouped = settingsStore.categoryGrouped,
            sortSpec = settingsStore.sortSpec,
            storageSpace = AppSettingsStore.queryStorageSpace(Environment.getExternalStorageDirectory()),
            savedPeers = peerStore.loadSavedPeers(),
            bookmarks = bookmarkStore.loadBookmarks(),
            remoteBookmarks = bookmarkStore.loadRemoteBookmarks()
        )
    )
    val uiState: StateFlow<WorkspaceUiState> = _uiState.asStateFlow()

    private val mediaBucketCache = ConcurrentHashMap<FileCategory, List<CategoryFolderGroup>>()
    private val mediaFlatCache = ConcurrentHashMap<FileCategory, List<LocalFileItem>>()
    private val remoteDirCache = ConcurrentHashMap<String, Pair<Long, List<WebDavEntry>>>()

    private fun remoteCacheKey(peerId: String, remotePath: String): String = "$peerId|$remotePath"

    private fun invalidateRemoteCache(peerId: String) {
        val prefix = "$peerId|"
        remoteDirCache.keys.removeIf { it.startsWith(prefix) }
    }

    private var mediaObserverJob: Job? = null

    private val mediaObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            mediaObserverJob?.cancel()
            mediaObserverJob = viewModelScope.launch(Dispatchers.IO) {
                delay(500L)
                invalidateMediaCaches()
                prewarmMediaCategories()
            }
        }
    }

    init {
        registerMediaObservers()
        prewarmMediaCategories()
        scanLanPeers()
    }

    private fun registerMediaObservers() {
        val resolver = getApplication<Application>().contentResolver
        runCatching {
            resolver.registerContentObserver(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, mediaObserver)
            resolver.registerContentObserver(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, mediaObserver)
            resolver.registerContentObserver(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, true, mediaObserver)
        }
    }

    private fun invalidateMediaCaches() {
        mediaBucketCache.clear()
        mediaFlatCache.clear()
    }

    private fun prewarmMediaCategories() {
        val showHidden = _uiState.value.showHiddenFiles
        // Stage 1: Highest priority (Images, Videos, Audio, Download) in parallel for instant tap!
        viewModelScope.launch(Dispatchers.IO) {
            listOf(FileCategory.IMAGE, FileCategory.VIDEO, FileCategory.AUDIO).forEach { cat ->
                launch {
                    runCatching {
                        val buckets = localRepo.scanMediaCategoryBuckets(cat, showHidden = showHidden)
                        if (buckets.isNotEmpty()) mediaBucketCache[cat] = buckets
                    }
                }
            }
            launch {
                runCatching {
                    val dl = localRepo.listDirectory(File(internalStoragePath, "Download"), showHidden = showHidden)
                    if (dl.isNotEmpty()) mediaFlatCache[FileCategory.DOWNLOAD] = dl
                }
            }
        }
        // Stage 2: Secondary categories (Document, APK, Recent) after 200ms so Stage 1 never contends on MediaProvider lock
        viewModelScope.launch(Dispatchers.IO) {
            delay(200L)
            listOf(FileCategory.DOCUMENT, FileCategory.APK, FileCategory.ARCHIVE).forEach { cat ->
                runCatching {
                    val buckets = localRepo.scanMediaCategoryBuckets(cat, showHidden = showHidden)
                    if (buckets.isNotEmpty()) mediaBucketCache[cat] = buckets
                }
            }
            runCatching {
                val recent = localRepo.scanRecentFiles(File(internalStoragePath), showHidden = showHidden, maxResults = 150)
                if (recent.isNotEmpty()) mediaFlatCache[FileCategory.RECENT] = recent
            }
        }
    }

    override fun onCleared() {
        mediaObserverJob?.cancel()
        runCatching {
            getApplication<Application>().contentResolver.unregisterContentObserver(mediaObserver)
        }
        super.onCleared()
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
                    isDiffMode = false,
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

    private fun updateFocusedPaneViewPrefs(
        paneId: PaneId = _uiState.value.activePane,
        reload: Boolean = false,
        resetCategoryFolder: Boolean = false,
        transform: (FolderViewPrefs) -> FolderViewPrefs
    ) {
        val pane = _uiState.value.pane(paneId)
        val updatedPrefs = transform(pane.viewPrefs)
        settingsStore.applyViewPrefs(pane.viewScopeKey, updatedPrefs, ViewApplyScope.CURRENT_ONLY)
        updatePane(paneId) {
            it.copy(
                viewPrefs = updatedPrefs,
                openedCategoryFolderPath = if (resetCategoryFolder) null else it.openedCategoryFolderPath
            )
        }
        if (reload) refreshPane(paneId, silent = true)
    }

    fun applyActivePaneViewScope(scope: ViewApplyScope) {
        val st = _uiState.value
        val activeId = st.activePane
        val activePane = st.pane(activeId)
        val prefs = activePane.viewPrefs
        settingsStore.applyViewPrefs(activePane.viewScopeKey, prefs, scope)

        when (scope) {
            ViewApplyScope.CURRENT_ONLY -> Unit
            ViewApplyScope.CURRENT_AND_SUBFOLDERS -> {
                if (st.isDualPane) {
                    val otherId = activeId.opposite()
                    val otherPane = st.pane(otherId)
                    val resolvedOther = settingsStore.resolveViewPrefs(otherPane.viewScopeKey)
                    if (resolvedOther != otherPane.viewPrefs) {
                        updatePane(otherId) { it.copy(viewPrefs = resolvedOther) }
                        refreshPane(otherId, silent = true)
                    }
                }
                showMessage("已应用查看方式到当前及所有子文件夹")
            }
            ViewApplyScope.GLOBAL -> {
                _uiState.update {
                    it.copy(
                        viewLayoutMode = prefs.layoutMode,
                        gridColumns = prefs.gridColumns,
                        categoryGrouped = prefs.categoryGrouped,
                        sortSpec = prefs.sortSpec,
                        showHiddenFiles = prefs.showHiddenFiles,
                        leftPane = it.leftPane.copy(viewPrefs = prefs),
                        rightPane = it.rightPane.copy(viewPrefs = prefs)
                    )
                }
                refreshPane(PaneId.LEFT, silent = true)
                if (st.isDualPane) refreshPane(PaneId.RIGHT, silent = true)
                showMessage("已应用查看方式到全局")
            }
        }
    }

    fun setShowHiddenFiles(enabled: Boolean) {
        settingsStore.showHiddenFiles = enabled
        invalidateMediaCaches()
        _uiState.update {
            it.copy(
                showHiddenFiles = enabled,
                leftPane = it.leftPane.copy(viewPrefs = it.leftPane.viewPrefs.copy(showHiddenFiles = enabled)),
                rightPane = it.rightPane.copy(viewPrefs = it.rightPane.viewPrefs.copy(showHiddenFiles = enabled))
            )
        }
        prewarmMediaCategories()
        refreshPane(PaneId.LEFT, silent = true)
        if (_uiState.value.isDualPane) refreshPane(PaneId.RIGHT, silent = true)
    }

    fun toggleDiffMode() {
        _uiState.update { st ->
            if (!st.isDualPane) st.copy(isDiffMode = false)
            else st.copy(
                isDiffMode = !st.isDiffMode,
                message = if (!st.isDiffMode) "已开启双窗口差异对比（高亮独有/较新文件）" else "已关闭差异对比"
            )
        }
    }

    private fun currentEffectiveHomeOrder(): List<String> {
        val defaultOrder = listOf("main_storage", "system_root", "download", "image", "audio", "video", "document", "apk", "recent", "cloud", "remote")
        val saved = _uiState.value.homeTileOrder
        if (saved.isEmpty()) return defaultOrder
        return (saved + defaultOrder).distinct()
    }

    fun moveHomeTile(tileId: String, delta: Int) {
        val list = currentEffectiveHomeOrder().toMutableList()
        val idx = list.indexOf(tileId)
        val target = (idx + delta).coerceIn(0, list.lastIndex)
        if (idx < 0 || idx == target) return
        list.removeAt(idx)
        list.add(target, tileId)
        settingsStore.homeTileOrder = list
        _uiState.update { it.copy(homeTileOrder = list) }
    }

    fun pinHomeTileToTop(tileId: String) {
        val list = currentEffectiveHomeOrder().toMutableList()
        if (list.remove(tileId)) {
            list.add(0, tileId)
            settingsStore.homeTileOrder = list
            _uiState.update { it.copy(homeTileOrder = list, message = "已置顶该主页卡片") }
        }
    }

    fun resetHomeTileOrder() {
        settingsStore.homeTileOrder = emptyList()
        _uiState.update { it.copy(homeTileOrder = emptyList(), message = "已恢复主页卡片默认顺序") }
    }

    fun swapPanes() {
        _uiState.update { st ->
            if (!st.isDualPane) st
            else st.copy(leftPane = st.rightPane, rightPane = st.leftPane, searchQuery = "")
        }
    }

    fun setGridColumns(columns: Int) {
        val clamped = columns.coerceIn(2, 6)
        if (_uiState.value.gridColumns == clamped) return
        settingsStore.gridColumns = clamped
        _uiState.update { it.copy(gridColumns = clamped) }
    }

    fun setWaterfallColumns(columns: Int) {
        val clamped = columns.coerceIn(2, 5)
        if (_uiState.value.waterfallColumns == clamped) return
        settingsStore.waterfallColumns = clamped
        _uiState.update { it.copy(waterfallColumns = clamped) }
    }

    fun setWaterfallOrientation(orientation: WaterfallOrientation) {
        updateFocusedPaneViewPrefs(reload = false) { it.copy(waterfallOrientation = orientation) }
    }

    fun setViewLayoutMode(mode: ViewLayoutMode) {
        updateFocusedPaneViewPrefs(reload = false) { it.copy(layoutMode = mode) }
    }

    fun setCategoryGrouped(grouped: Boolean) {
        updateFocusedPaneViewPrefs(reload = true, resetCategoryFolder = true) { it.copy(categoryGrouped = grouped) }
    }

    fun setSortSpec(spec: SortSpec) {
        updateFocusedPaneViewPrefs(reload = true) { it.copy(sortSpec = spec) }
    }

    fun setSearchQuery(q: String) {
        _uiState.update { it.copy(searchQuery = q) }
        triggerRecursiveSearchIfNeeded()
    }

    fun setSearchRecursive(enabled: Boolean) {
        _uiState.update {
            it.copy(
                searchRecursive = enabled,
                recursiveSearchResults = if (!enabled) null else it.recursiveSearchResults,
                remoteRecursiveSearchResults = if (!enabled) null else it.remoteRecursiveSearchResults
            )
        }
        triggerRecursiveSearchIfNeeded()
    }

    private fun triggerRecursiveSearchIfNeeded() {
        val st = _uiState.value
        if (!st.searchRecursive || st.searchQuery.isBlank()) {
            _uiState.update { it.copy(recursiveSearchResults = null, remoteRecursiveSearchResults = null) }
            return
        }
        val q = st.searchQuery.trim()
        val hidden = st.showHiddenFiles
        when (val mode = st.activePaneState.mode) {
            is PaneMode.LocalDir -> {
                viewModelScope.launch {
                    val results = localRepo.searchRecursive(File(mode.path), q, showHidden = hidden)
                    if (_uiState.value.searchQuery.trim() == q && _uiState.value.searchRecursive) {
                        _uiState.update { it.copy(recursiveSearchResults = results, remoteRecursiveSearchResults = null) }
                    }
                }
            }
            is PaneMode.RemoteDir -> {
                val creds = st.activePaneState.credentials
                viewModelScope.launch(Dispatchers.IO) {
                    val qLower = q.lowercase()
                    val queue = ArrayDeque<String>()
                    queue.add(mode.remotePath)
                    val visited = HashSet<String>()
                    val matches = mutableListOf<WebDavEntry>()
                    var scannedDirs = 0
                    while (queue.isNotEmpty() && scannedDirs < 40 && matches.size < 500) {
                        if (_uiState.value.searchQuery.trim() != q || !_uiState.value.searchRecursive) return@launch
                        val cur = queue.removeFirst()
                        if (!visited.add(cur)) continue
                        scannedDirs++
                        val entries = runCatching {
                            when (mode.peer.protocol) {
                                RemoteProtocol.WEBDAV -> webDavClient.listDirectory(mode.peer, cur, creds)
                                RemoteProtocol.SFTP -> sftpClient.listDirectory(mode.peer, cur, creds)
                                RemoteProtocol.SMB -> smbClient.listDirectory(mode.peer, cur, creds)
                                RemoteProtocol.NFS -> nfsClient.listDirectory(mode.peer, cur)
                            }
                        }.getOrDefault(emptyList())
                        for (e in entries) {
                            if (!hidden && e.name.startsWith(".")) continue
                            if (e.name.lowercase().contains(qLower)) {
                                matches += e
                            }
                            if (e.isDirectory && visited.size + queue.size < 60) {
                                queue.add(e.remotePath)
                            }
                        }
                    }
                    if (_uiState.value.searchQuery.trim() == q && _uiState.value.searchRecursive) {
                        _uiState.update { it.copy(remoteRecursiveSearchResults = matches, recursiveSearchResults = null) }
                    }
                }
            }
            else -> Unit
        }
    }

    fun bookmarkActiveDir() {
        when (val mode = _uiState.value.activePaneState.mode) {
            is PaneMode.LocalDir -> {
                val updated = bookmarkStore.addBookmark(mode.path)
                _uiState.update { it.copy(bookmarks = updated, message = "已收藏目录：${File(mode.path).name.ifEmpty { mode.path }}") }
            }
            is PaneMode.RemoteDir -> {
                val updated = bookmarkStore.addRemoteBookmark(
                    peerId = mode.peer.id,
                    peerName = mode.peer.deviceName,
                    protocol = mode.peer.protocol,
                    remotePath = mode.remotePath
                )
                _uiState.update { it.copy(remoteBookmarks = updated, message = "已收藏远端目录：${mode.remotePath}") }
            }
            else -> showMessage("当前页面不支持收藏")
        }
    }

    fun removeBookmark(path: String) {
        val updated = bookmarkStore.removeBookmark(path)
        _uiState.update { it.copy(bookmarks = updated, message = "已移除书签") }
    }

    fun removeRemoteBookmark(peerId: String, remotePath: String) {
        val updated = bookmarkStore.removeRemoteBookmark(peerId, remotePath)
        _uiState.update { it.copy(remoteBookmarks = updated, message = "已移除远端书签") }
    }

    fun openRemoteBookmark(bm: RemoteBookmark, paneId: PaneId = _uiState.value.activePane) {
        val peer = _uiState.value.savedPeers.firstOrNull { it.id == bm.peerId }
            ?: _uiState.value.discoveredPeers.firstOrNull { it.id == bm.peerId }
        if (peer == null) {
            showMessage("未找到已保存的远端设备：${bm.peerName}")
            return
        }
        openRemotePeer(peer, bm.remotePath, paneId = paneId, fromHub = false)
    }

    fun jumpToPath(rawInput: String, paneId: PaneId = _uiState.value.activePane) {
        val input = rawInput.trim()
        if (input.isEmpty()) return
        val mode = _uiState.value.pane(paneId).mode
        when (mode) {
            is PaneMode.RemoteDir -> {
                val normalized = if (input.startsWith("/")) input else "/$input"
                openRemotePeer(mode.peer, normalized, paneId = paneId, fromHub = mode.fromHub)
            }
            else -> {
                val target = File(input)
                when {
                    target.exists() && target.isDirectory -> openLocalDir(target.absolutePath, paneId)
                    target.exists() && target.isFile -> {
                        val parent = target.parentFile
                        if (parent != null && parent.isDirectory) {
                            openLocalDir(parent.absolutePath, paneId)
                            showMessage("已跳转到文件所在目录：${parent.absolutePath}")
                        } else {
                            showMessage("目标不是有效目录")
                        }
                    }
                    else -> showMessage("目录不存在：$input")
                }
            }
        }
    }

    fun getSavedPeerCredentials(peerId: String): PeerCredentials? = peerStore.getCredentials(peerId)

    fun updateSavedPeer(oldPeerId: String, updatedPeer: LanPeer, creds: PeerCredentials?) {
        val list = peerStore.replacePeerInPlace(oldPeerId, updatedPeer)
        if (oldPeerId != updatedPeer.id) {
            peerStore.migrateCredentials(oldPeerId, updatedPeer.id)
            bookmarkStore.migrateRemotePeerId(oldPeerId, updatedPeer.id)
            RemoteSavedRegistry.migratePeerId(getApplication(), oldPeerId, updatedPeer.id)
        }
        if (creds != null && creds.username.isNotBlank()) {
            peerStore.saveCredentials(updatedPeer.id, creds)
        }
        _uiState.update {
            it.copy(
                savedPeers = list,
                remoteBookmarks = bookmarkStore.loadRemoteBookmarks(),
                message = "已更新远端存储：${updatedPeer.deviceName}"
            )
        }
    }

    fun refreshStorageSpace() {
        val info = AppSettingsStore.queryStorageSpace(File(internalStoragePath))
        val extVols = AppSettingsStore.queryExternalVolumes(getApplication())
        _uiState.update { it.copy(storageSpace = info, externalVolumes = extVols) }
    }

    // ---- Navigation ----

    fun navigateHome(paneId: PaneId = _uiState.value.activePane) {
        updatePane(paneId) { PaneState(mode = PaneMode.Home) }
        refreshStorageSpace()
    }

    fun openLocalDir(path: String, paneId: PaneId = _uiState.value.activePane) {
        setActivePane(paneId)
        val scopeKey = "local:${path.trimEnd('/').ifEmpty { "/" }}"
        val resolved = settingsStore.resolveViewPrefs(scopeKey)
        updatePane(paneId) {
            it.copy(
                mode = PaneMode.LocalDir(path),
                openedCategoryFolderPath = null,
                selectedKeys = emptySet(),
                error = null,
                needsAuth = false,
                viewPrefs = resolved
            )
        }
        refreshPane(paneId)
    }

    fun openZipArchive(zipPath: String, innerPath: String = "", paneId: PaneId = _uiState.value.activePane) {
        setActivePane(paneId)
        updatePane(paneId) {
            it.copy(
                mode = PaneMode.LocalZip(zipPath, innerPath),
                openedCategoryFolderPath = null,
                selectedKeys = emptySet(),
                error = null,
                needsAuth = false
            )
        }
        refreshPane(paneId)
    }

    suspend fun extractZipEntryToCache(zipPath: String, entry: ZipVirtualEntry): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val cacheRoot = File(getApplication<Application>().cacheDir, "blink_zip_preview").apply { mkdirs() }
            val safeKey = "${zipPath}_${entry.entryPath}".hashCode().toUInt().toString(16)
            val dest = File(cacheRoot, "${safeKey}_${entry.name}")
            ZipArchiveBrowser.extractEntryToFile(File(zipPath), entry.entryPath, dest)
        }
    }

    fun extractSelectedZipEntries(paneId: PaneId = _uiState.value.activePane) {
        val pane = _uiState.value.pane(paneId)
        val mode = pane.mode as? PaneMode.LocalZip ?: return
        val selected = pane.selectedKeys
        if (selected.isEmpty()) return
        val zipFile = File(mode.zipPath)
        val destDir = File(zipFile.parentFile ?: File(internalStoragePath), zipFile.nameWithoutExtension)
        viewModelScope.launch {
            runCatching { ZipArchiveBrowser.extractSelectedEntries(zipFile, selected, destDir) }.fold(
                onSuccess = { count ->
                    clearSelection(paneId)
                    showMessage("已提取 $count 个文件到 ${destDir.name}/")
                },
                onFailure = { showMessage(it.message ?: "提取失败") }
            )
        }
    }

    fun openCategory(category: FileCategory, paneId: PaneId = _uiState.value.activePane) {
        setActivePane(paneId)
        val resolved = settingsStore.resolveViewPrefs("cat:${category.name}")
        updatePane(paneId) {
            it.copy(
                mode = PaneMode.LocalCategory(category),
                openedCategoryFolderPath = null,
                selectedKeys = emptySet(),
                error = null,
                needsAuth = false,
                viewPrefs = resolved
            )
        }
        refreshPane(paneId)
    }

    fun openCategoryFolder(folderPath: String, paneId: PaneId = _uiState.value.activePane) {
        setActivePane(paneId)
        val state = _uiState.value
        val pane = state.pane(paneId)
        val group = pane.categoryGroups.firstOrNull { it.folderPath == folderPath }
        val category = (pane.mode as? PaneMode.LocalCategory)?.category

        if (group != null && group.items.isNotEmpty()) {
            updatePane(paneId) {
                it.copy(
                    openedCategoryFolderPath = folderPath,
                    localItems = LocalFileRepository.sortItems(group.items, pane.viewPrefs.sortSpec),
                    isLoading = false,
                    selectedKeys = emptySet()
                )
            }
            return
        }

        // Fast on-demand MediaStore single-bucket query
        updatePane(paneId) {
            it.copy(
                openedCategoryFolderPath = folderPath,
                localItems = emptyList(),
                isLoading = true,
                selectedKeys = emptySet(),
                error = null
            )
        }
        if (category != null) {
            viewModelScope.launch {
                val res = runCatching {
                    localRepo.scanMediaBucketItems(
                        category = category,
                        bucketId = group?.bucketId,
                        folderPath = folderPath,
                        sortSpec = state.sortSpec
                    )
                }
                res.fold(
                    onSuccess = { items ->
                        updatePane(paneId) {
                            if (it.openedCategoryFolderPath == folderPath) {
                                it.copy(localItems = items, isLoading = false, selectedKeys = emptySet())
                            } else it
                        }
                    },
                    onFailure = { err ->
                        updatePane(paneId) { it.copy(isLoading = false, error = err.message ?: "无法读取相册") }
                    }
                )
            }
        }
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

    fun openRemotePeer(peer: LanPeer, remotePath: String = "/", paneId: PaneId = _uiState.value.activePane, fromHub: Boolean = false) {
        setActivePane(paneId)
        val savedCreds = peerStore.getCredentials(peer.id)
        updatePane(paneId) {
            val prevPeer = (it.mode as? PaneMode.RemoteDir)?.peer
            val creds = if (prevPeer?.id == peer.id && it.credentials != null) it.credentials else savedCreds
            val scopeKey = "remote:${peer.id}:${remotePath.trimEnd('/').ifEmpty { "/" }}"
            it.copy(
                mode = PaneMode.RemoteDir(peer, remotePath, fromHub = fromHub),
                credentials = creds,
                selectedKeys = emptySet(),
                error = null,
                needsAuth = false,
                viewPrefs = settingsStore.resolveViewPrefs(scopeKey)
            )
        }
        refreshPane(paneId)
    }

    /**
     * Exact File Manager+ / MT hybrid Back/Up navigation:
     * - LocalDir: /storage/emulated/0 -> /storage/emulated -> /storage -> / -> Home
     * - RemoteDir: /a/b -> /a -> / -> Home (never exits app!)
     * - LocalCategory: inside folder -> category groups -> Home
     */
    fun stepUp(paneId: PaneId = _uiState.value.activePane): Boolean {
        val pane = _uiState.value.pane(paneId)
        if (pane.isSelectionMode) {
            clearSelection(paneId)
            return true
        }
        return when (val mode = pane.mode) {
            is PaneMode.LocalDir -> {
                val parent = stepUpLocalPath(mode.path)
                if (parent != null) {
                    openLocalDir(parent, paneId)
                } else {
                    navigateHome(paneId)
                }
                true
            }
            is PaneMode.RemoteDir -> {
                if (mode.remotePath == "/") {
                    if (mode.fromHub) openRemoteHub(paneId) else navigateHome(paneId)
                } else {
                    val parent = mode.remotePath.substringBeforeLast('/', "").ifEmpty { "/" }
                    openRemotePeer(mode.peer, parent, paneId, fromHub = mode.fromHub)
                }
                true
            }
            is PaneMode.LocalZip -> {
                val up = ZipArchiveBrowser.stepUpInnerDir(mode.innerPath)
                if (up != null) {
                    openZipArchive(mode.zipPath, up, paneId)
                } else {
                    val parentDir = File(mode.zipPath).parentFile?.absolutePath ?: internalStoragePath
                    openLocalDir(parentDir, paneId)
                }
                true
            }
            is PaneMode.LocalCategory -> {
                if (pane.openedCategoryFolderPath != null) {
                    updatePane(paneId) { it.copy(openedCategoryFolderPath = null, selectedKeys = emptySet()) }
                    refreshPane(paneId)
                } else {
                    navigateHome(paneId)
                }
                true
            }
            PaneMode.RemoteHub, PaneMode.CloudPlaceholder -> {
                navigateHome(paneId)
                true
            }
            PaneMode.Home -> false
        }
    }

    fun refreshPane(paneId: PaneId = _uiState.value.activePane, silent: Boolean = false) {
        val state = _uiState.value
        val pane = state.pane(paneId)
        when (val mode = pane.mode) {
            PaneMode.Home -> refreshStorageSpace()
            PaneMode.RemoteHub -> scanLanPeers()
            PaneMode.CloudPlaceholder -> Unit
            is PaneMode.LocalDir -> {
                viewModelScope.launch {
                    if (!silent || pane.localItems.isEmpty()) {
                        updatePane(paneId) { it.copy(isLoading = true, error = null) }
                    }
                    val res = runCatching {
                        localRepo.listDirectory(File(mode.path), state.showHiddenFiles, pane.viewPrefs.sortSpec)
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
                val panePrefs = pane.viewPrefs
                val isFastIndexedGroupable = mode.category != FileCategory.RECENT &&
                    mode.category != FileCategory.DOWNLOAD
                val isFastMedia = true
                val openedFolder = pane.openedCategoryFolderPath

                if (isFastIndexedGroupable && panePrefs.categoryGrouped && openedFolder == null) {
                    val cachedBuckets = mediaBucketCache[mode.category]
                    if (!cachedBuckets.isNullOrEmpty()) {
                        updatePane(paneId) {
                            it.copy(
                                categoryGroups = cachedBuckets,
                                isLoading = false,
                                error = null,
                                selectedKeys = emptySet()
                            )
                        }
                    } else if (!silent || pane.categoryGroups.isEmpty()) {
                        updatePane(paneId) { it.copy(isLoading = true, error = null) }
                    }
                    viewModelScope.launch {
                        val res = runCatching {
                            val buckets = localRepo.scanMediaCategoryBuckets(mode.category, showHidden = state.showHiddenFiles)
                            if (buckets.isNotEmpty()) {
                                mediaBucketCache[mode.category] = buckets
                                buckets
                            } else {
                                val fallback = localRepo.scanByCategory(
                                    rootDir = File(internalStoragePath),
                                    category = mode.category,
                                    showHidden = false,
                                    sortSpec = state.sortSpec
                                )
                                LocalFileRepository.groupByParentFolder(fallback)
                            }
                        }
                        res.fold(
                            onSuccess = { groups ->
                                updatePane(paneId) {
                                    if (it.mode == mode && it.openedCategoryFolderPath == null) {
                                        it.copy(categoryGroups = groups, isLoading = false, selectedKeys = emptySet())
                                    } else it
                                }
                            },
                            onFailure = { err ->
                                if (cachedBuckets.isNullOrEmpty()) {
                                    updatePane(paneId) { it.copy(isLoading = false, error = err.message ?: "扫描失败") }
                                }
                            }
                        )
                    }
                    return
                }

                if (isFastIndexedGroupable && openedFolder != null) {
                    val group = pane.categoryGroups.firstOrNull { it.folderPath == openedFolder }
                        ?: mediaBucketCache[mode.category]?.firstOrNull { it.folderPath == openedFolder }
                    if (group != null && group.items.isNotEmpty()) {
                        updatePane(paneId) {
                            it.copy(
                                localItems = LocalFileRepository.sortItems(group.items, state.sortSpec),
                                isLoading = false,
                                error = null,
                                selectedKeys = emptySet()
                            )
                        }
                        return
                    }
                    viewModelScope.launch {
                        if (pane.localItems.isEmpty()) {
                            updatePane(paneId) { it.copy(isLoading = true, error = null) }
                        }
                        val res = runCatching {
                            localRepo.scanMediaBucketItems(
                                category = mode.category,
                                bucketId = group?.bucketId,
                                folderPath = openedFolder,
                                sortSpec = panePrefs.sortSpec,
                                showHidden = state.showHiddenFiles
                            )
                        }
                        res.fold(
                            onSuccess = { items ->
                                updatePane(paneId) {
                                    if (it.mode == mode && it.openedCategoryFolderPath == openedFolder) {
                                        it.copy(localItems = items, isLoading = false, selectedKeys = emptySet())
                                    } else it
                                }
                            },
                            onFailure = { err ->
                                updatePane(paneId) { it.copy(isLoading = false, error = err.message ?: "扫描失败") }
                            }
                        )
                    }
                    return
                }

                val cachedFlat = if (!panePrefs.categoryGrouped || mode.category == FileCategory.RECENT || mode.category == FileCategory.DOWNLOAD) mediaFlatCache[mode.category] else null
                if (!cachedFlat.isNullOrEmpty()) {
                    updatePane(paneId) {
                        it.copy(
                            localItems = LocalFileRepository.sortItems(cachedFlat, panePrefs.sortSpec),
                            isLoading = false,
                            error = null,
                            selectedKeys = emptySet()
                        )
                    }
                } else if (!silent || pane.localItems.isEmpty()) {
                    updatePane(paneId) { it.copy(isLoading = true, error = null) }
                }

                viewModelScope.launch {
                    val effectiveSort = if (!panePrefs.categoryGrouped && mode.category == FileCategory.RECENT) {
                        SortSpec(SortField.TIME, ascending = false)
                    } else {
                        state.sortSpec
                    }
                    val res = runCatching {
                        localRepo.scanByCategory(
                            rootDir = File(internalStoragePath),
                            category = mode.category,
                            showHidden = state.showHiddenFiles,
                            sortSpec = effectiveSort
                        )
                    }
                    res.fold(
                        onSuccess = { list ->
                            if (isFastMedia) {
                                mediaFlatCache[mode.category] = list
                            }
                            val groups = LocalFileRepository.groupByParentFolder(list)
                            val curOpened = _uiState.value.pane(paneId).openedCategoryFolderPath
                            val visibleList = if (curOpened != null) {
                                LocalFileRepository.sortItems(
                                    groups.firstOrNull { it.folderPath == curOpened }?.items.orEmpty(),
                                    state.sortSpec
                                )
                            } else {
                                list
                            }
                            updatePane(paneId) {
                                if (it.mode == mode) {
                                    it.copy(
                                        localItems = visibleList,
                                        categoryGroups = groups,
                                        isLoading = false,
                                        selectedKeys = emptySet()
                                    )
                                } else it
                            }
                        },
                        onFailure = { err ->
                            if (cachedFlat.isNullOrEmpty()) {
                                updatePane(paneId) { it.copy(isLoading = false, error = err.message ?: "扫描失败") }
                            }
                        }
                    )
                }
            }
            is PaneMode.LocalZip -> {
                viewModelScope.launch {
                    if (!silent || pane.zipEntries.isEmpty()) {
                        updatePane(paneId) { it.copy(isLoading = true, error = null) }
                    }
                    val res = runCatching { ZipArchiveBrowser.listZipDirectory(File(mode.zipPath), mode.innerPath) }
                    res.fold(
                        onSuccess = { list ->
                            updatePane(paneId) {
                                if (it.mode == mode) {
                                    it.copy(zipEntries = list, isLoading = false, error = null, selectedKeys = emptySet())
                                } else it
                            }
                        },
                        onFailure = { err ->
                            updatePane(paneId) { it.copy(isLoading = false, error = err.message ?: "无法读取压缩包") }
                        }
                    )
                }
            }
            is PaneMode.RemoteDir -> {
                val cacheKey = remoteCacheKey(mode.peer.id, mode.remotePath)
                val cached = remoteDirCache[cacheKey]
                val hasFreshCache = cached != null && (System.currentTimeMillis() - cached.first) <= 30_000L
                if (hasFreshCache) {
                    updatePane(paneId) {
                        it.copy(
                            remoteEntries = filterAndSortRemoteEntries(cached!!.second, pane.viewPrefs),
                            isLoading = false,
                            error = null,
                            needsAuth = false
                        )
                    }
                } else if (!silent || pane.remoteEntries.isEmpty()) {
                    updatePane(paneId) { it.copy(isLoading = true, error = null, needsAuth = false) }
                }

                viewModelScope.launch {
                    val creds = _uiState.value.pane(paneId).credentials
                    val res = runCatching {
                        withTimeout(15_000L) {
                            when (mode.peer.protocol) {
                                RemoteProtocol.WEBDAV -> webDavClient.listDirectory(mode.peer, mode.remotePath, creds)
                                RemoteProtocol.SFTP -> sftpClient.listDirectory(mode.peer, mode.remotePath, creds)
                                RemoteProtocol.SMB -> smbClient.listDirectory(mode.peer, mode.remotePath, creds)
                                RemoteProtocol.NFS -> nfsClient.listDirectory(mode.peer, mode.remotePath)
                            }
                        }
                    }
                    res.fold(
                        onSuccess = { list ->
                            if (creds != null) peerStore.saveCredentials(mode.peer.id, creds)
                            remoteDirCache[cacheKey] = System.currentTimeMillis() to list
                            updatePane(paneId) {
                                if (it.mode == mode) {
                                    it.copy(
                                        remoteEntries = filterAndSortRemoteEntries(list, it.viewPrefs),
                                        isLoading = false,
                                        error = null,
                                        selectedKeys = emptySet()
                                    )
                                } else it
                            }
                        },
                        onFailure = { err ->
                            if (err is BlinkRemoteException.AuthRequired) {
                                updatePane(paneId) { it.copy(isLoading = false, needsAuth = true) }
                            } else if (!hasFreshCache) {
                                val friendly = if (err is kotlinx.coroutines.TimeoutCancellationException) {
                                    "远端主机响应超时（15 秒），请检查局域网或主机状态"
                                } else {
                                    err.message ?: "无法连接远端存储"
                                }
                                updatePane(paneId) { it.copy(isLoading = false, error = friendly) }
                            }
                        }
                    )
                }
            }
        }
    }

    private fun filterAndSortRemoteEntries(entries: List<WebDavEntry>, prefs: FolderViewPrefs): List<WebDavEntry> {
        val showHidden = _uiState.value.showHiddenFiles
        val visible = if (showHidden) entries else entries.filterNot { it.name.startsWith(".") }
        return sortRemoteEntries(visible, prefs.sortSpec)
    }

    private fun sortRemoteEntries(entries: List<WebDavEntry>, spec: SortSpec): List<WebDavEntry> {
        val inner: Comparator<WebDavEntry> = when (spec.field) {
            SortField.NAME -> compareBy { it.name.lowercase() }
            SortField.SIZE -> compareBy<WebDavEntry> { it.sizeBytes }.thenBy { it.name.lowercase() }
            SortField.TIME -> compareBy<WebDavEntry> { it.lastModified }.thenBy { it.name.lowercase() }
            SortField.TYPE -> compareBy<WebDavEntry> { it.extension }.thenBy { it.name.lowercase() }
        }
        val directed = if (spec.ascending) inner else inner.reversed()
        return entries.sortedWith(compareByDescending<WebDavEntry> { it.isDirectory }.then(directed))
    }

    // ---- Saved & Discovered Peers ----

    fun scanLanPeers() {
        viewModelScope.launch {
            _uiState.update { it.copy(isScanningPeers = true) }
            val found = runCatching {
                LanDiscoveryClient.discoverPeers(getApplication(), timeoutMs = 1500)
            }.getOrDefault(emptyList())
            val currentSaved = peerStore.loadSavedPeers()
            val (reconciled, migrations) = SavedPeerStore.reconcileDiscoveredPeers(currentSaved, found)
            if (reconciled != currentSaved) {
                peerStore.persistAllPeers(reconciled)
                for ((oldId, newId) in migrations) {
                    peerStore.migrateCredentials(oldId, newId)
                    bookmarkStore.migrateRemotePeerId(oldId, newId)
                    RemoteSavedRegistry.migratePeerId(getApplication(), oldId, newId)
                }
            }
            _uiState.update {
                it.copy(
                    discoveredPeers = found,
                    savedPeers = peerStore.loadSavedPeers(),
                    bookmarks = bookmarkStore.loadBookmarks(),
                    remoteBookmarks = bookmarkStore.loadRemoteBookmarks(),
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
        _uiState.update { it.copy(savedPeers = peerStore.movePeer(peerId, -1)) }
    }

    fun moveSavedPeerDown(peerId: String) {
        _uiState.update { it.copy(savedPeers = peerStore.movePeer(peerId, +1)) }
    }

    fun pinSavedPeerToTop(peerId: String) {
        _uiState.update { it.copy(savedPeers = peerStore.pinPeerToTop(peerId)) }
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

    fun setSelectedKeys(paneId: PaneId, keys: Set<String>) {
        setActivePane(paneId)
        updatePane(paneId) { pane ->
            if (pane.selectedKeys == keys) pane else pane.copy(selectedKeys = keys)
        }
    }

    fun clearSelection(paneId: PaneId = _uiState.value.activePane) {
        updatePane(paneId) { it.copy(selectedKeys = emptySet()) }
    }

    fun selectAllInActivePane() {
        val paneId = _uiState.value.activePane
        val pane = _uiState.value.pane(paneId)
        val allKeys: Set<String> = when (pane.mode) {
            is PaneMode.LocalDir, is PaneMode.LocalCategory -> pane.localItems.map { it.path }.toSet()
            is PaneMode.LocalZip -> pane.zipEntries.map { it.entryPath }.toSet()
            is PaneMode.RemoteDir -> pane.remoteEntries.map { it.remotePath }.toSet()
            else -> emptySet()
        }
        if (allKeys.isNotEmpty()) {
            updatePane(paneId) { it.copy(selectedKeys = allKeys) }
        }
    }

    fun invertSelectionInActivePane() {
        val paneId = _uiState.value.activePane
        val pane = _uiState.value.pane(paneId)
        val allKeys: Set<String> = when (pane.mode) {
            is PaneMode.LocalDir, is PaneMode.LocalCategory -> pane.localItems.map { it.path }.toSet()
            is PaneMode.LocalZip -> pane.zipEntries.map { it.entryPath }.toSet()
            is PaneMode.RemoteDir -> pane.remoteEntries.map { it.remotePath }.toSet()
            else -> emptySet()
        }
        if (allKeys.isNotEmpty()) {
            updatePane(paneId) { it.copy(selectedKeys = allKeys - it.selectedKeys) }
        }
    }

    fun batchRenameLocalFiles(plan: List<BatchRenameEntry>, paneId: PaneId = _uiState.value.activePane) {
        viewModelScope.launch {
            var renamedCount = 0
            val renamedMap = HashMap<String, LocalFileItem>()
            runCatching {
                for (entry in plan) {
                    if (entry.newName == entry.source.name) continue
                    val renamed = localRepo.renameFile(entry.source, entry.newName)
                    renamedMap[entry.source.absolutePath] = LocalFileItem.fromFile(renamed)
                    renamedCount++
                }
            }.fold(
                onSuccess = {
                    invalidateMediaCaches()
                    updatePane(paneId) { pane ->
                        val replaced = pane.localItems.map { renamedMap[it.path] ?: it }
                        pane.copy(
                            localItems = LocalFileRepository.sortItems(replaced, pane.viewPrefs.sortSpec),
                            selectedKeys = emptySet()
                        )
                    }
                    showMessage("已批量重命名 $renamedCount 项")
                    refreshPane(paneId, silent = true)
                },
                onFailure = { err ->
                    showMessage("批量重命名中断（已完成 $renamedCount 项）：${err.message}")
                    refreshPane(paneId, silent = true)
                }
            )
        }
    }


    fun batchRenameRemoteEntries(plan: List<RemoteBatchRenameEntry>, paneId: PaneId = _uiState.value.activePane) {
        val pane = _uiState.value.pane(paneId)
        val mode = pane.mode as? PaneMode.RemoteDir ?: return
        viewModelScope.launch {
            var renamedCount = 0
            var failedCount = 0
            for (item in plan) {
                if (item.newName == item.source.name) continue
                val res = runCatching {
                    when (mode.peer.protocol) {
                        RemoteProtocol.WEBDAV -> webDavClient.renameEntry(mode.peer, item.source.remotePath, item.newName, item.source.isDirectory, pane.credentials)
                        RemoteProtocol.SFTP -> sftpClient.renameEntry(mode.peer, item.source.remotePath, item.newName, pane.credentials)
                        RemoteProtocol.SMB -> smbClient.renameEntry(mode.peer, item.source.remotePath, item.newName, item.source.isDirectory, pane.credentials)
                        RemoteProtocol.NFS -> nfsClient.renameEntry(mode.peer, item.source.remotePath, item.newName)
                    }
                }
                if (res.isSuccess) renamedCount++ else failedCount++
            }
            invalidateRemoteCache(mode.peer.id)
            clearSelection(paneId)
            refreshPane(paneId, silent = true)
            showMessage(
                if (failedCount == 0) "已批量重命名远端 $renamedCount 项"
                else "远端重命名完成：成功 $renamedCount 项，失败 $failedCount 项"
            )
        }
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
                            refreshPane(paneId, silent = true)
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
                            RemoteProtocol.SMB -> smbClient.createDirectory(mode.peer, mode.remotePath, name, pane.credentials)
                            RemoteProtocol.NFS -> nfsClient.createDirectory(mode.peer, mode.remotePath, name)
                        }
                    }.fold(
                        onSuccess = {
                            invalidateRemoteCache(mode.peer.id)
                            showMessage("已在远端创建文件夹：$name")
                            refreshPane(paneId, silent = true)
                        },
                        onFailure = { showMessage(it.message ?: "创建失败") }
                    )
                }
            }
            else -> showMessage("当前页面不支持新建文件夹")
        }
    }

    fun createFileInActivePane(name: String) {
        val paneId = _uiState.value.activePane
        val pane = _uiState.value.pane(paneId)
        val clean = name.trim().replace('/', '_').replace('\\', '_')
        if (clean.isEmpty() || clean == "." || clean == "..") {
            showMessage("文件名称不合法")
            return
        }
        when (val mode = pane.mode) {
            is PaneMode.LocalDir -> {
                viewModelScope.launch {
                    runCatching { localRepo.createFile(File(mode.path), clean) }.fold(
                        onSuccess = {
                            showMessage("已创建文件：$clean")
                            refreshPane(paneId, silent = true)
                        },
                        onFailure = { showMessage(it.message ?: "创建文件失败") }
                    )
                }
            }
            is PaneMode.RemoteDir -> {
                if (mode.peer.protocol == RemoteProtocol.WEBDAV && mode.peer.basePath.isBlank() && mode.remotePath == "/") {
                    showMessage("请先进入电脑端具体共享目录再新建文件")
                    return
                }
                viewModelScope.launch {
                    runCatching {
                        val tmpDir = File(getApplication<Application>().cacheDir, "blink_new_file").apply { mkdirs() }
                        val tmpFile = File(tmpDir, clean)
                        try {
                            tmpFile.writeBytes(ByteArray(0))
                            when (mode.peer.protocol) {
                                RemoteProtocol.WEBDAV -> webDavClient.uploadFile(mode.peer, mode.remotePath, tmpFile, pane.credentials)
                                RemoteProtocol.SFTP -> sftpClient.uploadFile(mode.peer, mode.remotePath, tmpFile, pane.credentials)
                                RemoteProtocol.SMB -> smbClient.uploadFile(mode.peer, mode.remotePath, tmpFile, pane.credentials)
                                RemoteProtocol.NFS -> nfsClient.uploadFile(mode.peer, mode.remotePath, tmpFile)
                            }
                        } finally {
                            tmpFile.delete()
                        }
                    }.fold(
                        onSuccess = {
                            invalidateRemoteCache(mode.peer.id)
                            showMessage("已在远端创建文件：$clean")
                            refreshPane(paneId, silent = true)
                        },
                        onFailure = { showMessage(it.message ?: "创建远端文件失败") }
                    )
                }
            }
            else -> showMessage("当前页面不支持新建文件")
        }
    }

    fun renameLocalFile(target: File, newName: String, paneId: PaneId = _uiState.value.activePane) {
        viewModelScope.launch {
            runCatching { localRepo.renameFile(target, newName) }.fold(
                onSuccess = { renamed ->
                    invalidateMediaCaches()
                    val oldPath = target.absolutePath
                    val updatedItem = LocalFileItem.fromFile(renamed)
                    updatePane(paneId) { pane ->
                        val replaced = pane.localItems.map { if (it.path == oldPath) updatedItem else it }
                        pane.copy(
                            localItems = LocalFileRepository.sortItems(replaced, _uiState.value.sortSpec),
                            selectedKeys = pane.selectedKeys - oldPath
                        )
                    }
                    showMessage("已重命名为 $newName")
                    refreshPane(paneId, silent = true)
                },
                onFailure = { showMessage(it.message ?: "重命名失败") }
            )
        }
    }

    fun renameRemoteEntry(entry: WebDavEntry, newName: String, paneId: PaneId = _uiState.value.activePane) {
        val pane = _uiState.value.pane(paneId)
        val mode = pane.mode as? PaneMode.RemoteDir ?: return
        viewModelScope.launch {
            runCatching {
                when (mode.peer.protocol) {
                    RemoteProtocol.WEBDAV -> webDavClient.renameEntry(mode.peer, entry.remotePath, newName, entry.isDirectory, pane.credentials)
                    RemoteProtocol.SFTP -> sftpClient.renameEntry(mode.peer, entry.remotePath, newName, pane.credentials)
                    RemoteProtocol.SMB -> smbClient.renameEntry(mode.peer, entry.remotePath, newName, entry.isDirectory, pane.credentials)
                    RemoteProtocol.NFS -> nfsClient.renameEntry(mode.peer, entry.remotePath, newName)
                }
            }.fold(
                onSuccess = { newRemotePath ->
                    invalidateRemoteCache(mode.peer.id)
                    val cleanName = newName.trim().replace('/', '_').replace('\\', '_')
                    updatePane(paneId) { cur ->
                        val updated = cur.remoteEntries.map {
                            if (it.remotePath == entry.remotePath) it.copy(name = cleanName, remotePath = newRemotePath) else it
                        }
                        cur.copy(
                            remoteEntries = sortRemoteEntries(updated, _uiState.value.sortSpec),
                            selectedKeys = cur.selectedKeys - entry.remotePath
                        )
                    }
                    showMessage("已重命名为 $cleanName")
                    refreshPane(paneId, silent = true)
                },
                onFailure = { showMessage(it.message ?: "远端重命名失败") }
            )
        }
    }

    suspend fun downloadRemoteToCache(
        peer: LanPeer,
        entry: WebDavEntry,
        credentials: PeerCredentials?,
        subDir: String = "blink_remote_preview"
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val cacheRoot = File(getApplication<Application>().cacheDir, subDir).apply { mkdirs() }
            val safeKey = "${peer.id}_${entry.remotePath}".hashCode().toUInt().toString(16)
            val destFile = File(cacheRoot, "${safeKey}_${entry.name}")
            if (subDir == "blink_remote_preview" && destFile.exists() && entry.sizeBytes > 0L && destFile.length() == entry.sizeBytes) {
                return@runCatching destFile
            }
            when (peer.protocol) {
                RemoteProtocol.WEBDAV -> webDavClient.downloadFile(peer, entry.remotePath, destFile, credentials)
                RemoteProtocol.SFTP -> sftpClient.downloadFile(peer, entry.remotePath, destFile, credentials)
                RemoteProtocol.SMB -> smbClient.downloadFile(peer, entry.remotePath, destFile, credentials)
                RemoteProtocol.NFS -> nfsClient.downloadFile(peer, entry.remotePath, destFile)
            }
            destFile
        }
    }

    suspend fun uploadCachedFileToRemote(
        peer: LanPeer,
        remoteParentDir: String,
        localFile: File,
        remoteFileName: String,
        credentials: PeerCredentials?
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val uploadFile = if (localFile.name == remoteFileName) {
                localFile
            } else {
                val staged = File(localFile.parentFile, remoteFileName)
                localFile.copyTo(staged, overwrite = true)
                staged
            }
            when (peer.protocol) {
                RemoteProtocol.WEBDAV -> webDavClient.uploadFile(peer, remoteParentDir, uploadFile, credentials)
                RemoteProtocol.SFTP -> sftpClient.uploadFile(peer, remoteParentDir, uploadFile, credentials)
                RemoteProtocol.SMB -> smbClient.uploadFile(peer, remoteParentDir, uploadFile, credentials)
                RemoteProtocol.NFS -> nfsClient.uploadFile(peer, remoteParentDir, uploadFile)
            }
            invalidateRemoteCache(peer.id)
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
                            RemoteSavedRegistry.purgeDeletedLocalPaths(getApplication(), targets.map { it.absolutePath })
                            invalidateMediaCaches()
                            val removedPaths = targets.map { it.absolutePath }.toSet()
                            updatePane(paneId) { cur ->
                                cur.copy(
                                    localItems = cur.localItems.filterNot { it.path in removedPaths },
                                    selectedKeys = cur.selectedKeys - removedPaths
                                )
                            }
                            showMessage("已删除 ${targets.size} 项")
                            refreshPane(paneId, silent = true)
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
                                RemoteProtocol.SMB -> smbClient.deleteEntry(mode.peer, entry.remotePath, entry.isDirectory, pane.credentials)
                                RemoteProtocol.NFS -> nfsClient.deleteEntry(mode.peer, entry.remotePath, entry.isDirectory)
                            }
                        }.onFailure { failed = it.message }
                    }
                    invalidateRemoteCache(mode.peer.id)
                    if (failed == null) {
                        val removedPaths = targets.map { it.remotePath }.toSet()
                        updatePane(paneId) { cur ->
                            cur.copy(
                                remoteEntries = cur.remoteEntries.filterNot { it.remotePath in removedPaths },
                                selectedKeys = cur.selectedKeys - removedPaths
                            )
                        }
                    }
                    showMessage(failed ?: "已删除 ${targets.size} 项")
                    refreshPane(paneId, silent = true)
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
                    refreshPane(paneId, silent = true)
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
                    invalidateMediaCaches()
                    showMessage("已解压到 ${destDir.name}")
                    refreshPane(paneId, silent = true)
                },
                onFailure = { showMessage(it.message ?: "解压失败") }
            )
        }
    }

    // ---- Unified Local & Remote Clipboard ----

    fun startClipboard(op: ClipboardOp) {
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

    fun cancelClipboard() {
        _uiState.update { it.copy(clipboard = null) }
    }

    fun findClipboardConflictsInActivePane(): List<String> {
        val clip = _uiState.value.clipboard ?: return emptyList()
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

    fun pasteClipboardToActivePane(conflictPolicy: ConflictPolicy = ConflictPolicy.AUTO_RENAME) {
        val clip = _uiState.value.clipboard ?: return
        val paneId = _uiState.value.activePane
        val pane = _uiState.value.pane(paneId)
        val app = getApplication<Application>()

        when (val destMode = pane.mode) {
            is PaneMode.LocalDir -> {
                val destDir = File(destMode.path)
                if (!clip.isRemote) {
                    // Local -> Local
                    viewModelScope.launch {
                        runCatching {
                            when (clip.op) {
                                ClipboardOp.COPY -> localRepo.copyFiles(clip.files, destDir, conflictPolicy)
                                ClipboardOp.MOVE -> localRepo.moveFiles(clip.files, destDir, conflictPolicy)
                            }
                        }.fold(
                            onSuccess = {
                                invalidateMediaCaches()
                                _uiState.update { it.copy(clipboard = null, message = if (clip.op == ClipboardOp.COPY) "复制完成" else "移动完成") }
                                refreshPane(paneId, silent = true)
                            },
                            onFailure = { showMessage(it.message ?: "粘贴失败") }
                        )
                    }
                } else {
                    // Remote -> Local
                    val srcPeer = clip.remotePeer ?: return
                    val srcCreds = clip.remoteCredentials
                    _uiState.update { it.copy(clipboard = null, message = "开始从远端${if (clip.op == ClipboardOp.MOVE) "移动" else "复制"} ${clip.remoteEntries.size} 项到本地") }
                    for (entry in clip.remoteEntries) {
                        val onDone: (Result<File>) -> Unit = { res ->
                            val savedFile = res.getOrNull()
                            if (savedFile != null) {
                                if (!entry.isDirectory && clip.op == ClipboardOp.COPY) {
                                    RemoteSavedRegistry.recordSaved(app, srcPeer.id, entry, savedFile)
                                }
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
                                onFinished = onDone
                            )
                        }
                    }
                }
            }

            is PaneMode.RemoteDir -> {
                if (destMode.peer.protocol == RemoteProtocol.WEBDAV && destMode.peer.basePath.isBlank() && destMode.remotePath == "/") {
                    showMessage("请先进入电脑端具体共享目录再粘贴")
                    return
                }
                if (!clip.isRemote) {
                    // Local -> Remote
                    _uiState.update { it.copy(clipboard = null, message = "开始${if (clip.op == ClipboardOp.MOVE) "移动" else "上传"} ${clip.files.size} 项到远端") }
                    for (file in clip.files) {
                        val onDone: (Result<Unit>) -> Unit = { res ->
                            if (res.isSuccess) {
                                if (clip.op == ClipboardOp.MOVE) {
                                    viewModelScope.launch(Dispatchers.IO) {
                                        runCatching {
                                            if (file.isDirectory) file.deleteRecursively() else file.delete()
                                        }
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
                } else {
                    // Remote -> Remote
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

            else -> showMessage("请先进入本地或远端目录再粘贴")
        }
    }

    suspend fun cacheRemoteFileForExternal(
        peer: LanPeer,
        entry: WebDavEntry,
        credentials: PeerCredentials?
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val cacheRoot = File(getApplication<Application>().cacheDir, "blink_remote_preview").apply { mkdirs() }
            val safeKey = "${peer.id}_${entry.remotePath}_${entry.lastModified}".hashCode().toUInt().toString(16)
            val dest = File(cacheRoot, "${safeKey}_${entry.name}")
            if (!dest.exists() || (entry.sizeBytes > 0L && dest.length() != entry.sizeBytes)) {
                when (peer.protocol) {
                    RemoteProtocol.WEBDAV -> webDavClient.downloadFile(peer, entry.remotePath, dest, credentials)
                    RemoteProtocol.SFTP -> sftpClient.downloadFile(peer, entry.remotePath, dest, credentials)
                    RemoteProtocol.SMB -> smbClient.downloadFile(peer, entry.remotePath, dest, credentials)
                    RemoteProtocol.NFS -> nfsClient.downloadFile(peer, entry.remotePath, dest)
                }
            }
            dest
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

        if ((srcMode is PaneMode.LocalDir || srcMode is PaneMode.LocalCategory) && dstMode is PaneMode.LocalDir) {
            val files = srcPane.localItems.filter { it.path in srcPane.selectedKeys }.map { it.file }
            if (files.isEmpty()) return
            viewModelScope.launch {
                runCatching {
                    if (move) localRepo.moveFiles(files, File(dstMode.path))
                    else localRepo.copyFiles(files, File(dstMode.path))
                }.fold(
                    onSuccess = {
                        invalidateMediaCaches()
                    showMessage(if (move) "已移动 ${files.size} 项到另一侧" else "已复制 ${files.size} 项到另一侧")
                        refreshPane(srcId, silent = true)
                        refreshPane(dstId, silent = true)
                    },
                    onFailure = { showMessage(it.message ?: "操作失败") }
                )
            }
            return
        }

        if ((srcMode is PaneMode.LocalDir || srcMode is PaneMode.LocalCategory) && dstMode is PaneMode.RemoteDir) {
            if (dstMode.peer.protocol == RemoteProtocol.WEBDAV && dstMode.peer.basePath.isBlank() && dstMode.remotePath == "/") {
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
            val app = getApplication<Application>()
            clearSelection(srcId)
            for (file in files) {
                if (file.isDirectory) {
                    TransferManager.enqueueUploadDirectory(
                        context = app,
                        peer = dstMode.peer,
                        remoteParentDirPath = dstMode.remotePath,
                        localDir = file,
                        credentials = dstPane.credentials
                    ) { res ->
                        res.fold(
                            onSuccess = {
                                if (move) {
                                    viewModelScope.launch(Dispatchers.IO) {
                                        runCatching { file.deleteRecursively() }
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
                        credentials = dstPane.credentials
                    ) { res ->
                        res.fold(
                            onSuccess = {
                                if (move) {
                                    viewModelScope.launch(Dispatchers.IO) {
                                        runCatching { file.delete() }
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
            val app = getApplication<Application>()
            clearSelection(srcId)
            for (entry in entries) {
                if (entry.isDirectory) {
                    TransferManager.enqueueDownloadDirectory(
                        context = app,
                        peer = srcMode.peer,
                        remoteDirPath = entry.remotePath,
                        folderName = entry.name,
                        destParentDir = File(dstMode.path),
                        credentials = srcPane.credentials
                    ) { res ->
                        res.fold(
                            onSuccess = {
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
                        credentials = srcPane.credentials
                    ) { res ->
                        res.fold(
                            onSuccess = {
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
            if (dstMode.peer.protocol == RemoteProtocol.WEBDAV && dstMode.peer.basePath.isBlank() && dstMode.remotePath == "/") {
                showMessage("请先在另一侧进入具体共享目录")
                return
            }
            val entries = srcPane.remoteEntries.filter { it.remotePath in srcPane.selectedKeys }
            if (entries.isEmpty()) return
            clearSelection(srcId)
            TransferManager.enqueueRemoteToRemote(
                context = getApplication(),
                srcPeer = srcMode.peer,
                srcCreds = srcPane.credentials,
                entries = entries,
                destPeer = dstMode.peer,
                destDirPath = dstMode.remotePath,
                destCreds = dstPane.credentials,
                isMove = move,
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

    fun resolveSavedLocalFile(peerId: String, entry: WebDavEntry): File? {
        return RemoteSavedRegistry.resolveValidLocalFile(getApplication(), peerId, entry)
    }

    fun downloadRemoteEntryToDefaultDir(paneId: PaneId, entry: WebDavEntry) {
        val pane = _uiState.value.pane(paneId)
        val mode = pane.mode as? PaneMode.RemoteDir ?: return
        val app = getApplication<Application>()
        val destDir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            "Blink"
        )
        if (entry.isDirectory) {
            TransferManager.enqueueDownloadDirectory(
                context = app,
                peer = mode.peer,
                remoteDirPath = entry.remotePath,
                folderName = entry.name,
                destParentDir = destDir,
                credentials = pane.credentials
            ) { res ->
                res.fold(
                    onSuccess = { showMessage("已下载文件夹到 Download/Blink/${entry.name}") },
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
                credentials = pane.credentials
            ) { res ->
                res.fold(
                    onSuccess = { savedFile ->
                        RemoteSavedRegistry.recordSaved(app, mode.peer.id, entry, savedFile)
                        showMessage("已保存到 Download/Blink/${savedFile.name}")
                    },
                    onFailure = { err -> showMessage(err.message ?: "下载失败") }
                )
            }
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
                        refreshPane(paneId, silent = true)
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
