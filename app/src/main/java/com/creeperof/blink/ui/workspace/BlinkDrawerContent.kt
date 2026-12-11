package com.creeperof.blink.ui.workspace

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.ContentPasteGo
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.SdStorage
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Usb
import androidx.compose.material.icons.rounded.WifiTethering
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.NavigationDrawerItemDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.creeperof.blink.data.ExternalStorageVolume
import com.creeperof.blink.data.FolderBookmark
import com.creeperof.blink.data.RemoteBookmark
import com.creeperof.blink.protocol.LanPeer
import com.creeperof.blink.protocol.RemoteProtocol
import kotlinx.coroutines.launch

data class DrawerFolderNode(
    val name: String,
    val path: String
)

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun BlinkDrawerContent(
    activePaneLabel: String,
    activeMode: PaneMode,
    internalStoragePath: String = "/storage/emulated/0",
    bookmarks: List<FolderBookmark>,
    externalVolumes: List<ExternalStorageVolume> = emptyList(),
    remoteBookmarks: List<RemoteBookmark> = emptyList(),
    savedPeers: List<LanPeer>,
    clipboardSyncRunning: Boolean,
    clipboardPeerCount: Int,
    clipboardPort: Int,
    phoneShareRunning: Boolean,
    phoneSharePort: Int = 52440,
    onLoadLocalSubfolders: suspend (String) -> List<DrawerFolderNode> = { emptyList() },
    onLoadRemoteSubfolders: suspend (LanPeer, String) -> List<DrawerFolderNode> = { _, _ -> emptyList() },
    onGoHome: () -> Unit,
    onOpenSystemRoot: () -> Unit,
    onOpenInternalStorage: () -> Unit,
    onOpenBookmark: (String) -> Unit,
    onRemoveBookmark: (String) -> Unit,
    onOpenRemoteBookmark: (RemoteBookmark) -> Unit = {},
    onRemoveRemoteBookmark: (RemoteBookmark) -> Unit = {},
    onOpenRemotePeer: (LanPeer) -> Unit,
    onOpenRemotePeerPath: (LanPeer, String) -> Unit = { peer, _ -> onOpenRemotePeer(peer) },
    onLongPressSavedPeer: (LanPeer) -> Unit,
    onOpenRemoteHub: () -> Unit,
    onOpenClipboardSync: () -> Unit,
    onOpenPhoneShare: () -> Unit,
    onOpenSettings: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val expandedMap = remember { mutableStateMapOf<String, Boolean>() }
    val childrenMap = remember { mutableStateMapOf<String, List<DrawerFolderNode>>() }
    val loadingMap = remember { mutableStateMapOf<String, Boolean>() }

    fun toggleLocalTreeNode(nodeKey: String, dirPath: String) {
        val next = !(expandedMap[nodeKey] ?: false)
        expandedMap[nodeKey] = next
        if (next && !childrenMap.containsKey(nodeKey) && loadingMap[nodeKey] != true) {
            loadingMap[nodeKey] = true
            scope.launch {
                val loaded = runCatching { onLoadLocalSubfolders(dirPath) }.getOrDefault(emptyList())
                childrenMap[nodeKey] = loaded
                loadingMap[nodeKey] = false
            }
        }
    }

    fun toggleRemoteTreeNode(nodeKey: String, peer: LanPeer, remotePath: String) {
        val next = !(expandedMap[nodeKey] ?: false)
        expandedMap[nodeKey] = next
        if (next && !childrenMap.containsKey(nodeKey) && loadingMap[nodeKey] != true) {
            loadingMap[nodeKey] = true
            scope.launch {
                val loaded = runCatching { onLoadRemoteSubfolders(peer, remotePath) }.getOrDefault(emptyList())
                childrenMap[nodeKey] = loaded
                loadingMap[nodeKey] = false
            }
        }
    }

    @Composable
    fun RenderLocalSubtree(parentKey: String, depth: Int) {
        if (expandedMap[parentKey] != true || depth > 7) return
        val children = childrenMap[parentKey]
        if (loadingMap[parentKey] == true && children == null) {
            Text(
                text = "正在加载子目录...",
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = (28 + depth * 14).dp, top = 2.dp, bottom = 4.dp)
            )
            return
        }
        if (children != null && children.isEmpty()) {
            Text(
                text = "（无子文件夹）",
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                modifier = Modifier.padding(start = (28 + depth * 14).dp, top = 2.dp, bottom = 4.dp)
            )
            return
        }
        children.orEmpty().forEach { node ->
            val childKey = "$parentKey>${node.path}"
            val isSelected = (activeMode as? PaneMode.LocalDir)?.path?.trimEnd('/') == node.path.trimEnd('/')
            DrawerSubfolderTreeRow(
                name = node.name,
                depth = depth,
                selected = isSelected,
                expanded = expandedMap[childKey] == true,
                loading = loadingMap[childKey] == true,
                onClick = { onOpenBookmark(node.path) },
                onToggleExpand = { toggleLocalTreeNode(childKey, node.path) }
            )
            RenderLocalSubtree(childKey, depth + 1)
        }
    }

    @Composable
    fun RenderRemoteSubtree(parentKey: String, peer: LanPeer, depth: Int) {
        if (expandedMap[parentKey] != true || depth > 7) return
        val children = childrenMap[parentKey]
        if (loadingMap[parentKey] == true && children == null) {
            Text(
                text = "正在加载远端子目录...",
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = (28 + depth * 14).dp, top = 2.dp, bottom = 4.dp)
            )
            return
        }
        if (children != null && children.isEmpty()) {
            Text(
                text = "（无子文件夹）",
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                modifier = Modifier.padding(start = (28 + depth * 14).dp, top = 2.dp, bottom = 4.dp)
            )
            return
        }
        children.orEmpty().forEach { node ->
            val childKey = "$parentKey>${node.path}"
            val isSelected = (activeMode as? PaneMode.RemoteDir)?.let {
                it.peer.id == peer.id && it.remotePath.trimEnd('/').ifEmpty { "/" } == node.path.trimEnd('/').ifEmpty { "/" }
            } == true
            DrawerSubfolderTreeRow(
                name = node.name,
                depth = depth,
                selected = isSelected,
                expanded = expandedMap[childKey] == true,
                loading = loadingMap[childKey] == true,
                onClick = { onOpenRemotePeerPath(peer, node.path) },
                onToggleExpand = { toggleRemoteTreeNode(childKey, peer, node.path) }
            )
            RenderRemoteSubtree(childKey, peer, depth + 1)
        }
    }

    ModalDrawerSheet {
        Column(
            modifier = Modifier
                .verticalScroll(rememberScrollState())
                .padding(vertical = 12.dp)
        ) {
            Column(modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp)) {
                Text(
                    text = "Blink",
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = "当前焦点：$activePaneLabel",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Spacer(Modifier.height(4.dp))

            // 主页
            NavigationDrawerItem(
                label = { Text("主页") },
                selected = activeMode == PaneMode.Home,
                onClick = onGoHome,
                icon = { Icon(Icons.Rounded.Home, contentDescription = null) },
                modifier = Modifier.padding(NavigationDrawerItemDefaults.ItemPadding)
            )

            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp, horizontal = 16.dp))

            // 本地（支持懒加载可折叠子目录树）
            Text(
                text = "本地",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 6.dp)
            )

            val sysRootKey = "local_root:/"
            ExpandableDrawerRootCard(
                icon = Icons.Rounded.Memory,
                iconTint = MaterialTheme.colorScheme.onSurfaceVariant,
                title = "系统根目录",
                subtitle = "/",
                selected = (activeMode as? PaneMode.LocalDir)?.path == "/",
                expanded = expandedMap[sysRootKey] == true,
                loading = loadingMap[sysRootKey] == true,
                onClick = onOpenSystemRoot,
                onLongClick = null,
                onToggleExpand = { toggleLocalTreeNode(sysRootKey, "/") }
            )
            RenderLocalSubtree(sysRootKey, depth = 1)

            val internalKey = "local_internal:$internalStoragePath"
            ExpandableDrawerRootCard(
                icon = Icons.Rounded.PhoneAndroid,
                iconTint = MaterialTheme.colorScheme.primary,
                title = "内部存储",
                subtitle = internalStoragePath,
                selected = (activeMode as? PaneMode.LocalDir)?.path?.trimEnd('/') == internalStoragePath.trimEnd('/'),
                expanded = expandedMap[internalKey] == true,
                loading = loadingMap[internalKey] == true,
                onClick = onOpenInternalStorage,
                onLongClick = null,
                onToggleExpand = { toggleLocalTreeNode(internalKey, internalStoragePath) }
            )
            RenderLocalSubtree(internalKey, depth = 1)

            externalVolumes.forEach { vol ->
                val volKey = "local_ext:${vol.path}"
                ExpandableDrawerRootCard(
                    icon = if (vol.isUsb) Icons.Rounded.Usb else Icons.Rounded.SdStorage,
                    iconTint = MaterialTheme.colorScheme.secondary,
                    title = vol.label,
                    subtitle = vol.path,
                    selected = (activeMode as? PaneMode.LocalDir)?.path?.trimEnd('/') == vol.path.trimEnd('/'),
                    expanded = expandedMap[volKey] == true,
                    loading = loadingMap[volKey] == true,
                    onClick = { onOpenBookmark(vol.path) },
                    onLongClick = null,
                    onToggleExpand = { toggleLocalTreeNode(volKey, vol.path) }
                )
                RenderLocalSubtree(volKey, depth = 1)
            }

            bookmarks.forEach { bm ->
                val bmKey = "local_bm:${bm.path}"
                val selected = (activeMode as? PaneMode.LocalDir)?.path?.trimEnd('/') == bm.path.trimEnd('/')
                ExpandableDrawerRootCard(
                    icon = Icons.Rounded.Bookmark,
                    iconTint = MaterialTheme.colorScheme.primary,
                    title = bm.name,
                    subtitle = bm.path,
                    selected = selected,
                    expanded = expandedMap[bmKey] == true,
                    loading = loadingMap[bmKey] == true,
                    onClick = { onOpenBookmark(bm.path) },
                    onLongClick = { onRemoveBookmark(bm.path) },
                    onToggleExpand = { toggleLocalTreeNode(bmKey, bm.path) }
                )
                RenderLocalSubtree(bmKey, depth = 1)
            }

            remoteBookmarks.forEach { rbm ->
                val rbmKey = "remote_bm:${rbm.peerId}:${rbm.remotePath}"
                val matchedPeer = savedPeers.firstOrNull { it.id == rbm.peerId }
                val selected = (activeMode as? PaneMode.RemoteDir)?.let {
                    it.peer.id == rbm.peerId && it.remotePath.trimEnd('/').ifEmpty { "/" } == rbm.remotePath.trimEnd('/').ifEmpty { "/" }
                } == true
                ExpandableDrawerRootCard(
                    icon = Icons.Rounded.Bookmark,
                    iconTint = MaterialTheme.colorScheme.tertiary,
                    title = rbm.name,
                    subtitle = "${rbm.protocol.label} · ${rbm.remotePath}",
                    selected = selected,
                    expanded = expandedMap[rbmKey] == true,
                    loading = loadingMap[rbmKey] == true,
                    onClick = { onOpenRemoteBookmark(rbm) },
                    onLongClick = { onRemoveRemoteBookmark(rbm) },
                    onToggleExpand = if (matchedPeer != null) {
                        { toggleRemoteTreeNode(rbmKey, matchedPeer, rbm.remotePath) }
                    } else null
                )
                if (matchedPeer != null) {
                    RenderRemoteSubtree(rbmKey, matchedPeer, depth = 1)
                }
            }

            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp, horizontal = 16.dp))

            // 远端存储（仅显示已添加的远端存储；支持长按排序与懒加载展开子目录树）
            Text(
                text = "远端存储",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 6.dp)
            )

            if (savedPeers.isEmpty()) {
                Text(
                    text = "暂未添加远端存储（扫描到的局域网主机需先添加）",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 6.dp)
                )
            } else {
                savedPeers.forEach { peer ->
                    val peerKey = "remote_peer:${peer.id}"
                    val selected = (activeMode as? PaneMode.RemoteDir)?.let {
                        it.peer.id == peer.id && (it.remotePath == "/" || it.remotePath.isBlank())
                    } == true
                    ExpandableDrawerRootCard(
                        icon = if (peer.protocol == RemoteProtocol.SFTP) Icons.Rounded.Dns else Icons.Rounded.Computer,
                        iconTint = MaterialTheme.colorScheme.onSurfaceVariant,
                        title = peer.deviceName,
                        subtitle = "${peer.protocol.label} · ${peer.ip}:${peer.port}",
                        selected = selected,
                        expanded = expandedMap[peerKey] == true,
                        loading = loadingMap[peerKey] == true,
                        onClick = { onOpenRemotePeer(peer) },
                        onLongClick = { onLongPressSavedPeer(peer) },
                        onToggleExpand = { toggleRemoteTreeNode(peerKey, peer, "/") }
                    )
                    RenderRemoteSubtree(peerKey, peer, depth = 1)
                }
            }

            NavigationDrawerItem(
                label = { Text("管理 / 添加远端存储") },
                selected = activeMode == PaneMode.RemoteHub,
                onClick = onOpenRemoteHub,
                icon = { Icon(Icons.Rounded.Add, contentDescription = null) },
                modifier = Modifier.padding(NavigationDrawerItemDefaults.ItemPadding)
            )

            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp, horizontal = 16.dp))

            // Blink 伴侣工具
            Text(
                text = "Blink 伴侣",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 6.dp)
            )
            NavigationDrawerItem(
                label = {
                    Column {
                        Text("剪贴板双向同步")
                        Text(
                            text = if (clipboardSyncRunning) "运行中 (端口 $clipboardPort) · $clipboardPeerCount 台在线" else "未开启 (端口 $clipboardPort)",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (clipboardSyncRunning) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                selected = false,
                onClick = onOpenClipboardSync,
                icon = { Icon(Icons.Rounded.ContentPasteGo, contentDescription = null) },
                modifier = Modifier.padding(NavigationDrawerItemDefaults.ItemPadding)
            )
            NavigationDrawerItem(
                label = {
                    Column {
                        Text("局域网文件共享")
                        Text(
                            text = if (phoneShareRunning) "运行中 (端口 $phoneSharePort) · WebDAV / 网页直传" else "未开启 (端口 $phoneSharePort)",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (phoneShareRunning) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                selected = false,
                onClick = onOpenPhoneShare,
                icon = { Icon(Icons.Rounded.WifiTethering, contentDescription = null) },
                modifier = Modifier.padding(NavigationDrawerItemDefaults.ItemPadding)
            )

            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp, horizontal = 16.dp))

            NavigationDrawerItem(
                label = { Text("设置") },
                selected = false,
                onClick = onOpenSettings,
                icon = { Icon(Icons.Rounded.Settings, contentDescription = null) },
                modifier = Modifier.padding(NavigationDrawerItemDefaults.ItemPadding)
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ExpandableDrawerRootCard(
    icon: ImageVector,
    iconTint: Color,
    title: String,
    subtitle: String,
    selected: Boolean,
    expanded: Boolean,
    loading: Boolean,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)?,
    onToggleExpand: (() -> Unit)?
) {
    Surface(
        color = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(24.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 2.dp)
            .clip(RoundedCornerShape(24.dp))
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick
            )
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.padding(start = 16.dp, end = 6.dp, top = 7.dp, bottom = 7.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(20.dp)
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(subtitle, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (onToggleExpand != null) {
                IconButton(
                    onClick = onToggleExpand,
                    modifier = Modifier.size(32.dp)
                ) {
                    if (loading) {
                        CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(14.dp))
                    } else {
                        Icon(
                            imageVector = if (expanded) Icons.Rounded.ExpandMore else Icons.Rounded.ChevronRight,
                            contentDescription = if (expanded) "折叠子目录" else "展开子目录",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DrawerSubfolderTreeRow(
    name: String,
    depth: Int,
    selected: Boolean,
    expanded: Boolean,
    loading: Boolean,
    onClick: () -> Unit,
    onToggleExpand: () -> Unit
) {
    val startPad = (16 + depth * 13).coerceAtMost(96).dp
    Surface(
        color = if (selected) MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.85f) else Color.Transparent,
        shape = RoundedCornerShape(18.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = startPad, end = 12.dp, top = 1.dp, bottom = 1.dp)
            .clip(RoundedCornerShape(18.dp))
            .clickable(onClick = onClick)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.padding(start = 6.dp, end = 4.dp, top = 4.dp, bottom = 4.dp)
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(24.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .clickable(onClick = onToggleExpand)
            ) {
                if (loading) {
                    CircularProgressIndicator(strokeWidth = 1.8.dp, modifier = Modifier.size(12.dp))
                } else {
                    Icon(
                        imageVector = if (expanded) Icons.Rounded.ExpandMore else Icons.Rounded.ChevronRight,
                        contentDescription = if (expanded) "折叠" else "展开",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
            Icon(
                imageVector = Icons.Rounded.Folder,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.88f),
                modifier = Modifier.size(16.dp)
            )
            Text(
                text = name,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
        }
    }
}
