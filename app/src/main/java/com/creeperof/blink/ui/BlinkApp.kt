package com.creeperof.blink.ui

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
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
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.CompareArrows
import androidx.compose.material.icons.automirrored.rounded.NoteAdd
import androidx.compose.material.icons.automirrored.rounded.ViewSidebar
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.BookmarkAdd
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ContentPasteGo
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.Flip
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SelectAll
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
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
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
import androidx.media3.common.MimeTypes
import com.creeperof.blink.BuildConfig
import com.creeperof.blink.data.AppSettingsStore
import com.creeperof.blink.data.AppThemeMode
import com.creeperof.blink.data.CacheManager
import com.creeperof.blink.data.ConflictPolicy
import com.creeperof.blink.data.FileCategory
import com.creeperof.blink.data.LocalFileItem
import com.creeperof.blink.data.RemoteThumbRequest
import com.creeperof.blink.data.formatFileSize
import com.creeperof.blink.protocol.LanPeer
import com.creeperof.blink.protocol.PeerCredentials
import com.creeperof.blink.protocol.ReleaseUpdateInfo
import com.creeperof.blink.protocol.RemoteProtocol
import com.creeperof.blink.protocol.RemoteStreamProxyServer
import com.creeperof.blink.protocol.UpdateChecker
import com.creeperof.blink.protocol.WebDavEntry
import com.creeperof.blink.service.BlinkResidentService
import com.creeperof.blink.service.ClipboardSyncManager
import com.creeperof.blink.service.PhoneShareManager
import com.creeperof.blink.ui.components.AddManualPeerDialog
import com.creeperof.blink.ui.components.BatchRenameDialog
import com.creeperof.blink.ui.components.BlinkHudToastOverlay
import com.creeperof.blink.ui.components.ClipboardSyncDialog
import com.creeperof.blink.ui.components.ConfirmDeleteDialog
import com.creeperof.blink.ui.components.FilePropertiesDialog
import com.creeperof.blink.ui.components.FloatingSelectionDock
import com.creeperof.blink.ui.components.PeerAuthDialog
import com.creeperof.blink.ui.components.PeerReorderDialog
import com.creeperof.blink.ui.components.PhoneShareDialog
import com.creeperof.blink.ui.components.RemoteBatchRenameDialog
import com.creeperof.blink.ui.components.RemoteFilePropertiesDialog
import com.creeperof.blink.ui.components.SelectionMenuAction
import com.creeperof.blink.ui.components.TextInputDialog
import com.creeperof.blink.ui.components.TransferBanner
import com.creeperof.blink.ui.components.ViewOptionsDialog
import com.creeperof.blink.ui.components.rememberBlinkToastState
import com.creeperof.blink.ui.components.vividSwitchColors
import com.creeperof.blink.ui.viewer.ExternalSubtitleTrack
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
import com.creeperof.blink.ui.workspace.computePaneDiffBadges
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

private data class PendingDualPaneConflict(
    val move: Boolean,
    val conflicts: List<String>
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
    val hudToast = rememberBlinkToastState()

    val state by viewModel.uiState.collectAsState()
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
    var dualPaneConflict by remember { mutableStateOf<PendingDualPaneConflict?>(null) }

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
    var presetPeer by remember { mutableStateOf<LanPeer?>(null) }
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

    val notifPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* non-blocking best-effort notification permission */ }

    val ensureNotifPermission = {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            runCatching { notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }
        }
    }

    val uploadPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            ensureNotifPermission()
            viewModel.uploadUriToActiveRemotePane(uri)
        }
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
            hudToast.show(it)
            viewModel.clearMessage()
        }
    }

    val activePaneState = state.activePaneState

    BackHandler(enabled = mediaPayload == null && textEditorFile == null && remoteEditSession == null) {
        when {
            drawerState.isOpen -> scope.launch { drawerState.close() }
            showSearch -> {
                showSearch = false
                viewModel.setSearchQuery("")
            }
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
                    internalStoragePath = viewModel.internalStoragePath,
                    bookmarks = state.bookmarks,
                    externalVolumes = state.externalVolumes,
                    remoteBookmarks = state.remoteBookmarks,
                    savedPeers = state.savedPeers,
                    clipboardSyncRunning = clipboardState.isRunning,
                    clipboardPeerCount = clipboardState.onlinePeers.size,
                    clipboardPort = if (clipboardState.isRunning) clipboardState.port else AppSettingsStore(context).clipboardPort,
                    phoneShareRunning = phoneShareState.isRunning,
                    phoneSharePort = if (phoneShareState.isRunning) phoneShareState.port else AppSettingsStore(context).phoneSharePort,
                    onLoadLocalSubfolders = { dirPath -> viewModel.listDrawerLocalSubfolders(dirPath) },
                    onLoadRemoteSubfolders = { peer, rPath -> viewModel.listDrawerRemoteSubfolders(peer, rPath) },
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
                    onOpenRemotePeerPath = { peer, remoteSubPath ->
                        scope.launch { drawerState.close() }
                        viewModel.openRemotePeer(peer, remoteSubPath, state.activePane)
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
                        ensureNotifPermission()
                        showClipboardDialog = true
                    },
                    onOpenPhoneShare = {
                        scope.launch { drawerState.close() }
                        ensureNotifPermission()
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
                                IconButton(onClick = { viewModel.selectAllInActivePane() }) {
                                    Icon(Icons.Rounded.SelectAll, contentDescription = "全选")
                                }
                                IconButton(onClick = { viewModel.invertSelectionInActivePane() }) {
                                    Icon(Icons.Rounded.Flip, contentDescription = "反选")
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
                                val canJumpPath = activePaneState.mode is PaneMode.LocalDir || activePaneState.mode is PaneMode.RemoteDir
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
                                if (activePaneState.mode is PaneMode.LocalDir || activePaneState.mode is PaneMode.RemoteDir) {
                                    IconButton(onClick = {
                                        ensureNotifPermission()
                                        viewModel.pasteSystemClipboardAsFile(state.activePane)
                                    }) {
                                        Icon(Icons.Rounded.ContentPasteGo, contentDescription = "粘贴剪贴板为文件")
                                    }
                                }
                                if (activePaneState.mode is PaneMode.LocalDir ||
                                    activePaneState.mode is PaneMode.LocalCategory ||
                                    activePaneState.mode is PaneMode.LocalZip ||
                                    activePaneState.mode is PaneMode.RemoteDir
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
                                                leadingIcon = { Icon(Icons.AutoMirrored.Rounded.CompareArrows, contentDescription = null) },
                                                onClick = {
                                                    showOverflowMenu = false
                                                    viewModel.toggleDiffMode()
                                                }
                                            )
                                        }
                                        if (activePaneState.mode is PaneMode.LocalDir || activePaneState.mode is PaneMode.RemoteDir) {
                                            DropdownMenuItem(
                                                text = { Text("粘贴剪贴板为文件") },
                                                leadingIcon = { Icon(Icons.Rounded.ContentPasteGo, contentDescription = null) },
                                                onClick = {
                                                    showOverflowMenu = false
                                                    ensureNotifPermission()
                                                    viewModel.pasteSystemClipboardAsFile(state.activePane)
                                                }
                                            )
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
                                                leadingIcon = { Icon(Icons.AutoMirrored.Rounded.NoteAdd, contentDescription = null) },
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
                                    onClick = {
                                        ensureNotifPermission()
                                        viewModel.pasteSystemClipboardAsFile(state.activePane)
                                    },
                                    enabled = activePaneState.mode is PaneMode.LocalDir || activePaneState.mode is PaneMode.RemoteDir
                                ) {
                                    Icon(Icons.Rounded.ContentPasteGo, contentDescription = "粘贴剪贴板为文件")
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
                    if (!state.isDualPane && canUploadHere && !activePaneState.isSelectionMode && state.clipboard == null) {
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

                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(padding)
                ) {
                    Column(
                        modifier = Modifier.fillMaxSize()
                    ) {
                        TransferBanner(
                            onLocateTask = { task ->
                                showSearch = false
                                viewModel.locateTransferTask(task, state.activePane)
                            }
                        )

                        if (showSearch) {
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
                                    placeholder = { Text(if (state.searchRecursive) "搜索当前及所有子目录..." else "搜索当前窗口目录...") },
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
                                        onRequestAddManualPeer = { presetPeer = null; editingPeer = null; showAddPeerDialog = true },
                                        onOpenPresetPeer = { seed -> editingPeer = null; presetPeer = seed; showAddPeerDialog = true },
                                        onLongPressSavedPeer = { reorderTargetPeer = it },
                                        onHeaderPathClick = { showPathJumpDialog = true },
                                        onLocalRename = { renameTarget = it },
                                        onLocalDelete = { singleDeleteLocal = it },
                                        onLocalProperties = { propertiesTarget = it },
                                        onRemoteRename = { renameRemoteTarget = it },
                                        onRemoteDelete = { singleDeleteRemote = it },
                                        onRemoteProperties = { peer, entry -> remotePropertiesTarget = peer to entry },
                                        onOpenRemoteTextEditor = { remoteEditSession = it },
                                        onLongPressHomeTile = { reorderHomeTileId = it },
                                        onDismissSearch = { showSearch = false },
                                        modifier = Modifier.weight(1f).fillMaxHeight()
                                    )
                                    VerticalDivider(thickness = 1.dp)
                                    PaneSlot(
                                        paneId = PaneId.RIGHT,
                                        viewModel = viewModel,
                                        context = context,
                                        onOpenMedia = { mediaPayload = it },
                                        onOpenTextEditor = { textEditorFile = it },
                                        onRequestAddManualPeer = { presetPeer = null; editingPeer = null; showAddPeerDialog = true },
                                        onOpenPresetPeer = { seed -> editingPeer = null; presetPeer = seed; showAddPeerDialog = true },
                                        onLongPressSavedPeer = { reorderTargetPeer = it },
                                        onHeaderPathClick = { showPathJumpDialog = true },
                                        onLocalRename = { renameTarget = it },
                                        onLocalDelete = { singleDeleteLocal = it },
                                        onLocalProperties = { propertiesTarget = it },
                                        onRemoteRename = { renameRemoteTarget = it },
                                        onRemoteDelete = { singleDeleteRemote = it },
                                        onRemoteProperties = { peer, entry -> remotePropertiesTarget = peer to entry },
                                        onOpenRemoteTextEditor = { remoteEditSession = it },
                                        onLongPressHomeTile = { reorderHomeTileId = it },
                                        onDismissSearch = { showSearch = false },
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
                                    onRequestAddManualPeer = { presetPeer = null; editingPeer = null; showAddPeerDialog = true },
                                    onOpenPresetPeer = { seed -> editingPeer = null; presetPeer = seed; showAddPeerDialog = true },
                                    onLongPressSavedPeer = { reorderTargetPeer = it },
                                    onHeaderPathClick = { showPathJumpDialog = true },
                                    onLocalRename = { renameTarget = it },
                                    onLocalDelete = { singleDeleteLocal = it },
                                    onLocalProperties = { propertiesTarget = it },
                                    onRemoteRename = { renameRemoteTarget = it },
                                    onRemoteDelete = { singleDeleteRemote = it },
                                    onRemoteProperties = { peer, entry -> remotePropertiesTarget = peer to entry },
                                    onOpenRemoteTextEditor = { remoteEditSession = it },
                                    onLongPressHomeTile = { reorderHomeTileId = it },
                                    onDismissSearch = { showSearch = false },
                                    modifier = Modifier.fillMaxSize()
                                )
                            }
                        }
                    }

                    val dockMoreActions = buildList {
                        when (val m = activePaneState.mode) {
                            is PaneMode.LocalDir, is PaneMode.LocalCategory -> {
                                val selectedLocal = activePaneState.localItems.filter { it.path in activePaneState.selectedKeys }
                                if (selectedLocal.size == 1) {
                                    val single = selectedLocal.first()
                                    add(SelectionMenuAction("重命名") { renameTarget = single.file })
                                    add(SelectionMenuAction("属性") { propertiesTarget = single.file })
                                    if (single.isZip) {
                                        add(SelectionMenuAction("解压到当前目录") {
                                            ensureNotifPermission()
                                            viewModel.unzipLocalFile(single.file, state.activePane)
                                        })
                                    }
                                    if (!single.isDirectory) {
                                        add(SelectionMenuAction("用其他应用打开") { openLocalFileWithExternalApp(context, single.file) })
                                        add(SelectionMenuAction("分享") { shareLocalFiles(context, listOf(single.file)) })
                                    }
                                } else if (selectedLocal.size >= 2) {
                                    add(SelectionMenuAction("批量重命名") { batchRenameFiles = selectedLocal.map { it.file } })
                                    val shareable = selectedLocal.filterNot { it.isDirectory }.map { it.file }
                                    if (shareable.isNotEmpty()) {
                                        add(SelectionMenuAction("分享 (${shareable.size})") { shareLocalFiles(context, shareable) })
                                    }
                                }
                                if (m is PaneMode.LocalDir && selectedLocal.isNotEmpty()) {
                                    add(SelectionMenuAction("压缩为 ZIP") { showZipDialog = true })
                                }
                            }
                            is PaneMode.RemoteDir -> {
                                val selectedRemote = activePaneState.remoteEntries.filter { it.remotePath in activePaneState.selectedKeys }
                                if (selectedRemote.isNotEmpty()) {
                                    add(SelectionMenuAction("保存到本地 (${selectedRemote.size})") {
                                        ensureNotifPermission()
                                        viewModel.downloadSelectedRemoteToDefaultDir(state.activePane)
                                    })
                                }
                                if (selectedRemote.size == 1) {
                                    val single = selectedRemote.first()
                                    add(SelectionMenuAction("重命名") { renameRemoteTarget = single })
                                    add(SelectionMenuAction("属性") { remotePropertiesTarget = m.peer to single })
                                    if (!single.isDirectory) {
                                        add(SelectionMenuAction("用其他应用打开") {
                                            scope.launch {
                                                hudToast.show("正在准备：${single.name}...")
                                                val res = viewModel.cacheRemoteFileForExternal(m.peer, single, activePaneState.credentials)
                                                res.fold(
                                                    onSuccess = { cached -> openLocalFileWithExternalApp(context, cached) },
                                                    onFailure = { hudToast.show("打开失败：${it.message}") }
                                                )
                                            }
                                        })
                                        add(SelectionMenuAction("分享") {
                                            scope.launch {
                                                hudToast.show("正在准备分享：${single.name}...")
                                                val res = viewModel.cacheRemoteFileForExternal(m.peer, single, activePaneState.credentials)
                                                res.fold(
                                                    onSuccess = { cached -> shareLocalFiles(context, listOf(cached)) },
                                                    onFailure = { hudToast.show("分享失败：${it.message}") }
                                                )
                                            }
                                        })
                                    }
                                } else if (selectedRemote.size >= 2) {
                                    add(SelectionMenuAction("批量重命名") { batchRenameRemoteEntries = selectedRemote })
                                }
                            }
                            else -> Unit
                        }
                    }

                    val canPasteHere = !state.isDualPane && state.clipboard != null &&
                        (activePaneState.mode is PaneMode.LocalDir || activePaneState.mode is PaneMode.RemoteDir)
                    val pasteBtnLabel = if (canPasteHere) {
                        val clip = state.clipboard!!
                        val verb = when {
                            clip.isZip -> "提取到此处"
                            clip.op == ClipboardOp.COPY -> "粘贴"
                            else -> "移至此处"
                        }
                        "$verb (${clip.itemCount}项)"
                    } else null

                    val triggerDualPaneTransfer = { move: Boolean ->
                        ensureNotifPermission()
                        val conflicts = viewModel.findDualPaneTransferConflicts()
                        if (conflicts.isNotEmpty()) {
                            dualPaneConflict = PendingDualPaneConflict(move = move, conflicts = conflicts)
                        } else {
                            viewModel.transferToOtherPane(move = move, conflictPolicy = ConflictPolicy.AUTO_RENAME)
                        }
                    }

                    FloatingSelectionDock(
                        isSelectionMode = activePaneState.isSelectionMode,
                        selectedCount = activePaneState.selectedKeys.size,
                        isDualPane = state.isDualPane,
                        isZipMode = activePaneState.mode is PaneMode.LocalZip,
                        canCopyOrMove = state.isDualPane ||
                            activePaneState.mode is PaneMode.LocalDir ||
                            activePaneState.mode is PaneMode.LocalCategory ||
                            activePaneState.mode is PaneMode.LocalZip ||
                            activePaneState.mode is PaneMode.RemoteDir,
                        onCopy = {
                            if (state.isDualPane) triggerDualPaneTransfer(false)
                            else viewModel.startClipboard(ClipboardOp.COPY)
                        },
                        onCutOrMove = {
                            if (state.isDualPane) triggerDualPaneTransfer(true)
                            else viewModel.startClipboard(ClipboardOp.MOVE)
                        },
                        onDelete = { showDeleteConfirm = true },
                        onExtractZip = {
                            ensureNotifPermission()
                            viewModel.extractSelectedZipEntries(state.activePane)
                        },
                        moreActions = dockMoreActions,
                        pasteLabel = pasteBtnLabel,
                        onPaste = {
                            ensureNotifPermission()
                            val conflicts = viewModel.findClipboardConflictsInActivePane()
                            if (conflicts.isNotEmpty()) {
                                pasteConflicts = conflicts
                            } else {
                                viewModel.pasteClipboardToActivePane(ConflictPolicy.AUTO_RENAME)
                            }
                        },
                        onCancelPaste = { viewModel.cancelClipboard() },
                        modifier = Modifier.align(Alignment.BottomEnd)
                    )

                    BlinkHudToastOverlay(state = hudToast)
                }
            }
        }

        mediaPayload?.let { activeMedia ->
            MediaViewerScreen(
                payload = activeMedia,
                onLocalFileDeleted = { viewModel.refreshPane(state.activePane, silent = true) },
                onRemoteEntryDeleted = { peer, entry, creds ->
                    viewModel.deleteRemoteSingleEntry(peer, entry, creds)
                },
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
        val showFileGroupOpts = activePaneState.mode is PaneMode.LocalDir ||
            activePaneState.mode is PaneMode.RemoteDir ||
            (activePaneState.mode is PaneMode.LocalCategory && (!activePrefs.categoryGrouped || activePaneState.openedCategoryFolderPath != null))
        ViewOptionsDialog(
            targetLabel = activePaneState.headerTitle,
            viewLayoutMode = activePrefs.layoutMode,
            waterfallOrientation = activePrefs.waterfallOrientation,
            categoryGrouped = activePrefs.categoryGrouped,
            groupMode = activePrefs.groupMode,
            showHiddenFiles = state.showHiddenFiles,
            sortSpec = activePrefs.sortSpec,
            showGroupingOption = activePaneState.mode is PaneMode.LocalCategory,
            showFileGroupModeOption = showFileGroupOpts,
            onSelectLayoutMode = { viewModel.setViewLayoutMode(it) },
            onSelectWaterfallOrientation = { viewModel.setWaterfallOrientation(it) },
            onSelectCategoryGrouped = { viewModel.setCategoryGrouped(it) },
            onSelectGroupMode = { viewModel.setGroupMode(it) },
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
            onEnsureNotifPermission = ensureNotifPermission,
            onNotice = { hudToast.show(it) },
            onDismiss = { showSettingsDialog = false }
        )
    }

    propertiesTarget?.let { target ->
        FilePropertiesDialog(
            file = target,
            onDismiss = { propertiesTarget = null },
            onCopiedPath = { hudToast.show("已复制路径") }
        )
    }

    remotePropertiesTarget?.let { (peer, entry) ->
        RemoteFilePropertiesDialog(
            peer = peer,
            entry = entry,
            onDismiss = { remotePropertiesTarget = null },
            onCopiedPath = { hudToast.show("已复制远端路径") }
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
                hudToast.show("已复制路径：$pathText")
            },
            onJump = { newPath ->
                showPathJumpDialog = false
                viewModel.jumpToPath(newPath, state.activePane)
            }
        )
    }

    pasteConflicts?.let { conflicts ->
        ConflictResolutionDialog(
            conflicts = conflicts,
            onDismiss = { pasteConflicts = null },
            onResolve = { policy ->
                pasteConflicts = null
                viewModel.pasteClipboardToActivePane(policy)
            }
        )
    }

    dualPaneConflict?.let { pending ->
        ConflictResolutionDialog(
            conflicts = pending.conflicts,
            onDismiss = { dualPaneConflict = null },
            onResolve = { policy ->
                val move = pending.move
                dualPaneConflict = null
                viewModel.transferToOtherPane(move = move, conflictPolicy = policy)
            }
        )
    }

    if (showClipboardDialog) {
        ClipboardSyncDialog(
            onDismiss = { showClipboardDialog = false },
            onNotice = { msg -> hudToast.show(msg) }
        )
    }

    if (showPhoneShareDialog) {
        PhoneShareDialog(
            onDismiss = { showPhoneShareDialog = false },
            onNotice = { msg -> hudToast.show(msg) }
        )
    }

    reorderTargetPeer?.let { target ->
        val idx = state.savedPeers.indexOfFirst { it.id == target.id }
        PeerReorderDialog(
            peer = target,
            canMoveUp = idx > 0,
            canMoveDown = idx >= 0 && idx < state.savedPeers.lastIndex,
            onEdit = {
                presetPeer = null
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
                ensureNotifPermission()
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
        val editingCreds = remember(editing?.id) {
            editing?.let { viewModel.getSavedPeerCredentials(it.id) }
        }
        AddManualPeerDialog(
            editingPeer = editing,
            presetPeer = presetPeer,
            initialCredentials = editingCreds,
            onDismiss = {
                showAddPeerDialog = false
                editingPeer = null
                presetPeer = null
            },
            onConfirm = { peer, creds ->
                showAddPeerDialog = false
                if (editing != null) {
                    viewModel.updateSavedPeer(editing.id, peer.copy(isManual = editing.isManual), creds)
                } else {
                    viewModel.addManualPeer(peer, creds)
                    if (activePaneState.mode is PaneMode.CloudPlaceholder) {
                        viewModel.openRemotePeer(peer, "/", state.activePane, fromHub = false)
                    }
                }
                editingPeer = null
                presetPeer = null
            }
        )
    }
}

@Composable
private fun ConflictResolutionDialog(
    conflicts: List<String>,
    onDismiss: () -> Unit,
    onResolve: (ConflictPolicy) -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("发现 ${conflicts.size} 个同名文件") },
        text = {
            val preview = conflicts.take(3).joinToString("、") + if (conflicts.size > 3) " 等" else ""
            Text("目标目录已存在：$preview。请选择处理方式：")
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = { onResolve(ConflictPolicy.SKIP) }) { Text("跳过") }
                TextButton(onClick = { onResolve(ConflictPolicy.OVERWRITE) }) { Text("覆盖") }
                TextButton(onClick = { onResolve(ConflictPolicy.AUTO_RENAME) }) { Text("自动改名") }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

@Composable
private fun PaneSlot(
    paneId: PaneId,
    viewModel: WorkspaceViewModel,
    context: Context,
    onOpenMedia: (MediaViewerPayload) -> Unit,
    onOpenTextEditor: (File) -> Unit,
    onRequestAddManualPeer: () -> Unit,
    onOpenPresetPeer: (LanPeer) -> Unit,
    onLongPressSavedPeer: (LanPeer) -> Unit,
    onHeaderPathClick: () -> Unit,
    onLocalRename: (File) -> Unit,
    onLocalDelete: (File) -> Unit,
    onLocalProperties: (File) -> Unit,
    onRemoteRename: (WebDavEntry) -> Unit,
    onRemoteDelete: (WebDavEntry) -> Unit,
    onRemoteProperties: (LanPeer, WebDavEntry) -> Unit,
    onOpenRemoteTextEditor: (RemoteEditSession) -> Unit,
    onLongPressHomeTile: (String) -> Unit,
    onDismissSearch: () -> Unit = {},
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
        onHeaderPathClick = onHeaderPathClick,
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
        onOpenPresetPeer = onOpenPresetPeer,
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
                handleRemoteOpen(
                    context = context,
                    peer = remoteMode.peer,
                    fromHub = remoteMode.fromHub,
                    entry = entry,
                    pane = pane,
                    paneId = paneId,
                    viewModel = viewModel,
                    paneScope = paneScope,
                    onOpenMedia = onOpenMedia,
                    onOpenRemoteTextEditor = onOpenRemoteTextEditor
                )
            }
        },
        onRemoteEntryLongClick = { entry -> viewModel.toggleSelection(paneId, entry.remotePath) },
        onRemoteDownload = { viewModel.downloadRemoteEntryToDefaultDir(paneId, it) },
        onRemoteRename = onRemoteRename,
        onRemoteDelete = onRemoteDelete,
        onRemoteProperties = { entry ->
            val remoteMode = pane.mode as? PaneMode.RemoteDir
            if (remoteMode != null) onRemoteProperties(remoteMode.peer, entry)
        },
        onSelectKeys = { keys -> viewModel.setSelectedKeys(paneId, keys) },
        onToggleGroupCollapsed = { gid -> viewModel.toggleGroupCollapsed(paneId, gid) },
        onToggleGroupSelection = { keys -> viewModel.toggleGroupSelection(paneId, keys) },
        onLocateLocalResult = { item ->
            onDismissSearch()
            viewModel.locateLocalTarget(item.path, paneId)
        },
        onLocateRemoteResult = { entry ->
            val remoteMode = pane.mode as? PaneMode.RemoteDir
            if (remoteMode != null) {
                onDismissSearch()
                viewModel.locateRemoteTarget(remoteMode.peer, entry.remotePath, paneId)
            }
        },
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
                                    extracted.extension.equals("apk", ignoreCase = true) -> installApk(context, extracted)
                                    isEditableTextFile(extracted) -> onOpenTextEditor(extracted)
                                    entry.isImage || entry.isVideo || entry.isAudio -> onOpenMedia(
                                        MediaViewerPayload(
                                            title = entry.name,
                                            localFile = extracted,
                                            isVideo = entry.isVideo,
                                            isAudio = entry.isAudio
                                        )
                                    )
                                    else -> openLocalFileWithExternalApp(context, extracted)
                                }
                            },
                            onFailure = { err -> Toast.makeText(context, "提取预览失败：${err.message}", Toast.LENGTH_SHORT).show() }
                        )
                    }
                }
            }
        },
        onZipEntryLongClick = { entry -> viewModel.toggleSelection(paneId, entry.entryPath) },
        isRemoteEntrySaved = { entry ->
            entry.remotePath in pane.savedRemoteFiles
        },
        remoteThumbProvider = { entry ->
            val remoteMode = pane.mode as? PaneMode.RemoteDir
            val isSavedApk = !entry.isDirectory && entry.extension == "apk" && (entry.remotePath in pane.savedRemoteFiles)
            if (remoteMode != null && (entry.isImage || entry.isVideo || isSavedApk)) {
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

/**
 * Unified smart remote file open pipeline:
 * 1. Directory -> navigate into remote directory.
 * 2. Editable remote text file -> open in-place remote text editor (zero-copy save back to server).
 * 3. Images:
 *    - Already saved locally (`savedLocal != null`) -> open immediately from `savedLocal` (0ms, zero network).
 *    - Small image (`<= 20 MB`) -> open gallery immediately; `lazyFileLoader` saves directly to
 *      `Download/Blink` and registers in `RemoteSavedRegistry` (lighting up bottom-right saved badge!).
 *    - Huge image (`> 20 MB`) -> open gallery immediately; `lazyFileLoader` caches into temporary
 *      256 MB LRU `blink_remote_preview`.
 * 4. Video & Audio:
 *    - Already saved locally (`savedLocal != null`) -> play directly from `savedLocal` (0ms, zero network)!
 *    - Small audio/video (`1 B .. 20 MB`) -> save directly to `Download/Blink`, light up saved badge,
 *      and play from saved local file!
 *    - Large audio/video (`> 20 MB` or unknown stream length) -> stream online immediately via
 *      `RemoteStreamProxyServer` across ALL 4 protocols (WebDAV / SFTP / SMB / NFS) with Range seeking
 *      and external subtitles!
 * 5. Other files (`.apk`, `.zip`, PDF, Office docs, archives, binaries):
 *    - Already saved locally -> `.apk` installs, `.zip` opens in-place archive browser, others open
 *      directly via external app with zero re-download!
 *    - Not yet saved -> download to `Download/Blink`, record in `RemoteSavedRegistry` (lighting up
 *      bottom-right saved badge!), and automatically open/install/browse on completion when `<= 20 MB`
 *      or `.apk` / `.zip`!
 */
private fun handleRemoteOpen(
    context: Context,
    peer: LanPeer,
    fromHub: Boolean,
    entry: WebDavEntry,
    pane: com.creeperof.blink.ui.workspace.PaneState,
    paneId: PaneId,
    viewModel: WorkspaceViewModel,
    paneScope: kotlinx.coroutines.CoroutineScope,
    onOpenMedia: (MediaViewerPayload) -> Unit,
    onOpenRemoteTextEditor: (RemoteEditSession) -> Unit
) {
    if (entry.isDirectory) {
        viewModel.openRemotePeer(peer, entry.remotePath, paneId, fromHub = fromHub)
        return
    }

    if (isEditableTextName(entry.name, entry.sizeBytes)) {
        paneScope.launch {
            Toast.makeText(context, "正在载入远端文本…", Toast.LENGTH_SHORT).show()
            val res = viewModel.downloadRemoteToCache(
                peer = peer,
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
                            peer = peer,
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
        return
    }

    // 1. Remote Images (unified across all 4 protocols!)
    if (entry.isImage) {
        val images = pane.remoteEntries.filter { it.isImage }
        val idx = images.indexOfFirst { it.remotePath == entry.remotePath }.coerceAtLeast(0)
        val gallery = images.map { img ->
            val savedImg = pane.savedRemoteFiles[img.remotePath]
            val isSmallImg = img.sizeBytes in 1L..WorkspaceViewModel.AUTO_SAVE_REMOTE_THRESHOLD_BYTES
            MediaViewerPayload(
                title = img.name,
                localFile = savedImg,
                remotePeer = peer,
                remoteEntry = img,
                remoteCredentials = pane.credentials,
                lazyFileLoader = if (savedImg != null) null else ({
                    if (isSmallImg) {
                        viewModel.downloadSmallRemoteFileToLocalSaved(peer, img, pane.credentials).getOrNull()
                    } else {
                        viewModel.downloadRemoteToCache(peer, img, pane.credentials, subDir = "blink_remote_preview").getOrNull()
                    }
                })
            )
        }
        val active = gallery.getOrNull(idx)
        onOpenMedia(
            MediaViewerPayload(
                title = entry.name,
                localFile = active?.localFile,
                remotePeer = peer,
                remoteEntry = entry,
                remoteCredentials = pane.credentials,
                galleryItems = gallery,
                initialIndex = idx,
                lazyFileLoader = active?.lazyFileLoader
            )
        )
        return
    }

    // Check verified local saved copy for Video / Audio / APK / ZIP / Document
    val savedLocal = pane.savedRemoteFiles[entry.remotePath] ?: viewModel.resolveSavedLocalFile(peer.id, entry)

    // 2. Remote Video & Audio
    if (entry.isVideo || entry.isAudio) {
        fun buildMediaPlaylist(overrideTargetLocal: File? = null): Pair<List<MediaViewerPayload>, Int> {
            val siblings = pane.remoteEntries.filter { if (entry.isVideo) it.isVideo else it.isAudio }
            val idx = siblings.indexOfFirst { it.remotePath == entry.remotePath }.coerceAtLeast(0)
            val playlist = siblings.map { sEntry ->
                val sibSaved = if (sEntry.remotePath == entry.remotePath && overrideTargetLocal != null) {
                    overrideTargetLocal
                } else {
                    pane.savedRemoteFiles[sEntry.remotePath]
                }
                val streamUrl = if (sibSaved != null) null else RemoteStreamProxyServer.registerStream(
                    peer = peer,
                    remotePath = sEntry.remotePath,
                    fileName = sEntry.name,
                    sizeBytes = sEntry.sizeBytes,
                    credentials = pane.credentials
                )
                MediaViewerPayload(
                    title = sEntry.name,
                    localFile = sibSaved,
                    remoteUrl = streamUrl,
                    isVideo = sEntry.isVideo,
                    isAudio = sEntry.isAudio,
                    remotePeer = peer,
                    remoteEntry = sEntry,
                    remoteCredentials = pane.credentials,
                    externalSubtitles = if (sEntry.isVideo) {
                        findRemoteSubtitles(sEntry.name, pane.remoteEntries) { sub ->
                            val savedSub = pane.savedRemoteFiles[sub.remotePath]
                            if (savedSub != null) {
                                Uri.fromFile(savedSub).toString()
                            } else {
                                RemoteStreamProxyServer.registerStream(
                                    peer = peer,
                                    remotePath = sub.remotePath,
                                    fileName = sub.name,
                                    sizeBytes = sub.sizeBytes,
                                    credentials = pane.credentials
                                )
                            }
                        }
                    } else emptyList()
                )
            }
            return playlist to idx
        }

        val isSmallMedia = entry.sizeBytes in 1L..WorkspaceViewModel.AUTO_SAVE_REMOTE_THRESHOLD_BYTES
        if (savedLocal != null) {
            val (playlist, idx) = buildMediaPlaylist(overrideTargetLocal = savedLocal)
            onOpenMedia(
                MediaViewerPayload(
                    title = entry.name,
                    localFile = savedLocal,
                    isVideo = entry.isVideo,
                    isAudio = entry.isAudio,
                    remotePeer = peer,
                    remoteEntry = entry,
                    remoteCredentials = pane.credentials,
                    galleryItems = playlist,
                    initialIndex = idx,
                    externalSubtitles = playlist.getOrNull(idx)?.externalSubtitles.orEmpty()
                )
            )
        } else if (isSmallMedia) {
            Toast.makeText(context, "正在保存到本地并播放：${entry.name}", Toast.LENGTH_SHORT).show()
            viewModel.downloadRemoteEntryToDefaultDir(paneId, entry) { downloadedFile ->
                val (playlist, idx) = buildMediaPlaylist(overrideTargetLocal = downloadedFile)
                onOpenMedia(
                    MediaViewerPayload(
                        title = entry.name,
                        localFile = downloadedFile,
                        isVideo = entry.isVideo,
                        isAudio = entry.isAudio,
                        remotePeer = peer,
                        remoteEntry = entry,
                        remoteCredentials = pane.credentials,
                        galleryItems = playlist,
                        initialIndex = idx,
                        externalSubtitles = playlist.getOrNull(idx)?.externalSubtitles.orEmpty()
                    )
                )
            }
        } else {
            val (playlist, idx) = buildMediaPlaylist()
            val firstUrl = playlist.getOrNull(idx)?.remoteUrl ?: RemoteStreamProxyServer.registerStream(
                peer = peer,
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
                    remotePeer = peer,
                    remoteEntry = entry,
                    remoteCredentials = pane.credentials,
                    galleryItems = playlist,
                    initialIndex = idx,
                    externalSubtitles = playlist.getOrNull(idx)?.externalSubtitles.orEmpty()
                )
            )
        }
        return
    }

    // 3. Other files (.apk, .zip, PDF, Office, binaries)
    fun openSavedNonMediaFile(localFile: File) {
        when {
            localFile.extension.equals("zip", ignoreCase = true) ->
                viewModel.openZipArchive(localFile.absolutePath, "", paneId)
            localFile.extension.equals("apk", ignoreCase = true) ->
                installApk(context, localFile)
            else ->
                openLocalFileWithExternalApp(context, localFile)
        }
    }

    if (savedLocal != null) {
        openSavedNonMediaFile(savedLocal)
    } else {
        val autoOpenAfterSave = entry.sizeBytes in 1L..WorkspaceViewModel.AUTO_SAVE_REMOTE_THRESHOLD_BYTES ||
            entry.extension == "apk" ||
            entry.extension == "zip"
        viewModel.downloadRemoteEntryToDefaultDir(
            paneId = paneId,
            entry = entry,
            onSaved = if (autoOpenAfterSave) ({ downloaded -> openSavedNonMediaFile(downloaded) }) else null
        )
    }
}

@Composable
private fun SettingsDialog(
    showSystemStorage: Boolean,
    showHiddenFiles: Boolean,
    themeMode: AppThemeMode,
    onToggleSystemStorage: (Boolean) -> Unit,
    onToggleHiddenFiles: (Boolean) -> Unit,
    onSelectThemeMode: (AppThemeMode) -> Unit,
    onEnsureNotifPermission: () -> Unit,
    onNotice: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val settings = remember(context) { AppSettingsStore(context) }
    var bootAutoStart by remember { mutableStateOf(settings.bootAutoStart) }
    var allowResident by remember { mutableStateOf(settings.allowBackgroundResident) }
    var batteryUnrestricted by remember {
        mutableStateOf(BlinkResidentService.isIgnoringBatteryOptimizations(context))
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                batteryUnrestricted = BlinkResidentService.isIgnoringBatteryOptimizations(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("设置") },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.verticalScroll(rememberScrollState())
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onToggleSystemStorage(!showSystemStorage) }
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("显示系统存储", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "在主页显示「系统」根目录入口",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = showSystemStorage,
                        onCheckedChange = onToggleSystemStorage,
                        colors = vividSwitchColors()
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onToggleHiddenFiles(!showHiddenFiles) }
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("显示隐藏文件", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "显示以“.”开头的系统与配置文件",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = showHiddenFiles,
                        onCheckedChange = onToggleHiddenFiles,
                        colors = vividSwitchColors()
                    )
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

                Text(
                    text = "后台与自启",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary
                )

                val updateBootAutoStart: (Boolean) -> Unit = { enable ->
                    bootAutoStart = enable
                    settings.bootAutoStart = enable
                    if (enable) {
                        onEnsureNotifPermission()
                        onNotice("已开启开机自启，将自动恢复已开启的共享与剪贴板服务")
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { updateBootAutoStart(!bootAutoStart) }
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                        Text("开机自启", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "手机重启后自动恢复上次开启的局域网文件共享与剪贴板同步",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = bootAutoStart,
                        onCheckedChange = updateBootAutoStart,
                        colors = vividSwitchColors()
                    )
                }

                val updateAllowResident: (Boolean) -> Unit = { enable ->
                    allowResident = enable
                    settings.allowBackgroundResident = enable
                    if (enable) {
                        onEnsureNotifPermission()
                    }
                    BlinkResidentService.syncResidentState(context)
                    if (enable && !batteryUnrestricted) {
                        BlinkResidentService.requestIgnoreBatteryOptimizations(context)
                    }
                    onNotice(if (enable) "已开启后台常驻守护服务" else "已关闭后台常驻守护服务")
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { updateAllowResident(!allowResident) }
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                        Text("允许后台常驻", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "保持常驻守护通知与低功耗 Wi-Fi 锁，退到后台或锁屏不断连",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = allowResident,
                        onCheckedChange = updateAllowResident,
                        colors = vividSwitchColors()
                    )
                }

                Text(
                    text = if (batteryUnrestricted) {
                        "省电白名单状态：已豁免后台电池限制（推荐）"
                    } else {
                        "省电白名单状态：未豁免（建议开启防止系统杀后台或拦截自启）"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = if (batteryUnrestricted) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )

                if (!batteryUnrestricted) {
                    OutlinedButton(
                        onClick = { BlinkResidentService.requestIgnoreBatteryOptimizations(context) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("一键加入后台无限制白名单")
                    }
                }
                TextButton(
                    onClick = { BlinkResidentService.openAppSystemSettings(context) },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("打开系统自启 / 后台权限页")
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
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
        Toast.makeText(context, "请先授予 Blink「安装未知应用」权限，授权后再次点击即可安装", Toast.LENGTH_LONG).show()
        runCatching {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
        return
    }
    runCatching {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }.onFailure {
        Toast.makeText(context, "调起安装器失败：${it.message}", Toast.LENGTH_SHORT).show()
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
        item.isApk -> installApk(context, item.file)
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
        else -> openLocalFileWithExternalApp(context, item.file)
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
    if (file.extension.equals("apk", ignoreCase = true)) {
        installApk(context, file)
        return
    }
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
