package com.creeperof.blink.ui.workspace

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.CloudQueue
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Radar
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.creeperof.blink.data.FileCategory
import com.creeperof.blink.data.LocalFileItem
import com.creeperof.blink.data.StorageSpaceInfo
import com.creeperof.blink.data.formatFileSize
import com.creeperof.blink.protocol.LanPeer
import com.creeperof.blink.protocol.WebDavEntry
import com.creeperof.blink.ui.components.LocalFileThumbnail
import com.creeperof.blink.ui.components.RemoteFileIcon
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun PaneContentView(
    paneId: PaneId,
    pane: PaneState,
    isDualPane: Boolean,
    isActive: Boolean,
    isGridView: Boolean,
    searchQuery: String,
    showSystemStorage: Boolean,
    storageSpace: StorageSpaceInfo,
    allPeers: List<LanPeer>,
    isScanningPeers: Boolean,
    onFocusPane: () -> Unit,
    onStepUp: () -> Unit,
    onOpenMainStorage: () -> Unit,
    onOpenSystemRoot: () -> Unit,
    onOpenDownload: () -> Unit,
    onOpenCategory: (FileCategory) -> Unit,
    onOpenCloud: () -> Unit,
    onOpenRemoteHub: () -> Unit,
    onScanPeers: () -> Unit,
    onRequestAddManualPeer: () -> Unit,
    onRemoveManualPeer: (String) -> Unit,
    onOpenRemotePeer: (LanPeer) -> Unit,
    onLocalItemClick: (LocalFileItem) -> Unit,
    onLocalItemLongClick: (LocalFileItem) -> Unit,
    onLocalRename: (File) -> Unit,
    onLocalDelete: (File) -> Unit,
    onLocalUnzip: (File) -> Unit,
    onRemoteEntryClick: (WebDavEntry) -> Unit,
    onRemoteEntryLongClick: (WebDavEntry) -> Unit,
    onRemoteDownload: (WebDavEntry) -> Unit,
    onRemoteDelete: (WebDavEntry) -> Unit,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .clickable(enabled = isDualPane && !isActive, onClick = onFocusPane)
    ) {
        // In dual-pane (MT Manager style), each pane shows its own compact highlighted path header
        if (isDualPane) {
            val headerBg = if (isActive) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
            }
            val headerFg = if (isActive) {
                MaterialTheme.colorScheme.onPrimaryContainer
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .background(headerBg)
                    .clickable(onClick = onFocusPane)
                    .padding(horizontal = 8.dp, vertical = 6.dp)
            ) {
                if (pane.canStepUp) {
                    Icon(
                        imageVector = Icons.Rounded.ArrowUpward,
                        contentDescription = "上级目录",
                        tint = headerFg,
                        modifier = Modifier
                            .size(18.dp)
                            .clickable {
                                onFocusPane()
                                onStepUp()
                            }
                    )
                    Spacer(Modifier.size(4.dp))
                }
                Text(
                    text = pane.headerTitle,
                    color = headerFg,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
            }
        }

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            when (pane.mode) {
                PaneMode.Home -> {
                    HomeGridView(
                        compact = isDualPane,
                        showSystemStorage = showSystemStorage,
                        storageSpace = storageSpace,
                        remotePeerCount = allPeers.size,
                        onOpenMainStorage = { onFocusPane(); onOpenMainStorage() },
                        onOpenSystemRoot = { onFocusPane(); onOpenSystemRoot() },
                        onOpenDownload = { onFocusPane(); onOpenDownload() },
                        onOpenCategory = { onFocusPane(); onOpenCategory(it) },
                        onOpenCloud = { onFocusPane(); onOpenCloud() },
                        onOpenRemote = { onFocusPane(); onOpenRemoteHub() }
                    )
                }

                PaneMode.CloudPlaceholder -> {
                    Column(
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(24.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.CloudQueue,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(56.dp)
                        )
                        Spacer(Modifier.height(12.dp))
                        Text("云服务", style = MaterialTheme.typography.titleMedium)
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = "预留入口：后续版本将支持接入 Google Drive、OneDrive 等主流网盘。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                PaneMode.RemoteHub -> {
                    RemoteHubPaneContent(
                        compact = isDualPane,
                        peers = allPeers,
                        isScanning = isScanningPeers,
                        onScan = { onFocusPane(); onScanPeers() },
                        onAddManual = { onFocusPane(); onRequestAddManualPeer() },
                        onOpenPeer = { onFocusPane(); onOpenRemotePeer(it) },
                        onRemovePeer = onRemoveManualPeer
                    )
                }

                is PaneMode.LocalDir, is PaneMode.LocalCategory -> {
                    val items = if (searchQuery.isBlank() || !isActive) {
                        pane.localItems
                    } else {
                        val q = searchQuery.trim().lowercase()
                        pane.localItems.filter { it.name.lowercase().contains(q) }
                    }
                    when {
                        pane.isLoading -> CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
                        pane.error != null -> PaneErrorState(pane.error, onRetry, Modifier.align(Alignment.Center))
                        items.isEmpty() -> Text(
                            text = "目录为空",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.align(Alignment.Center)
                        )
                        !isDualPane && isGridView -> {
                            LazyVerticalGrid(
                                columns = GridCells.Adaptive(minSize = 108.dp),
                                contentPadding = PaddingValues(12.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                modifier = Modifier.fillMaxSize()
                            ) {
                                items(items, key = { it.path }) { item ->
                                    LocalFileGridTile(
                                        item = item,
                                        selected = item.path in pane.selectedKeys,
                                        onClick = { onFocusPane(); onLocalItemClick(item) },
                                        onLongClick = { onFocusPane(); onLocalItemLongClick(item) }
                                    )
                                }
                            }
                        }
                        else -> {
                            LazyColumn(
                                contentPadding = PaddingValues(
                                    horizontal = if (isDualPane) 4.dp else 10.dp,
                                    vertical = 4.dp
                                ),
                                modifier = Modifier.fillMaxSize()
                            ) {
                                items(items, key = { it.path }) { item ->
                                    LocalFileListRow(
                                        item = item,
                                        compact = isDualPane,
                                        selected = item.path in pane.selectedKeys,
                                        onClick = { onFocusPane(); onLocalItemClick(item) },
                                        onLongClick = { onFocusPane(); onLocalItemLongClick(item) },
                                        onRename = { onFocusPane(); onLocalRename(item.file) },
                                        onDelete = { onFocusPane(); onLocalDelete(item.file) },
                                        onUnzip = if (item.isZip) ({ onFocusPane(); onLocalUnzip(item.file) }) else null
                                    )
                                    if (isDualPane) {
                                        HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
                                    }
                                }
                            }
                        }
                    }
                }

                is PaneMode.RemoteDir -> {
                    val entries = if (searchQuery.isBlank() || !isActive) {
                        pane.remoteEntries
                    } else {
                        val q = searchQuery.trim().lowercase()
                        pane.remoteEntries.filter { it.name.lowercase().contains(q) }
                    }
                    when {
                        pane.isLoading -> CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
                        pane.error != null -> PaneErrorState(pane.error, onRetry, Modifier.align(Alignment.Center))
                        entries.isEmpty() -> Text(
                            text = if (pane.mode.remotePath == "/") "电脑端暂无已启用共享" else "目录为空",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.align(Alignment.Center)
                        )
                        else -> {
                            LazyColumn(
                                contentPadding = PaddingValues(
                                    horizontal = if (isDualPane) 4.dp else 10.dp,
                                    vertical = 4.dp
                                ),
                                modifier = Modifier.fillMaxSize()
                            ) {
                                items(entries, key = { it.remotePath }) { entry ->
                                    RemoteEntryRow(
                                        entry = entry,
                                        compact = isDualPane,
                                        selected = entry.remotePath in pane.selectedKeys,
                                        canDelete = pane.mode.remotePath != "/",
                                        onClick = { onFocusPane(); onRemoteEntryClick(entry) },
                                        onLongClick = { onFocusPane(); onRemoteEntryLongClick(entry) },
                                        onDownload = { onFocusPane(); onRemoteDownload(entry) },
                                        onDelete = { onFocusPane(); onRemoteDelete(entry) }
                                    )
                                    if (isDualPane) {
                                        HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RemoteHubPaneContent(
    compact: Boolean,
    peers: List<LanPeer>,
    isScanning: Boolean,
    onScan: () -> Unit,
    onAddManual: () -> Unit,
    onOpenPeer: (LanPeer) -> Unit,
    onRemovePeer: (String) -> Unit
) {
    LazyColumn(
        contentPadding = PaddingValues(if (compact) 8.dp else 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier.fillMaxSize()
    ) {
        item {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Button(
                    onClick = onScan,
                    enabled = !isScanning,
                    modifier = Modifier.weight(1f)
                ) {
                    if (isScanning) {
                        CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(16.dp))
                    } else {
                        Icon(Icons.Rounded.Radar, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.size(4.dp))
                        Text(if (compact) "扫描" else "扫描局域网 Blink", maxLines = 1)
                    }
                }
                Button(onClick = onAddManual) {
                    Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    if (!compact) {
                        Spacer(Modifier.size(4.dp))
                        Text("手动添加")
                    }
                }
            }
        }

        if (peers.isEmpty() && !isScanning) {
            item {
                Card(
                    shape = RoundedCornerShape(14.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "未发现局域网内的电脑端 Blink。\n请确认电脑与手机在同一 Wi-Fi 下并已开启 Blink 共享服务，或点击右上角手动添加。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(14.dp)
                    )
                }
            }
        }

        items(peers, key = { it.id }) { peer ->
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surface,
                tonalElevation = 1.dp,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .clickable { onOpenPeer(peer) }
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.padding(if (compact) 10.dp else 14.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Computer,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(if (compact) 26.dp else 34.dp)
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = peer.deviceName,
                            style = if (compact) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.titleSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "${peer.ip}:${peer.port}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1
                        )
                    }
                    Icon(
                        imageVector = if (peer.requireAuth) Icons.Rounded.Lock else Icons.Rounded.LockOpen,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp)
                    )
                    if (peer.isManual) {
                        IconButton(onClick = { onRemovePeer(peer.id) }, modifier = Modifier.size(30.dp)) {
                            Icon(Icons.Rounded.DeleteOutline, contentDescription = "移除", modifier = Modifier.size(18.dp))
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun LocalFileListRow(
    item: LocalFileItem,
    compact: Boolean,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
    onUnzip: (() -> Unit)?
) {
    var menuOpen by remember { mutableStateOf(false) }
    val dateFmt = remember { SimpleDateFormat(if (compact) "MM-dd HH:mm" else "yyyy-MM-dd HH:mm", Locale.getDefault()) }
    val bg = if (selected) {
        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f)
    } else if (compact) {
        MaterialTheme.colorScheme.background
    } else {
        MaterialTheme.colorScheme.surface
    }

    Surface(
        shape = RoundedCornerShape(if (compact) 6.dp else 12.dp),
        color = bg,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = if (compact) 1.dp else 3.dp)
            .clip(RoundedCornerShape(if (compact) 6.dp else 12.dp))
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 12.dp),
            modifier = Modifier.padding(
                horizontal = if (compact) 6.dp else 12.dp,
                vertical = if (compact) 6.dp else 9.dp
            )
        ) {
            Box {
                LocalFileThumbnail(item = item, size = if (compact) 32.dp else 42.dp)
                if (selected) {
                    Icon(
                        imageVector = Icons.Rounded.CheckCircle,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .size(15.dp)
                            .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(8.dp))
                    )
                }
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.name,
                    fontSize = if (compact) 13.sp else 15.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                val meta = if (item.isDirectory) {
                    "${item.childCount} 项 · ${dateFmt.format(Date(item.lastModified))}"
                } else {
                    "${formatFileSize(item.sizeBytes)} · ${dateFmt.format(Date(item.lastModified))}"
                }
                Text(
                    text = meta,
                    fontSize = if (compact) 10.sp else 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (!compact) {
                Box {
                    IconButton(onClick = { menuOpen = true }) {
                        Icon(Icons.Rounded.MoreVert, contentDescription = "更多")
                    }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        DropdownMenuItem(text = { Text("重命名") }, onClick = { menuOpen = false; onRename() })
                        if (onUnzip != null) {
                            DropdownMenuItem(text = { Text("解压到当前目录") }, onClick = { menuOpen = false; onUnzip() })
                        }
                        DropdownMenuItem(text = { Text("删除") }, onClick = { menuOpen = false; onDelete() })
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun LocalFileGridTile(
    item: LocalFileItem,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
    val bg = if (selected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f) else MaterialTheme.colorScheme.surface
    Card(
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = bg),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(10.dp)
        ) {
            LocalFileThumbnail(item = item, size = 60.dp)
            Spacer(Modifier.height(6.dp))
            Text(text = item.name, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(
                text = if (item.isDirectory) "${item.childCount} 项" else formatFileSize(item.sizeBytes),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RemoteEntryRow(
    entry: WebDavEntry,
    compact: Boolean,
    selected: Boolean,
    canDelete: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onDownload: () -> Unit,
    onDelete: () -> Unit
) {
    val bg = if (selected) {
        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f)
    } else if (compact) {
        MaterialTheme.colorScheme.background
    } else {
        MaterialTheme.colorScheme.surface
    }

    Surface(
        shape = RoundedCornerShape(if (compact) 6.dp else 12.dp),
        color = bg,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = if (compact) 1.dp else 3.dp)
            .clip(RoundedCornerShape(if (compact) 6.dp else 12.dp))
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 12.dp),
            modifier = Modifier.padding(
                horizontal = if (compact) 6.dp else 12.dp,
                vertical = if (compact) 6.dp else 9.dp
            )
        ) {
            Box {
                RemoteFileIcon(
                    isDirectory = entry.isDirectory,
                    extension = entry.extension,
                    size = if (compact) 32.dp else 42.dp
                )
                if (selected) {
                    Icon(
                        imageVector = Icons.Rounded.CheckCircle,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .size(15.dp)
                            .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(8.dp))
                    )
                }
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = entry.name,
                    fontSize = if (compact) 13.sp else 15.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = if (entry.isDirectory) "文件夹" else formatFileSize(entry.sizeBytes),
                    fontSize = if (compact) 10.sp else 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1
                )
            }
            if (!compact) {
                if (!entry.isDirectory) {
                    if (entry.isVideo || entry.isAudio || entry.isImage) {
                        IconButton(onClick = onClick) {
                            Icon(Icons.Rounded.PlayArrow, contentDescription = "在线播放", tint = MaterialTheme.colorScheme.primary)
                        }
                    }
                    IconButton(onClick = onDownload) {
                        Icon(Icons.Rounded.CloudDownload, contentDescription = "下载")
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
}

@Composable
private fun PaneErrorState(
    error: String,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = modifier.padding(16.dp)
    ) {
        Text(text = error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        Spacer(Modifier.height(10.dp))
        Button(onClick = onRetry) { Text("重试") }
    }
}
