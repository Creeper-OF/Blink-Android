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
        // Keep savedRemoteFiles map synchronized off the UI thread whenever RemoteSavedRegistry mutates
        viewModelScope.launch(Dispatchers.IO) {
            RemoteSavedRegistry.version.collectLatest {
                refreshSavedRemoteMapsOffUiThread()
            }
        }
        // Re-sort local directories sorted by SIZE smoothly as async subfolder byte totals complete
        viewModelScope.launch(Dispatchers.IO) {
            FolderTreeSizeCache.version.collectLatest {
                val st = _uiState.value
                if (st.leftPane.mode is PaneMode.LocalDir && st.leftPane.viewPrefs.sortSpec.field == SortField.SIZE) {
                    updatePane(PaneId.LEFT) { cur ->
                        if (cur.mode is PaneMode.LocalDir && cur.viewPrefs.sortSpec.field == SortField.SIZE) {
                            cur.copy(localItems = LocalFileRepository.sortItems(cur.localItems, cur.viewPrefs.sortSpec))
                        } else cur
                    }
                }
                if (st.isDualPane && st.rightPane.mode is PaneMode.LocalDir && st.rightPane.viewPrefs.sortSpec.field == SortField.SIZE) {
                    updatePane(PaneId.RIGHT) { cur ->
                        if (cur.mode is PaneMode.LocalDir && cur.viewPrefs.sortSpec.field == SortField.SIZE) {
                            cur.copy(localItems = LocalFileRepository.sortItems(cur.localItems, cur.viewPrefs.sortSpec))
                        } else cur
                    }
                }
            }
        }
    }

    private fun computeSavedRemoteMap(peerId: String, entries: List<WebDavEntry>): Map<String, File> {
        if (entries.isEmpty()) return emptyMap()
        val app = getApplication<Application>()
        val result = HashMap<String, File>()
        for (entry in entries) {
            if (entry.isDirectory) continue
            val local = RemoteSavedRegistry.resolveValidLocalFile(app, peerId, entry)
            if (local != null) {
                result[entry.remotePath] = local
            }
        }
        return result
    }

    fun refreshSavedRemoteMapsOffUiThread() {
        viewModelScope.launch(Dispatchers.IO) {
            val st = _uiState.value
            val leftMode = st.leftPane.mode as? PaneMode.RemoteDir
            if (leftMode != null) {
                val map = computeSavedRemoteMap(leftMode.peer.id, st.leftPane.remoteEntries)
                updatePane(PaneId.LEFT) { if (it.mode == leftMode) it.copy(savedRemoteFiles = map) else it }
            }
            if (st.isDualPane) {
                val rightMode = st.rightPane.mode as? PaneMode.RemoteDir
                if (rightMode != null) {
                    val map = computeSavedRemoteMap(rightMode.peer.id, st.rightPane.remoteEntries)
                    updatePane(PaneId.RIGHT) { if (it.mode == rightMode) it.copy(savedRemoteFiles = map) else it }
                }
            }
        }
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
            _uiState.update {
                it.copy(
                    activePane = id,
                    searchQuery = "",
                    recursiveSearchResults = null,
                    remoteRecursiveSearchResults = null
                )
            }
        }
    }

    fun toggleDualPane() {
        _uiState.update { state ->
            if (!state.isDualPane) {
                state.copy(
                    isDualPane = true,
                    rightPane = PaneState(mode = PaneMode.Home, viewPrefs = settingsStore.globalViewPrefs()),
                    searchQuery = "",
                    recursiveSearchResults = null,
                    remoteRecursiveSearchResults = null
                )
            } else {
                state.copy(
                    isDualPane = false,
                    isDiffMode = false,
                    activePane = PaneId.LEFT,
                    searchQuery = "",
                    recursiveSearchResults = null,
                    remoteRecursiveSearchResults = null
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
        clearCollapsedGroups: Boolean = false,
        transform: (FolderViewPrefs) -> FolderViewPrefs
    ) {
        val pane = _uiState.value.pane(paneId)
        val updatedPrefs = transform(pane.viewPrefs)
        settingsStore.applyViewPrefs(pane.viewScopeKey, updatedPrefs, ViewApplyScope.CURRENT_ONLY)
        updatePane(paneId) {
            it.copy(
                viewPrefs = updatedPrefs,
                openedCategoryFolderPath = if (resetCategoryFolder) null else it.openedCategoryFolderPath,
                collapsedGroupIds = if (clearCollapsedGroups) emptySet() else it.collapsedGroupIds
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
                        updatePane(otherId) { it.copy(viewPrefs = resolvedOther, collapsedGroupIds = emptySet()) }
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
                        leftPane = it.leftPane.copy(viewPrefs = prefs, collapsedGroupIds = emptySet()),
                        rightPane = it.rightPane.copy(viewPrefs = prefs, collapsedGroupIds = emptySet())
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
            else st.copy(
                leftPane = st.rightPane,
                rightPane = st.leftPane,
                searchQuery = "",
                recursiveSearchResults = null,
                remoteRecursiveSearchResults = null
            )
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

    fun setGroupMode(mode: FileGroupMode) {
        updateFocusedPaneViewPrefs(reload = false, clearCollapsedGroups = true) { it.copy(groupMode = mode) }
    }

    fun toggleGroupCollapsed(paneId: PaneId, groupId: String) {
        updatePane(paneId) { pane ->
            val next = pane.collapsedGroupIds.toMutableSet()
            if (!next.add(groupId)) next.remove(groupId)
            pane.copy(collapsedGroupIds = next)
        }
    }

    fun toggleGroupSelection(paneId: PaneId, groupKeys: Collection<String>) {
        if (groupKeys.isEmpty()) return
        setActivePane(paneId)
        updatePane(paneId) { pane ->
            val keySet = groupKeys.toSet()
            val allSelected = pane.selectedKeys.containsAll(keySet)
            val next = if (allSelected) pane.selectedKeys - keySet else pane.selectedKeys + keySet
            pane.copy(selectedKeys = next)
        }
    }

    fun setSortSpec(spec: SortSpec) {
        updateFocusedPaneViewPrefs(reload = true) { it.copy(sortSpec = spec) }
    }

    // ---- Target File Scroll-to-Center Highlight + Badge ----

    fun clearLocateTarget(paneId: PaneId) {
        updatePane(paneId) { if (it.locateTargetKey == null) it else it.copy(locateTargetKey = null) }
    }

    fun locateLocalTarget(targetPath: String, paneId: PaneId = _uiState.value.activePane) {
        val targetFile = File(targetPath)
        val parentPath = targetFile.parentFile?.absolutePath?.ifEmpty { "/" } ?: internalStoragePath
        val scopeKey = "local:${parentPath.trimEnd('/').ifEmpty { "/" }}"
        val resolved = settingsStore.resolveViewPrefs(scopeKey)
        val token = System.nanoTime()

        _uiState.update {
            it.copy(
                activePane = paneId,
                searchQuery = "",
                recursiveSearchResults = null,
                remoteRecursiveSearchResults = null
            )
        }
        val wasSameDir = (_uiState.value.pane(paneId).mode as? PaneMode.LocalDir)?.path?.trimEnd('/') == parentPath.trimEnd('/')
        updatePane(paneId) {
            it.copy(
                mode = PaneMode.LocalDir(parentPath),
                openedCategoryFolderPath = null,
                selectedKeys = emptySet(),
                collapsedGroupIds = emptySet(),
                locateTargetKey = targetFile.absolutePath,
                locatePulseToken = token,
                error = null,
                needsAuth = false,
                viewPrefs = resolved
            )
        }
        refreshPane(paneId, silent = wasSameDir)
    }

    fun locateRemoteTarget(
        peer: LanPeer,
        targetRemotePath: String,
        paneId: PaneId = _uiState.value.activePane
    ) {
        val cleanTarget = targetRemotePath.trimEnd('/').ifEmpty { "/" }
        val parentRemoteDir = if (cleanTarget == "/") "/" else cleanTarget.substringBeforeLast('/', "").ifEmpty { "/" }
        val savedCreds = peerStore.getCredentials(peer.id)
        val token = System.nanoTime()

        _uiState.update {
            it.copy(
                activePane = paneId,
                searchQuery = "",
                recursiveSearchResults = null,
                remoteRecursiveSearchResults = null
            )
        }
        val wasSameRemoteDir = (_uiState.value.pane(paneId).mode as? PaneMode.RemoteDir)?.let {
            it.peer.id == peer.id && it.remotePath.trimEnd('/').ifEmpty { "/" } == parentRemoteDir
        } == true

        updatePane(paneId) {
            val prevPeer = (it.mode as? PaneMode.RemoteDir)?.peer
            val creds = if (prevPeer?.id == peer.id && it.credentials != null) it.credentials else savedCreds
            val scopeKey = "remote:${peer.id}:$parentRemoteDir"
            it.copy(
                mode = PaneMode.RemoteDir(peer, parentRemoteDir, fromHub = (it.mode as? PaneMode.RemoteDir)?.fromHub ?: false),
                credentials = creds,
                selectedKeys = emptySet(),
                collapsedGroupIds = emptySet(),
                locateTargetKey = cleanTarget,
                locatePulseToken = token,
                error = null,
                needsAuth = false,
                viewPrefs = settingsStore.resolveViewPrefs(scopeKey)
            )
        }
        refreshPane(paneId, silent = wasSameRemoteDir)
    }

    fun locateTransferTask(task: TransferTask, paneId: PaneId = _uiState.value.activePane) {
        val localPath = task.locateLocalPath
        if (!localPath.isNullOrBlank()) {
            locateLocalTarget(localPath, paneId)
            return
        }
        val peer = task.locateRemotePeer
        val remotePath = task.locateRemotePath
        if (peer != null && !remotePath.isNullOrBlank()) {
            locateRemoteTarget(peer, remotePath, paneId)
        }
    }

    // ---- Lazy Drawer Subfolder Tree Providers ----

    suspend fun listDrawerLocalSubfolders(dirPath: String): List<DrawerFolderNode> {
        val showHidden = _uiState.value.showHiddenFiles
        return localRepo.listChildDirectories(File(dirPath), showHidden = showHidden)
            .map { DrawerFolderNode(name = it.name, path = it.path) }
    }

    suspend fun listDrawerRemoteSubfolders(peer: LanPeer, remotePath: String): List<DrawerFolderNode> = withContext(Dispatchers.IO) {
        val showHidden = _uiState.value.showHiddenFiles
        val cacheKey = remoteCacheKey(peer.id, remotePath)
        val cached = remoteDirCache[cacheKey]
        val entries: List<WebDavEntry> = if (cached != null && (System.currentTimeMillis() - cached.first) <= 30_000L) {
            cached.second
        } else {
            val creds = (_uiState.value.leftPane.takeIf { (it.mode as? PaneMode.RemoteDir)?.peer?.id == peer.id }?.credentials)
                ?: (_uiState.value.rightPane.takeIf { (it.mode as? PaneMode.RemoteDir)?.peer?.id == peer.id }?.credentials)
                ?: peerStore.getCredentials(peer.id)
            val fetched = withTimeout(12_000L) {
                when (peer.protocol) {
                    RemoteProtocol.WEBDAV -> webDavClient.listDirectory(peer, remotePath, creds)
                    RemoteProtocol.SFTP -> sftpClient.listDirectory(peer, remotePath, creds)
                    RemoteProtocol.SMB -> smbClient.listDirectory(peer, remotePath, creds)
                    RemoteProtocol.NFS -> nfsClient.listDirectory(peer, remotePath)
                }
            }
            remoteDirCache[cacheKey] = System.currentTimeMillis() to fetched
            fetched
        }
        entries.asSequence()
            .filter { it.isDirectory && (showHidden || !it.name.startsWith(".")) }
            .sortedBy { it.name.lowercase(Locale.ROOT) }
            .map { DrawerFolderNode(name = it.name, path = it.remotePath) }
            .toList()
    }

    private var recursiveSearchJob: Job? = null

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
        recursiveSearchJob?.cancel()
        val st = _uiState.value
        if (!st.searchRecursive || st.searchQuery.isBlank()) {
            _uiState.update { it.copy(recursiveSearchResults = null, remoteRecursiveSearchResults = null) }
            return
        }
        val q = st.searchQuery.trim()
        val hidden = st.showHiddenFiles
        when (val mode = st.activePaneState.mode) {
            is PaneMode.LocalDir -> {
                recursiveSearchJob = viewModelScope.launch {
                    delay(220L)
                    val results = localRepo.searchRecursive(File(mode.path), q, showHidden = hidden)
                    if (_uiState.value.searchQuery.trim() == q && _uiState.value.searchRecursive) {
                        _uiState.update { it.copy(recursiveSearchResults = results, remoteRecursiveSearchResults = null) }
                    }
                }
            }
            is PaneMode.RemoteDir -> {
                val creds = st.activePaneState.credentials
                recursiveSearchJob = viewModelScope.launch(Dispatchers.IO) {
                    delay(250L)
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
                            locateLocalTarget(target.absolutePath, paneId)
                            showMessage("已定位到文件：${target.name}")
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
        viewModelScope.launch(Dispatchers.IO) {
            val info = AppSettingsStore.queryStorageSpace(File(internalStoragePath))
            val extVols = AppSettingsStore.queryExternalVolumes(getApplication())
            _uiState.update { it.copy(storageSpace = info, externalVolumes = extVols) }
        }
        refreshSavedRemoteMapsOffUiThread()
    }

    // ---- Navigation ----

    fun navigateHome(paneId: PaneId = _uiState.value.activePane) {
        updatePane(paneId) { PaneState(mode = PaneMode.Home, viewPrefs = settingsStore.globalViewPrefs()) }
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
                collapsedGroupIds = emptySet(),
                locateTargetKey = null,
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
                collapsedGroupIds = emptySet(),
                locateTargetKey = null,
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
        val destDir = resolveUniqueLocalFile(zipFile.parentFile ?: File(internalStoragePath), zipFile.nameWithoutExtension)
        clearSelection(paneId)
        TransferManager.enqueueLocalOperation(
            context = getApplication(),
            title = "提取 ${zipFile.name} (${selected.size}项)",
            destinationLabel = "已提取到 ${destDir.name}/",
            locateLocalPath = destDir.absolutePath,
            block = { _ ->
                ZipArchiveBrowser.extractSelectedEntries(zipFile, selected, destDir)
            },
            onFinished = { res ->
                res.fold(
                    onSuccess = {
                        FolderTreeSizeCache.invalidateAncestors(destDir.absolutePath)
                        invalidateMediaCaches()
                        showMessage("已提取选中内容到 ${destDir.name}/")
                    },
                    onFailure = { showMessage(it.message ?: "提取失败") }
                )
            }
        )
    }

    fun openCategory(category: FileCategory, paneId: PaneId = _uiState.value.activePane) {
        setActivePane(paneId)
        val resolved = settingsStore.resolveViewPrefs("cat:${category.name}")
        updatePane(paneId) {
            it.copy(
                mode = PaneMode.LocalCategory(category),
                openedCategoryFolderPath = null,
                selectedKeys = emptySet(),
                collapsedGroupIds = emptySet(),
                locateTargetKey = null,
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
        val folderScopeKey = if (category != null) "cat:${category.name}|$folderPath" else pane.viewScopeKey
        val resolvedPrefs = settingsStore.resolveViewPrefs(folderScopeKey)

        if (group != null && group.items.isNotEmpty()) {
            updatePane(paneId) {
                it.copy(
                    openedCategoryFolderPath = folderPath,
                    viewPrefs = resolvedPrefs,
                    localItems = LocalFileRepository.sortItems(group.items, resolvedPrefs.sortSpec),
                    isLoading = false,
                    selectedKeys = emptySet(),
                    collapsedGroupIds = emptySet(),
                    locateTargetKey = null
                )
            }
            return
        }

        updatePane(paneId) {
            it.copy(
                openedCategoryFolderPath = folderPath,
                viewPrefs = resolvedPrefs,
                localItems = emptyList(),
                isLoading = true,
                selectedKeys = emptySet(),
                collapsedGroupIds = emptySet(),
                locateTargetKey = null,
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
                        sortSpec = resolvedPrefs.sortSpec,
                        showHidden = state.showHiddenFiles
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
        updatePane(paneId) { PaneState(mode = PaneMode.RemoteHub, viewPrefs = settingsStore.globalViewPrefs()) }
        scanLanPeers()
    }

    fun openCloudPlaceholder(paneId: PaneId = _uiState.value.activePane) {
        setActivePane(paneId)
        updatePane(paneId) { PaneState(mode = PaneMode.CloudPlaceholder, viewPrefs = settingsStore.globalViewPrefs()) }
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
                collapsedGroupIds = emptySet(),
                locateTargetKey = null,
                error = null,
                needsAuth = false,
                viewPrefs = settingsStore.resolveViewPrefs(scopeKey)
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
                    val catKey = "cat:${mode.category.name}"
                    updatePane(paneId) {
                        it.copy(
                            openedCategoryFolderPath = null,
                            viewPrefs = settingsStore.resolveViewPrefs(catKey),
                            selectedKeys = emptySet(),
                            collapsedGroupIds = emptySet(),
                            locateTargetKey = null
                        )
                    }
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
                            updatePane(paneId) {
                                if ((it.mode as? PaneMode.LocalDir)?.path == mode.path) {
                                    it.copy(localItems = list, isLoading = false, selectedKeys = emptySet())
                                } else it
                            }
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
                                    sortSpec = panePrefs.sortSpec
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
                                localItems = LocalFileRepository.sortItems(group.items, panePrefs.sortSpec),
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
                        panePrefs.sortSpec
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
                            mediaFlatCache[mode.category] = list
                            val groups = LocalFileRepository.groupByParentFolder(list)
                            val curOpened = _uiState.value.pane(paneId).openedCategoryFolderPath
                            val visibleList = if (curOpened != null) {
                                LocalFileRepository.sortItems(
                                    groups.firstOrNull { it.folderPath == curOpened }?.items.orEmpty(),
                                    panePrefs.sortSpec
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
                    viewModelScope.launch(Dispatchers.IO) {
                        val sorted = filterAndSortRemoteEntries(cached!!.second, pane.viewPrefs)
                        val savedMap = computeSavedRemoteMap(mode.peer.id, sorted)
                        updatePane(paneId) {
                            if (it.mode == mode) {
                                it.copy(
                                    remoteEntries = sorted,
                                    savedRemoteFiles = savedMap,
                                    isLoading = false,
                                    error = null,
                                    needsAuth = false
                                )
                            } else it
                        }
                    }
                } else if (!silent || pane.remoteEntries.isEmpty()) {
                    updatePane(paneId) { it.copy(isLoading = true, error = null, needsAuth = false) }
                }

                viewModelScope.launch(Dispatchers.IO) {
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
                            val curPrefs = _uiState.value.pane(paneId).viewPrefs
                            val sorted = filterAndSortRemoteEntries(list, curPrefs)
                            val savedMap = computeSavedRemoteMap(mode.peer.id, sorted)
                            updatePane(paneId) {
                                if (it.mode == mode) {
                                    it.copy(
                                        remoteEntries = sorted,
                                        savedRemoteFiles = savedMap,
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
                res.fold(
                    onSuccess = { newRemotePath ->
                        renamedCount++
                        RemoteSavedRegistry.renameRemotePath(getApplication(), mode.peer.id, item.source.remotePath, newRemotePath)
                    },
                    onFailure = { failedCount++ }
                )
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
                        onSuccess = { created ->
                            showMessage("已创建文件夹：${created.name}")
                            locateLocalTarget(created.absolutePath, paneId)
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
                            val targetRemote = BlinkWebDavClient.joinRemotePath(mode.remotePath, name.trim())
                            showMessage("已在远端创建文件夹：$name")
                            locateRemoteTarget(mode.peer, targetRemote, paneId)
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
                        onSuccess = { created ->
                            showMessage("已创建文件：$clean")
                            locateLocalTarget(created.absolutePath, paneId)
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
                        val tmpFile = File(tmpDir, "empty.tmp")
                        try {
                            tmpFile.writeBytes(ByteArray(0))
                            when (mode.peer.protocol) {
                                RemoteProtocol.WEBDAV -> webDavClient.uploadFile(mode.peer, mode.remotePath, tmpFile, pane.credentials, remoteFileName = clean)
                                RemoteProtocol.SFTP -> sftpClient.uploadFile(mode.peer, mode.remotePath, tmpFile, pane.credentials, remoteFileName = clean)
                                RemoteProtocol.SMB -> smbClient.uploadFile(mode.peer, mode.remotePath, tmpFile, pane.credentials, remoteFileName = clean)
                                RemoteProtocol.NFS -> nfsClient.uploadFile(mode.peer, mode.remotePath, tmpFile, remoteFileName = clean)
                            }
                        } finally {
                            tmpFile.delete()
                        }
                    }.fold(
                        onSuccess = {
                            invalidateRemoteCache(mode.peer.id)
                            val targetRemote = BlinkWebDavClient.joinRemotePath(mode.remotePath, clean)
                            showMessage("已在远端创建文件：$clean")
                            locateRemoteTarget(mode.peer, targetRemote, paneId)
                        },
                        onFailure = { showMessage(it.message ?: "创建远端文件失败") }
                    )
                }
            }
            else -> showMessage("当前页面不支持新建文件")
        }
    }

    /**
     * One-tap paste of system clipboard Image (screenshot URI / `BLINK_CLIP_IMG_V1` cached PNG)
     * or Plain Text directly into the active Local or Remote directory as:
     * - `截图_YYYYMMDD_HHMMSS.png` (same-second collision -> `截图_YYYYMMDD_HHMMSS (2).png`)
     * - `剪贴板_YYYYMMDD_HHMMSS.txt` (same-second collision -> `剪贴板_YYYYMMDD_HHMMSS (2).txt`)
     */
    fun pasteSystemClipboardAsFile(paneId: PaneId = _uiState.value.activePane) {
        val app = getApplication<Application>()
        val pane = _uiState.value.pane(paneId)
        val mode = pane.mode
        if (mode !is PaneMode.LocalDir && mode !is PaneMode.RemoteDir) {
            showMessage("请先进入本地目录或远端共享目录，再粘贴剪贴板为文件")
            return
        }
        if (mode is PaneMode.RemoteDir && mode.peer.protocol == RemoteProtocol.WEBDAV && mode.peer.basePath.isBlank() && mode.remotePath == "/") {
            showMessage("请先进入电脑端具体共享目录再粘贴为文件")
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

    private fun encodeUriImageToPngBytes(app: Application, uri: Uri): ByteArray {
        val rawBytes = app.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: throw IOException("无法读取剪贴板图片数据")
        return ensurePngBytes(rawBytes)
    }

    private fun encodeFileImageToPngBytes(file: File): ByteArray {
        val rawBytes = file.readBytes()
        return ensurePngBytes(rawBytes)
    }

    private fun ensurePngBytes(rawBytes: ByteArray): ByteArray {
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
                            localItems = LocalFileRepository.sortItems(replaced, pane.viewPrefs.sortSpec),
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
                    RemoteSavedRegistry.renameRemotePath(getApplication(), mode.peer.id, entry.remotePath, newRemotePath)
                    val cleanName = newName.trim().replace('/', '_').replace('\\', '_')
                    updatePane(paneId) { cur ->
                        val updated = cur.remoteEntries.map {
                            if (it.remotePath == entry.remotePath) it.copy(name = cleanName, remotePath = newRemotePath) else it
                        }
                        cur.copy(
                            remoteEntries = sortRemoteEntries(updated, cur.viewPrefs.sortSpec),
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
            val app = getApplication<Application>()
            val cacheRoot = File(app.cacheDir, subDir).apply { mkdirs() }
            val safeKey = "${peer.id}_${entry.remotePath}_${entry.lastModified}".hashCode().toUInt().toString(16)
            val destFile = File(cacheRoot, "${safeKey}_${entry.name}")
            if (subDir == "blink_remote_preview" && destFile.exists() && entry.sizeBytes > 0L && destFile.length() == entry.sizeBytes) {
                destFile.setLastModified(System.currentTimeMillis())
                return@runCatching destFile
            }
            when (peer.protocol) {
                RemoteProtocol.WEBDAV -> webDavClient.downloadFile(peer, entry.remotePath, destFile, credentials)
                RemoteProtocol.SFTP -> sftpClient.downloadFile(peer, entry.remotePath, destFile, credentials)
                RemoteProtocol.SMB -> smbClient.downloadFile(peer, entry.remotePath, destFile, credentials)
                RemoteProtocol.NFS -> nfsClient.downloadFile(peer, entry.remotePath, destFile)
            }
            if (subDir == "blink_remote_preview") {
                viewModelScope.launch(Dispatchers.IO) { CacheManager.enforceLruLimit(app) }
            }
            destFile
        }
    }

    /**
     * Direct auto-save for small remote images (`<= 20 MB`) into `Download/Blink/` with instant
     * `RemoteSavedRegistry` registration so the bottom-right saved badge lights up immediately
     * and subsequent opens are 0ms zero-network!
     */
    suspend fun downloadSmallRemoteFileToLocalSaved(
        peer: LanPeer,
        entry: WebDavEntry,
        credentials: PeerCredentials?
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val app = getApplication<Application>()
            RemoteSavedRegistry.resolveValidLocalFile(app, peer.id, entry)?.let { return@runCatching it }
            val destDir = defaultBlinkDownloadDir().apply { mkdirs() }
            val destFile = resolveUniqueLocalFile(destDir, entry.name)
            when (peer.protocol) {
                RemoteProtocol.WEBDAV -> webDavClient.downloadFile(peer, entry.remotePath, destFile, credentials)
                RemoteProtocol.SFTP -> sftpClient.downloadFile(peer, entry.remotePath, destFile, credentials)
                RemoteProtocol.SMB -> smbClient.downloadFile(peer, entry.remotePath, destFile, credentials)
                RemoteProtocol.NFS -> nfsClient.downloadFile(peer, entry.remotePath, destFile)
            }
            FolderTreeSizeCache.invalidateAncestors(destDir.absolutePath)
            RemoteSavedRegistry.recordSaved(app, peer.id, entry, destFile)
            invalidateMediaCaches()
            destFile
        }
    }

    /**
     * Zero-double-copy upload of edited remote text files straight from `localFile` to `remoteFileName`!
     */
    suspend fun uploadCachedFileToRemote(
        peer: LanPeer,
        remoteParentDir: String,
        localFile: File,
        remoteFileName: String,
        credentials: PeerCredentials?
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            when (peer.protocol) {
                RemoteProtocol.WEBDAV -> webDavClient.uploadFile(peer, remoteParentDir, localFile, credentials, remoteFileName = remoteFileName)
                RemoteProtocol.SFTP -> sftpClient.uploadFile(peer, remoteParentDir, localFile, credentials, remoteFileName = remoteFileName)
                RemoteProtocol.SMB -> smbClient.uploadFile(peer, remoteParentDir, localFile, credentials, remoteFileName = remoteFileName)
                RemoteProtocol.NFS -> nfsClient.uploadFile(peer, remoteParentDir, localFile, remoteFileName = remoteFileName)
            }
            invalidateRemoteCache(peer.id)
        }
    }

    fun deleteRemoteSingleEntry(peer: LanPeer, entry: WebDavEntry, credentials: PeerCredentials?) {
        viewModelScope.launch {
            runCatching {
                when (peer.protocol) {
                    RemoteProtocol.WEBDAV -> webDavClient.deleteEntry(peer, entry.remotePath, credentials)
                    RemoteProtocol.SFTP -> sftpClient.deleteEntry(peer, entry.remotePath, entry.isDirectory, credentials)
                    RemoteProtocol.SMB -> smbClient.deleteEntry(peer, entry.remotePath, entry.isDirectory, credentials)
                    RemoteProtocol.NFS -> nfsClient.deleteEntry(peer, entry.remotePath, entry.isDirectory)
                }
            }.fold(
                onSuccess = {
                    invalidateRemoteCache(peer.id)
                    val paneId = _uiState.value.activePane
                    updatePane(paneId) { cur ->
                        cur.copy(
                            remoteEntries = cur.remoteEntries.filterNot { it.remotePath == entry.remotePath },
                            savedRemoteFiles = cur.savedRemoteFiles - entry.remotePath,
                            selectedKeys = cur.selectedKeys - entry.remotePath
                        )
                    }
                    showMessage("已删除远端文件：${entry.name}")
                    refreshPane(paneId, silent = true)
                },
                onFailure = { showMessage(it.message ?: "远端删除失败") }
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
                                savedRemoteFiles = cur.savedRemoteFiles - removedPaths,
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
        val desiredName = if (archiveName.lowercase().endsWith(".zip")) archiveName else "$archiveName.zip"
        val destZip = resolveUniqueLocalFile(File(dirPath), desiredName)
        clearSelection(paneId)
        TransferManager.enqueueLocalOperation(
            context = getApplication(),
            title = "正在压缩 ${destZip.name}",
            destinationLabel = "已压缩为 ${destZip.name}",
            locateLocalPath = destZip.absolutePath,
            block = { onProgress ->
                localRepo.zipFiles(targets, destZip, onProgress)
            },
            onFinished = { res ->
                res.fold(
                    onSuccess = {
                        invalidateMediaCaches()
                        viewModelScope.launch(Dispatchers.Main) {
                            showMessage("已压缩为 ${destZip.name}")
                            locateLocalTarget(destZip.absolutePath, paneId)
                        }
                    },
                    onFailure = { showMessage(it.message ?: "压缩失败") }
                )
            }
        )
    }

    fun unzipLocalFile(zipFile: File, paneId: PaneId = _uiState.value.activePane) {
        val parentDir = zipFile.parentFile ?: File(internalStoragePath)
        val destDir = resolveUniqueLocalFile(parentDir, zipFile.nameWithoutExtension)
        clearSelection(paneId)
        TransferManager.enqueueLocalOperation(
            context = getApplication(),
            title = "正在解压 ${zipFile.name}",
            destinationLabel = "已解压到 ${destDir.name}/",
            locateLocalPath = destDir.absolutePath,
            block = { onProgress ->
                localRepo.unzipFile(zipFile, destDir, onProgress)
            },
            onFinished = { res ->
                res.fold(
                    onSuccess = {
                        invalidateMediaCaches()
                        viewModelScope.launch(Dispatchers.Main) {
                            showMessage("已解压到 ${destDir.name}")
                            locateLocalTarget(destDir.absolutePath, paneId)
                        }
                    },
                    onFailure = { showMessage(it.message ?: "解压失败") }
                )
            }
        )
    }

    // ---- Unified Local, Remote & ZIP Clipboard ----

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

    fun pasteClipboardToActivePane(conflictPolicy: ConflictPolicy = ConflictPolicy.AUTO_RENAME) {
        val clip = _uiState.value.clipboard ?: return
        val paneId = _uiState.value.activePane
        val pane = _uiState.value.pane(paneId)
        val app = getApplication<Application>()

        when (val destMode = pane.mode) {
            is PaneMode.LocalDir -> {
                val destDir = File(destMode.path)
                when {
                    clip.isZip -> {
                        val zipFile = File(clip.zipSourcePath!!)
                        _uiState.update { it.copy(clipboard = null) }
                        TransferManager.enqueueLocalOperation(
                            context = app,
                            title = "提取 ${zipFile.name} (${clip.zipEntryPaths.size}项)",
                            destinationLabel = "已提取到 ${destDir.name}",
                            locateLocalPath = destDir.absolutePath,
                            block = { _ ->
                                ZipArchiveBrowser.extractSelectedEntries(zipFile, clip.zipEntryPaths, destDir)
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
                if (destMode.peer.protocol == RemoteProtocol.WEBDAV && destMode.peer.basePath.isBlank() && destMode.remotePath == "/") {
                    showMessage("请先进入电脑端具体共享目录再粘贴")
                    return
                }
                when {
                    clip.isZip -> {
                        val zipFile = File(clip.zipSourcePath!!)
                        _uiState.update { it.copy(clipboard = null, message = "正在从压缩包提取并上传到远端...") }
                        viewModelScope.launch(Dispatchers.IO) {
                            val relayDir = File(app.cacheDir, "blink_relay_${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
                            runCatching {
                                ZipArchiveBrowser.extractSelectedEntries(zipFile, clip.zipEntryPaths, relayDir)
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

    suspend fun cacheRemoteFileForExternal(
        peer: LanPeer,
        entry: WebDavEntry,
        credentials: PeerCredentials?
    ): Result<File> = withContext(Dispatchers.IO) {
        val app = getApplication<Application>()
        RemoteSavedRegistry.resolveValidLocalFile(app, peer.id, entry)?.let { return@withContext Result.success(it) }
        downloadRemoteToCache(peer, entry, credentials, subDir = "blink_remote_preview")
    }

    // ---- Dual-pane direct cross-pane Copy / Move / Upload / Download / Zip Extract ----

    fun findDualPaneTransferConflicts(): List<String> {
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

    fun transferToOtherPane(move: Boolean, conflictPolicy: ConflictPolicy = ConflictPolicy.AUTO_RENAME) {
        val state = _uiState.value
        if (!state.isDualPane) return
        val srcId = state.activePane
        val dstId = srcId.opposite()
        val srcPane = state.pane(srcId)
        val dstPane = state.pane(dstId)
        val app = getApplication<Application>()

        val srcMode = srcPane.mode
        val dstMode = dstPane.mode

        if (srcMode is PaneMode.LocalZip && dstMode is PaneMode.LocalDir) {
            val selected = srcPane.selectedKeys
            if (selected.isEmpty()) return
            val zipFile = File(srcMode.zipPath)
            val destDir = File(dstMode.path)
            clearSelection(srcId)
            TransferManager.enqueueLocalOperation(
                context = app,
                title = "提取 ${zipFile.name} 到另一侧",
                destinationLabel = "已提取到 ${destDir.name}",
                locateLocalPath = destDir.absolutePath,
                block = { _ -> ZipArchiveBrowser.extractSelectedEntries(zipFile, selected, destDir) },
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
            if (dstMode.peer.protocol == RemoteProtocol.WEBDAV && dstMode.peer.basePath.isBlank() && dstMode.remotePath == "/") {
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

    fun resolveSavedLocalFile(peerId: String, entry: WebDavEntry): File? {
        return RemoteSavedRegistry.resolveValidLocalFile(getApplication(), peerId, entry)
    }

    fun defaultBlinkDownloadDir(): File = File(
        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
        "Blink"
    )

    private fun resolveUniqueLocalFile(dir: File, name: String): File {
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
    fun downloadRemoteEntryToDefaultDir(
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

    fun downloadSelectedRemoteToDefaultDir(paneId: PaneId = _uiState.value.activePane) {
        val pane = _uiState.value.pane(paneId)
        if (pane.mode !is PaneMode.RemoteDir) return
        val targets = pane.remoteEntries.filter { it.remotePath in pane.selectedKeys }
        if (targets.isEmpty()) return
        clearSelection(paneId)
        for (entry in targets) {
            downloadRemoteEntryToDefaultDir(paneId, entry)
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

    fun buildRemoteMediaUrl(peer: LanPeer, entry: WebDavEntry): String =
        webDavClient.buildDavUrl(peer, entry.remotePath, isDirectory = false)

    fun buildAuthHeader(credentials: PeerCredentials?): String? =
        webDavClient.buildAuthHeader(credentials)

    fun clearMessage() {
        _uiState.update { it.copy(message = null) }
    }

    fun showMessage(msg: String) {
        _uiState.update { it.copy(message = msg) }
    }

    private fun updatePane(id: PaneId, transform: (PaneState) -> PaneState) {
        _uiState.update { state ->
            if (id == PaneId.LEFT) state.copy(leftPane = transform(state.leftPane))
            else state.copy(rightPane = transform(state.rightPane))
        }
    }

    private fun copyUriToTempFile(app: Application, uri: Uri): Pair<File, String>? {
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

    companion object {
        /** Small files (`<= 20 MB`) save directly to local `Download/Blink` and open locally. */
        const val AUTO_SAVE_REMOTE_THRESHOLD_BYTES = 20L * 1024L * 1024L
    }
}
