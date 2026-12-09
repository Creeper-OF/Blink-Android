package com.creeperof.blink.protocol

import android.content.Context
import android.net.wifi.WifiManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException

/**
 * Native implementation of Windows Blink LAN discovery protocol (UDP 52441 / 52451 / 52461).
 *
 * Probe:  BLINK_DISCOVER_V1
 * Reply:  BLINK_PEER_V1|<port>|<require_auth>|<enable_webdav>|<active_shares>|<device_name>|<pref_ip>|<enable_sftp>|<sftp_port>[|<device_id>]
 */
object LanDiscoveryClient {
    const val DISCOVERY_PORT = 52441
    val DISCOVERY_PORTS = intArrayOf(52441, 52451, 52461)
    const val PROBE_MSG = "BLINK_DISCOVER_V1"
    const val REPLY_PREFIX = "BLINK_PEER_V1|"

    fun parseAnnouncePayload(
        raw: String,
        sourceIp: String,
        localInterfaces: List<LanInterfaceInfo>? = null
    ): LanPeer? {
        val trimmed = raw.trim()
        if (!trimmed.startsWith(REPLY_PREFIX)) return null

        val parts = trimmed.removePrefix(REPLY_PREFIX).split('|')
        if (parts.size < 5) return null

        val davPort = parts[0].toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        val requireAuth = parts[1] != "0"
        val webDavEnabled = parts[2] != "0"
        val shareCount = parts[3].toIntOrNull()?.coerceAtLeast(0) ?: 0
        val deviceName = parts[4].ifBlank { "Blink-PC" }

        val advertisedIp = parts.getOrNull(5)?.trim().orEmpty()
        val cleanSourceIp = sourceIp.trim()
        val effectiveIp = selectReachableIp(advertisedIp, cleanSourceIp, localInterfaces)
        if (effectiveIp.isBlank() || effectiveIp.startsWith("127.")) return null

        val sftpEnabled = parts.getOrNull(6)?.let { it != "0" } ?: false
        val sftpPort = parts.getOrNull(7)?.toIntOrNull()?.takeIf { it in 1..65535 } ?: 2222
        val deviceId = parts.getOrNull(8)?.let { LanNetworkUtils.sanitizeDeviceId(it) }.orEmpty()

        val useSftpPrimary = !webDavEnabled && sftpEnabled
        return LanPeer(
            deviceName = deviceName,
            ip = effectiveIp,
            port = if (useSftpPrimary) sftpPort else davPort,
            requireAuth = requireAuth,
            webDavEnabled = webDavEnabled,
            shareCount = shareCount,
            sftpEnabled = sftpEnabled,
            sftpPort = sftpPort,
            protocol = if (useSftpPrimary) RemoteProtocol.SFTP else RemoteProtocol.WEBDAV,
            deviceId = deviceId
        )
    }

    internal fun selectReachableIp(
        advertisedIp: String,
        sourceIp: String,
        localInterfaces: List<LanInterfaceInfo>? = null
    ): String {
        val advValid = advertisedIp.isNotEmpty() && !advertisedIp.startsWith("127.")
        val srcValid = sourceIp.isNotEmpty() && !sourceIp.startsWith("127.")
        if (!advValid) return sourceIp
        if (!srcValid) return advertisedIp

        val ifaces = localInterfaces ?: LanNetworkUtils.listPhysicalLanInterfaces()
        if (ifaces.isNotEmpty()) {
            val srcInLocalSubnet = ifaces.any { info ->
                LanNetworkUtils.isSameSubnet(sourceIp, info.ip.hostAddress.orEmpty(), info.prefixLength)
            }
            val advInLocalSubnet = ifaces.any { info ->
                LanNetworkUtils.isSameSubnet(advertisedIp, info.ip.hostAddress.orEmpty(), info.prefixLength)
            }
            if (srcInLocalSubnet && !advInLocalSubnet) {
                return sourceIp
            }
        }
        return advertisedIp
    }

    suspend fun discoverPeers(
        context: Context? = null,
        timeoutMs: Int = 1600,
        includeSelf: Boolean = false
    ): List<LanPeer> = withContext(Dispatchers.IO) {
        val wifiLock = runCatching {
            val wm = context?.applicationContext?.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            wm?.createMulticastLock("blink_lan_discovery")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }.getOrNull()

        val selfIps = if (includeSelf) emptySet() else LanNetworkUtils.collectLocalIpStrings()
        val found = LinkedHashMap<String, LanPeer>()
        val boundSockets = mutableListOf<Pair<DatagramSocket, List<InetAddress>>>()

        try {
            val lanIfaces = LanNetworkUtils.listPhysicalLanInterfaces()
            val globalBcast = runCatching { InetAddress.getByName("255.255.255.255") }.getOrNull()

            // Bind one UDP probe socket per physical LAN adapter (matching Windows LanDiscovery.cpp)
            // so VPN (tun0) or cellular (rmnet) routing never swallows Wi-Fi broadcasts.
            for (iface in lanIfaces) {
                val sock = runCatching {
                    DatagramSocket(null).apply {
                        reuseAddress = true
                        broadcast = true
                        soTimeout = 150
                        bind(InetSocketAddress(iface.ip, 0))
                    }
                }.getOrNull() ?: continue
                val targets = LinkedHashSet<InetAddress>()
                globalBcast?.let { targets.add(it) }
                iface.broadcast?.let { targets.add(it) }
                LanNetworkUtils.deriveBroadcastAddress(iface.ip, iface.prefixLength)?.let { targets.add(it) }
                boundSockets += sock to targets.toList()
            }

            // Fallback unbound socket if no physical LAN interface was enumerated
            if (boundSockets.isEmpty()) {
                val fallbackSock = runCatching {
                    DatagramSocket().apply {
                        broadcast = true
                        reuseAddress = true
                        soTimeout = 150
                    }
                }.getOrNull()
                if (fallbackSock != null && globalBcast != null) {
                    boundSockets += fallbackSock to listOf(globalBcast)
                }
            }

            val probeBytes = PROBE_MSG.toByteArray(Charsets.UTF_8)
            fun broadcastRound() {
                for ((sock, targets) in boundSockets) {
                    for (target in targets) {
                        for (port in DISCOVERY_PORTS) {
                            runCatching {
                                sock.send(DatagramPacket(probeBytes, probeBytes.size, target, port))
                            }
                        }
                    }
                }
            }

            // Round 1 immediate probe
            broadcastRound()

            val startMs = System.currentTimeMillis()
            val totalBudget = timeoutMs.coerceAtLeast(500).toLong()
            val deadline = startMs + totalBudget
            var sentSecondRound = false
            val buf = ByteArray(1024)

            while (System.currentTimeMillis() < deadline && boundSockets.isNotEmpty()) {
                val now = System.currentTimeMillis()
                // Round 2 retry after 350ms to overcome Wi-Fi broadcast packet loss
                if (!sentSecondRound && now - startMs >= 350L) {
                    sentSecondRound = true
                    broadcastRound()
                }
                for ((sock, _) in boundSockets) {
                    if (System.currentTimeMillis() >= deadline) break
                    val packet = DatagramPacket(buf, buf.size)
                    try {
                        sock.receive(packet)
                        val msg = String(packet.data, packet.offset, packet.length, Charsets.UTF_8)
                        val sourceIp = packet.address?.hostAddress.orEmpty()
                        val peer = parseAnnouncePayload(msg, sourceIp, lanIfaces)
                        if (peer != null && (includeSelf || peer.ip !in selfIps)) {
                            found.putIfAbsent(peer.id, peer)
                        }
                    } catch (_: SocketTimeoutException) {
                        // Move to next bound socket or next iteration
                    } catch (_: Exception) {
                        // Ignore transient receive error
                    }
                }
            }
        } finally {
            for ((sock, _) in boundSockets) {
                runCatching { sock.close() }
            }
            runCatching { if (wifiLock?.isHeld == true) wifiLock.release() }
        }

        found.values.sortedBy { it.deviceName.lowercase() }
    }
}
