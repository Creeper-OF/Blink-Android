package com.creeperof.blink.data

import android.content.Context
import com.creeperof.blink.protocol.LanPeer
import com.creeperof.blink.protocol.PeerCredentials
import com.creeperof.blink.protocol.RemoteProtocol
import org.json.JSONArray
import org.json.JSONObject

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
                    val protocol = runCatching { RemoteProtocol.valueOf(protoName) }.getOrNull() ?: continue
                    val defaultPort = when (protocol) {
                        RemoteProtocol.WEBDAV -> 52440
                        RemoteProtocol.SFTP -> 22
                        RemoteProtocol.SMB -> 445
                        RemoteProtocol.NFS -> 2049
                    }
                    add(
                        LanPeer(
                            deviceName = obj.optString("deviceName", "Blink-PC"),
                            ip = obj.getString("ip"),
                            port = obj.optInt("port", defaultPort),
                            requireAuth = obj.optBoolean("requireAuth", protocol != RemoteProtocol.NFS),
                            webDavEnabled = protocol == RemoteProtocol.WEBDAV,
                            sftpEnabled = protocol == RemoteProtocol.SFTP,
                            sftpPort = if (protocol == RemoteProtocol.SFTP) obj.optInt("port", 22) else 2222,
                            useHttps = obj.optBoolean("useHttps", false),
                            isManual = obj.optBoolean("isManual", true),
                            protocol = protocol,
                            basePath = obj.optString("basePath", ""),
                            deviceId = obj.optString("deviceId", ""),
                            allowSelfSigned = obj.optBoolean("allowSelfSigned", false)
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

    fun replacePeerInPlace(oldPeerId: String, updatedPeer: LanPeer): List<LanPeer> {
        val list = loadSavedPeers().toMutableList()
        val idx = list.indexOfFirst { it.id == oldPeerId }
        if (idx >= 0) {
            list[idx] = updatedPeer
            val deduped = list.distinctBy { it.id }
            persistSavedPeers(deduped)
            return deduped
        }
        return savePeer(updatedPeer)
    }

    fun persistAllPeers(peers: List<LanPeer>): List<LanPeer> {
        val deduped = peers.distinctBy { it.id }
        persistSavedPeers(deduped)
        return deduped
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
        val prefKey = "$KEY_CRED_PREFIX$peerId"
        val stored = prefs.getString(prefKey, null) ?: return null
        val wasEncrypted = CredentialVault.isEncryptedPayload(stored)
        val plainJson = if (wasEncrypted) {
            CredentialVault.decrypt(stored) ?: return null
        } else {
            stored
        }
        val parsed = parseCredentialsJson(plainJson) ?: return null
        if (!wasEncrypted) {
            runCatching {
                prefs.edit().putString(prefKey, CredentialVault.encrypt(plainJson)).apply()
            }
        }
        return parsed
    }

    fun saveCredentials(peerId: String, credentials: PeerCredentials) {
        val plainJson = serializeCredentialsJson(credentials)
        val encrypted = runCatching { CredentialVault.encrypt(plainJson) }.getOrDefault(plainJson)
        prefs.edit().putString("$KEY_CRED_PREFIX$peerId", encrypted).apply()
    }

    fun removeCredentials(peerId: String) {
        prefs.edit().remove("$KEY_CRED_PREFIX$peerId").apply()
    }

    fun migrateCredentials(oldPeerId: String, newPeerId: String) {
        if (oldPeerId == newPeerId) return
        val existingRaw = prefs.getString("$KEY_CRED_PREFIX$oldPeerId", null)
        val editor = prefs.edit()
        if (existingRaw != null && !prefs.contains("$KEY_CRED_PREFIX$newPeerId")) {
            editor.putString("$KEY_CRED_PREFIX$newPeerId", existingRaw)
        }
        editor.remove("$KEY_CRED_PREFIX$oldPeerId").apply()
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
                    .put("deviceId", p.deviceId)
                    .put("allowSelfSigned", p.allowSelfSigned)
            )
        }
        prefs.edit().putString(KEY_SAVED_PEERS, arr.toString()).apply()
    }

    companion object {
        private const val KEY_SAVED_PEERS = "saved_peers_v2"
        private const val KEY_LEGACY_MANUAL_PEERS = "manual_peers"
        private const val KEY_CRED_PREFIX = "cred_"

        /**
         * Pure-Kotlin RFC 8259 JSON serializer & parser for [PeerCredentials] (100% compatible
         * with legacy `org.json.JSONObject` credential payloads while working identically in
         * pure-JVM unit tests without `android.jar` stub nulls).
         */
        internal fun serializeCredentialsJson(credentials: PeerCredentials): String {
            return buildString(128 + credentials.privateKeyPem.length) {
                append('{')
                append("\"username\":").append(encodeJsonString(credentials.username)).append(',')
                append("\"password\":").append(encodeJsonString(credentials.password)).append(',')
                append("\"privateKeyPem\":").append(encodeJsonString(credentials.privateKeyPem)).append(',')
                append("\"privateKeyPassphrase\":").append(encodeJsonString(credentials.privateKeyPassphrase))
                append('}')
            }
        }

        internal fun parseCredentialsJson(plainJson: String): PeerCredentials? {
            val trimmed = plainJson.trim()
            if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) return null
            val fields = parseFlatJsonStringObject(trimmed) ?: return null
            return PeerCredentials(
                username = fields["username"] ?: "blink",
                password = fields["password"] ?: "",
                privateKeyPem = fields["privateKeyPem"] ?: "",
                privateKeyPassphrase = fields["privateKeyPassphrase"] ?: ""
            )
        }

        private fun encodeJsonString(value: String): String = buildString(value.length + 8) {
            append('"')
            for (ch in value) {
                when (ch) {
                    '"' -> append("\\\"")
                    '\\' -> append("\\\\")
                    '\b' -> append("\\b")
                    '\u000C' -> append("\\f")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> if (ch.code < 0x20) {
                        append("\\u%04x".format(ch.code))
                    } else {
                        append(ch)
                    }
                }
            }
            append('"')
        }

        private fun parseFlatJsonStringObject(json: String): Map<String, String>? {
            val map = HashMap<String, String>(4)
            var idx = 0
            val n = json.length

            fun skipWs() {
                while (idx < n && json[idx].isWhitespace()) idx++
            }

            fun readQuotedString(): String? {
                skipWs()
                if (idx >= n || json[idx] != '"') return null
                idx++ // skip opening '"'
                val sb = StringBuilder()
                while (idx < n) {
                    val c = json[idx++]
                    if (c == '"') return sb.toString()
                    if (c == '\\') {
                        if (idx >= n) return null
                        when (val esc = json[idx++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (idx + 4 > n) return null
                                val code = json.substring(idx, idx + 4).toIntOrNull(16) ?: return null
                                sb.append(code.toChar())
                                idx += 4
                            }
                            else -> sb.append(esc)
                        }
                    } else {
                        sb.append(c)
                    }
                }
                return null
            }

            skipWs()
            if (idx >= n || json[idx] != '{') return null
            idx++
            skipWs()
            if (idx < n && json[idx] == '}') return map

            while (idx < n) {
                val key = readQuotedString() ?: return null
                skipWs()
                if (idx >= n || json[idx] != ':') return null
                idx++
                skipWs()
                if (idx < n && json[idx] == '"') {
                    val value = readQuotedString() ?: return null
                    map[key] = value
                } else {
                    // Skip non-string primitive (e.g. null / boolean / number) gracefully
                    val start = idx
                    while (idx < n && json[idx] != ',' && json[idx] != '}') idx++
                    val literal = json.substring(start, idx).trim()
                    if (literal != "null") map[key] = literal
                }
                skipWs()
                if (idx >= n) return null
                when (json[idx]) {
                    ',' -> idx++
                    '}' -> return map
                    else -> return null
                }
            }
            return null
        }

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

        fun reconcileDiscoveredPeers(
            saved: List<LanPeer>,
            discovered: List<LanPeer>
        ): Pair<List<LanPeer>, List<Pair<String, String>>> {
            if (saved.isEmpty() || discovered.isEmpty()) return saved to emptyList()
            val migrations = mutableListOf<Pair<String, String>>()
            var changed = false
            val updated = saved.map { existing ->
                if (existing.deviceId.isBlank()) return@map existing
                val match = discovered.firstOrNull { disc ->
                    disc.deviceId.isNotBlank() &&
                        disc.deviceId == existing.deviceId &&
                        disc.protocol == existing.protocol
                } ?: return@map existing

                val needsUpdate = match.ip != existing.ip ||
                    match.port != existing.port ||
                    match.requireAuth != existing.requireAuth
                if (!needsUpdate) return@map existing

                changed = true
                val next = existing.copy(
                    ip = match.ip,
                    port = match.port,
                    requireAuth = match.requireAuth,
                    webDavEnabled = match.webDavEnabled,
                    sftpEnabled = match.sftpEnabled,
                    sftpPort = if (existing.protocol == RemoteProtocol.SFTP) match.port else match.sftpPort,
                    shareCount = match.shareCount
                )
                if (existing.id != next.id) {
                    migrations += existing.id to next.id
                }
                next
            }
            return (if (changed) updated.distinctBy { it.id } else saved) to migrations
        }
    }
}
