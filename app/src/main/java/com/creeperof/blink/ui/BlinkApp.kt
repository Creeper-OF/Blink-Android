package com.creeperof.blink.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.DriveFileMove
import androidx.compose.material.icons.automirrored.rounded.ViewSidebar
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.DriveFileRenameOutline
import androidx.compose.material.icons.rounded.FolderZip
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.BookmarkAdd
import androidx.compose.material.icons.rounded.CompareArrows
import androidx.compose.material.icons.rounded.Flip
import androidx.compose.material.icons.rounded.SelectAll
import androidx.compose.material.icons.rounded.Unarchive
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import com.creeperof.blink.BuildConfig
import com.creeperof.blink.data.AppSettingsStore
import com.creeperof.blink.data.AppThemeMode
import com.creeperof.blink.data.FileCategory
import com.creeperof.blink.data.LocalFileItem
import com.creeperof.blink.data.RemoteThumbRequest
import com.creeperof.blink.protocol.LanPeer
import com.creeperof.blink.protocol.PeerCredentials
import com.creeperof.blink.protocol.ReleaseUpdateInfo
import com.creeperof.blink.protocol.UpdateChecker
import com.creeperof.blink.protocol.RemoteProtocol
import com.creeperof.blink.protocol.RemoteStreamProxyServer
import com.creeperof.blink.protocol.WebDavEntry
import com.creeperof.blink.service.ClipboardSyncManager
import com.creeperof.blink.service.PhoneShareManager
import com.creeperof.blink.service.TransferManager
import com.creeperof.blink.ui.components.AddManualPeerDialog
import com.creeperof.blink.ui.components.ClipboardSyncDialog
import com.creeperof.blink.ui.components.ConfirmDeleteDialog
import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.NoteAdd
import com.creeperof.blink.data.CacheManager
import com.creeperof.blink.data.ConflictPolicy
import com.creeperof.blink.data.formatFileSize
import com.creeperof.blink.ui.components.RemoteFilePropertiesDialog
import com.creeperof.blink.ui.components.FilePropertiesDialog
import com.creeperof.blink.ui.components.PeerAuthDialog
import com.creeperof.blink.ui.components.PeerReorderDialog
import com.creeperof.blink.ui.components.PhoneShareDialog
import com.creeperof.blink.ui.components.TextInputDialog
import com.creeperof.blink.ui.components.TransferBanner
import androidx.media3.common.MimeTypes
import com.creeperof.blink.ui.components.RemoteBatchRenameDialog
import com.creeperof.blink.ui.viewer.ExternalSubtitleTrack
import com.creeperof.blink.ui.components.BatchRenameDialog
import com.creeperof.blink.ui.components.ViewOptionsDialog
import com.creeperof.blink.ui.workspace.computePaneDiffBadges
import com.creeperof.blink.ui.viewer.MediaViewerPayload
import com.creeperof.blink.ui.viewer.MediaViewerScreen
import com.creeperof.blink.ui.viewer.TextEditorScreen
import com.creeperof.blink.ui.viewer.isEditableTextFile
import com.creeperof.blink.ui.viewer.isEditableTextName
import com.creeperof.blink.ui.workspace.BlinkDrawerContent
import com.creeperof.blink.ui.workspace.ClipboardOp
import com.creeperof.blink.ui.workspace.PaneContentView
import com.creeperof.blink.ui.workspace.PaneId
import com.creeperof.blink.ui.workspace.PaneMode
import com.creeperof.blink.ui.workspace.WorkspaceViewModel
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

private data class RemoteEditSession(
    val localFile: File,
    val peer: LanPeer,
    val remoteParentDir: String,
    val remoteFileName: String,
    val credentials: PeerCredentials?
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BlinkApp(
    viewModel: WorkspaceViewModel = viewModel()
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val snackbarHostState = remember { SnackbarHostState() }

    val state by viewModel.uiState.collectAsState()
    val transferTasks by TransferManager.tasks.collectAsState()
    val clipboardState by ClipboardSyncManager.state.collectAsState()
    val phoneShareState by PhoneShareManager.state.collectAsState()

    var hasStoragePermission by remember { mutableStateOf(checkStoragePermission(context)) }
    var mediaPayload by remember { mutableStateOf<MediaViewerPayload?>(null) }
    var textEditorFile by remember { mutableStateOf<File?>(null) }
    var remoteEditSession by remember { mutableStateOf<RemoteEditSession?>(null) }
    var renameRemoteTarget by remember { mutableStateOf<WebDavEntry?>(null) }
    var batchRenameFiles by remember { mutableStateOf<List<File>?>(null) }
    var batchRenameRemoteEntries by remember { mutableStateOf<List<WebDavEntry>?>(null) }
    var reorderHomeTileId by remember { mutableStateOf<String?>(null) }
    var propertiesTarget by remember { mutableStateOf<File?>(null) }
    var remotePropertiesTarget by remember { mutableStateOf<Pair<LanPeer, WebDavEntry>?>(null) }
    var showPathJumpDialog by remember { mutableStateOf(false) }
    var showNewFileDialog by remember { mutableStateOf(false) }
    var pasteConflicts by remember { mutableStateOf<List<String>?>(null) }

    var showOverflowMenu by remember { mutableStateOf(false) }
    var showViewDialog by remember { mutableStateOf(false) }
    var showSearch by remember { mutableStateOf(false) }
    var showSettingsDialog by remember { mutableStateOf(false) }
    var showClipboardDialog by remember { mutableStateOf(false) }
    var showPhoneShareDialog by remember { mutableStateOf(false) }
    var showNewFolderDialog by remember { mutableStateOf(false) }
    var showZipDialog by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var showAddPeerDialog by remember { mutableStateOf(false) }
    var editingPeer by remember { mutableStateOf<LanPeer?>(null) }
    var reorderTargetPeer by remember { mutableStateOf<LanPeer?>(null) }
    var renameTarget by remember { mutableStateOf<File?>(null) }
    var singleDeleteLocal by remember { mutableStateOf<File?>(null) }
    var singleDeleteRemote by remember { mutableStateOf<WebDavEntry?>(null) }
    var lastBackPressMs by remember { mutableLongStateOf(0L) }

    val legacyPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        hasStoragePermission = checkStoragePermission(context)
        if (hasStoragePermission) viewModel.refreshStorageSpace()
    }

    val uploadPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) viewModel.uploadUriToActiveRemotePane(uri)
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasStoragePermission = checkStoragePermission(context)
                if (hasStoragePermission) viewModel.refreshStorageSpace()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(state.message) {
        state.message?.let {
            snackbarHostState.showSnackbar(it)
            viewModel.clearMessage()
        }
    }

    val activePaneState = state.activePaneState

    // Always handle system back when no full-screen overlay is active:
    // 1. Close drawer if open
    // 2. Step up inside active pane (including / -> Home and Remote / -> Home)
    // 3. On Home: require 2 back swipes within 2 seconds to exit app
    BackHandler(enabled = mediaPayload == null && textEditorFile == null && remoteEditSession == null) {
        when {
            drawerState.isOpen -> scope.launch { drawerState.close() }
            activePaneState.isSelectionMode || activePaneState.canStepUp -> viewModel.stepUp(state.activePane)
            else -> {
                val now = System.currentTimeMillis()
                if (now - lastBackPressMs <= 2000L) {
                    (context as? Activity)?.finish()
                } else {
                    lastBackPressMs = now
                    Toast.makeText(context, "再次滑动返回即可退出 Blink", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
    ModalNavigationDrawer(
        drawerState = drawerState,
        drawerContent = {
            BlinkDrawerContent(
                activePaneLabel = if (state.isDualPane) {
                    if (state.activePane == PaneId.LEFT) "左侧窗口" else "右侧窗口"
                } else {
                    "当前窗口"
                },
                activeMode = activePaneState.mode,
                bookmarks = state.bookmarks,
                externalVolumes = state.externalVolumes,
                remoteBookmarks = state.remoteBookmarks,
                savedPeers = state.savedPeers,
                clipboardSyncRunning = clipboardState.isRunning,
                clipboardPeerCount = clipboardState.onlinePeers.size,
                clipboardPort = if (clipboardState.isRunning) clipboardState.port else AppSettingsStore(context).clipboardPort,
                phoneShareRunning = phoneShareState.isRunning,
                onGoHome = {
                    scope.launch { drawerState.close() }
                    viewModel.navigateHome(state.activePane)
                },
                onOpenSystemRoot = {
                    scope.launch { drawerState.close() }
                    viewModel.openLocalDir("/", state.activePane)
                },
                onOpenInternalStorage = {
                    scope.launch { drawerState.close() }
                    viewModel.openLocalDir(viewModel.internalStoragePath, state.activePane)
                },
                onOpenBookmark = { path ->
                    scope.launch { drawerState.close() }
                    viewModel.openLocalDir(path, state.activePane)
                },
                onRemoveBookmark = { path -> viewModel.removeBookmark(path) },
                onOpenRemoteBookmark = { rbm ->
                    scope.launch { drawerState.close() }
                    viewModel.openRemoteBookmark(rbm, state.activePane)
                },
                onRemoveRemoteBookmark = { rbm -> viewModel.removeRemoteBookmark(rbm.peerId, rbm.remotePath) },
                onOpenRemotePeer = { peer ->
                    scope.launch { drawerState.close() }
                    viewModel.openRemotePeer(peer, "/", state.activePane)
                },
                onLongPressSavedPeer = { peer ->
                    scope.launch { drawerState.close() }
                    reorderTargetPeer = peer
                },
                onOpenRemoteHub = {
                    scope.launch { drawerState.close() }
                    viewModel.openRemoteHub(state.activePane)
                },
                onOpenClipboardSync = {
                    scope.launch { drawerState.close() }
                    showClipboardDialog = true
                },
                onOpenPhoneShare = {
                    scope.launch { drawerState.close() }
                    showPhoneShareDialog = true
                },
                onOpenSettings = {
                    scope.launch { drawerState.close() }
                    showSettingsDialog = true
                }
            )
        }
    ) {
        Scaffold(
            snackbarHost = { SnackbarHost(snackbarHostState) },
            topBar = {
                if (activePaneState.isSelectionMode) {
                    TopAppBar(
                        title = { Text("已选 ${activePaneState.selectedKeys.size} 项") },
                        navigationIcon = {
                            IconButton(onClick = { viewModel.clearSelection(state.activePane) }) {
                                Icon(Icons.Rounded.Close, contentDescription = "取消选择")
                            }
                        },
                        actions = {
                            if (state.isDualPane) {
                                IconButton(onClick = { viewModel.transferToOtherPane(move = false) }) {
                                    Icon(Icons.Rounded.ContentCopy, contentDescription = "复制到另一侧")
                                }
                                if (activePaneState.mode is PaneMode.LocalDir && state.otherPaneState.mode is PaneMode.LocalDir) {
                                    IconButton(onClick = { viewModel.transferToOtherPane(move = true) }) {
                                        Icon(Icons.AutoMirrored.Rounded.DriveFileMove, contentDescription = "移动到另一侧")
                                    }
                                }
                            } else if (activePaneState.mode is PaneMode.LocalDir ||
                                activePaneState.mode is PaneMode.LocalCategory ||
                                activePaneState.mode is PaneMode.RemoteDir
                            ) {
                                IconButton(onClick = { viewModel.startClipboard(ClipboardOp.COPY) }) {
                                    Icon(Icons.Rounded.ContentCopy, contentDescription = "复制")
                                }
                                IconButton(onClick = { viewModel.startClipboard(ClipboardOp.MOVE) }) {
                                    Icon(Icons.AutoMirrored.Rounded.DriveFileMove, contentDescription = "移动")
                                }
                            }

                            IconButton(onClick = { viewModel.selectAllInActivePane() }) {
                                Icon(Icons.Rounded.SelectAll, contentDescription = "全选")
                            }
                            IconButton(onClick = { viewModel.invertSelectionInActivePane() }) {
                                Icon(Icons.Rounded.Flip, contentDescription = "反选")
                            }
                            if (activePaneState.mode is PaneMode.LocalZip) {
                                IconButton(onClick = { viewModel.extractSelectedZipEntries(state.activePane) }) {
                                    Icon(Icons.Rounded.Unarchive, contentDescription = "提取选中")
                                }
                            } else {
                                if (activePaneState.mode is PaneMode.LocalDir || activePaneState.mode is PaneMode.LocalCategory) {
                                    if (activePaneState.selectedKeys.size == 1) {
                                        val singleFile = activePaneState.localItems
                                            .firstOrNull { it.path in activePaneState.selectedKeys }?.file
                                        IconButton(onClick = { propertiesTarget = singleFile }) {
                                            Icon(Icons.Rounded.Info, contentDescription = "属性")
                                        }
                                        IconButton(onClick = { renameTarget = singleFile }) {
                                            Icon(Icons.Rounded.DriveFileRenameOutline, contentDescription = "重命名")
                                        }
                                    } else if (activePaneState.selectedKeys.size >= 2) {
                                        IconButton(onClick = {
                                            val targets = activePaneState.localItems
                                                .filter { it.path in activePaneState.selectedKeys }
                                                .map { it.file }
                                            if (targets.isNotEmpty()) batchRenameFiles = targets
                                        }) {
                                            Icon(Icons.Rounded.DriveFileRenameOutline, contentDescription = "批量重命名")
                                        }
                                    }
                                    IconButton(onClick = {
                                        val files = activePaneState.localItems
                                            .filter { it.path in activePaneState.selectedKeys && !it.isDirectory }
                                            .map { it.file }
                                        if (files.isNotEmpty()) shareLocalFiles(context, files)
                                    }) {
                                        Icon(Icons.Rounded.Share, contentDescription = "分享")
                                    }
                                    if (activePaneState.mode is PaneMode.LocalDir) {
                                        IconButton(onClick = { showZipDialog = true }) {
                                            Icon(Icons.Rounded.FolderZip, contentDescription = "压缩")
                                        }
                                    }
                                } else if (activePaneState.mode is PaneMode.RemoteDir) {
                                    val rMode = activePaneState.mode
                                    if (activePaneState.selectedKeys.size == 1) {
                                        val singleEntry = activePaneState.remoteEntries
                                            .firstOrNull { it.remotePath in activePaneState.selectedKeys }
                                        if (singleEntry != null) {
                                            IconButton(onClick = { remotePropertiesTarget = rMode.peer to singleEntry }) {
                                                Icon(Icons.Rounded.Info, contentDescription = "远端属性")
                                            }
                                            IconButton(onClick = { renameRemoteTarget = singleEntry }) {
                                                Icon(Icons.Rounded.DriveFileRenameOutline, contentDescription = "重命名")
                                            }
                                            if (!singleEntry.isDirectory) {
                                                IconButton(onClick = {
                                                    scope.launch {
                                                        snackbarHostState.showSnackbar("正在缓冲以用其他应用打开：${singleEntry.name}...")
                                                        val res = viewModel.cacheRemoteFileForExternal(rMode.peer, singleEntry, activePaneState.credentials)
                                                        res.fold(
                                                            onSuccess = { cached -> openLocalFileWithExternalApp(context, cached) },
                                                            onFailure = { snackbarHostState.showSnackbar("打开失败：${it.message}") }
                                                        )
                                                    }
                                                }) {
                                                    Icon(Icons.AutoMirrored.Rounded.OpenInNew, contentDescription = "用其他应用打开")
                                                }
                                                IconButton(onClick = {
                                                    scope.launch {
                                                        snackbarHostState.showSnackbar("正在准备分享：${singleEntry.name}...")
                                                        val res = viewModel.cacheRemoteFileForExternal(rMode.peer, singleEntry, activePaneState.credentials)
                                                        res.fold(
                                                            onSuccess = { cached -> shareLocalFiles(context, listOf(cached)) },
                                                            onFailure = { snackbarHostState.showSnackbar("分享失败：${it.message}") }
                                                        )
                                                    }
                                                }) {
                                                    Icon(Icons.Rounded.Share, contentDescription = "分享")
                                                }
                                            }
                                        }
                                    } else if (activePaneState.selectedKeys.size >= 2) {
                                        IconButton(onClick = {
                                            val targets = activePaneState.remoteEntries
                                                .filter { it.remotePath in activePaneState.selectedKeys }
                                            if (targets.isNotEmpty()) batchRenameRemoteEntries = targets
                                        }) {
                                            Icon(Icons.Rounded.DriveFileRenameOutline, contentDescription = "远端批量重命名")
                                        }
                                    }
                                }
                                IconButton(onClick = { showDeleteConfirm = true }) {
                                    Icon(Icons.Rounded.Delete, contentDescription = "删除")
                                }
                            }
                        }
                    )
                } else {
                    TopAppBar(
                        navigationIcon = {
                            IconButton(onClick = { scope.launch { drawerState.open() } }) {
                                Icon(Icons.Rounded.Menu, contentDescription = "菜单")
                            }
                        },
                        title = {
                            val canJumpPath = !state.isDualPane && (activePaneState.mode is PaneMode.LocalDir || activePaneState.mode is PaneMode.RemoteDir)
                            Text(
                                text = if (state.isDualPane) "Blink · 双窗口" else activePaneState.headerTitle,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.titleMedium,
                                modifier = if (canJumpPath) {
                                    Modifier.clickable { showPathJumpDialog = true }
                                } else {
                                    Modifier
                                }
                            )
                        },
                        actions = {
                            if (activePaneState.canStepUp) {
                                IconButton(onClick = { viewModel.stepUp(state.activePane) }) {
                                    Icon(Icons.Rounded.ArrowUpward, contentDescription = "返回上级")
                                }
                            }
                            if (!state.isDualPane && (activePaneState.mode is PaneMode.LocalDir ||
                                    activePaneState.mode is PaneMode.LocalCategory ||
                                    activePaneState.mode is PaneMode.RemoteDir)
                            ) {
                                IconButton(onClick = {
                                    showSearch = !showSearch
                                    if (!showSearch) viewModel.setSearchQuery("")
                                }) {
                                    Icon(Icons.Rounded.Search, contentDescription = "搜索")
                                }
                            }
                            Box {
                                IconButton(onClick = { showOverflowMenu = true }) {
                                    Icon(Icons.Rounded.MoreVert, contentDescription = "更多选项")
                                }
                                DropdownMenu(
                                    expanded = showOverflowMenu,
                                    onDismissRequest = { showOverflowMenu = false }
                                ) {
                                    DropdownMenuItem(
                                        text = { Text("查看") },
                                        leadingIcon = { Icon(Icons.Rounded.Tune, contentDescription = null) },
                                        onClick = {
                                            showOverflowMenu = false
                                            showViewDialog = true
                                        }
                                    )
                                    DropdownMenuItem(
                                        text = { Text(if (state.isDualPane) "关闭双窗口（单窗口）" else "双窗口") },
                                        leadingIcon = { Icon(Icons.AutoMirrored.Rounded.ViewSidebar, contentDescription = null) },
                                        onClick = {
                                            showOverflowMenu = false
                                            viewModel.toggleDualPane()
                                        }
                                    )
                                    if (state.isDualPane) {
                                        DropdownMenuItem(
                                            text = { Text(if (state.isDiffMode) "关闭差异对比" else "双窗口差异对比") },
                                            leadingIcon = { Icon(Icons.Rounded.CompareArrows, contentDescription = null) },
                                            onClick = {
                                                showOverflowMenu = false
                                                viewModel.toggleDiffMode()
                                            }
                                        )
                                    }
                                    if (activePaneState.mode is PaneMode.LocalDir || activePaneState.mode is PaneMode.RemoteDir) {
                                        DropdownMenuItem(
                                            text = { Text("复制或跳转路径") },
                                            leadingIcon = { Icon(Icons.Rounded.ContentCopy, contentDescription = null) },
                                            onClick = {
                                                showOverflowMenu = false
                                                showPathJumpDialog = true
                                            }
                                        )
                                        DropdownMenuItem(
                                            text = { Text("收藏当前目录") },
                                            leadingIcon = { Icon(Icons.Rounded.BookmarkAdd, contentDescription = null) },
                                            onClick = {
                                                showOverflowMenu = false
                                                viewModel.bookmarkActiveDir()
                                            }
                                        )
                                        DropdownMenuItem(
                                            text = { Text("新建文件夹") },
                                            leadingIcon = { Icon(Icons.Rounded.CreateNewFolder, contentDescription = null) },
                                            onClick = {
                                                showOverflowMenu = false
                                                showNewFolderDialog = true
                                            }
                                        )
                                        DropdownMenuItem(
                                            text = { Text("新建文件") },
                                            leadingIcon = { Icon(Icons.Rounded.NoteAdd, contentDescription = null) },
                                            onClick = {
                                                showOverflowMenu = false
                                                showNewFileDialog = true
                                            }
                                        )
                                    }
                                    DropdownMenuItem(
                                        text = { Text("刷新") },
                                        leadingIcon = { Icon(Icons.Rounded.Refresh, contentDescription = null) },
                                        onClick = {
                                            showOverflowMenu = false
                                            viewModel.refreshPane(state.activePane)
                                        }
                                    )
                                    DropdownMenuItem(
                                        text = { Text("设置") },
                                        onClick = {
                                            showOverflowMenu = false
                                            showSettingsDialog = true
                                        }
                                    )
                                }
                            }
                        }
                    )
                }
            },
            bottomBar = {
                if (state.isDualPane) {
                    Surface(tonalElevation = 3.dp) {
                        Row(
                            horizontalArrangement = Arrangement.SpaceEvenly,
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp)
                        ) {
                            IconButton(
                                onClick = { viewModel.stepUp(state.activePane) },
                                enabled = activePaneState.canStepUp
                            ) {
                                Icon(Icons.Rounded.ArrowUpward, contentDescription = "返回上级")
                            }
                            IconButton(onClick = { viewModel.swapPanes() }) {
                                Icon(Icons.Rounded.SwapHoriz, contentDescription = "左右窗口互换")
                            }
                            IconButton(
                                onClick = { showNewFolderDialog = true },
                                enabled = activePaneState.mode is PaneMode.LocalDir || activePaneState.mode is PaneMode.RemoteDir
                            ) {
                                Icon(Icons.Rounded.CreateNewFolder, contentDescription = "新建文件夹")
                            }
                            IconButton(onClick = { viewModel.refreshPane(state.activePane) }) {
                                Icon(Icons.Rounded.Refresh, contentDescription = "刷新")
                            }
                        }
                    }
                }
            },
            floatingActionButton = {
                val remoteMode = activePaneState.mode as? PaneMode.RemoteDir
                val canUploadHere = remoteMode != null &&
                    (remoteMode.peer.protocol != RemoteProtocol.WEBDAV ||
                        remoteMode.peer.basePath.isNotBlank() ||
                        remoteMode.remotePath != "/")
                if (!state.isDualPane && canUploadHere) {
                    FloatingActionButton(onClick = { uploadPicker.launch(arrayOf("*/*")) }) {
                        Icon(Icons.Rounded.CloudUpload, contentDescription = "上传本地文件")
                    }
                }
            }
        ) { padding ->
            if (!hasStoragePermission) {
                StoragePermissionView(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(padding),
                    onRequest = {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            val intent = Intent(
                                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                Uri.parse("package:${context.packageName}")
                            )
                            runCatching { context.startActivity(intent) }.onFailure {
                                context.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                            }
                        } else {
                            legacyPermLauncher.launch(
                                arrayOf(
                                    Manifest.permission.READ_EXTERNAL_STORAGE,
                                    Manifest.permission.WRITE_EXTERNAL_STORAGE
                                )
                            )
                        }
                    }
                )
                return@Scaffold
            }

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
            ) {
                TransferBanner(
                    tasks = transferTasks,
                    onDismissCompleted = { TransferManager.dismissCompleted() }
                )

                if (showSearch && !state.isDualPane) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        OutlinedTextField(
                            value = state.searchQuery,
                            onValueChange = viewModel::setSearchQuery,
                            placeholder = { Text(if (state.searchRecursive) "搜索当前及所有子目录..." else "搜索当前目录...") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        if (activePaneState.mode is PaneMode.LocalDir || activePaneState.mode is PaneMode.RemoteDir) {
                            FilterChip(
                                selected = state.searchRecursive,
                                onClick = { viewModel.setSearchRecursive(!state.searchRecursive) },
                                label = { Text("子目录") }
                            )
                        }
                    }
                }

                if (!state.isDualPane && state.clipboard != null &&
                    (activePaneState.mode is PaneMode.LocalDir || activePaneState.mode is PaneMode.RemoteDir)
                ) {
                    val clip = state.clipboard!!
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Text(
                                text = "${if (clip.op == ClipboardOp.COPY) "复制" else "移动"} ${clip.summaryLabel}",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            Row {
                                TextButton(onClick = { viewModel.cancelClipboard() }) { Text("取消") }
                                Button(
                                    onClick = {
                                        val conflicts = viewModel.findClipboardConflictsInActivePane()
                                        if (conflicts.isNotEmpty()) {
                                            pasteConflicts = conflicts
                                        } else {
                                            viewModel.pasteClipboardToActivePane(ConflictPolicy.AUTO_RENAME)
                                        }
                                    }
                                ) {
                                    Icon(Icons.Rounded.ContentPaste, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.size(4.dp))
                                    Text("粘贴")
                                }
                            }
                        }
                    }
                }

                AnimatedContent(
                    targetState = state.isDualPane,
                    transitionSpec = {
                        fadeIn(spring(stiffness = Spring.StiffnessMediumLow)) togetherWith
                            fadeOut(spring(stiffness = Spring.StiffnessMedium))
                    },
                    label = "pane_mode_transition",
                    modifier = Modifier.weight(1f).fillMaxWidth()
                ) { dual ->
                    if (dual) {
                        Row(modifier = Modifier.fillMaxSize()) {
                            PaneSlot(
                                paneId = PaneId.LEFT,
                                viewModel = viewModel,
                                context = context,
                                onOpenMedia = { mediaPayload = it },
                                onOpenTextEditor = { textEditorFile = it },
                                onRequestAddManualPeer = { showAddPeerDialog = true },
                                onLongPressSavedPeer = { reorderTargetPeer = it },
                                onLocalRename = { renameTarget = it },
                                onLocalDelete = { singleDeleteLocal = it },
                                onLocalProperties = { propertiesTarget = it },
                                onRemoteRename = { renameRemoteTarget = it },
                                onRemoteDelete = { singleDeleteRemote = it },
                                onOpenRemoteTextEditor = { remoteEditSession = it },
                                onLongPressHomeTile = { reorderHomeTileId = it },
                                modifier = Modifier.weight(1f).fillMaxHeight()
                            )
                            VerticalDivider(thickness = 1.dp)
                            PaneSlot(
                                paneId = PaneId.RIGHT,
                                viewModel = viewModel,
                                context = context,
                                onOpenMedia = { mediaPayload = it },
                                onOpenTextEditor = { textEditorFile = it },
                                onRequestAddManualPeer = { showAddPeerDialog = true },
                                onLongPressSavedPeer = { reorderTargetPeer = it },
                                onLocalRename = { renameTarget = it },
                                onLocalDelete = { singleDeleteLocal = it },
                                onLocalProperties = { propertiesTarget = it },
                                onRemoteRename = { renameRemoteTarget = it },
                                onRemoteDelete = { singleDeleteRemote = it },
                                onOpenRemoteTextEditor = { remoteEditSession = it },
                                onLongPressHomeTile = { reorderHomeTileId = it },
                                modifier = Modifier.weight(1f).fillMaxHeight()
                            )
                        }
                    } else {
                        PaneSlot(
                            paneId = PaneId.LEFT,
                            viewModel = viewModel,
                            context = context,
                            onOpenMedia = { mediaPayload = it },
                            onOpenTextEditor = { textEditorFile = it },
                            onRequestAddManualPeer = { showAddPeerDialog = true },
                            onLongPressSavedPeer = { reorderTargetPeer = it },
                            onLocalRename = { renameTarget = it },
                            onLocalDelete = { singleDeleteLocal = it },
                            onLocalProperties = { propertiesTarget = it },
                            onRemoteRename = { renameRemoteTarget = it },
                                onRemoteDelete = { singleDeleteRemote = it },
                                onOpenRemoteTextEditor = { remoteEditSession = it },
                                onLongPressHomeTile = { reorderHomeTileId = it },
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                }
            }
        }
    }

    mediaPayload?.let { activeMedia ->
        MediaViewerScreen(
            payload = activeMedia,
            onLocalFileDeleted = { viewModel.refreshPane(state.activePane, silent = true) },
            onBack = { mediaPayload = null }
        )
    }

    textEditorFile?.let { editingFile ->
        TextEditorScreen(
            file = editingFile,
            onBack = {
                textEditorFile = null
                viewModel.refreshPane(state.activePane, silent = true)
            }
        )
    }

    remoteEditSession?.let { session ->
        TextEditorScreen(
            file = session.localFile,
            displayTitle = "${session.remoteFileName}（远端）",
            onAfterSave = {
                viewModel.uploadCachedFileToRemote(
                    peer = session.peer,
                    remoteParentDir = session.remoteParentDir,
                    localFile = session.localFile,
                    remoteFileName = session.remoteFileName,
                    credentials = session.credentials
                )
            },
            onBack = {
                remoteEditSession = null
                viewModel.refreshPane(state.activePane, silent = true)
            }
        )
    }
    }

    val authPaneId = when {
        state.leftPane.needsAuth -> PaneId.LEFT
        state.isDualPane && state.rightPane.needsAuth -> PaneId.RIGHT
        else -> null
    }
    if (authPaneId != null) {
        val authPane = state.pane(authPaneId)
        val peerName = (authPane.mode as? PaneMode.RemoteDir)?.peer?.deviceName ?: "远端存储"
        PeerAuthDialog(
            peerName = peerName,
            initialCredentials = authPane.credentials,
            onDismiss = { viewModel.dismissAuth(authPaneId) },
            onConfirm = { creds -> viewModel.submitCredentials(authPaneId, creds) }
        )
    }

    if (showViewDialog) {
        val activePrefs = activePaneState.viewPrefs
        ViewOptionsDialog(
            targetLabel = activePaneState.headerTitle,
            viewLayoutMode = activePrefs.layoutMode,
            waterfallOrientation = activePrefs.waterfallOrientation,
            categoryGrouped = activePrefs.categoryGrouped,
            showHiddenFiles = state.showHiddenFiles,
            sortSpec = activePrefs.sortSpec,
            showGroupingOption = activePaneState.mode is PaneMode.LocalCategory,
            onSelectLayoutMode = { viewModel.setViewLayoutMode(it) },
            onSelectWaterfallOrientation = { viewModel.setWaterfallOrientation(it) },
            onSelectCategoryGrouped = { viewModel.setCategoryGrouped(it) },
            onToggleHiddenFiles = { viewModel.setShowHiddenFiles(it) },
            onSelectSortSpec = { viewModel.setSortSpec(it) },
            onApplyScope = { viewModel.applyActivePaneViewScope(it) },
            onDismiss = { showViewDialog = false }
        )
    }

    if (showSettingsDialog) {
        SettingsDialog(
            showSystemStorage = state.showSystemStorage,
            showHiddenFiles = state.showHiddenFiles,
            themeMode = state.themeMode,
            onToggleSystemStorage = { viewModel.setShowSystemStorage(it) },
            onToggleHiddenFiles = { viewModel.setShowHiddenFiles(it) },
            onSelectThemeMode = { viewModel.setThemeMode(it) },
            onDismiss = { showSettingsDialog = false }
        )
    }

    propertiesTarget?.let { target ->
        FilePropertiesDialog(
            file = target,
            onDismiss = { propertiesTarget = null },
            onCopiedPath = { scope.launch { snackbarHostState.showSnackbar("已复制路径") } }
        )
    }

    remotePropertiesTarget?.let { (peer, entry) ->
        RemoteFilePropertiesDialog(
            peer = peer,
            entry = entry,
            onDismiss = { remotePropertiesTarget = null },
            onCopiedPath = { scope.launch { snackbarHostState.showSnackbar("已复制远端路径") } }
        )
    }

    if (showNewFileDialog) {
        TextInputDialog(
            title = "新建文件",
            label = "文件名（如 note.txt）",
            initialValue = "",
            confirmLabel = "创建",
            onDismiss = { showNewFileDialog = false },
            onConfirm = { name ->
                showNewFileDialog = false
                viewModel.createFileInActivePane(name)
            }
        )
    }

    if (showPathJumpDialog) {
        val currentPath = when (val m = activePaneState.mode) {
            is PaneMode.LocalDir -> m.path
            is PaneMode.RemoteDir -> m.remotePath
            else -> ""
        }
        val isRemote = activePaneState.mode is PaneMode.RemoteDir
        PathJumpDialog(
            currentPath = currentPath,
            isRemote = isRemote,
            onDismiss = { showPathJumpDialog = false },
            onCopy = { pathText ->
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("Path", pathText))
                scope.launch { snackbarHostState.showSnackbar("已复制路径：$pathText") }
            },
            onJump = { newPath ->
                showPathJumpDialog = false
                viewModel.jumpToPath(newPath, state.activePane)
            }
        )
    }

    pasteConflicts?.let { conflicts ->
        AlertDialog(
            onDismissRequest = { pasteConflicts = null },
            title = { Text("发现 ${conflicts.size} 个同名文件") },
            text = {
                val preview = conflicts.take(3).joinToString("、") + if (conflicts.size > 3) " 等" else ""
                Text("目标目录已存在：$preview。请选择处理方式：")
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = {
                        pasteConflicts = null
                        viewModel.pasteClipboardToActivePane(ConflictPolicy.SKIP)
                    }) { Text("跳过") }
                    TextButton(onClick = {
                        pasteConflicts = null
                        viewModel.pasteClipboardToActivePane(ConflictPolicy.OVERWRITE)
                    }) { Text("覆盖") }
                    TextButton(onClick = {
                        pasteConflicts = null
                        viewModel.pasteClipboardToActivePane(ConflictPolicy.AUTO_RENAME)
                    }) { Text("自动改名") }
                }
            },
            dismissButton = {
                TextButton(onClick = { pasteConflicts = null }) { Text("取消") }
            }
        )
    }

    if (showClipboardDialog) {
        ClipboardSyncDialog(
            onDismiss = { showClipboardDialog = false },
            onNotice = { msg -> scope.launch { snackbarHostState.showSnackbar(msg) } }
        )
    }

    if (showPhoneShareDialog) {
        PhoneShareDialog(
            onDismiss = { showPhoneShareDialog = false },
            onNotice = { msg -> scope.launch { snackbarHostState.showSnackbar(msg) } }
        )
    }

    reorderTargetPeer?.let { target ->
        val idx = state.savedPeers.indexOfFirst { it.id == target.id }
        PeerReorderDialog(
            peer = target,
            canMoveUp = idx > 0,
            canMoveDown = idx >= 0 && idx < state.savedPeers.lastIndex,
            onEdit = {
                editingPeer = target
                showAddPeerDialog = true
            },
            onPinTop = { viewModel.pinSavedPeerToTop(target.id) },
            onMoveUp = { viewModel.moveSavedPeerUp(target.id) },
            onMoveDown = { viewModel.moveSavedPeerDown(target.id) },
            onDelete = { viewModel.removeSavedPeer(target.id) },
            onDismiss = { reorderTargetPeer = null }
        )
    }

    if (showNewFolderDialog) {
        TextInputDialog(
            title = "新建文件夹",
            label = "文件夹名称",
            onDismiss = { showNewFolderDialog = false },
            onConfirm = { name ->
                showNewFolderDialog = false
                viewModel.createFolderInActivePane(name)
            }
        )
    }

    renameTarget?.let { target ->
        TextInputDialog(
            title = "重命名",
            label = "新名称",
            initialValue = target.name,
            onDismiss = { renameTarget = null },
            onConfirm = { newName ->
                renameTarget = null
                viewModel.renameLocalFile(target, newName, state.activePane)
            }
        )
    }

    renameRemoteTarget?.let { target ->
        TextInputDialog(
            title = "远端重命名",
            label = "新名称",
            initialValue = target.name,
            onDismiss = { renameRemoteTarget = null },
            onConfirm = { newName ->
                renameRemoteTarget = null
                viewModel.renameRemoteEntry(target, newName, state.activePane)
            }
        )
    }

    batchRenameFiles?.let { files ->
        BatchRenameDialog(
            files = files,
            onDismiss = { batchRenameFiles = null },
            onConfirm = { plan ->
                batchRenameFiles = null
                viewModel.batchRenameLocalFiles(plan, state.activePane)
            }
        )
    }

    batchRenameRemoteEntries?.let { entries ->
        RemoteBatchRenameDialog(
            entries = entries,
            onDismiss = { batchRenameRemoteEntries = null },
            onConfirm = { plan ->
                batchRenameRemoteEntries = null
                viewModel.batchRenameRemoteEntries(plan, state.activePane)
            }
        )
    }

    reorderHomeTileId?.let { tileId ->
        AlertDialog(
            onDismissRequest = { reorderHomeTileId = null },
            title = { Text("调整主页卡片顺序") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    TextButton(onClick = { viewModel.moveHomeTile(tileId, -1); reorderHomeTileId = null }) { Text("向前移动一位") }
                    TextButton(onClick = { viewModel.moveHomeTile(tileId, +1); reorderHomeTileId = null }) { Text("向后移动一位") }
                    TextButton(onClick = { viewModel.pinHomeTileToTop(tileId); reorderHomeTileId = null }) { Text("置顶到首位") }
                    TextButton(onClick = { viewModel.resetHomeTileOrder(); reorderHomeTileId = null }) { Text("恢复默认顺序") }
                }
            },
            confirmButton = {
                TextButton(onClick = { reorderHomeTileId = null }) { Text("关闭") }
            }
        )
    }

    if (showZipDialog) {
        TextInputDialog(
            title = "压缩为 ZIP",
            label = "压缩包名称",
            initialValue = "BlinkArchive",
            confirmLabel = "压缩",
            onDismiss = { showZipDialog = false },
            onConfirm = { name ->
                showZipDialog = false
                viewModel.zipSelectedInActivePane(name)
            }
        )
    }

    if (showDeleteConfirm) {
        ConfirmDeleteDialog(
            title = "确认删除",
            message = "确定要删除选中的 ${activePaneState.selectedKeys.size} 个项目吗？",
            onDismiss = { showDeleteConfirm = false },
            onConfirm = {
                showDeleteConfirm = false
                viewModel.deleteSelectedInActivePane()
            }
        )
    }

    singleDeleteLocal?.let { file ->
        ConfirmDeleteDialog(
            title = "确认删除",
            message = "确定要永久删除「${file.name}」吗？",
            onDismiss = { singleDeleteLocal = null },
            onConfirm = {
                singleDeleteLocal = null
                viewModel.deleteSelectedInActivePane(explicitLocal = listOf(file))
            }
        )
    }

    singleDeleteRemote?.let { entry ->
        ConfirmDeleteDialog(
            title = "删除远端文件",
            message = "确定要删除远端的「${entry.name}」吗？（只读共享将自动拒绝）",
            onDismiss = { singleDeleteRemote = null },
            onConfirm = {
                singleDeleteRemote = null
                viewModel.deleteSelectedInActivePane(explicitRemote = entry)
            }
        )
    }

    if (showAddPeerDialog) {
        val editing = editingPeer
        AddManualPeerDialog(
            editingPeer = editing,
            onDismiss = {
                showAddPeerDialog = false
                editingPeer = null
            },
            onConfirm = { peer, creds ->
                showAddPeerDialog = false
                if (editing != null) {
                    viewModel.updateSavedPeer(editing.id, peer.copy(isManual = editing.isManual), creds)
                } else {
                    viewModel.addManualPeer(peer, creds)
                }
                editingPeer = null
            }
        )
    }
}

@Composable
private fun PaneSlot(
    paneId: PaneId,
    viewModel: WorkspaceViewModel,
    context: Context,
    onOpenMedia: (MediaViewerPayload) -> Unit,
    onOpenTextEditor: (File) -> Unit,
    onRequestAddManualPeer: () -> Unit,
    onLongPressSavedPeer: (LanPeer) -> Unit,
    onLocalRename: (File) -> Unit,
    onLocalDelete: (File) -> Unit,
    onLocalProperties: (File) -> Unit,
    onRemoteRename: (WebDavEntry) -> Unit,
    onRemoteDelete: (WebDavEntry) -> Unit,
    onOpenRemoteTextEditor: (RemoteEditSession) -> Unit,
    onLongPressHomeTile: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val state by viewModel.uiState.collectAsState()
    val pane = state.pane(paneId)
    val isActive = state.activePane == paneId
    val paneScope = rememberCoroutineScope()

    PaneContentView(
        paneId = paneId,
        pane = pane,
        isDualPane = state.isDualPane,
        isActive = isActive,
        viewLayoutMode = pane.viewPrefs.layoutMode,
        gridColumns = state.gridColumns,
        onGridColumnsChange = { viewModel.setGridColumns(it) },
        waterfallColumns = state.waterfallColumns,
        onWaterfallColumnsChange = { viewModel.setWaterfallColumns(it) },
        waterfallOrientation = pane.viewPrefs.waterfallOrientation,
        categoryGrouped = pane.viewPrefs.categoryGrouped,
        searchQuery = state.searchQuery,
        recursiveSearchResults = state.recursiveSearchResults,
        remoteRecursiveSearchResults = state.remoteRecursiveSearchResults,
        externalVolumes = state.externalVolumes,
        onOpenExternalVolume = { path -> viewModel.openLocalDir(path, paneId) },
        showSystemStorage = state.showSystemStorage,
        storageSpace = state.storageSpace,
        savedPeers = state.savedPeers,
        unsavedDiscoveredPeers = state.unsavedDiscoveredPeers,
        isScanningPeers = state.isScanningPeers,
        onFocusPane = { viewModel.setActivePane(paneId) },
        onStepUp = { viewModel.stepUp(paneId) },
        onOpenMainStorage = { viewModel.openLocalDir(viewModel.internalStoragePath, paneId) },
        onOpenSystemRoot = { viewModel.openLocalDir("/", paneId) },
        onOpenDownload = { viewModel.openCategory(FileCategory.DOWNLOAD, paneId) },
        onOpenCategory = { viewModel.openCategory(it, paneId) },
        onOpenCategoryFolder = { viewModel.openCategoryFolder(it, paneId) },
        onOpenCloud = { viewModel.openCloudPlaceholder(paneId) },
        onOpenRemoteHub = { viewModel.openRemoteHub(paneId) },
        onScanPeers = { viewModel.scanLanPeers() },
        onRequestAddManualPeer = onRequestAddManualPeer,
        onSaveDiscoveredPeer = { viewModel.saveDiscoveredPeer(it) },
        onLongPressSavedPeer = onLongPressSavedPeer,
        onOpenRemotePeer = { viewModel.openRemotePeer(it, "/", paneId, fromHub = true) },
        onLocalItemClick = { item ->
            if (pane.isSelectionMode) {
                viewModel.toggleSelection(paneId, item.path)
            } else {
                handleLocalOpen(context, item, paneId, viewModel, onOpenMedia, onOpenTextEditor)
            }
        },
        onLocalItemLongClick = { item -> viewModel.toggleSelection(paneId, item.path) },
        onLocalRename = onLocalRename,
        onLocalDelete = onLocalDelete,
        onLocalUnzip = { viewModel.unzipLocalFile(it, paneId) },
        onLocalProperties = onLocalProperties,
        onRemoteEntryClick = { entry ->
            if (pane.isSelectionMode) {
                viewModel.toggleSelection(paneId, entry.remotePath)
            } else {
                val remoteMode = pane.mode as? PaneMode.RemoteDir ?: return@PaneContentView
                when {
                    entry.isDirectory -> viewModel.openRemotePeer(remoteMode.peer, entry.remotePath, paneId, fromHub = remoteMode.fromHub)
                    !entry.isDirectory && isEditableTextName(entry.name, entry.sizeBytes) -> {
                        paneScope.launch {
                            Toast.makeText(context, "正在载入远端文本…", Toast.LENGTH_SHORT).show()
                            val res = viewModel.downloadRemoteToCache(
                                peer = remoteMode.peer,
                                entry = entry,
                                credentials = pane.credentials,
                                subDir = "blink_remote_edit"
                            )
                            res.fold(
                                onSuccess = { localTemp ->
                                    val parentDir = entry.remotePath.substringBeforeLast('/', "").ifEmpty { "/" }
                                    onOpenRemoteTextEditor(
                                        RemoteEditSession(
                                            localFile = localTemp,
                                            peer = remoteMode.peer,
                                            remoteParentDir = parentDir,
                                            remoteFileName = entry.name,
                                            credentials = pane.credentials
                                        )
                                    )
                                },
                                onFailure = { err ->
                                    Toast.makeText(context, "载入失败：${err.message}", Toast.LENGTH_SHORT).show()
                                }
                            )
                        }
                    }
                    remoteMode.peer.protocol == RemoteProtocol.WEBDAV &&
                        (entry.isImage || entry.isVideo || entry.isAudio) -> {
                        val authHeader = viewModel.buildAuthHeader(pane.credentials)
                        if (entry.isImage) {
                            val images = pane.remoteEntries.filter { it.isImage }
                            val idx = images.indexOfFirst { it.remotePath == entry.remotePath }.coerceAtLeast(0)
                            val gallery = images.map { img ->
                                MediaViewerPayload(
                                    title = img.name,
                                    remoteUrl = viewModel.buildRemoteMediaUrl(remoteMode.peer, img),
                                    authHeader = authHeader
                                )
                            }
                            onOpenMedia(
                                MediaViewerPayload(
                                    title = entry.name,
                                    remoteUrl = viewModel.buildRemoteMediaUrl(remoteMode.peer, entry),
                                    authHeader = authHeader,
                                    galleryItems = gallery,
                                    initialIndex = idx
                                )
                            )
                        } else {
                            val siblings = pane.remoteEntries.filter { if (entry.isVideo) it.isVideo else it.isAudio }
                            val idx = siblings.indexOfFirst { it.remotePath == entry.remotePath }.coerceAtLeast(0)
                            val playlist = siblings.map { sEntry ->
                                MediaViewerPayload(
                                    title = sEntry.name,
                                    remoteUrl = viewModel.buildRemoteMediaUrl(remoteMode.peer, sEntry),
                                    authHeader = authHeader,
                                    isVideo = sEntry.isVideo,
                                    isAudio = sEntry.isAudio,
                                    externalSubtitles = if (sEntry.isVideo) {
                                        findRemoteSubtitles(sEntry.name, pane.remoteEntries) { sub ->
                                            viewModel.buildRemoteMediaUrl(remoteMode.peer, sub)
                                        }
                                    } else emptyList()
                                )
                            }
                            onOpenMedia(
                                MediaViewerPayload(
                                    title = entry.name,
                                    remoteUrl = viewModel.buildRemoteMediaUrl(remoteMode.peer, entry),
                                    authHeader = authHeader,
                                    isVideo = entry.isVideo,
                                    isAudio = entry.isAudio,
                                    galleryItems = playlist,
                                    initialIndex = idx,
                                    externalSubtitles = playlist.getOrNull(idx)?.externalSubtitles.orEmpty()
                                )
                            )
                        }
                    }
                    !entry.isDirectory && entry.isImage -> {
                        val images = pane.remoteEntries.filter { it.isImage }
                        val idx = images.indexOfFirst { it.remotePath == entry.remotePath }.coerceAtLeast(0)
                        val gallery = images.map { img ->
                            MediaViewerPayload(
                                title = img.name,
                                lazyFileLoader = {
                                    viewModel.downloadRemoteToCache(
                                        peer = remoteMode.peer,
                                        entry = img,
                                        credentials = pane.credentials,
                                        subDir = "blink_remote_preview"
                                    ).getOrNull()
                                }
                            )
                        }
                        onOpenMedia(
                            MediaViewerPayload(
                                title = entry.name,
                                galleryItems = gallery,
                                initialIndex = idx,
                                lazyFileLoader = gallery.getOrNull(idx)?.lazyFileLoader
                            )
                        )
                    }
                    !entry.isDirectory && (entry.isVideo || entry.isAudio) -> {
                        val siblings = pane.remoteEntries.filter { if (entry.isVideo) it.isVideo else it.isAudio }
                        val idx = siblings.indexOfFirst { it.remotePath == entry.remotePath }.coerceAtLeast(0)
                        val playlist = siblings.map { sEntry ->
                            val url = RemoteStreamProxyServer.registerStream(
                                peer = remoteMode.peer,
                                remotePath = sEntry.remotePath,
                                fileName = sEntry.name,
                                sizeBytes = sEntry.sizeBytes,
                                credentials = pane.credentials
                            )
                            MediaViewerPayload(
                                title = sEntry.name,
                                remoteUrl = url,
                                isVideo = sEntry.isVideo,
                                isAudio = sEntry.isAudio,
                                externalSubtitles = if (sEntry.isVideo) {
                                    findRemoteSubtitles(sEntry.name, pane.remoteEntries) { sub ->
                                        RemoteStreamProxyServer.registerStream(
                                            peer = remoteMode.peer,
                                            remotePath = sub.remotePath,
                                            fileName = sub.name,
                                            sizeBytes = sub.sizeBytes,
                                            credentials = pane.credentials
                                        )
                                    }
                                } else emptyList()
                            )
                        }
                        val firstUrl = playlist.getOrNull(idx)?.remoteUrl ?: RemoteStreamProxyServer.registerStream(
                            peer = remoteMode.peer,
                            remotePath = entry.remotePath,
                            fileName = entry.name,
                            sizeBytes = entry.sizeBytes,
                            credentials = pane.credentials
                        )
                        onOpenMedia(
                            MediaViewerPayload(
                                title = entry.name,
                                remoteUrl = firstUrl,
                                isVideo = entry.isVideo,
                                isAudio = entry.isAudio,
                                galleryItems = playlist,
                                initialIndex = idx,
                                externalSubtitles = playlist.getOrNull(idx)?.externalSubtitles.orEmpty()
                            )
                        )
                    }
                    else -> viewModel.downloadRemoteEntryToDefaultDir(paneId, entry)
                }
            }
        },
        onRemoteEntryLongClick = { entry -> viewModel.toggleSelection(paneId, entry.remotePath) },
        onRemoteDownload = { viewModel.downloadRemoteEntryToDefaultDir(paneId, it) },
        onRemoteRename = onRemoteRename,
        onRemoteDelete = onRemoteDelete,
        onSelectKeys = { keys -> viewModel.setSelectedKeys(paneId, keys) },
        homeTileOrder = state.homeTileOrder,
        onLongPressHomeTile = onLongPressHomeTile,
        diffBadges = if (state.isDualPane && state.isDiffMode) {
            computePaneDiffBadges(pane, state.pane(paneId.opposite()))
        } else emptyMap(),
        onZipEntryClick = { entry ->
            if (pane.isSelectionMode) {
                viewModel.toggleSelection(paneId, entry.entryPath)
            } else {
                val zipMode = pane.mode as? PaneMode.LocalZip ?: return@PaneContentView
                if (entry.isDirectory) {
                    viewModel.openZipArchive(zipMode.zipPath, entry.entryPath, paneId)
                } else {
                    paneScope.launch {
                        val res = viewModel.extractZipEntryToCache(zipMode.zipPath, entry)
                        res.fold(
                            onSuccess = { extracted ->
                                when {
                                    isEditableTextFile(extracted) -> onOpenTextEditor(extracted)
                                    entry.isImage || entry.isVideo || entry.isAudio -> onOpenMedia(
                                        MediaViewerPayload(
                                            title = entry.name,
                                            localFile = extracted,
                                            isVideo = entry.isVideo,
                                            isAudio = entry.isAudio
                                        )
                                    )
                                    else -> {
                                        runCatching {
                                            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", extracted)
                                            val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(entry.extension) ?: "*/*"
                                            val intent = Intent(Intent.ACTION_VIEW).apply {
                                                setDataAndType(uri, mime)
                                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                            }
                                            context.startActivity(Intent.createChooser(intent, "打开方式"))
                                        }
                                    }
                                }
                            },
                            onFailure = { err -> Toast.makeText(context, "提取预览失败：${err.message}", Toast.LENGTH_SHORT).show() }
                        )
                    }
                }
            }
        },
        onZipEntryLongClick = { entry -> viewModel.toggleSelection(paneId, entry.entryPath) },
        remoteThumbProvider = { entry ->
            val remoteMode = pane.mode as? PaneMode.RemoteDir
            if (remoteMode != null && (entry.isImage || entry.isVideo)) {
                RemoteThumbRequest(
                    peer = remoteMode.peer,
                    remotePath = entry.remotePath,
                    sizeBytes = entry.sizeBytes,
                    lastModified = entry.lastModified,
                    credentials = pane.credentials
                )
            } else null
        },
        onRetry = { viewModel.refreshPane(paneId) },
        modifier = modifier
    )
}

@Composable
private fun SettingsDialog(
    showSystemStorage: Boolean,
    showHiddenFiles: Boolean,
    themeMode: AppThemeMode,
    onToggleSystemStorage: (Boolean) -> Unit,
    onToggleHiddenFiles: (Boolean) -> Unit,
    onSelectThemeMode: (AppThemeMode) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("设置") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("显示系统存储", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "在主页显示「系统」根目录入口",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(checked = showSystemStorage, onCheckedChange = onToggleSystemStorage)
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("显示隐藏文件", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "显示以“.”开头的系统与配置文件",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(checked = showHiddenFiles, onCheckedChange = onToggleHiddenFiles)
                }
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("外观主题", style = MaterialTheme.typography.bodyMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        AppThemeMode.entries.forEach { mode ->
                            FilterChip(
                                selected = themeMode == mode,
                                onClick = { onSelectThemeMode(mode) },
                                label = { Text(mode.label) }
                            )
                        }
                    }
                }
                HorizontalDivider()
                CacheManagementSection()
                HorizontalDivider()
                InAppUpdateSection()
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("完成") } }
    )
}

@Composable
private fun InAppUpdateSection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var statusText by remember { mutableStateOf("当前版本：v${BuildConfig.VERSION_NAME}") }
    var checking by remember { mutableStateOf(false) }
    var downloading by remember { mutableStateOf(false) }
    var downloadProgress by remember { mutableStateOf(0f) }
    var availableUpdate by remember { mutableStateOf<ReleaseUpdateInfo?>(null) }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(statusText, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (downloading) {
            LinearProgressIndicator(progress = { downloadProgress }, modifier = Modifier.fillMaxWidth())
        }
        val upd = availableUpdate
        if (upd != null && upd.apkDownloadUrl != null && !downloading) {
            Button(
                onClick = {
                    downloading = true
                    statusText = "正在下载 ${upd.tagName}..."
                    scope.launch {
                        val dest = File(context.cacheDir, "blink_update_${upd.tagName}.apk")
                        runCatching {
                            UpdateChecker.downloadApk(upd.apkDownloadUrl, dest) { copied, total ->
                                if (total > 0) downloadProgress = (copied.toFloat() / total.toFloat()).coerceIn(0f, 1f)
                            }
                        }.fold(
                            onSuccess = { apkFile ->
                                downloading = false
                                statusText = "下载完成，正在调起安装..."
                                installApk(context, apkFile)
                            },
                            onFailure = { err ->
                                downloading = false
                                statusText = "下载失败：${err.message}"
                            }
                        )
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("下载并更新到 ${upd.tagName}")
            }
        } else {
            OutlinedButton(
                enabled = !checking && !downloading,
                onClick = {
                    checking = true
                    statusText = "正在检查 GitHub 最新版本..."
                    scope.launch {
                        runCatching { UpdateChecker.fetchLatestRelease() }.fold(
                            onSuccess = { info ->
                                checking = false
                                if (UpdateChecker.isNewerVersion(info.tagName, BuildConfig.VERSION_NAME)) {
                                    availableUpdate = info
                                    statusText = "发现新版本：${info.tagName}"
                                } else {
                                    statusText = "当前已是最新版 (v${BuildConfig.VERSION_NAME})"
                                }
                            },
                            onFailure = { err ->
                                checking = false
                                statusText = "检查失败：${err.message}"
                            }
                        )
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(if (checking) "检查中..." else "检查更新")
            }
        }
    }
}

private fun installApk(context: Context, apkFile: File) {
    runCatching {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }
}

private fun shareLocalFiles(context: Context, files: List<File>) {
    runCatching {
        val uris = ArrayList<Uri>(files.map {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", it)
        })
        val intent = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).apply {
                type = "*/*"
                putExtra(Intent.EXTRA_STREAM, uris[0])
            }
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "*/*"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            }
        }
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.startActivity(Intent.createChooser(intent, "分享文件"))
    }
}

@Composable
private fun StoragePermissionView(
    modifier: Modifier = Modifier,
    onRequest: () -> Unit
) {
    Column(
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = modifier.padding(32.dp)
    ) {
        Icon(
            imageVector = Icons.Rounded.Storage,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(64.dp)
        )
        Spacer(Modifier.height(16.dp))
        Text("需要完整本地文件管理权限", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(8.dp))
        Text(
            text = "Blink 需要“所有文件访问权限”才能浏览本地存储并与电脑端 Blink 双向互传文件。",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(20.dp))
        Button(onClick = onRequest) { Text("前往授权") }
    }
}

private fun handleLocalOpen(
    context: Context,
    item: LocalFileItem,
    paneId: PaneId,
    viewModel: WorkspaceViewModel,
    onOpenMedia: (MediaViewerPayload) -> Unit,
    onOpenTextEditor: (File) -> Unit
) {
    when {
        item.isDirectory -> viewModel.openLocalDir(item.path, paneId)
        item.isZip -> viewModel.openZipArchive(item.path, "", paneId)
        isEditableTextFile(item.file) -> onOpenTextEditor(item.file)
        item.isImage || item.isVideo || item.isAudio -> {
            if (item.isImage) {
                val images = viewModel.uiState.value.pane(paneId).localItems.filter { it.isImage }
                val idx = images.indexOfFirst { it.path == item.path }.coerceAtLeast(0)
                val gallery = images.map { img ->
                    MediaViewerPayload(
                        title = img.name,
                        localFile = img.file
                    )
                }
                onOpenMedia(
                    MediaViewerPayload(
                        title = item.name,
                        localFile = item.file,
                        galleryItems = gallery,
                        initialIndex = idx
                    )
                )
            } else {
                val siblings = viewModel.uiState.value.pane(paneId).localItems
                    .filter { if (item.isVideo) it.isVideo else it.isAudio }
                val idx = siblings.indexOfFirst { it.path == item.path }.coerceAtLeast(0)
                val playlist = siblings.map { sItem ->
                    MediaViewerPayload(
                        title = sItem.name,
                        localFile = sItem.file,
                        isVideo = sItem.isVideo,
                        isAudio = sItem.isAudio,
                        externalSubtitles = if (sItem.isVideo) findLocalSubtitles(sItem.file) else emptyList()
                    )
                }
                onOpenMedia(
                    MediaViewerPayload(
                        title = item.name,
                        localFile = item.file,
                        isVideo = item.isVideo,
                        isAudio = item.isAudio,
                        galleryItems = playlist,
                        initialIndex = idx,
                        externalSubtitles = playlist.getOrNull(idx)?.externalSubtitles.orEmpty()
                    )
                )
            }
        }
        else -> {
            runCatching {
                val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", item.file)
                val ext = item.file.extension.lowercase(Locale.ROOT)
                val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, mime)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                context.startActivity(Intent.createChooser(intent, "打开方式"))
            }
        }
    }
}

private fun checkStoragePermission(context: Context): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        Environment.isExternalStorageManager()
    } else {
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_EXTERNAL_STORAGE
        ) == PackageManager.PERMISSION_GRANTED
    }
}


@Composable
private fun PathJumpDialog(
    currentPath: String,
    isRemote: Boolean,
    onDismiss: () -> Unit,
    onCopy: (String) -> Unit,
    onJump: (String) -> Unit
) {
    var input by remember(currentPath) { mutableStateOf(currentPath) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (isRemote) "远端路径" else "当前路径") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    label = { Text("输入或粘贴路径直接跳转") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = input.isNotBlank(),
                onClick = { onJump(input) }
            ) { Text("跳转") }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = { onCopy(input.ifBlank { currentPath }) }) { Text("复制路径") }
                TextButton(onClick = onDismiss) { Text("取消") }
            }
        }
    )
}

@Composable
private fun CacheManagementSection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var cacheBytes by remember { mutableLongStateOf(-1L) }
    var clearing by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        cacheBytes = CacheManager.computeTotalCacheBytes(context)
    }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text("缩略图与预览缓存", style = MaterialTheme.typography.bodyMedium)
            Text(
                text = when {
                    clearing -> "正在清理..."
                    cacheBytes < 0L -> "正在统计..."
                    else -> "当前占用：${formatFileSize(cacheBytes)}（自动上限 256 MB）"
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        TextButton(
            enabled = !clearing && cacheBytes > 0L,
            onClick = {
                clearing = true
                scope.launch {
                    CacheManager.clearAllCaches(context)
                    cacheBytes = CacheManager.computeTotalCacheBytes(context)
                    clearing = false
                }
            }
        ) {
            Text("清理")
        }
    }
}

private fun openLocalFileWithExternalApp(context: Context, file: File) {
    runCatching {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase()) ?: "*/*"
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "打开方式"))
    }.onFailure {
        Toast.makeText(context, "未找到可打开该文件的应用", Toast.LENGTH_SHORT).show()
    }
}


internal fun subtitleMimeType(fileName: String): String? {
    return when (fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
        "srt" -> MimeTypes.APPLICATION_SUBRIP
        "vtt" -> MimeTypes.TEXT_VTT
        "ass", "ssa" -> MimeTypes.TEXT_SSA
        else -> null
    }
}

private fun findLocalSubtitles(videoFile: File): List<ExternalSubtitleTrack> {
    val parent = videoFile.parentFile ?: return emptyList()
    val stem = videoFile.nameWithoutExtension.lowercase(Locale.ROOT)
    val files = parent.listFiles().orEmpty()
    val matched = mutableListOf<ExternalSubtitleTrack>()
    for (f in files) {
        if (!f.isFile) continue
        val mime = subtitleMimeType(f.name) ?: continue
        val subStem = f.nameWithoutExtension.lowercase(Locale.ROOT)
        val isPrimary = subStem == stem || subStem.startsWith("$stem.")
        matched += ExternalSubtitleTrack(
            label = f.name,
            uri = Uri.fromFile(f).toString(),
            mimeType = mime,
            isDefault = isPrimary
        )
    }
    return matched.sortedByDescending { it.isDefault }
}

private fun findRemoteSubtitles(
    videoName: String,
    dirEntries: List<WebDavEntry>,
    urlBuilder: (WebDavEntry) -> String
): List<ExternalSubtitleTrack> {
    val stem = videoName.substringBeforeLast('.', videoName).lowercase(Locale.ROOT)
    val matched = mutableListOf<ExternalSubtitleTrack>()
    for (e in dirEntries) {
        if (e.isDirectory) continue
        val mime = subtitleMimeType(e.name) ?: continue
        val subStem = e.name.substringBeforeLast('.', e.name).lowercase(Locale.ROOT)
        val isPrimary = subStem == stem || subStem.startsWith("$stem.")
        matched += ExternalSubtitleTrack(
            label = e.name,
            uri = urlBuilder(e),
            mimeType = mime,
            isDefault = isPrimary
        )
    }
    return matched.sortedByDescending { it.isDefault }
}
