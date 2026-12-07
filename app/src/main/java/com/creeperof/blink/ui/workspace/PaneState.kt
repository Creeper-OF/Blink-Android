package com.creeperof.blink.ui.workspace

import com.creeperof.blink.data.AppThemeMode
import com.creeperof.blink.data.ExternalStorageVolume
import com.creeperof.blink.data.CategoryFolderGroup
import com.creeperof.blink.data.FileCategory
import com.creeperof.blink.data.FolderBookmark
import com.creeperof.blink.data.RemoteBookmark
import com.creeperof.blink.data.FolderViewPrefs
import com.creeperof.blink.data.LocalFileItem
import com.creeperof.blink.data.SortSpec
import com.creeperof.blink.data.StorageSpaceInfo
import com.creeperof.blink.data.ViewLayoutMode
import com.creeperof.blink.data.ZipVirtualEntry
import com.creeperof.blink.protocol.LanPeer
import com.creeperof.blink.protocol.PeerCredentials
import com.creeperof.blink.protocol.WebDavEntry
import java.io.File

enum class PaneId {
    LEFT,
    RIGHT;

    fun opposite(): PaneId = if (this == LEFT) RIGHT else LEFT
}

sealed interface PaneMode {
    data object Home : PaneMode
    data class LocalDir(val path: String) : PaneMode
    data class LocalCategory(val category: FileCategory) : PaneMode
    data class LocalZip(val zipPath: String, val innerPath: String = "") : PaneMode
    data object RemoteHub : PaneMode
    data class RemoteDir(val peer: LanPeer, val remotePath: String, val fromHub: Boolean = false) : PaneMode
    data object CloudPlaceholder : PaneMode
}

enum class ClipboardOp {
    COPY,
    MOVE
}

data class PendingClipboard(
    val files: List<File> = emptyList(),
    val op: ClipboardOp,
    val remotePeer: LanPeer? = null,
    val remoteEntries: List<WebDavEntry> = emptyList(),
    val remoteCredentials: PeerCredentials? = null
) {
    val isRemote: Boolean get() = remotePeer != null && remoteEntries.isNotEmpty()
    val itemCount: Int get() = if (isRemote) remoteEntries.size else files.size
    val summaryLabel: String
        get() = if (isRemote) {
            "远端(${remotePeer?.deviceName ?: "远端"}) ${remoteEntries.size} 项"
        } else {
            "${files.size} 项"
        }
}

data class PaneState(
    val mode: PaneMode = PaneMode.Home,
    val localItems: List<LocalFileItem> = emptyList(),
    val categoryGroups: List<CategoryFolderGroup> = emptyList(),
    val openedCategoryFolderPath: String? = null,
    val remoteEntries: List<WebDavEntry> = emptyList(),
    val zipEntries: List<ZipVirtualEntry> = emptyList(),
    val selectedKeys: Set<String> = emptySet(),
    val isLoading: Boolean = false,
    val error: String? = null,
    val needsAuth: Boolean = false,
    val credentials: PeerCredentials? = null,
    val viewPrefs: FolderViewPrefs = FolderViewPrefs()
) {
    val viewScopeKey: String
        get() = when (val m = mode) {
            is PaneMode.LocalDir -> "local:${m.path.trimEnd('/').ifEmpty { "/" }}"
            is PaneMode.LocalCategory -> {
                val folder = openedCategoryFolderPath
                if (folder != null) "cat:${m.category.name}|$folder" else "cat:${m.category.name}"
            }
            is PaneMode.RemoteDir -> "remote:${m.peer.id}:${m.remotePath.trimEnd('/').ifEmpty { "/" }}"
            else -> "global"
        }
    val isSelectionMode: Boolean get() = selectedKeys.isNotEmpty()

    val headerTitle: String
        get() = when (val m = mode) {
            PaneMode.Home -> "主页"
            is PaneMode.LocalDir -> m.path
            is PaneMode.LocalCategory -> {
                val folder = openedCategoryFolderPath
                if (folder != null) {
                    "${m.category.label} · ${File(folder).name.ifEmpty { folder }}"
                } else {
                    m.category.label
                }
            }
            is PaneMode.LocalZip -> {
                val zipName = File(m.zipPath).name
                if (m.innerPath.isBlank()) "ZIP · $zipName" else "$zipName · /${m.innerPath}"
            }
            PaneMode.RemoteHub -> "远端存储"
            is PaneMode.RemoteDir -> "${m.peer.deviceName} · ${m.remotePath}"
            PaneMode.CloudPlaceholder -> "云服务"
        }

    /**
     * Every non-Home mode can step up:
     * - LocalDir steps /storage/emulated/0 -> /storage/emulated -> /storage -> / -> Home
     * - RemoteDir steps /a/b -> /a -> / -> Home
     */
    val canStepUp: Boolean
        get() = mode != PaneMode.Home
}

data class WorkspaceUiState(
    val isDualPane: Boolean = false,
    val isDiffMode: Boolean = false,
    val homeTileOrder: List<String> = emptyList(),
    val activePane: PaneId = PaneId.LEFT,
    val leftPane: PaneState = PaneState(),
    val rightPane: PaneState = PaneState(),
    val showSystemStorage: Boolean = false,
    val showHiddenFiles: Boolean = false,
    val themeMode: AppThemeMode = AppThemeMode.SYSTEM,
    val viewLayoutMode: ViewLayoutMode = ViewLayoutMode.LIST,
    val gridColumns: Int = 3,
    val waterfallColumns: Int = 3,
    val categoryGrouped: Boolean = true,
    val sortSpec: SortSpec = SortSpec(),
    val searchQuery: String = "",
    val searchRecursive: Boolean = false,
    val recursiveSearchResults: List<LocalFileItem>? = null,
    val remoteRecursiveSearchResults: List<WebDavEntry>? = null,
    val bookmarks: List<FolderBookmark> = emptyList(),
    val remoteBookmarks: List<RemoteBookmark> = emptyList(),
    val storageSpace: StorageSpaceInfo = StorageSpaceInfo(0L, 0L),
    val externalVolumes: List<ExternalStorageVolume> = emptyList(),
    val savedPeers: List<LanPeer> = emptyList(),
    val discoveredPeers: List<LanPeer> = emptyList(),
    val isScanningPeers: Boolean = false,
    val clipboard: PendingClipboard? = null,
    val message: String? = null
) {
    val activePaneState: PaneState
        get() = pane(activePane)

    val otherPaneState: PaneState
        get() = pane(activePane.opposite())

    fun pane(id: PaneId): PaneState = if (id == PaneId.LEFT) leftPane else rightPane

    val unsavedDiscoveredPeers: List<LanPeer>
        get() {
            val savedIds = savedPeers.map { it.id }.toSet()
            return discoveredPeers.filterNot { it.id in savedIds }
        }
}

/**
 * Steps one real filesystem level up:
 *   /storage/emulated/0 -> /storage/emulated -> /storage -> / -> null (caller returns to Home).
 */
fun stepUpLocalPath(path: String): String? {
    val normalized = path.trimEnd('/').ifEmpty { "/" }
    if (normalized == "/") return null
    val idx = normalized.lastIndexOf('/')
    return if (idx <= 0) "/" else normalized.substring(0, idx)
}

enum class DiffBadge(val label: String) {
    ONLY_HERE("独有"),
    NEWER("较新")
}

fun computePaneDiffBadges(thisPane: PaneState, otherPane: PaneState): Map<String, DiffBadge> {
    val otherMap: Map<String, Pair<Long, Long>> = when (otherPane.mode) {
        is PaneMode.LocalDir, is PaneMode.LocalCategory ->
            otherPane.localItems.associate { it.name.lowercase() to (it.lastModified to it.sizeBytes) }
        is PaneMode.RemoteDir ->
            otherPane.remoteEntries.associate { it.name.lowercase() to (it.lastModified to it.sizeBytes) }
        else -> return emptyMap()
    }
    val result = HashMap<String, DiffBadge>()
    when (thisPane.mode) {
        is PaneMode.LocalDir, is PaneMode.LocalCategory -> {
            for (item in thisPane.localItems) {
                val peer = otherMap[item.name.lowercase()]
                if (peer == null) {
                    result[item.path] = DiffBadge.ONLY_HERE
                } else if (!item.isDirectory && item.lastModified > peer.first + 2000L && peer.first > 0L) {
                    result[item.path] = DiffBadge.NEWER
                }
            }
        }
        is PaneMode.RemoteDir -> {
            for (entry in thisPane.remoteEntries) {
                val peer = otherMap[entry.name.lowercase()]
                if (peer == null) {
                    result[entry.remotePath] = DiffBadge.ONLY_HERE
                } else if (!entry.isDirectory && entry.lastModified > peer.first + 2000L && peer.first > 0L) {
                    result[entry.remotePath] = DiffBadge.NEWER
                }
            }
        }
        else -> Unit
    }
    return result
}
