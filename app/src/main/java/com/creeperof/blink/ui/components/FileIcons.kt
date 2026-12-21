package com.creeperof.blink.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.rounded.Album
import androidx.compose.material.icons.rounded.Android
import androidx.compose.material.icons.rounded.AudioFile
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.DownloadDone
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderZip
import androidx.compose.material.icons.rounded.FontDownload
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.PictureAsPdf
import androidx.compose.material.icons.rounded.PlayCircleFilled
import androidx.compose.material.icons.rounded.Slideshow
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.Subtitles
import androidx.compose.material.icons.rounded.TableChart
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.VideoFile
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.creeperof.blink.data.LocalFileItem
import com.creeperof.blink.data.RemoteThumbRequest
import com.creeperof.blink.protocol.WebDavEntry
import com.creeperof.blink.ui.theme.ApkTeal
import com.creeperof.blink.ui.theme.ArchiveOrange
import com.creeperof.blink.ui.theme.AudioViolet
import com.creeperof.blink.ui.theme.DocBlue
import com.creeperof.blink.ui.theme.FolderAmber
import com.creeperof.blink.ui.theme.ImageEmerald
import com.creeperof.blink.ui.theme.VideoRose

private val CODE_EXTS = setOf(
    "kt", "kts", "java", "py", "js", "mjs", "cjs", "ts", "tsx", "jsx",
    "c", "cc", "cpp", "cxx", "h", "hpp", "rs", "go", "rb", "php", "swift",
    "cs", "lua", "sh", "bash", "zsh", "bat", "cmd", "ps1", "json", "xml",
    "yaml", "yml", "toml", "ini", "cfg", "conf", "properties", "gradle",
    "html", "htm", "css", "scss", "sql", "vue"
)
private val EXEC_EXTS = setOf("exe", "msi", "deb", "rpm", "appimage", "pkg", "bin", "run")
private val DISK_IMAGE_EXTS = setOf("iso", "img", "dmg", "vhd", "vhdx", "vmdk", "qcow2")
private val SHEET_EXTS = setOf("xls", "xlsx", "csv", "tsv", "ods", "et")
private val SLIDE_EXTS = setOf("ppt", "pptx", "odp", "dps", "key")
private val SUBTITLE_EXTS = setOf("srt", "ass", "ssa", "vtt", "sub", "lrc")
private val FONT_EXTS = setOf("ttf", "otf", "ttc", "woff", "woff2")
private val DB_EXTS = setOf("db", "sqlite", "sqlite3", "mdb", "accdb")

fun iconForFile(isDirectory: Boolean, extension: String): Pair<ImageVector, Color> {
    if (isDirectory) return Icons.Rounded.Folder to FolderAmber
    return when (extension.lowercase()) {
        in LocalFileItem.IMAGE_EXTS -> Icons.Rounded.Image to ImageEmerald
        in LocalFileItem.VIDEO_EXTS -> Icons.Rounded.VideoFile to VideoRose
        in LocalFileItem.AUDIO_EXTS -> Icons.Rounded.AudioFile to AudioViolet
        "pdf" -> Icons.Rounded.PictureAsPdf to Color(0xFFEF4444)
        in SHEET_EXTS -> Icons.Rounded.TableChart to Color(0xFF10B981)
        in SLIDE_EXTS -> Icons.Rounded.Slideshow to Color(0xFFF97316)
        in LocalFileItem.DOC_EXTS -> Icons.Rounded.Description to DocBlue
        in LocalFileItem.ARCHIVE_EXTS -> Icons.Rounded.FolderZip to ArchiveOrange
        "apk", "apks", "xapk" -> Icons.Rounded.Android to ApkTeal
        in EXEC_EXTS -> Icons.Rounded.Terminal to Color(0xFF6366F1)
        in DISK_IMAGE_EXTS -> Icons.Rounded.Album to Color(0xFF8B5CF6)
        in SUBTITLE_EXTS -> Icons.Rounded.Subtitles to Color(0xFF14B8A6)
        in FONT_EXTS -> Icons.Rounded.FontDownload to Color(0xFFEC4899)
        in DB_EXTS -> Icons.Rounded.Storage to Color(0xFFF59E0B)
        in CODE_EXTS -> Icons.Rounded.Code to Color(0xFF0EA5E9)
        else -> Icons.AutoMirrored.Rounded.InsertDriveFile to Color(0xFF64748B)
    }
}

@Composable
fun SavedLocallyBadge(
    size: Dp = 16.dp,
    modifier: Modifier = Modifier
) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.surface)
            .padding(1.5.dp)
            .clip(CircleShape)
            .background(Color(0xFF16A34A))
    ) {
        Icon(
            imageVector = Icons.Rounded.DownloadDone,
            contentDescription = "已保存到本地",
            tint = Color.White,
            modifier = Modifier.size(size * 0.64f)
        )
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
        var apkLoaded by remember(cacheKey) { mutableStateOf(false) }
        val request = remember(cacheKey) {
            ImageRequest.Builder(context)
                .data(item.file)
                .memoryCacheKey(cacheKey)
                .size(160)
                .crossfade(100)
                .build()
        }
        Box(
            modifier = modifier
                .size(size)
                .clip(shape)
                .background(if (apkLoaded) Color.Transparent else ApkTeal.copy(alpha = 0.14f)),
            contentAlignment = Alignment.Center
        ) {
            if (!apkLoaded) {
                Icon(
                    imageVector = Icons.Rounded.Android,
                    contentDescription = null,
                    tint = ApkTeal,
                    modifier = Modifier.size(size * 0.56f)
                )
            }
            AsyncImage(
                model = request,
                contentDescription = item.name,
                contentScale = ContentScale.Fit,
                onSuccess = { apkLoaded = true },
                modifier = Modifier.fillMaxSize()
            )
        }
        return
    }
    val isLocalAudioCover = !item.isDirectory && (item.extension == "mp3" || item.extension == "flac")
    if (item.isImage || item.isVideo || isLocalAudioCover) {
        val context = LocalContext.current
        val cacheKey = "${item.path}_${item.lastModified}_256"
        var thumbLoaded by remember(cacheKey) { mutableStateOf(false) }
        val (fallbackIcon, fallbackTint) = iconForFile(false, item.extension)
        val modelData: Any = if (isLocalAudioCover) item.file else item.thumbnailModel
        val request = remember(cacheKey) {
            ImageRequest.Builder(context)
                .data(modelData)
                .memoryCacheKey(cacheKey)
                .diskCacheKey(cacheKey)
                .size(256)
                .allowRgb565(item.extension != "png" && item.extension != "webp")
                .crossfade(100)
                .build()
        }
        Box(
            modifier = modifier
                .size(size)
                .clip(shape)
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center
        ) {
            if (!thumbLoaded) {
                Icon(
                    imageVector = fallbackIcon,
                    contentDescription = null,
                    tint = fallbackTint,
                    modifier = Modifier.size(size * 0.52f)
                )
            }
            AsyncImage(
                model = request,
                contentDescription = item.name,
                contentScale = ContentScale.Crop,
                onSuccess = { thumbLoaded = true },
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

/**
 * Unified remote entry thumbnail / icon box used across List and Grid:
 * - Hides the background fallback vector icon once the thumbnail loads (so transparent PNGs/WebPs
 *   and saved APK adaptive icons never show a ghost vector icon underneath!).
 * - Overlays a centered play indicator on remote videos.
 */
@Composable
fun RemoteEntryThumbnail(
    entry: WebDavEntry,
    thumbInfo: RemoteThumbRequest?,
    size: Dp = 40.dp,
    targetPx: Int = 192,
    shape: Shape = RoundedCornerShape(10.dp),
    modifier: Modifier = Modifier
) {
    val (icon, tint) = iconForFile(entry.isDirectory, entry.extension)
    val isApk = !entry.isDirectory && entry.extension == "apk"
    val isAudioCover = !entry.isDirectory && (entry.extension == "mp3" || entry.extension == "flac")
    val canThumb = thumbInfo != null && (entry.isImage || entry.isVideo || isAudioCover || isApk)

    if (!canThumb) {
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
        return
    }

    val ctx = LocalContext.current
    val reqInfo = thumbInfo!!
    val cacheKey = "${reqInfo.cacheKey}_$targetPx"
    var thumbLoaded by remember(cacheKey) { mutableStateOf(false) }
    val preserveAlpha = isApk || entry.extension == "png" || entry.extension == "webp"
    val req = remember(cacheKey) {
        ImageRequest.Builder(ctx)
            .data(reqInfo)
            .memoryCacheKey(cacheKey)
            .size(targetPx)
            .allowRgb565(!preserveAlpha)
            .crossfade(100)
            .build()
    }

    val bgColor = when {
        thumbLoaded && isApk -> Color.Transparent
        thumbLoaded -> MaterialTheme.colorScheme.surfaceVariant
        else -> tint.copy(alpha = 0.14f)
    }

    Box(
        modifier = modifier
            .size(size)
            .clip(shape)
            .background(bgColor),
        contentAlignment = Alignment.Center
    ) {
        if (!thumbLoaded) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(size * 0.56f)
            )
        }
        AsyncImage(
            model = req,
            contentDescription = entry.name,
            contentScale = if (isApk) ContentScale.Fit else ContentScale.Crop,
            onSuccess = { thumbLoaded = true },
            modifier = Modifier.fillMaxSize()
        )
        if (entry.isVideo && thumbLoaded) {
            Icon(
                imageVector = Icons.Rounded.PlayCircleFilled,
                contentDescription = null,
                tint = Color.White.copy(alpha = 0.88f),
                modifier = Modifier.size(size * 0.42f)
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
