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
import com.creeperof.blink.data.BlinkRootShell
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
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap


class WorkspaceViewModel(application: Application) : AndroidViewModel(application) {
    internal val localRepo = LocalFileRepository(application)
    internal val webDavClient = BlinkWebDavClient()
    internal val sftpClient = BlinkSftpClient()
    internal val smbClient = BlinkSmbClient()
    internal val nfsClient = BlinkNfsClient()
    private val peerStore = SavedPeerStore(application)
    private val settingsStore = AppSettingsStore(application)
    private val bookmarkStore = BookmarkStore(application)

    val internalStoragePath: String = Environment.getExternalStorageDirectory().absolutePath

    internal val _uiState = MutableStateFlow(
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
    private val remoteDirCache = RemoteDirectoryCache(
        maxEntries = 128,
        hotTtlMs = 4_000L,
        staleMaxAgeMs = 30L * 60_000L
    )
    private val paneLoadJobs = ConcurrentHashMap<PaneId, Job>()

    private fun launchPaneLoad(
        paneId: PaneId,
        dispatcher: kotlin.coroutines.CoroutineContext = kotlin.coroutines.EmptyCoroutineContext,
        block: suspend kotlinx.coroutines.CoroutineScope.() -> Unit
    ) {
        val job = viewModelScope.launch(dispatcher, block = block)
        paneLoadJobs.put(paneId, job)?.cancel()
    }

    internal fun invalidateRemoteCache(peerId: String) {
        remoteDirCache.invalidatePeer(peerId)
        TransferManager.invalidateUploadDirSnapshot(peerId)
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
        prewarmSavedRemoteConnections()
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

    internal fun invalidateMediaCaches() {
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
        val normTarget = BlinkRootShell.normalizePath(targetPath)
        val targetFile = File(normTarget)
        val parentPath = BlinkRootShell.normalizePath(targetFile.parentFile?.absolutePath ?: internalStoragePath)
        val scopeKey = "local:$parentPath"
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
        val prevNorm = (_uiState.value.pane(paneId).mode as? PaneMode.LocalDir)?.let { BlinkRootShell.normalizePath(it.path) }
        val wasSameDir = prevNorm == parentPath
        updatePane(paneId) {
            it.copy(
                mode = PaneMode.LocalDir(parentPath),
                localItems = if (wasSameDir) it.localItems else emptyList(),
                isLoading = if (wasSameDir) it.isLoading else true,
                openedCategoryFolderPath = null,
                selectedKeys = emptySet(),
                collapsedGroupIds = emptySet(),
                locateTargetKey = normTarget,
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
        val cached = remoteDirCache.lookup(peer.id, remotePath)
        val entries: List<WebDavEntry> = if (cached != null && !cached.needsBackgroundRevalidate) {
            cached.entries
        } else {
            val creds = (_uiState.value.leftPane.takeIf { (it.mode as? PaneMode.RemoteDir)?.peer?.id == peer.id }?.credentials)
                ?: (_uiState.value.rightPane.takeIf { (it.mode as? PaneMode.RemoteDir)?.peer?.id == peer.id }?.credentials)
                ?: peerStore.getCredentials(peer.id)
            val fetched = runCatching {
                withTimeout(12_000L) {
                    when (peer.protocol) {
                        RemoteProtocol.WEBDAV -> webDavClient.listDirectory(peer, remotePath, creds)
                        RemoteProtocol.SFTP -> sftpClient.listDirectory(peer, remotePath, creds)
                        RemoteProtocol.SMB -> smbClient.listDirectory(peer, remotePath, creds)
                        RemoteProtocol.NFS -> nfsClient.listDirectory(peer, remotePath)
                    }
                }
            }.getOrElse { err ->
                cached?.entries ?: throw err
            }
            remoteDirCache.put(peer.id, remotePath, fetched)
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
                val normInput = BlinkRootShell.normalizePath(if (input.startsWith("/")) input else "/$input")
                if (normInput == "/") {
                    openLocalDir("/", paneId)
                    return
                }
                val target = File(normInput)
                when {
                    target.exists() && target.isDirectory -> openLocalDir(normInput, paneId)
                    target.exists() && target.isFile -> {
                        locateLocalTarget(normInput, paneId)
                        showMessage("已定位到文件：${target.name}")
                    }
                    else -> {
                        viewModelScope.launch(Dispatchers.IO) {
                            val rootStat = BlinkRootShell.statSingle(normInput)
                            withContext(Dispatchers.Main) {
                                when {
                                    rootStat?.exists == true && rootStat.isDirectory -> openLocalDir(normInput, paneId)
                                    rootStat?.exists == true -> {
                                        locateLocalTarget(normInput, paneId)
                                        showMessage("已定位到文件：${target.name}")
                                    }
                                    else -> showMessage("目录不存在：$input")
                                }
                            }
                        }
                    }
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
        if (creds != null && (creds.username.isNotBlank() || creds.hasPrivateKey)) {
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
        val cleanPath = BlinkRootShell.normalizePath(path)
        val scopeKey = "local:$cleanPath"
        val resolved = settingsStore.resolveViewPrefs(scopeKey)
        val prevPath = (_uiState.value.pane(paneId).mode as? PaneMode.LocalDir)?.let { BlinkRootShell.normalizePath(it.path) }
        val changingDir = prevPath != cleanPath
        updatePane(paneId) {
            it.copy(
                mode = PaneMode.LocalDir(cleanPath),
                localItems = if (changingDir) emptyList() else it.localItems,
                isLoading = if (changingDir) true else it.isLoading,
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

    private fun prewarmSavedRemoteConnections() {
        viewModelScope.launch(Dispatchers.IO) {
            val candidates = _uiState.value.savedPeers.take(3)
            for (peer in candidates) {
                launch {
                    val creds = peerStore.getCredentials(peer.id)
                    withTimeoutOrNull(4_500L) {
                        when (peer.protocol) {
                            RemoteProtocol.SFTP -> {
                                if (!peer.requireAuth || (creds != null && (creds.username.isNotBlank() || creds.hasPrivateKey))) {
                                    BlinkSftpClient.prewarmControlSession(peer, creds)
                                }
                            }
                            RemoteProtocol.SMB -> {
                                if (peer.basePath.isNotBlank()) {
                                    BlinkSmbClient.prewarmShare(peer, creds)
                                }
                            }
                            else -> Unit
                        }
                    }
                }
            }
        }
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

    fun openRemoteZipArchive(
        peer: LanPeer,
        zipEntry: WebDavEntry,
        innerPath: String = "",
        paneId: PaneId = _uiState.value.activePane,
        fromHub: Boolean = false
    ) {
        setActivePane(paneId)
        val savedCreds = peerStore.getCredentials(peer.id)
        updatePane(paneId) {
            val existingPeer = (it.mode as? PaneMode.RemoteDir)?.peer ?: (it.mode as? PaneMode.RemoteZip)?.peer
            val creds = if (existingPeer?.id == peer.id && it.credentials != null) it.credentials else savedCreds
            it.copy(
                mode = PaneMode.RemoteZip(peer, zipEntry, innerPath, fromHub = fromHub),
                credentials = creds,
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

    suspend fun extractRemoteZipEntryToCache(
        peer: LanPeer,
        zipEntry: WebDavEntry,
        credentials: PeerCredentials?,
        entry: ZipVirtualEntry
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val cacheRoot = File(getApplication<Application>().cacheDir, "blink_zip_preview").apply { mkdirs() }
            val safeKey = "${peer.id}_${zipEntry.remotePath}_${zipEntry.lastModified}_${entry.entryPath}".hashCode().toUInt().toString(16)
            val dest = File(cacheRoot, "${safeKey}_${entry.name}")
            if (dest.isFile && entry.sizeBytes > 0L && dest.length() == entry.sizeBytes) {
                return@runCatching dest
            }
            RemoteZipArchiveBrowser.extractRemoteEntryToFile(peer, zipEntry, credentials, entry.entryPath, dest)
        }
    }

    fun extractSelectedZipEntries(paneId: PaneId = _uiState.value.activePane) {
        val pane = _uiState.value.pane(paneId)
        val selected = pane.selectedKeys
        if (selected.isEmpty()) return
        when (val mode = pane.mode) {
            is PaneMode.LocalZip -> {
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
            is PaneMode.RemoteZip -> {
                val stem = mode.zipEntry.name.substringBeforeLast('.', mode.zipEntry.name).ifBlank { "Archive" }
                val destDir = resolveUniqueLocalFile(defaultBlinkDownloadDir().apply { mkdirs() }, stem)
                val creds = pane.credentials
                clearSelection(paneId)
                TransferManager.enqueueLocalOperation(
                    context = getApplication(),
                    title = "在线提取 ${mode.zipEntry.name} (${selected.size}项)",
                    destinationLabel = "已提取到 Download/Blink/${destDir.name}/",
                    locateLocalPath = destDir.absolutePath,
                    block = { onProgress ->
                        RemoteZipArchiveBrowser.extractSelectedRemoteEntries(
                            peer = mode.peer,
                            zipEntry = mode.zipEntry,
                            credentials = creds,
                            entryPaths = selected,
                            destDir = destDir,
                            onProgress = onProgress
                        )
                    },
                    onFinished = { res ->
                        res.fold(
                            onSuccess = {
                                FolderTreeSizeCache.invalidateAncestors(destDir.absolutePath)
                                invalidateMediaCaches()
                                showMessage("已从远端 ZIP 提取选中内容到 Download/Blink/${destDir.name}/")
                            },
                            onFailure = { showMessage(it.message ?: "远端 ZIP 在线提取失败") }
                        )
                    }
                )
            }
            else -> Unit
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
        prewarmSavedRemoteConnections()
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
            is PaneMode.RemoteZip -> {
                val up = ZipArchiveBrowser.stepUpInnerDir(mode.innerPath)
                if (up != null) {
                    openRemoteZipArchive(mode.peer, mode.zipEntry, up, paneId, fromHub = mode.fromHub)
                } else {
                    val parentRemote = mode.zipEntry.remotePath.substringBeforeLast('/', "").ifEmpty { "/" }
                    openRemotePeer(mode.peer, parentRemote, paneId, fromHub = mode.fromHub)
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
                val targetPath = BlinkRootShell.normalizePath(mode.path)
                launchPaneLoad(paneId) {
                    if (!silent || pane.localItems.isEmpty()) {
                        updatePane(paneId) { it.copy(isLoading = true, error = null) }
                    }
                    val res = runCatching {
                        localRepo.listDirectory(File(targetPath), state.showHiddenFiles, pane.viewPrefs.sortSpec)
                    }
                    res.fold(
                        onSuccess = { list ->
                            updatePane(paneId) {
                                val curNorm = (it.mode as? PaneMode.LocalDir)?.let { m -> BlinkRootShell.normalizePath(m.path) }
                                if (curNorm == targetPath) {
                                    it.copy(localItems = list, isLoading = false, error = null, selectedKeys = emptySet())
                                } else it
                            }
                        },
                        onFailure = { err ->
                            if (err is kotlinx.coroutines.CancellationException) throw err
                            updatePane(paneId) {
                                val curNorm = (it.mode as? PaneMode.LocalDir)?.let { m -> BlinkRootShell.normalizePath(m.path) }
                                if (curNorm == targetPath) {
                                    it.copy(isLoading = false, error = err.message ?: "无法读取该目录（可能无权限）")
                                } else it
                            }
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
                launchPaneLoad(paneId) {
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
            is PaneMode.RemoteZip -> {
                launchPaneLoad(paneId, Dispatchers.IO) {
                    if (!silent || pane.zipEntries.isEmpty()) {
                        updatePane(paneId) { it.copy(isLoading = true, error = null, needsAuth = false) }
                    }
                    val creds = _uiState.value.pane(paneId).credentials
                    val res = runCatching {
                        withTimeout(15_000L) {
                            RemoteZipArchiveBrowser.listRemoteZipDirectory(
                                peer = mode.peer,
                                zipEntry = mode.zipEntry,
                                credentials = creds,
                                innerDir = mode.innerPath
                            )
                        }
                    }
                    res.fold(
                        onSuccess = { list ->
                            updatePane(paneId) {
                                if (it.mode == mode) {
                                    it.copy(zipEntries = list, isLoading = false, error = null, selectedKeys = emptySet())
                                } else it
                            }
                        },
                        onFailure = { err ->
                            if (err is BlinkRemoteException.AuthRequired) {
                                updatePane(paneId) { it.copy(isLoading = false, needsAuth = true) }
                            } else {
                                updatePane(paneId) { it.copy(isLoading = false, error = err.message ?: "无法在线读取远端压缩包目录") }
                            }
                        }
                    )
                }
            }
            is PaneMode.RemoteDir -> {
                val swrHit = remoteDirCache.lookup(mode.peer.id, mode.remotePath)
                if (swrHit != null) {
                    // Instant 0ms SWR render from cached snapshot (no loading spinner!)
                    val instantSorted = filterAndSortRemoteEntries(swrHit.entries, pane.viewPrefs)
                    updatePane(paneId) {
                        if (it.mode == mode) {
                            it.copy(
                                remoteEntries = instantSorted,
                                isLoading = false,
                                error = null,
                                needsAuth = false
                            )
                        } else it
                    }
                    if (!swrHit.needsBackgroundRevalidate && !silent) {
                        launchPaneLoad(paneId, Dispatchers.IO) {
                            val savedMap = computeSavedRemoteMap(mode.peer.id, instantSorted)
                            updatePane(paneId) {
                                if (it.mode == mode) it.copy(savedRemoteFiles = savedMap) else it
                            }
                        }
                        return
                    }
                } else if (!silent || pane.remoteEntries.isEmpty()) {
                    updatePane(paneId) { it.copy(isLoading = true, error = null, needsAuth = false) }
                }

                launchPaneLoad(paneId, Dispatchers.IO) {
                    if (swrHit != null) {
                        val cachedSavedMap = computeSavedRemoteMap(mode.peer.id, swrHit.entries)
                        updatePane(paneId) {
                            if (it.mode == mode) it.copy(savedRemoteFiles = cachedSavedMap) else it
                        }
                    }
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
                            remoteDirCache.put(mode.peer.id, mode.remotePath, list)
                            if (swrHit != null && swrHit.entries == list) {
                                return@fold
                            }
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
                                        selectedKeys = if (swrHit != null) it.selectedKeys else emptySet()
                                    )
                                } else it
                            }
                        },
                        onFailure = { err ->
                            if (err is kotlinx.coroutines.CancellationException && err !is kotlinx.coroutines.TimeoutCancellationException) {
                                throw err
                            }
                            if (err is BlinkRemoteException.AuthRequired) {
                                updatePane(paneId) { it.copy(isLoading = false, needsAuth = true) }
                            } else if (swrHit == null) {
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

    private fun sortRemoteEntries(entries: List<WebDavEntry>, spec: SortSpec): List<WebDavEntry> =
        FastFileSorter.sortRemoteEntries(entries, spec)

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
        if (initialCredentials != null && (initialCredentials.username.isNotBlank() || initialCredentials.hasPrivateKey)) {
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
            is PaneMode.LocalZip, is PaneMode.RemoteZip -> pane.zipEntries.map { it.entryPath }.toSet()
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
            is PaneMode.LocalZip, is PaneMode.RemoteZip -> pane.zipEntries.map { it.entryPath }.toSet()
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
                launchPaneLoad(paneId) {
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
                if (mode.peer.isVirtualShareRoot(mode.remotePath)) {
                    showMessage("请先进入具体共享目录再新建文件夹")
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
                launchPaneLoad(paneId) {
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
                if (mode.peer.isVirtualShareRoot(mode.remotePath)) {
                    showMessage("请先进入具体共享目录再新建文件")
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

    internal fun updatePane(id: PaneId, transform: (PaneState) -> PaneState) {
        _uiState.update { state ->
            if (id == PaneId.LEFT) state.copy(leftPane = transform(state.leftPane))
            else state.copy(rightPane = transform(state.rightPane))
        }
    }


    companion object {
        /** Small files (`<= 20 MB`) save directly to local `Download/Blink` and open locally. */
        const val AUTO_SAVE_REMOTE_THRESHOLD_BYTES = 20L * 1024L * 1024L
    }
}
