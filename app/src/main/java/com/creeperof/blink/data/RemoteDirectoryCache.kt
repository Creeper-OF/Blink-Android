package com.creeperof.blink.data

import com.creeperof.blink.protocol.WebDavEntry
import java.util.LinkedHashMap
import java.util.Locale

/**
 * 128-directory bounded LRU Stale-While-Revalidate (SWR) cache for remote storage (WebDAV / SMB / SFTP / NFS):
 * - `< 4s` (`HOT_NO_NETWORK_TTL_MS`): Instant 0ms hit with zero redundant network call (e.g. rapid Back / parent bounce).
 * - `4s .. 30min` (`STALE_SERVE_MAX_AGE_MS`): Instant 0ms UI render from memory snapshot (`needsRevalidate = true`)
 *   with zero blank screen or loading spinner while silently refreshing in the background!
 */
class RemoteDirectoryCache(
    private val maxEntries: Int = 128,
    private val hotTtlMs: Long = 4_000L,
    private val staleMaxAgeMs: Long = 30L * 60_000L
) {
    data class Snapshot(
        val fetchedAtMs: Long,
        val entries: List<WebDavEntry>
    )

    data class LookupResult(
        val entries: List<WebDavEntry>,
        val needsBackgroundRevalidate: Boolean
    )

    private val lock = Any()
    private val lru = object : LinkedHashMap<String, Snapshot>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Snapshot>?): Boolean {
            return size > maxEntries
        }
    }

    private fun keyOf(peerId: String, remotePath: String): String {
        val norm = remotePath.trim().replace(MULTI_SLASH_REGEX, "/").let {
            if (it.isEmpty() || it == "/") "/" else it.trimEnd('/')
        }
        return "$peerId|$norm"
    }

    fun lookup(peerId: String, remotePath: String, nowMs: Long = System.currentTimeMillis()): LookupResult? {
        val key = keyOf(peerId, remotePath)
        val snap = synchronized(lock) { lru[key] } ?: return null
        val age = (nowMs - snap.fetchedAtMs).coerceAtLeast(0L)
        if (age > staleMaxAgeMs) {
            synchronized(lock) { lru.remove(key) }
            return null
        }
        return LookupResult(
            entries = snap.entries,
            needsBackgroundRevalidate = age > hotTtlMs
        )
    }

    fun put(peerId: String, remotePath: String, entries: List<WebDavEntry>, nowMs: Long = System.currentTimeMillis()) {
        val key = keyOf(peerId, remotePath)
        synchronized(lock) {
            lru[key] = Snapshot(fetchedAtMs = nowMs, entries = entries)
        }
    }

    fun invalidateDirectory(peerId: String, remotePath: String) {
        val key = keyOf(peerId, remotePath)
        synchronized(lock) {
            lru.remove(key)
        }
    }

    fun invalidatePeer(peerId: String) {
        val prefix = "$peerId|"
        synchronized(lock) {
            val iter = lru.keys.iterator()
            while (iter.hasNext()) {
                if (iter.next().startsWith(prefix)) {
                    iter.remove()
                }
            }
        }
    }

    fun clear() {
        synchronized(lock) { lru.clear() }
    }

    fun size(): Int = synchronized(lock) { lru.size }

    companion object {
        private val MULTI_SLASH_REGEX = Regex("/+")
    }
}

/**
 * Schwartzian-transform file sorter (`O(N)` key precomputation instead of `O(N log N)` lowercase
 * string allocations during TimSort), eliminating GC churn on 1,000–5,000 item folders.
 */
object FastFileSorter {

    private class KeyedItem<T>(
        val value: T,
        val isDir: Boolean,
        val lowerName: String,
        val ext: String,
        val sizeBytes: Long,
        val lastModified: Long
    )

    fun sortLocalItems(
        items: List<LocalFileItem>,
        spec: SortSpec,
        folderSizeLookup: ((LocalFileItem) -> Long?)? = null
    ): List<LocalFileItem> {
        if (items.size <= 1) return items
        val keyed = ArrayList<KeyedItem<LocalFileItem>>(items.size)
        val needSize = spec.field == SortField.SIZE
        val needType = spec.field == SortField.TYPE
        for (item in items) {
            val sz = if (needSize) {
                if (item.isDirectory) {
                    folderSizeLookup?.invoke(item) ?: FolderTreeSizeCache.peek(item.path) ?: -1L
                } else {
                    item.sizeBytes
                }
            } else item.sizeBytes
            keyed += KeyedItem(
                value = item,
                isDir = item.isDirectory,
                lowerName = item.name.lowercase(Locale.ROOT),
                ext = if (needType) item.extension else "",
                sizeBytes = sz,
                lastModified = item.lastModified
            )
        }
        sortKeyedInPlace(keyed, spec)
        return keyed.map { it.value }
    }

    fun sortRemoteEntries(
        entries: List<WebDavEntry>,
        spec: SortSpec
    ): List<WebDavEntry> {
        if (entries.size <= 1) return entries
        val keyed = ArrayList<KeyedItem<WebDavEntry>>(entries.size)
        val needType = spec.field == SortField.TYPE
        for (entry in entries) {
            keyed += KeyedItem(
                value = entry,
                isDir = entry.isDirectory,
                lowerName = entry.name.lowercase(Locale.ROOT),
                ext = if (needType) entry.extension else "",
                sizeBytes = entry.sizeBytes,
                lastModified = entry.lastModified
            )
        }
        sortKeyedInPlace(keyed, spec)
        return keyed.map { it.value }
    }

    private fun <T> sortKeyedInPlace(list: ArrayList<KeyedItem<T>>, spec: SortSpec) {
        val sign = if (spec.ascending) 1 else -1
        list.sortWith { a, b ->
            // Folders always precede files
            if (a.isDir != b.isDir) {
                return@sortWith if (a.isDir) -1 else 1
            }
            val rawCmp = when (spec.field) {
                SortField.NAME -> a.lowerName.compareTo(b.lowerName)
                SortField.SIZE -> {
                    val c = a.sizeBytes.compareTo(b.sizeBytes)
                    if (c != 0) c else a.lowerName.compareTo(b.lowerName)
                }
                SortField.TIME -> {
                    val c = a.lastModified.compareTo(b.lastModified)
                    if (c != 0) c else a.lowerName.compareTo(b.lowerName)
                }
                SortField.TYPE -> {
                    val c = a.ext.compareTo(b.ext)
                    if (c != 0) c else a.lowerName.compareTo(b.lowerName)
                }
            }
            rawCmp * sign
        }
    }
}
