package com.creeperof.blink.service

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.creeperof.blink.protocol.BlinkLocalWebDavServer
import com.creeperof.blink.protocol.ClipboardPeer
import com.creeperof.blink.protocol.ClipboardStormGuard
import com.creeperof.blink.protocol.ClipboardSyncProtocol
import com.creeperof.blink.protocol.LanNetworkUtils
import java.net.InetSocketAddress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.util.UUID

data class ClipboardHistoryEntry(
    val sender: String,
    val text: String,
    val timestampMs: Long,
    val isOutgoing: Boolean
)

data class ClipboardSyncState(
    val isRunning: Boolean = false,
    val port: Int = ClipboardSyncProtocol.DEFAULT_PORT,
    val roomKey: String = "",
    val deviceName: String = Build.MODEL.ifBlank { "Blink-Android" },
    val onlinePeers: List<ClipboardPeer> = emptyList(),
    val history: List<ClipboardHistoryEntry> = emptyList(),
    val lastError: String? = null
)

object ClipboardSyncManager {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val deviceId = UUID.randomUUID().toString().replace("-", "").take(16)
    private val guard = ClipboardStormGuard(deviceId)

    private val _state = MutableStateFlow(ClipboardSyncState())
    val state: StateFlow<ClipboardSyncState> = _state.asStateFlow()

    private var listenerJob: Job? = null
    private var socket: DatagramSocket? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var clipListener: ClipboardManager.OnPrimaryClipChangedListener? = null
    private var appContext: Context? = null
    private val peersMap = LinkedHashMap<String, ClipboardPeer>()

    fun start(context: Context, roomKey: String = _state.value.roomKey, port: Int = ClipboardSyncProtocol.DEFAULT_PORT) {
        val ctx = context.applicationContext
        appContext = ctx
        stopInternal()

        _state.update {
            it.copy(
                isRunning = true,
                roomKey = roomKey,
                port = port,
                lastError = null
            )
        }

        // Start foreground service so Android keeps UDP listener alive
        runCatching {
            val intent = Intent(ctx, ClipboardSyncService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(intent)
            } else {
                ctx.startService(intent)
            }
        }

        registerClipboardListener(ctx)

        listenerJob = scope.launch {
            runCatching {
                val wm = ctx.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                multicastLock = wm?.createMulticastLock("blink_clip_sync")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }

            val ds = runCatching {
                LanNetworkUtils.createReusableUdpSocket(port, soTimeoutMs = 300)
            }.onFailure { err ->
                _state.update { it.copy(isRunning = false, lastError = "端口 $port 绑定失败：${err.message}") }
            }.getOrNull() ?: return@launch

            socket = ds
            val buf = ByteArray(64 * 1024)
            var lastHelloMs = 0L

            try {
                while (isActive && _state.value.isRunning) {
                    val now = System.currentTimeMillis()
                    if (now - lastHelloMs >= 4000L) {
                        lastHelloMs = now
                        sendHelloBroadcast(isAck = false)
                        prunePeers(now)
                    }

                    val pkt = DatagramPacket(buf, buf.size)
                    try {
                        ds.receive(pkt)
                    } catch (_: SocketTimeoutException) {
                        continue
                    } catch (_: Exception) {
                        if (!_state.value.isRunning) break
                        continue
                    }

                    val msg = String(pkt.data, pkt.offset, pkt.length, Charsets.UTF_8)
                    val srcIp = pkt.address?.hostAddress.orEmpty()
                    handleIncomingPacket(msg, srcIp, System.currentTimeMillis())
                }
            } finally {
                runCatching { ds.close() }
            }
        }
    }

    fun stop(context: Context) {
        stopInternal()
        runCatching {
            context.applicationContext.stopService(Intent(context.applicationContext, ClipboardSyncService::class.java))
        }
    }

    fun pushLocalText(text: String) {
        val st = _state.value
        if (!st.isRunning || text.isEmpty()) return
        val now = System.currentTimeMillis()
        val (seq, hash) = guard.shouldBroadcastLocal(text, now) ?: return
        val pkt = ClipboardSyncProtocol.buildClipPacket(
            originId = deviceId,
            seq = seq,
            sha256 = hash,
            roomKey = st.roomKey,
            senderName = st.deviceName,
            utf8Text = text
        )
        scope.launch {
            broadcastAndUnicast(pkt, st.port)
        }
        recordHistory(st.deviceName, text, isOutgoing = true)
    }

    fun pushCurrentAndroidClipboard(context: Context): Boolean {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
        val text = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()
            ?.takeIf { it.isNotEmpty() } ?: return false
        pushLocalText(text)
        return true
    }

    private fun handleIncomingPacket(msg: String, srcIp: String, nowMs: Long) {
        val st = _state.value
        val expectedRoom = ClipboardSyncProtocol.roomHash(st.roomKey)

        val hello = ClipboardSyncProtocol.parseHelloPacket(msg)
        if (hello != null) {
            if (hello.originId.isEmpty() || hello.originId == deviceId) return
            if (hello.roomHash != expectedRoom) return
            val ip = if (srcIp.isNotEmpty() && srcIp != "127.0.0.1") srcIp else hello.advertisedIp
            if (ip.isEmpty() || ip.startsWith("127.")) return
            synchronized(peersMap) {
                peersMap[hello.originId] = ClipboardPeer(
                    deviceId = hello.originId,
                    deviceName = hello.deviceName,
                    ip = ip,
                    port = hello.port,
                    lastSeenMs = nowMs
                )
            }
            publishPeers()
            if (!hello.isAck) {
                val ack = ClipboardSyncProtocol.buildHelloPacket(
                    isAck = true,
                    originId = deviceId,
                    roomKey = st.roomKey,
                    deviceName = st.deviceName,
                    localIp = BlinkLocalWebDavServer.detectLocalLanIp(),
                    port = st.port
                )
                sendUnicast(ack, ip, hello.port)
            }
            return
        }

        val clip = ClipboardSyncProtocol.parseClipPacket(msg) ?: return
        if (clip.roomHash != expectedRoom) return
        if (!guard.shouldAcceptRemote(clip.originId, clip.seq, clip.sha256, nowMs)) return

        if (srcIp.isNotEmpty() && !srcIp.startsWith("127.")) {
            synchronized(peersMap) {
                val existing = peersMap[clip.originId]
                peersMap[clip.originId] = existing?.copy(lastSeenMs = nowMs) ?: ClipboardPeer(
                    deviceId = clip.originId,
                    deviceName = clip.senderName,
                    ip = srcIp,
                    port = st.port,
                    lastSeenMs = nowMs
                )
            }
            publishPeers()
        }

        recordHistory(clip.senderName, clip.text, isOutgoing = false)
        applyToAndroidClipboard(clip.text)
    }

    private fun applyToAndroidClipboard(text: String) {
        val ctx = appContext ?: return
        mainHandler.post {
            runCatching {
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("Blink Clipboard", text))
            }
        }
    }

    private fun registerClipboardListener(ctx: Context) {
        mainHandler.post {
            runCatching {
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return@post
                val listener = ClipboardManager.OnPrimaryClipChangedListener {
                    if (!_state.value.isRunning) return@OnPrimaryClipChangedListener
                    val text = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(ctx)?.toString()
                    if (!text.isNullOrEmpty()) {
                        pushLocalText(text)
                    }
                }
                clipListener = listener
                cm.addPrimaryClipChangedListener(listener)
            }
        }
    }

    private fun stopInternal() {
        _state.update { it.copy(isRunning = false, onlinePeers = emptyList()) }
        listenerJob?.cancel()
        listenerJob = null
        runCatching { socket?.close() }
        socket = null
        runCatching { if (multicastLock?.isHeld == true) multicastLock?.release() }
        multicastLock = null
        synchronized(peersMap) { peersMap.clear() }
        val ctx = appContext
        val listener = clipListener
        if (ctx != null && listener != null) {
            mainHandler.post {
                runCatching {
                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.removePrimaryClipChangedListener(listener)
                }
            }
        }
        clipListener = null
    }

    private fun sendHelloBroadcast(isAck: Boolean) {
        val st = _state.value
        val pkt = ClipboardSyncProtocol.buildHelloPacket(
            isAck = isAck,
            originId = deviceId,
            roomKey = st.roomKey,
            deviceName = st.deviceName,
            localIp = BlinkLocalWebDavServer.detectLocalLanIp(),
            port = st.port
        )
        broadcastAndUnicast(pkt, st.port)
    }

    private fun broadcastAndUnicast(pkt: String, port: Int) {
        val bytes = pkt.toByteArray(Charsets.UTF_8)
        val globalBcast = runCatching { InetAddress.getByName("255.255.255.255") }.getOrNull()
        val lanIfaces = LanNetworkUtils.listPhysicalLanInterfaces()

        if (lanIfaces.isNotEmpty()) {
            for (iface in lanIfaces) {
                runCatching {
                    DatagramSocket(null).use { s ->
                        s.reuseAddress = true
                        s.broadcast = true
                        s.bind(InetSocketAddress(iface.ip, 0))
                        globalBcast?.let { runCatching { s.send(DatagramPacket(bytes, bytes.size, it, port)) } }
                        iface.broadcast?.let { runCatching { s.send(DatagramPacket(bytes, bytes.size, it, port)) } }
                    }
                }
            }
        } else {
            runCatching {
                DatagramSocket().use { s ->
                    s.broadcast = true
                    globalBcast?.let { runCatching { s.send(DatagramPacket(bytes, bytes.size, it, port)) } }
                }
            }
        }

        val known = synchronized(peersMap) { peersMap.values.toList() }
        if (known.isNotEmpty()) {
            runCatching {
                DatagramSocket().use { s ->
                    for (peer in known) {
                        runCatching {
                            s.send(DatagramPacket(bytes, bytes.size, InetAddress.getByName(peer.ip), peer.port))
                        }
                    }
                }
            }
        }
    }

    private fun sendUnicast(pkt: String, ip: String, port: Int) {
        val bytes = pkt.toByteArray(Charsets.UTF_8)
        runCatching {
            DatagramSocket().use { s ->
                s.send(DatagramPacket(bytes, bytes.size, InetAddress.getByName(ip), port))
            }
        }
    }

    private fun prunePeers(nowMs: Long) {
        val changed = synchronized(peersMap) {
            val before = peersMap.size
            peersMap.entries.removeIf { nowMs - it.value.lastSeenMs > ClipboardSyncProtocol.PEER_TTL_MS }
            peersMap.size != before
        }
        if (changed) publishPeers()
    }

    private fun publishPeers() {
        val snapshot = synchronized(peersMap) { peersMap.values.sortedBy { it.deviceName.lowercase() } }
        _state.update { it.copy(onlinePeers = snapshot) }
    }

    private fun recordHistory(sender: String, text: String, isOutgoing: Boolean) {
        _state.update { st ->
            val next = listOf(
                ClipboardHistoryEntry(
                    sender = sender,
                    text = text,
                    timestampMs = System.currentTimeMillis(),
                    isOutgoing = isOutgoing
                )
            ) + st.history
            st.copy(history = next.take(30))
        }
    }
}
