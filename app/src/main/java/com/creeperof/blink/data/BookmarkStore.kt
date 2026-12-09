package com.creeperof.blink.data

import android.content.Context
import com.creeperof.blink.protocol.RemoteProtocol
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class FolderBookmark(
    val name: String,
    val path: String
)

data class RemoteBookmark(
    val name: String,
    val peerId: String,
    val peerName: String,
    val protocol: RemoteProtocol,
    val remotePath: String
) {
    val key: String get() = "$peerId|$remotePath"
}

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

    fun loadRemoteBookmarks(): List<RemoteBookmark> {
        val raw = prefs.getString(KEY_REMOTE_BOOKMARKS, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val peerId = obj.optString("peerId", "")
                    val remotePath = obj.optString("remotePath", "")
                    if (peerId.isNotBlank() && remotePath.isNotBlank()) {
                        val proto = runCatching {
                            RemoteProtocol.valueOf(obj.optString("protocol", RemoteProtocol.WEBDAV.name))
                        }.getOrDefault(RemoteProtocol.WEBDAV)
                        add(
                            RemoteBookmark(
                                name = obj.optString("name", remotePath.substringAfterLast('/').ifEmpty { remotePath }),
                                peerId = peerId,
                                peerName = obj.optString("peerName", peerId),
                                protocol = proto,
                                remotePath = remotePath
                            )
                        )
                    }
                }
            }
        }.getOrDefault(emptyList())
    }

    fun addRemoteBookmark(
        peerId: String,
        peerName: String,
        protocol: RemoteProtocol,
        remotePath: String,
        displayName: String? = null
    ): List<RemoteBookmark> {
        val norm = remotePath.trimEnd('/').ifEmpty { "/" }
        val fallbackName = if (norm == "/") peerName else norm.substringAfterLast('/').ifEmpty { norm }
        val name = displayName?.takeIf { it.isNotBlank() } ?: "$peerName · $fallbackName"
        val item = RemoteBookmark(
            name = name,
            peerId = peerId,
            peerName = peerName,
            protocol = protocol,
            remotePath = norm
        )
        val updated = loadRemoteBookmarks().filterNot { it.key == item.key } + item
        persistRemote(updated)
        return updated
    }

    fun removeRemoteBookmark(peerId: String, remotePath: String): List<RemoteBookmark> {
        val norm = remotePath.trimEnd('/').ifEmpty { "/" }
        val targetKey = "$peerId|$norm"
        val updated = loadRemoteBookmarks().filterNot { it.key == targetKey }
        persistRemote(updated)
        return updated
    }

    fun migrateRemotePeerId(oldPeerId: String, newPeerId: String): List<RemoteBookmark> {
        val current = loadRemoteBookmarks()
        if (oldPeerId == newPeerId || current.none { it.peerId == oldPeerId }) return current
        val updated = current
            .map { bm -> if (bm.peerId == oldPeerId) bm.copy(peerId = newPeerId) else bm }
            .distinctBy { it.key }
        persistRemote(updated)
        return updated
    }

    private fun persist(list: List<FolderBookmark>) {
        val arr = JSONArray()
        for (b in list) {
            arr.put(JSONObject().put("name", b.name).put("path", b.path))
        }
        prefs.edit().putString(KEY_BOOKMARKS, arr.toString()).apply()
    }

    private fun persistRemote(list: List<RemoteBookmark>) {
        val arr = JSONArray()
        for (b in list) {
            arr.put(
                JSONObject()
                    .put("name", b.name)
                    .put("peerId", b.peerId)
                    .put("peerName", b.peerName)
                    .put("protocol", b.protocol.name)
                    .put("remotePath", b.remotePath)
            )
        }
        prefs.edit().putString(KEY_REMOTE_BOOKMARKS, arr.toString()).apply()
    }

    companion object {
        private const val KEY_BOOKMARKS = "local_bookmarks"
        private const val KEY_REMOTE_BOOKMARKS = "remote_bookmarks"
    }
}
