package com.creeperof.blink.data

import android.content.Context
import com.creeperof.blink.protocol.WebDavEntry
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

data class SavedRemoteRecord(
    val remoteKey: String,
    val localPath: String,
    val remoteSizeBytes: Long,
    val remoteLastModified: Long,
    val localSizeBytes: Long,
    val localLastModified: Long
)

/**
 * Strict identity-based registry mapping a remote file (peerId + canonical remotePath + size/mtime)
 * to its saved local File. NEVER matches by filename alone so identically named files across
 * different servers or folders can never be confused, and automatically invalidates if the local
 * copy is deleted/altered or if the remote file has changed beyond 2s RFC 1123 rounding tolerance.
 */
object RemoteSavedRegistry {
    private const val PREFS_NAME = "blink_remote_saved_registry"
    private const val KEY_RECORDS = "records_v1"
    private const val MTIME_TOLERANCE_MS = 2_000L

    private val records = ConcurrentHashMap<String, SavedRemoteRecord>()
    @Volatile private var loaded = false

    private val _version = MutableStateFlow(0L)
    val version: StateFlow<Long> = _version.asStateFlow()

    fun keyOf(peerId: String, remotePath: String): String {
        val normPath = remotePath.trimEnd('/').ifEmpty { "/" }
        return "$peerId|$normPath"
    }

    fun ensureLoaded(context: Context) {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val raw = prefs.getString(KEY_RECORDS, null)
            if (!raw.isNullOrBlank()) {
                runCatching {
                    val arr = JSONArray(raw)
                    for (i in 0 until arr.length()) {
                        val obj = arr.getJSONObject(i)
                        val key = obj.optString("remoteKey", "")
                        val localPath = obj.optString("localPath", "")
                        if (key.isNotBlank() && localPath.isNotBlank()) {
                            records[key] = SavedRemoteRecord(
                                remoteKey = key,
                                localPath = localPath,
                                remoteSizeBytes = obj.optLong("remoteSizeBytes", -1L),
                                remoteLastModified = obj.optLong("remoteLastModified", 0L),
                                localSizeBytes = obj.optLong("localSizeBytes", -1L),
                                localLastModified = obj.optLong("localLastModified", 0L)
                            )
                        }
                    }
                }
            }
            loaded = true
        }
    }

    fun recordSaved(context: Context, peerId: String, entry: WebDavEntry, localFile: File) {
        if (entry.isDirectory || !localFile.exists() || !localFile.isFile) return
        ensureLoaded(context)
        val key = keyOf(peerId, entry.remotePath)
        records[key] = SavedRemoteRecord(
            remoteKey = key,
            localPath = localFile.absolutePath,
            remoteSizeBytes = entry.sizeBytes,
            remoteLastModified = entry.lastModified,
            localSizeBytes = localFile.length(),
            localLastModified = localFile.lastModified()
        )
        persist(context)
        bumpVersion()
    }

    fun resolveValidLocalFile(context: Context, peerId: String, entry: WebDavEntry): File? {
        if (entry.isDirectory) return null
        ensureLoaded(context)
        val key = keyOf(peerId, entry.remotePath)
        val rec = records[key] ?: return null
        val valid = validateRecord(rec, entry)
        if (valid == null) {
            records.remove(key)
            persist(context)
            bumpVersion()
        }
        return valid
    }

    /**
     * Pure validation helper (also unit-tested in JVM without Android Context):
     * 1. Local file must still exist on disk and be a regular file.
     * 2. Local file length & lastModified (within 2s tolerance) must match the saved snapshot.
     * 3. Remote entry size & lastModified (within 2s RFC 1123 / Unix rounding tolerance) must match.
     */
    internal fun validateRecord(rec: SavedRemoteRecord, entry: WebDavEntry): File? {
        val local = File(rec.localPath)
        if (!local.exists() || !local.isFile) return null
        if (rec.localSizeBytes >= 0L && local.length() != rec.localSizeBytes) return null
        if (rec.localLastModified > 0L && abs(local.lastModified() - rec.localLastModified) > MTIME_TOLERANCE_MS) {
            return null
        }
        if (entry.sizeBytes > 0L && rec.remoteSizeBytes > 0L && entry.sizeBytes != rec.remoteSizeBytes) {
            return null
        }
        if (entry.lastModified > 0L && rec.remoteLastModified > 0L &&
            abs(entry.lastModified - rec.remoteLastModified) > MTIME_TOLERANCE_MS
        ) {
            return null
        }
        return local
    }

    fun migratePeerId(context: Context, oldPeerId: String, newPeerId: String) {
        if (oldPeerId == newPeerId) return
        ensureLoaded(context)
        val oldPrefix = "$oldPeerId|"
        val toMigrate = records.entries.filter { it.key.startsWith(oldPrefix) }
        if (toMigrate.isEmpty()) return
        for ((oldKey, rec) in toMigrate) {
            val suffix = oldKey.removePrefix(oldPrefix)
            val newKey = "$newPeerId|$suffix"
            records.remove(oldKey)
            records[newKey] = rec.copy(remoteKey = newKey)
        }
        persist(context)
        bumpVersion()
    }

    fun renameRemotePath(context: Context, peerId: String, oldRemotePath: String, newRemotePath: String) {
        val oldNorm = oldRemotePath.trimEnd('/').ifEmpty { "/" }
        val newNorm = newRemotePath.trimEnd('/').ifEmpty { "/" }
        if (oldNorm == newNorm) return
        ensureLoaded(context)
        val exactOldKey = "$peerId|$oldNorm"
        val dirOldPrefix = "$exactOldKey/"
        val toMove = records.entries.filter { it.key == exactOldKey || it.key.startsWith(dirOldPrefix) }
        if (toMove.isEmpty()) return
        for ((oldKey, rec) in toMove) {
            val newKey = if (oldKey == exactOldKey) {
                "$peerId|$newNorm"
            } else {
                "$peerId|$newNorm/${oldKey.removePrefix(dirOldPrefix)}"
            }
            records.remove(oldKey)
            records[newKey] = rec.copy(remoteKey = newKey)
        }
        persist(context)
        bumpVersion()
    }

    fun purgeDeletedLocalPaths(context: Context, deletedPaths: Collection<String>) {
        if (deletedPaths.isEmpty()) return
        ensureLoaded(context)
        val deletedNorm = deletedPaths.map { it.trimEnd('/') }.toSet()
        var removedAny = false
        val iter = records.entries.iterator()
        while (iter.hasNext()) {
            val lp = iter.next().value.localPath.trimEnd('/')
            val hit = lp in deletedNorm || deletedNorm.any { dir -> lp.startsWith("$dir/") }
            if (hit) {
                iter.remove()
                removedAny = true
            }
        }
        if (removedAny) {
            persist(context)
            bumpVersion()
        }
    }

    fun refreshValidation() {
        bumpVersion()
    }

    private fun bumpVersion() {
        _version.value = _version.value + 1L
    }

    private fun persist(context: Context) {
        runCatching {
            val arr = JSONArray()
            for (rec in records.values) {
                arr.put(
                    JSONObject()
                        .put("remoteKey", rec.remoteKey)
                        .put("localPath", rec.localPath)
                        .put("remoteSizeBytes", rec.remoteSizeBytes)
                        .put("remoteLastModified", rec.remoteLastModified)
                        .put("localSizeBytes", rec.localSizeBytes)
                        .put("localLastModified", rec.localLastModified)
                )
            }
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_RECORDS, arr.toString())
                .apply()
        }
    }
}
