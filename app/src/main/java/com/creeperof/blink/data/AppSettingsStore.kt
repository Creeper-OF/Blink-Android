package com.creeperof.blink.data

import android.content.Context
import android.os.StatFs
import com.creeperof.blink.protocol.ClipboardSyncProtocol
import java.io.File

enum class AppThemeMode(val code: Int, val label: String) {
    SYSTEM(0, "跟随系统"),
    LIGHT(1, "浅色通透"),
    DARK(2, "深色晶透");

    companion object {
        fun fromCode(code: Int): AppThemeMode = entries.firstOrNull { it.code == code } ?: SYSTEM
    }
}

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

    var clipboardPort: Int
        get() = prefs.getInt(KEY_CLIPBOARD_PORT, ClipboardSyncProtocol.DEFAULT_PORT)
            .takeIf { it in 1..65535 } ?: ClipboardSyncProtocol.DEFAULT_PORT
        set(value) {
            if (value in 1..65535) prefs.edit().putInt(KEY_CLIPBOARD_PORT, value).apply()
        }

    var clipboardRoomKey: String
        get() = prefs.getString(KEY_CLIPBOARD_ROOM, "").orEmpty()
        set(value) { prefs.edit().putString(KEY_CLIPBOARD_ROOM, value).apply() }

    var phoneSharePort: Int
        get() = prefs.getInt(KEY_PHONE_SHARE_PORT, 52440).takeIf { it in 1..65535 } ?: 52440
        set(value) {
            if (value in 1..65535) prefs.edit().putInt(KEY_PHONE_SHARE_PORT, value).apply()
        }

    companion object {
        private const val KEY_SHOW_SYSTEM = "show_system_storage"
        private const val KEY_SHOW_HIDDEN = "show_hidden_files"
        private const val KEY_THEME_MODE = "theme_mode"
        private const val KEY_CLIPBOARD_PORT = "clipboard_port"
        private const val KEY_CLIPBOARD_ROOM = "clipboard_room_key"
        private const val KEY_PHONE_SHARE_PORT = "phone_share_port"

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
