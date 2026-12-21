package com.creeperof.blink.protocol

import com.emc.ecs.nfsclient.nfs.io.Nfs3File
import com.emc.ecs.nfsclient.nfs.nfs3.Nfs3
import com.emc.ecs.nfsclient.rpc.CredentialUnix
import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.share.DiskShare
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.Request
import okhttp3.Response
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.EnumSet
import java.util.LinkedHashMap
import java.util.Locale
import java.util.Properties
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Localhost-only (127.0.0.1) HTTP/1.1 Range streaming proxy for ALL 4 remote protocols
 * (WebDAV / SFTP / SMB / NFS).
 *
 * Hardened streaming architecture:
 *  - Deterministic bounded LRU token registry (2,048 entries; never clears active tokens mid-playlist).
 *  - Full 4-protocol Content-Length discovery (including WebDAV `Range: bytes=0-0` fallback for
 *    cloud/Alist 302 CDNs that reject `HEAD`, plus SFTP `lstat` and SMB `FileStandardInformation`).
 *  - Upstream-first connection opening with transient retry BEFORE writing HTTP 200/206 headers,
 *    preventing 0-byte truncated HTTP 206 responses that previously triggered ExoPlayer container
 *    `ParserException` ("decoding error").
 *  - Pooled SSH `Session` reuse for SFTP so rapid MP4 `moov` / MKV `Cues` Range seeks avoid
 *    repeated Diffie-Hellman SSH handshakes.
 */
object RemoteStreamProxyServer {

    private const val MAX_REGISTERED_TARGETS = 2048
    private const val SFTP_SESSION_IDLE_TTL_MS = 45_000L
    private const val MAX_IDLE_SFTP_SESSIONS_PER_HOST = 3

    private class StreamTarget(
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

    private data class PooledSftpSession(
        val session: Session,
        var lastUsedMs: Long
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val targetsLock = Any()
    private val targetsLru = object : LinkedHashMap<String, StreamTarget>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, StreamTarget>?): Boolean {
            return size > MAX_REGISTERED_TARGETS
        }
    }
    private val sftpPoolLock = Any()
    private val sftpIdlePools = HashMap<String, ArrayDeque<PooledSftpSession>>()

    private val webDavHelper = BlinkWebDavClient()
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var boundPort: Int = -1

    fun registerStream(
        peer: LanPeer,
        remotePath: String,
        fileName: String,
        sizeBytes: Long,
        credentials: PeerCredentials?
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
                    peer = peer,
                    remotePath = remotePath,
                    fileName = fileName,
                    initialSizeBytes = sizeBytes,
                    credentials = credentials
                )
            }
        }
        val encodedName = URLEncoder.encode(fileName, "UTF-8").replace("+", "%20")
        return "http://127.0.0.1:$boundPort/stream/$token/$encodedName"
    }

    internal fun registerLocalBytesForTest(fileName: String, bytes: ByteArray): String {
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
                peer = dummyPeer,
                remotePath = "/$fileName",
                fileName = fileName,
                initialSizeBytes = bytes.size.toLong(),
                credentials = null,
                localTestBytes = bytes
            )
        }
        val encodedName = URLEncoder.encode(fileName, "UTF-8").replace("+", "%20")
        return "http://127.0.0.1:$boundPort/stream/$token/$encodedName"
    }

    private fun lookupTarget(token: String): StreamTarget? = synchronized(targetsLock) {
        targetsLru[token]
    }

    private fun computeDeterministicToken(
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
            append(credentials?.password.orEmpty())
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
        val ss = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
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
        socket.use { sock ->
            runCatching {
                sock.soTimeout = 60_000
                sock.tcpNoDelay = true
                val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
                val requestLine = reader.readLine() ?: return
                val parts = requestLine.split(' ')
                if (parts.size < 2) return
                val method = parts[0].uppercase(Locale.ROOT)
                val path = parts[1]

                var rangeHeader: String? = null
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    if (line.startsWith("Range:", ignoreCase = true)) {
                        rangeHeader = line.substringAfter(':').trim()
                    }
                }

                val token = path.removePrefix("/stream/").substringBefore('/')
                val target = lookupTarget(token)
                val out = sock.getOutputStream()
                if (target == null) {
                    writeSimpleResponse(out, 404, "Not Found")
                    return
                }

                val totalLength = resolveContentLength(target)
                val mime = guessMimeType(target.fileName)
                val (start, end, isPartial) = parseRange(rangeHeader, totalLength)

                if (totalLength > 0L && start >= totalLength) {
                    val headers = "HTTP/1.1 416 Range Not Satisfiable\r\n" +
                        "Content-Range: bytes */$totalLength\r\n" +
                        "Connection: close\r\n\r\n"
                    out.write(headers.toByteArray(Charsets.US_ASCII))
                    out.flush()
                    return
                }

                val contentLength = if (totalLength > 0L) (end - start + 1L) else -1L
                if (method == "HEAD") {
                    writeStreamHeaders(out, isPartial && totalLength > 0L, mime, start, end, totalLength, contentLength)
                    return
                }

                serveGetStreamUpstreamFirst(
                    target = target,
                    mime = mime,
                    rangeHeader = rangeHeader,
                    startOffset = start,
                    endOffset = end,
                    knownTotalLength = totalLength,
                    bytesToSend = contentLength,
                    isPartialRequested = isPartial,
                    out = out
                )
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
        contentLength: Long
    ) {
        val sb = StringBuilder()
        sb.append(if (isPartial) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
        sb.append("Content-Type: $mime\r\n")
        sb.append("Accept-Ranges: bytes\r\n")
        if (contentLength >= 0L) sb.append("Content-Length: $contentLength\r\n")
        if (isPartial && totalLength > 0L) {
            sb.append("Content-Range: bytes $start-$end/$totalLength\r\n")
        }
        sb.append("Connection: close\r\n\r\n")
        out.write(sb.toString().toByteArray(Charsets.US_ASCII))
        out.flush()
    }

    internal fun parseTotalFromContentRange(contentRange: String?): Long {
        if (contentRange.isNullOrBlank()) return -1L
        val slash = contentRange.lastIndexOf('/')
        if (slash < 0 || slash == contentRange.lastIndex) return -1L
        return contentRange.substring(slash + 1).trim().toLongOrNull()?.takeIf { it > 0L } ?: -1L
    }

    private fun resolveContentLength(target: StreamTarget): Long {
        val cached = target.resolvedSizeBytes
        if (cached > 0L) return cached
        val probed = when (target.peer.protocol) {
            RemoteProtocol.WEBDAV -> probeWebDavLength(target)
            RemoteProtocol.SFTP -> probeSftpLength(target)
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

        // 1. Try standard HEAD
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

        // 2. Fallback: 1-byte Range GET (works on Alist / cloud 302 CDNs that reject HEAD)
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

    private fun probeSftpLength(target: StreamTarget): Long = runCatching {
        withSftpChannel(target) { channel ->
            val sftpPath = BlinkSftpClient.normalizeSftpPath(target.remotePath)
            channel.lstat(sftpPath)?.size?.takeIf { it > 0L } ?: -1L
        }
    }.getOrDefault(-1L)

    private fun probeSmbLength(target: StreamTarget): Long = runCatching {
        withSmbShare(target) { ds ->
            val info = ds.getFileInformation(BlinkSmbClient.toSmbPath(target.remotePath))
            info.standardInformation.endOfFile.takeIf { it > 0L } ?: -1L
        }
    }.getOrDefault(-1L)

    private fun probeNfsLength(target: StreamTarget): Long = runCatching {
        val exportPath = target.peer.basePath.trim().let { if (it.startsWith("/")) it else "/$it" }
        val nfs = Nfs3(target.peer.ip, exportPath, CredentialUnix(0, 0, null), 3)
        Nfs3File(nfs, BlinkSftpClient.normalizeSftpPath(target.remotePath)).length().takeIf { it > 0L } ?: -1L
    }.getOrDefault(-1L)

    /**
     * Opens the upstream remote stream BEFORE sending HTTP 200/206 headers to ExoPlayer so
     * transient auth/connection failures return real HTTP status codes instead of 0-byte truncated
     * 206 bodies that cause false container/decoder errors.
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
        out: OutputStream
    ) {
        val localBytes = target.localTestBytes
        if (localBytes != null) {
            val safeStart = startOffset.coerceIn(0L, localBytes.size.toLong()).toInt()
            val safeLen = if (bytesToSend >= 0L) {
                bytesToSend.coerceIn(0L, (localBytes.size - safeStart).toLong()).toInt()
            } else {
                localBytes.size - safeStart
            }
            writeStreamHeaders(
                out = out,
                isPartial = isPartialRequested && knownTotalLength > 0L,
                mime = mime,
                start = safeStart.toLong(),
                end = (safeStart + safeLen - 1).coerceAtLeast(0).toLong(),
                totalLength = localBytes.size.toLong(),
                contentLength = safeLen.toLong()
            )
            out.write(localBytes, safeStart, safeLen)
            out.flush()
            return
        }

        when (target.peer.protocol) {
            RemoteProtocol.WEBDAV -> serveWebDavUpstreamFirst(
                target, mime, rangeHeader, startOffset, endOffset, knownTotalLength, bytesToSend, isPartialRequested, out
            )
            RemoteProtocol.SFTP -> serveSftpUpstreamFirst(
                target, mime, startOffset, endOffset, knownTotalLength, bytesToSend, isPartialRequested, out
            )
            RemoteProtocol.SMB -> serveSmbUpstreamFirst(
                target, mime, startOffset, endOffset, knownTotalLength, bytesToSend, isPartialRequested, out
            )
            RemoteProtocol.NFS -> serveNfsUpstreamFirst(
                target, mime, startOffset, endOffset, knownTotalLength, bytesToSend, isPartialRequested, out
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
        out: OutputStream
    ) {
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
            if (attempt == 0) runCatching { Thread.sleep(120L) }
        }

        val activeResp = resp
        if (activeResp == null) {
            writeSimpleResponse(out, lastStatus, "Upstream WebDAV Error")
            return
        }

        activeResp.use { r ->
            val body = r.body
            if (body == null) {
                writeSimpleResponse(out, 502, "Empty Upstream Body")
                return
            }

            // Discover totalLength dynamically if PROPFIND/HEAD did not supply it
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

            writeStreamHeaders(
                out = out,
                isPartial = effectivePartial,
                mime = mime,
                start = startOffset,
                end = effectiveEnd,
                totalLength = effectiveTotal,
                contentLength = effectiveContentLen
            )

            body.byteStream().use { input ->
                // If upstream ignored Range and returned 200 OK when startOffset > 0, skip forward cleanly
                if (r.code == 200 && startOffset > 0L) {
                    if (!skipExactBytes(input, startOffset)) return
                }
                pumpStream(input, out, effectiveContentLen)
            }
        }
    }

    private fun serveSftpUpstreamFirst(
        target: StreamTarget,
        mime: String,
        startOffset: Long,
        endOffset: Long,
        knownTotalLength: Long,
        bytesToSend: Long,
        isPartialRequested: Boolean,
        out: OutputStream
    ) {
        val sftpPath = BlinkSftpClient.normalizeSftpPath(target.remotePath)
        var session: Session? = null
        var channel: ChannelSftp? = null
        var input: InputStream? = null

        for (attempt in 0..1) {
            try {
                val borrowed = borrowSftpSession(target)
                session = borrowed
                val ch = (borrowed.openChannel("sftp") as ChannelSftp).apply { connect(8_000) }
                channel = ch
                input = ch.get(sftpPath, null, startOffset)
                break
            } catch (_: Throwable) {
                runCatching { input?.close() }
                runCatching { channel?.disconnect() }
                runCatching { session?.disconnect() }
                input = null
                channel = null
                session = null
                if (attempt == 0) runCatching { Thread.sleep(120L) }
            }
        }

        val readyStream = input
        val activeChannel = channel
        val activeSession = session
        if (readyStream == null || activeChannel == null || activeSession == null) {
            writeSimpleResponse(out, 502, "Upstream SFTP Error")
            return
        }

        var completedCleanly = false
        try {
            writeStreamHeaders(
                out = out,
                isPartial = isPartialRequested && knownTotalLength > 0L,
                mime = mime,
                start = startOffset,
                end = endOffset,
                totalLength = knownTotalLength,
                contentLength = bytesToSend
            )
            readyStream.use { sftpIn ->
                completedCleanly = pumpStream(sftpIn, out, bytesToSend)
            }
        } finally {
            runCatching { activeChannel.disconnect() }
            if (completedCleanly && activeSession.isConnected) {
                returnSftpSession(target, activeSession)
            } else {
                // Returning or discarding safely: even when ExoPlayer closes early after a Range
                // probe, disconnecting only `ChannelSftp` leaves the SSH multiplex session healthy!
                if (activeSession.isConnected) {
                    returnSftpSession(target, activeSession)
                } else {
                    runCatching { activeSession.disconnect() }
                }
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
        out: OutputStream
    ) {
        var headersSent = false
        for (attempt in 0..1) {
            val ok = runCatching {
                withSmbShare(target) { ds ->
                    val rf = ds.openFile(
                        BlinkSmbClient.toSmbPath(target.remotePath),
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
                            contentLength = bytesToSend
                        )
                        headersSent = true
                        val buf = ByteArray(128 * 1024)
                        var offset = startOffset
                        var remaining = if (bytesToSend >= 0L) bytesToSend else Long.MAX_VALUE
                        while (remaining > 0L) {
                            val chunk = minOf(buf.size.toLong(), remaining).toInt()
                            val read = file.read(buf, offset, 0, chunk)
                            if (read <= 0) break
                            out.write(buf, 0, read)
                            offset += read
                            remaining -= read
                        }
                        out.flush()
                    }
                }
                true
            }.getOrDefault(false)
            if (ok || headersSent) return
            if (attempt == 0) runCatching { Thread.sleep(120L) }
        }
        if (!headersSent) {
            writeSimpleResponse(out, 502, "Upstream SMB Error")
        }
    }

    private fun serveNfsUpstreamFirst(
        target: StreamTarget,
        mime: String,
        startOffset: Long,
        endOffset: Long,
        knownTotalLength: Long,
        bytesToSend: Long,
        isPartialRequested: Boolean,
        out: OutputStream
    ) {
        val rf = runCatching {
            val exportPath = target.peer.basePath.trim().let { if (it.startsWith("/")) it else "/$it" }
            val nfs = Nfs3(target.peer.ip, exportPath, CredentialUnix(0, 0, null), 3)
            Nfs3File(nfs, BlinkSftpClient.normalizeSftpPath(target.remotePath))
        }.getOrNull()

        if (rf == null) {
            writeSimpleResponse(out, 502, "Upstream NFS Error")
            return
        }

        val buf = ByteArray(128 * 1024)
        var offset = startOffset
        var remaining = if (bytesToSend >= 0L) bytesToSend else Long.MAX_VALUE
        val firstChunk = minOf(buf.size.toLong(), remaining).toInt().coerceAtLeast(1)
        val firstResp = runCatching { rf.read(offset, firstChunk, buf, 0) }.getOrNull()
        if (firstResp == null) {
            writeSimpleResponse(out, 502, "Upstream NFS Read Error")
            return
        }

        writeStreamHeaders(
            out = out,
            isPartial = isPartialRequested && knownTotalLength > 0L,
            mime = mime,
            start = startOffset,
            end = endOffset,
            totalLength = knownTotalLength,
            contentLength = bytesToSend
        )

        val firstRead = firstResp.bytesRead
        if (firstRead > 0) {
            out.write(buf, 0, firstRead)
            offset += firstRead
            remaining -= firstRead
        }
        if (firstRead <= 0 || firstResp.isEof) {
            out.flush()
            return
        }

        while (remaining > 0L) {
            val chunk = minOf(buf.size.toLong(), remaining).toInt()
            val resp = rf.read(offset, chunk, buf, 0)
            val read = resp.bytesRead
            if (read <= 0) break
            out.write(buf, 0, read)
            offset += read
            remaining -= read
            if (resp.isEof) break
        }
        out.flush()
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
        val buf = ByteArray(128 * 1024)
        var remaining = if (maxBytes >= 0L) maxBytes else Long.MAX_VALUE
        while (remaining > 0L) {
            val chunk = minOf(buf.size.toLong(), remaining).toInt()
            val read = input.read(buf, 0, chunk)
            if (read <= 0) break
            out.write(buf, 0, read)
            remaining -= read
        }
        out.flush()
        return true
    }

    private fun sftpPoolKey(target: StreamTarget): String {
        val creds = target.credentials?.takeIf { it.username.isNotBlank() }
            ?: PeerCredentials(username = "blink", password = "")
        return "${target.peer.ip}:${target.peer.port}|${creds.username}|${creds.password.hashCode()}"
    }

    private fun borrowSftpSession(target: StreamTarget): Session {
        val key = sftpPoolKey(target)
        val now = System.currentTimeMillis()
        synchronized(sftpPoolLock) {
            val queue = sftpIdlePools[key]
            while (queue != null && queue.isNotEmpty()) {
                val entry = queue.removeFirst()
                if (now - entry.lastUsedMs <= SFTP_SESSION_IDLE_TTL_MS && entry.session.isConnected) {
                    return entry.session
                } else {
                    runCatching { entry.session.disconnect() }
                }
            }
        }
        val creds = target.credentials?.takeIf { it.username.isNotBlank() }
            ?: PeerCredentials(username = "blink", password = "")
        return JSch().getSession(creds.username, target.peer.ip, target.peer.port).apply {
            setSocketFactory(LanJschSocketFactory)
            setPassword(creds.password)
            setConfig(Properties().apply {
                put("StrictHostKeyChecking", "no")
                put("PreferredAuthentications", "none,password,keyboard-interactive")
            })
            connect(8_000)
        }
    }

    private fun returnSftpSession(target: StreamTarget, session: Session) {
        if (!session.isConnected) return
        val key = sftpPoolKey(target)
        val now = System.currentTimeMillis()
        var evicted: Session? = null
        synchronized(sftpPoolLock) {
            val queue = sftpIdlePools.getOrPut(key) { ArrayDeque() }
            queue.removeIf { entry ->
                val stale = now - entry.lastUsedMs > SFTP_SESSION_IDLE_TTL_MS || !entry.session.isConnected
                if (stale) runCatching { entry.session.disconnect() }
                stale
            }
            if (queue.size >= MAX_IDLE_SFTP_SESSIONS_PER_HOST) {
                evicted = queue.removeLast().session
            }
            queue.addFirst(PooledSftpSession(session, now))
        }
        evicted?.let { runCatching { it.disconnect() } }
    }

    private fun <T> withSftpChannel(target: StreamTarget, block: (ChannelSftp) -> T): T {
        val session = borrowSftpSession(target)
        var channel: ChannelSftp? = null
        try {
            val ch = (session.openChannel("sftp") as ChannelSftp).apply { connect(8_000) }
            channel = ch
            return block(ch)
        } finally {
            runCatching { channel?.disconnect() }
            if (session.isConnected) {
                returnSftpSession(target, session)
            } else {
                runCatching { session.disconnect() }
            }
        }
    }

    private fun <T> withSmbShare(target: StreamTarget, block: (DiskShare) -> T): T {
        val shareName = target.peer.basePath.trim().trim('/', '\\')
        val config = SmbConfig.builder()
            .withSocketFactory(LanNetworkUtils.lanAwareSocketFactory)
            .withTimeout(15, TimeUnit.SECONDS)
            .withSoTimeout(30, TimeUnit.SECONDS)
            .build()
        val creds = target.credentials
        val auth = if (creds == null || creds.username.isBlank()) {
            AuthenticationContext.guest()
        } else {
            val domain = if (creds.username.contains('\\')) creds.username.substringBefore('\\') else ""
            val user = if (creds.username.contains('\\')) creds.username.substringAfter('\\') else creds.username
            AuthenticationContext(user, creds.password.toCharArray(), domain)
        }
        SMBClient(config).use { client ->
            client.connect(target.peer.ip, target.peer.port).use { conn ->
                conn.authenticate(auth).use { session ->
                    val share = session.connectShare(shareName) as? DiskShare
                        ?: throw IOException("无法打开 SMB 共享目录：$shareName")
                    share.use { ds ->
                        return block(ds)
                    }
                }
            }
        }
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
