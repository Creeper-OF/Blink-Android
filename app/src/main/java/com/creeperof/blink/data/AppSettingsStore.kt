package com.creeperof.blink.data

import android.content.Context
import android.os.StatFs
import java.io.File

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

    companion object {
        private const val KEY_SHOW_SYSTEM = "show_system_storage"
        private const val KEY_SHOW_HIDDEN = "show_hidden_files"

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
