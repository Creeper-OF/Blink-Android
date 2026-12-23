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
internal fun FileGroupHeaderRow(
    title: String,
    count: Int,
    collapsed: Boolean,
    allSelected: Boolean,
    compact: Boolean,
    onToggleCollapse: () -> Unit,
    onToggleSelectGroup: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.52f),
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = if (compact) 4.dp else 6.dp, bottom = 2.dp)
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onToggleCollapse)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.padding(horizontal = if (compact) 6.dp else 10.dp, vertical = if (compact) 4.dp else 6.dp)
        ) {
            Icon(
                imageVector = if (collapsed) Icons.Rounded.ChevronRight else Icons.Rounded.ExpandMore,
                contentDescription = if (collapsed) "展开分组" else "折叠分组",
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(18.dp)
            )
            Text(
                text = title,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = "($count)",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f)
            )
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = if (allSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surface,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(onClick = onToggleSelectGroup)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.DoneAll,
                        contentDescription = null,
                        tint = if (allSelected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(13.dp)
                    )
                    if (!compact) {
                        Text(
                            text = if (allSelected) "取消整组" else "全选整组",
                            fontSize = 10.sp,
                            color = if (allSelected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun LocateIconCornerBadge(modifier: Modifier = Modifier) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .offset(x = 3.dp, y = (-3).dp)
            .size(16.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.primary)
            .border(1.2.dp, MaterialTheme.colorScheme.surface, CircleShape)
    ) {
        Icon(
            imageVector = Icons.Rounded.MyLocation,
            contentDescription = "定位目标",
            tint = MaterialTheme.colorScheme.onPrimary,
            modifier = Modifier.size(10.dp)
        )
    }
}

@Composable
internal fun LocateTargetPill(modifier: Modifier = Modifier) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        modifier = modifier
            .clip(RoundedCornerShape(5.dp))
            .background(MaterialTheme.colorScheme.primary)
            .padding(horizontal = 5.dp, vertical = 1.dp)
    ) {
        Icon(
            imageVector = Icons.Rounded.MyLocation,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onPrimary,
            modifier = Modifier.size(10.dp)
        )
        Text(
            text = "定位",
            color = MaterialTheme.colorScheme.onPrimary,
            fontSize = 9.sp,
            fontWeight = FontWeight.SemiBold
        )
    }
}


@Composable
internal fun CategoryFolderRow(
    group: CategoryFolderGroup,
    compact: Boolean,
    onClick: () -> Unit
) {
    val cover = group.coverItem
    Surface(
        shape = RoundedCornerShape(if (compact) 6.dp else 12.dp),
        color = if (compact) MaterialTheme.colorScheme.background else MaterialTheme.colorScheme.surface,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = if (compact) 1.dp else 3.dp)
            .clip(RoundedCornerShape(if (compact) 6.dp else 12.dp))
            .clickable(onClick = onClick)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 12.dp),
            modifier = Modifier.padding(
                horizontal = if (compact) 6.dp else 12.dp,
                vertical = if (compact) 6.dp else 9.dp
            )
        ) {
            if (cover != null && (cover.isImage || cover.isVideo)) {
                LocalFileThumbnail(item = cover, size = if (compact) 34.dp else 44.dp)
            } else {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(if (compact) 34.dp else 44.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(FolderAmber.copy(alpha = 0.14f))
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Folder,
                        contentDescription = null,
                        tint = FolderAmber,
                        modifier = Modifier.size(if (compact) 20.dp else 26.dp)
                    )
                }
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = group.folderName,
                    fontSize = if (compact) 13.sp else 15.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "${group.count} 项 · ${group.folderPath}",
                    fontSize = if (compact) 10.sp else 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

internal object WaterfallVisualCache {
    private val ratioCache = ConcurrentHashMap<String, Float>()
    private val folderCoverCache = ConcurrentHashMap<String, String>()
    private const val NO_COVER = "__NONE__"

    fun peekRatio(path: String): Float? = ratioCache[path]

    fun resolveImageRatio(file: File): Float {
        ratioCache[file.absolutePath]?.let { return it }
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching { BitmapFactory.decodeFile(file.absolutePath, opts) }
        val ratio = if (opts.outWidth > 0 && opts.outHeight > 0) {
            (opts.outWidth.toFloat() / opts.outHeight.toFloat()).coerceIn(0.45f, 2.2f)
        } else {
            1f
        }
        ratioCache[file.absolutePath] = ratio
        return ratio
    }

    fun peekFolderCover(folderPath: String): File? {
        val v = folderCoverCache[folderPath] ?: return null
        return if (v == NO_COVER) null else File(v)
    }

    fun hasFolderCoverEntry(folderPath: String): Boolean = folderCoverCache.containsKey(folderPath)

    fun resolveFolderCover(dir: File): File? {
        folderCoverCache[dir.absolutePath]?.let { cached ->
            return if (cached == NO_COVER) null else File(cached)
        }
        val found = runCatching {
            dir.listFiles()?.firstOrNull { f ->
                !f.isDirectory && !f.name.startsWith(".") && run {
                    val ext = f.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                    ext in LocalFileItem.IMAGE_EXTS || ext in LocalFileItem.VIDEO_EXTS
                }
            }
        }.getOrNull()
        folderCoverCache[dir.absolutePath] = found?.absolutePath ?: NO_COVER
        return found
    }
}

@Composable
internal fun CategoryFolderGridCard(
    group: CategoryFolderGroup,
    onClick: () -> Unit
) {
    val cover = group.coverItem
    val shape = RoundedCornerShape(4.dp)
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(1f)
            .clip(shape)
            .background(
                if (cover != null && (cover.isImage || cover.isVideo)) {
                    MaterialTheme.colorScheme.surfaceVariant
                } else {
                    FolderAmber.copy(alpha = 0.14f)
                }
            )
            .clickable(onClick = onClick)
    ) {
        val scrimHeight = (maxHeight / 8f).coerceAtLeast(20.dp)
        if (cover != null && (cover.isImage || cover.isVideo)) {
            val ctx = LocalContext.current
            val coverKey = "${cover.path}_${cover.lastModified}_320"
            val coverReq = remember(coverKey) {
                ImageRequest.Builder(ctx)
                    .data(cover.thumbnailModel)
                    .memoryCacheKey(coverKey)
                    .diskCacheKey(coverKey)
                    .size(320)
                    .allowRgb565(true)
                    .crossfade(120)
                    .build()
            }
            AsyncImage(
                model = coverReq,
                contentDescription = group.folderName,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Icon(
                imageVector = Icons.Rounded.Folder,
                contentDescription = null,
                tint = FolderAmber,
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(44.dp)
            )
        }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .height(scrimHeight)
                .background(Color.Black.copy(alpha = 0.56f))
                .padding(horizontal = 6.dp)
        ) {
            Icon(
                imageVector = Icons.Rounded.Folder,
                contentDescription = null,
                tint = Color.White.copy(alpha = 0.9f),
                modifier = Modifier.size(12.dp)
            )
            Text(
                text = group.folderName,
                color = Color.White,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = "${group.count}",
                color = Color.White.copy(alpha = 0.8f),
                fontSize = 10.sp,
                maxLines = 1
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun LocalWaterfallCard(
    item: LocalFileItem,
    selected: Boolean,
    isLocated: Boolean = false,
    fixedHeight: Boolean = false,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
    val shape = RoundedCornerShape(4.dp)
    val locateBorderMod = if (isLocated) Modifier.border(2.dp, MaterialTheme.colorScheme.primary, shape) else Modifier
    when {
        item.isImage || item.isVideo -> {
            val initialRatio = item.aspectRatio ?: WaterfallVisualCache.peekRatio(item.path) ?: 1f
            var ratio by remember(item.path) { mutableStateOf(initialRatio) }
            LaunchedEffect(item.path) {
                if (item.aspectRatio == null && WaterfallVisualCache.peekRatio(item.path) == null && item.isImage) {
                    ratio = withContext(Dispatchers.IO) { WaterfallVisualCache.resolveImageRatio(item.file) }
                }
            }
            val ctx = LocalContext.current
            val wfKey = "${item.path}_${item.lastModified}_480"
            val wfReq = remember(wfKey) {
                ImageRequest.Builder(ctx)
                    .data(item.thumbnailModel)
                    .memoryCacheKey(wfKey)
                    .diskCacheKey(wfKey)
                    .size(480)
                    .allowRgb565(item.extension != "png" && item.extension != "webp")
                    .crossfade(120)
                    .build()
            }
            Box(
                modifier = (if (fixedHeight) Modifier.fillMaxSize() else Modifier.fillMaxWidth().aspectRatio(ratio))
                    .clip(shape)
                    .then(locateBorderMod)
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            ) {
                AsyncImage(
                    model = wfReq,
                    contentDescription = item.name,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
                if (item.isVideo) {
                    val dur = item.formattedDuration
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(4.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .background(Color.Black.copy(alpha = 0.62f))
                            .padding(horizontal = 4.dp, vertical = 2.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.PlayArrow,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(12.dp)
                        )
                        if (dur != null) {
                            Text(text = dur, color = Color.White, fontSize = 10.sp)
                        }
                    }
                }
                if (isLocated && !selected) {
                    LocateTargetPill(modifier = Modifier.align(Alignment.TopEnd).padding(4.dp))
                }
                if (selected) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.22f))
                    )
                    Icon(
                        imageVector = Icons.Rounded.CheckCircle,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(5.dp)
                            .size(20.dp)
                            .background(Color.White, RoundedCornerShape(10.dp))
                    )
                }
            }
        }

        item.isDirectory -> {
            var coverFile by remember(item.path) { mutableStateOf(WaterfallVisualCache.peekFolderCover(item.path)) }
            LaunchedEffect(item.path) {
                if (!WaterfallVisualCache.hasFolderCoverEntry(item.path)) {
                    coverFile = withContext(Dispatchers.IO) { WaterfallVisualCache.resolveFolderCover(item.file) }
                }
            }
            BoxWithConstraints(
                modifier = (if (fixedHeight) Modifier.fillMaxSize() else Modifier.fillMaxWidth().aspectRatio(1f))
                    .clip(shape)
                    .then(locateBorderMod)
                    .background(
                        if (coverFile != null) MaterialTheme.colorScheme.surfaceVariant
                        else FolderAmber.copy(alpha = 0.14f)
                    )
                    .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            ) {
                val scrimHeight = (maxHeight / 8f).coerceAtLeast(18.dp)
                val cover = coverFile
                if (cover != null) {
                    val ctx = LocalContext.current
                    val coverKey = "${cover.absolutePath}_${cover.lastModified()}_320"
                    val dirCoverReq = remember(coverKey) {
                        ImageRequest.Builder(ctx)
                            .data(cover)
                            .memoryCacheKey(coverKey)
                            .diskCacheKey(coverKey)
                            .size(320)
                            .allowRgb565(true)
                            .crossfade(120)
                            .build()
                    }
                    AsyncImage(
                        model = dirCoverReq,
                        contentDescription = item.name,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Icon(
                        imageVector = Icons.Rounded.Folder,
                        contentDescription = null,
                        tint = FolderAmber,
                        modifier = Modifier
                            .align(Alignment.Center)
                            .size(40.dp)
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(scrimHeight)
                        .background(Color.Black.copy(alpha = 0.56f))
                        .padding(horizontal = 6.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Folder,
                        contentDescription = null,
                        tint = Color.White.copy(alpha = 0.9f),
                        modifier = Modifier.size(12.dp)
                    )
                    Text(
                        text = item.name,
                        color = Color.White,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                }
                if (isLocated && !selected) {
                    LocateTargetPill(modifier = Modifier.align(Alignment.TopEnd).padding(4.dp))
                }
                if (selected) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.22f))
                    )
                    Icon(
                        imageVector = Icons.Rounded.CheckCircle,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(5.dp)
                            .size(20.dp)
                            .background(Color.White, RoundedCornerShape(10.dp))
                    )
                }
            }
        }

        else -> {
            val (icon, tint) = iconForFile(isDirectory = false, extension = item.extension)
            BoxWithConstraints(
                modifier = (if (fixedHeight) Modifier.fillMaxSize() else Modifier.fillMaxWidth().aspectRatio(1f))
                    .clip(shape)
                    .then(locateBorderMod)
                    .background(tint.copy(alpha = 0.14f))
                    .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            ) {
                val scrimHeight = (maxHeight / 8f).coerceAtLeast(18.dp)
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = tint,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .size(38.dp)
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(scrimHeight)
                        .background(Color.Black.copy(alpha = 0.56f))
                        .padding(horizontal = 6.dp)
                ) {
                    Text(
                        text = item.name,
                        color = Color.White,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                }
                if (isLocated && !selected) {
                    LocateTargetPill(modifier = Modifier.align(Alignment.TopEnd).padding(4.dp))
                }
                if (selected) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.22f))
                    )
                    Icon(
                        imageVector = Icons.Rounded.CheckCircle,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(5.dp)
                            .size(20.dp)
                            .background(Color.White, RoundedCornerShape(10.dp))
                    )
                }
            }
        }
    }
}


@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun LocalFileListRow(
    item: LocalFileItem,
    compact: Boolean,
    selected: Boolean,
    isLocated: Boolean = false,
    folderSizeBytes: Long? = null,
    sizeShareRatio: Float = 0f,
    showParentPath: Boolean = false,
    showHidden: Boolean = false,
    diffBadge: DiffBadge? = null,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onLocateInFolder: (() -> Unit)? = null,
    onRename: () -> Unit,
    onDelete: () -> Unit,
    onUnzip: (() -> Unit)?,
    onProperties: () -> Unit
) {
    var menuOpen by remember { mutableStateOf(false) }
    val dateFmt = remember(compact) { SimpleDateFormat(if (compact) "MM-dd HH:mm" else "yyyy-MM-dd HH:mm", Locale.getDefault()) }
    val initialDirCount = if (item.childCount >= 0) item.childCount else (FolderChildCountCache.peek("${item.path}|$showHidden", item.lastModified) ?: -1)
    var dirCount by remember(item.path, item.lastModified, showHidden) { mutableStateOf(initialDirCount) }
    LaunchedEffect(item.path, item.lastModified, showHidden) {
        if (item.isDirectory && dirCount < 0) {
            dirCount = withContext(Dispatchers.IO) { FolderChildCountCache.resolve(item.file, showHidden, item.lastModified) }
        }
    }

    val bg = when {
        selected -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f)
        isLocated -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.36f)
        compact -> MaterialTheme.colorScheme.background
        else -> MaterialTheme.colorScheme.surface
    }
    val shape = RoundedCornerShape(if (compact) 6.dp else 12.dp)

    Surface(
        shape = shape,
        color = bg,
        border = if (isLocated) BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary) else null,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = if (compact) 1.dp else 3.dp)
            .clip(shape)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
    ) {
        Box(modifier = Modifier.fillMaxWidth()) {
            // Soft theme-colored proportional size tint backdrop + bottom bar
            if (sizeShareRatio > 0f && !selected) {
                Box(
                    modifier = Modifier
                        .matchParentSize()
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .fillMaxWidth(sizeShareRatio)
                            .background(MaterialTheme.colorScheme.primary.copy(alpha = if (item.isDirectory) 0.07f else 0.045f))
                    )
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .height(2.5.dp)
                            .fillMaxWidth(sizeShareRatio)
                            .background(
                                if (item.isDirectory) FolderAmber.copy(alpha = 0.55f)
                                else MaterialTheme.colorScheme.primary.copy(alpha = 0.42f)
                            )
                    )
                }
            }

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
                    if (isLocated) {
                        LocateIconCornerBadge(modifier = Modifier.align(Alignment.TopEnd))
                    }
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
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = item.name,
                            fontSize = if (compact) 13.sp else 15.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        if (isLocated) LocateTargetPill()
                        if (diffBadge != null) DiffBadgePill(diffBadge)
                    }
                    val timeSuffix = if (item.lastModified > 0L) " · ${dateFmt.format(Date(item.lastModified))}" else ""
                    val meta = if (item.isDirectory) {
                        val cntLabel = if (dirCount >= 0) "$dirCount 项" else "文件夹"
                        val sizePart = if (folderSizeBytes != null) " · ${formatFileSize(folderSizeBytes)}" else ""
                        "$cntLabel$sizePart$timeSuffix"
                    } else {
                        "${formatFileSize(item.sizeBytes)}$timeSuffix"
                    }
                    val fullMeta = if (showParentPath) {
                        val parent = item.file.parentFile?.absolutePath ?: "/"
                        "$meta · $parent"
                    } else meta
                    Text(
                        text = fullMeta,
                        fontSize = if (compact) 10.sp else 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (onLocateInFolder != null) {
                    IconButton(onClick = onLocateInFolder, modifier = Modifier.size(34.dp)) {
                        Icon(
                            imageVector = Icons.Rounded.MyLocation,
                            contentDescription = "定位所在目录",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
                if (!compact) {
                    Box {
                        IconButton(onClick = { menuOpen = true }) {
                            Icon(Icons.Rounded.MoreVert, contentDescription = "更多")
                        }
                        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                            if (onLocateInFolder != null) {
                                DropdownMenuItem(text = { Text("定位所在目录") }, onClick = { menuOpen = false; onLocateInFolder() })
                            }
                            DropdownMenuItem(text = { Text("属性") }, onClick = { menuOpen = false; onProperties() })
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
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun LocalFileGridTile(
    item: LocalFileItem,
    columns: Int,
    selected: Boolean,
    isLocated: Boolean = false,
    folderSizeBytes: Long? = null,
    showHidden: Boolean = false,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
    val bg = when {
        selected -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f)
        isLocated -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.36f)
        else -> MaterialTheme.colorScheme.surface
    }
    val dense = columns >= 5
    val thumbSize = when (columns) {
        2 -> 96.dp
        3 -> 72.dp
        4 -> 56.dp
        5 -> 44.dp
        else -> 36.dp
    }
    val initialDirCount = if (item.childCount >= 0) item.childCount else (FolderChildCountCache.peek("${item.path}|$showHidden", item.lastModified) ?: -1)
    var dirCount by remember(item.path, item.lastModified, showHidden) { mutableStateOf(initialDirCount) }
    LaunchedEffect(item.path, item.lastModified, showHidden, dense) {
        if (item.isDirectory && !dense && dirCount < 0) {
            dirCount = withContext(Dispatchers.IO) { FolderChildCountCache.resolve(item.file, showHidden, item.lastModified) }
        }
    }
    val shape = RoundedCornerShape(if (dense) 10.dp else 14.dp)
    Card(
        shape = shape,
        border = if (isLocated) BorderStroke(1.6.dp, MaterialTheme.colorScheme.primary) else null,
        colors = CardDefaults.cardColors(containerColor = bg),
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier
                .fillMaxWidth()
                .padding(if (dense) 6.dp else 10.dp)
        ) {
            Box {
                LocalFileThumbnail(item = item, size = thumbSize)
                if (isLocated) {
                    LocateIconCornerBadge(modifier = Modifier.align(Alignment.TopEnd))
                }
                if (selected) {
                    Icon(
                        imageVector = Icons.Rounded.CheckCircle,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .size(16.dp)
                            .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(8.dp))
                    )
                }
            }
            Spacer(Modifier.height(if (dense) 4.dp else 6.dp))
            Text(
                text = item.name,
                fontSize = if (dense) 10.sp else 12.sp,
                textAlign = TextAlign.Center,
                maxLines = if (dense) 1 else 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth()
            )
            if (!dense) {
                val sub = if (item.isDirectory) {
                    val base = if (dirCount >= 0) "$dirCount 项" else "文件夹"
                    if (folderSizeBytes != null) "$base · ${formatFileSize(folderSizeBytes)}" else base
                } else {
                    formatFileSize(item.sizeBytes)
                }
                Text(
                    text = sub,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun RemoteEntryRow(
    entry: WebDavEntry,
    compact: Boolean,
    selected: Boolean,
    isLocated: Boolean = false,
    sizeShareRatio: Float = 0f,
    showParentPath: Boolean = false,
    isSavedLocally: Boolean = false,
    diffBadge: DiffBadge? = null,
    thumbInfo: RemoteThumbRequest?,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onLocateInFolder: (() -> Unit)? = null,
    onDownload: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
    onProperties: () -> Unit
) {
    var menuOpen by remember { mutableStateOf(false) }
    val dateFmt = remember(compact) { SimpleDateFormat(if (compact) "MM-dd HH:mm" else "yyyy-MM-dd HH:mm", Locale.getDefault()) }
    val bg = when {
        selected -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f)
        isLocated -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.36f)
        compact -> MaterialTheme.colorScheme.background
        else -> MaterialTheme.colorScheme.surface
    }
    val shape = RoundedCornerShape(if (compact) 6.dp else 12.dp)

    Surface(
        shape = shape,
        color = bg,
        border = if (isLocated) BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary) else null,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = if (compact) 1.dp else 3.dp)
            .clip(shape)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
    ) {
        Box(modifier = Modifier.fillMaxWidth()) {
            if (sizeShareRatio > 0f && !selected) {
                Box(modifier = Modifier.matchParentSize()) {
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .fillMaxWidth(sizeShareRatio)
                            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.045f))
                    )
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .height(2.5.dp)
                            .fillMaxWidth(sizeShareRatio)
                            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.4f))
                    )
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 12.dp),
                modifier = Modifier.padding(
                    horizontal = if (compact) 6.dp else 12.dp,
                    vertical = if (compact) 6.dp else 9.dp
                )
            ) {
                val iconSize = if (compact) 32.dp else 42.dp
                Box {
                    RemoteEntryThumbnail(
                        entry = entry,
                        thumbInfo = thumbInfo,
                        size = iconSize,
                        targetPx = 160
                    )
                    if (isLocated) {
                        LocateIconCornerBadge(modifier = Modifier.align(Alignment.TopEnd))
                    }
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
                    } else if (isSavedLocally) {
                        SavedLocallyBadge(modifier = Modifier.align(Alignment.BottomEnd))
                    }
                }
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = entry.name,
                            fontSize = if (compact) 13.sp else 15.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        if (isLocated) LocateTargetPill()
                        if (diffBadge != null) DiffBadgePill(diffBadge)
                    }
                    val timePart = if (entry.lastModified > 0L) " · ${dateFmt.format(Date(entry.lastModified))}" else ""
                    val meta = if (entry.isDirectory) {
                        "文件夹$timePart"
                    } else {
                        "${formatFileSize(entry.sizeBytes)}$timePart"
                    }
                    val fullMeta = if (showParentPath) {
                        val parent = entry.remotePath.trimEnd('/').substringBeforeLast('/', "").ifEmpty { "/" }
                        "$meta · $parent"
                    } else meta
                    Text(
                        text = fullMeta,
                        fontSize = if (compact) 10.sp else 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (onLocateInFolder != null) {
                    IconButton(onClick = onLocateInFolder, modifier = Modifier.size(34.dp)) {
                        Icon(
                            imageVector = Icons.Rounded.MyLocation,
                            contentDescription = "定位所在目录",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
                if (!compact) {
                    if (!entry.isDirectory && (entry.isVideo || entry.isAudio)) {
                        IconButton(onClick = onClick) {
                            Icon(Icons.Rounded.PlayArrow, contentDescription = "播放媒体", tint = MaterialTheme.colorScheme.primary)
                        }
                    }
                    Box {
                        IconButton(onClick = { menuOpen = true }) {
                            Icon(Icons.Rounded.MoreVert, contentDescription = "更多")
                        }
                        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                            if (onLocateInFolder != null) {
                                DropdownMenuItem(text = { Text("定位所在目录") }, onClick = { menuOpen = false; onLocateInFolder() })
                            }
                            DropdownMenuItem(text = { Text("属性") }, onClick = { menuOpen = false; onProperties() })
                            DropdownMenuItem(text = { Text("重命名") }, onClick = { menuOpen = false; onRename() })
                            DropdownMenuItem(
                                text = { Text(if (entry.isDirectory) "下载整个文件夹" else if (isSavedLocally) "重新下载到本地" else "保存到本地") },
                                onClick = { menuOpen = false; onDownload() }
                            )
                            DropdownMenuItem(text = { Text("删除") }, onClick = { menuOpen = false; onDelete() })
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun RemoteWaterfallCard(
    entry: WebDavEntry,
    selected: Boolean,
    isLocated: Boolean = false,
    isSavedLocally: Boolean = false,
    fixedHeight: Boolean = false,
    thumbInfo: RemoteThumbRequest?,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
    val shape = RoundedCornerShape(4.dp)
    val locateBorderMod = if (isLocated) Modifier.border(2.dp, MaterialTheme.colorScheme.primary, shape) else Modifier
    if (thumbInfo != null && (entry.isImage || entry.isVideo || entry.extension == "mp3" || entry.extension == "flac")) {
        val ctx = LocalContext.current
        val keyStr = "${thumbInfo.cacheKey}_480"
        var thumbLoaded by remember(keyStr) { mutableStateOf(false) }
        val preserveAlpha = entry.extension == "png" || entry.extension == "webp"
        val req = remember(keyStr) {
            ImageRequest.Builder(ctx)
                .data(thumbInfo)
                .memoryCacheKey(keyStr)
                .size(480)
                .allowRgb565(!preserveAlpha)
                .crossfade(70)
                .build()
        }
        val (icon, tint) = iconForFile(isDirectory = false, extension = entry.extension)
        Box(
            contentAlignment = Alignment.Center,
            modifier = (if (fixedHeight) Modifier.fillMaxSize() else Modifier.fillMaxWidth().aspectRatio(1f))
                .clip(shape)
                .then(locateBorderMod)
                .background(if (thumbLoaded) MaterialTheme.colorScheme.surfaceVariant else tint.copy(alpha = 0.14f))
                .combinedClickable(onClick = onClick, onLongClick = onLongClick)
        ) {
            if (!thumbLoaded) {
                Icon(imageVector = icon, contentDescription = null, tint = tint, modifier = Modifier.size(32.dp))
            }
            AsyncImage(
                model = req,
                contentDescription = entry.name,
                contentScale = ContentScale.Crop,
                onSuccess = { thumbLoaded = true },
                modifier = Modifier.fillMaxSize()
            )
            if (entry.isVideo) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(4.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(Color.Black.copy(alpha = 0.62f))
                        .padding(horizontal = 4.dp, vertical = 2.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.PlayArrow,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(12.dp)
                    )
                }
            }
            if (isLocated && !selected) {
                LocateTargetPill(modifier = Modifier.align(Alignment.TopEnd).padding(4.dp))
            }
            if (selected) {
                Box(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.primary.copy(alpha = 0.22f)))
                Icon(
                    imageVector = Icons.Rounded.CheckCircle,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.align(Alignment.TopEnd).padding(5.dp).size(20.dp).background(Color.White, RoundedCornerShape(10.dp))
                )
            } else if (isSavedLocally) {
                SavedLocallyBadge(
                    size = 18.dp,
                    modifier = Modifier.align(Alignment.BottomEnd).padding(4.dp)
                )
            }
        }
    } else {
        val (icon, tint) = iconForFile(isDirectory = entry.isDirectory, extension = entry.extension)
        BoxWithConstraints(
            modifier = (if (fixedHeight) Modifier.fillMaxSize() else Modifier.fillMaxWidth().aspectRatio(1f))
                .clip(shape)
                .then(locateBorderMod)
                .background(tint.copy(alpha = 0.14f))
                .combinedClickable(onClick = onClick, onLongClick = onLongClick)
        ) {
            val scrimHeight = (maxHeight / 8f).coerceAtLeast(18.dp)
            if (thumbInfo != null && entry.extension == "apk") {
                RemoteEntryThumbnail(
                    entry = entry,
                    thumbInfo = thumbInfo,
                    size = 48.dp,
                    targetPx = 192,
                    modifier = Modifier.align(Alignment.Center)
                )
            } else {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = tint,
                    modifier = Modifier.align(Alignment.Center).size(38.dp)
                )
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .height(scrimHeight)
                    .background(Color.Black.copy(alpha = 0.56f))
                    .padding(horizontal = 6.dp)
            ) {
                if (entry.isDirectory) {
                    Icon(Icons.Rounded.Folder, contentDescription = null, tint = Color.White.copy(alpha = 0.9f), modifier = Modifier.size(12.dp))
                }
                Text(
                    text = entry.name,
                    color = Color.White,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
            }
            if (isLocated && !selected) {
                LocateTargetPill(modifier = Modifier.align(Alignment.TopEnd).padding(4.dp))
            }
            if (selected) {
                Box(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.primary.copy(alpha = 0.22f)))
                Icon(
                    imageVector = Icons.Rounded.CheckCircle,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.align(Alignment.TopEnd).padding(5.dp).size(20.dp).background(Color.White, RoundedCornerShape(10.dp))
                )
            } else if (isSavedLocally && !isLocated) {
                SavedLocallyBadge(
                    size = 18.dp,
                    modifier = Modifier.align(Alignment.TopEnd).padding(5.dp)
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun RemoteFileGridTile(
    entry: WebDavEntry,
    columns: Int,
    selected: Boolean,
    isLocated: Boolean = false,
    isSavedLocally: Boolean = false,
    thumbInfo: RemoteThumbRequest?,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
    val bg = when {
        selected -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f)
        isLocated -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.36f)
        else -> MaterialTheme.colorScheme.surface
    }
    val dense = columns >= 5
    val thumbSize = when (columns) {
        2 -> 96.dp
        3 -> 72.dp
        4 -> 56.dp
        5 -> 44.dp
        else -> 36.dp
    }
    val shape = RoundedCornerShape(if (dense) 10.dp else 14.dp)
    Card(
        shape = shape,
        border = if (isLocated) BorderStroke(1.6.dp, MaterialTheme.colorScheme.primary) else null,
        colors = CardDefaults.cardColors(containerColor = bg),
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier
                .fillMaxWidth()
                .padding(if (dense) 6.dp else 10.dp)
        ) {
            Box(contentAlignment = Alignment.Center) {
                RemoteEntryThumbnail(
                    entry = entry,
                    thumbInfo = thumbInfo,
                    size = thumbSize,
                    targetPx = 256
                )
                if (isLocated) {
                    LocateIconCornerBadge(modifier = Modifier.align(Alignment.TopEnd))
                }
                if (selected) {
                    Icon(
                        imageVector = Icons.Rounded.CheckCircle,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .size(16.dp)
                            .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(8.dp))
                    )
                } else if (isSavedLocally) {
                    SavedLocallyBadge(modifier = Modifier.align(Alignment.BottomEnd))
                }
            }
            Spacer(Modifier.height(if (dense) 4.dp else 6.dp))
            Text(
                text = entry.name,
                fontSize = if (dense) 10.sp else 12.sp,
                textAlign = TextAlign.Center,
                maxLines = if (dense) 1 else 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth()
            )
            if (!dense) {
                Text(
                    text = if (entry.isDirectory) "文件夹" else formatFileSize(entry.sizeBytes),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
}

@Composable
internal fun DiffBadgePill(badge: DiffBadge) {
    val bg = when (badge) {
        DiffBadge.ONLY_HERE -> Color(0xFF10B981).copy(alpha = 0.16f)
        DiffBadge.NEWER -> Color(0xFF0EA5E9).copy(alpha = 0.16f)
    }
    val fg = when (badge) {
        DiffBadge.ONLY_HERE -> Color(0xFF059669)
        DiffBadge.NEWER -> Color(0xFF0284C7)
    }
    Text(
        text = badge.label,
        color = fg,
        fontSize = 10.sp,
        modifier = Modifier
            .clip(RoundedCornerShape(4.dp))
            .background(bg)
            .padding(horizontal = 4.dp, vertical = 1.dp)
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ZipEntryRow(
    entry: ZipVirtualEntry,
    compact: Boolean,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit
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
                    text = if (entry.isDirectory) "压缩包文件夹" else formatFileSize(entry.sizeBytes),
                    fontSize = if (compact) 10.sp else 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1
                )
            }
        }
    }
}

