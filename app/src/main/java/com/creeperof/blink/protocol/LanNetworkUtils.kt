package com.creeperof.blink.protocol

import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.util.Locale

data class LanInterfaceInfo(
    val name: String,
    val ip: Inet4Address,
    val broadcast: InetAddress?,
    val priority: Int
)

/**
 * Shared LAN interface selector & UDP socket helper aligned with Windows Blink's
 * multi-NIC physical-adapter routing policy (excludes VPN/tunnel/cellular interfaces
 * so Wi-Fi LAN discovery and clipboard sync keep working even when VPN or 4G/5G is active).
 */
object LanNetworkUtils {

    private val EXCLUDED_IFACE_PREFIXES = listOf(
        "lo", "tun", "tap", "utun", "wg", "ppp", "ipsec", "tailscale",
        "rmnet", "ccmni", "pdp", "seth", "dummy", "v4-", "clat",
        "docker", "virbr", "veth", "br-", "vmnet", "vboxnet"
    )

    fun isVirtualOrCellularInterface(rawName: String): Boolean {
        val name = rawName.lowercase(Locale.ROOT)
        return EXCLUDED_IFACE_PREFIXES.any { name.startsWith(it) }
    }

    fun isPrivateLanIpv4(addr: Inet4Address): Boolean {
        val b = addr.address
        val o0 = b[0].toInt() and 0xFF
        val o1 = b[1].toInt() and 0xFF
        // Exclude loopback 127.x, link-local 169.254.x, Clash/FakeIP 198.18.0.0/15
        if (o0 == 127) return false
        if (o0 == 169 && o1 == 254) return false
        if (o0 == 198 && (o1 == 18 || o1 == 19)) return false
        // RFC 1918 private LAN ranges: 192.168.0.0/16, 10.0.0.0/8, 172.16.0.0/12
        return (o0 == 192 && o1 == 168) ||
            (o0 == 10) ||
            (o0 == 172 && o1 in 16..31)
    }

    fun interfacePriority(rawName: String, ip: Inet4Address): Int {
        val name = rawName.lowercase(Locale.ROOT)
        val base = when {
            name.startsWith("wlan") || name.startsWith("wifi") ||
                name.startsWith("ap") || name.startsWith("swlan") -> 0
            name.startsWith("eth") || name.startsWith("en") || name.startsWith("rndis") -> 1
            else -> 2
        }
        val b = ip.address
        val o0 = b[0].toInt() and 0xFF
        val o1 = b[1].toInt() and 0xFF
        val rangeBonus = when {
            o0 == 192 && o1 == 168 -> 0
            o0 == 172 && o1 in 16..31 -> 1
            o0 == 10 -> 2
            else -> 3
        }
        return base * 10 + rangeBonus
    }

    fun listPhysicalLanInterfaces(): List<LanInterfaceInfo> {
        val result = mutableListOf<LanInterfaceInfo>()
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val name = iface.name.orEmpty()
                if (isVirtualOrCellularInterface(name)) continue
                for (ia in iface.interfaceAddresses) {
                    val inet = ia.address
                    if (inet is Inet4Address && !inet.isLoopbackAddress && isPrivateLanIpv4(inet)) {
                        val bcast = ia.broadcast ?: deriveSlash24Broadcast(inet)
                        result += LanInterfaceInfo(
                            name = name,
                            ip = inet,
                            broadcast = bcast,
                            priority = interfacePriority(name, inet)
                        )
                    }
                }
            }
        }
        return result.sortedBy { it.priority }
    }

    fun detectPrimaryLanIp(peerRemoteAddr: InetAddress? = null): String {
        val lanIfaces = listPhysicalLanInterfaces()
        if (peerRemoteAddr is Inet4Address) {
            val peerBytes = peerRemoteAddr.address
            val sameSubnet = lanIfaces.firstOrNull { info ->
                val localBytes = info.ip.address
                localBytes[0] == peerBytes[0] && localBytes[1] == peerBytes[1] && localBytes[2] == peerBytes[2]
            }
            if (sameSubnet != null) {
                sameSubnet.ip.hostAddress?.let { return it }
            }
        }
        lanIfaces.firstOrNull()?.ip?.hostAddress?.let { return it }

        // Last-resort fallback (excluding loopback & FakeIP 198.18.x)
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress && isPrivateLanIpv4(addr)) {
                        addr.hostAddress?.let { return it }
                    }
                }
            }
        }
        return "127.0.0.1"
    }

    fun collectLocalIpStrings(): Set<String> {
        val ips = HashSet<String>()
        ips.add("127.0.0.1")
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address) {
                        addr.hostAddress?.let { ips.add(it) }
                    }
                }
            }
        }
        return ips
    }

    fun deriveSlash24Broadcast(ip: Inet4Address): InetAddress? {
        return runCatching {
            val b = ip.address.copyOf()
            b[3] = 0xFF.toByte()
            InetAddress.getByAddress(b)
        }.getOrNull()
    }

    /**
     * Correctly sets SO_REUSEADDR BEFORE bind() — Java/Android DatagramSocket(port) binds inside
     * the constructor before reuseAddress can take effect.
     */
    fun createReusableUdpSocket(port: Int, soTimeoutMs: Int = 500): DatagramSocket {
        val sock = DatagramSocket(null)
        try {
            sock.reuseAddress = true
            sock.broadcast = true
            sock.soTimeout = soTimeoutMs
            sock.bind(InetSocketAddress(port))
            return sock
        } catch (e: Exception) {
            runCatching { sock.close() }
            throw e
        }
    }
}
