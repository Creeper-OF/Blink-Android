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
import com.creeperof.blink.data.RemoteThumbnailPrefetcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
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
private fun ObserveFastScrollIndex(indexProvider: () -> Int) {
    LaunchedEffect(Unit) {
        var lastIdx = indexProvider()
        var lastTs = System.currentTimeMillis()
        snapshotFlow(indexProvider).collect { curIdx ->
            val now = System.currentTimeMillis()
            val dt = (now - lastTs).coerceAtLeast(1L)
            if (abs(curIdx - lastIdx) >= 8 && dt <= 65L) {
                ThumbnailScrollCoordinator.notifyFastScrollTick(now)
            }
            lastIdx = curIdx
            lastTs = now
        }
    }
}

private val PREFETCH_HEADER_SENTINEL = WebDavEntry(
    name = "",
    remotePath = "",
    isDirectory = true,
    sizeBytes = 0L,
    lastModified = 0L
)

@Composable
private fun ObserveRemoteThumbnailPrefetch(
    scrollKey: String,
    orderedEntries: List<WebDavEntry>,
    viewportRangeProvider: () -> Pair<Int, Int>,
    remoteThumbProvider: (WebDavEntry) -> RemoteThumbRequest?,
    isRemoteEntrySaved: (WebDavEntry) -> Boolean
) {
    val ctx = LocalContext.current
    LaunchedEffect(scrollKey, orderedEntries) {
        if (orderedEntries.isEmpty()) return@LaunchedEffect
        snapshotFlow(viewportRangeProvider).collectLatest { (firstIdx, visCount) ->
            delay(140L)
            val candidates = RemoteThumbnailPrefetcher.selectCandidateSlice(
                entries = orderedEntries,
                firstVisibleItemIndex = firstIdx,
                visibleItemCount = visCount
            )
            if (candidates.isNotEmpty()) {
                RemoteThumbnailPrefetcher.runIdlePrefetchPass(
                    context = ctx,
                    candidates = candidates,
                    thumbProvider = remoteThumbProvider,
                    isSavedLocally = isRemoteEntrySaved
                )
            }
        }
    }
}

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
                                    ObserveFastScrollIndex { gridState.firstVisibleItemIndex }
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
                                        items(groups, key = { it.folderPath }, contentType = { "category_group" }) { group ->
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
                                    ObserveFastScrollIndex { listState.firstVisibleItemIndex }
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
                                        items(groups, key = { it.folderPath }, contentType = { "category_group" }) { group ->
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

                            val isRootSlashDir = mode is PaneMode.LocalDir && mode.path.trimEnd('/').ifEmpty { "/" } == "/"
                            // Non-blocking background size aggregation for subfolders in current LocalDir (skip / partition mounts)
                            LaunchedEffect(mode, items) {
                                if (mode is PaneMode.LocalDir && !isRootSlashDir && !isShowingRecursiveResults) {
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
                            val locateTargetNorm = pane.locateTargetKey?.let { it.trimEnd('/').ifEmpty { "/" } }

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
                                        ObserveFastScrollIndex { listState.firstVisibleItemIndex }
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
                                                items(rows.size, key = { idx -> rows[idx].firstOrNull()?.first?.path ?: "r_$idx" }, contentType = { "wf_row" }) { rowIdx ->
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
                                        ObserveFastScrollIndex { staggeredState.firstVisibleItemIndex }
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
                                            items(items, key = { it.path }, contentType = { if (it.isDirectory) "dir_wf" else "file_wf" }) { item ->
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
                                        ObserveFastScrollIndex { gridState.firstVisibleItemIndex }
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
                                                contentType = { if (it is GroupedRenderEntry.Header) "group_header" else "grid_tile" },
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
                                                                if (it == null && mode is PaneMode.LocalDir && !isRootSlashDir) FolderTreeSizeCache.requestAsync(item.file)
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
                                        ObserveFastScrollIndex { listState.firstVisibleItemIndex }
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
                                            items(flatEntries, key = { it.renderKey }, contentType = { if (it is GroupedRenderEntry.Header) "group_header" else "list_row" }) { entry ->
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
                                                                if (it == null && mode is PaneMode.LocalDir && !isRootSlashDir) FolderTreeSizeCache.requestAsync(item.file)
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

                is PaneMode.LocalZip, is PaneMode.RemoteZip -> {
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
                            val scrollKey = when (mode) {
                                is PaneMode.LocalZip -> "zip|${mode.zipPath}|${mode.innerPath}"
                                is PaneMode.RemoteZip -> "rzip|${mode.peer.id}|${mode.zipEntry.remotePath}|${mode.innerPath}"
                                else -> "zip"
                            }
                            key(scrollKey) {
                                val saved = scrollPositions[scrollKey] ?: (0 to 0)
                                val listState = rememberLazyListState(saved.first, saved.second)
                                ObserveFastScrollIndex { listState.firstVisibleItemIndex }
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
                                    items(entries, key = { it.entryPath }, contentType = { if (it.isDirectory) "zip_dir" else "zip_file" }) { entry ->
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
                    val alignedPrefetchEntries = remember(flatEntries) {
                        flatEntries.map { entry ->
                            if (entry is GroupedRenderEntry.Item) entry.value else PREFETCH_HEADER_SENTINEL
                        }
                    }
                    val locateTargetNorm = pane.locateTargetKey?.let { it.trimEnd('/').ifEmpty { "/" } }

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
                                ObserveFastScrollIndex { listState.firstVisibleItemIndex }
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
                                ObserveRemoteThumbnailPrefetch(
                                    scrollKey = scrollKey,
                                    orderedEntries = entries,
                                    viewportRangeProvider = {
                                        val rIdx = listState.firstVisibleItemIndex.coerceAtLeast(0)
                                        val visRows = listState.layoutInfo.visibleItemsInfo.size.takeIf { it > 0 } ?: 4
                                        val startItem = rows.take(rIdx).sumOf { it.size }
                                        val countItems = rows.drop(rIdx).take(visRows).sumOf { it.size }.coerceAtLeast(waterfallColumns * 2)
                                        startItem to countItems
                                    },
                                    remoteThumbProvider = remoteThumbProvider,
                                    isRemoteEntrySaved = isRemoteEntrySaved
                                )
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
                                        items(rows.size, key = { idx -> rows[idx].firstOrNull()?.first?.remotePath ?: "rr_$idx" }, contentType = { "rwf_row" }) { rowIdx ->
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
                                                    val canThumb = entry.isImage || entry.isVideo || entry.extension == "mp3" || entry.extension == "flac" || (savedLocally && entry.extension == "apk")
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
                                ObserveFastScrollIndex { staggeredState.firstVisibleItemIndex }
                                ObserveRemoteThumbnailPrefetch(
                                    scrollKey = scrollKey,
                                    orderedEntries = entries,
                                    viewportRangeProvider = {
                                        val vis = staggeredState.layoutInfo.visibleItemsInfo.size.takeIf { it > 0 } ?: (waterfallColumns * 3)
                                        staggeredState.firstVisibleItemIndex to vis
                                    },
                                    remoteThumbProvider = remoteThumbProvider,
                                    isRemoteEntrySaved = isRemoteEntrySaved
                                )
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
                                    items(entries, key = { it.remotePath }, contentType = { if (it.isDirectory) "rdir_wf" else "rfile_wf" }) { entry ->
                                        val savedLocally = !entry.isDirectory && isRemoteEntrySaved(entry)
                                        val canThumb = entry.isImage || entry.isVideo || entry.extension == "mp3" || entry.extension == "flac" || (savedLocally && entry.extension == "apk")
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
                                ObserveFastScrollIndex { gridState.firstVisibleItemIndex }
                                ObserveRemoteThumbnailPrefetch(
                                    scrollKey = scrollKey,
                                    orderedEntries = alignedPrefetchEntries,
                                    viewportRangeProvider = {
                                        val vis = gridState.layoutInfo.visibleItemsInfo.size.takeIf { it > 0 } ?: (gridColumns * 4)
                                        gridState.firstVisibleItemIndex to vis
                                    },
                                    remoteThumbProvider = remoteThumbProvider,
                                    isRemoteEntrySaved = isRemoteEntrySaved
                                )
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
                                        contentType = { if (it is GroupedRenderEntry.Header) "group_header" else "rgrid_tile" },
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
                                                val canThumb = entry.isImage || entry.isVideo || entry.extension == "mp3" || entry.extension == "flac" || (savedLocally && entry.extension == "apk")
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
                                ObserveFastScrollIndex { listState.firstVisibleItemIndex }
                                ObserveRemoteThumbnailPrefetch(
                                    scrollKey = scrollKey,
                                    orderedEntries = alignedPrefetchEntries,
                                    viewportRangeProvider = {
                                        val vis = listState.layoutInfo.visibleItemsInfo.size.takeIf { it > 0 } ?: 10
                                        listState.firstVisibleItemIndex to vis
                                    },
                                    remoteThumbProvider = remoteThumbProvider,
                                    isRemoteEntrySaved = isRemoteEntrySaved
                                )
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
                                    items(flatEntries, key = { it.renderKey }, contentType = { if (it is GroupedRenderEntry.Header) "group_header" else "list_row" }) { itemEntry ->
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
                                                val canThumb = entry.isImage || entry.isVideo || entry.extension == "mp3" || entry.extension == "flac" || (savedLocally && entry.extension == "apk")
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

