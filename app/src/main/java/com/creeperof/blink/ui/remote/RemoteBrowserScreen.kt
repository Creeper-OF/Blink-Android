package com.creeperof.blink.ui.remote

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ViewList
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.creeperof.blink.data.formatFileSize
import com.creeperof.blink.protocol.WebDavEntry
import com.creeperof.blink.ui.components.ConfirmDeleteDialog
import com.creeperof.blink.ui.components.PeerAuthDialog
import com.creeperof.blink.ui.components.RemoteFileIcon
import com.creeperof.blink.ui.components.TextInputDialog

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RemoteBrowserScreen(
    viewModel: RemoteBrowserViewModel,
    onExitPeer: () -> Unit,
    onOpenRemoteMedia: (title: String, url: String, authHeader: String?, isVideo: Boolean, isAudio: Boolean) -> Unit
) {
    val state by viewModel.uiState.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }

    var showNewFolderDialog by remember { mutableStateOf(false) }
    var deleteTarget by remember { mutableStateOf<WebDavEntry?>(null) }
    var manualAuthPrompt by remember { mutableStateOf(false) }

    val uploadPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) viewModel.uploadFromUri(uri)
    }

    LaunchedEffect(state.message) {
        state.message?.let {
            snackbarHostState.showSnackbar(it)
            viewModel.clearMessage()
        }
    }

    BackHandler {
        if (!viewModel.navigateUp()) onExitPeer()
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = state.peer?.deviceName ?: "电脑共享",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = state.currentPath,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = { if (!viewModel.navigateUp()) onExitPeer() }) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    IconButton(onClick = { manualAuthPrompt = true }) {
                        Icon(Icons.Rounded.Key, contentDescription = "修改登录凭据")
                    }
                    IconButton(onClick = { viewModel.toggleGridView() }) {
                        Icon(
                            if (state.isGridView) Icons.AutoMirrored.Rounded.ViewList else Icons.Rounded.GridView,
                            contentDescription = "切换视图"
                        )
                    }
                    if (!state.isAtRoot) {
                        IconButton(onClick = { showNewFolderDialog = true }) {
                            Icon(Icons.Rounded.CreateNewFolder, contentDescription = "新建文件夹")
                        }
                    }
                    IconButton(onClick = { viewModel.loadDirectory() }) {
                        Icon(Icons.Rounded.Refresh, contentDescription = "刷新")
                    }
                }
            )
        },
        floatingActionButton = {
            if (!state.isAtRoot) {
                FloatingActionButton(onClick = { uploadPicker.launch(arrayOf("*/*")) }) {
                    Icon(Icons.Rounded.CloudUpload, contentDescription = "上传文件到电脑")
                }
            }
        }
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            when {
                state.isLoading -> {
                    CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
                }
                state.error != null -> {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(24.dp)
                    ) {
                        Text(
                            text = state.error!!,
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Spacer(Modifier.height(12.dp))
                        Button(onClick = { viewModel.loadDirectory() }) {
                            Text("重试")
                        }
                    }
                }
                state.entries.isEmpty() -> {
                    Text(
                        text = if (state.isAtRoot) "电脑端暂未启用任何共享目录" else "该目录为空",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.align(Alignment.Center)
                    )
                }
                state.isGridView -> {
                    LazyVerticalGrid(
                        columns = GridCells.Adaptive(minSize = 115.dp),
                        contentPadding = PaddingValues(12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.fillMaxSize()
                    ) {
                        items(state.entries, key = { it.remotePath }) { entry ->
                            RemoteGridCard(
                                entry = entry,
                                onClick = {
                                    handleRemoteEntryClick(entry, viewModel, onOpenRemoteMedia)
                                }
                            )
                        }
                    }
                }
                else -> {
                    LazyColumn(
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.fillMaxSize()
                    ) {
                        items(state.entries, key = { it.remotePath }) { entry ->
                            RemoteListRow(
                                entry = entry,
                                canDelete = !state.isAtRoot,
                                onClick = {
                                    handleRemoteEntryClick(entry, viewModel, onOpenRemoteMedia)
                                },
                                onDownload = { viewModel.downloadEntry(entry) },
                                onDelete = { deleteTarget = entry }
                            )
                        }
                    }
                }
            }
        }
    }

    if (state.needsAuth || manualAuthPrompt) {
        PeerAuthDialog(
            peerName = state.peer?.deviceName ?: "Blink 电脑",
            initialCredentials = state.credentials,
            onDismiss = {
                manualAuthPrompt = false
                viewModel.dismissAuth()
            },
            onConfirm = { creds ->
                manualAuthPrompt = false
                viewModel.submitCredentials(creds)
            }
        )
    }

    if (showNewFolderDialog) {
        TextInputDialog(
            title = "在电脑端新建文件夹",
            label = "文件夹名称",
            onDismiss = { showNewFolderDialog = false },
            onConfirm = { name ->
                showNewFolderDialog = false
                viewModel.createFolder(name)
            }
        )
    }

    deleteTarget?.let { target ->
        ConfirmDeleteDialog(
            title = "删除电脑端文件",
            message = "确定要删除电脑端的「${target.name}」吗？（只读共享将自动拒绝删除）",
            onDismiss = { deleteTarget = null },
            onConfirm = {
                deleteTarget = null
                viewModel.deleteEntry(target)
            }
        )
    }
}

@Composable
private fun RemoteListRow(
    entry: WebDavEntry,
    canDelete: Boolean,
    onClick: () -> Unit,
    onDownload: () -> Unit,
    onDelete: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 1.dp,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)
        ) {
            RemoteFileIcon(isDirectory = entry.isDirectory, extension = entry.extension, size = 44.dp)
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = entry.name,
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = if (entry.isDirectory) "文件夹" else formatFileSize(entry.sizeBytes),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (!entry.isDirectory) {
                if (entry.isVideo || entry.isAudio || entry.isImage) {
                    IconButton(onClick = onClick) {
                        Icon(
                            Icons.Rounded.PlayArrow,
                            contentDescription = "在线预览或播放",
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                }
                IconButton(onClick = onDownload) {
                    Icon(Icons.Rounded.CloudDownload, contentDescription = "下载到手机")
                }
            }
            if (canDelete) {
                IconButton(onClick = onDelete) {
                    Icon(Icons.Rounded.DeleteOutline, contentDescription = "删除")
                }
            }
        }
    }
}

@Composable
private fun RemoteGridCard(
    entry: WebDavEntry,
    onClick: () -> Unit
) {
    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = onClick)
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(12.dp)
        ) {
            RemoteFileIcon(isDirectory = entry.isDirectory, extension = entry.extension, size = 56.dp)
            Spacer(Modifier.height(8.dp))
            Text(
                text = entry.name,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = if (entry.isDirectory) "文件夹" else formatFileSize(entry.sizeBytes),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

private fun handleRemoteEntryClick(
    entry: WebDavEntry,
    viewModel: RemoteBrowserViewModel,
    onOpenRemoteMedia: (title: String, url: String, authHeader: String?, isVideo: Boolean, isAudio: Boolean) -> Unit
) {
    when {
        entry.isDirectory -> viewModel.loadDirectory(entry.remotePath)
        entry.isImage || entry.isVideo || entry.isAudio -> {
            val url = viewModel.buildMediaUrl(entry) ?: return
            onOpenRemoteMedia(entry.name, url, viewModel.buildAuthHeader(), entry.isVideo, entry.isAudio)
        }
        else -> viewModel.downloadEntry(entry)
    }
}
