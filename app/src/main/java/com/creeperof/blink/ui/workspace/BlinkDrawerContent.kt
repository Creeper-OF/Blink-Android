package com.creeperof.blink.ui.workspace

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.NavigationDrawerItemDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.creeperof.blink.protocol.LanPeer

@Composable
fun BlinkDrawerContent(
    activePaneLabel: String,
    activeMode: PaneMode,
    peers: List<LanPeer>,
    isScanning: Boolean,
    onGoHome: () -> Unit,
    onOpenSystemRoot: () -> Unit,
    onOpenInternalStorage: () -> Unit,
    onOpenRemotePeer: (LanPeer) -> Unit,
    onOpenRemoteHub: () -> Unit,
    onScanPeers: () -> Unit,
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
                selected = (activeMode as? PaneMode.LocalDir)?.path?.startsWith("/storage/emulated/0") == true,
                onClick = onOpenInternalStorage,
                icon = { Icon(Icons.Rounded.PhoneAndroid, contentDescription = null) },
                modifier = Modifier.padding(NavigationDrawerItemDefaults.ItemPadding)
            )

            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp, horizontal = 16.dp))

            // 远端存储（分类）
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 24.dp, end = 12.dp, top = 2.dp, bottom = 4.dp)
            ) {
                Text(
                    text = "远端存储",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                IconButton(
                    onClick = onScanPeers,
                    enabled = !isScanning,
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(
                        Icons.Rounded.Refresh,
                        contentDescription = "扫描局域网 Blink",
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            if (peers.isEmpty()) {
                Text(
                    text = if (isScanning) "正在扫描局域网电脑..." else "暂无已发现或已添加的远端设备",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 6.dp)
                )
            } else {
                peers.forEach { peer ->
                    val selected = (activeMode as? PaneMode.RemoteDir)?.peer?.id == peer.id
                    NavigationDrawerItem(
                        label = {
                            Column {
                                Text(peer.deviceName, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    text = "${peer.ip}:${peer.port}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        },
                        selected = selected,
                        onClick = { onOpenRemotePeer(peer) },
                        icon = { Icon(Icons.Rounded.Computer, contentDescription = null) },
                        modifier = Modifier.padding(NavigationDrawerItemDefaults.ItemPadding)
                    )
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
