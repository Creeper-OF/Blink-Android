package com.creeperof.blink.protocol

import com.emc.ecs.nfsclient.nfs.io.Nfs3File
import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.Session
import com.creeperof.blink.ui.viewer.VideoPlaybackCoordinator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.Request
import okhttp3.Response
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.EnumSet
import java.util.LinkedHashMap
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Localhost-only (127.0.0.1) HTTP/1.1 Range streaming proxy for ALL 4 remote protocols
 * (WebDAV / SFTP / SMB / NFS) — `v0.9.7` Dual-Lane Instant-Open Architecture:
 *  - **16 MiB Head/Tail Hot-Block RAM Cache**: caches the first `128 KB` (`ftyp`/header) and
 *    last `512 KB` (`moov` index) of probed files. Any video touched by the thumbnail pipeline
 *    immediately serves ExoPlayer's head & tail `moov` probes in `0ms` from RAM with 0 network RTTs!
 *  - **SFTP Physical Lane Separation + Zero-Waste Open-Ended Probe**: routes active video playback
 *    to `SftpSessionLane.STREAMING` (isolated TCP socket) and thumbnails to `SftpSessionLane.CONTROL`,
 *    serving the initial `128 KB` via low-waste `bulkRequests=2` before opening sustained `bulkRequests=32`.
 *  - **0ms Preemptive Thumbnail Socket Abort (`abortActiveThumbnailStreams`)**: immediately closes
 *    in-flight `?purpose=thumb` loopback sockets the millisecond a user taps Play on any video.
 *  - **HTTP/1.1 Persistent Keep-Alive**: reuses loopback TCP sockets across sequential bounded Range probes.
 */
object RemoteStreamProxyServer {

    private const val MAX_REGISTERED_TARGETS = 2048
    private const val STREAM_CHUNK_BYTES = 256 * 1024
    internal const val HEAD_HOT_BYTES = 128 * 1024
    internal const val TAIL_HOT_BYTES = 512 * 1024
    private const val MAX_HOT_CACHE_BYTES = 16 * 1024 * 1024
    private const val MAX_KEEPALIVE_REQUESTS = 24

    private class StreamTarget(
        val token: String,
        val peer: LanPeer,
        val remotePath: String,
        val fileName: String,
        initialSizeBytes: Long,
        val credentials: PeerCredentials?,
        val localTestBytes: ByteArray? = null
    ) {
        @Volatile
        var resolvedSizeBytes: Long = initialSizeBytes
    }

    internal class HotMediaSlice(
        @Volatile var headBytes: ByteArray? = null,
        @Volatile var tailStartOffset: Long = -1L,
        @Volatile var tailBytes: ByteArray? = null
    ) {
        fun byteFootprint(): Int = (headBytes?.size ?: 0) + (tailBytes?.size ?: 0)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val targetsLock = Any()
    private val targetsLru = object : LinkedHashMap<String, StreamTarget>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, StreamTarget>?): Boolean {
            return size > MAX_REGISTERED_TARGETS
        }
    }

    private val hotCacheLock = Any()
    private var hotCacheTotalBytes = 0
    private val hotSlicesLru = LinkedHashMap<String, HotMediaSlice>(64, 0.75f, true)

    private val activeThumbnailSockets = ConcurrentHashMap.newKeySet<Socket>()

    private val webDavHelper = BlinkWebDavClient()
    private val smbHelper = BlinkSmbClient()
    private val nfsHelper = BlinkNfsClient()
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var boundPort: Int = -1

    fun registerStream(
        peer: LanPeer,
        remotePath: String,
        fileName: String,
        sizeBytes: Long,
        credentials: PeerCredentials?,
        forThumbnail: Boolean = false
    ): String {
        ensureStarted()
        val token = computeDeterministicToken(peer, remotePath, credentials)
        synchronized(targetsLock) {
            val existing = targetsLru[token]
            if (existing != null) {
                if (sizeBytes > 0L && existing.resolvedSizeBytes <= 0L) {
                    existing.resolvedSizeBytes = sizeBytes
                }
            } else {
                targetsLru[token] = StreamTarget(
                    token = token,
                    peer = peer,
                    remotePath = remotePath,
                    fileName = fileName,
                    initialSizeBytes = sizeBytes,
                    credentials = credentials
                )
            }
        }
        val encodedName = URLEncoder.encode(fileName, "UTF-8").replace("+", "%20")
        val suffix = if (forThumbnail) "?purpose=thumb" else ""
        return "http://127.0.0.1:$boundPort/stream/$token/$encodedName$suffix"
    }

    internal fun registerLocalBytesForTest(
        fileName: String,
        bytes: ByteArray,
        forThumbnail: Boolean = false
    ): String {
        ensureStarted()
        val token = UUID.randomUUID().toString().replace("-", "").take(20)
        val dummyPeer = LanPeer(
            deviceName = "Loopback",
            ip = "127.0.0.1",
            port = 0,
            protocol = RemoteProtocol.SFTP
        )
        synchronized(targetsLock) {
            targetsLru[token] = StreamTarget(
                token = token,
                peer = dummyPeer,
                remotePath = "/$fileName",
                fileName = fileName,
                initialSizeBytes = bytes.size.toLong(),
                credentials = null,
                localTestBytes = bytes
            )
        }
        val encodedName = URLEncoder.encode(fileName, "UTF-8").replace("+", "%20")
        val suffix = if (forThumbnail) "?purpose=thumb" else ""
        return "http://127.0.0.1:$boundPort/stream/$token/$encodedName$suffix"
    }

    /**
     * Immediately severs all in-flight background thumbnail proxy sockets (`?purpose=thumb`)
     * in 0ms when the user opens a video so ExoPlayer gets exclusive Wi-Fi & NAS I/O headroom.
     */
    fun abortActiveThumbnailStreams(): Int {
        val snapshot = activeThumbnailSockets.toList()
        var closedCount = 0
        for (sock in snapshot) {
            if (activeThumbnailSockets.remove(sock)) {
                runCatching { sock.close() }
                closedCount++
            }
        }
        return closedCount
    }

    internal fun activeThumbnailSocketCount(): Int = activeThumbnailSockets.size

    internal fun clearHotCacheForTest() {
        synchronized(hotCacheLock) {
            hotSlicesLru.clear()
            hotCacheTotalBytes = 0
        }
    }

    internal fun peekHotSliceByToken(token: String): HotMediaSlice? {
        if (token.isEmpty()) return null
        return synchronized(hotCacheLock) { hotSlicesLru[token] }
    }

    internal fun peekHotSliceForUrl(streamUrl: String): HotMediaSlice? {
        val token = streamUrl.substringAfter("/stream/", "").substringBefore('/').substringBefore('?')
        return peekHotSliceByToken(token)
    }

    internal fun putHotHeadSlice(token: String, bytes: ByteArray) {
        if (bytes.isEmpty() || bytes.size > HEAD_HOT_BYTES * 2) return
        synchronized(hotCacheLock) {
            val existing = hotSlicesLru[token]
            if (existing != null) {
                hotCacheTotalBytes -= existing.byteFootprint()
                existing.headBytes = bytes
                hotCacheTotalBytes += existing.byteFootprint()
            } else {
                val slice = HotMediaSlice(headBytes = bytes)
                hotSlicesLru[token] = slice
                hotCacheTotalBytes += slice.byteFootprint()
            }
            trimHotCacheLocked()
        }
    }

    internal fun putHotTailSlice(token: String, tailStartOffset: Long, bytes: ByteArray) {
        if (bytes.isEmpty() || tailStartOffset < 0L || bytes.size > TAIL_HOT_BYTES * 2) return
        synchronized(hotCacheLock) {
            val existing = hotSlicesLru[token]
            if (existing != null) {
                hotCacheTotalBytes -= existing.byteFootprint()
                existing.tailStartOffset = tailStartOffset
                existing.tailBytes = bytes
                hotCacheTotalBytes += existing.byteFootprint()
            } else {
                val slice = HotMediaSlice(tailStartOffset = tailStartOffset, tailBytes = bytes)
                hotSlicesLru[token] = slice
                hotCacheTotalBytes += slice.byteFootprint()
            }
            trimHotCacheLocked()
        }
    }

    private fun trimHotCacheLocked() {
        val iter = hotSlicesLru.entries.iterator()
        while (hotCacheTotalBytes > MAX_HOT_CACHE_BYTES && iter.hasNext()) {
            val removed = iter.next().value
            hotCacheTotalBytes = (hotCacheTotalBytes - removed.byteFootprint()).coerceAtLeast(0)
            iter.remove()
        }
    }

    private fun lookupTarget(token: String): StreamTarget? = synchronized(targetsLock) {
        targetsLru[token]
    }

    internal fun computeDeterministicToken(
        peer: LanPeer,
        remotePath: String,
        credentials: PeerCredentials?
    ): String {
        val raw = buildString {
            append(peer.id).append('|')
            append(peer.protocol.name).append('|')
            append(peer.ip).append(':').append(peer.port).append('|')
            append(peer.basePath).append('|')
            append(peer.useHttps).append('|')
            append(peer.allowSelfSigned).append('|')
            append(remotePath).append('|')
            append(credentials?.username.orEmpty()).append('|')
            append(credentials?.password.orEmpty()).append('|')
            append(credentials?.privateKeyPem?.hashCode() ?: 0)
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        val hex = "0123456789abcdef"
        return buildString(24) {
            for (i in 0 until 12) {
                val v = digest[i].toInt() and 0xFF
                append(hex[v ushr 4])
                append(hex[v and 0x0F])
            }
        }
    }

    @Synchronized
    private fun ensureStarted() {
        val existing = serverSocket
        if (existing != null && !existing.isClosed && boundPort > 0) return
        val ss = ServerSocket(0, 128, InetAddress.getByName("127.0.0.1"))
        serverSocket = ss
        boundPort = ss.localPort
        scope.launch {
            while (!ss.isClosed) {
                val client = runCatching { ss.accept() }.getOrNull() ?: break
                scope.launch { handleClient(client) }
            }
        }
    }

    private fun handleClient(socket: Socket) {
        var trackedThumbSocket = false
        socket.use { sock ->
            try {
                sock.soTimeout = 30_000
                sock.tcpNoDelay = true
                val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
                val out = sock.getOutputStream()

                var requestsServed = 0
                while (requestsServed < MAX_KEEPALIVE_REQUESTS && !sock.isClosed) {
                    val requestLine = runCatching { reader.readLine() }.getOrNull() ?: break
                    if (requestLine.isBlank()) break
                    val parts = requestLine.split(' ')
                    if (parts.size < 2) break
                    val method = parts[0].uppercase(Locale.ROOT)
                    val rawUri = parts[1]
                    val cleanPath = rawUri.substringBefore('?')
                    val queryPart = rawUri.substringAfter('?', "")
                    val isThumbnail = queryPart.contains("purpose=thumb", ignoreCase = true)

                    var rangeHeader: String? = null
                    var clientWantsClose = false
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        if (line.startsWith("Range:", ignoreCase = true)) {
                            rangeHeader = line.substringAfter(':').trim()
                        } else if (line.startsWith("Connection:", ignoreCase = true)) {
                            if (line.substringAfter(':').trim().equals("close", ignoreCase = true)) {
                                clientWantsClose = true
                            }
                        }
                    }

                    if (isThumbnail) {
                        if (VideoPlaybackCoordinator.isPlaybackActive) {
                            writeSimpleResponse(out, 503, "Playback Preempted Thumbnail")
                            break
                        }
                        if (!trackedThumbSocket) {
                            activeThumbnailSockets.add(sock)
                            trackedThumbSocket = true
                        }
                    }

                    val token = cleanPath.removePrefix("/stream/").substringBefore('/')
                    val target = lookupTarget(token)
                    if (target == null) {
                        writeSimpleResponse(out, 404, "Not Found")
                        break
                    }

                    val totalLength = resolveContentLength(target, isThumbnail)
                    val mime = guessMimeType(target.fileName)
                    val (start, end, isPartial) = parseRange(rangeHeader, totalLength)

                    if (totalLength > 0L && start >= totalLength) {
                        val headers = "HTTP/1.1 416 Range Not Satisfiable\r\n" +
                            "Content-Range: bytes */$totalLength\r\n" +
                            "Connection: close\r\n\r\n"
                        out.write(headers.toByteArray(Charsets.US_ASCII))
                        out.flush()
                        break
                    }

                    val contentLength = if (totalLength > 0L) (end - start + 1L) else -1L
                    val canKeepAlive = !clientWantsClose &&
                        contentLength >= 0L &&
                        requestsServed + 1 < MAX_KEEPALIVE_REQUESTS &&
                        (method == "HEAD" || contentLength <= 2L * 1024L * 1024L)

                    if (method == "HEAD") {
                        writeStreamHeaders(
                            out = out,
                            isPartial = isPartial && totalLength > 0L,
                            mime = mime,
                            start = start,
                            end = end,
                            totalLength = totalLength,
                            contentLength = contentLength,
                            keepAlive = canKeepAlive
                        )
                        requestsServed++
                        if (!canKeepAlive) break
                        continue
                    }

                    val keepSocketOpen = serveGetStreamUpstreamFirst(
                        target = target,
                        mime = mime,
                        rangeHeader = rangeHeader,
                        startOffset = start,
                        endOffset = end,
                        knownTotalLength = totalLength,
                        bytesToSend = contentLength,
                        isPartialRequested = isPartial,
                        isThumbnail = isThumbnail,
                        preferKeepAlive = canKeepAlive,
                        out = out
                    )
                    requestsServed++
                    if (!keepSocketOpen || !canKeepAlive) break
                    // Shorten idle Keep-Alive timeout between pipelined Range requests
                    sock.soTimeout = 10_000
                }
            } catch (_: Throwable) {
                // Client disconnected early (normal during ExoPlayer Range jumps or thumbnail preemption)
            } finally {
                if (trackedThumbSocket) {
                    activeThumbnailSockets.remove(sock)
                }
            }
        }
    }

    private fun writeStreamHeaders(
        out: OutputStream,
        isPartial: Boolean,
        mime: String,
        start: Long,
        end: Long,
        totalLength: Long,
        contentLength: Long,
        keepAlive: Boolean = false
    ) {
        val sb = StringBuilder(256)
        sb.append(if (isPartial) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
        sb.append("Content-Type: $mime\r\n")
        sb.append("Accept-Ranges: bytes\r\n")
        if (contentLength >= 0L) sb.append("Content-Length: $contentLength\r\n")
        if (isPartial && totalLength > 0L) {
            sb.append("Content-Range: bytes $start-$end/$totalLength\r\n")
        }
        if (keepAlive && contentLength >= 0L) {
            sb.append("Connection: keep-alive\r\nKeep-Alive: timeout=10, max=24\r\n\r\n")
        } else {
            sb.append("Connection: close\r\n\r\n")
        }
        out.write(sb.toString().toByteArray(Charsets.US_ASCII))
        out.flush()
    }

    internal fun parseTotalFromContentRange(contentRange: String?): Long {
        if (contentRange.isNullOrBlank()) return -1L
        val slash = contentRange.lastIndexOf('/')
        if (slash < 0 || slash == contentRange.lastIndex) return -1L
        return contentRange.substring(slash + 1).trim().toLongOrNull()?.takeIf { it > 0L } ?: -1L
    }

    private fun resolveContentLength(target: StreamTarget, isThumbnail: Boolean): Long {
        val cached = target.resolvedSizeBytes
        if (cached > 0L) return cached
        val probed = when (target.peer.protocol) {
            RemoteProtocol.WEBDAV -> probeWebDavLength(target)
            RemoteProtocol.SFTP -> probeSftpLength(target, isThumbnail)
            RemoteProtocol.SMB -> probeSmbLength(target)
            RemoteProtocol.NFS -> probeNfsLength(target)
        }
        if (probed > 0L) {
            target.resolvedSizeBytes = probed
        }
        return probed
    }

    private fun probeWebDavLength(target: StreamTarget): Long {
        val url = webDavHelper.buildDavUrl(target.peer, target.remotePath, isDirectory = false)
        val auth = webDavHelper.buildAuthHeader(target.credentials)
        val client = BlinkWebDavClient.streamingHttpClientForPeer(target.peer)

        val fromHead = runCatching {
            val rb = Request.Builder().url(url).head()
            auth?.let { rb.header("Authorization", it) }
            client.newCall(rb.build()).execute().use { resp ->
                if (resp.code in 200..299) {
                    resp.header("Content-Length")?.toLongOrNull()?.takeIf { it > 0L } ?: -1L
                } else -1L
            }
        }.getOrDefault(-1L)
        if (fromHead > 0L) return fromHead

        return runCatching {
            val rb = Request.Builder().url(url).get().header("Range", "bytes=0-0")
            auth?.let { rb.header("Authorization", it) }
            client.newCall(rb.build()).execute().use { resp ->
                when (resp.code) {
                    206 -> parseTotalFromContentRange(resp.header("Content-Range"))
                    200 -> resp.header("Content-Length")?.toLongOrNull()?.takeIf { it > 0L } ?: -1L
                    else -> -1L
                }
            }
        }.getOrDefault(-1L)
    }

    private fun probeSftpLength(target: StreamTarget, isThumbnail: Boolean): Long = runCatching {
        val lane = if (isThumbnail) SftpSessionLane.CONTROL else SftpSessionLane.STREAMING
        BlinkSftpClient.withPooledChannel(
            peer = target.peer,
            credentials = target.credentials,
            bulkRequests = 2,
            requireAuthCheck = false,
            lane = lane
        ) { channel ->
            val sftpPath = BlinkSftpClient.normalizeSftpPath(target.remotePath)
            channel.lstat(sftpPath)?.size?.takeIf { it > 0L } ?: -1L
        }
    }.getOrDefault(-1L)

    private fun probeSmbLength(target: StreamTarget): Long = runCatching {
        BlinkSmbClient.withPooledShareForPath(target.peer, target.remotePath, target.credentials) { ds, smbPath ->
            val info = ds.getFileInformation(smbPath)
            info.standardInformation.endOfFile.takeIf { it > 0L } ?: -1L
        }
    }.getOrDefault(-1L)

    private fun probeNfsLength(target: StreamTarget): Long = runCatching {
        BlinkNfsClient.withPooledNfs3ForPath(target.peer, target.remotePath) { nfs, subPath, _ ->
            Nfs3File(nfs, subPath).length().takeIf { it > 0L } ?: -1L
        }
    }.getOrDefault(-1L)

    /**
     * Checks if `[startOffset .. endOffset]` is 100% satisfied by cached Head (`128 KB`) or Tail (`512 KB`)
     * RAM blocks. When hit, writes HTTP 206 + exact bytes in `~0.05ms` with 0 network I/O!
     */
    private fun tryServeFromHotRamCache(
        target: StreamTarget,
        mime: String,
        startOffset: Long,
        endOffset: Long,
        knownTotalLength: Long,
        bytesToSend: Long,
        isPartialRequested: Boolean,
        keepAlive: Boolean,
        out: OutputStream
    ): Boolean {
        if (knownTotalLength <= 0L || bytesToSend <= 0L || bytesToSend > TAIL_HOT_BYTES) return false
        val slice = synchronized(hotCacheLock) { hotSlicesLru[target.token] } ?: return false

        val head = slice.headBytes
        if (head != null && startOffset >= 0L && endOffset < head.size.toLong()) {
            val s = startOffset.toInt()
            val len = bytesToSend.toInt()
            writeStreamHeaders(
                out = out,
                isPartial = isPartialRequested,
                mime = mime,
                start = startOffset,
                end = endOffset,
                totalLength = knownTotalLength,
                contentLength = bytesToSend,
                keepAlive = keepAlive
            )
            out.write(head, s, len)
            out.flush()
            return true
        }

        val tail = slice.tailBytes
        val tailStart = slice.tailStartOffset
        if (tail != null && tailStart >= 0L &&
            startOffset >= tailStart &&
            endOffset < tailStart + tail.size.toLong()
        ) {
            val s = (startOffset - tailStart).toInt()
            val len = bytesToSend.toInt()
            writeStreamHeaders(
                out = out,
                isPartial = isPartialRequested,
                mime = mime,
                start = startOffset,
                end = endOffset,
                totalLength = knownTotalLength,
                contentLength = bytesToSend,
                keepAlive = keepAlive
            )
            out.write(tail, s, len)
            out.flush()
            return true
        }
        return false
    }

    private fun fetchOrPopulateHeadSlice(
        target: StreamTarget,
        knownTotalLength: Long,
        isThumbnail: Boolean
    ): ByteArray? {
        if (knownTotalLength <= 0L) return null
        synchronized(hotCacheLock) { hotSlicesLru[target.token]?.headBytes }?.let { return it }

        val wantLen = minOf(knownTotalLength, HEAD_HOT_BYTES.toLong()).toInt()
        if (wantLen <= 0) return null
        val fetched = when (target.peer.protocol) {
            RemoteProtocol.SFTP -> {
                val lane = if (isThumbnail) SftpSessionLane.CONTROL else SftpSessionLane.STREAMING
                BlinkSftpClient.readRangeBytesBlocking(
                    peer = target.peer,
                    remotePath = target.remotePath,
                    offset = 0L,
                    maxBytes = wantLen,
                    credentials = target.credentials,
                    lane = lane,
                    requireAuthCheck = false
                )
            }
            RemoteProtocol.SMB -> runCatching {
                BlinkSmbClient.withPooledShareForPath(target.peer, target.remotePath, target.credentials) { ds, smbPath ->
                    ds.openFile(
                        smbPath,
                        EnumSet.of(AccessMask.GENERIC_READ),
                        null,
                        SMB2ShareAccess.ALL,
                        SMB2CreateDisposition.FILE_OPEN,
                        null
                    ).use { rf ->
                        val buf = ByteArray(wantLen)
                        var got = 0
                        while (got < wantLen) {
                            val r = rf.read(buf, got.toLong(), got, wantLen - got)
                            if (r <= 0) break
                            got += r
                        }
                        if (got == wantLen) buf else buf.copyOf(got)
                    }
                }
            }.getOrNull()
            RemoteProtocol.NFS -> runCatching {
                BlinkNfsClient.withPooledNfs3ForPath(target.peer, target.remotePath) { nfs, subPath, _ ->
                    val rf = Nfs3File(nfs, subPath)
                    val buf = ByteArray(wantLen)
                    var got = 0
                    while (got < wantLen) {
                        val resp = rf.read(got.toLong(), wantLen - got, buf, got)
                        if (resp.bytesRead <= 0) break
                        got += resp.bytesRead
                        if (resp.isEof) break
                    }
                    if (got == wantLen) buf else buf.copyOf(got)
                }
            }.getOrNull()
            RemoteProtocol.WEBDAV -> null // WebDAV streams HTTP natively
        }
        if (fetched != null && fetched.size == wantLen) {
            putHotHeadSlice(target.token, fetched)
            return fetched
        }
        return null
    }

    private fun fetchOrPopulateTailSlice(
        target: StreamTarget,
        knownTotalLength: Long,
        isThumbnail: Boolean
    ): Pair<Long, ByteArray>? {
        if (knownTotalLength <= 0L) return null
        synchronized(hotCacheLock) {
            val s = hotSlicesLru[target.token]
            val tb = s?.tailBytes
            if (s != null && tb != null && s.tailStartOffset >= 0L) {
                return s.tailStartOffset to tb
            }
        }
        val tailLen = minOf(knownTotalLength, TAIL_HOT_BYTES.toLong()).toInt()
        val tailStart = (knownTotalLength - tailLen.toLong()).coerceAtLeast(0L)
        val fetched = when (target.peer.protocol) {
            RemoteProtocol.SFTP -> {
                val lane = if (isThumbnail) SftpSessionLane.CONTROL else SftpSessionLane.STREAMING
                BlinkSftpClient.readRangeBytesBlocking(
                    peer = target.peer,
                    remotePath = target.remotePath,
                    offset = tailStart,
                    maxBytes = tailLen,
                    credentials = target.credentials,
                    lane = lane,
                    requireAuthCheck = false
                )
            }
            RemoteProtocol.SMB -> runCatching {
                BlinkSmbClient.withPooledShareForPath(target.peer, target.remotePath, target.credentials) { ds, smbPath ->
                    ds.openFile(
                        smbPath,
                        EnumSet.of(AccessMask.GENERIC_READ),
                        null,
                        SMB2ShareAccess.ALL,
                        SMB2CreateDisposition.FILE_OPEN,
                        null
                    ).use { rf ->
                        val buf = ByteArray(tailLen)
                        var got = 0
                        while (got < tailLen) {
                            val r = rf.read(buf, tailStart + got.toLong(), got, tailLen - got)
                            if (r <= 0) break
                            got += r
                        }
                        if (got == tailLen) buf else buf.copyOf(got)
                    }
                }
            }.getOrNull()
            RemoteProtocol.NFS -> runCatching {
                BlinkNfsClient.withPooledNfs3ForPath(target.peer, target.remotePath) { nfs, subPath, _ ->
                    val rf = Nfs3File(nfs, subPath)
                    val buf = ByteArray(tailLen)
                    var got = 0
                    while (got < tailLen) {
                        val resp = rf.read(tailStart + got.toLong(), tailLen - got, buf, got)
                        if (resp.bytesRead <= 0) break
                        got += resp.bytesRead
                        if (resp.isEof) break
                    }
                    if (got == tailLen) buf else buf.copyOf(got)
                }
            }.getOrNull()
            RemoteProtocol.WEBDAV -> null
        }
        if (fetched != null && fetched.size == tailLen) {
            putHotTailSlice(target.token, tailStart, fetched)
            return tailStart to fetched
        }
        return null
    }

    /**
     * Returns `true` if the full `bytesToSend` response was written cleanly and the HTTP/1.1
     * loopback socket may stay open for Keep-Alive reuse; `false` if the socket must close.
     */
    private fun serveGetStreamUpstreamFirst(
        target: StreamTarget,
        mime: String,
        rangeHeader: String?,
        startOffset: Long,
        endOffset: Long,
        knownTotalLength: Long,
        bytesToSend: Long,
        isPartialRequested: Boolean,
        isThumbnail: Boolean,
        preferKeepAlive: Boolean,
        out: OutputStream
    ): Boolean {
        val localBytes = target.localTestBytes
        if (localBytes != null) {
            val safeStart = startOffset.coerceIn(0L, localBytes.size.toLong()).toInt()
            val safeLen = if (bytesToSend >= 0L) {
                bytesToSend.coerceIn(0L, (localBytes.size - safeStart).toLong()).toInt()
            } else {
                localBytes.size - safeStart
            }
            // Also populate hot cache on test streams so hot-cache hit paths are directly unit-testable!
            if (safeStart == 0 && localBytes.isNotEmpty()) {
                putHotHeadSlice(target.token, localBytes.copyOf(minOf(localBytes.size, HEAD_HOT_BYTES)))
            }
            val tailWindowStart = (localBytes.size - TAIL_HOT_BYTES).coerceAtLeast(0)
            if (safeStart >= tailWindowStart && localBytes.size > HEAD_HOT_BYTES) {
                putHotTailSlice(target.token, tailWindowStart.toLong(), localBytes.copyOfRange(tailWindowStart, localBytes.size))
            }
            writeStreamHeaders(
                out = out,
                isPartial = isPartialRequested && knownTotalLength > 0L,
                mime = mime,
                start = safeStart.toLong(),
                end = (safeStart + safeLen - 1).coerceAtLeast(0).toLong(),
                totalLength = localBytes.size.toLong(),
                contentLength = safeLen.toLong(),
                keepAlive = preferKeepAlive
            )
            out.write(localBytes, safeStart, safeLen)
            out.flush()
            return preferKeepAlive
        }

        // 0ms pure-RAM fast path for cached head (`ftyp`) or tail (`moov`) blocks!
        if (tryServeFromHotRamCache(
                target = target,
                mime = mime,
                startOffset = startOffset,
                endOffset = endOffset,
                knownTotalLength = knownTotalLength,
                bytesToSend = bytesToSend,
                isPartialRequested = isPartialRequested,
                keepAlive = preferKeepAlive,
                out = out
            )
        ) {
            return preferKeepAlive
        }

        // Tail `moov` probe fast-fill: if request lies inside the last 512 KB of a media file on SFTP/SMB/NFS,
        // fetch & cache the 512 KB tail slice once (`bulkRequests=4`) so both thumbnail & player share it!
        if (knownTotalLength > HEAD_HOT_BYTES &&
            target.peer.protocol != RemoteProtocol.WEBDAV &&
            startOffset >= (knownTotalLength - TAIL_HOT_BYTES).coerceAtLeast(0L) &&
            bytesToSend in 1L..TAIL_HOT_BYTES.toLong()
        ) {
            val tailLoaded = fetchOrPopulateTailSlice(target, knownTotalLength, isThumbnail)
            if (tailLoaded != null &&
                tryServeFromHotRamCache(
                    target = target,
                    mime = mime,
                    startOffset = startOffset,
                    endOffset = endOffset,
                    knownTotalLength = knownTotalLength,
                    bytesToSend = bytesToSend,
                    isPartialRequested = isPartialRequested,
                    keepAlive = preferKeepAlive,
                    out = out
                )
            ) {
                return preferKeepAlive
            }
        }

        return when (target.peer.protocol) {
            RemoteProtocol.WEBDAV -> serveWebDavUpstreamFirst(
                target, mime, rangeHeader, startOffset, endOffset, knownTotalLength, bytesToSend, isPartialRequested, preferKeepAlive, out
            )
            RemoteProtocol.SFTP -> serveSftpUpstreamFirst(
                target, mime, startOffset, endOffset, knownTotalLength, bytesToSend, isPartialRequested, isThumbnail, preferKeepAlive, out
            )
            RemoteProtocol.SMB -> serveSmbUpstreamFirst(
                target, mime, startOffset, endOffset, knownTotalLength, bytesToSend, isPartialRequested, preferKeepAlive, out
            )
            RemoteProtocol.NFS -> serveNfsUpstreamFirst(
                target, mime, startOffset, endOffset, knownTotalLength, bytesToSend, isPartialRequested, preferKeepAlive, out
            )
        }
    }

    private fun serveWebDavUpstreamFirst(
        target: StreamTarget,
        mime: String,
        rawRangeHeader: String?,
        startOffset: Long,
        endOffset: Long,
        knownTotalLength: Long,
        bytesToSend: Long,
        isPartialRequested: Boolean,
        preferKeepAlive: Boolean,
        out: OutputStream
    ): Boolean {
        val url = webDavHelper.buildDavUrl(target.peer, target.remotePath, isDirectory = false)
        val auth = webDavHelper.buildAuthHeader(target.credentials)
        val client = BlinkWebDavClient.streamingHttpClientForPeer(target.peer)

        var lastStatus = 502
        var resp: Response? = null
        for (attempt in 0..1) {
            val reqBuilder = Request.Builder().url(url).get()
            auth?.let { reqBuilder.header("Authorization", it) }
            if (startOffset > 0L || bytesToSend > 0L) {
                val endSpec = if (bytesToSend > 0L) (startOffset + bytesToSend - 1L).toString() else ""
                reqBuilder.header("Range", "bytes=$startOffset-$endSpec")
            } else if (!rawRangeHeader.isNullOrBlank()) {
                reqBuilder.header("Range", rawRangeHeader)
            }
            val candidate = runCatching { client.newCall(reqBuilder.build()).execute() }.getOrNull()
            if (candidate != null) {
                if (candidate.code in 200..299) {
                    resp = candidate
                    break
                }
                lastStatus = candidate.code
                candidate.close()
                if (lastStatus in intArrayOf(401, 403, 404, 416)) break
            }
            if (attempt == 0) runCatching { Thread.sleep(100L) }
        }

        val activeResp = resp
        if (activeResp == null) {
            writeSimpleResponse(out, lastStatus, "Upstream WebDAV Error")
            return false
        }

        activeResp.use { r ->
            val body = r.body
            if (body == null) {
                writeSimpleResponse(out, 502, "Empty Upstream Body")
                return false
            }

            var effectiveTotal = knownTotalLength
            if (effectiveTotal <= 0L) {
                effectiveTotal = if (r.code == 206) {
                    parseTotalFromContentRange(r.header("Content-Range"))
                } else {
                    r.header("Content-Length")?.toLongOrNull()?.takeIf { it > 0L } ?: -1L
                }
                if (effectiveTotal > 0L) target.resolvedSizeBytes = effectiveTotal
            }

            val effectivePartial = (isPartialRequested || r.code == 206) && effectiveTotal > 0L
            val effectiveEnd = if (effectiveTotal > 0L) {
                if (bytesToSend > 0L) (startOffset + bytesToSend - 1L).coerceAtMost(effectiveTotal - 1L)
                else (effectiveTotal - 1L)
            } else endOffset
            val effectiveContentLen = if (effectiveTotal > 0L) {
                (effectiveEnd - startOffset + 1L).coerceAtLeast(0L)
            } else {
                r.header("Content-Length")?.toLongOrNull()?.takeIf { it >= 0L } ?: -1L
            }
            val useKeepAlive = preferKeepAlive && effectiveContentLen >= 0L

            writeStreamHeaders(
                out = out,
                isPartial = effectivePartial,
                mime = mime,
                start = startOffset,
                end = effectiveEnd,
                totalLength = effectiveTotal,
                contentLength = effectiveContentLen,
                keepAlive = useKeepAlive
            )

            body.byteStream().use { input ->
                if (r.code == 200 && startOffset > 0L) {
                    if (!skipExactBytes(input, startOffset)) return false
                }
                val headAcc = if (startOffset == 0L && effectiveTotal > 0L) {
                    ByteArray(minOf(effectiveTotal, HEAD_HOT_BYTES.toLong()).toInt())
                } else null
                val completed = pumpStreamCapturingHead(input, out, effectiveContentLen, headAcc)
                if (headAcc != null && completed.second == headAcc.size) {
                    putHotHeadSlice(target.token, headAcc)
                }
                return useKeepAlive && completed.first
            }
        }
    }

    /**
     * SFTP Dual-Lane + Zero-Waste Open-Ended Range Streamer:
     * 1. Routes active video playback to `SftpSessionLane.STREAMING` (separate SSH TCP connection from thumbnails).
     * 2. When `startOffset < HEAD_HOT_BYTES` (e.g. ExoPlayer's `Range: bytes=0-` header probe or start of media),
     *    serves the first `128 KB` via a bounded `bulkRequests=2` head slice (`fetchOrPopulateHeadSlice`) and flushes
     *    immediately to ExoPlayer:
     *    - If ExoPlayer was only probing `ftyp` before jumping to tail `moov`, it closes the socket right away and
     *      we NEVER open a `bulkRequests=32` stream or dump 1 MB of wasted packets into the SSH tunnel!
     *    - If ExoPlayer keeps reading past `128 KB` (actual video playback), seamlessly opens the `bulkRequests=32`
     *      sustained stream starting at `nextOffset = headSlice.size`!
     */
    private fun serveSftpUpstreamFirst(
        target: StreamTarget,
        mime: String,
        startOffset: Long,
        endOffset: Long,
        knownTotalLength: Long,
        bytesToSend: Long,
        isPartialRequested: Boolean,
        isThumbnail: Boolean,
        preferKeepAlive: Boolean,
        out: OutputStream
    ): Boolean {
        val lane = if (isThumbnail) SftpSessionLane.CONTROL else SftpSessionLane.STREAMING
        var resumeOffset = startOffset
        var remainingBytes = bytesToSend
        var headersAlreadyWritten = false

        // Stage 1: Low-waste 128 KB Head Burst for `startOffset < HEAD_HOT_BYTES` (including `Range: bytes=0-`)!
        if (knownTotalLength > 0L && startOffset in 0L until minOf(knownTotalLength, HEAD_HOT_BYTES.toLong())) {
            val headSlice = fetchOrPopulateHeadSlice(target, knownTotalLength, isThumbnail)
            if (headSlice != null && startOffset < headSlice.size.toLong()) {
                val headOffset = startOffset.toInt()
                val availableFromHead = headSlice.size - headOffset
                val toWriteNow = if (remainingBytes >= 0L) {
                    minOf(availableFromHead.toLong(), remainingBytes).toInt()
                } else {
                    availableFromHead
                }
                writeStreamHeaders(
                    out = out,
                    isPartial = isPartialRequested,
                    mime = mime,
                    start = startOffset,
                    end = endOffset,
                    totalLength = knownTotalLength,
                    contentLength = bytesToSend,
                    keepAlive = preferKeepAlive
                )
                headersAlreadyWritten = true
                out.write(headSlice, headOffset, toWriteNow)
                out.flush()

                resumeOffset += toWriteNow.toLong()
                if (remainingBytes >= 0L) {
                    remainingBytes -= toWriteNow.toLong()
                    if (remainingBytes <= 0L) {
                        return preferKeepAlive
                    }
                }
            }
        }

        // Stage 2: Sustained streaming from `resumeOffset`
        val sftpPath = BlinkSftpClient.normalizeSftpPath(target.remotePath)
        val poolKey = BlinkSftpClient.poolKeyFor(target.peer, target.credentials, lane)
        var session: Session? = null
        var channel: ChannelSftp? = null
        var input: InputStream? = null

        val bulkReqs = when {
            isThumbnail -> 8
            remainingBytes in 1L..(256L * 1024L) -> 4
            remainingBytes in (256L * 1024L + 1L)..(1024L * 1024L) -> 12
            else -> 32
        }

        for (attempt in 0..1) {
            try {
                val borrowed = BlinkSftpClient.acquireOrConnectSession(
                    peer = target.peer,
                    credentials = target.credentials,
                    requireAuthCheck = false,
                    lane = lane
                )
                session = borrowed
                val ch = (borrowed.openChannel("sftp") as ChannelSftp).apply {
                    runCatching { setBulkRequests(bulkReqs) }
                    connect(8_000)
                }
                channel = ch
                input = ch.get(sftpPath, null, resumeOffset)
                break
            } catch (_: Throwable) {
                runCatching { input?.close() }
                runCatching { channel?.disconnect() }
                if (session?.isConnected == false) {
                    BlinkSftpClient.evictSessionIfMatches(poolKey, session, lane)
                }
                input = null
                channel = null
                session = null
                if (attempt == 0) runCatching { Thread.sleep(80L) }
            }
        }

        val readyStream = input
        val activeChannel = channel
        val activeSession = session
        if (readyStream == null || activeChannel == null || activeSession == null) {
            if (!headersAlreadyWritten) {
                writeSimpleResponse(out, 502, "Upstream SFTP Error")
            }
            return false
        }

        return try {
            if (!headersAlreadyWritten) {
                writeStreamHeaders(
                    out = out,
                    isPartial = isPartialRequested && knownTotalLength > 0L,
                    mime = mime,
                    start = startOffset,
                    end = endOffset,
                    totalLength = knownTotalLength,
                    contentLength = bytesToSend,
                    keepAlive = preferKeepAlive
                )
            }
            val exactDone = readyStream.use { sftpIn ->
                pumpStream(sftpIn, out, remainingBytes)
            }
            preferKeepAlive && exactDone
        } finally {
            runCatching { activeChannel.disconnect() }
            if (!activeSession.isConnected) {
                BlinkSftpClient.evictSessionIfMatches(poolKey, activeSession, lane)
            }
        }
    }

    private fun serveSmbUpstreamFirst(
        target: StreamTarget,
        mime: String,
        startOffset: Long,
        endOffset: Long,
        knownTotalLength: Long,
        bytesToSend: Long,
        isPartialRequested: Boolean,
        preferKeepAlive: Boolean,
        out: OutputStream
    ): Boolean {
        var headersSent = false
        var completedAll = false
        for (attempt in 0..1) {
            val ok = runCatching {
                BlinkSmbClient.withPooledShareForPath(target.peer, target.remotePath, target.credentials) { ds, smbPath ->
                    val rf = ds.openFile(
                        smbPath,
                        EnumSet.of(AccessMask.GENERIC_READ),
                        null,
                        SMB2ShareAccess.ALL,
                        SMB2CreateDisposition.FILE_OPEN,
                        null
                    )
                    rf.use { file ->
                        writeStreamHeaders(
                            out = out,
                            isPartial = isPartialRequested && knownTotalLength > 0L,
                            mime = mime,
                            start = startOffset,
                            end = endOffset,
                            totalLength = knownTotalLength,
                            contentLength = bytesToSend,
                            keepAlive = preferKeepAlive
                        )
                        headersSent = true
                        val headAcc = if (startOffset == 0L && knownTotalLength > 0L) {
                            ByteArray(minOf(knownTotalLength, HEAD_HOT_BYTES.toLong()).toInt())
                        } else null
                        var headFilled = 0

                        val buf = ByteArray(STREAM_CHUNK_BYTES)
                        var offset = startOffset
                        var remaining = if (bytesToSend >= 0L) bytesToSend else Long.MAX_VALUE
                        while (remaining > 0L) {
                            val chunk = minOf(buf.size.toLong(), remaining).toInt()
                            val read = file.read(buf, offset, 0, chunk)
                            if (read <= 0) break
                            if (headAcc != null && headFilled < headAcc.size) {
                                val copyLen = minOf(read, headAcc.size - headFilled)
                                System.arraycopy(buf, 0, headAcc, headFilled, copyLen)
                                headFilled += copyLen
                                if (headFilled == headAcc.size) {
                                    putHotHeadSlice(target.token, headAcc)
                                }
                            }
                            out.write(buf, 0, read)
                            offset += read
                            remaining -= read
                        }
                        out.flush()
                        completedAll = (bytesToSend < 0L || remaining == 0L)
                    }
                }
                true
            }.getOrDefault(false)
            if (ok || headersSent) return preferKeepAlive && completedAll
            if (attempt == 0) runCatching { Thread.sleep(80L) }
        }
        if (!headersSent) {
            writeSimpleResponse(out, 502, "Upstream SMB Error")
        }
        return false
    }

    private fun serveNfsUpstreamFirst(
        target: StreamTarget,
        mime: String,
        startOffset: Long,
        endOffset: Long,
        knownTotalLength: Long,
        bytesToSend: Long,
        isPartialRequested: Boolean,
        preferKeepAlive: Boolean,
        out: OutputStream
    ): Boolean {
        val rf = runCatching {
            BlinkNfsClient.withPooledNfs3ForPath(target.peer, target.remotePath) { nfs, subPath, _ ->
                Nfs3File(nfs, subPath)
            }
        }.getOrNull()

        if (rf == null) {
            writeSimpleResponse(out, 502, "Upstream NFS Error")
            return false
        }

        val buf = ByteArray(STREAM_CHUNK_BYTES)
        var offset = startOffset
        var remaining = if (bytesToSend >= 0L) bytesToSend else Long.MAX_VALUE
        val firstChunk = minOf(buf.size.toLong(), remaining).toInt().coerceAtLeast(1)
        val firstResp = runCatching { rf.read(offset, firstChunk, buf, 0) }.getOrNull()
        if (firstResp == null) {
            writeSimpleResponse(out, 502, "Upstream NFS Read Error")
            return false
        }

        writeStreamHeaders(
            out = out,
            isPartial = isPartialRequested && knownTotalLength > 0L,
            mime = mime,
            start = startOffset,
            end = endOffset,
            totalLength = knownTotalLength,
            contentLength = bytesToSend,
            keepAlive = preferKeepAlive
        )

        val headAcc = if (startOffset == 0L && knownTotalLength > 0L) {
            ByteArray(minOf(knownTotalLength, HEAD_HOT_BYTES.toLong()).toInt())
        } else null
        var headFilled = 0

        val firstRead = firstResp.bytesRead
        if (firstRead > 0) {
            if (headAcc != null) {
                val copyLen = minOf(firstRead, headAcc.size)
                System.arraycopy(buf, 0, headAcc, 0, copyLen)
                headFilled += copyLen
                if (headFilled == headAcc.size) putHotHeadSlice(target.token, headAcc)
            }
            out.write(buf, 0, firstRead)
            offset += firstRead
            remaining -= firstRead
        }
        if (firstRead <= 0 || firstResp.isEof || remaining <= 0L) {
            out.flush()
            return preferKeepAlive && (bytesToSend < 0L || remaining == 0L)
        }

        while (remaining > 0L) {
            val chunk = minOf(buf.size.toLong(), remaining).toInt()
            val resp = rf.read(offset, chunk, buf, 0)
            val read = resp.bytesRead
            if (read <= 0) break
            if (headAcc != null && headFilled < headAcc.size) {
                val copyLen = minOf(read, headAcc.size - headFilled)
                System.arraycopy(buf, 0, headAcc, headFilled, copyLen)
                headFilled += copyLen
                if (headFilled == headAcc.size) putHotHeadSlice(target.token, headAcc)
            }
            out.write(buf, 0, read)
            offset += read
            remaining -= read
            if (resp.isEof) break
        }
        out.flush()
        return preferKeepAlive && (bytesToSend < 0L || remaining == 0L)
    }

    private fun skipExactBytes(input: InputStream, bytesToSkip: Long): Boolean {
        var toSkip = bytesToSkip
        val skipBuf = ByteArray(64 * 1024)
        while (toSkip > 0L) {
            val skipped = input.skip(toSkip)
            if (skipped > 0L) {
                toSkip -= skipped
            } else {
                val read = input.read(skipBuf, 0, minOf(skipBuf.size.toLong(), toSkip).toInt())
                if (read <= 0) return false
                toSkip -= read
            }
        }
        return true
    }

    private fun pumpStream(input: InputStream, out: OutputStream, maxBytes: Long): Boolean {
        val buf = ByteArray(STREAM_CHUNK_BYTES)
        var remaining = if (maxBytes >= 0L) maxBytes else Long.MAX_VALUE
        while (remaining > 0L) {
            val chunk = minOf(buf.size.toLong(), remaining).toInt()
            val read = input.read(buf, 0, chunk)
            if (read <= 0) break
            out.write(buf, 0, read)
            remaining -= read
        }
        out.flush()
        return maxBytes < 0L || remaining == 0L
    }

    private fun pumpStreamCapturingHead(
        input: InputStream,
        out: OutputStream,
        maxBytes: Long,
        headAcc: ByteArray?
    ): Pair<Boolean, Int> {
        val buf = ByteArray(STREAM_CHUNK_BYTES)
        var remaining = if (maxBytes >= 0L) maxBytes else Long.MAX_VALUE
        var headFilled = 0
        while (remaining > 0L) {
            val chunk = minOf(buf.size.toLong(), remaining).toInt()
            val read = input.read(buf, 0, chunk)
            if (read <= 0) break
            if (headAcc != null && headFilled < headAcc.size) {
                val copyLen = minOf(read, headAcc.size - headFilled)
                System.arraycopy(buf, 0, headAcc, headFilled, copyLen)
                headFilled += copyLen
            }
            out.write(buf, 0, read)
            remaining -= read
        }
        out.flush()
        return (maxBytes < 0L || remaining == 0L) to headFilled
    }

    internal fun parseRange(header: String?, totalLength: Long): Triple<Long, Long, Boolean> {
        if (header.isNullOrBlank() || !header.startsWith("bytes=")) {
            return Triple(0L, (totalLength - 1L).coerceAtLeast(0L), false)
        }
        val spec = header.removePrefix("bytes=").substringBefore(',').trim()
        val dash = spec.indexOf('-')
        if (dash < 0) return Triple(0L, (totalLength - 1L).coerceAtLeast(0L), false)
        val startStr = spec.substring(0, dash).trim()
        val endStr = spec.substring(dash + 1).trim()

        if (totalLength <= 0L) {
            val rawStart = startStr.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
            val rawEnd = endStr.toLongOrNull()?.takeIf { it >= rawStart } ?: 0L
            return Triple(rawStart, rawEnd, rawStart > 0L || endStr.isNotEmpty())
        }

        val start = if (startStr.isEmpty()) {
            val suffix = endStr.toLongOrNull() ?: 0L
            (totalLength - suffix).coerceAtLeast(0L)
        } else {
            startStr.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
        }
        val end = if (endStr.isEmpty()) {
            totalLength - 1L
        } else {
            (endStr.toLongOrNull() ?: (totalLength - 1L)).coerceAtMost(totalLength - 1L)
        }
        return Triple(start, end.coerceAtLeast(start), true)
    }

    private fun writeSimpleResponse(out: OutputStream, code: Int, text: String) {
        val msg = "HTTP/1.1 $code $text\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
        out.write(msg.toByteArray(Charsets.US_ASCII))
        out.flush()
    }

    internal fun guessMimeType(name: String): String = when (name.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
        "mp4", "m4v", "f4v" -> "video/mp4"
        "mkv" -> "video/x-matroska"
        "webm" -> "video/webm"
        "mov" -> "video/quicktime"
        "avi" -> "video/x-msvideo"
        "ts", "m2ts", "mts" -> "video/mp2t"
        "flv" -> "video/x-flv"
        "3gp" -> "video/3gpp"
        "3g2" -> "video/3gpp2"
        "mpg", "mpeg", "vob" -> "video/mpeg"
        "ogv" -> "video/ogg"
        "mp3", "mp2" -> "audio/mpeg"
        "flac" -> "audio/flac"
        "wav" -> "audio/wav"
        "m4a", "aac", "alac" -> "audio/mp4"
        "ogg", "opus" -> "audio/ogg"
        "amr" -> "audio/3gpp"
        "srt" -> "application/x-subrip"
        "vtt" -> "text/vtt"
        "ass", "ssa" -> "text/x-ssa"
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        else -> "application/octet-stream"
    }
}
