package com.creeperof.blink.protocol

import java.util.Base64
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
import java.net.URLDecoder
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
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
    val deviceId: String = "",
    val onPathsMutated: (List<String>) -> Unit = {},
    val thumbGenerator: ((File, Int) -> ByteArray?)? = null
)

/**
 * Full-featured HTTP/1.1 + WebDAV Class 1 & 2 server + HTML5 Browser Share Center + UDP 52441 LAN beacon.
 * Compatible with:
 *  - Windows Blink (LAN auto-discovery root `/` mount, manual `/dav/` mount, and WinFsp `Z:` local drive mount)
 *  - Windows Explorer native WebDAV (`DavClnt` network location / mapped drive with LOCK/UNLOCK/PROPPATCH)
 *  - RaiDrive, Cyberduck, macOS Finder, PotPlayer/VLC HTTP Range streaming, and direct PC/mobile web browsers.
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
            runCatching {
                sock.tcpNoDelay = true
                sock.soTimeout = 20_000
                val input = BufferedInputStream(sock.getInputStream(), 64 * 1024)
                val output = sock.getOutputStream()

                var requestsOnConn = 0
                while (running.get() && requestsOnConn < 128) {
                    val headerBytes = readHttpHeaders(input) ?: break
                    requestsOnConn++
                    val keepAlive = processSingleRequest(headerBytes, input, output)
                    if (!keepAlive) break
                }
            }
        }
    }

    private fun processSingleRequest(
        headerBytes: ByteArray,
        input: InputStream,
        output: OutputStream
    ): Boolean {
        val headerText = String(headerBytes, Charsets.ISO_8859_1)
        val lines = headerText.split("\r\n")
        val reqLine = lines.firstOrNull()?.split(' ')?.filter { it.isNotEmpty() } ?: return false
        if (reqLine.size < 2) return false

        val method = reqLine[0].uppercase(Locale.ROOT)
        val blinkThumbPx = BlinkServerThumbnailProducer.extractBlinkThumbPx(reqLine[1])
        val rawTarget = extractRawPath(reqLine[1])
        val uriPath = decodePercentUtf8(rawTarget)
        val httpVer = reqLine.getOrNull(2)?.uppercase(Locale.ROOT).orEmpty()

        val headers = HashMap<String, String>()
        for (i in 1 until lines.size) {
            val idx = lines[i].indexOf(':')
            if (idx > 0) {
                headers[lines[i].substring(0, idx).trim().lowercase(Locale.ROOT)] = lines[i].substring(idx + 1).trim()
            }
        }

        val connHdr = headers["connection"].orEmpty().lowercase(Locale.ROOT)
        val clientWantsClose = connHdr.contains("close") || (httpVer == "HTTP/1.0" && !connHdr.contains("keep-alive"))
        val keepAlive = !clientWantsClose

        val isChunked = headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true
        val contentLen = headers["content-length"]?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L

        if (config.requireAuth && !checkBasicAuth(headers["authorization"])) {
            val drained = drainRequestBodySafely(input, contentLen, isChunked, maxDrainBytes = 1024L * 1024L)
            sendText(
                output, 401, "Unauthorized", "text/plain; charset=utf-8", "401 Unauthorized",
                extraHeaders = "WWW-Authenticate: Basic realm=\"Blink Android\", charset=\"UTF-8\"\r\n",
                keepAlive = keepAlive && drained
            )
            return keepAlive && drained
        }

        // PUT consumes its own body stream directly; drain any small request body (e.g. PROPFIND/LOCK/PROPPATCH XML)
        // for all other methods BEFORE responding so closing or reusing the socket never triggers a TCP RST!
        if (method != "PUT") {
            val drained = drainRequestBodySafely(input, contentLen, isChunked, maxDrainBytes = 4L * 1024L * 1024L)
            if (!drained) {
                sendText(output, 413, "Payload Too Large", "text/plain; charset=utf-8", "Payload Too Large", keepAlive = false)
                return false
            }
        }

        return try {
            // Browser-explicit prefix `/browse/...`
            if ((method == "GET" || method == "HEAD") && (uriPath == "/browse" || uriPath.startsWith("/browse/"))) {
                val browseSub = if (uriPath == "/browse") "/" else uriPath.removePrefix("/browse")
                handleBrowserDirOrFile(output, browseSub, headers["range"], method == "HEAD", keepAlive)
                return keepAlive
            }

            // Preserve the exact mount prefix requested by the client (`/dav` vs ``) so `<D:href>`
            // matches `WebDavClient.cpp`'s `self_path_norm` whether connected via `http://ip:port` or `http://ip:port/dav/`.
            val usesDavPrefix = uriPath == "/dav" || uriPath.startsWith("/dav/")
            val mountPrefix = if (usesDavPrefix) "/dav" else ""
            val subPath = stripDavPrefix(uriPath)

            when (method) {
                "OPTIONS" -> {
                    sendText(
                        output, 200, "OK", "text/plain", "",
                        extraHeaders = "DAV: 1, 2\r\n" +
                            "Allow: OPTIONS, PROPFIND, PROPPATCH, LOCK, UNLOCK, GET, HEAD, PUT, MKCOL, DELETE, MOVE, COPY\r\n" +
                            "MS-Author-Via: DAV\r\n",
                        keepAlive = keepAlive
                    )
                    keepAlive
                }
                "PROPFIND" -> {
                    val depthHdr = headers["depth"]?.trim()?.lowercase(Locale.ROOT)
                    val depth = when (depthHdr) {
                        "0" -> 0
                        "1" -> 1
                        "infinity", null, "" -> 1
                        else -> depthHdr.toIntOrNull()?.coerceIn(0, 1) ?: 1
                    }
                    handlePropfind(output, mountPrefix, subPath, depth, keepAlive)
                    keepAlive
                }
                "PROPPATCH" -> {
                    handleProppatch(output, mountPrefix, subPath, keepAlive)
                    keepAlive
                }
                "LOCK" -> {
                    handleLock(output, mountPrefix, subPath, keepAlive)
                    keepAlive
                }
                "UNLOCK" -> {
                    sendEmpty(output, 204, "No Content", keepAlive = keepAlive)
                    keepAlive
                }
                "GET", "HEAD" -> {
                    handleGetOrHead(output, subPath, headers["range"], method == "HEAD", keepAlive, blinkThumbPx)
                    keepAlive
                }
                "MKCOL" -> {
                    handleMkcol(output, subPath, keepAlive)
                    keepAlive
                }
                "DELETE" -> {
                    handleDelete(output, subPath, keepAlive)
                    keepAlive
                }
                "PUT" -> handlePut(input, output, subPath, headers, contentLen, isChunked, keepAlive)
                "MOVE" -> {
                    handleMoveOrCopy(output, subPath, headers, isMove = true, keepAlive = keepAlive)
                    keepAlive
                }
                "COPY" -> {
                    handleMoveOrCopy(output, subPath, headers, isMove = false, keepAlive = keepAlive)
                    keepAlive
                }
                else -> {
                    sendText(output, 405, "Method Not Allowed", "text/plain; charset=utf-8", "Method Not Allowed", keepAlive = keepAlive)
                    keepAlive
                }
            }
        } catch (e: Throwable) {
            runCatching {
                sendText(
                    output, 500, "Internal Server Error", "text/plain; charset=utf-8",
                    "Server Error: ${e.message ?: e.javaClass.simpleName}",
                    keepAlive = false
                )
            }
            false
        }
    }

    private fun extractRawPath(requestTarget: String): String {
        val noQuery = requestTarget.substringBefore('?').substringBefore('#')
        if (noQuery.startsWith("http://", ignoreCase = true) || noQuery.startsWith("https://", ignoreCase = true)) {
            val afterScheme = noQuery.substringAfter("://")
            val slashIdx = afterScheme.indexOf('/')
            return if (slashIdx >= 0) afterScheme.substring(slashIdx) else "/"
        }
        return if (noQuery.startsWith("/")) noQuery else "/$noQuery"
    }

    private fun decodePercentUtf8(rawPath: String): String {
        return runCatching {
            URLDecoder.decode(rawPath.replace("+", "%2B"), "UTF-8")
        }.getOrDefault(rawPath)
    }

    private fun stripDavPrefix(uriPath: String): String = when {
        uriPath == "/dav" || uriPath == "/dav/" -> "/"
        uriPath.startsWith("/dav/") -> uriPath.removePrefix("/dav")
        else -> uriPath
    }

    private fun drainRequestBodySafely(
        input: InputStream,
        contentLen: Long,
        isChunked: Boolean,
        maxDrainBytes: Long
    ): Boolean {
        if (isChunked) {
            val sink = object : OutputStream() {
                var count = 0L
                override fun write(b: Int) {
                    count++
                    if (count > maxDrainBytes) throw IllegalStateException("Body exceeds drain cap")
                }
                override fun write(b: ByteArray, off: Int, len: Int) {
                    count += len
                    if (count > maxDrainBytes) throw IllegalStateException("Body exceeds drain cap")
                }
            }
            return runCatching { readChunkedBody(input, sink) }.isSuccess
        }
        if (contentLen <= 0L) return true
        if (contentLen > maxDrainBytes) return false
        val buf = ByteArray(16 * 1024)
        var rem = contentLen
        while (rem > 0L) {
            val got = input.read(buf, 0, minOf(buf.size.toLong(), rem).toInt())
            if (got <= 0) return false
            rem -= got
        }
        return true
    }

    private fun handlePropfind(
        output: OutputStream,
        mountPrefix: String,
        subPath: String,
        depth: Int,
        keepAlive: Boolean
    ) {
        val clean = subPath.trim('/')
        val sb = StringBuilder(2048)
        sb.append("<?xml version=\"1.0\" encoding=\"utf-8\"?><D:multistatus xmlns:D=\"DAV:\">")

        if (clean.isEmpty()) {
            val rootMtime = config.rootDir.lastModified()
            val rootHref = if (mountPrefix.isEmpty()) "/" else "$mountPrefix/"
            val rootName = if (mountPrefix.isEmpty()) "" else "dav"
            sb.append(davEntry(rootHref, rootName, true, 0L, rootMtime))
            if (depth > 0) {
                sb.append(davEntry("$mountPrefix/${config.shareAlias}/", config.shareAlias, true, 0L, rootMtime))
            }
        } else {
            val file = resolveSafeFile(clean)
            if (file == null || !file.exists()) {
                sendText(output, 404, "Not Found", "text/plain; charset=utf-8", "Not Found", keepAlive = keepAlive)
                return
            }
            val isDir = file.isDirectory
            val leaf = clean.substringAfterLast('/')
            sb.append(davEntry("$mountPrefix/$clean", leaf, isDir, if (isDir) 0L else file.length(), file.lastModified()))
            if (isDir && depth > 0) {
                val children = file.listFiles()
                if (children != null) {
                    for (child in children) {
                        val cname = child.name
                        if (cname == "." || cname == ".." || cname.endsWith(".blinktmp")) continue
                        val cIsDir = child.isDirectory
                        sb.append(
                            davEntry(
                                "$mountPrefix/$clean/$cname",
                                cname,
                                cIsDir,
                                if (cIsDir) 0L else child.length(),
                                child.lastModified()
                            )
                        )
                    }
                }
            }
        }
        sb.append("</D:multistatus>")
        sendText(output, 207, "Multi-Status", "application/xml; charset=utf-8", sb.toString(), "DAV: 1, 2\r\n", keepAlive)
    }

    private fun handleProppatch(
        output: OutputStream,
        mountPrefix: String,
        subPath: String,
        keepAlive: Boolean
    ) {
        if (config.readOnly) {
            sendText(output, 403, "Forbidden", "text/plain; charset=utf-8", "Read-only share", keepAlive = keepAlive)
            return
        }
        val clean = subPath.trim('/')
        val target = if (clean.isEmpty()) config.rootDir else resolveSafeFile(clean)
        if (target == null || (!target.exists() && target.parentFile?.exists() != true)) {
            sendText(output, 404, "Not Found", "text/plain; charset=utf-8", "Not Found", keepAlive = keepAlive)
            return
        }
        val href = encodeHrefPath(if (clean.isEmpty()) "$mountPrefix/" else "$mountPrefix/$clean", target.isDirectory)
        val xml = "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
            "<D:multistatus xmlns:D=\"DAV:\"><D:response>" +
            "<D:href>${xmlEscape(href)}</D:href>" +
            "<D:propstat><D:prop/><D:status>HTTP/1.1 200 OK</D:status></D:propstat>" +
            "</D:response></D:multistatus>"
        sendText(output, 207, "Multi-Status", "application/xml; charset=utf-8", xml, "DAV: 1, 2\r\n", keepAlive)
    }

    private fun handleLock(
        output: OutputStream,
        mountPrefix: String,
        subPath: String,
        keepAlive: Boolean
    ) {
        if (config.readOnly) {
            sendText(output, 403, "Forbidden", "text/plain; charset=utf-8", "Read-only share", keepAlive = keepAlive)
            return
        }
        val clean = subPath.trim('/')
        if (clean.isNotEmpty() && resolveSafeFile(clean) == null) {
            sendText(output, 403, "Forbidden", "text/plain; charset=utf-8", "Invalid lock path", keepAlive = keepAlive)
            return
        }
        val token = "opaquelocktoken:${UUID.randomUUID()}"
        val href = encodeHrefPath(if (clean.isEmpty()) "$mountPrefix/" else "$mountPrefix/$clean", false)
        val xml = "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
            "<D:prop xmlns:D=\"DAV:\"><D:lockdiscovery><D:activelock>" +
            "<D:locktype><D:write/></D:locktype>" +
            "<D:lockscope><D:exclusive/></D:lockscope>" +
            "<D:depth>infinity</D:depth>" +
            "<D:owner><D:href>Blink</D:href></D:owner>" +
            "<D:timeout>Second-3600</D:timeout>" +
            "<D:locktoken><D:href>$token</D:href></D:locktoken>" +
            "<D:lockroot><D:href>${xmlEscape(href)}</D:href></D:lockroot>" +
            "</D:activelock></D:lockdiscovery></D:prop>"
        sendText(
            output, 200, "OK", "application/xml; charset=utf-8", xml,
            extraHeaders = "Lock-Token: <$token>\r\nDAV: 1, 2\r\n",
            keepAlive = keepAlive
        )
    }

    private fun handleBrowserDirOrFile(
        output: OutputStream,
        subPath: String,
        rangeHeader: String?,
        headOnly: Boolean,
        keepAlive: Boolean
    ) {
        val clean = subPath.trim('/')
        val title = xmlEscape(config.deviceName.ifBlank { "Blink Android" })

        if (clean.isNotEmpty()) {
            val file = resolveSafeFile(clean)
            if (file == null || !file.exists()) {
                sendText(output, 404, "Not Found", "text/plain; charset=utf-8", "404 Not Found", keepAlive = keepAlive)
                return
            }
            if (file.isFile) {
                streamFileWithRange(output, file, rangeHeader, headOnly, asAttachment = false, keepAlive = keepAlive)
                return
            }
        }

        val html = StringBuilder(4096)
        html.append("<!doctype html><html><head><meta charset='utf-8'><meta name='viewport' content='width=device-width,initial-scale=1'>")
            .append("<title>").append(title).append(" - Blink 局域网文件共享</title>")
            .append("<style>body{font-family:system-ui,-apple-system,Segoe UI,sans-serif;background:#111318;color:#eef2f7;margin:0;padding:20px}")
            .append(".wrap{max-width:920px;margin:0 auto}h1{font-size:19px;margin:0 0 6px}.sub{color:#8c96a8;font-size:12px;margin:0 0 16px}")
            .append(".card{background:#1b1f27;border-radius:12px;padding:8px 16px;border:1px solid #2b3140}")
            .append("a{color:#7cc4ff;text-decoration:none;word-break:break-all}a:hover{text-decoration:underline}")
            .append(".row{display:flex;justify-content:space-between;align-items:center;gap:12px;padding:10px 4px;border-bottom:1px solid #252b38}")
            .append(".row:last-child{border-bottom:none}.meta{color:#8c96a8;font-size:12px;white-space:nowrap}</style></head><body><div class='wrap'>")
            .append("<h1>").append(title).append(" · Blink 局域网文件共享</h1>")
            .append("<p class='sub'>WebDAV 挂载地址：/dav/ · 当前模式：").append(if (config.readOnly) "只读共享" else "读写共享").append("</p>")
            .append("<div class='card'>")

        if (clean.isEmpty()) {
            val href = encodeHrefPath("/browse/${config.shareAlias}", true)
            html.append("<div class='row'><a href='").append(xmlEscape(href)).append("'>📁 ")
                .append(xmlEscape(config.shareAlias)).append("</a><span class='meta'>")
                .append(if (config.readOnly) "只读共享" else "读写共享").append("</span></div>")
        } else {
            val dir = resolveSafeFile(clean)!!
            val parentHref = if (clean.contains('/')) {
                encodeHrefPath("/browse/${clean.substringBeforeLast('/')}", true)
            } else {
                "/browse/"
            }
            html.append("<div class='row'><a href='").append(xmlEscape(parentHref)).append("'>⬅ 返回上一级</a><span class='meta'>目录</span></div>")
            val items = dir.listFiles()?.filter { it.name != "." && it.name != ".." && !it.name.endsWith(".blinktmp") }
                ?.sortedWith(compareByDescending<File> { it.isDirectory }.thenBy { it.name.lowercase(Locale.ROOT) })
                .orEmpty()
            if (items.isEmpty()) {
                html.append("<div class='row'><span class='meta'>此文件夹为空（若手机未授予“所有文件访问权限”，请在手机 Blink 内授权）</span></div>")
            } else {
                for (item in items) {
                    val itemHref = encodeHrefPath("/browse/$clean/${item.name}", item.isDirectory)
                    html.append("<div class='row'><a href='").append(xmlEscape(itemHref)).append("'>")
                        .append(if (item.isDirectory) "📁 " else "📄 ")
                        .append(xmlEscape(item.name)).append("</a><span class='meta'>")
                        .append(if (item.isDirectory) "文件夹" else formatHumanSize(item.length()))
                        .append("</span></div>")
                }
            }
        }
        html.append("</div></div></body></html>")
        if (headOnly) {
            val bytes = html.toString().toByteArray(Charsets.UTF_8)
            sendHeadersOnly(output, 200, "OK", "text/html; charset=utf-8", bytes.size.toLong(), keepAlive = keepAlive)
        } else {
            sendText(output, 200, "OK", "text/html; charset=utf-8", html.toString(), keepAlive = keepAlive)
        }
    }

    private fun handleGetOrHead(
        output: OutputStream,
        subPath: String,
        rangeHeader: String?,
        headOnly: Boolean,
        keepAlive: Boolean,
        blinkThumbPx: Int? = null
    ) {
        val clean = subPath.trim('/')
        if (blinkThumbPx != null) {
            val file = if (clean.isEmpty()) null else resolveSafeFile(clean)
            if (file == null || !file.exists() || !file.isFile) {
                sendText(
                    output, 404, "Not Found", "text/plain; charset=utf-8", "Thumbnail target not found",
                    extraHeaders = "X-Blink-Thumb: 0\r\n",
                    keepAlive = keepAlive
                )
                return
            }
            val thumb = BlinkServerThumbnailProducer.produce(file, blinkThumbPx, config.thumbGenerator)
            if (thumb == null || thumb.bytes.isEmpty()) {
                sendText(
                    output, 404, "Not Found", "text/plain; charset=utf-8", "No thumbnail available",
                    extraHeaders = "X-Blink-Thumb: 0\r\n",
                    keepAlive = keepAlive
                )
                return
            }
            val extra = "X-Blink-Thumb: 1\r\nCache-Control: public, max-age=86400\r\n"
            sendHeadersOnly(output, 200, "OK", thumb.mimeType, thumb.bytes.size.toLong(), extraHeaders = extra, keepAlive = keepAlive)
            if (!headOnly) {
                output.write(thumb.bytes)
                output.flush()
            }
            return
        }
        if (clean.isEmpty()) {
            handleBrowserDirOrFile(output, "/", rangeHeader, headOnly, keepAlive)
            return
        }
        val file = resolveSafeFile(clean)
        if (file == null || !file.exists()) {
            sendText(output, 404, "Not Found", "text/plain; charset=utf-8", "Not Found", keepAlive = keepAlive)
            return
        }
        if (file.isDirectory) {
            handleBrowserDirOrFile(output, clean, rangeHeader, headOnly, keepAlive)
            return
        }
        streamFileWithRange(output, file, rangeHeader, headOnly, asAttachment = false, keepAlive = keepAlive)
    }

    private fun streamFileWithRange(
        output: OutputStream,
        file: File,
        rangeHeader: String?,
        headOnly: Boolean,
        asAttachment: Boolean,
        keepAlive: Boolean
    ) {
        val total = file.length().coerceAtLeast(0L)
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
                    startStr.toLongOrNull() ?: -1L
                }
                if (s >= total || s < 0L) {
                    val connVal = if (keepAlive) "keep-alive" else "close"
                    val hdr416 = "HTTP/1.1 416 Range Not Satisfiable\r\n" +
                        "Content-Range: bytes */$total\r\n" +
                        "Content-Length: 0\r\n" +
                        "Connection: $connVal\r\n\r\n"
                    output.write(hdr416.toByteArray(Charsets.ISO_8859_1))
                    output.flush()
                    return
                }
                val e = if (endStr.isEmpty()) total - 1 else (endStr.toLongOrNull() ?: (total - 1)).coerceAtMost(total - 1)
                if (e < s) {
                    val connVal = if (keepAlive) "keep-alive" else "close"
                    val hdr416 = "HTTP/1.1 416 Range Not Satisfiable\r\n" +
                        "Content-Range: bytes */$total\r\n" +
                        "Content-Length: 0\r\n" +
                        "Connection: $connVal\r\n\r\n"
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
        val mime = guessMimeType(file.name)
        val etag = "\"${total}-${file.lastModified()}\""
        val hdr = buildString {
            append("HTTP/1.1 ").append(if (partial) "206 Partial Content" else "200 OK").append("\r\n")
            append("Content-Type: ").append(mime).append("\r\n")
            append("Accept-Ranges: bytes\r\n")
            append("ETag: ").append(etag).append("\r\n")
            append("Last-Modified: ").append(formatHttpDate(file.lastModified())).append("\r\n")
            append("Content-Length: ").append(sendLen).append("\r\n")
            if (partial) append("Content-Range: bytes $start-$end/$total\r\n")
            if (asAttachment) {
                val enc = URLEncoder.encode(file.name, "UTF-8").replace("+", "%20")
                append("Content-Disposition: attachment; filename*=UTF-8''$enc\r\n")
            }
            append("Connection: ").append(if (keepAlive) "keep-alive" else "close").append("\r\n\r\n")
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

    private fun handleMkcol(output: OutputStream, subPath: String, keepAlive: Boolean) {
        if (config.readOnly) {
            sendText(output, 403, "Forbidden", "text/plain; charset=utf-8", "Read-only share", keepAlive = keepAlive)
            return
        }
        val clean = subPath.trim('/')
        if (clean.isEmpty()) {
            sendText(output, 405, "Method Not Allowed", "text/plain; charset=utf-8", "Virtual root", keepAlive = keepAlive)
            return
        }
        val file = resolveSafeFile(clean)
        if (file == null) {
            sendText(output, 403, "Forbidden", "text/plain; charset=utf-8", "Please create folders inside /${config.shareAlias}/", keepAlive = keepAlive)
            return
        }
        if (file.exists()) {
            sendText(output, 405, "Method Not Allowed", "text/plain; charset=utf-8", "Already exists", keepAlive = keepAlive)
            return
        }
        val ok = file.mkdirs()
        if (ok) {
            config.onPathsMutated(listOf(file.absolutePath))
            sendEmpty(output, 201, "Created", keepAlive = keepAlive)
        } else {
            sendText(output, 409, "Conflict", "text/plain; charset=utf-8", "Cannot create directory", keepAlive = keepAlive)
        }
    }

    private fun handleDelete(output: OutputStream, subPath: String, keepAlive: Boolean) {
        if (config.readOnly) {
            sendText(output, 403, "Forbidden", "text/plain; charset=utf-8", "Read-only share", keepAlive = keepAlive)
            return
        }
        val clean = subPath.trim('/')
        val file = resolveSafeFile(clean)
        if (file == null || file.canonicalPath == config.rootDir.canonicalPath) {
            sendText(output, 403, "Forbidden", "text/plain; charset=utf-8", "Cannot delete share root", keepAlive = keepAlive)
            return
        }
        if (!file.exists()) {
            sendText(output, 404, "Not Found", "text/plain; charset=utf-8", "Not Found", keepAlive = keepAlive)
            return
        }
        val targetAbs = file.absolutePath
        val ok = if (file.isDirectory) file.deleteRecursively() else file.delete()
        if (ok) {
            config.onPathsMutated(listOf(targetAbs))
            sendEmpty(output, 204, "No Content", keepAlive = keepAlive)
        } else {
            sendText(output, 500, "Internal Server Error", "text/plain; charset=utf-8", "Delete failed", keepAlive = keepAlive)
        }
    }

    private fun handleMoveOrCopy(
        output: OutputStream,
        subPath: String,
        headers: Map<String, String>,
        isMove: Boolean,
        keepAlive: Boolean
    ) {
        if (config.readOnly) {
            sendText(output, 403, "Forbidden", "text/plain; charset=utf-8", "Read-only share", keepAlive = keepAlive)
            return
        }
        val src = resolveSafeFile(subPath.trim('/'))
        if (src == null || !src.exists()) {
            sendText(output, 404, "Not Found", "text/plain; charset=utf-8", "Not Found", keepAlive = keepAlive)
            return
        }
        if (isMove && src.canonicalPath == config.rootDir.canonicalPath) {
            sendText(output, 403, "Forbidden", "text/plain; charset=utf-8", "Cannot move share root", keepAlive = keepAlive)
            return
        }
        val destRaw = headers["destination"]?.trim().orEmpty()
        if (destRaw.isEmpty()) {
            sendText(output, 400, "Bad Request", "text/plain; charset=utf-8", "Missing Destination", keepAlive = keepAlive)
            return
        }
        val rawDestPath = extractRawPath(destRaw)
        val decodedDestPath = decodePercentUtf8(rawDestPath)
        val destSubPath = stripDavPrefix(decodedDestPath)
        val dst = resolveSafeFile(destSubPath.trim('/'))
        if (dst == null) {
            sendText(output, 403, "Forbidden", "text/plain; charset=utf-8", "Invalid Destination", keepAlive = keepAlive)
            return
        }

        val srcCanon = src.canonicalPath
        val dstCanon = dst.canonicalPath
        if (srcCanon == dstCanon || dstCanon.startsWith(srcCanon + File.separator)) {
            sendText(output, 403, "Forbidden", "text/plain; charset=utf-8", "Invalid Destination", keepAlive = keepAlive)
            return
        }

        val overwrite = !headers["overwrite"].equals("F", ignoreCase = true)
        val existed = dst.exists()
        if (existed && !overwrite) {
            sendText(output, 412, "Precondition Failed", "text/plain; charset=utf-8", "Destination exists", keepAlive = keepAlive)
            return
        }

        dst.parentFile?.mkdirs()
        if (existed) {
            val deleted = if (dst.isDirectory) dst.deleteRecursively() else dst.delete()
            if (!deleted) {
                sendText(output, 500, "Internal Server Error", "text/plain; charset=utf-8", "Failed to replace destination", keepAlive = keepAlive)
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
            sendText(output, 500, "Internal Server Error", "text/plain; charset=utf-8", "Operation failed", keepAlive = keepAlive)
            return
        }
        config.onPathsMutated(if (isMove) listOf(src.absolutePath, dst.absolutePath) else listOf(dst.absolutePath))
        if (existed) {
            sendEmpty(output, 204, "No Content", keepAlive = keepAlive)
        } else {
            sendEmpty(output, 201, "Created", keepAlive = keepAlive)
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

    private fun handlePut(
        input: InputStream,
        output: OutputStream,
        subPath: String,
        headers: Map<String, String>,
        contentLen: Long,
        isChunked: Boolean,
        keepAlive: Boolean
    ): Boolean {
        if (config.readOnly) {
            val drained = drainRequestBodySafely(input, contentLen, isChunked, maxDrainBytes = 1024L * 1024L)
            sendText(output, 403, "Forbidden", "text/plain; charset=utf-8", "Read-only share", keepAlive = keepAlive && drained)
            return keepAlive && drained
        }
        val file = resolveSafeFile(subPath.trim('/'))
        if (file == null) {
            val drained = drainRequestBodySafely(input, contentLen, isChunked, maxDrainBytes = 1024L * 1024L)
            sendText(output, 403, "Forbidden", "text/plain; charset=utf-8", "Please upload inside /${config.shareAlias}/", keepAlive = keepAlive && drained)
            return keepAlive && drained
        }
        if (file.exists() && file.isDirectory) {
            val drained = drainRequestBodySafely(input, contentLen, isChunked, maxDrainBytes = 1024L * 1024L)
            sendText(output, 405, "Method Not Allowed", "text/plain; charset=utf-8", "Target is a directory", keepAlive = keepAlive && drained)
            return keepAlive && drained
        }

        val existed = file.exists()
        val ifNoneMatch = headers["if-none-match"]?.trim().orEmpty()
        if (existed && ifNoneMatch == "*") {
            val drained = drainRequestBodySafely(input, contentLen, isChunked, maxDrainBytes = 1024L * 1024L)
            sendText(output, 412, "Precondition Failed", "text/plain; charset=utf-8", "Target already exists", keepAlive = keepAlive && drained)
            return keepAlive && drained
        }

        if (headers["expect"]?.contains("100-continue", ignoreCase = true) == true) {
            output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
            output.flush()
        }

        val parent = file.parentFile
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            val drained = drainRequestBodySafely(input, contentLen, isChunked, maxDrainBytes = 1024L * 1024L)
            sendText(output, 409, "Conflict", "text/plain; charset=utf-8", "Cannot create parent directory", keepAlive = keepAlive && drained)
            return keepAlive && drained
        }

        val tmpFile = File(parent ?: config.rootDir, ".${file.name}.${UUID.randomUUID().toString().take(8)}.blinktmp")
        return try {
            FileOutputStream(tmpFile).use { fos ->
                if (isChunked) {
                    readChunkedBody(input, fos)
                } else {
                    val buf = ByteArray(64 * 1024)
                    var remaining = contentLen
                    while (remaining > 0L) {
                        val read = input.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                        if (read <= 0) throw java.io.EOFException("Unexpected EOF during PUT")
                        fos.write(buf, 0, read)
                        remaining -= read
                    }
                }
                fos.flush()
            }
            if (file.exists() && !file.delete()) {
                // Fall back to overwrite copy if FUSE refuses delete-before-rename
                tmpFile.copyTo(file, overwrite = true)
                tmpFile.delete()
            } else if (!tmpFile.renameTo(file)) {
                tmpFile.copyTo(file, overwrite = true)
                tmpFile.delete()
            }
            config.onPathsMutated(listOf(file.absolutePath))
            if (existed) {
                sendEmpty(output, 204, "No Content", keepAlive = keepAlive)
            } else {
                sendEmpty(output, 201, "Created", keepAlive = keepAlive)
            }
            keepAlive
        } catch (e: Throwable) {
            runCatching { tmpFile.delete() }
            runCatching {
                sendText(
                    output, 500, "Internal Server Error", "text/plain; charset=utf-8",
                    "Upload failed: ${e.message}",
                    keepAlive = false
                )
            }
            false
        }
    }

    private fun readChunkedBody(input: InputStream, out: OutputStream) {
        val buf = ByteArray(64 * 1024)
        while (true) {
            val sizeLine = readAsciiLine(input) ?: break
            val hexSize = sizeLine.substringBefore(';').trim()
            val chunkSize = hexSize.toLongOrNull(16) ?: break
            if (chunkSize <= 0L) {
                while (true) {
                    val trailer = readAsciiLine(input)
                    if (trailer == null || trailer.isEmpty()) break
                }
                break
            }
            var remaining = chunkSize
            while (remaining > 0L) {
                val read = input.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                if (read <= 0) throw java.io.EOFException("Unexpected EOF in chunked body")
                out.write(buf, 0, read)
                remaining -= read
            }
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
        val expected = Base64.getEncoder().encodeToString(
            "${config.username}:${config.password}".toByteArray(Charsets.UTF_8)
        )
        return authHeader.substring(6).trim() == expected
    }

    private fun formatHttpDate(epochMs: Long): String {
        val sdf = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("GMT")
        return sdf.format(Date(if (epochMs > 0L) epochMs else System.currentTimeMillis()))
    }

    private fun formatIso8601Date(epochMs: Long): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("UTC")
        return sdf.format(Date(if (epochMs > 0L) epochMs else System.currentTimeMillis()))
    }

    private fun encodeHrefPath(hrefPath: String, isDir: Boolean): String {
        val normalized = if (hrefPath.startsWith("/")) hrefPath else "/$hrefPath"
        if (normalized == "/") return "/"
        val encoded = normalized.split('/').joinToString("/") { seg ->
            if (seg.isEmpty()) "" else URLEncoder.encode(seg, "UTF-8").replace("+", "%20")
        }
        return if (isDir && !encoded.endsWith("/")) "$encoded/" else encoded
    }

    private fun davEntry(
        hrefPath: String,
        displayName: String,
        isDir: Boolean,
        size: Long,
        lastModifiedMs: Long = 0L
    ): String {
        val finalHref = encodeHrefPath(hrefPath, isDir)
        val safeTs = if (lastModifiedMs > 0L) lastModifiedMs else System.currentTimeMillis()
        val etag = "\"$size-$safeTs\""
        return buildString {
            append("<D:response><D:href>").append(xmlEscape(finalHref)).append("</D:href>")
            append("<D:propstat><D:prop><D:displayname>").append(xmlEscape(displayName)).append("</D:displayname>")
            if (isDir) {
                append("<D:resourcetype><D:collection/></D:resourcetype>")
            } else {
                append("<D:resourcetype/>")
                append("<D:getcontentlength>").append(size).append("</D:getcontentlength>")
                append("<D:getcontenttype>").append(guessMimeType(displayName)).append("</D:getcontenttype>")
            }
            append("<D:getlastmodified>").append(formatHttpDate(safeTs)).append("</D:getlastmodified>")
            append("<D:creationdate>").append(formatIso8601Date(safeTs)).append("</D:creationdate>")
            append("<D:getetag>").append(xmlEscape(etag)).append("</D:getetag>")
            append("</D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>")
        }
    }

    private fun guessMimeType(name: String): String {
        return when (name.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "bmp" -> "image/bmp"
            "svg" -> "image/svg+xml"
            "mp4", "m4v" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "mov" -> "video/quicktime"
            "avi" -> "video/x-msvideo"
            "ts", "m2ts" -> "video/mp2t"
            "mp3" -> "audio/mpeg"
            "flac" -> "audio/flac"
            "wav" -> "audio/wav"
            "m4a", "aac" -> "audio/mp4"
            "ogg", "opus" -> "audio/ogg"
            "pdf" -> "application/pdf"
            "txt", "log", "md", "ini", "conf", "cfg", "csv", "yaml", "yml", "kt", "java", "py", "cpp", "c", "h", "js", "ts" -> "text/plain; charset=utf-8"
            "json" -> "application/json; charset=utf-8"
            "xml" -> "application/xml; charset=utf-8"
            "html", "htm" -> "text/html; charset=utf-8"
            "zip" -> "application/zip"
            "apk" -> "application/vnd.android.package-archive"
            else -> "application/octet-stream"
        }
    }

    private fun formatHumanSize(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024.0) return String.format(Locale.US, "%.1f MB", mb)
        return String.format(Locale.US, "%.2f GB", mb / 1024.0)
    }

    private fun xmlEscape(s: String): String =
        s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private fun sendEmpty(
        output: OutputStream,
        code: Int,
        status: String,
        extraHeaders: String = "",
        keepAlive: Boolean = true
    ) {
        val hdr = "HTTP/1.1 $code $status\r\n" +
            "Content-Length: 0\r\n" +
            "Connection: ${if (keepAlive) "keep-alive" else "close"}\r\n" +
            extraHeaders + "\r\n"
        output.write(hdr.toByteArray(Charsets.ISO_8859_1))
        output.flush()
    }

    private fun sendHeadersOnly(
        output: OutputStream,
        code: Int,
        status: String,
        contentType: String,
        contentLength: Long,
        extraHeaders: String = "",
        keepAlive: Boolean = true
    ) {
        val hdr = "HTTP/1.1 $code $status\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: $contentLength\r\n" +
            "Connection: ${if (keepAlive) "keep-alive" else "close"}\r\n" +
            extraHeaders + "\r\n"
        output.write(hdr.toByteArray(Charsets.ISO_8859_1))
        output.flush()
    }

    private fun sendText(
        output: OutputStream,
        code: Int,
        status: String,
        contentType: String,
        body: String,
        extraHeaders: String = "",
        keepAlive: Boolean = true
    ) {
        val bodyBytes = body.toByteArray(Charsets.UTF_8)
        val hdr = "HTTP/1.1 $code $status\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${bodyBytes.size}\r\n" +
            "Connection: ${if (keepAlive) "keep-alive" else "close"}\r\n" +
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
