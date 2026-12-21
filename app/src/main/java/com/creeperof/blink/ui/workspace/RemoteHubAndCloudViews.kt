package com.creeperof.blink.ui.workspace

import android.graphics.BitmapFactory
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.items
import androidx.compose.foundation.lazy.staggeredgrid.rememberLazyStaggeredGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.BookmarkAdd
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.CloudQueue
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.DoneAll
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.MyLocation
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
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import com.creeperof.blink.data.ThumbnailScrollCoordinator
import kotlin.math.abs
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.creeperof.blink.data.CategoryFolderGroup
import com.creeperof.blink.data.ExternalStorageVolume
import com.creeperof.blink.data.FileCategory
import com.creeperof.blink.data.FileGroupMode
import com.creeperof.blink.data.FileItemGroup
import com.creeperof.blink.data.FileListGrouper
import com.creeperof.blink.data.FolderChildCountCache
import com.creeperof.blink.data.FolderTreeSizeCache
import com.creeperof.blink.data.LocalFileItem
import com.creeperof.blink.data.RemoteThumbRequest
import com.creeperof.blink.data.StorageSpaceInfo
import com.creeperof.blink.data.ViewLayoutMode
import com.creeperof.blink.data.WaterfallOrientation
import com.creeperof.blink.data.ZipVirtualEntry
import com.creeperof.blink.data.formatFileSize
import com.creeperof.blink.protocol.LanPeer
import com.creeperof.blink.protocol.RemoteProtocol
import com.creeperof.blink.protocol.WebDavEntry
import com.creeperof.blink.ui.components.LocalFileThumbnail
import com.creeperof.blink.ui.components.RemoteEntryThumbnail
import com.creeperof.blink.ui.components.RemoteFileIcon
import com.creeperof.blink.ui.components.SavedLocallyBadge
import com.creeperof.blink.ui.components.dragRangeSelect
import com.creeperof.blink.ui.components.iconForFile
import com.creeperof.blink.ui.theme.FolderAmber
import com.creeperof.blink.ui.theme.blinkGlassBorder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap


@Composable
internal fun CloudPresetsPaneContent(
    compact: Boolean,
    onSelectPreset: (LanPeer) -> Unit,
    onCustomManual: () -> Unit
) {
    LazyColumn(
        contentPadding = PaddingValues(if (compact) 10.dp else 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier.fillMaxSize()
    ) {
        item {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(
                    imageVector = Icons.Rounded.CloudQueue,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(if (compact) 26.dp else 34.dp)
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "主流网盘与家庭 NAS 一键接入",
                        style = if (compact) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.titleMedium
                    )
                    Text(
                        text = "点击模板即可自动预填协议、端口、路径与自签证书设置，保存后将常驻远端存储列表。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
        items(BUILTIN_CLOUD_PRESETS, key = { it.id }, contentType = { "cloud_preset" }) { preset ->
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surface,
                border = blinkGlassBorder(),
                tonalElevation = 1.dp,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .clickable { onSelectPreset(preset.seedPeer) }
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.padding(if (compact) 10.dp else 14.dp)
                ) {
                    Icon(
                        imageVector = if (preset.seedPeer.protocol == RemoteProtocol.WEBDAV) Icons.Rounded.CloudQueue else Icons.Rounded.Dns,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(if (compact) 24.dp else 30.dp)
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = preset.title,
                            style = if (compact) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.titleSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = preset.subtitle,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
        item {
            OutlinedButton(
                onClick = onCustomManual,
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.size(6.dp))
                Text("自定义添加任意 WebDAV / SFTP / SMB / NFS")
            }
        }
    }
}


@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun RemoteHubPaneContent(
    compact: Boolean,
    savedPeers: List<LanPeer>,
    unsavedDiscoveredPeers: List<LanPeer>,
    isScanning: Boolean,
    onScan: () -> Unit,
    onAddManual: () -> Unit,
    onOpenPeer: (LanPeer) -> Unit,
    onLongPressSavedPeer: (LanPeer) -> Unit,
    onSaveDiscoveredPeer: (LanPeer) -> Unit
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
                Button(onClick = onAddManual, modifier = Modifier.weight(1f)) {
                    Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.size(4.dp))
                    Text(if (compact) "添加" else "添加 WebDAV / SFTP / SMB / NFS", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Button(onClick = onScan, enabled = !isScanning) {
                    if (isScanning) {
                        CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(16.dp))
                    } else {
                        Icon(Icons.Rounded.Radar, contentDescription = null, modifier = Modifier.size(18.dp))
                        if (!compact) {
                            Spacer(Modifier.size(4.dp))
                            Text("扫描局域网")
                        }
                    }
                }
            }
        }

        item {
            Text(
                text = if (savedPeers.isEmpty()) "已添加的远端存储" else "已添加的远端存储（长按可编辑或排序）",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (savedPeers.isEmpty()) {
            item {
                Card(
                    shape = RoundedCornerShape(14.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "暂无已添加的远端存储。手动添加的 SMB / NFS / SFTP / WebDAV 或从下方添加的局域网主机都会显示在这里与左侧菜单中。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(14.dp)
                    )
                }
            }
        } else {
            items(savedPeers, key = { "saved_${it.id}" }, contentType = { "saved_peer" }) { peer ->
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = blinkGlassBorder(),
                    tonalElevation = 1.dp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .combinedClickable(
                            onClick = { onOpenPeer(peer) },
                            onLongClick = { onLongPressSavedPeer(peer) }
                        )
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.padding(if (compact) 10.dp else 14.dp)
                    ) {
                        Icon(
                            imageVector = if (peer.protocol == RemoteProtocol.WEBDAV) Icons.Rounded.Computer else Icons.Rounded.Dns,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(if (compact) 26.dp else 32.dp)
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = peer.deviceName,
                                style = if (compact) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.titleSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = "${peer.protocol.label} · ${peer.ip}:${peer.port}" +
                                    if (peer.isManual) " · 手动" else " · 局域网",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1
                            )
                        }
                    }
                }
            }
        }

        item {
            Spacer(Modifier.height(4.dp))
            Text(
                text = "局域网扫描到的 Blink 设备",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (unsavedDiscoveredPeers.isEmpty() && !isScanning) {
            item {
                Text(
                    text = "暂未发现新的局域网 Blink 主机，点击上方「扫描」可重新探测。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            items(unsavedDiscoveredPeers, key = { "lan_${it.id}" }, contentType = { "lan_peer" }) { peer ->
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .clickable { onOpenPeer(peer) }
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.padding(if (compact) 10.dp else 12.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Computer,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.secondary,
                            modifier = Modifier.size(if (compact) 24.dp else 30.dp)
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = peer.deviceName,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = "${peer.protocol.label} · ${peer.ip}:${peer.port} · ${peer.shareCount} 个共享",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1
                            )
                        }
                        if (compact) {
                            IconButton(onClick = { onSaveDiscoveredPeer(peer) }, modifier = Modifier.size(32.dp)) {
                                Icon(Icons.Rounded.BookmarkAdd, contentDescription = "添加到远端存储")
                            }
                        } else {
                            TextButton(onClick = { onSaveDiscoveredPeer(peer) }) {
                                Icon(Icons.Rounded.BookmarkAdd, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.size(4.dp))
                                Text("添加")
                            }
                        }
                    }
                }
            }
        }
    }
}


@Composable
internal fun PaneErrorState(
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
