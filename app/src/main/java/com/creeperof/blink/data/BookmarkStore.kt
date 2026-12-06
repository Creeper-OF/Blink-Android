package com.creeperof.blink.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class FolderBookmark(
    val name: String,
    val path: String
)

class BookmarkStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("blink_bookmarks", Context.MODE_PRIVATE)

    fun loadBookmarks(): List<FolderBookmark> {
        val raw = prefs.getString(KEY_BOOKMARKS, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val path = obj.optString("path", "")
                    if (path.isNotBlank()) {
                        add(
                            FolderBookmark(
                                name = obj.optString("name", File(path).name.ifEmpty { path }),
                                path = path
                            )
                        )
                    }
                }
            }
        }.getOrDefault(emptyList())
    }

    fun addBookmark(path: String, displayName: String? = null): List<FolderBookmark> {
        val norm = path.trimEnd('/').ifEmpty { "/" }
        val name = displayName?.takeIf { it.isNotBlank() } ?: File(norm).name.ifEmpty { norm }
        val updated = loadBookmarks().filterNot { it.path == norm } + FolderBookmark(name, norm)
        persist(updated)
        return updated
    }

    fun removeBookmark(path: String): List<FolderBookmark> {
        val updated = loadBookmarks().filterNot { it.path == path }
        persist(updated)
        return updated
    }

    private fun persist(list: List<FolderBookmark>) {
        val arr = JSONArray()
        for (b in list) {
            arr.put(JSONObject().put("name", b.name).put("path", b.path))
        }
        prefs.edit().putString(KEY_BOOKMARKS, arr.toString()).apply()
    }

    companion object {
        private const val KEY_BOOKMARKS = "local_bookmarks"
    }
}
