package com.creeperof.blink.ui.workspace

import androidx.compose.foundation.background
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Android
import androidx.compose.material.icons.rounded.AudioFile
import androidx.compose.material.icons.rounded.CloudQueue
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Lan
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.SdStorage
import androidx.compose.material.icons.rounded.Usb
import androidx.compose.material.icons.rounded.VideoFile
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.creeperof.blink.data.ExternalStorageVolume
import com.creeperof.blink.data.FileCategory
import com.creeperof.blink.data.StorageSpaceInfo
import com.creeperof.blink.data.formatFileSize
import com.creeperof.blink.ui.theme.ApkTeal
import com.creeperof.blink.ui.theme.AudioViolet
import com.creeperof.blink.ui.theme.BlinkIndigo400
import com.creeperof.blink.ui.theme.BlinkSky500
import com.creeperof.blink.ui.theme.DocBlue
import com.creeperof.blink.ui.theme.FolderAmber
import com.creeperof.blink.ui.theme.ImageEmerald
import com.creeperof.blink.ui.theme.VideoRose
import com.creeperof.blink.ui.theme.blinkGlassBorder

private data class HomeTileItem(
    val id: String,
    val title: String,
    val subtitle: String? = null,
    val icon: ImageVector,
    val tint: Color,
    val progress: Float? = null,
    val onClick: () -> Unit
)

@Composable
fun HomeGridView(
    compact: Boolean,
    showSystemStorage: Boolean,
    storageSpace: StorageSpaceInfo,
    externalVolumes: List<ExternalStorageVolume> = emptyList(),
    onOpenExternalVolume: (String) -> Unit = {},
    remotePeerCount: Int,
    tileOrder: List<String> = emptyList(),
    onLongPressTile: (String) -> Unit = {},
    onOpenMainStorage: () -> Unit,
    onOpenSystemRoot: () -> Unit,
    onOpenDownload: () -> Unit,
    onOpenCategory: (FileCategory) -> Unit,
    onOpenCloud: () -> Unit,
    onOpenRemote: () -> Unit,
    modifier: Modifier = Modifier
) {
    val spaceLabel = if (storageSpace.totalBytes > 0L) {
        "${formatFileSize(storageSpace.usedBytes)} / ${formatFileSize(storageSpace.totalBytes)}"
    } else {
        "内部存储"
    }

    val rawTiles = buildList {
        add(
            HomeTileItem(
                id = "main_storage",
                title = "主存",
                subtitle = spaceLabel,
                icon = Icons.Rounded.PhoneAndroid,
                tint = BlinkSky500,
                progress = if (storageSpace.totalBytes > 0L) storageSpace.usedRatio else null,
                onClick = onOpenMainStorage
            )
        )
        if (showSystemStorage) {
            add(
                HomeTileItem(
                    id = "system_root",
                    title = "系统",
                    subtitle = "根目录 /",
                    icon = Icons.Rounded.Memory,
                    tint = Color(0xFF64748B),
                    onClick = onOpenSystemRoot
                )
            )
        }
        externalVolumes.forEach { vol ->
            val volSub = if (vol.spaceInfo.totalBytes > 0L) {
                "${formatFileSize(vol.spaceInfo.usedBytes)} / ${formatFileSize(vol.spaceInfo.totalBytes)}"
            } else {
                vol.path
            }
            add(
                HomeTileItem(
                    id = vol.id,
                    title = vol.label,
                    subtitle = volSub,
                    icon = if (vol.isUsb) Icons.Rounded.Usb else Icons.Rounded.SdStorage,
                    tint = if (vol.isUsb) Color(0xFF8B5CF6) else Color(0xFF10B981),
                    progress = if (vol.spaceInfo.totalBytes > 0L) vol.spaceInfo.usedRatio else null,
                    onClick = { onOpenExternalVolume(vol.path) }
                )
            )
        }
        add(
            HomeTileItem(
                id = "download",
                title = "下载",
                icon = Icons.Rounded.Download,
                tint = Color(0xFF0EA5E9),
                onClick = onOpenDownload
            )
        )
        add(
            HomeTileItem(
                id = "image",
                title = "图像",
                icon = Icons.Rounded.Image,
                tint = ImageEmerald,
                onClick = { onOpenCategory(FileCategory.IMAGE) }
            )
        )
        add(
            HomeTileItem(
                id = "audio",
                title = "音频",
                icon = Icons.Rounded.AudioFile,
                tint = AudioViolet,
                onClick = { onOpenCategory(FileCategory.AUDIO) }
            )
        )
        add(
            HomeTileItem(
                id = "video",
                title = "视频",
                icon = Icons.Rounded.VideoFile,
                tint = VideoRose,
                onClick = { onOpenCategory(FileCategory.VIDEO) }
            )
        )
        add(
            HomeTileItem(
                id = "document",
                title = "文档",
                icon = Icons.Rounded.Description,
                tint = DocBlue,
                onClick = { onOpenCategory(FileCategory.DOCUMENT) }
            )
        )
        add(
            HomeTileItem(
                id = "apk",
                title = "应用",
                icon = Icons.Rounded.Android,
                tint = ApkTeal,
                onClick = { onOpenCategory(FileCategory.APK) }
            )
        )
        add(
            HomeTileItem(
                id = "recent",
                title = "最近文件",
                icon = Icons.Rounded.History,
                tint = FolderAmber,
                onClick = { onOpenCategory(FileCategory.RECENT) }
            )
        )
        add(
            HomeTileItem(
                id = "cloud",
                title = "云服务",
                subtitle = "即将支持",
                icon = Icons.Rounded.CloudQueue,
                tint = BlinkIndigo400,
                onClick = onOpenCloud
            )
        )
        add(
            HomeTileItem(
                id = "remote",
                title = "远端存储",
                subtitle = if (remotePeerCount > 0) "$remotePeerCount 台设备" else "Blink / WebDAV",
                icon = Icons.Rounded.Lan,
                tint = Color(0xFF0284C7),
                onClick = onOpenRemote
            )
        )
    }

    val tiles = if (tileOrder.isEmpty()) {
        rawTiles
    } else {
        val rank = tileOrder.withIndex().associate { it.value to it.index }
        rawTiles.sortedBy { rank[it.id] ?: Int.MAX_VALUE }
    }

    val columns = if (compact) 2 else 3
    val spacing = if (compact) 8.dp else 12.dp

    LazyVerticalGrid(
        columns = GridCells.Fixed(columns),
        contentPadding = PaddingValues(if (compact) 8.dp else 16.dp),
        verticalArrangement = Arrangement.spacedBy(spacing),
        horizontalArrangement = Arrangement.spacedBy(spacing),
        modifier = modifier.fillMaxSize()
    ) {
        items(tiles, key = { it.id }) { tile ->
            HomeTileCard(tile = tile, compact = compact, onLongClick = { onLongPressTile(tile.id) })
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun HomeTileCard(tile: HomeTileItem, compact: Boolean, onLongClick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(if (compact) 14.dp else 18.dp),
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f),
        border = blinkGlassBorder(),
        tonalElevation = 1.dp,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(if (compact) 14.dp else 18.dp))
            .combinedClickable(onClick = tile.onClick, onLongClick = onLongClick)
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(
                horizontal = if (compact) 6.dp else 10.dp,
                vertical = if (compact) 12.dp else 18.dp
            )
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(if (compact) 40.dp else 50.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(tile.tint.copy(alpha = 0.14f))
            ) {
                Icon(
                    imageVector = tile.icon,
                    contentDescription = tile.title,
                    tint = tile.tint,
                    modifier = Modifier.size(if (compact) 22.dp else 28.dp)
                )
            }
            Spacer(Modifier.height(if (compact) 6.dp else 10.dp))
            Text(
                text = tile.title,
                style = if (compact) MaterialTheme.typography.labelLarge else MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center
            )
            if (tile.subtitle != null) {
                Spacer(Modifier.height(2.dp))
                Text(
                    text = tile.subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center
                )
            }
            if (tile.progress != null) {
                Spacer(Modifier.height(6.dp))
                LinearProgressIndicator(
                    progress = { tile.progress },
                    modifier = Modifier
                        .fillMaxWidth(0.8f)
                        .height(3.dp)
                        .clip(RoundedCornerShape(2.dp))
                )
            }
        }
    }
}
