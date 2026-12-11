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

private sealed interface GroupedRenderEntry<out T> {
    val renderKey: String

    data class Header(
        val groupId: String,
        val title: String,
        val count: Int,
        val collapsed: Boolean,
        val allSelected: Boolean,
        val itemKeys: List<String>
    ) : GroupedRenderEntry<Nothing> {
        override val renderKey: String = "__header__:$groupId"
    }

    data class Item<T>(
        val value: T,
        val itemKey: String
    ) : GroupedRenderEntry<T> {
        override val renderKey: String = itemKey
    }
}

private fun <T> buildGroupedRenderEntries(
    rawItems: List<T>,
    groups: List<FileItemGroup<T>>,
    groupMode: FileGroupMode,
    collapsedIds: Set<String>,
    selectedKeys: Set<String>,
    keyOf: (T) -> String
): List<GroupedRenderEntry<T>> {
    if (groupMode == FileGroupMode.NONE || groups.isEmpty()) {
        return rawItems.map { GroupedRenderEntry.Item(it, keyOf(it)) }
    }
    val out = ArrayList<GroupedRenderEntry<T>>(rawItems.size + groups.size)
    for (g in groups) {
        val collapsed = g.id in collapsedIds
        val allSel = g.itemKeys.isNotEmpty() && selectedKeys.containsAll(g.itemKeys)
        out.add(
            GroupedRenderEntry.Header(
                groupId = g.id,
                title = g.title,
                count = g.items.size,
                collapsed = collapsed,
                allSelected = allSel,
                itemKeys = g.itemKeys
            )
        )
        if (!collapsed) {
            for (item in g.items) {
                out.add(GroupedRenderEntry.Item(item, keyOf(item)))
            }
        }
    }
    return out
}

/**
 * Packs items strictly in order into justified horizontal rows (Windows Photos style)
 * where every row sums to ~targetPerRow aspect-ratio units so reading order stays strictly
 * left-to-right, top-to-bottom.
 */
internal fun <T> packJustifiedRows(
    items: List<T>,
    targetPerRow: Int,
    ratioOf: (T) -> Float
): List<List<Pair<T, Float>>> {
    if (items.isEmpty()) return emptyList()
    val target = targetPerRow.coerceIn(2, 5).toFloat()
    val rows = mutableListOf<List<Pair<T, Float>>>()
    var curRow = mutableListOf<Pair<T, Float>>()
    var curSum = 0f

    for (item in items) {
        val ratio = ratioOf(item).coerceIn(0.45f, 2.2f)
        curRow.add(item to ratio)
        curSum += ratio
        if (curSum >= target) {
            rows.add(curRow)
            curRow = mutableListOf()
            curSum = 0f
        }
    }
    if (curRow.isNotEmpty()) {
        rows.add(curRow)
    }
    return rows
}

@Composable
fun PaneContentView(
    paneId: PaneId,
    pane: PaneState,
    isDualPane: Boolean,
    isActive: Boolean,
    viewLayoutMode: ViewLayoutMode,
    gridColumns: Int,
    onGridColumnsChange: (Int) -> Unit,
    waterfallColumns: Int,
    onWaterfallColumnsChange: (Int) -> Unit,
    waterfallOrientation: WaterfallOrientation,
    categoryGrouped: Boolean,
    searchQuery: String,
    recursiveSearchResults: List<LocalFileItem>?,
    remoteRecursiveSearchResults: List<WebDavEntry>? = null,
    externalVolumes: List<ExternalStorageVolume> = emptyList(),
    onOpenExternalVolume: (String) -> Unit = {},
    showSystemStorage: Boolean,
    storageSpace: StorageSpaceInfo,
    savedPeers: List<LanPeer>,
    unsavedDiscoveredPeers: List<LanPeer>,
    isScanningPeers: Boolean,
    onFocusPane: () -> Unit,
    onHeaderPathClick: () -> Unit = {},
    onStepUp: () -> Unit,
    onOpenMainStorage: () -> Unit,
    onOpenSystemRoot: () -> Unit,
    onOpenDownload: () -> Unit,
    onOpenCategory: (FileCategory) -> Unit,
    onOpenCategoryFolder: (String) -> Unit,
    onOpenCloud: () -> Unit,
    onOpenRemoteHub: () -> Unit,
    onScanPeers: () -> Unit,
    onRequestAddManualPeer: () -> Unit,
    onOpenPresetPeer: (LanPeer) -> Unit = {},
    onSaveDiscoveredPeer: (LanPeer) -> Unit,
    onLongPressSavedPeer: (LanPeer) -> Unit,
    onOpenRemotePeer: (LanPeer) -> Unit,
    onLocalItemClick: (LocalFileItem) -> Unit,
    onLocalItemLongClick: (LocalFileItem) -> Unit,
    onLocalRename: (File) -> Unit,
    onLocalDelete: (File) -> Unit,
    onLocalUnzip: (File) -> Unit,
    onLocalProperties: (File) -> Unit,
    onRemoteEntryClick: (WebDavEntry) -> Unit,
    onRemoteEntryLongClick: (WebDavEntry) -> Unit,
    onRemoteDownload: (WebDavEntry) -> Unit,
    onRemoteRename: (WebDavEntry) -> Unit,
    onRemoteDelete: (WebDavEntry) -> Unit,
    onRemoteProperties: (WebDavEntry) -> Unit = {},
    onSelectKeys: (Set<String>) -> Unit,
    onToggleGroupCollapsed: (String) -> Unit = {},
    onToggleGroupSelection: (List<String>) -> Unit = {},
    onLocateLocalResult: ((LocalFileItem) -> Unit)? = null,
    onLocateRemoteResult: ((WebDavEntry) -> Unit)? = null,
    homeTileOrder: List<String> = emptyList(),
    onLongPressHomeTile: (String) -> Unit = {},
    onZipEntryClick: (ZipVirtualEntry) -> Unit = {},
    onZipEntryLongClick: (ZipVirtualEntry) -> Unit = {},
    diffBadges: Map<String, DiffBadge> = emptyMap(),
    remoteThumbProvider: (WebDavEntry) -> RemoteThumbRequest? = { null },
    isRemoteEntrySaved: (WebDavEntry) -> Boolean = { entry -> entry.remotePath in pane.savedRemoteFiles },
    onRetry: () -> Unit,
    modifier: Modifier = Modifier
) {
    val scrollPositions = remember(paneId) { mutableMapOf<String, Pair<Int, Int>>() }

    val runIfActive: (() -> Unit) -> Unit = { action ->
        if (isDualPane && !isActive) {
            onFocusPane()
        } else {
            action()
        }
    }

    val filterHeaderKeys: (Set<String>) -> Unit = remember(onSelectKeys) {
        { rawKeys ->
            onSelectKeys(rawKeys.filterNot { it.startsWith("__header__:") }.toSet())
        }
    }

    val pinchGridModifier = Modifier.pointerInput(gridColumns) {
        awaitEachGesture {
            var zoomAccum = 1f
            do {
                val event = awaitPointerEvent()
                val pressed = event.changes.count { it.pressed }
                if (pressed >= 2) {
                    val zoom = event.calculateZoom()
                    zoomAccum *= zoom
                    if (zoomAccum < 0.82f) {
                        onGridColumnsChange((gridColumns + 1).coerceAtMost(6))
                        zoomAccum = 1f
                        event.changes.forEach { it.consume() }
                    } else if (zoomAccum > 1.22f) {
                        onGridColumnsChange((gridColumns - 1).coerceAtLeast(2))
                        zoomAccum = 1f
                        event.changes.forEach { it.consume() }
                    }
                }
            } while (event.changes.any { it.pressed })
        }
    }

    val pinchWaterfallModifier = Modifier.pointerInput(waterfallColumns) {
        awaitEachGesture {
            var zoomAccum = 1f
            do {
                val event = awaitPointerEvent()
                val pressed = event.changes.count { it.pressed }
                if (pressed >= 2) {
                    val zoom = event.calculateZoom()
                    zoomAccum *= zoom
                    if (zoomAccum < 0.82f) {
                        onWaterfallColumnsChange((waterfallColumns + 1).coerceAtMost(5))
                        zoomAccum = 1f
                        event.changes.forEach { it.consume() }
                    } else if (zoomAccum > 1.22f) {
                        onWaterfallColumnsChange((waterfallColumns - 1).coerceAtLeast(2))
                        zoomAccum = 1f
                        event.changes.forEach { it.consume() }
                    }
                }
            } while (event.changes.any { it.pressed })
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .clickable(enabled = isDualPane && !isActive, onClick = onFocusPane)
    ) {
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
            val canJump = pane.mode is PaneMode.LocalDir || pane.mode is PaneMode.RemoteDir
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .background(headerBg)
                    .clickable {
                        if (!isActive) onFocusPane()
                        else if (canJump) onHeaderPathClick()
                    }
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
                                runIfActive { onStepUp() }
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
            when (val mode = pane.mode) {
                PaneMode.Home -> {
                    HomeGridView(
                        compact = isDualPane,
                        showSystemStorage = showSystemStorage,
                        storageSpace = storageSpace,
                        externalVolumes = externalVolumes,
                        onOpenExternalVolume = { p -> runIfActive { onOpenExternalVolume(p) } },
                        remotePeerCount = savedPeers.size,
                        tileOrder = homeTileOrder,
                        onLongPressTile = { runIfActive { onLongPressHomeTile(it) } },
                        onOpenMainStorage = { runIfActive { onOpenMainStorage() } },
                        onOpenSystemRoot = { runIfActive { onOpenSystemRoot() } },
                        onOpenDownload = { runIfActive { onOpenDownload() } },
                        onOpenCategory = { runIfActive { onOpenCategory(it) } },
                        onOpenCloud = { runIfActive { onOpenCloud() } },
                        onOpenRemote = { runIfActive { onOpenRemoteHub() } }
                    )
                }

                PaneMode.CloudPlaceholder -> {
                    CloudPresetsPaneContent(
                        compact = isDualPane,
                        onSelectPreset = { presetPeer -> runIfActive { onOpenPresetPeer(presetPeer) } },
                        onCustomManual = { runIfActive { onRequestAddManualPeer() } }
                    )
                }

                PaneMode.RemoteHub -> {
                    RemoteHubPaneContent(
                        compact = isDualPane,
                        savedPeers = savedPeers,
                        unsavedDiscoveredPeers = unsavedDiscoveredPeers,
                        isScanning = isScanningPeers,
                        onScan = { runIfActive { onScanPeers() } },
                        onAddManual = { runIfActive { onRequestAddManualPeer() } },
                        onOpenPeer = { runIfActive { onOpenRemotePeer(it) } },
                        onLongPressSavedPeer = { runIfActive { onLongPressSavedPeer(it) } },
                        onSaveDiscoveredPeer = { runIfActive { onSaveDiscoveredPeer(it) } }
                    )
                }

                is PaneMode.LocalDir, is PaneMode.LocalCategory -> {
                    val folderSizeVersion by FolderTreeSizeCache.version.collectAsState()
                    val isGroupableCategory = mode is PaneMode.LocalCategory &&
                        mode.category != FileCategory.RECENT &&
                        mode.category != FileCategory.DOWNLOAD
                    val showFolderGroups = isGroupableCategory &&
                        categoryGrouped &&
                        pane.openedCategoryFolderPath == null

                    when {
                        pane.isLoading -> CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
                        pane.error != null -> PaneErrorState(pane.error, onRetry, Modifier.align(Alignment.Center))
                        showFolderGroups -> {
                            val groups = if (searchQuery.isBlank() || !isActive) {
                                pane.categoryGroups
                            } else {
                                val q = searchQuery.trim().lowercase()
                                pane.categoryGroups.filter { it.folderName.lowercase().contains(q) }
                            }
                            if (groups.isEmpty()) {
                                Text(
                                    text = "未找到该分类文件",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.align(Alignment.Center)
                                )
                            } else if (!isDualPane && viewLayoutMode != ViewLayoutMode.LIST) {
                                val scrollKey = "${mode}|groups|grid"
                                key(scrollKey) {
                                    val saved = scrollPositions[scrollKey] ?: (0 to 0)
                                    val gridState = rememberLazyGridState(saved.first, saved.second)
                                    DisposableEffect(scrollKey) {
                                        onDispose {
                                            scrollPositions[scrollKey] = gridState.firstVisibleItemIndex to gridState.firstVisibleItemScrollOffset
                                        }
                                    }
                                    LazyVerticalGrid(
                                        state = gridState,
                                        columns = GridCells.Fixed(gridColumns.coerceAtMost(4)),
                                        contentPadding = PaddingValues(start = 3.dp, end = 3.dp, top = 3.dp, bottom = 84.dp),
                                        verticalArrangement = Arrangement.spacedBy(3.dp),
                                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                                        modifier = Modifier.fillMaxSize().then(pinchGridModifier)
                                    ) {
                                        items(groups, key = { it.folderPath }) { group ->
                                            CategoryFolderGridCard(
                                                group = group,
                                                onClick = { runIfActive { onOpenCategoryFolder(group.folderPath) } }
                                            )
                                        }
                                    }
                                }
                            } else {
                                val scrollKey = "${mode}|groups|list"
                                key(scrollKey) {
                                    val saved = scrollPositions[scrollKey] ?: (0 to 0)
                                    val listState = rememberLazyListState(saved.first, saved.second)
                                    DisposableEffect(scrollKey) {
                                        onDispose {
                                            scrollPositions[scrollKey] = listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset
                                        }
                                    }
                                    LazyColumn(
                                        state = listState,
                                        contentPadding = PaddingValues(
                                            horizontal = if (isDualPane) 4.dp else 10.dp,
                                            vertical = 4.dp
                                        ),
                                        modifier = Modifier.fillMaxSize()
                                    ) {
                                        items(groups, key = { it.folderPath }) { group ->
                                            CategoryFolderRow(
                                                group = group,
                                                compact = isDualPane,
                                                onClick = { runIfActive { onOpenCategoryFolder(group.folderPath) } }
                                            )
                                            if (isDualPane) {
                                                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        else -> {
                            val isShowingRecursiveResults = isActive && recursiveSearchResults != null
                            val items = when {
                                isShowingRecursiveResults -> recursiveSearchResults!!
                                searchQuery.isBlank() || !isActive -> pane.localItems
                                else -> {
                                    val q = searchQuery.trim().lowercase()
                                    pane.localItems.filter { it.name.lowercase().contains(q) }
                                }
                            }

                            // Non-blocking background size aggregation for subfolders in current LocalDir
                            LaunchedEffect(mode, items) {
                                if (mode is PaneMode.LocalDir && !isShowingRecursiveResults) {
                                    items.asSequence().filter { it.isDirectory }.take(48).forEach { dirItem ->
                                        FolderTreeSizeCache.requestAsync(dirItem.file)
                                    }
                                }
                            }

                            val maxItemBytes = remember(items, folderSizeVersion, mode) {
                                if (mode is PaneMode.LocalDir) {
                                    items.maxOfOrNull { item ->
                                        if (item.isDirectory) (FolderTreeSizeCache.peek(item.path) ?: 0L) else item.sizeBytes
                                    }?.coerceAtLeast(1L) ?: 1L
                                } else 0L
                            }

                            val groupMode = pane.viewPrefs.groupMode
                            val itemGroups = remember(items, groupMode, folderSizeVersion) {
                                FileListGrouper.groupLocalItems(items, groupMode)
                            }
                            val flatEntries = remember(items, itemGroups, groupMode, pane.collapsedGroupIds, pane.selectedKeys) {
                                buildGroupedRenderEntries(
                                    rawItems = items,
                                    groups = itemGroups,
                                    groupMode = groupMode,
                                    collapsedIds = pane.collapsedGroupIds,
                                    selectedKeys = pane.selectedKeys,
                                    keyOf = { it.path }
                                )
                            }
                            val locateTargetNorm = pane.locateTargetKey?.trimEnd('/')

                            when {
                                items.isEmpty() -> Text(
                                    text = if (isShowingRecursiveResults) "未搜索到匹配文件" else "目录为空",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.align(Alignment.Center)
                                )
                                !isDualPane && viewLayoutMode == ViewLayoutMode.WATERFALL && waterfallOrientation == WaterfallOrientation.HORIZONTAL -> {
                                    val scrollKey = "${mode}|${pane.openedCategoryFolderPath}|wf_h"
                                    key(scrollKey) {
                                        val saved = scrollPositions[scrollKey] ?: (0 to 0)
                                        val listState = rememberLazyListState(saved.first, saved.second)
                                        DisposableEffect(scrollKey) {
                                            onDispose {
                                                scrollPositions[scrollKey] = listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset
                                            }
                                        }
                                        val rows = remember(items, waterfallColumns) {
                                            packJustifiedRows(items, waterfallColumns) { it.aspectRatio ?: WaterfallVisualCache.peekRatio(it.path) ?: 1f }
                                        }
                                        LaunchedEffect(locateTargetNorm, pane.locatePulseToken, rows.size) {
                                            val target = locateTargetNorm ?: return@LaunchedEffect
                                            val rowIdx = rows.indexOfFirst { r -> r.any { it.first.path.trimEnd('/') == target } }
                                            if (rowIdx >= 0) {
                                                val vis = listState.layoutInfo.visibleItemsInfo.size.takeIf { it > 0 } ?: 4
                                                listState.animateScrollToItem((rowIdx - vis / 2).coerceAtLeast(0))
                                            }
                                        }
                                        BoxWithConstraints(modifier = Modifier.fillMaxSize().then(pinchWaterfallModifier)) {
                                            val availWidth = (maxWidth - 6.dp).coerceAtLeast(120.dp)
                                            val gap = 3.dp
                                            LazyColumn(
                                                state = listState,
                                                contentPadding = PaddingValues(start = 3.dp, end = 3.dp, top = 3.dp, bottom = 84.dp),
                                                verticalArrangement = Arrangement.spacedBy(gap),
                                                modifier = Modifier.fillMaxSize()
                                            ) {
                                                items(rows.size, key = { idx -> rows[idx].firstOrNull()?.first?.path ?: "r_$idx" }) { rowIdx ->
                                                    val row = rows[rowIdx]
                                                    val sumRatio = row.sumOf { it.second.toDouble() }.toFloat().coerceAtLeast(0.5f)
                                                    val isPartialLast = rowIdx == rows.lastIndex && sumRatio < waterfallColumns * 0.72f
                                                    val rowHeight = if (isPartialLast) {
                                                        (availWidth / waterfallColumns.toFloat()).coerceIn(88.dp, 210.dp)
                                                    } else {
                                                        ((availWidth - gap * (row.size - 1)) / sumRatio).coerceIn(72.dp, 320.dp)
                                                    }
                                                    Row(
                                                        horizontalArrangement = Arrangement.spacedBy(gap),
                                                        modifier = Modifier.fillMaxWidth().height(rowHeight)
                                                    ) {
                                                        row.forEach { (item, ratio) ->
                                                            Box(
                                                                modifier = if (isPartialLast) {
                                                                    Modifier.height(rowHeight).aspectRatio(ratio)
                                                                } else {
                                                                    Modifier.weight(ratio).fillMaxSize()
                                                                }
                                                            ) {
                                                                LocalWaterfallCard(
                                                                    item = item,
                                                                    selected = item.path in pane.selectedKeys,
                                                                    isLocated = locateTargetNorm != null && item.path.trimEnd('/') == locateTargetNorm,
                                                                    fixedHeight = true,
                                                                    onClick = { runIfActive { onLocalItemClick(item) } },
                                                                    onLongClick = { runIfActive { onLocalItemLongClick(item) } }
                                                                )
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                                !isDualPane && viewLayoutMode == ViewLayoutMode.WATERFALL -> {
                                    val scrollKey = "${mode}|${pane.openedCategoryFolderPath}|waterfall"
                                    key(scrollKey) {
                                        val saved = scrollPositions[scrollKey] ?: (0 to 0)
                                        val staggeredState = rememberLazyStaggeredGridState(saved.first, saved.second)
                                        DisposableEffect(scrollKey) {
                                            onDispose {
                                                scrollPositions[scrollKey] = staggeredState.firstVisibleItemIndex to staggeredState.firstVisibleItemScrollOffset
                                            }
                                        }
                                        LaunchedEffect(locateTargetNorm, pane.locatePulseToken, items.size) {
                                            val target = locateTargetNorm ?: return@LaunchedEffect
                                            val idx = items.indexOfFirst { it.path.trimEnd('/') == target }
                                            if (idx >= 0) {
                                                staggeredState.animateScrollToItem((idx - waterfallColumns).coerceAtLeast(0))
                                            }
                                        }
                                        LazyVerticalStaggeredGrid(
                                            state = staggeredState,
                                            columns = StaggeredGridCells.Fixed(waterfallColumns.coerceIn(2, 5)),
                                            contentPadding = PaddingValues(start = 3.dp, end = 3.dp, top = 3.dp, bottom = 84.dp),
                                            verticalItemSpacing = 3.dp,
                                            horizontalArrangement = Arrangement.spacedBy(3.dp),
                                            modifier = Modifier
                                                .fillMaxSize()
                                                .then(pinchWaterfallModifier)
                                                .dragRangeSelect(
                                                    staggeredState = staggeredState,
                                                    itemKeys = items.map { it.path },
                                                    selectedKeys = pane.selectedKeys,
                                                    enabled = !isDualPane || isActive,
                                                    onSelectionChange = onSelectKeys
                                                )
                                        ) {
                                            items(items, key = { it.path }) { item ->
                                                LocalWaterfallCard(
                                                    item = item,
                                                    selected = item.path in pane.selectedKeys,
                                                    isLocated = locateTargetNorm != null && item.path.trimEnd('/') == locateTargetNorm,
                                                    onClick = { runIfActive { onLocalItemClick(item) } },
                                                    onLongClick = { runIfActive { onLocalItemLongClick(item) } }
                                                )
                                            }
                                        }
                                    }
                                }
                                !isDualPane && viewLayoutMode == ViewLayoutMode.GRID -> {
                                    val scrollKey = "${mode}|${pane.openedCategoryFolderPath}|grid"
                                    key(scrollKey) {
                                        val saved = scrollPositions[scrollKey] ?: (0 to 0)
                                        val gridState = rememberLazyGridState(saved.first, saved.second)
                                        DisposableEffect(scrollKey) {
                                            onDispose {
                                                scrollPositions[scrollKey] = gridState.firstVisibleItemIndex to gridState.firstVisibleItemScrollOffset
                                            }
                                        }
                                        LaunchedEffect(locateTargetNorm, pane.locatePulseToken, flatEntries.size) {
                                            val target = locateTargetNorm ?: return@LaunchedEffect
                                            val idx = flatEntries.indexOfFirst { e ->
                                                e is GroupedRenderEntry.Item && e.itemKey.trimEnd('/') == target
                                            }
                                            if (idx >= 0) {
                                                val vis = gridState.layoutInfo.visibleItemsInfo.size.takeIf { it > 0 } ?: (gridColumns * 3)
                                                gridState.animateScrollToItem((idx - vis / 2).coerceAtLeast(0))
                                            }
                                        }
                                        LazyVerticalGrid(
                                            state = gridState,
                                            columns = GridCells.Fixed(gridColumns),
                                            contentPadding = PaddingValues(start = if (gridColumns >= 5) 6.dp else 10.dp, end = if (gridColumns >= 5) 6.dp else 10.dp, top = if (gridColumns >= 5) 6.dp else 10.dp, bottom = 84.dp),
                                            verticalArrangement = Arrangement.spacedBy(if (gridColumns >= 5) 6.dp else 10.dp),
                                            horizontalArrangement = Arrangement.spacedBy(if (gridColumns >= 5) 6.dp else 10.dp),
                                            modifier = Modifier
                                                .fillMaxSize()
                                                .then(pinchGridModifier)
                                                .dragRangeSelect(
                                                    gridState = gridState,
                                                    itemKeys = flatEntries.map { it.renderKey },
                                                    selectedKeys = pane.selectedKeys,
                                                    enabled = !isDualPane || isActive,
                                                    onSelectionChange = filterHeaderKeys
                                                )
                                        ) {
                                            items(
                                                items = flatEntries,
                                                key = { it.renderKey },
                                                span = { entry ->
                                                    if (entry is GroupedRenderEntry.Header) GridItemSpan(maxLineSpan)
                                                    else GridItemSpan(1)
                                                }
                                            ) { entry ->
                                                when (entry) {
                                                    is GroupedRenderEntry.Header -> {
                                                        FileGroupHeaderRow(
                                                            title = entry.title,
                                                            count = entry.count,
                                                            collapsed = entry.collapsed,
                                                            allSelected = entry.allSelected,
                                                            compact = false,
                                                            onToggleCollapse = { runIfActive { onToggleGroupCollapsed(entry.groupId) } },
                                                            onToggleSelectGroup = { runIfActive { onToggleGroupSelection(entry.itemKeys) } }
                                                        )
                                                    }
                                                    is GroupedRenderEntry.Item -> {
                                                        val item = entry.value
                                                        val folderBytes = if (item.isDirectory) {
                                                            FolderTreeSizeCache.peek(item.path).also {
                                                                if (it == null && mode is PaneMode.LocalDir) FolderTreeSizeCache.requestAsync(item.file)
                                                            }
                                                        } else null
                                                        LocalFileGridTile(
                                                            item = item,
                                                            columns = gridColumns,
                                                            selected = item.path in pane.selectedKeys,
                                                            isLocated = locateTargetNorm != null && item.path.trimEnd('/') == locateTargetNorm,
                                                            folderSizeBytes = folderBytes,
                                                            showHidden = pane.viewPrefs.showHiddenFiles,
                                                            onClick = { runIfActive { onLocalItemClick(item) } },
                                                            onLongClick = { runIfActive { onLocalItemLongClick(item) } }
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                                else -> {
                                    val scrollKey = "${mode}|${pane.openedCategoryFolderPath}|list"
                                    key(scrollKey) {
                                        val saved = scrollPositions[scrollKey] ?: (0 to 0)
                                        val listState = rememberLazyListState(saved.first, saved.second)
                                        DisposableEffect(scrollKey) {
                                            onDispose {
                                                scrollPositions[scrollKey] = listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset
                                            }
                                        }
                                        LaunchedEffect(locateTargetNorm, pane.locatePulseToken, flatEntries.size) {
                                            val target = locateTargetNorm ?: return@LaunchedEffect
                                            val idx = flatEntries.indexOfFirst { e ->
                                                e is GroupedRenderEntry.Item && e.itemKey.trimEnd('/') == target
                                            }
                                            if (idx >= 0) {
                                                val vis = listState.layoutInfo.visibleItemsInfo.size.takeIf { it > 0 } ?: 8
                                                listState.animateScrollToItem((idx - vis / 2).coerceAtLeast(0))
                                            }
                                        }
                                        val showParentHint = isShowingRecursiveResults || (mode is PaneMode.LocalCategory && pane.openedCategoryFolderPath == null)
                                        LazyColumn(
                                            state = listState,
                                            contentPadding = PaddingValues(
                                                horizontal = if (isDualPane) 4.dp else 10.dp,
                                                vertical = 4.dp
                                            ),
                                            modifier = Modifier
                                                .fillMaxSize()
                                                .dragRangeSelect(
                                                    listState = listState,
                                                    itemKeys = flatEntries.map { it.renderKey },
                                                    selectedKeys = pane.selectedKeys,
                                                    enabled = !isDualPane || isActive,
                                                    onSelectionChange = filterHeaderKeys
                                                )
                                        ) {
                                            items(flatEntries, key = { it.renderKey }) { entry ->
                                                when (entry) {
                                                    is GroupedRenderEntry.Header -> {
                                                        FileGroupHeaderRow(
                                                            title = entry.title,
                                                            count = entry.count,
                                                            collapsed = entry.collapsed,
                                                            allSelected = entry.allSelected,
                                                            compact = isDualPane,
                                                            onToggleCollapse = { runIfActive { onToggleGroupCollapsed(entry.groupId) } },
                                                            onToggleSelectGroup = { runIfActive { onToggleGroupSelection(entry.itemKeys) } }
                                                        )
                                                    }
                                                    is GroupedRenderEntry.Item -> {
                                                        val item = entry.value
                                                        val folderBytes = if (item.isDirectory) {
                                                            FolderTreeSizeCache.peek(item.path).also {
                                                                if (it == null && mode is PaneMode.LocalDir) FolderTreeSizeCache.requestAsync(item.file)
                                                            }
                                                        } else null
                                                        val effectiveBytes = if (item.isDirectory) (folderBytes ?: 0L) else item.sizeBytes
                                                        val shareRatio = if (mode is PaneMode.LocalDir && !isShowingRecursiveResults && maxItemBytes > 0L && effectiveBytes > 0L) {
                                                            (effectiveBytes.toFloat() / maxItemBytes.toFloat()).coerceIn(0.02f, 1f)
                                                        } else 0f
                                                        LocalFileListRow(
                                                            item = item,
                                                            compact = isDualPane,
                                                            selected = item.path in pane.selectedKeys,
                                                            isLocated = locateTargetNorm != null && item.path.trimEnd('/') == locateTargetNorm,
                                                            folderSizeBytes = folderBytes,
                                                            sizeShareRatio = shareRatio,
                                                            showParentPath = showParentHint,
                                                            showHidden = pane.viewPrefs.showHiddenFiles,
                                                            diffBadge = diffBadges[item.path],
                                                            onClick = { runIfActive { onLocalItemClick(item) } },
                                                            onLongClick = { runIfActive { onLocalItemLongClick(item) } },
                                                            onLocateInFolder = if (showParentHint && onLocateLocalResult != null) {
                                                                { runIfActive { onLocateLocalResult(item) } }
                                                            } else null,
                                                            onRename = { runIfActive { onLocalRename(item.file) } },
                                                            onDelete = { runIfActive { onLocalDelete(item.file) } },
                                                            onUnzip = if (item.isZip) ({ runIfActive { onLocalUnzip(item.file) } }) else null,
                                                            onProperties = { runIfActive { onLocalProperties(item.file) } }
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
                }

                is PaneMode.LocalZip -> {
                    val entries = if (searchQuery.isBlank() || !isActive) {
                        pane.zipEntries
                    } else {
                        val q = searchQuery.trim().lowercase()
                        pane.zipEntries.filter { it.name.lowercase().contains(q) }
                    }
                    when {
                        pane.isLoading -> CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
                        pane.error != null -> PaneErrorState(pane.error, onRetry, Modifier.align(Alignment.Center))
                        entries.isEmpty() -> Text(
                            text = "压缩包内为空",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.align(Alignment.Center)
                        )
                        else -> {
                            val scrollKey = "zip|${mode.zipPath}|${mode.innerPath}"
                            key(scrollKey) {
                                val saved = scrollPositions[scrollKey] ?: (0 to 0)
                                val listState = rememberLazyListState(saved.first, saved.second)
                                DisposableEffect(scrollKey) {
                                    onDispose {
                                        scrollPositions[scrollKey] = listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset
                                    }
                                }
                                LazyColumn(
                                    state = listState,
                                    contentPadding = PaddingValues(
                                        start = if (isDualPane) 4.dp else 10.dp,
                                        end = if (isDualPane) 4.dp else 10.dp,
                                        top = 4.dp,
                                        bottom = 84.dp
                                    ),
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .dragRangeSelect(
                                            listState = listState,
                                            itemKeys = entries.map { it.entryPath },
                                            selectedKeys = pane.selectedKeys,
                                            enabled = !isDualPane || isActive,
                                            onSelectionChange = onSelectKeys
                                        )
                                ) {
                                    items(entries, key = { it.entryPath }) { entry ->
                                        ZipEntryRow(
                                            entry = entry,
                                            compact = isDualPane,
                                            selected = entry.entryPath in pane.selectedKeys,
                                            onClick = { runIfActive { onZipEntryClick(entry) } },
                                            onLongClick = { runIfActive { onZipEntryLongClick(entry) } }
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

                is PaneMode.RemoteDir -> {
                    val isShowingRemoteRecursive = isActive && searchQuery.isNotBlank() && remoteRecursiveSearchResults != null
                    val entries = if (searchQuery.isBlank() || !isActive) {
                        pane.remoteEntries
                    } else {
                        val q = searchQuery.trim().lowercase()
                        remoteRecursiveSearchResults ?: pane.remoteEntries.filter { it.name.lowercase().contains(q) }
                    }
                    val groupMode = pane.viewPrefs.groupMode
                    val remoteGroups = remember(entries, groupMode) {
                        FileListGrouper.groupRemoteEntries(entries, groupMode)
                    }
                    val flatEntries = remember(entries, remoteGroups, groupMode, pane.collapsedGroupIds, pane.selectedKeys) {
                        buildGroupedRenderEntries(
                            rawItems = entries,
                            groups = remoteGroups,
                            groupMode = groupMode,
                            collapsedIds = pane.collapsedGroupIds,
                            selectedKeys = pane.selectedKeys,
                            keyOf = { it.remotePath }
                        )
                    }
                    val locateTargetNorm = pane.locateTargetKey?.trimEnd('/')

                    when {
                        pane.isLoading -> CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
                        pane.error != null -> PaneErrorState(pane.error, onRetry, Modifier.align(Alignment.Center))
                        entries.isEmpty() -> Text(
                            text = if (isShowingRemoteRecursive) "未搜索到匹配远端文件" else if (mode.remotePath == "/") "暂无可浏览目录" else "目录为空",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.align(Alignment.Center)
                        )
                        !isDualPane && viewLayoutMode == ViewLayoutMode.WATERFALL && waterfallOrientation == WaterfallOrientation.HORIZONTAL -> {
                            val scrollKey = "remote|${mode.peer.id}|${mode.remotePath}|wf_h"
                            key(scrollKey) {
                                val saved = scrollPositions[scrollKey] ?: (0 to 0)
                                val listState = rememberLazyListState(saved.first, saved.second)
                                DisposableEffect(scrollKey) {
                                    onDispose {
                                        scrollPositions[scrollKey] = listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset
                                    }
                                }
                                val rows = remember(entries, waterfallColumns, pane.savedRemoteFiles) {
                                    packJustifiedRows(entries, waterfallColumns) { e ->
                                        val savedLocal = pane.savedRemoteFiles[e.remotePath]
                                        if (savedLocal != null && e.isImage) {
                                            WaterfallVisualCache.peekRatio(savedLocal.absolutePath) ?: 1f
                                        } else 1f
                                    }
                                }
                                LaunchedEffect(locateTargetNorm, pane.locatePulseToken, rows.size) {
                                    val target = locateTargetNorm ?: return@LaunchedEffect
                                    val rowIdx = rows.indexOfFirst { r -> r.any { it.first.remotePath.trimEnd('/') == target } }
                                    if (rowIdx >= 0) {
                                        val vis = listState.layoutInfo.visibleItemsInfo.size.takeIf { it > 0 } ?: 4
                                        listState.animateScrollToItem((rowIdx - vis / 2).coerceAtLeast(0))
                                    }
                                }
                                BoxWithConstraints(modifier = Modifier.fillMaxSize().then(pinchWaterfallModifier)) {
                                    val availWidth = (maxWidth - 6.dp).coerceAtLeast(120.dp)
                                    val gap = 3.dp
                                    LazyColumn(
                                        state = listState,
                                        contentPadding = PaddingValues(start = 3.dp, end = 3.dp, top = 3.dp, bottom = 84.dp),
                                        verticalArrangement = Arrangement.spacedBy(gap),
                                        modifier = Modifier.fillMaxSize()
                                    ) {
                                        items(rows.size, key = { idx -> rows[idx].firstOrNull()?.first?.remotePath ?: "rr_$idx" }) { rowIdx ->
                                            val row = rows[rowIdx]
                                            val sumRatio = row.sumOf { it.second.toDouble() }.toFloat().coerceAtLeast(0.5f)
                                            val isPartialLast = rowIdx == rows.lastIndex && sumRatio < waterfallColumns * 0.72f
                                            val rowHeight = if (isPartialLast) {
                                                (availWidth / waterfallColumns.toFloat()).coerceIn(88.dp, 210.dp)
                                            } else {
                                                ((availWidth - gap * (row.size - 1)) / sumRatio).coerceIn(72.dp, 320.dp)
                                            }
                                            Row(
                                                horizontalArrangement = Arrangement.spacedBy(gap),
                                                modifier = Modifier.fillMaxWidth().height(rowHeight)
                                            ) {
                                                row.forEach { (entry, ratio) ->
                                                    val savedLocally = !entry.isDirectory && isRemoteEntrySaved(entry)
                                                    val canThumb = entry.isImage || entry.isVideo || (savedLocally && entry.extension == "apk")
                                                    Box(
                                                        modifier = if (isPartialLast) {
                                                            Modifier.height(rowHeight).aspectRatio(ratio)
                                                        } else {
                                                            Modifier.weight(ratio).fillMaxSize()
                                                        }
                                                    ) {
                                                        RemoteWaterfallCard(
                                                            entry = entry,
                                                            selected = entry.remotePath in pane.selectedKeys,
                                                            isLocated = locateTargetNorm != null && entry.remotePath.trimEnd('/') == locateTargetNorm,
                                                            isSavedLocally = savedLocally,
                                                            fixedHeight = true,
                                                            thumbInfo = if (canThumb) remoteThumbProvider(entry) else null,
                                                            onClick = { runIfActive { onRemoteEntryClick(entry) } },
                                                            onLongClick = { runIfActive { onRemoteEntryLongClick(entry) } }
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        !isDualPane && viewLayoutMode == ViewLayoutMode.WATERFALL -> {
                            val scrollKey = "remote|${mode.peer.id}|${mode.remotePath}|waterfall"
                            key(scrollKey) {
                                val saved = scrollPositions[scrollKey] ?: (0 to 0)
                                val staggeredState = rememberLazyStaggeredGridState(saved.first, saved.second)
                                DisposableEffect(scrollKey) {
                                    onDispose {
                                        scrollPositions[scrollKey] = staggeredState.firstVisibleItemIndex to staggeredState.firstVisibleItemScrollOffset
                                    }
                                }
                                LaunchedEffect(locateTargetNorm, pane.locatePulseToken, entries.size) {
                                    val target = locateTargetNorm ?: return@LaunchedEffect
                                    val idx = entries.indexOfFirst { it.remotePath.trimEnd('/') == target }
                                    if (idx >= 0) {
                                        staggeredState.animateScrollToItem((idx - waterfallColumns).coerceAtLeast(0))
                                    }
                                }
                                LazyVerticalStaggeredGrid(
                                    state = staggeredState,
                                    columns = StaggeredGridCells.Fixed(waterfallColumns.coerceIn(2, 5)),
                                    contentPadding = PaddingValues(start = 3.dp, end = 3.dp, top = 3.dp, bottom = 84.dp),
                                    verticalItemSpacing = 3.dp,
                                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .then(pinchWaterfallModifier)
                                        .dragRangeSelect(
                                            staggeredState = staggeredState,
                                            itemKeys = entries.map { it.remotePath },
                                            selectedKeys = pane.selectedKeys,
                                            enabled = true,
                                            onSelectionChange = onSelectKeys
                                        )
                                ) {
                                    items(entries, key = { it.remotePath }) { entry ->
                                        val savedLocally = !entry.isDirectory && isRemoteEntrySaved(entry)
                                        val canThumb = entry.isImage || entry.isVideo || (savedLocally && entry.extension == "apk")
                                        RemoteWaterfallCard(
                                            entry = entry,
                                            selected = entry.remotePath in pane.selectedKeys,
                                            isLocated = locateTargetNorm != null && entry.remotePath.trimEnd('/') == locateTargetNorm,
                                            isSavedLocally = savedLocally,
                                            thumbInfo = if (canThumb) remoteThumbProvider(entry) else null,
                                            onClick = { runIfActive { onRemoteEntryClick(entry) } },
                                            onLongClick = { runIfActive { onRemoteEntryLongClick(entry) } }
                                        )
                                    }
                                }
                            }
                        }
                        !isDualPane && viewLayoutMode == ViewLayoutMode.GRID -> {
                            val scrollKey = "remote|${mode.peer.id}|${mode.remotePath}|grid"
                            key(scrollKey) {
                                val saved = scrollPositions[scrollKey] ?: (0 to 0)
                                val gridState = rememberLazyGridState(saved.first, saved.second)
                                DisposableEffect(scrollKey) {
                                    onDispose {
                                        scrollPositions[scrollKey] = gridState.firstVisibleItemIndex to gridState.firstVisibleItemScrollOffset
                                    }
                                }
                                LaunchedEffect(locateTargetNorm, pane.locatePulseToken, flatEntries.size) {
                                    val target = locateTargetNorm ?: return@LaunchedEffect
                                    val idx = flatEntries.indexOfFirst { e ->
                                        e is GroupedRenderEntry.Item && e.itemKey.trimEnd('/') == target
                                    }
                                    if (idx >= 0) {
                                        val vis = gridState.layoutInfo.visibleItemsInfo.size.takeIf { it > 0 } ?: (gridColumns * 3)
                                        gridState.animateScrollToItem((idx - vis / 2).coerceAtLeast(0))
                                    }
                                }
                                LazyVerticalGrid(
                                    state = gridState,
                                    columns = GridCells.Fixed(gridColumns),
                                    contentPadding = PaddingValues(start = if (gridColumns >= 5) 6.dp else 10.dp, end = if (gridColumns >= 5) 6.dp else 10.dp, top = if (gridColumns >= 5) 6.dp else 10.dp, bottom = 84.dp),
                                    verticalArrangement = Arrangement.spacedBy(if (gridColumns >= 5) 6.dp else 10.dp),
                                    horizontalArrangement = Arrangement.spacedBy(if (gridColumns >= 5) 6.dp else 10.dp),
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .then(pinchGridModifier)
                                        .dragRangeSelect(
                                            gridState = gridState,
                                            itemKeys = flatEntries.map { it.renderKey },
                                            selectedKeys = pane.selectedKeys,
                                            enabled = true,
                                            onSelectionChange = filterHeaderKeys
                                        )
                                ) {
                                    items(
                                        items = flatEntries,
                                        key = { it.renderKey },
                                        span = { entry ->
                                            if (entry is GroupedRenderEntry.Header) GridItemSpan(maxLineSpan)
                                            else GridItemSpan(1)
                                        }
                                    ) { itemEntry ->
                                        when (itemEntry) {
                                            is GroupedRenderEntry.Header -> {
                                                FileGroupHeaderRow(
                                                    title = itemEntry.title,
                                                    count = itemEntry.count,
                                                    collapsed = itemEntry.collapsed,
                                                    allSelected = itemEntry.allSelected,
                                                    compact = false,
                                                    onToggleCollapse = { runIfActive { onToggleGroupCollapsed(itemEntry.groupId) } },
                                                    onToggleSelectGroup = { runIfActive { onToggleGroupSelection(itemEntry.itemKeys) } }
                                                )
                                            }
                                            is GroupedRenderEntry.Item -> {
                                                val entry = itemEntry.value
                                                val savedLocally = !entry.isDirectory && isRemoteEntrySaved(entry)
                                                val canThumb = entry.isImage || entry.isVideo || (savedLocally && entry.extension == "apk")
                                                RemoteFileGridTile(
                                                    entry = entry,
                                                    columns = gridColumns,
                                                    selected = entry.remotePath in pane.selectedKeys,
                                                    isLocated = locateTargetNorm != null && entry.remotePath.trimEnd('/') == locateTargetNorm,
                                                    isSavedLocally = savedLocally,
                                                    thumbInfo = if (canThumb) remoteThumbProvider(entry) else null,
                                                    onClick = { runIfActive { onRemoteEntryClick(entry) } },
                                                    onLongClick = { runIfActive { onRemoteEntryLongClick(entry) } }
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        else -> {
                            val scrollKey = "remote|${mode.peer.id}|${mode.remotePath}|list"
                            key(scrollKey) {
                                val saved = scrollPositions[scrollKey] ?: (0 to 0)
                                val listState = rememberLazyListState(saved.first, saved.second)
                                DisposableEffect(scrollKey) {
                                    onDispose {
                                        scrollPositions[scrollKey] = listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset
                                    }
                                }
                                LaunchedEffect(locateTargetNorm, pane.locatePulseToken, flatEntries.size) {
                                    val target = locateTargetNorm ?: return@LaunchedEffect
                                    val idx = flatEntries.indexOfFirst { e ->
                                        e is GroupedRenderEntry.Item && e.itemKey.trimEnd('/') == target
                                    }
                                    if (idx >= 0) {
                                        val vis = listState.layoutInfo.visibleItemsInfo.size.takeIf { it > 0 } ?: 8
                                        listState.animateScrollToItem((idx - vis / 2).coerceAtLeast(0))
                                    }
                                }
                                val maxRemoteBytes = remember(entries, isShowingRemoteRecursive) {
                                    if (!isShowingRemoteRecursive) {
                                        entries.maxOfOrNull { if (it.isDirectory) 0L else it.sizeBytes }?.coerceAtLeast(1L) ?: 1L
                                    } else 0L
                                }
                                LazyColumn(
                                    state = listState,
                                    contentPadding = PaddingValues(
                                        horizontal = if (isDualPane) 4.dp else 10.dp,
                                        vertical = 4.dp
                                    ),
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .dragRangeSelect(
                                            listState = listState,
                                            itemKeys = flatEntries.map { it.renderKey },
                                            selectedKeys = pane.selectedKeys,
                                            enabled = !isDualPane || isActive,
                                            onSelectionChange = filterHeaderKeys
                                        )
                                ) {
                                    items(flatEntries, key = { it.renderKey }) { itemEntry ->
                                        when (itemEntry) {
                                            is GroupedRenderEntry.Header -> {
                                                FileGroupHeaderRow(
                                                    title = itemEntry.title,
                                                    count = itemEntry.count,
                                                    collapsed = itemEntry.collapsed,
                                                    allSelected = itemEntry.allSelected,
                                                    compact = isDualPane,
                                                    onToggleCollapse = { runIfActive { onToggleGroupCollapsed(itemEntry.groupId) } },
                                                    onToggleSelectGroup = { runIfActive { onToggleGroupSelection(itemEntry.itemKeys) } }
                                                )
                                            }
                                            is GroupedRenderEntry.Item -> {
                                                val entry = itemEntry.value
                                                val savedLocally = !entry.isDirectory && isRemoteEntrySaved(entry)
                                                val canThumb = entry.isImage || entry.isVideo || (savedLocally && entry.extension == "apk")
                                                val shareRatio = if (!entry.isDirectory && maxRemoteBytes > 0L && entry.sizeBytes > 0L) {
                                                    (entry.sizeBytes.toFloat() / maxRemoteBytes.toFloat()).coerceIn(0.02f, 1f)
                                                } else 0f
                                                RemoteEntryRow(
                                                    entry = entry,
                                                    compact = isDualPane,
                                                    selected = entry.remotePath in pane.selectedKeys,
                                                    isLocated = locateTargetNorm != null && entry.remotePath.trimEnd('/') == locateTargetNorm,
                                                    sizeShareRatio = shareRatio,
                                                    showParentPath = isShowingRemoteRecursive,
                                                    isSavedLocally = savedLocally,
                                                    diffBadge = diffBadges[entry.remotePath],
                                                    thumbInfo = if (canThumb) remoteThumbProvider(entry) else null,
                                                    onClick = { runIfActive { onRemoteEntryClick(entry) } },
                                                    onLongClick = { runIfActive { onRemoteEntryLongClick(entry) } },
                                                    onLocateInFolder = if (isShowingRemoteRecursive && onLocateRemoteResult != null) {
                                                        { runIfActive { onLocateRemoteResult(entry) } }
                                                    } else null,
                                                    onDownload = { runIfActive { onRemoteDownload(entry) } },
                                                    onRename = { runIfActive { onRemoteRename(entry) } },
                                                    onDelete = { runIfActive { onRemoteDelete(entry) } },
                                                    onProperties = { runIfActive { onRemoteProperties(entry) } }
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
        }
    }
}

@Composable
private fun FileGroupHeaderRow(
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
private fun LocateIconCornerBadge(modifier: Modifier = Modifier) {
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
private fun LocateTargetPill(modifier: Modifier = Modifier) {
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
private fun CloudPresetsPaneContent(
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
        items(BUILTIN_CLOUD_PRESETS, key = { it.id }) { preset ->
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

@Composable
private fun CategoryFolderRow(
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

private object WaterfallVisualCache {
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
private fun CategoryFolderGridCard(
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
private fun LocalWaterfallCard(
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
            val ratio by produceState(initialValue = initialRatio, key1 = item.path) {
                if (item.aspectRatio == null && WaterfallVisualCache.peekRatio(item.path) == null && item.isImage) {
                    value = withContext(Dispatchers.IO) { WaterfallVisualCache.resolveImageRatio(item.file) }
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
            val coverFile by produceState<File?>(
                initialValue = WaterfallVisualCache.peekFolderCover(item.path),
                key1 = item.path
            ) {
                if (!WaterfallVisualCache.hasFolderCoverEntry(item.path)) {
                    value = withContext(Dispatchers.IO) { WaterfallVisualCache.resolveFolderCover(item.file) }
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
private fun RemoteHubPaneContent(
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
            items(savedPeers, key = { "saved_${it.id}" }) { peer ->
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
            items(unsavedDiscoveredPeers, key = { "lan_${it.id}" }) { peer ->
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

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun LocalFileListRow(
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
    val dirCount by produceState(
        initialValue = if (item.childCount >= 0) item.childCount else (FolderChildCountCache.peek("${item.path}|$showHidden", item.lastModified) ?: -1),
        key1 = item.path,
        key2 = item.lastModified,
        key3 = showHidden
    ) {
        if (item.isDirectory && value < 0) {
            value = withContext(Dispatchers.IO) { FolderChildCountCache.resolve(item.file, showHidden) }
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
                    val meta = if (item.isDirectory) {
                        val cntLabel = if (dirCount >= 0) "$dirCount 项" else "文件夹"
                        val sizePart = if (folderSizeBytes != null) " · ${formatFileSize(folderSizeBytes)}" else ""
                        "$cntLabel$sizePart · ${dateFmt.format(Date(item.lastModified))}"
                    } else {
                        "${formatFileSize(item.sizeBytes)} · ${dateFmt.format(Date(item.lastModified))}"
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
private fun LocalFileGridTile(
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
    val dirCount by produceState(
        initialValue = if (item.childCount >= 0) item.childCount else (FolderChildCountCache.peek("${item.path}|$showHidden", item.lastModified) ?: -1),
        key1 = item.path,
        key2 = item.lastModified,
        key3 = showHidden
    ) {
        if (item.isDirectory && !dense && value < 0) {
            value = withContext(Dispatchers.IO) { FolderChildCountCache.resolve(item.file, showHidden) }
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
private fun RemoteEntryRow(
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
private fun RemoteWaterfallCard(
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
    if (thumbInfo != null && (entry.isImage || entry.isVideo)) {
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
                .crossfade(100)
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
private fun RemoteFileGridTile(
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
private fun DiffBadgePill(badge: DiffBadge) {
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
private fun ZipEntryRow(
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
