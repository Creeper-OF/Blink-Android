package com.creeperof.blink.protocol

import android.content.Context
import android.net.wifi.WifiManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException

/**
 * Native implementation of Windows Blink LAN discovery protocol (UDP 52441).
 *
 * Probe:  BLINK_DISCOVER_V1
 * Reply:  BLINK_PEER_V1|<port>|<require_auth>|<enable_webdav>|<active_shares>|<device_name>|<pref_ip>|<enable_sftp>|<sftp_port>
 */
object LanDiscoveryClient {
    const val DISCOVERY_PORT = 52441
    val DISCOVERY_PORTS = intArrayOf(52441, 52451, 52461)
    const val PROBE_MSG = "BLINK_DISCOVER_V1"
    const val REPLY_PREFIX = "BLINK_PEER_V1|"

    fun parseAnnouncePayload(raw: String, sourceIp: String): LanPeer? {
        val trimmed = raw.trim()
        if (!trimmed.startsWith(REPLY_PREFIX)) return null

        val parts = trimmed.removePrefix(REPLY_PREFIX).split('|')
        if (parts.size < 5) return null

        val port = parts[0].toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        val requireAuth = parts[1] != "0"
        val webDavEnabled = parts[2] != "0"
        val shareCount = parts[3].toIntOrNull()?.coerceAtLeast(0) ?: 0
        val deviceName = parts[4].ifBlank { "Blink-PC" }

        val advertisedIp = parts.getOrNull(5)?.trim().orEmpty()
        val effectiveIp = if (advertisedIp.isNotEmpty() && advertisedIp != "127.0.0.1") {
            advertisedIp
        } else {
            sourceIp
        }
        if (effectiveIp.isBlank() || effectiveIp.startsWith("127.")) return null

        val sftpEnabled = parts.getOrNull(6)?.let { it != "0" } ?: false
        val sftpPort = parts.getOrNull(7)?.toIntOrNull()?.takeIf { it in 1..65535 } ?: 2222

        return LanPeer(
            deviceName = deviceName,
            ip = effectiveIp,
            port = port,
            requireAuth = requireAuth,
            webDavEnabled = webDavEnabled,
            shareCount = shareCount,
            sftpEnabled = sftpEnabled,
            sftpPort = sftpPort
        )
    }

    suspend fun discoverPeers(
        context: Context? = null,
        timeoutMs: Int = 1200
    ): List<LanPeer> = withContext(Dispatchers.IO) {
        val wifiLock = runCatching {
            val wm = context?.applicationContext?.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            wm?.createMulticastLock("blink_lan_discovery")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }.getOrNull()

        val found = LinkedHashMap<String, LanPeer>()
        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket().apply {
                broadcast = true
                reuseAddress = true
                soTimeout = 250
            }

            val probeBytes = PROBE_MSG.toByteArray(Charsets.UTF_8)
            val targets = collectBroadcastTargets()
            for (target in targets) {
                for (port in DISCOVERY_PORTS) {
                    runCatching {
                        val packet = DatagramPacket(probeBytes, probeBytes.size, target, port)
                        socket.send(packet)
                    }
                }
            }

            val deadline = System.currentTimeMillis() + timeoutMs.coerceAtLeast(300)
            val buf = ByteArray(1024)
            while (System.currentTimeMillis() < deadline) {
                val packet = DatagramPacket(buf, buf.size)
                try {
                    socket.receive(packet)
                    val msg = String(packet.data, packet.offset, packet.length, Charsets.UTF_8)
                    val sourceIp = packet.address?.hostAddress.orEmpty()
                    val peer = parseAnnouncePayload(msg, sourceIp)
                    if (peer != null) {
                        found.putIfAbsent(peer.id, peer)
                    }
                } catch (_: SocketTimeoutException) {
                    // Continue waiting until overall deadline expires
                }
            }
        } finally {
            runCatching { socket?.close() }
            runCatching { if (wifiLock?.isHeld == true) wifiLock.release() }
        }

        found.values.sortedBy { it.deviceName.lowercase() }
    }

    private fun collectBroadcastTargets(): List<InetAddress> {
        val targets = LinkedHashSet<InetAddress>()
        runCatching { targets.add(InetAddress.getByName("255.255.255.255")) }

        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                for (addr in iface.interfaceAddresses) {
                    val inet = addr.address
                    if (inet is Inet4Address && !inet.isLoopbackAddress) {
                        addr.broadcast?.let { targets.add(it) }
                    }
                }
            }
        }
        return targets.toList()
    }
}
