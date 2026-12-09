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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLEncoder
import java.util.EnumSet
import java.util.Locale
import java.util.Properties
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Localhost-only (127.0.0.1) HTTP/1.1 Range streaming proxy for SFTP / SMB / NFS media playback.
 * Enables Media3 ExoPlayer (and external players like MX Player / VLC) to stream multi-GB NAS
 * videos immediately with instant 206 Partial Content seeking and zero local cache bloat.
 */
object RemoteStreamProxyServer {

    private data class StreamTarget(
        val peer: LanPeer,
        val remotePath: String,
        val fileName: String,
        val sizeBytes: Long,
        val credentials: PeerCredentials?,
        val localTestBytes: ByteArray? = null
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val targets = ConcurrentHashMap<String, StreamTarget>()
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
        val token = UUID.randomUUID().toString().replace("-", "").take(16)
        // Keep registered stream tokens bounded
        if (targets.size > 256) targets.clear()
        targets[token] = StreamTarget(peer, remotePath, fileName, sizeBytes, credentials)
        val encodedName = URLEncoder.encode(fileName, "UTF-8").replace("+", "%20")
        return "http://127.0.0.1:$boundPort/stream/$token/$encodedName"
    }

    internal fun registerLocalBytesForTest(fileName: String, bytes: ByteArray): String {
        ensureStarted()
        val token = UUID.randomUUID().toString().replace("-", "").take(16)
        val dummyPeer = LanPeer(
            deviceName = "Loopback",
            ip = "127.0.0.1",
            port = 0,
            protocol = RemoteProtocol.SFTP
        )
        targets[token] = StreamTarget(
            peer = dummyPeer,
            remotePath = "/$fileName",
            fileName = fileName,
            sizeBytes = bytes.size.toLong(),
            credentials = null,
            localTestBytes = bytes
        )
        val encodedName = URLEncoder.encode(fileName, "UTF-8").replace("+", "%20")
        return "http://127.0.0.1:$boundPort/stream/$token/$encodedName"
    }

    @Synchronized
    private fun ensureStarted() {
        val existing = serverSocket
        if (existing != null && !existing.isClosed && boundPort > 0) return
        val ss = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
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
                sock.soTimeout = 30_000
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
                val target = targets[token]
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

                if (method == "HEAD") return

                streamRange(target, start, contentLength, out)
                out.flush()
            }
        }
    }

    private fun resolveContentLength(target: StreamTarget): Long {
        if (target.sizeBytes > 0L) return target.sizeBytes
        return when (target.peer.protocol) {
            RemoteProtocol.NFS -> runCatching {
                val exportPath = target.peer.basePath.trim().let { if (it.startsWith("/")) it else "/$it" }
                val nfs = Nfs3(target.peer.ip, exportPath, CredentialUnix(0, 0, null), 3)
                Nfs3File(nfs, BlinkSftpClient.normalizeSftpPath(target.remotePath)).length()
            }.getOrDefault(-1L)
            else -> target.sizeBytes
        }
    }

    private fun streamRange(target: StreamTarget, startOffset: Long, bytesToSend: Long, out: OutputStream) {
        val localBytes = target.localTestBytes
        if (localBytes != null) {
            val safeStart = startOffset.coerceIn(0L, localBytes.size.toLong()).toInt()
            val safeLen = if (bytesToSend >= 0L) {
                bytesToSend.coerceIn(0L, (localBytes.size - safeStart).toLong()).toInt()
            } else {
                localBytes.size - safeStart
            }
            out.write(localBytes, safeStart, safeLen)
            out.flush()
            return
        }
        when (target.peer.protocol) {
            RemoteProtocol.SMB -> streamSmbRange(target, startOffset, bytesToSend, out)
            RemoteProtocol.SFTP -> streamSftpRange(target, startOffset, bytesToSend, out)
            RemoteProtocol.NFS -> streamNfsRange(target, startOffset, bytesToSend, out)
            RemoteProtocol.WEBDAV -> Unit
        }
    }

    private fun streamSmbRange(target: StreamTarget, startOffset: Long, bytesToSend: Long, out: OutputStream) {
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
                    val share = session.connectShare(shareName) as? DiskShare ?: return
                    share.use { ds ->
                        val rf = ds.openFile(
                            BlinkSmbClient.toSmbPath(target.remotePath),
                            EnumSet.of(AccessMask.GENERIC_READ),
                            null,
                            SMB2ShareAccess.ALL,
                            SMB2CreateDisposition.FILE_OPEN,
                            null
                        )
                        rf.use { file ->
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
                        }
                    }
                }
            }
        }
    }

    private fun streamSftpRange(target: StreamTarget, startOffset: Long, bytesToSend: Long, out: OutputStream) {
        val creds = target.credentials?.takeIf { it.username.isNotBlank() }
            ?: PeerCredentials(username = "blink", password = "")
        val jsch = JSch()
        val session = jsch.getSession(creds.username, target.peer.ip, target.peer.port).apply {
            setSocketFactory(LanJschSocketFactory)
            setPassword(creds.password)
            setConfig(Properties().apply {
                put("StrictHostKeyChecking", "no")
                put("PreferredAuthentications", "none,password,keyboard-interactive")
            })
            connect(8_000)
        }
        var channel: ChannelSftp? = null
        try {
            channel = (session.openChannel("sftp") as ChannelSftp).apply { connect(8_000) }
            val sftpPath = BlinkSftpClient.normalizeSftpPath(target.remotePath)
            channel.get(sftpPath, null, startOffset).use { input ->
                val buf = ByteArray(128 * 1024)
                var remaining = if (bytesToSend >= 0L) bytesToSend else Long.MAX_VALUE
                while (remaining > 0L) {
                    val chunk = minOf(buf.size.toLong(), remaining).toInt()
                    val read = input.read(buf, 0, chunk)
                    if (read <= 0) break
                    out.write(buf, 0, read)
                    remaining -= read
                }
            }
        } finally {
            runCatching { channel?.disconnect() }
            runCatching { session.disconnect() }
        }
    }

    private fun streamNfsRange(target: StreamTarget, startOffset: Long, bytesToSend: Long, out: OutputStream) {
        val exportPath = target.peer.basePath.trim().let { if (it.startsWith("/")) it else "/$it" }
        val nfs = Nfs3(target.peer.ip, exportPath, CredentialUnix(0, 0, null), 3)
        val rf = Nfs3File(nfs, BlinkSftpClient.normalizeSftpPath(target.remotePath))
        val buf = ByteArray(128 * 1024)
        var offset = startOffset
        var remaining = if (bytesToSend >= 0L) bytesToSend else Long.MAX_VALUE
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
    }

    private fun parseRange(header: String?, totalLength: Long): Triple<Long, Long, Boolean> {
        if (header.isNullOrBlank() || !header.startsWith("bytes=") || totalLength <= 0L) {
            return Triple(0L, (totalLength - 1L).coerceAtLeast(0L), false)
        }
        val spec = header.removePrefix("bytes=").substringBefore(',').trim()
        val dash = spec.indexOf('-')
        if (dash < 0) return Triple(0L, totalLength - 1L, false)
        val startStr = spec.substring(0, dash).trim()
        val endStr = spec.substring(dash + 1).trim()
        val start = if (startStr.isEmpty()) {
            val suffix = endStr.toLongOrNull() ?: 0L
            (totalLength - suffix).coerceAtLeast(0L)
        } else {
            startStr.toLongOrNull() ?: 0L
        }
        val end = if (endStr.isEmpty()) {
            totalLength - 1L
        } else {
            (endStr.toLongOrNull() ?: (totalLength - 1L)).coerceAtMost(totalLength - 1L)
        }
        return Triple(start, end, true)
    }

    private fun writeSimpleResponse(out: OutputStream, code: Int, text: String) {
        val msg = "HTTP/1.1 $code $text\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
        out.write(msg.toByteArray(Charsets.US_ASCII))
        out.flush()
    }

    private fun guessMimeType(name: String): String = when (name.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
        "mp4", "m4v" -> "video/mp4"
        "mkv" -> "video/x-matroska"
        "webm" -> "video/webm"
        "mov" -> "video/quicktime"
        "avi" -> "video/x-msvideo"
        "ts" -> "video/mp2t"
        "flv" -> "video/x-flv"
        "mp3" -> "audio/mpeg"
        "flac" -> "audio/flac"
        "wav" -> "audio/wav"
        "m4a", "aac" -> "audio/mp4"
        "ogg", "opus" -> "audio/ogg"
        else -> "application/octet-stream"
    }
}
