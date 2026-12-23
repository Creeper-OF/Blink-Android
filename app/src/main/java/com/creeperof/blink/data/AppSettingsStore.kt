package com.creeperof.blink.data

import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.storage.StorageManager
import com.creeperof.blink.protocol.ClipboardSyncProtocol
import com.creeperof.blink.protocol.UpdateRouteMode
import org.json.JSONObject
import java.io.File

enum class AppThemeMode(val code: Int, val label: String) {
    SYSTEM(0, "跟随系统"),
    LIGHT(1, "浅色通透"),
    DARK(2, "深色晶透");

    companion object {
        fun fromCode(code: Int): AppThemeMode = entries.firstOrNull { it.code == code } ?: SYSTEM
    }
}

enum class ViewApplyScope {
    CURRENT_ONLY,
    CURRENT_AND_SUBFOLDERS,
    GLOBAL
}

enum class WaterfallOrientation(val label: String) {
    HORIZONTAL("横向（按顺序）"),
    VERTICAL("纵向（瀑布列）")
}

data class FolderViewPrefs(
    val layoutMode: ViewLayoutMode = ViewLayoutMode.LIST,
    val gridColumns: Int = 3,
    val categoryGrouped: Boolean = true,
    val sortSpec: SortSpec = SortSpec(),
    val showHiddenFiles: Boolean = false,
    val waterfallOrientation: WaterfallOrientation = WaterfallOrientation.HORIZONTAL,
    val groupMode: FileGroupMode = FileGroupMode.NONE
)

/** Pure-Kotlin 3-tier scope resolver (exact folder > longest parent subtree > global default). */
object ViewPrefsResolver {
    fun resolve(
        scopeKey: String,
        globalDefault: FolderViewPrefs,
        exactOverrides: Map<String, FolderViewPrefs>,
        subtreeOverrides: Map<String, FolderViewPrefs>
    ): FolderViewPrefs {
        exactOverrides[scopeKey]?.let { return it }
        var bestPrefix = ""
        var bestPrefs: FolderViewPrefs? = null
        for ((prefix, prefs) in subtreeOverrides) {
            val matches = scopeKey == prefix ||
                scopeKey.startsWith("$prefix/") ||
                scopeKey.startsWith("$prefix|") ||
                (prefix.endsWith("/") && scopeKey.startsWith(prefix))
            if (matches && prefix.length >= bestPrefix.length) {
                bestPrefix = prefix
                bestPrefs = prefs
            }
        }
        return bestPrefs ?: globalDefault
    }

    fun isUnderPrefix(key: String, prefix: String): Boolean {
        return key == prefix ||
            key.startsWith("$prefix/") ||
            key.startsWith("$prefix|") ||
            (prefix.endsWith("/") && key.startsWith(prefix))
    }
}

data class ExternalStorageVolume(
    val id: String,
    val label: String,
    val path: String,
    val isUsb: Boolean,
    val spaceInfo: StorageSpaceInfo
)

data class StorageSpaceInfo(
    val usedBytes: Long,
    val totalBytes: Long
) {
    val usedRatio: Float
        get() = if (totalBytes > 0L) (usedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
}

class AppSettingsStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("blink_settings", Context.MODE_PRIVATE)

    var showSystemStorage: Boolean
        get() = prefs.getBoolean(KEY_SHOW_SYSTEM, false)
        set(value) { prefs.edit().putBoolean(KEY_SHOW_SYSTEM, value).apply() }

    var showHiddenFiles: Boolean
        get() = prefs.getBoolean(KEY_SHOW_HIDDEN, false)
        set(value) { prefs.edit().putBoolean(KEY_SHOW_HIDDEN, value).apply() }

    var themeMode: AppThemeMode
        get() = AppThemeMode.fromCode(prefs.getInt(KEY_THEME_MODE, AppThemeMode.SYSTEM.code))
        set(value) { prefs.edit().putInt(KEY_THEME_MODE, value.code).apply() }

    var viewLayoutMode: ViewLayoutMode
        get() = runCatching {
            ViewLayoutMode.valueOf(prefs.getString(KEY_VIEW_LAYOUT, ViewLayoutMode.LIST.name)!!)
        }.getOrDefault(ViewLayoutMode.LIST)
        set(value) { prefs.edit().putString(KEY_VIEW_LAYOUT, value.name).apply() }

    var gridColumns: Int
        get() = prefs.getInt(KEY_GRID_COLUMNS, 3).coerceIn(2, 6)
        set(value) { prefs.edit().putInt(KEY_GRID_COLUMNS, value.coerceIn(2, 6)).apply() }

    var waterfallColumns: Int
        get() = prefs.getInt(KEY_WATERFALL_COLUMNS, 3).coerceIn(2, 5)
        set(value) { prefs.edit().putInt(KEY_WATERFALL_COLUMNS, value.coerceIn(2, 5)).apply() }

    var waterfallOrientation: WaterfallOrientation
        get() = runCatching {
            WaterfallOrientation.valueOf(prefs.getString(KEY_WATERFALL_ORIENTATION, WaterfallOrientation.HORIZONTAL.name)!!)
        }.getOrDefault(WaterfallOrientation.HORIZONTAL)
        set(value) { prefs.edit().putString(KEY_WATERFALL_ORIENTATION, value.name).apply() }

    var categoryGrouped: Boolean
        get() = prefs.getBoolean(KEY_CATEGORY_GROUPED, true)
        set(value) { prefs.edit().putBoolean(KEY_CATEGORY_GROUPED, value).apply() }

    var groupMode: FileGroupMode
        get() = runCatching {
            FileGroupMode.valueOf(prefs.getString(KEY_GROUP_MODE, FileGroupMode.NONE.name)!!)
        }.getOrDefault(FileGroupMode.NONE)
        set(value) { prefs.edit().putString(KEY_GROUP_MODE, value.name).apply() }

    var sortSpec: SortSpec
        get() {
            val field = runCatching {
                SortField.valueOf(prefs.getString(KEY_SORT_FIELD, SortField.NAME.name)!!)
            }.getOrDefault(SortField.NAME)
            val asc = prefs.getBoolean(KEY_SORT_ASC, true)
            return SortSpec(field, asc)
        }
        set(value) {
            prefs.edit()
                .putString(KEY_SORT_FIELD, value.field.name)
                .putBoolean(KEY_SORT_ASC, value.ascending)
                .apply()
        }

    fun globalViewPrefs(): FolderViewPrefs = FolderViewPrefs(
        layoutMode = viewLayoutMode,
        gridColumns = gridColumns,
        categoryGrouped = categoryGrouped,
        sortSpec = sortSpec,
        showHiddenFiles = showHiddenFiles,
        waterfallOrientation = waterfallOrientation,
        groupMode = groupMode
    )

    @Volatile private var cachedExactOverrides: Map<String, FolderViewPrefs>? = null
    @Volatile private var cachedSubtreeOverrides: Map<String, FolderViewPrefs>? = null

    private fun getExactOverrides(): Map<String, FolderViewPrefs> =
        cachedExactOverrides ?: loadPrefsMap(KEY_EXACT_VIEW_OVERRIDES).also { cachedExactOverrides = it }

    private fun getSubtreeOverrides(): Map<String, FolderViewPrefs> =
        cachedSubtreeOverrides ?: loadPrefsMap(KEY_SUBTREE_VIEW_OVERRIDES).also { cachedSubtreeOverrides = it }

    fun resolveViewPrefs(scopeKey: String): FolderViewPrefs {
        return ViewPrefsResolver.resolve(
            scopeKey = scopeKey,
            globalDefault = globalViewPrefs(),
            exactOverrides = getExactOverrides(),
            subtreeOverrides = getSubtreeOverrides()
        )
    }

    fun applyViewPrefs(scopeKey: String, folderPrefs: FolderViewPrefs, scope: ViewApplyScope) {
        when (scope) {
            ViewApplyScope.CURRENT_ONLY -> {
                val exact = getExactOverrides().toMutableMap()
                exact[scopeKey] = folderPrefs
                cachedExactOverrides = exact
                savePrefsMap(KEY_EXACT_VIEW_OVERRIDES, exact)
            }
            ViewApplyScope.CURRENT_AND_SUBFOLDERS -> {
                val exact = getExactOverrides().toMutableMap()
                exact.keys.removeIf { ViewPrefsResolver.isUnderPrefix(it, scopeKey) }
                cachedExactOverrides = exact
                savePrefsMap(KEY_EXACT_VIEW_OVERRIDES, exact)

                val subtree = getSubtreeOverrides().toMutableMap()
                subtree.keys.removeIf { ViewPrefsResolver.isUnderPrefix(it, scopeKey) }
                subtree[scopeKey] = folderPrefs
                cachedSubtreeOverrides = subtree
                savePrefsMap(KEY_SUBTREE_VIEW_OVERRIDES, subtree)
            }
            ViewApplyScope.GLOBAL -> {
                viewLayoutMode = folderPrefs.layoutMode
                categoryGrouped = folderPrefs.categoryGrouped
                sortSpec = folderPrefs.sortSpec
                waterfallOrientation = folderPrefs.waterfallOrientation
                groupMode = folderPrefs.groupMode
                cachedExactOverrides = emptyMap()
                cachedSubtreeOverrides = emptyMap()
                prefs.edit()
                    .remove(KEY_EXACT_VIEW_OVERRIDES)
                    .remove(KEY_SUBTREE_VIEW_OVERRIDES)
                    .apply()
            }
        }
    }

    private fun loadPrefsMap(key: String): Map<String, FolderViewPrefs> {
        val raw = prefs.getString(key, null) ?: return emptyMap()
        val result = LinkedHashMap<String, FolderViewPrefs>()
        runCatching {
            val root = JSONObject(raw)
            val keys = root.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val obj = root.optJSONObject(k) ?: continue
                val layout = runCatching {
                    ViewLayoutMode.valueOf(obj.optString("layout", ViewLayoutMode.LIST.name))
                }.getOrDefault(ViewLayoutMode.LIST)
                val cols = obj.optInt("cols", 3).coerceIn(2, 6)
                val grouped = obj.optBoolean("grouped", true)
                val field = runCatching {
                    SortField.valueOf(obj.optString("sortField", SortField.NAME.name))
                }.getOrDefault(SortField.NAME)
                val asc = obj.optBoolean("sortAsc", true)
                val hidden = obj.optBoolean("hidden", false)
                val wfOrient = runCatching {
                    WaterfallOrientation.valueOf(obj.optString("wfOrient", WaterfallOrientation.HORIZONTAL.name))
                }.getOrDefault(WaterfallOrientation.HORIZONTAL)
                val gMode = runCatching {
                    FileGroupMode.valueOf(obj.optString("groupMode", FileGroupMode.NONE.name))
                }.getOrDefault(FileGroupMode.NONE)
                result[k] = FolderViewPrefs(
                    layoutMode = layout,
                    gridColumns = cols,
                    categoryGrouped = grouped,
                    sortSpec = SortSpec(field, asc),
                    showHiddenFiles = hidden,
                    waterfallOrientation = wfOrient,
                    groupMode = gMode
                )
            }
        }
        return result
    }

    private fun savePrefsMap(key: String, map: Map<String, FolderViewPrefs>) {
        val root = JSONObject()
        val trimmed = if (map.size > 200) map.entries.toList().takeLast(200) else map.entries
        for ((k, v) in trimmed) {
            root.put(
                k,
                JSONObject().apply {
                    put("layout", v.layoutMode.name)
                    put("cols", v.gridColumns)
                    put("grouped", v.categoryGrouped)
                    put("sortField", v.sortSpec.field.name)
                    put("sortAsc", v.sortSpec.ascending)
                    put("hidden", v.showHiddenFiles)
                    put("wfOrient", v.waterfallOrientation.name)
                    put("groupMode", v.groupMode.name)
                }
            )
        }
        prefs.edit().putString(key, root.toString()).apply()
    }

    var clipboardSyncEnabled: Boolean
        get() = prefs.getBoolean(KEY_CLIPBOARD_SYNC_ENABLED, false)
        set(value) { prefs.edit().putBoolean(KEY_CLIPBOARD_SYNC_ENABLED, value).apply() }

    var clipboardPort: Int
        get() = prefs.getInt(KEY_CLIPBOARD_PORT, ClipboardSyncProtocol.DEFAULT_PORT)
            .takeIf { it in 1..65535 } ?: ClipboardSyncProtocol.DEFAULT_PORT
        set(value) {
            if (value in 1..65535) prefs.edit().putInt(KEY_CLIPBOARD_PORT, value).apply()
        }

    var clipboardRoomKey: String
        get() = prefs.getString(KEY_CLIPBOARD_ROOM, "").orEmpty()
        set(value) { prefs.edit().putString(KEY_CLIPBOARD_ROOM, value).apply() }

    /**
     * Strictly on-demand (`按需开启`) edge floating ball for 1-tap / drag-drop clipboard sync.
     * Defaults to `false` until explicitly turned on by the user.
     */
    var clipboardFloatingBallEnabled: Boolean
        get() = prefs.getBoolean(KEY_CLIPBOARD_FLOATING_BALL_ENABLED, false)
        set(value) { prefs.edit().putBoolean(KEY_CLIPBOARD_FLOATING_BALL_ENABLED, value).apply() }

    var clipboardFloatingBallSideRight: Boolean
        get() = prefs.getBoolean(KEY_CLIPBOARD_FLOATING_BALL_SIDE_RIGHT, true)
        set(value) { prefs.edit().putBoolean(KEY_CLIPBOARD_FLOATING_BALL_SIDE_RIGHT, value).apply() }

    var clipboardFloatingBallYRatio: Float
        get() = prefs.getFloat(KEY_CLIPBOARD_FLOATING_BALL_Y_RATIO, 0.38f).coerceIn(0.08f, 0.88f)
        set(value) {
            prefs.edit().putFloat(KEY_CLIPBOARD_FLOATING_BALL_Y_RATIO, value.coerceIn(0.08f, 0.88f)).apply()
        }

    var homeTileOrder: List<String>
        get() = prefs.getString(KEY_HOME_TILE_ORDER, "")
            .orEmpty()
            .split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        set(value) {
            prefs.edit().putString(KEY_HOME_TILE_ORDER, value.joinToString(",")).apply()
        }

    var phoneShareEnabled: Boolean
        get() = prefs.getBoolean(KEY_PHONE_SHARE_ENABLED, false)
        set(value) { prefs.edit().putBoolean(KEY_PHONE_SHARE_ENABLED, value).apply() }

    var phoneSharePort: Int
        get() = prefs.getInt(KEY_PHONE_SHARE_PORT, 52440).takeIf { it in 1..65535 } ?: 52440
        set(value) {
            if (value in 1..65535) prefs.edit().putInt(KEY_PHONE_SHARE_PORT, value).apply()
        }

    var phoneShareReadOnly: Boolean
        get() = prefs.getBoolean(KEY_PHONE_SHARE_READ_ONLY, false)
        set(value) { prefs.edit().putBoolean(KEY_PHONE_SHARE_READ_ONLY, value).apply() }

    var phoneShareRequireAuth: Boolean
        get() = prefs.getBoolean(KEY_PHONE_SHARE_REQUIRE_AUTH, false)
        set(value) { prefs.edit().putBoolean(KEY_PHONE_SHARE_REQUIRE_AUTH, value).apply() }

    var phoneShareUsername: String
        get() = prefs.getString(KEY_PHONE_SHARE_USERNAME, "blink").orEmpty().ifBlank { "blink" }
        set(value) { prefs.edit().putString(KEY_PHONE_SHARE_USERNAME, value.ifBlank { "blink" }).apply() }

    var phoneSharePassword: String
        get() = prefs.getString(KEY_PHONE_SHARE_PASSWORD, "").orEmpty()
        set(value) { prefs.edit().putString(KEY_PHONE_SHARE_PASSWORD, value).apply() }

    var phoneShareRootPath: String
        get() {
            val saved = prefs.getString(KEY_PHONE_SHARE_ROOT_PATH, "").orEmpty().trim()
            return saved.ifEmpty { Environment.getExternalStorageDirectory().absolutePath }
        }
        set(value) { prefs.edit().putString(KEY_PHONE_SHARE_ROOT_PATH, value.trim()).apply() }

    var bootAutoStart: Boolean
        get() = prefs.getBoolean(KEY_BOOT_AUTO_START, false)
        set(value) { prefs.edit().putBoolean(KEY_BOOT_AUTO_START, value).apply() }

    var allowBackgroundResident: Boolean
        get() = prefs.getBoolean(KEY_ALLOW_BACKGROUND_RESIDENT, false)
        set(value) { prefs.edit().putBoolean(KEY_ALLOW_BACKGROUND_RESIDENT, value).apply() }

    var updateRouteMode: UpdateRouteMode
        get() = UpdateRouteMode.fromCode(prefs.getString(KEY_UPDATE_ROUTE_MODE, UpdateRouteMode.MIRROR_AUTO.code))
        set(value) { prefs.edit().putString(KEY_UPDATE_ROUTE_MODE, value.code).apply() }

    var customUpdateMirrorUrl: String
        get() = prefs.getString(KEY_CUSTOM_UPDATE_MIRROR_URL, "").orEmpty()
        set(value) { prefs.edit().putString(KEY_CUSTOM_UPDATE_MIRROR_URL, value.trim()).apply() }

    companion object {
        private const val KEY_SHOW_SYSTEM = "show_system_storage"
        private const val KEY_SHOW_HIDDEN = "show_hidden_files"
        private const val KEY_THEME_MODE = "theme_mode"
        private const val KEY_VIEW_LAYOUT = "view_layout_mode"
        private const val KEY_GRID_COLUMNS = "grid_columns"
        private const val KEY_WATERFALL_COLUMNS = "waterfall_columns"
        private const val KEY_WATERFALL_ORIENTATION = "waterfall_orientation"
        private const val KEY_CATEGORY_GROUPED = "category_grouped"
        private const val KEY_GROUP_MODE = "file_group_mode"
        private const val KEY_SORT_FIELD = "sort_field"
        private const val KEY_SORT_ASC = "sort_ascending"
        private const val KEY_EXACT_VIEW_OVERRIDES = "exact_view_overrides_v1"
        private const val KEY_SUBTREE_VIEW_OVERRIDES = "subtree_view_overrides_v1"
        private const val KEY_CLIPBOARD_SYNC_ENABLED = "clipboard_sync_enabled"
        private const val KEY_CLIPBOARD_PORT = "clipboard_port"
        private const val KEY_CLIPBOARD_ROOM = "clipboard_room_key"
        private const val KEY_CLIPBOARD_FLOATING_BALL_ENABLED = "clipboard_floating_ball_enabled"
        private const val KEY_CLIPBOARD_FLOATING_BALL_SIDE_RIGHT = "clipboard_floating_ball_side_right"
        private const val KEY_CLIPBOARD_FLOATING_BALL_Y_RATIO = "clipboard_floating_ball_y_ratio"
        private const val KEY_PHONE_SHARE_ENABLED = "phone_share_enabled"
        private const val KEY_PHONE_SHARE_PORT = "phone_share_port"
        private const val KEY_PHONE_SHARE_READ_ONLY = "phone_share_read_only"
        private const val KEY_PHONE_SHARE_REQUIRE_AUTH = "phone_share_require_auth"
        private const val KEY_PHONE_SHARE_USERNAME = "phone_share_username"
        private const val KEY_PHONE_SHARE_PASSWORD = "phone_share_password"
        private const val KEY_PHONE_SHARE_ROOT_PATH = "phone_share_root_path"
        private const val KEY_BOOT_AUTO_START = "boot_auto_start"
        private const val KEY_ALLOW_BACKGROUND_RESIDENT = "allow_background_resident"
        private const val KEY_HOME_TILE_ORDER = "home_tile_order_v1"
        private const val KEY_UPDATE_ROUTE_MODE = "update_route_mode_v1"
        private const val KEY_CUSTOM_UPDATE_MIRROR_URL = "custom_update_mirror_url_v1"

        fun queryExternalVolumes(context: Context): List<ExternalStorageVolume> {
            val found = LinkedHashMap<String, ExternalStorageVolume>()
            runCatching {
                val sm = context.getSystemService(Context.STORAGE_SERVICE) as? StorageManager
                val volumes = sm?.storageVolumes.orEmpty()
                for (vol in volumes) {
                    if (vol.isPrimary) continue
                    val dir: File? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        vol.directory
                    } else {
                        runCatching {
                            vol.javaClass.getMethod("getPathFile").invoke(vol) as? File
                        }.getOrNull()
                    }
                    if (dir != null && dir.exists() && dir.isDirectory && dir.canRead()) {
                        val abs = dir.absolutePath
                        if (abs.startsWith("/storage/emulated") || abs == "/storage/self") continue
                        val desc = runCatching { vol.getDescription(context) }.getOrNull().orEmpty().ifBlank { dir.name }
                        val isUsb = desc.contains("USB", ignoreCase = true) || desc.contains("OTG", ignoreCase = true)
                        found[abs] = ExternalStorageVolume(
                            id = "ext_${dir.name}",
                            label = desc,
                            path = abs,
                            isUsb = isUsb,
                            spaceInfo = queryStorageSpace(dir)
                        )
                    }
                }
            }
            runCatching {
                val storageRoot = File("/storage")
                storageRoot.listFiles()?.forEach { child ->
                    if (!child.isDirectory || !child.canRead()) return@forEach
                    val name = child.name
                    if (name == "emulated" || name == "self" || name.startsWith(".")) return@forEach
                    val abs = child.absolutePath
                    if (abs !in found) {
                        found[abs] = ExternalStorageVolume(
                            id = "ext_$name",
                            label = "外接存储 ($name)",
                            path = abs,
                            isUsb = false,
                            spaceInfo = queryStorageSpace(child)
                        )
                    }
                }
            }
            return found.values.toList()
        }

        fun queryStorageSpace(dir: File): StorageSpaceInfo {
            return runCatching {
                val stat = StatFs(dir.absolutePath)
                val total = stat.totalBytes
                val avail = stat.availableBytes
                StorageSpaceInfo(usedBytes = (total - avail).coerceAtLeast(0L), totalBytes = total)
            }.getOrDefault(StorageSpaceInfo(0L, 0L))
        }
    }
}
