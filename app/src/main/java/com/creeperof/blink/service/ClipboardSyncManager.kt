package com.creeperof.blink.service

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.media.MediaScannerConnection
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.Parcelable
import android.provider.MediaStore
import android.provider.Settings
import androidx.core.content.FileProvider
import com.creeperof.blink.data.AppSettingsStore
import com.creeperof.blink.protocol.BlinkLocalWebDavServer
import com.creeperof.blink.protocol.ClipboardPeer
import com.creeperof.blink.protocol.ClipboardStormGuard
import com.creeperof.blink.protocol.ClipboardSyncProtocol
import com.creeperof.blink.protocol.LanDiscoveryClient
import com.creeperof.blink.protocol.LanNetworkUtils
import com.creeperof.blink.protocol.TcpClipboardFrame
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class ClipboardHistoryEntry(
    val sender: String,
    val text: String,
    val timestampMs: Long,
    val isOutgoing: Boolean,
    val imageFilePath: String? = null,
    val mimeType: String? = null,
    val imageWidth: Int = 0,
    val imageHeight: Int = 0
) {
    val isImage: Boolean get() = !imageFilePath.isNullOrBlank()
}

data class ClipboardSyncState(
    val isRunning: Boolean = false,
    val port: Int = ClipboardSyncProtocol.DEFAULT_PORT,
    val roomKey: String = "",
    val deviceName: String = Build.MODEL?.takeIf { it.isNotBlank() } ?: "Blink-Android",
    val onlinePeers: List<ClipboardPeer> = emptyList(),
    val history: List<ClipboardHistoryEntry> = emptyList(),
    val latestReceivedImagePath: String? = null,
    val latestReceivedImageMime: String? = null,
    val latestReceivedImageSender: String? = null,
    val latestReceivedImageDims: String? = null,
    val lastError: String? = null
)

object ClipboardSyncManager {
    private const val CLIP_IMAGE_CACHE_DIR = "clipboard_images"
    private const val MAX_CACHED_CLIP_IMAGES = 32
    private const val MAX_CACHED_CLIP_BYTES = 128L * 1024L * 1024L // 128 MB
    private const val CLIP_IMAGE_TTL_MS = 24L * 3600L * 1000L // 24h
    private const val MAX_DECODE_SOURCE_BYTES = 48 * 1024 * 1024 // 48 MB input guard

    private sealed interface OutboundClipJob {
        data class TextJob(val packet: String, val rawUtf8Len: Int, val port: Int) : OutboundClipJob
        data class ImageJob(val headerBytes: ByteArray, val rawImageBytes: ByteArray, val port: Int) : OutboundClipJob
    }

    private data class PreparedWireImage(
        val mime: String,
        val width: Int,
        val height: Int,
        val encodedBytes: ByteArray,
        val digest: ByteArray
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    @Volatile private var deviceId: String = LanNetworkUtils.getDeviceId()
    @Volatile private var guard = ClipboardStormGuard(deviceId)

    private val _state = MutableStateFlow(ClipboardSyncState())
    val state: StateFlow<ClipboardSyncState> = _state.asStateFlow()

    private var listenerJob: Job? = null
    private var tcpListenerJob: Job? = null
    private var senderWorkerJob: Job? = null
    private var screenshotRetryJob: Job? = null
    private var outboundChannel: Channel<OutboundClipJob>? = null
    private var socket: DatagramSocket? = null
    private var tcpServerSocket: ServerSocket? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var clipListener: ClipboardManager.OnPrimaryClipChangedListener? = null
    private var screenshotObserver: ContentObserver? = null
    private var appContext: Context? = null
    private val peersMap = LinkedHashMap<String, ClipboardPeer>()
    private val pushedScreenshotIds = LinkedHashSet<Long>()
    private val ownSavedGalleryNames = LinkedHashSet<String>()

    fun start(
        context: Context,
        roomKey: String = _state.value.roomKey,
        port: Int = ClipboardSyncProtocol.DEFAULT_PORT,
        persistPreference: Boolean = true
    ) {
        val ctx = context.applicationContext
        appContext = ctx
        val persistentId = LanNetworkUtils.getDeviceId(ctx)
        if (persistentId != deviceId) {
            deviceId = persistentId
            guard = ClipboardStormGuard(persistentId)
        }
        stopInternal()

        if (persistPreference) {
            val settings = AppSettingsStore(ctx)
            settings.clipboardSyncEnabled = true
            settings.clipboardPort = port
            settings.clipboardRoomKey = roomKey
        }

        val channel = Channel<OutboundClipJob>(Channel.CONFLATED)
        outboundChannel = channel

        _state.update {
            it.copy(
                isRunning = true,
                roomKey = roomKey,
                port = port,
                lastError = null
            )
        }

        // Start foreground service so Android keeps UDP/TCP listeners & screenshot observer alive
        runCatching {
            val intent = Intent(ctx, ClipboardSyncService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(intent)
            } else {
                ctx.startService(intent)
            }
        }
        BlinkResidentService.refreshIfRunning(ctx)
        ClipboardFloatingBallManager.syncState(ctx)

        scope.launch {
            pruneClipboardImageCache(ctx)
        }

        registerClipboardListener(ctx)
        registerScreenshotObserver(ctx)
        startOutboundSenderWorker(channel)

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
                runCatching { ctx.stopService(Intent(ctx, ClipboardSyncService::class.java)) }
                BlinkResidentService.refreshIfRunning(ctx)
                ClipboardFloatingBallManager.syncState(ctx)
            }.getOrNull() ?: return@launch

            socket = ds
            startTcpListener(port)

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

    private fun startOutboundSenderWorker(channel: Channel<OutboundClipJob>) {
        senderWorkerJob?.cancel()
        senderWorkerJob = scope.launch {
            for (job in channel) {
                if (!isActive || !_state.value.isRunning) break
                when (job) {
                    is OutboundClipJob.TextJob -> deliverTextOverTcpWithFallback(job)
                    is OutboundClipJob.ImageJob -> deliverImageOverTcp(job)
                }
            }
        }
    }

    private fun startTcpListener(port: Int) {
        tcpListenerJob?.cancel()
        runCatching { tcpServerSocket?.close() }
        tcpServerSocket = null

        tcpListenerJob = scope.launch {
            val ss = runCatching {
                ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(port))
                }
            }.getOrNull() ?: return@launch
            tcpServerSocket = ss
            try {
                while (isActive && _state.value.isRunning && !ss.isClosed) {
                    val client = runCatching { ss.accept() }.getOrNull() ?: break
                    scope.launch {
                        client.use { sock ->
                            runCatching {
                                sock.soTimeout = ClipboardSyncProtocol.TCP_IO_TIMEOUT_MS
                                sock.tcpNoDelay = true
                                val srcIp = sock.inetAddress?.hostAddress.orEmpty()
                                val frame = ClipboardSyncProtocol.readTcpClipboardFrame(sock.getInputStream())
                                val nowMs = System.currentTimeMillis()
                                when (frame) {
                                    is TcpClipboardFrame.Text -> handleIncomingPacket(frame.rawPacket, srcIp, nowMs)
                                    is TcpClipboardFrame.Image -> handleIncomingImagePayload(frame.rawPayload, srcIp, nowMs)
                                    null -> Unit
                                }
                            }
                        }
                    }
                }
            } finally {
                runCatching { ss.close() }
            }
        }
    }

    fun stop(context: Context, persistPreference: Boolean = true) {
        val appCtx = context.applicationContext
        if (persistPreference) {
            AppSettingsStore(appCtx).clipboardSyncEnabled = false
        }
        stopInternal()
        runCatching {
            appCtx.stopService(Intent(appCtx, ClipboardSyncService::class.java))
        }
        BlinkResidentService.refreshIfRunning(appCtx)
        ClipboardFloatingBallManager.syncState(appCtx)
    }

    fun pushLocalText(text: String, forceManual: Boolean = false): Boolean {
        val st = _state.value
        if (!st.isRunning || text.isEmpty()) return false
        val utf8Len = text.toByteArray(Charsets.UTF_8).size
        val now = System.currentTimeMillis()
        val (seq, hash) = guard.shouldBroadcastLocal(text, now, forceManual = forceManual) ?: return false
        val pkt = ClipboardSyncProtocol.buildClipPacket(
            originId = deviceId,
            seq = seq,
            sha256 = hash,
            roomKey = st.roomKey,
            senderName = st.deviceName,
            utf8Text = text
        )
        if (utf8Len <= ClipboardSyncProtocol.MAX_UDP_FAST_BYTES) {
            scope.launch { broadcastAndUnicast(pkt, st.port) }
        } else {
            outboundChannel?.trySend(OutboundClipJob.TextJob(pkt, utf8Len, st.port))
        }
        recordHistory(
            ClipboardHistoryEntry(
                sender = st.deviceName,
                text = text,
                timestampMs = now,
                isOutgoing = true
            )
        )
        return true
    }

    fun pushSharedImageWithAutoStart(
        context: Context,
        uri: Uri,
        onResult: ((Boolean, String) -> Unit)? = null
    ) {
        val ctx = context.applicationContext
        if (!_state.value.isRunning) {
            val settings = AppSettingsStore(ctx)
            start(ctx, roomKey = settings.clipboardRoomKey, port = settings.clipboardPort)
        }
        scope.launch {
            if (synchronized(peersMap) { peersMap.isEmpty() }) {
                sendHelloBroadcast(isAck = false)
                var waited = 0
                while (waited < 1200 && synchronized(peersMap) { peersMap.isEmpty() }) {
                    delay(150L)
                    waited += 150
                }
            }
            pushLocalImageUri(ctx, uri, saveLocalPreviewCopy = true, forceManual = true, onResult = onResult)
        }
    }

    fun pushSharedTextWithAutoStart(
        context: Context,
        text: String,
        onResult: ((Boolean, String) -> Unit)? = null
    ) {
        val ctx = context.applicationContext
        if (!_state.value.isRunning) {
            val settings = AppSettingsStore(ctx)
            start(ctx, roomKey = settings.clipboardRoomKey, port = settings.clipboardPort)
        }
        scope.launch {
            if (synchronized(peersMap) { peersMap.isEmpty() }) {
                sendHelloBroadcast(isAck = false)
                var waited = 0
                while (waited < 900 && synchronized(peersMap) { peersMap.isEmpty() }) {
                    delay(150L)
                    waited += 150
                }
            }
            val ok = pushLocalText(text, forceManual = true)
            onResult?.let { cb ->
                mainHandler.post {
                    cb(ok, if (ok) "已将分享文本推送到电脑剪贴板" else "分享文本发送过于频繁，请稍候重试")
                }
            }
        }
    }

    fun pushLocalImageUri(
        context: Context,
        uri: Uri,
        saveLocalPreviewCopy: Boolean = true,
        forceManual: Boolean = false,
        onResult: ((Boolean, String) -> Unit)? = null
    ) {
        val ctx = context.applicationContext
        appContext = ctx
        if (!_state.value.isRunning) {
            onResult?.let { cb -> mainHandler.post { cb(false, "请先开启局域网剪贴板同步") } }
            return
        }
        scope.launch {
            val prepared = prepareWireImageFromUri(ctx, uri)
            if (prepared == null) {
                onResult?.let { cb -> mainHandler.post { cb(false, "图片读取或编码失败（上限 16 MB）") } }
                return@launch
            }
            val sent = pushPreparedImageInternal(ctx, prepared, saveLocalPreviewCopy, forceManual = forceManual)
            onResult?.let { cb ->
                val msg = when {
                    sent -> "已推送图片 (${prepared.width}×${prepared.height}) 到在线电脑"
                    synchronized(peersMap) { peersMap.isEmpty() } -> "暂无在线电脑端设备（请确认电脑端已开启剪贴板同步）"
                    else -> "图片与最近一次同步内容相同，已自动去重"
                }
                mainHandler.post { cb(sent, msg) }
            }
        }
    }

    private fun pushPreparedImageInternal(
        ctx: Context,
        prepared: PreparedWireImage,
        saveLocalPreviewCopy: Boolean,
        forceManual: Boolean = false
    ): Boolean {
        val st = _state.value
        if (!st.isRunning) return false
        val now = System.currentTimeMillis()
        prunePeers(now)
        val hasPeers = synchronized(peersMap) { peersMap.isNotEmpty() }
        if (!hasPeers) return false

        val (seq, sha) = guard.shouldBroadcastLocalImage(
            rawImageBytes = prepared.encodedBytes,
            digest = prepared.digest,
            nowMs = now,
            forceManual = forceManual
        ) ?: return false

        val headerBytes = runCatching {
            ClipboardSyncProtocol.buildClipImageHeaderBytes(
                originId = deviceId,
                seq = seq,
                sha256 = sha,
                roomKey = st.roomKey,
                senderName = st.deviceName,
                mime = prepared.mime,
                width = prepared.width,
                height = prepared.height
            )
        }.getOrNull() ?: return false

        if (headerBytes.size + prepared.encodedBytes.size > ClipboardSyncProtocol.MAX_TCP_IMAGE_FRAME_BYTES) {
            return false
        }

        val previewFile = if (saveLocalPreviewCopy) {
            writeImageToRollingCache(ctx, prepared.encodedBytes, prepared.mime, sha, now)
        } else {
            null
        }

        outboundChannel?.trySend(
            OutboundClipJob.ImageJob(
                headerBytes = headerBytes,
                rawImageBytes = prepared.encodedBytes,
                port = st.port
            )
        )

        recordHistory(
            ClipboardHistoryEntry(
                sender = st.deviceName,
                text = "[图片 ${prepared.width}×${prepared.height}]",
                timestampMs = now,
                isOutgoing = true,
                imageFilePath = previewFile?.absolutePath,
                mimeType = prepared.mime,
                imageWidth = prepared.width,
                imageHeight = prepared.height
            )
        )
        return true
    }

    fun pushCurrentAndroidClipboard(
        context: Context,
        onResult: ((Boolean, String) -> Unit)? = null
    ): Boolean {
        val ctx = context.applicationContext
        if (!_state.value.isRunning) {
            onResult?.invoke(false, "请先开启局域网剪贴板同步")
            return false
        }
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val clip = cm?.primaryClip?.takeIf { it.itemCount > 0 }
        if (clip == null) {
            onResult?.invoke(false, "当前系统剪贴板为空")
            return false
        }
        return pushClipDataDirectly(
            context = ctx,
            clip = clip,
            emptyHint = "当前系统剪贴板为空",
            onResult = onResult
        )
    }

    /**
     * Pushes an explicit [ClipData] (from system clipboard transient-focus read or drag-and-drop
     * onto the on-demand floating capsule) to connected PCs, prioritizing image URIs then text.
     */
    fun pushClipDataDirectly(
        context: Context,
        clip: ClipData?,
        emptyHint: String = "未识别到可发送的文本或图片",
        onResult: ((Boolean, String) -> Unit)? = null
    ): Boolean {
        val ctx = context.applicationContext
        if (!_state.value.isRunning) {
            onResult?.invoke(false, "请先开启局域网剪贴板同步")
            return false
        }
        if (clip == null || clip.itemCount <= 0) {
            onResult?.invoke(false, emptyHint)
            return false
        }

        for (i in 0 until clip.itemCount) {
            val item = clip.getItemAt(i)
            val uri = item.uri ?: continue
            if (isOwnClipboardFileProviderUri(ctx, uri)) {
                val cachedFile = resolveOwnCachedImageFile(ctx, uri)
                if (cachedFile != null && cachedFile.isFile) {
                    pushLocalImageUri(
                        context = ctx,
                        uri = Uri.fromFile(cachedFile),
                        saveLocalPreviewCopy = false,
                        forceManual = true,
                        onResult = onResult
                    )
                    return true
                }
                if (clip.itemCount == 1) {
                    onResult?.invoke(false, "当前剪贴板图片来自远端同步缓存")
                    return false
                }
                continue
            }
            val mime = resolveClipUriMime(ctx, clip, uri)
            if (mime != null && mime.startsWith("image/", ignoreCase = true)) {
                pushLocalImageUri(
                    context = ctx,
                    uri = uri,
                    saveLocalPreviewCopy = true,
                    forceManual = true,
                    onResult = onResult
                )
                return true
            }
        }

        val textParts = ArrayList<String>(clip.itemCount)
        for (i in 0 until clip.itemCount) {
            val part = extractSafeTextFromClipItem(ctx, clip.getItemAt(i))
            if (!part.isNullOrEmpty()) {
                textParts.add(part)
            }
        }
        val combinedText = textParts.joinToString("\n")
        if (combinedText.isEmpty()) {
            onResult?.invoke(false, emptyHint)
            return false
        }

        val pushed = pushLocalText(combinedText, forceManual = true)
        val hasPeers = synchronized(peersMap) { peersMap.isNotEmpty() }
        val feedbackMsg = when {
            pushed && hasPeers -> "已将文本推送到在线电脑 (${_state.value.onlinePeers.size} 台)"
            pushed -> "已向局域网广播剪贴板文本"
            else -> "点击过快，请稍候再试"
        }
        onResult?.invoke(pushed, feedbackMsg)
        return pushed
    }

    /**
     * Android 10+ foreground resync: silently checks the system clipboard when the app regains
     * focus and pushes text or copied image URI if changed (deduplicated by ClipboardStormGuard).
     */
    fun syncCurrentClipboardSilently(context: Context) {
        if (!_state.value.isRunning) return
        val ctx = context.applicationContext
        val action = Runnable {
            if (!_state.value.isRunning) return@Runnable
            inspectAndPushPrimaryClip(ctx)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action.run()
        } else {
            mainHandler.post(action)
        }
    }

    private fun inspectAndPushPrimaryClip(ctx: Context) {
        runCatching {
            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return@runCatching
            val clip = cm.primaryClip?.takeIf { it.itemCount > 0 } ?: return@runCatching
            val item = clip.getItemAt(0)
            val uri = item.uri
            if (uri != null) {
                // Never echo or coerce our own FileProvider image URI back as text or image
                if (isOwnClipboardFileProviderUri(ctx, uri)) return@runCatching
                val mime = resolveClipUriMime(ctx, clip, uri)
                if (mime != null && mime.startsWith("image/", ignoreCase = true)) {
                    pushLocalImageUri(ctx, uri, saveLocalPreviewCopy = true)
                    return@runCatching
                }
            }
            val text = extractSafeTextFromClipItem(ctx, item)
            if (!text.isNullOrEmpty()) {
                pushLocalText(text)
            }
        }
    }

    private fun extractSafeTextFromClipItem(ctx: Context, item: ClipData.Item): String? {
        val direct = item.text?.toString()
        if (!direct.isNullOrEmpty()) return direct
        if (item.uri != null) return null
        return item.coerceToText(ctx)?.toString()?.takeIf { it.isNotEmpty() }
    }

    private fun resolveClipUriMime(ctx: Context, clip: ClipData, uri: Uri): String? {
        val crType = runCatching { ctx.contentResolver.getType(uri) }.getOrNull()
        if (!crType.isNullOrBlank()) return crType
        val desc = clip.description
        for (i in 0 until desc.mimeTypeCount) {
            val mt = desc.getMimeType(i)
            if (mt.startsWith("image/", ignoreCase = true)) return mt
        }
        return null
    }

    private fun isOwnClipboardFileProviderUri(ctx: Context, uri: Uri): Boolean {
        val expectedAuth = "${ctx.packageName}.fileprovider"
        return uri.scheme == "content" &&
            uri.authority.equals(expectedAuth, ignoreCase = true) &&
            uri.encodedPath.orEmpty().contains(CLIP_IMAGE_CACHE_DIR)
    }

    private fun resolveOwnCachedImageFile(ctx: Context, uri: Uri): File? {
        val fileName = uri.lastPathSegment?.substringAfterLast('/') ?: return null
        val candidate = File(File(ctx.cacheDir, CLIP_IMAGE_CACHE_DIR), fileName)
        return candidate.takeIf { it.exists() && it.isFile }
    }

    private fun handleIncomingPacket(msg: String, srcIp: String, nowMs: Long) {
        val st = _state.value
        val expectedRoom = ClipboardSyncProtocol.roomHash(st.roomKey)

        val hello = ClipboardSyncProtocol.parseHelloPacket(msg)
        if (hello != null) {
            if (hello.originId.isEmpty() || hello.originId == deviceId) return
            if (hello.roomHash != expectedRoom) return
            val ip = LanDiscoveryClient.selectReachableIp(hello.advertisedIp, srcIp)
            if (ip.isEmpty() || ip.startsWith("127.")) return
            val metadataChanged = synchronized(peersMap) {
                upsertPeerAndCheckMetadataChanged(
                    peersMap,
                    ClipboardPeer(
                        deviceId = hello.originId,
                        deviceName = hello.deviceName,
                        ip = ip,
                        port = hello.port,
                        lastSeenMs = nowMs
                    )
                )
            }
            if (metadataChanged) {
                publishPeers()
            }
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

        refreshKnownPeerFromPacket(clip.originId, clip.senderName, srcIp, st.port, nowMs)

        recordHistory(
            ClipboardHistoryEntry(
                sender = clip.senderName,
                text = clip.text,
                timestampMs = nowMs,
                isOutgoing = false
            )
        )
        applyToAndroidClipboard(clip.text)
        appContext?.let { ctx ->
            ClipboardSyncService.postIncomingTextNotification(ctx, clip.senderName, clip.text)
        }
    }

    private fun handleIncomingImagePayload(payload: ByteArray, srcIp: String, nowMs: Long) {
        val ctx = appContext ?: return
        val st = _state.value
        if (!st.isRunning) return
        val expectedRoom = ClipboardSyncProtocol.roomHash(st.roomKey)

        val pkt = ClipboardSyncProtocol.parseClipImagePayload(payload) ?: return
        if (pkt.roomHash != expectedRoom) return
        if (pkt.originId.isEmpty() || pkt.originId == deviceId) return

        val decodedInfo = decodeBytesForDigest(pkt.rawBytes) ?: return
        val (realW, realH, digest) = decodedInfo

        if (!guard.shouldAcceptRemote(pkt.originId, pkt.seq, pkt.sha256, nowMs)) return
        guard.recordRemoteImageDigest(digest, nowMs)

        refreshKnownPeerFromPacket(pkt.originId, pkt.senderName, srcIp, st.port, nowMs)

        val savedFile = writeImageToRollingCache(ctx, pkt.rawBytes, pkt.mime, pkt.sha256, nowMs) ?: return
        applyImageToAndroidClipboard(ctx, savedFile, pkt.mime)

        val dimsText = "${realW}×${realH}"
        _state.update { cur ->
            val entry = ClipboardHistoryEntry(
                sender = pkt.senderName,
                text = "[图片 $dimsText]",
                timestampMs = nowMs,
                isOutgoing = false,
                imageFilePath = savedFile.absolutePath,
                mimeType = pkt.mime,
                imageWidth = realW,
                imageHeight = realH
            )
            cur.copy(
                history = (listOf(entry) + cur.history).take(30),
                latestReceivedImagePath = savedFile.absolutePath,
                latestReceivedImageMime = pkt.mime,
                latestReceivedImageSender = pkt.senderName,
                latestReceivedImageDims = dimsText
            )
        }
        ClipboardSyncService.notifyStatusChanged(ctx)
        ClipboardSyncService.postIncomingImageNotification(
            context = ctx,
            senderName = pkt.senderName,
            imageFile = savedFile,
            mimeType = pkt.mime,
            width = realW,
            height = realH
        )
    }

    private fun refreshKnownPeerFromPacket(
        originId: String,
        senderName: String,
        srcIp: String,
        defaultPort: Int,
        nowMs: Long
    ) {
        if (srcIp.isEmpty() || srcIp.startsWith("127.")) return
        val metadataChanged = synchronized(peersMap) {
            val existing = peersMap[originId]
            val updated = existing?.copy(
                ip = srcIp,
                deviceName = senderName.ifBlank { existing.deviceName },
                lastSeenMs = nowMs
            ) ?: ClipboardPeer(
                deviceId = originId,
                deviceName = senderName.ifBlank { "Blink-PC" },
                ip = srcIp,
                port = defaultPort,
                lastSeenMs = nowMs
            )
            upsertPeerAndCheckMetadataChanged(peersMap, updated)
        }
        if (metadataChanged) {
            publishPeers()
        }
    }

    private fun applyToAndroidClipboard(text: String) {
        val ctx = appContext ?: return
        val writeAction = Runnable {
            runCatching {
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("Blink Clipboard", text))
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            writeAction.run()
        } else {
            mainHandler.post(writeAction)
        }
    }

    fun applyImageToAndroidClipboard(
        context: Context,
        imageFile: File,
        mimeType: String? = null
    ): Boolean {
        if (!imageFile.exists() || !imageFile.isFile) return false
        val ctx = context.applicationContext
        return runCatching {
            val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", imageFile)
            val resolvedMime = mimeType?.takeIf { it.startsWith("image/", ignoreCase = true) }
                ?: mimeForExtension(imageFile.extension)
            // Explicit image/* ClipDescription ensures Android's system clipboard and rich IMEs
            // (Gboard / Xiaomi / Samsung / Sogou / WeChat) immediately display the image without
            // downgrading FileProvider URIs to generic text/uri-list.
            val desc = ClipDescription(
                "Blink Screenshot",
                arrayOf(resolvedMime, ClipDescription.MIMETYPE_TEXT_URILIST)
            )
            val clip = ClipData(desc, ClipData.Item(uri))
            runCatching {
                val defaultIme = Settings.Secure.getString(
                    ctx.contentResolver,
                    Settings.Secure.DEFAULT_INPUT_METHOD
                )?.substringBefore('/')?.trim()
                if (!defaultIme.isNullOrEmpty()) {
                    ctx.grantUriPermission(defaultIme, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }
            val writeAction = Runnable {
                runCatching {
                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(clip)
                }
            }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                writeAction.run()
            } else {
                mainHandler.post(writeAction)
            }
            true
        }.getOrDefault(false)
    }

    fun createShareImageIntent(context: Context, imageFile: File, mimeType: String?): Intent? {
        if (!imageFile.exists() || !imageFile.isFile) return null
        val ctx = context.applicationContext
        val uri = runCatching {
            FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", imageFile)
        }.getOrNull() ?: return null
        val resolvedMime = mimeType?.takeIf { it.startsWith("image/") } ?: mimeForExtension(imageFile.extension)
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = resolvedMime
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri("Blink Screenshot", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, resolvedMime)
            clipData = ClipData.newRawUri("Blink Screenshot", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(sendIntent, "选择分享到或使用什么软件打开").apply {
            putExtra(Intent.EXTRA_INITIAL_INTENTS, arrayOf<Parcelable>(viewIntent))
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    fun saveClipboardImageToGallery(context: Context, imageFile: File): File? {
        if (!imageFile.exists() || !imageFile.isFile) return null
        val ctx = context.applicationContext
        return runCatching {
            val picturesRoot = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
            val blinkDir = File(picturesRoot, "Blink").apply { mkdirs() }
            val ext = imageFile.extension.ifBlank { "png" }
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            var dest = File(blinkDir, "Blink_Clip_$stamp.$ext")
            var idx = 1
            while (dest.exists()) {
                dest = File(blinkDir, "Blink_Clip_${stamp}_$idx.$ext")
                idx++
            }
            imageFile.inputStream().use { input ->
                dest.outputStream().use { output -> input.copyTo(output) }
            }
            synchronized(ownSavedGalleryNames) {
                if (ownSavedGalleryNames.size >= 64) {
                    val first = ownSavedGalleryNames.firstOrNull()
                    if (first != null) ownSavedGalleryNames.remove(first)
                }
                ownSavedGalleryNames.add(dest.name)
            }
            MediaScannerConnection.scanFile(
                ctx,
                arrayOf(dest.absolutePath),
                arrayOf(mimeForExtension(ext)),
                null
            )
            dest
        }.getOrNull()
    }

    private fun writeImageToRollingCache(
        ctx: Context,
        rawBytes: ByteArray,
        mime: String,
        sha256: String,
        nowMs: Long
    ): File? {
        return runCatching {
            val dir = File(ctx.cacheDir, CLIP_IMAGE_CACHE_DIR).apply { mkdirs() }
            val nomedia = File(dir, ".nomedia")
            if (!nomedia.exists()) runCatching { nomedia.createNewFile() }

            val ext = when (mime.lowercase()) {
                "image/jpeg" -> "jpg"
                "image/webp" -> "webp"
                else -> "png"
            }
            val target = File(dir, "clip_${nowMs}_${sha256.take(8)}.$ext")
            val tmp = File(dir, "${target.name}.tmp")
            tmp.writeBytes(rawBytes)
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            pruneClipboardImageCache(ctx, nowMs)
            target
        }.getOrNull()
    }

    private fun pruneClipboardImageCache(ctx: Context, nowMs: Long = System.currentTimeMillis()) {
        runCatching {
            val dir = File(ctx.cacheDir, CLIP_IMAGE_CACHE_DIR)
            if (!dir.isDirectory) return
            val files = dir.listFiles()
                ?.filter { it.isFile && it.name != ".nomedia" && !it.name.endsWith(".tmp") }
                ?.sortedByDescending { it.lastModified() }
                ?: return

            var keptCount = 0
            var keptBytes = 0L
            for (f in files) {
                val expired = (nowMs - f.lastModified()) > CLIP_IMAGE_TTL_MS
                val len = f.length()
                if (expired || keptCount >= MAX_CACHED_CLIP_IMAGES || (keptBytes + len) > MAX_CACHED_CLIP_BYTES) {
                    runCatching { f.delete() }
                } else {
                    keptCount++
                    keptBytes += len
                }
            }
        }
    }

    private fun decodeBytesForDigest(rawBytes: ByteArray): Triple<Int, Int, ByteArray>? {
        return runCatching {
            val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, boundsOpts)
            val origW = boundsOpts.outWidth
            val origH = boundsOpts.outHeight
            if (origW !in 1..16384 || origH !in 1..16384) return null

            var sample = 1
            while ((origW / sample).toLong() * (origH / sample).toLong() > 16_000_000L) {
                sample *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inPremultiplied = false
            }
            val bmp = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, decodeOpts) ?: return null
            try {
                val digest = ClipboardSyncProtocol.computeWhiteComposited16x16RgbDigest(
                    width = bmp.width,
                    height = bmp.height,
                    isPremultiplied = bmp.isPremultiplied
                ) { y, rowBuf ->
                    bmp.getPixels(rowBuf, 0, bmp.width, 0, y, bmp.width, 1)
                }
                Triple(origW, origH, digest)
            } finally {
                bmp.recycle()
            }
        }.getOrNull()
    }

    private fun prepareWireImageFromUri(ctx: Context, uri: Uri): PreparedWireImage? {
        return runCatching {
            val rawBytes = ctx.contentResolver.openInputStream(uri)?.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(64 * 1024)
                var total = 0
                while (true) {
                    val r = input.read(buf)
                    if (r <= 0) break
                    total += r
                    if (total > MAX_DECODE_SOURCE_BYTES) return null
                    out.write(buf, 0, r)
                }
                out.toByteArray()
            } ?: return null
            if (rawBytes.isEmpty()) return null

            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, bounds)
            val origW = bounds.outWidth
            val origH = bounds.outHeight
            val detectedMime = bounds.outMimeType?.lowercase().orEmpty()
            if (origW !in 1..16384 || origH !in 1..16384) return null

            var sample = 1
            while ((origW / sample).toLong() * (origH / sample).toLong() > 16_000_000L) {
                sample *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inPremultiplied = false
            }
            val bmp = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, decodeOpts) ?: return null
            try {
                val digest = ClipboardSyncProtocol.computeWhiteComposited16x16RgbDigest(
                    width = bmp.width,
                    height = bmp.height,
                    isPremultiplied = bmp.isPremultiplied
                ) { y, rowBuf ->
                    bmp.getPixels(rowBuf, 0, bmp.width, 0, y, bmp.width, 1)
                }

                // Zero-reencode fast path when source is already wire-compatible PNG/JPEG/WebP <= 16 MB
                if (sample == 1 &&
                    detectedMime in ClipboardSyncProtocol.SUPPORTED_IMAGE_MIMES &&
                    rawBytes.size <= ClipboardSyncProtocol.MAX_CLIP_IMAGE_RAW_BYTES
                ) {
                    return PreparedWireImage(
                        mime = detectedMime,
                        width = origW,
                        height = origH,
                        encodedBytes = rawBytes,
                        digest = digest
                    )
                }

                // Try lossless PNG first for moderate-resolution screenshots if original wasn't an oversized PNG
                if (detectedMime != "image/png" && bmp.width.toLong() * bmp.height.toLong() <= 4_096L * 2_160L) {
                    val pngOut = ByteArrayOutputStream()
                    if (bmp.compress(Bitmap.CompressFormat.PNG, 100, pngOut) &&
                        pngOut.size() in 1..ClipboardSyncProtocol.MAX_CLIP_IMAGE_RAW_BYTES
                    ) {
                        return PreparedWireImage(
                            mime = "image/png",
                            width = bmp.width,
                            height = bmp.height,
                            encodedBytes = pngOut.toByteArray(),
                            digest = digest
                        )
                    }
                }

                // White-composited JPEG fallback matching Windows v2.9.3 quality tiers (90 -> 78 -> 62)
                val whiteBmp = Bitmap.createBitmap(bmp.width, bmp.height, Bitmap.Config.ARGB_8888)
                try {
                    val canvas = Canvas(whiteBmp)
                    canvas.drawColor(Color.WHITE)
                    val drawSource = if (bmp.isPremultiplied) {
                        bmp
                    } else {
                        bmp.copy(Bitmap.Config.ARGB_8888, false) ?: bmp
                    }
                    try {
                        canvas.drawBitmap(drawSource, 0f, 0f, null)
                    } finally {
                        if (drawSource !== bmp) drawSource.recycle()
                    }
                    for (quality in intArrayOf(90, 78, 62)) {
                        val jpgOut = ByteArrayOutputStream()
                        if (whiteBmp.compress(Bitmap.CompressFormat.JPEG, quality, jpgOut) &&
                            jpgOut.size() in 1..ClipboardSyncProtocol.MAX_CLIP_IMAGE_RAW_BYTES
                        ) {
                            return PreparedWireImage(
                                mime = "image/jpeg",
                                width = whiteBmp.width,
                                height = whiteBmp.height,
                                encodedBytes = jpgOut.toByteArray(),
                                digest = digest
                            )
                        }
                    }
                } finally {
                    whiteBmp.recycle()
                }
                null
            } finally {
                bmp.recycle()
            }
        }.getOrNull()
    }

    private fun registerClipboardListener(ctx: Context) {
        mainHandler.post {
            runCatching {
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return@post
                val listener = ClipboardManager.OnPrimaryClipChangedListener {
                    if (!_state.value.isRunning) return@OnPrimaryClipChangedListener
                    inspectAndPushPrimaryClip(ctx)
                }
                clipListener = listener
                cm.addPrimaryClipChangedListener(listener)
            }
        }
    }

    private fun registerScreenshotObserver(ctx: Context) {
        unregisterScreenshotObserver(ctx)
        val observer = object : ContentObserver(mainHandler) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                if (!_state.value.isRunning) return
                scheduleScreenshotInspection(ctx, delayMs = 150L)
            }
        }
        val registered = runCatching {
            ctx.contentResolver.registerContentObserver(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                true,
                observer
            )
            true
        }.getOrDefault(false)
        if (registered) {
            screenshotObserver = observer
        }
    }

    private fun unregisterScreenshotObserver(ctx: Context?) {
        screenshotRetryJob?.cancel()
        screenshotRetryJob = null
        val obs = screenshotObserver ?: return
        screenshotObserver = null
        if (ctx != null) {
            runCatching { ctx.contentResolver.unregisterContentObserver(obs) }
        }
    }

    private fun scheduleScreenshotInspection(ctx: Context, delayMs: Long, allowPendingRetry: Boolean = true) {
        screenshotRetryJob?.cancel()
        screenshotRetryJob = scope.launch {
            delay(delayMs)
            if (!_state.value.isRunning) return@launch
            checkLatestSystemScreenshot(ctx, allowPendingRetry)
        }
    }

    private fun checkLatestSystemScreenshot(ctx: Context, allowPendingRetry: Boolean) {
        runCatching {
            val projection = mutableListOf(
                MediaStore.Images.Media._ID,
                MediaStore.Images.Media.DISPLAY_NAME,
                MediaStore.Images.Media.DATE_ADDED,
                MediaStore.Images.Media.SIZE
            ).apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    add(MediaStore.Images.Media.RELATIVE_PATH)
                    add(MediaStore.Images.Media.IS_PENDING)
                } else {
                    @Suppress("DEPRECATION")
                    add(MediaStore.Images.Media.DATA)
                }
            }.toTypedArray()

            val minDateAddedSec = (System.currentTimeMillis() / 1000L) - 15L
            val selection = "${MediaStore.Images.Media.DATE_ADDED} >= ?"
            val selectionArgs = arrayOf(minDateAddedSec.toString())
            val sortOrder = "${MediaStore.Images.Media.DATE_ADDED} DESC, ${MediaStore.Images.Media._ID} DESC"

            ctx.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                sortOrder
            )?.use { cursor ->
                var scanned = 0
                while (cursor.moveToNext() && scanned < 4) {
                    scanned++
                    val id = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID))
                    val name = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)).orEmpty()
                    val size = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Images.Media.SIZE))
                    val pathInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.Images.Media.RELATIVE_PATH)).orEmpty()
                    } else {
                        @Suppress("DEPRECATION")
                        cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATA)).orEmpty()
                    }
                    val isPending = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        cursor.getInt(cursor.getColumnIndexOrThrow(MediaStore.Images.Media.IS_PENDING)) != 0
                    } else {
                        false
                    }

                    if (pathInfo.contains("Pictures/Blink", ignoreCase = true) ||
                        synchronized(ownSavedGalleryNames) { name in ownSavedGalleryNames }
                    ) {
                        continue
                    }

                    val combined = "$pathInfo/$name"
                    val looksLikeScreenshot = combined.contains("screenshot", ignoreCase = true) ||
                        combined.contains("截屏") ||
                        combined.contains("截图")
                    if (!looksLikeScreenshot) continue

                    synchronized(pushedScreenshotIds) {
                        if (id in pushedScreenshotIds) return
                    }

                    if (isPending || size <= 0L) {
                        if (allowPendingRetry) {
                            scheduleScreenshotInspection(ctx, delayMs = 450L, allowPendingRetry = false)
                        }
                        return
                    }

                    synchronized(pushedScreenshotIds) {
                        if (!pushedScreenshotIds.add(id)) return
                        if (pushedScreenshotIds.size > 128) {
                            val oldest = pushedScreenshotIds.firstOrNull()
                            if (oldest != null) pushedScreenshotIds.remove(oldest)
                        }
                    }

                    val contentUri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                    val prepared = prepareWireImageFromUri(ctx, contentUri) ?: return
                    pushPreparedImageInternal(ctx, prepared, saveLocalPreviewCopy = true)
                    return
                }
            }
        }
    }

    private fun stopInternal() {
        _state.update { it.copy(isRunning = false, onlinePeers = emptyList()) }
        outboundChannel?.close()
        outboundChannel = null
        senderWorkerJob?.cancel()
        senderWorkerJob = null
        listenerJob?.cancel()
        listenerJob = null
        tcpListenerJob?.cancel()
        tcpListenerJob = null
        runCatching { socket?.close() }
        socket = null
        runCatching { tcpServerSocket?.close() }
        tcpServerSocket = null
        runCatching { if (multicastLock?.isHeld == true) multicastLock?.release() }
        multicastLock = null
        synchronized(peersMap) { peersMap.clear() }
        val ctx = appContext
        unregisterScreenshotObserver(ctx)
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
        if (ctx != null) {
            ClipboardFloatingBallManager.syncState(ctx)
        }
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

    private fun deliverTextOverTcpWithFallback(job: OutboundClipJob.TextJob) {
        val payloadBytes = job.packet.toByteArray(Charsets.UTF_8)
        if (payloadBytes.size > ClipboardSyncProtocol.MAX_TCP_FRAME_BYTES) return
        val known = synchronized(peersMap) { peersMap.values.toList() }
        if (known.isEmpty()) {
            if (job.rawUtf8Len <= ClipboardSyncProtocol.MAX_UDP_FALLBACK_BYTES) {
                broadcastAndUnicast(job.packet, job.port)
            }
            return
        }
        for (peer in known) {
            if (!_state.value.isRunning) break
            val tcpOk = sendTcpSegmentsToPeer(
                partA = payloadBytes,
                partB = ByteArray(0),
                maxAllowedBytes = ClipboardSyncProtocol.MAX_TCP_FRAME_BYTES,
                ip = peer.ip,
                port = peer.port
            )
            if (!tcpOk && job.rawUtf8Len <= ClipboardSyncProtocol.MAX_UDP_FALLBACK_BYTES) {
                sendUnicast(job.packet, peer.ip, peer.port)
            }
        }
    }

    private fun deliverImageOverTcp(job: OutboundClipJob.ImageJob) {
        val known = synchronized(peersMap) { peersMap.values.toList() }
        for (peer in known) {
            if (!_state.value.isRunning) break
            sendTcpSegmentsToPeer(
                partA = job.headerBytes,
                partB = job.rawImageBytes,
                maxAllowedBytes = ClipboardSyncProtocol.MAX_TCP_IMAGE_FRAME_BYTES,
                ip = peer.ip,
                port = peer.port
            )
        }
    }

    private fun sendTcpSegmentsToPeer(
        partA: ByteArray,
        partB: ByteArray,
        maxAllowedBytes: Int,
        ip: String,
        port: Int
    ): Boolean {
        return runCatching {
            val sock = LanNetworkUtils.lanAwareSocketFactory.createSocket()
            sock.use { s ->
                s.connect(InetSocketAddress(ip, port), ClipboardSyncProtocol.TCP_CONNECT_TIMEOUT_MS)
                s.soTimeout = ClipboardSyncProtocol.TCP_IO_TIMEOUT_MS
                s.tcpNoDelay = true
                ClipboardSyncProtocol.writeTcpSegmentedFrame(
                    out = s.getOutputStream(),
                    partA = partA,
                    partB = partB,
                    maxAllowedBytes = maxAllowedBytes
                )
                runCatching { s.shutdownOutput() }
                runCatching {
                    s.soTimeout = 120
                    s.getInputStream().read()
                }
            }
            true
        }.getOrDefault(false)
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
        for (peer in known) {
            sendUnicast(pkt, peer.ip, peer.port)
        }
    }

    private fun sendUnicast(pkt: String, ip: String, port: Int) {
        val bytes = pkt.toByteArray(Charsets.UTF_8)
        val localIface = LanNetworkUtils.findLocalInterfaceForPeer(ip)
        runCatching {
            val s = if (localIface != null) {
                DatagramSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(localIface.ip, 0))
                }
            } else {
                DatagramSocket()
            }
            s.use { sock ->
                sock.send(DatagramPacket(bytes, bytes.size, InetAddress.getByName(ip), port))
            }
        }
    }

    /**
     * Inserts or updates [incoming] in [map] and returns `true` ONLY when peer identity or endpoint
     * metadata (`deviceName`, `ip`, `port`) changed or the peer is newly discovered.
     * Steady-state heartbeat updates (`lastSeenMs` only) return `false`, eliminating 3+/sec
     * redundant `StateFlow` allocations and foreground service `startService` / notification spam
     * on Meta Quest Horizon OS (`OculusNotificationListenerService`).
     */
    internal fun upsertPeerAndCheckMetadataChanged(
        map: MutableMap<String, ClipboardPeer>,
        incoming: ClipboardPeer
    ): Boolean {
        val prev = map[incoming.deviceId]
        map[incoming.deviceId] = incoming
        return prev == null ||
            prev.deviceName != incoming.deviceName ||
            prev.ip != incoming.ip ||
            prev.port != incoming.port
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
        appContext?.let {
            ClipboardSyncService.notifyStatusChanged(it)
            ClipboardFloatingBallManager.syncState(it)
        }
    }

    private fun recordHistory(entry: ClipboardHistoryEntry) {
        _state.update { st ->
            st.copy(history = (listOf(entry) + st.history).take(30))
        }
    }

    private fun mimeForExtension(ext: String): String {
        return when (ext.lowercase()) {
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            else -> "image/png"
        }
    }
}
