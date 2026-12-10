package com.creeperof.blink.ui.workspace

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.ContentPasteGo
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.SdStorage
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Usb
import androidx.compose.material.icons.rounded.WifiTethering
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.NavigationDrawerItemDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.creeperof.blink.data.ExternalStorageVolume
import com.creeperof.blink.data.FolderBookmark
import com.creeperof.blink.data.RemoteBookmark
import com.creeperof.blink.protocol.LanPeer
import com.creeperof.blink.protocol.RemoteProtocol

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun BlinkDrawerContent(
    activePaneLabel: String,
    activeMode: PaneMode,
    bookmarks: List<FolderBookmark>,
    externalVolumes: List<ExternalStorageVolume> = emptyList(),
    remoteBookmarks: List<RemoteBookmark> = emptyList(),
    savedPeers: List<LanPeer>,
    clipboardSyncRunning: Boolean,
    clipboardPeerCount: Int,
    clipboardPort: Int,
    phoneShareRunning: Boolean,
    phoneSharePort: Int = 52440,
    onGoHome: () -> Unit,
    onOpenSystemRoot: () -> Unit,
    onOpenInternalStorage: () -> Unit,
    onOpenBookmark: (String) -> Unit,
    onRemoveBookmark: (String) -> Unit,
    onOpenRemoteBookmark: (RemoteBookmark) -> Unit = {},
    onRemoveRemoteBookmark: (RemoteBookmark) -> Unit = {},
    onOpenRemotePeer: (LanPeer) -> Unit,
    onLongPressSavedPeer: (LanPeer) -> Unit,
    onOpenRemoteHub: () -> Unit,
    onOpenClipboardSync: () -> Unit,
    onOpenPhoneShare: () -> Unit,
    onOpenSettings: () -> Unit
) {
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

            // 本地（分类）
            Text(
                text = "本地",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 6.dp)
            )
            NavigationDrawerItem(
                label = { Text("系统根目录") },
                selected = (activeMode as? PaneMode.LocalDir)?.path == "/",
                onClick = onOpenSystemRoot,
                icon = { Icon(Icons.Rounded.Memory, contentDescription = null) },
                modifier = Modifier.padding(NavigationDrawerItemDefaults.ItemPadding)
            )
            NavigationDrawerItem(
                label = { Text("内部存储") },
                selected = (activeMode as? PaneMode.LocalDir)?.path == "/storage/emulated/0",
                onClick = onOpenInternalStorage,
                icon = { Icon(Icons.Rounded.PhoneAndroid, contentDescription = null) },
                modifier = Modifier.padding(NavigationDrawerItemDefaults.ItemPadding)
            )
            externalVolumes.forEach { vol ->
                NavigationDrawerItem(
                    label = { Text(vol.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    selected = (activeMode as? PaneMode.LocalDir)?.path == vol.path,
                    onClick = { onOpenBookmark(vol.path) },
                    icon = { Icon(if (vol.isUsb) Icons.Rounded.Usb else Icons.Rounded.SdStorage, contentDescription = null) },
                    modifier = Modifier.padding(NavigationDrawerItemDefaults.ItemPadding)
                )
            }
            bookmarks.forEach { bm ->
                val selected = (activeMode as? PaneMode.LocalDir)?.path == bm.path
                Surface(
                    color = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
                    shape = RoundedCornerShape(24.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 2.dp)
                        .clip(RoundedCornerShape(24.dp))
                        .combinedClickable(
                            onClick = { onOpenBookmark(bm.path) },
                            onLongClick = { onRemoveBookmark(bm.path) }
                        )
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 9.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Bookmark,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp)
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(bm.name, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(bm.path, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
            remoteBookmarks.forEach { rbm ->
                val selected = (activeMode as? PaneMode.RemoteDir)?.let {
                    it.peer.id == rbm.peerId && it.remotePath.trimEnd('/').ifEmpty { "/" } == rbm.remotePath.trimEnd('/').ifEmpty { "/" }
                } == true
                Surface(
                    color = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
                    shape = RoundedCornerShape(24.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 2.dp)
                        .clip(RoundedCornerShape(24.dp))
                        .combinedClickable(
                            onClick = { onOpenRemoteBookmark(rbm) },
                            onLongClick = { onRemoveRemoteBookmark(rbm) }
                        )
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 9.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Bookmark,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.tertiary,
                            modifier = Modifier.size(20.dp)
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(rbm.name, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text("${rbm.protocol.label} · ${rbm.remotePath}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }

            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp, horizontal = 16.dp))

            // 远端存储（仅显示已添加的远端存储；支持长按排序）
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
                    val selected = (activeMode as? PaneMode.RemoteDir)?.peer?.id == peer.id
                    val bg = if (selected) {
                        MaterialTheme.colorScheme.secondaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerLow
                    }
                    Surface(
                        color = bg,
                        shape = RoundedCornerShape(24.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 2.dp)
                            .clip(RoundedCornerShape(24.dp))
                            .combinedClickable(
                                onClick = { onOpenRemotePeer(peer) },
                                onLongClick = { onLongPressSavedPeer(peer) }
                            )
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
                        ) {
                            Icon(
                                imageVector = if (peer.protocol == RemoteProtocol.SFTP) Icons.Rounded.Dns else Icons.Rounded.Computer,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(22.dp)
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = peer.deviceName,
                                    style = MaterialTheme.typography.labelLarge,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = "${peer.protocol.label} · ${peer.ip}:${peer.port}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1
                                )
                            }
                        }
                    }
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
