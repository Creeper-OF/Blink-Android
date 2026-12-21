package com.creeperof.blink.protocol

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.io.IOException
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Proxy
import java.net.ProxySelector
import java.net.Socket
import java.net.SocketAddress
import java.net.URI
import java.security.SecureRandom
import java.util.Locale
import javax.net.SocketFactory

data class LanInterfaceInfo(
    val name: String,
    val ip: Inet4Address,
    val broadcast: InetAddress?,
    val prefixLength: Short = 24,
    val priority: Int = 0
)

/**
 * Shared LAN interface selector, true subnet-mask broadcast/matching helper, persistent device ID
 * provider, and ConnectivityManager-backed physical LAN SocketFactory/ProxySelector.
 *
 * Ensures Wi-Fi / Ethernet LAN discovery, WebDAV/SFTP/SMB traffic, localhost streaming proxy, and
 * clipboard sync stay routed directly without interference from VPN HTTP proxies or cellular data.
 */
object LanNetworkUtils {

    private const val PREFS_IDENTITY = "blink_device_identity"
    private const val KEY_DEVICE_ID = "device_id"

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var cachedDeviceId: String? = null

    private val EXCLUDED_IFACE_PREFIXES = listOf(
        "lo", "tun", "tap", "utun", "wg", "ppp", "ipsec", "tailscale",
        "rmnet", "ccmni", "pdp", "seth", "dummy", "v4-", "clat",
        "docker", "virbr", "veth", "br-", "vmnet", "vboxnet"
    )

    fun init(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        getDeviceId(ctx)
    }

    /**
     * Returns a persistent 16-char lowercase hex device ID generated on first launch and stored
     * in SharedPreferences (filtered of `|`, `\r`, `\n`).
     */
    fun getDeviceId(context: Context? = null): String {
        cachedDeviceId?.let { return it }
        synchronized(this) {
            cachedDeviceId?.let { return it }
            val ctx = context?.applicationContext ?: appContext
            if (ctx != null) {
                val prefs = ctx.getSharedPreferences(PREFS_IDENTITY, Context.MODE_PRIVATE)
                val existing = sanitizeDeviceId(prefs.getString(KEY_DEVICE_ID, null).orEmpty())
                if (existing.isNotEmpty()) {
                    cachedDeviceId = existing
                    return existing
                }
                val generated = generateHexDeviceId()
                prefs.edit().putString(KEY_DEVICE_ID, generated).apply()
                cachedDeviceId = generated
                return generated
            }
            val fallback = generateHexDeviceId()
            cachedDeviceId = fallback
            return fallback
        }
    }

    fun sanitizeDeviceId(raw: String): String {
        return raw.trim().filter { it != '|' && it != '\r' && it != '\n' }
    }

    private fun generateHexDeviceId(): String {
        val bytes = ByteArray(8)
        SecureRandom().nextBytes(bytes)
        val hex = "0123456789abcdef"
        return buildString(16) {
            for (b in bytes) {
                val v = b.toInt() and 0xFF
                append(hex[v ushr 4])
                append(hex[v and 0x0F])
            }
        }
    }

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

    /**
     * Parses a numeric IPv4 literal without triggering DNS lookup.
     */
    fun parseIpv4Literal(host: String?): Inet4Address? {
        if (host.isNullOrBlank()) return null
        val trimmed = host.trim()
        val parts = trimmed.split('.')
        if (parts.size != 4) return null
        val bytes = ByteArray(4)
        for (i in 0 until 4) {
            val part = parts[i]
            if (part.isEmpty() || part.length > 3) return null
            val v = part.toIntOrNull() ?: return null
            if (v !in 0..255) return null
            bytes[i] = v.toByte()
        }
        return runCatching { InetAddress.getByAddress(bytes) as? Inet4Address }.getOrNull()
    }

    fun isLoopbackHost(host: String?): Boolean {
        if (host.isNullOrBlank()) return false
        val clean = host.trim().lowercase(Locale.ROOT)
        if (clean == "localhost" || clean == "::1" || clean == "[::1]") return true
        val ipv4 = parseIpv4Literal(clean) ?: return false
        return (ipv4.address[0].toInt() and 0xFF) == 127
    }

    fun isPrivateLanHost(host: String?): Boolean {
        val ipv4 = parseIpv4Literal(host) ?: return false
        return isPrivateLanIpv4(ipv4)
    }

    fun interfacePriority(rawName: String, ip: Inet4Address): Int {
        val name = rawName.lowercase(Locale.ROOT)
        val base = when {
            name.startsWith("wlan") || name.startsWith("wifi") ||
                name.startsWith("ap") || name.startsWith("swlan") ||
                name.startsWith("softap") -> 0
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
                        val rawPrefix = ia.networkPrefixLength
                        val prefix: Short = if (rawPrefix in 1..30) rawPrefix else 24
                        val bcast = ia.broadcast ?: deriveBroadcastAddress(inet, prefix)
                        result += LanInterfaceInfo(
                            name = name,
                            ip = inet,
                            broadcast = bcast,
                            prefixLength = prefix,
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
            val sameSubnet = lanIfaces.firstOrNull { info ->
                isSameSubnet(info.ip, peerRemoteAddr, info.prefixLength)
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

    fun findLocalInterfaceForPeer(peerIp: String): LanInterfaceInfo? {
        val target = parseIpv4Literal(peerIp) ?: return null
        val ifaces = listPhysicalLanInterfaces()
        return ifaces.firstOrNull { isSameSubnet(it.ip, target, it.prefixLength) }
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

    private fun ipv4ToInt(addr: Inet4Address): Int {
        val b = addr.address
        return ((b[0].toInt() and 0xFF) shl 24) or
            ((b[1].toInt() and 0xFF) shl 16) or
            ((b[2].toInt() and 0xFF) shl 8) or
            (b[3].toInt() and 0xFF)
    }

    private fun intToIpv4Bytes(v: Int): ByteArray = byteArrayOf(
        ((v ushr 24) and 0xFF).toByte(),
        ((v ushr 16) and 0xFF).toByte(),
        ((v ushr 8) and 0xFF).toByte(),
        (v and 0xFF).toByte()
    )

    fun prefixToMask(prefixLength: Short): Int {
        val p = if (prefixLength in 1..32) prefixLength.toInt() else 24
        return if (p == 32) -1 else (-1 shl (32 - p))
    }

    fun deriveBroadcastAddress(ip: Inet4Address, prefixLength: Short): InetAddress? {
        return runCatching {
            val p = if (prefixLength in 1..30) prefixLength else 24.toShort()
            val mask = prefixToMask(p)
            val bcastInt = ipv4ToInt(ip) or mask.inv()
            InetAddress.getByAddress(intToIpv4Bytes(bcastInt))
        }.getOrNull()
    }

    fun deriveSlash24Broadcast(ip: Inet4Address): InetAddress? = deriveBroadcastAddress(ip, 24)

    fun isSameSubnet(addrA: Inet4Address, addrB: Inet4Address, prefixLength: Short): Boolean {
        val mask = prefixToMask(prefixLength)
        return (ipv4ToInt(addrA) and mask) == (ipv4ToInt(addrB) and mask)
    }

    fun isSameSubnet(ipA: String, ipB: String, prefixLength: Short): Boolean {
        val a = parseIpv4Literal(ipA) ?: return false
        val b = parseIpv4Literal(ipB) ?: return false
        return isSameSubnet(a, b, prefixLength)
    }

    /**
     * Resolves the Android [Network] (Wi-Fi or Ethernet) that should route traffic to [host]
     * when [host] is an RFC1918 private IPv4 address. Returns null for loopback/public hosts or
     * when no Android Context is available (e.g. JVM unit tests).
     */
    @Suppress("DEPRECATION")
    fun resolveLanNetworkForHost(host: String?): Network? {
        val targetIp = parseIpv4Literal(host) ?: return null
        if (!isPrivateLanIpv4(targetIp)) return null
        val ctx = appContext ?: return null
        return runCatching {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return@runCatching null
            val networks = cm.allNetworks
            var fallbackLanNet: Network? = null
            for (net in networks) {
                val caps = cm.getNetworkCapabilities(net) ?: continue
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) continue
                val isLanTransport = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                if (!isLanTransport) continue

                val lp = cm.getLinkProperties(net)
                if (lp != null) {
                    for (la in lp.linkAddresses) {
                        val localAddr = la.address
                        if (localAddr is Inet4Address && isPrivateLanIpv4(localAddr)) {
                            val prefix = la.prefixLength.toShort().takeIf { it in 1..30 } ?: 24.toShort()
                            if (isSameSubnet(localAddr, targetIp, prefix)) {
                                return@runCatching net
                            }
                            if (fallbackLanNet == null) fallbackLanNet = net
                        }
                    }
                }
                if (fallbackLanNet == null) fallbackLanNet = net
            }
            fallbackLanNet
        }.getOrNull()
    }

    /**
     * Smart [SocketFactory] that routes private IPv4 connections over the matching Wi-Fi/Ethernet
     * [Network] (preventing Android from routing no-internet LAN Wi-Fi traffic out 4G/5G), while
     * leaving loopback & public hosts on the system default [SocketFactory].
     */
    val lanAwareSocketFactory: SocketFactory = object : SocketFactory() {
        override fun createSocket(): Socket = LanRoutingSocket()

        override fun createSocket(host: String?, port: Int): Socket {
            val delegate = resolveLanNetworkForHost(host)?.socketFactory ?: getDefault()
            return delegate.createSocket(host, port)
        }

        override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket {
            val delegate = resolveLanNetworkForHost(host)?.socketFactory ?: getDefault()
            return delegate.createSocket(host, port, localHost, localPort)
        }

        override fun createSocket(host: InetAddress?, port: Int): Socket {
            val delegate = resolveLanNetworkForHost(host?.hostAddress)?.socketFactory ?: getDefault()
            return delegate.createSocket(host, port)
        }

        override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket {
            val delegate = resolveLanNetworkForHost(address?.hostAddress)?.socketFactory ?: getDefault()
            return delegate.createSocket(address, port, localAddress, localPort)
        }
    }

    /**
     * Dynamic [ProxySelector] that forces [Proxy.NO_PROXY] for loopback (`127.0.0.1` / `localhost`
     * `RemoteStreamProxyServer`) and private RFC1918 LAN targets so system HTTP proxies or VPN
     * rules never hijack local video streaming or WebDAV connections.
     */
    val lanAwareProxySelector: ProxySelector = object : ProxySelector() {
        override fun select(uri: URI?): MutableList<Proxy> {
            val host = uri?.host
            if (isLoopbackHost(host) || isPrivateLanHost(host)) {
                return mutableListOf(Proxy.NO_PROXY)
            }
            return runCatching {
                getDefault()?.select(uri)?.toMutableList()
            }.getOrNull()?.takeIf { it.isNotEmpty() } ?: mutableListOf(Proxy.NO_PROXY)
        }

        override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {
            runCatching { getDefault()?.connectFailed(uri, sa, ioe) }
        }
    }

    private class LanRoutingSocket : Socket() {
        override fun connect(endpoint: SocketAddress?) {
            bindIfLan(endpoint)
            super.connect(endpoint)
        }

        override fun connect(endpoint: SocketAddress?, timeout: Int) {
            bindIfLan(endpoint)
            super.connect(endpoint, timeout)
        }

        private fun bindIfLan(endpoint: SocketAddress?) {
            val inetSock = endpoint as? InetSocketAddress ?: return
            val host = inetSock.address?.hostAddress ?: inetSock.hostString
            val net = resolveLanNetworkForHost(host) ?: return
            runCatching { net.bindSocket(this) }
        }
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
