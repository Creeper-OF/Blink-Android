package com.creeperof.blink.data

import android.content.Context
import com.creeperof.blink.protocol.LanPeer
import com.creeperof.blink.protocol.PeerCredentials
import org.json.JSONArray
import org.json.JSONObject

class SavedPeerStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("blink_peers", Context.MODE_PRIVATE)

    fun loadManualPeers(): List<LanPeer> {
        val raw = prefs.getString(KEY_MANUAL_PEERS, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    add(
                        LanPeer(
                            deviceName = obj.optString("deviceName", "Blink-PC"),
                            ip = obj.getString("ip"),
                            port = obj.optInt("port", 52440),
                            requireAuth = obj.optBoolean("requireAuth", true),
                            webDavEnabled = true,
                            useHttps = obj.optBoolean("useHttps", false),
                            isManual = true
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    fun saveManualPeer(peer: LanPeer) {
        val list = loadManualPeers().filterNot { it.id == peer.id } + peer.copy(isManual = true)
        persistManualPeers(list)
    }

    fun removeManualPeer(peerId: String) {
        val list = loadManualPeers().filterNot { it.id == peerId }
        persistManualPeers(list)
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

    private fun persistManualPeers(peers: List<LanPeer>) {
        val arr = JSONArray()
        for (p in peers) {
            arr.put(
                JSONObject()
                    .put("deviceName", p.deviceName)
                    .put("ip", p.ip)
                    .put("port", p.port)
                    .put("requireAuth", p.requireAuth)
                    .put("useHttps", p.useHttps)
            )
        }
        prefs.edit().putString(KEY_MANUAL_PEERS, arr.toString()).apply()
    }

    companion object {
        private const val KEY_MANUAL_PEERS = "manual_peers"
        private const val KEY_CRED_PREFIX = "cred_"
    }
}
