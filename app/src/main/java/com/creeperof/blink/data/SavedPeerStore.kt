package com.creeperof.blink.data

import android.content.Context
import com.creeperof.blink.protocol.LanPeer
import com.creeperof.blink.protocol.PeerCredentials
import com.creeperof.blink.protocol.RemoteProtocol
import org.json.JSONArray
import org.json.JSONObject

/**
 * Persists user-added remote storages (manual SFTP/WebDAV + explicitly saved LAN Blink PCs).
 *
 * Ordering policy:
 *  - Only explicitly saved peers appear in the side drawer.
 *  - Manually added SFTP / third-party WebDAV storages have higher default priority than LAN-added hosts.
 *  - Users can long-press to reorder (move up / move down / pin to top), and the custom order is preserved.
 */
class SavedPeerStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("blink_peers", Context.MODE_PRIVATE)

    fun loadSavedPeers(): List<LanPeer> {
        val raw = prefs.getString(KEY_SAVED_PEERS, null)
            ?: prefs.getString(KEY_LEGACY_MANUAL_PEERS, null)
            ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val protoName = obj.optString("protocol", RemoteProtocol.WEBDAV.name)
                    val protocol = runCatching { RemoteProtocol.valueOf(protoName) }
                        .getOrDefault(RemoteProtocol.WEBDAV)
                    add(
                        LanPeer(
                            deviceName = obj.optString("deviceName", "Blink-PC"),
                            ip = obj.getString("ip"),
                            port = obj.optInt("port", if (protocol == RemoteProtocol.SFTP) 22 else 52440),
                            requireAuth = obj.optBoolean("requireAuth", true),
                            webDavEnabled = protocol == RemoteProtocol.WEBDAV,
                            sftpEnabled = protocol == RemoteProtocol.SFTP,
                            sftpPort = if (protocol == RemoteProtocol.SFTP) obj.optInt("port", 22) else 2222,
                            useHttps = obj.optBoolean("useHttps", false),
                            isManual = obj.optBoolean("isManual", true),
                            protocol = protocol,
                            basePath = obj.optString("basePath", "")
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    fun savePeer(peer: LanPeer): List<LanPeer> {
        val current = loadSavedPeers().filterNot { it.id == peer.id }.toMutableList()
        val updated = insertWithPriority(current, peer)
        persistSavedPeers(updated)
        return updated
    }

    fun removePeer(peerId: String): List<LanPeer> {
        val updated = loadSavedPeers().filterNot { it.id == peerId }
        persistSavedPeers(updated)
        return updated
    }

    fun movePeer(peerId: String, delta: Int): List<LanPeer> {
        val list = loadSavedPeers().toMutableList()
        val idx = list.indexOfFirst { it.id == peerId }
        if (idx < 0) return list
        val targetIdx = (idx + delta).coerceIn(0, list.lastIndex)
        if (idx == targetIdx) return list
        val item = list.removeAt(idx)
        list.add(targetIdx, item)
        persistSavedPeers(list)
        return list
    }

    fun pinPeerToTop(peerId: String): List<LanPeer> {
        val list = loadSavedPeers().toMutableList()
        val idx = list.indexOfFirst { it.id == peerId }
        if (idx <= 0) return list
        val item = list.removeAt(idx)
        list.add(0, item)
        persistSavedPeers(list)
        return list
    }

    fun getCredentials(peerId: String): PeerCredentials? {
        val raw = prefs.getString("$KEY_CRED_PREFIX$peerId", null) ?: return null
        return runCatching {
            val obj = JSONObject(raw)
            PeerCredentials(
                username = obj.optString("username", "blink"),
                password = obj.optString("password", "")
            )
        }.getOrNull()
    }

    fun saveCredentials(peerId: String, credentials: PeerCredentials) {
        val obj = JSONObject()
            .put("username", credentials.username)
            .put("password", credentials.password)
        prefs.edit().putString("$KEY_CRED_PREFIX$peerId", obj.toString()).apply()
    }

    private fun persistSavedPeers(peers: List<LanPeer>) {
        val arr = JSONArray()
        for (p in peers) {
            arr.put(
                JSONObject()
                    .put("deviceName", p.deviceName)
                    .put("ip", p.ip)
                    .put("port", p.port)
                    .put("requireAuth", p.requireAuth)
                    .put("useHttps", p.useHttps)
                    .put("isManual", p.isManual)
                    .put("protocol", p.protocol.name)
                    .put("basePath", p.basePath)
            )
        }
        prefs.edit().putString(KEY_SAVED_PEERS, arr.toString()).apply()
    }

    companion object {
        private const val KEY_SAVED_PEERS = "saved_peers_v2"
        private const val KEY_LEGACY_MANUAL_PEERS = "manual_peers"
        private const val KEY_CRED_PREFIX = "cred_"

        /**
         * Pure-logic priority insertion:
         * Manually added SFTP / WebDAV entries are inserted before LAN-added hosts,
         * while preserving existing user-reordered positions within each group.
         */
        fun insertWithPriority(existing: List<LanPeer>, incoming: LanPeer): List<LanPeer> {
            val list = existing.filterNot { it.id == incoming.id }.toMutableList()
            if (incoming.isManual) {
                val firstLanIdx = list.indexOfFirst { !it.isManual }
                if (firstLanIdx < 0) list.add(incoming) else list.add(firstLanIdx, incoming)
            } else {
                list.add(incoming)
            }
            return list
        }
    }
}
