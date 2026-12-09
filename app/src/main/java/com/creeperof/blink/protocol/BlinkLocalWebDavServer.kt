package com.creeperof.blink.protocol

import android.util.Base64
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

data class PhoneShareConfig(
    val rootDir: File,
    val shareAlias: String = "Phone",
    val deviceName: String = "Blink-Android",
    val port: Int = 52440,
    val readOnly: Boolean = false,
    val requireAuth: Boolean = false,
    val username: String = "blink",
    val password: String = "",
    val deviceId: String = ""
)

/**
 * Lightweight built-in HTTP/WebDAV server + UDP 52441 LAN beacon so Windows Blink
 * can auto-discover and reverse-mount the Android phone's storage.
 */
class BlinkLocalWebDavServer(private val config: PhoneShareConfig) {
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var beaconSocket: DatagramSocket? = null
    @Volatile var activeBeaconPort: Int = 0
        private set
    private val pool = Executors.newCachedThreadPool()

    val isRunning: Boolean get() = running.get()

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val ss = ServerSocket(config.port).apply { reuseAddress = true }
        serverSocket = ss

        pool.execute { acceptLoop(ss) }
        pool.execute { beaconLoop() }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        runCatching { serverSocket?.close() }
        runCatching { beaconSocket?.close() }
        serverSocket = null
        beaconSocket = null
        pool.shutdownNow()
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (running.get()) {
            val client = runCatching { ss.accept() }.getOrNull() ?: break
            pool.execute { handleClient(client) }
        }
    }

    private fun beaconLoop() {
        var ds: DatagramSocket? = null
        var boundPort = 0
        for (candidatePort in LanDiscoveryClient.DISCOVERY_PORTS) {
            val bound = runCatching {
                LanNetworkUtils.createReusableUdpSocket(candidatePort, soTimeoutMs = 500)
            }.getOrNull()
            if (bound != null) {
                ds = bound
                boundPort = candidatePort
                break
            }
        }
        if (ds == null) {
            activeBeaconPort = 0
            return
        }
        beaconSocket = ds
        activeBeaconPort = boundPort
        val buf = ByteArray(512)
        try {
            while (running.get()) {
                val pkt = DatagramPacket(buf, buf.size)
                val received = runCatching { ds.receive(pkt); true }.getOrDefault(false)
                if (!received) continue
                val msg = String(pkt.data, pkt.offset, pkt.length, Charsets.UTF_8)
                if (!msg.startsWith(LanDiscoveryClient.PROBE_MSG)) continue
                val reply = buildAnnouncePayload(pkt.address)
                val bytes = reply.toByteArray(Charsets.UTF_8)
                runCatching {
                    ds.send(DatagramPacket(bytes, bytes.size, pkt.address, pkt.port))
                }
            }
        } finally {
            activeBeaconPort = 0
        }
    }

    internal fun buildAnnouncePayload(peerAddr: InetAddress? = null): String {
        val dev = config.deviceName.replace("|", "_").replace("\r", "").replace("\n", "").ifBlank { "Blink-Android" }
        val ip = LanNetworkUtils.detectPrimaryLanIp(peerAddr)
        val devId = LanNetworkUtils.sanitizeDeviceId(config.deviceId.ifBlank { LanNetworkUtils.getDeviceId() })
        return "${LanDiscoveryClient.REPLY_PREFIX}${config.port}|${if (config.requireAuth) "1" else "0"}|1|1|$dev|$ip|0|2222|$devId"
    }

    private fun handleClient(socket: Socket) {
        socket.use { sock ->
            sock.soTimeout = 15_000
            val input = BufferedInputStream(sock.getInputStream())
            val output = sock.getOutputStream()

            val headerBytes = readHttpHeaders(input) ?: return
            val headerText = String(headerBytes, Charsets.ISO_8859_1)
            val lines = headerText.split("\r\n")
            val reqLine = lines.firstOrNull()?.split(" ") ?: return
            if (reqLine.size < 2) return

            val method = reqLine[0].uppercase(Locale.ROOT)
            val rawUri = reqLine[1].substringBefore('?')
            val uriPath = runCatching { URLDecoder.decode(rawUri.replace("+", "%2B"), "UTF-8") }.getOrDefault(rawUri)

            val headers = HashMap<String, String>()
            for (i in 1 until lines.size) {
                val idx = lines[i].indexOf(':')
                if (idx > 0) {
                    headers[lines[i].substring(0, idx).trim().lowercase(Locale.ROOT)] = lines[i].substring(idx + 1).trim()
                }
            }

            if (config.requireAuth && !checkBasicAuth(headers["authorization"])) {
                sendText(
                    output, 401, "Unauthorized", "text/plain", "Unauthorized",
                    "WWW-Authenticate: Basic realm=\"Blink Android\"\r\n"
                )
                return
            }

            val subPath = stripDavPrefix(uriPath)

            when (method) {
                "OPTIONS" -> sendText(
                    output, 200, "OK", "text/plain", "",
                    "DAV: 1, 2\r\nAllow: OPTIONS, PROPFIND, GET, HEAD, PUT, MKCOL, DELETE, MOVE, COPY\r\nMS-Author-Via: DAV\r\n"
                )
                "PROPFIND" -> handlePropfind(output, subPath, headers["depth"]?.toIntOrNull() ?: 1)
                "GET", "HEAD" -> handleGetOrHead(output, subPath, headers["range"], method == "HEAD")
                "MKCOL" -> handleMkcol(output, subPath)
                "DELETE" -> handleDelete(output, subPath)
                "PUT" -> handlePut(input, output, subPath, headers)
                "MOVE" -> handleMoveOrCopy(output, subPath, headers, isMove = true)
                "COPY" -> handleMoveOrCopy(output, subPath, headers, isMove = false)
                else -> sendText(output, 405, "Method Not Allowed", "text/plain", "Method Not Allowed")
            }
        }
    }

    private fun stripDavPrefix(uriPath: String): String = when {
        uriPath == "/dav" || uriPath == "/dav/" -> "/"
        uriPath.startsWith("/dav/") -> uriPath.removePrefix("/dav")
        else -> uriPath
    }

    private fun handlePropfind(output: OutputStream, subPath: String, depth: Int) {
        val clean = subPath.trim('/')
        val sb = StringBuilder()
        sb.append("<?xml version=\"1.0\" encoding=\"utf-8\"?><D:multistatus xmlns:D=\"DAV:\">")

        if (clean.isEmpty()) {
            val rootMtime = config.rootDir.lastModified()
            sb.append(davEntry("/dav/", "dav", true, 0L, rootMtime))
            if (depth > 0) {
                sb.append(davEntry("/dav/${config.shareAlias}/", config.shareAlias, true, 0L, rootMtime))
            }
        } else {
            val file = resolveSafeFile(clean)
            if (file == null || !file.exists()) {
                sendText(output, 404, "Not Found", "text/plain", "Not Found")
                return
            }
            val isDir = file.isDirectory
            val leaf = clean.substringAfterLast('/')
            sb.append(davEntry("/dav/$clean", leaf, isDir, if (isDir) 0L else file.length(), file.lastModified()))
            if (isDir && depth > 0) {
                file.listFiles()?.forEach { child ->
                    if (!child.name.startsWith(".")) {
                        sb.append(
                            davEntry(
                                "/dav/$clean/${child.name}",
                                child.name,
                                child.isDirectory,
                                if (child.isDirectory) 0L else child.length(),
                                child.lastModified()
                            )
                        )
                    }
                }
            }
        }
        sb.append("</D:multistatus>")
        sendText(output, 207, "Multi-Status", "application/xml; charset=utf-8", sb.toString(), "DAV: 1, 2\r\n")
    }

    private fun handleGetOrHead(output: OutputStream, subPath: String, rangeHeader: String?, headOnly: Boolean) {
        val clean = subPath.trim('/')
        val file = resolveSafeFile(clean)
        if (file == null || !file.exists() || file.isDirectory) {
            sendText(output, 404, "Not Found", "text/plain", "Not Found")
            return
        }
        val total = file.length()
        var start = 0L
        var end = if (total > 0) total - 1 else 0L
        var partial = false

        if (rangeHeader != null && rangeHeader.startsWith("bytes=") && total > 0) {
            val spec = rangeHeader.removePrefix("bytes=").substringBefore(',').trim()
            val dash = spec.indexOf('-')
            if (dash >= 0) {
                val startStr = spec.substring(0, dash).trim()
                val endStr = spec.substring(dash + 1).trim()
                val s = if (startStr.isEmpty()) {
                    val suffix = endStr.toLongOrNull() ?: 0L
                    (total - suffix).coerceAtLeast(0L)
                } else {
                    startStr.toLongOrNull() ?: 0L
                }
                if (s >= total || s < 0L) {
                    val hdr416 = "HTTP/1.1 416 Range Not Satisfiable\r\n" +
                        "Content-Range: bytes */$total\r\n" +
                        "Content-Length: 0\r\n" +
                        "Connection: close\r\n\r\n"
                    output.write(hdr416.toByteArray(Charsets.ISO_8859_1))
                    output.flush()
                    return
                }
                val e = if (endStr.isEmpty()) total - 1 else (endStr.toLongOrNull() ?: (total - 1)).coerceAtMost(total - 1)
                if (e < s) {
                    val hdr416 = "HTTP/1.1 416 Range Not Satisfiable\r\n" +
                        "Content-Range: bytes */$total\r\n" +
                        "Content-Length: 0\r\n" +
                        "Connection: close\r\n\r\n"
                    output.write(hdr416.toByteArray(Charsets.ISO_8859_1))
                    output.flush()
                    return
                }
                start = s
                end = e
                partial = true
            }
        }
        val sendLen = if (total == 0L) 0L else (end - start + 1)
        val hdr = buildString {
            append("HTTP/1.1 ").append(if (partial) "206 Partial Content" else "200 OK").append("\r\n")
            append("Content-Type: application/octet-stream\r\n")
            append("Accept-Ranges: bytes\r\n")
            append("Content-Length: ").append(sendLen).append("\r\n")
            if (partial) append("Content-Range: bytes $start-$end/$total\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(hdr.toByteArray(Charsets.ISO_8859_1))
        if (!headOnly && sendLen > 0) {
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(start)
                val buf = ByteArray(64 * 1024)
                var rem = sendLen
                while (rem > 0) {
                    val read = raf.read(buf, 0, minOf(buf.size.toLong(), rem).toInt())
                    if (read <= 0) break
                    output.write(buf, 0, read)
                    rem -= read
                }
            }
        }
        output.flush()
    }

    private fun handleMkcol(output: OutputStream, subPath: String) {
        if (config.readOnly) {
            sendText(output, 403, "Forbidden", "text/plain", "Read-only share")
            return
        }
        val file = resolveSafeFile(subPath.trim('/'))
        if (file == null) {
            sendText(output, 404, "Not Found", "text/plain", "Not Found")
            return
        }
        val ok = file.mkdirs() || file.exists()
        sendText(output, if (ok) 201 else 405, if (ok) "Created" else "Method Not Allowed", "text/plain", "")
    }

    private fun handleDelete(output: OutputStream, subPath: String) {
        if (config.readOnly) {
            sendText(output, 403, "Forbidden", "text/plain", "Read-only share")
            return
        }
        val file = resolveSafeFile(subPath.trim('/'))
        if (file == null || !file.exists()) {
            sendText(output, 404, "Not Found", "text/plain", "Not Found")
            return
        }
        val ok = if (file.isDirectory) file.deleteRecursively() else file.delete()
        sendText(output, if (ok) 204 else 500, if (ok) "No Content" else "Error", "text/plain", "")
    }

    private fun handleMoveOrCopy(
        output: OutputStream,
        subPath: String,
        headers: Map<String, String>,
        isMove: Boolean
    ) {
        if (config.readOnly) {
            sendText(output, 403, "Forbidden", "text/plain", "Read-only share")
            return
        }
        val src = resolveSafeFile(subPath.trim('/'))
        if (src == null || !src.exists()) {
            sendText(output, 404, "Not Found", "text/plain", "Not Found")
            return
        }
        val destRaw = headers["destination"]?.trim().orEmpty()
        if (destRaw.isEmpty()) {
            sendText(output, 400, "Bad Request", "text/plain", "Missing Destination")
            return
        }
        val rawDestPath = runCatching {
            if (destRaw.startsWith("http://", ignoreCase = true) || destRaw.startsWith("https://", ignoreCase = true)) {
                URI(destRaw).rawPath
            } else {
                destRaw.substringBefore('?')
            }
        }.getOrElse {
            destRaw.substringAfter("://").substringAfter('/', "").let { "/$it" }.substringBefore('?')
        }
        val decodedDestPath = runCatching {
            URLDecoder.decode(rawDestPath.replace("+", "%2B"), "UTF-8")
        }.getOrDefault(rawDestPath)
        val destSubPath = stripDavPrefix(decodedDestPath)
        val dst = resolveSafeFile(destSubPath.trim('/'))
        if (dst == null) {
            sendText(output, 403, "Forbidden", "text/plain", "Invalid Destination")
            return
        }

        val srcCanon = src.canonicalPath
        val dstCanon = dst.canonicalPath
        if (srcCanon == dstCanon || dstCanon.startsWith(srcCanon + File.separator)) {
            sendText(output, 403, "Forbidden", "text/plain", "Invalid Destination")
            return
        }

        val overwrite = !headers["overwrite"].equals("F", ignoreCase = true)
        val existed = dst.exists()
        if (existed && !overwrite) {
            sendText(output, 412, "Precondition Failed", "text/plain", "Destination exists")
            return
        }

        dst.parentFile?.mkdirs()
        if (existed) {
            val deleted = if (dst.isDirectory) dst.deleteRecursively() else dst.delete()
            if (!deleted) {
                sendText(output, 500, "Internal Server Error", "text/plain", "Failed to replace destination")
                return
            }
        }

        val ok = if (isMove) {
            if (src.renameTo(dst)) {
                true
            } else {
                copyRecursive(src, dst) && (if (src.isDirectory) src.deleteRecursively() else src.delete())
            }
        } else {
            copyRecursive(src, dst)
        }

        if (!ok) {
            sendText(output, 500, "Internal Server Error", "text/plain", "Operation failed")
            return
        }
        if (existed) {
            sendText(output, 204, "No Content", "text/plain", "")
        } else {
            sendText(output, 201, "Created", "text/plain", "")
        }
    }

    private fun copyRecursive(src: File, dst: File): Boolean {
        return runCatching {
            if (src.isDirectory) {
                if (!dst.exists() && !dst.mkdirs()) return false
                src.listFiles()?.forEach { child ->
                    if (!copyRecursive(child, File(dst, child.name))) return false
                }
                true
            } else {
                dst.parentFile?.mkdirs()
                FileInputStream(src).use { fis ->
                    FileOutputStream(dst).use { fos ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val read = fis.read(buf)
                            if (read <= 0) break
                            fos.write(buf, 0, read)
                        }
                        fos.flush()
                    }
                }
                dst.setLastModified(src.lastModified())
                true
            }
        }.getOrDefault(false)
    }

    private fun handlePut(input: InputStream, output: OutputStream, subPath: String, headers: Map<String, String>) {
        if (config.readOnly) {
            sendText(output, 403, "Forbidden", "text/plain", "Read-only share")
            return
        }
        val file = resolveSafeFile(subPath.trim('/'))
        if (file == null) {
            sendText(output, 404, "Not Found", "text/plain", "Not Found")
            return
        }
        file.parentFile?.mkdirs()
        val isChunked = headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true
        FileOutputStream(file).use { fos ->
            if (isChunked) {
                readChunkedBody(input, fos)
            } else {
                val contentLen = headers["content-length"]?.toLongOrNull() ?: 0L
                val buf = ByteArray(64 * 1024)
                var remaining = contentLen
                while (remaining > 0) {
                    val read = input.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                    if (read <= 0) break
                    fos.write(buf, 0, read)
                    remaining -= read
                }
            }
            fos.flush()
        }
        sendText(output, 201, "Created", "text/plain", "")
    }

    private fun readChunkedBody(input: InputStream, out: OutputStream) {
        val buf = ByteArray(64 * 1024)
        while (true) {
            val sizeLine = readAsciiLine(input) ?: break
            val hexSize = sizeLine.substringBefore(';').trim()
            val chunkSize = hexSize.toLongOrNull(16) ?: break
            if (chunkSize <= 0L) {
                // Consume optional trailer lines until empty line
                while (true) {
                    val trailer = readAsciiLine(input)
                    if (trailer == null || trailer.isEmpty()) break
                }
                break
            }
            var remaining = chunkSize
            while (remaining > 0L) {
                val read = input.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                if (read <= 0) return
                out.write(buf, 0, read)
                remaining -= read
            }
            // Consume trailing CRLF after chunk payload
            readAsciiLine(input)
        }
    }

    private fun readAsciiLine(input: InputStream): String? {
        val sb = StringBuilder()
        var prev = -1
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) {
                if (prev == '\r'.code && sb.isNotEmpty()) {
                    sb.setLength(sb.length - 1)
                }
                return sb.toString()
            }
            sb.append(b.toChar())
            prev = b
            if (sb.length > 8192) return sb.toString()
        }
    }

    private fun resolveSafeFile(cleanPath: String): File? {
        if (cleanPath.isEmpty()) return null
        val segments = cleanPath.split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty() || !segments[0].equals(config.shareAlias, ignoreCase = true)) return null
        if (segments.any { it == ".." || it == "." || it.contains('\\') }) return null
        val rel = segments.drop(1).joinToString(File.separator)
        val target = if (rel.isEmpty()) config.rootDir else File(config.rootDir, rel)
        val rootCanonical = config.rootDir.canonicalPath
        val targetCanonical = target.canonicalPath
        if (targetCanonical != rootCanonical && !targetCanonical.startsWith(rootCanonical + File.separator)) {
            return null
        }
        return target
    }

    private fun checkBasicAuth(authHeader: String?): Boolean {
        if (authHeader == null || !authHeader.startsWith("Basic ", ignoreCase = true)) return false
        val expected = Base64.encodeToString(
            "${config.username}:${config.password}".toByteArray(Charsets.UTF_8),
            Base64.NO_WRAP
        )
        return authHeader.substring(6).trim() == expected
    }

    private fun formatHttpDate(epochMs: Long): String {
        val sdf = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("GMT")
        return sdf.format(Date(if (epochMs > 0L) epochMs else System.currentTimeMillis()))
    }

    private fun davEntry(
        hrefPath: String,
        displayName: String,
        isDir: Boolean,
        size: Long,
        lastModifiedMs: Long = 0L
    ): String {
        val encoded = hrefPath.split('/').joinToString("/") { seg ->
            if (seg.isEmpty()) "" else URLEncoder.encode(seg, "UTF-8").replace("+", "%20")
        }
        val finalHref = if (isDir && !encoded.endsWith("/")) "$encoded/" else encoded
        return buildString {
            append("<D:response><D:href>").append(xmlEscape(finalHref)).append("</D:href>")
            append("<D:propstat><D:prop><D:displayname>").append(xmlEscape(displayName)).append("</D:displayname>")
            if (isDir) {
                append("<D:resourcetype><D:collection/></D:resourcetype>")
            } else {
                append("<D:resourcetype/><D:getcontentlength>").append(size).append("</D:getcontentlength>")
            }
            if (lastModifiedMs > 0L) {
                append("<D:getlastmodified>").append(formatHttpDate(lastModifiedMs)).append("</D:getlastmodified>")
            }
            append("</D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>")
        }
    }

    private fun xmlEscape(s: String): String =
        s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private fun sendText(
        output: OutputStream,
        code: Int,
        status: String,
        contentType: String,
        body: String,
        extraHeaders: String = ""
    ) {
        val bodyBytes = body.toByteArray(Charsets.UTF_8)
        val hdr = "HTTP/1.1 $code $status\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${bodyBytes.size}\r\n" +
            "Connection: close\r\n" +
            extraHeaders + "\r\n"
        output.write(hdr.toByteArray(Charsets.ISO_8859_1))
        if (bodyBytes.isNotEmpty()) output.write(bodyBytes)
        output.flush()
    }

    private fun readHttpHeaders(input: InputStream): ByteArray? {
        val baos = ByteArrayOutputStream()
        var matched = 0
        while (baos.size() < 65536) {
            val b = input.read()
            if (b < 0) return null
            baos.write(b)
            matched = when {
                (matched == 0 || matched == 2) && b == '\r'.code -> matched + 1
                (matched == 1 || matched == 3) && b == '\n'.code -> matched + 1
                else -> 0
            }
            if (matched == 4) return baos.toByteArray()
        }
        return null
    }

    companion object {
        fun detectLocalLanIp(): String = LanNetworkUtils.detectPrimaryLanIp()
    }
}
