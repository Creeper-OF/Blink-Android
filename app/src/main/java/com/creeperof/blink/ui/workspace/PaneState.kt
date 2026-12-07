package com.creeperof.blink.ui.workspace

import com.creeperof.blink.data.AppThemeMode
import com.creeperof.blink.data.CategoryFolderGroup
import com.creeperof.blink.data.FileCategory
import com.creeperof.blink.data.FolderBookmark
import com.creeperof.blink.data.FolderViewPrefs
import com.creeperof.blink.data.LocalFileItem
import com.creeperof.blink.data.SortSpec
import com.creeperof.blink.data.StorageSpaceInfo
import com.creeperof.blink.data.ViewLayoutMode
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
    data object RemoteHub : PaneMode
    data class RemoteDir(val peer: LanPeer, val remotePath: String, val fromHub: Boolean = false) : PaneMode
    data object CloudPlaceholder : PaneMode
}

enum class ClipboardOp {
    COPY,
    MOVE
}

data class PendingClipboard(
    val files: List<File>,
    val op: ClipboardOp
)

data class PaneState(
    val mode: PaneMode = PaneMode.Home,
    val localItems: List<LocalFileItem> = emptyList(),
    val categoryGroups: List<CategoryFolderGroup> = emptyList(),
    val openedCategoryFolderPath: String? = null,
    val remoteEntries: List<WebDavEntry> = emptyList(),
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
    val activePane: PaneId = PaneId.LEFT,
    val leftPane: PaneState = PaneState(),
    val rightPane: PaneState = PaneState(),
    val showSystemStorage: Boolean = false,
    val showHiddenFiles: Boolean = false,
    val themeMode: AppThemeMode = AppThemeMode.SYSTEM,
    val viewLayoutMode: ViewLayoutMode = ViewLayoutMode.LIST,
    val gridColumns: Int = 3,
    val categoryGrouped: Boolean = true,
    val sortSpec: SortSpec = SortSpec(),
    val searchQuery: String = "",
    val searchRecursive: Boolean = false,
    val recursiveSearchResults: List<LocalFileItem>? = null,
    val bookmarks: List<FolderBookmark> = emptyList(),
    val storageSpace: StorageSpaceInfo = StorageSpaceInfo(0L, 0L),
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
