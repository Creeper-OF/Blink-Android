package com.creeperof.blink.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.rounded.Android
import androidx.compose.material.icons.rounded.AudioFile
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderZip
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.PlayCircleFilled
import androidx.compose.material.icons.rounded.VideoFile
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.creeperof.blink.data.LocalFileItem
import com.creeperof.blink.ui.theme.ApkTeal
import com.creeperof.blink.ui.theme.ArchiveOrange
import com.creeperof.blink.ui.theme.AudioViolet
import com.creeperof.blink.ui.theme.DocBlue
import com.creeperof.blink.ui.theme.FolderAmber
import com.creeperof.blink.ui.theme.ImageEmerald
import com.creeperof.blink.ui.theme.VideoRose

fun iconForFile(isDirectory: Boolean, extension: String): Pair<ImageVector, Color> {
    if (isDirectory) return Icons.Rounded.Folder to FolderAmber
    return when (extension.lowercase()) {
        in LocalFileItem.IMAGE_EXTS -> Icons.Rounded.Image to ImageEmerald
        in LocalFileItem.VIDEO_EXTS -> Icons.Rounded.VideoFile to VideoRose
        in LocalFileItem.AUDIO_EXTS -> Icons.Rounded.AudioFile to AudioViolet
        in LocalFileItem.DOC_EXTS -> Icons.Rounded.Description to DocBlue
        in LocalFileItem.ARCHIVE_EXTS -> Icons.Rounded.FolderZip to ArchiveOrange
        "apk" -> Icons.Rounded.Android to ApkTeal
        else -> Icons.AutoMirrored.Rounded.InsertDriveFile to Color(0xFF64748B)
    }
}

@Composable
fun LocalFileThumbnail(
    item: LocalFileItem,
    size: Dp = 40.dp,
    modifier: Modifier = Modifier
) {
    val shape = RoundedCornerShape(10.dp)
    if (item.isApk) {
        val context = LocalContext.current
        val cacheKey = "apk_${item.path}_${item.lastModified}"
        val request = remember(cacheKey) {
            ImageRequest.Builder(context)
                .data(item.file)
                .memoryCacheKey(cacheKey)
                .size(160)
                .crossfade(120)
                .build()
        }
        Box(
            modifier = modifier
                .size(size)
                .clip(shape)
                .background(ApkTeal.copy(alpha = 0.14f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Rounded.Android,
                contentDescription = null,
                tint = ApkTeal,
                modifier = Modifier.size(size * 0.56f)
            )
            AsyncImage(
                model = request,
                contentDescription = item.name,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize()
            )
        }
        return
    }
    if (item.isImage || item.isVideo) {
        val context = LocalContext.current
        val cacheKey = "${item.path}_${item.lastModified}_256"
        val request = remember(cacheKey) {
            ImageRequest.Builder(context)
                .data(item.thumbnailModel)
                .memoryCacheKey(cacheKey)
                .diskCacheKey(cacheKey)
                .size(256)
                .allowRgb565(true)
                .crossfade(120)
                .build()
        }
        Box(
            modifier = modifier
                .size(size)
                .clip(shape)
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center
        ) {
            AsyncImage(
                model = request,
                contentDescription = item.name,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
            if (item.isVideo) {
                Icon(
                    imageVector = Icons.Rounded.PlayCircleFilled,
                    contentDescription = null,
                    tint = Color.White.copy(alpha = 0.88f),
                    modifier = Modifier.size(size * 0.42f)
                )
            }
        }
    } else {
        val (icon, tint) = iconForFile(item.isDirectory, item.extension)
        Box(
            modifier = modifier
                .size(size)
                .clip(shape)
                .background(tint.copy(alpha = 0.14f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(size * 0.56f)
            )
        }
    }
}

@Composable
fun RemoteFileIcon(
    isDirectory: Boolean,
    extension: String,
    size: Dp = 40.dp,
    modifier: Modifier = Modifier
) {
    val (icon, tint) = iconForFile(isDirectory, extension)
    Box(
        modifier = modifier
            .size(size)
            .clip(RoundedCornerShape(10.dp))
            .background(tint.copy(alpha = 0.14f)),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(size * 0.56f)
        )
    }
}
