package com.creeperof.blink.protocol

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URLEncoder
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

sealed class BlinkRemoteException(message: String, cause: Throwable? = null) : IOException(message, cause) {
    class AuthRequired : BlinkRemoteException("需要输入远端存储的账号与密码（或有效私钥）")
    class ReadOnlyShare : BlinkRemoteException("该共享目录为只读模式，无法写入或删除")
    class NotFound : BlinkRemoteException("远端文件或目录不存在")
    class ServerError(val code: Int, detail: String) : BlinkRemoteException("服务器返回错误 ($code)：$detail")
}

data class PeerCredentials(
    val username: String = "blink",
    val password: String = "",
    val privateKeyPem: String = "",
    val privateKeyPassphrase: String = ""
) {
    val hasPrivateKey: Boolean get() = privateKeyPem.isNotBlank()
}

enum class BlinkServerThumbCapability {
    UNKNOWN,
    SUPPORTED,
    UNSUPPORTED
}

class BlinkWebDavClient(
    private val httpClient: OkHttpClient = sharedLanHttpClient
) {
    private val selfSignedHttpClient: OkHttpClient by lazy {
        if (httpClient === sharedLanHttpClient) sharedSelfSignedHttpClient else buildSelfSignedClient(httpClient)
    }

    fun clientFor(peer: LanPeer): OkHttpClient {
        return if (peer.useHttps && peer.allowSelfSigned) selfSignedHttpClient else httpClient
    }

    fun buildDavUrl(peer: LanPeer, remotePath: String, isDirectory: Boolean = false): String {
        val normalized = WebDavXmlParser.normalizeDavPath(remotePath)
        val encodedSegments = normalized
            .split('/')
            .filter { it.isNotEmpty() }
            .joinToString("/") { segment ->
                URLEncoder.encode(segment, "UTF-8").replace("+", "%20")
            }
        val base = peer.baseUrl.trimEnd('/')
        val davPrefix = if (peer.basePath.isNotBlank()) "" else "/dav"
        return if (encodedSegments.isEmpty()) {
            "$base$davPrefix/"
        } else {
            "$base$davPrefix/$encodedSegments" + if (isDirectory) "/" else ""
        }
    }

    fun buildAuthHeader(credentials: PeerCredentials?): String? {
        if (credentials == null) return null
        if (credentials.username.isBlank() && credentials.password.isBlank()) return null
        return Credentials.basic(credentials.username, credentials.password, Charsets.UTF_8)
    }

    suspend fun listDirectory(
        peer: LanPeer,
        remotePath: String,
        credentials: PeerCredentials? = null
    ): List<WebDavEntry> = withContext(Dispatchers.IO) {
        val url = buildDavUrl(peer, remotePath, isDirectory = true)
        val authHeader = buildAuthHeader(credentials)
        val useEmptyBody = legacyAllPropHosts.containsKey(peer.baseUrl)

        fun buildPropfindRequest(emptyBody: Boolean): Request {
            val body = if (emptyBody) null else MINIMAL_PROPFIND_XML.toRequestBody(XML_MEDIA_TYPE)
            return Request.Builder()
                .url(url)
                .method("PROPFIND", body)
                .header("Depth", "1")
                .apply {
                    if (!emptyBody) header("Content-Type", "application/xml; charset=utf-8")
                    authHeader?.let { header("Authorization", it) }
                }
                .build()
        }

        val client = clientFor(peer)
        client.newCall(buildPropfindRequest(emptyBody = useEmptyBody)).execute().use { resp ->
            if (!useEmptyBody && (resp.code == 400 || resp.code == 415)) {
                legacyAllPropHosts[peer.baseUrl] = true
                client.newCall(buildPropfindRequest(emptyBody = true)).execute().use { fallbackResp ->
                    checkResponseCode(fallbackResp.code, fallbackResp.message)
                    val stream = fallbackResp.body?.byteStream() ?: return@withContext emptyList()
                    return@withContext stream.use { WebDavXmlParser.parsePropfindStream(it, remotePath) }
                }
            }
            checkResponseCode(resp.code, resp.message)
            val stream = resp.body?.byteStream() ?: return@withContext emptyList()
            stream.use { WebDavXmlParser.parsePropfindStream(it, remotePath) }
        }
    }

    suspend fun fetchServerThumbnailBytes(
        peer: LanPeer,
        remotePath: String,
        targetPx: Int,
        credentials: PeerCredentials? = null
    ): ByteArray? = withContext(Dispatchers.IO) {
        val peerKey = peer.baseUrl
        if (serverThumbCapabilities[peerKey] == BlinkServerThumbCapability.UNSUPPORTED) {
            return@withContext null
        }
        val clampedPx = targetPx.coerceIn(96, 512)
        val url = "${buildDavUrl(peer, remotePath)}?blink_thumb=$clampedPx"
        val reqBuilder = Request.Builder()
            .url(url)
            .get()
            .header("X-Blink-Client-Thumb", "1")
        buildAuthHeader(credentials)?.let { reqBuilder.header("Authorization", it) }

        runCatching {
            clientFor(peer).newCall(reqBuilder.build()).execute().use { resp ->
                val isBlinkThumb = resp.header("X-Blink-Thumb") == "1"
                if (resp.code in 200..299 && isBlinkThumb) {
                    serverThumbCapabilities[peerKey] = BlinkServerThumbCapability.SUPPORTED
                    val body = resp.body ?: return@use null
                    val len = body.contentLength()
                    if (len > MAX_SERVER_THUMB_BYTES) return@use null
                    val bytes = body.bytes()
                    if (bytes.isNotEmpty() && bytes.size <= MAX_SERVER_THUMB_BYTES) bytes else null
                } else {
                    if (resp.code in 200..299 || resp.code == 501 || resp.code == 400) {
                        serverThumbCapabilities[peerKey] = BlinkServerThumbCapability.UNSUPPORTED
                    } else if (resp.header("X-Blink-Thumb") == "0") {
                        serverThumbCapabilities[peerKey] = BlinkServerThumbCapability.SUPPORTED
                    }
                    null
                }
            }
        }.getOrNull()
    }

    suspend fun createDirectory(
        peer: LanPeer,
        parentRemotePath: String,
        folderName: String,
        credentials: PeerCredentials? = null
    ) = withContext(Dispatchers.IO) {
        val cleanName = folderName.trim().replace('/', '_').replace('\\', '_')
        require(cleanName.isNotEmpty()) { "文件夹名称不能为空" }
        val targetPath = joinRemotePath(parentRemotePath, cleanName)
        val reqBuilder = Request.Builder()
            .url(buildDavUrl(peer, targetPath, isDirectory = true))
            .method("MKCOL", null)
        buildAuthHeader(credentials)?.let { reqBuilder.header("Authorization", it) }

        clientFor(peer).newCall(reqBuilder.build()).execute().use { resp ->
            checkResponseCode(resp.code, resp.message)
        }
    }

    suspend fun deleteEntry(
        peer: LanPeer,
        remotePath: String,
        credentials: PeerCredentials? = null
    ) = withContext(Dispatchers.IO) {
        val reqBuilder = Request.Builder()
            .url(buildDavUrl(peer, remotePath))
            .delete()
        buildAuthHeader(credentials)?.let { reqBuilder.header("Authorization", it) }

        clientFor(peer).newCall(reqBuilder.build()).execute().use { resp ->
            checkResponseCode(resp.code, resp.message)
        }
    }

    suspend fun renameEntry(
        peer: LanPeer,
        remotePath: String,
        newName: String,
        isDirectory: Boolean,
        credentials: PeerCredentials? = null
    ): String = withContext(Dispatchers.IO) {
        val clean = newName.trim().replace('/', '_').replace('\\', '_')
        require(clean.isNotEmpty() && clean != "." && clean != "..") { "名称不合法" }
        val normalized = WebDavXmlParser.normalizeDavPath(remotePath)
        val parent = normalized.substringBeforeLast('/', "").ifEmpty { "/" }
        val newRemotePath = joinRemotePath(parent, clean)
        val srcUrl = buildDavUrl(peer, normalized, isDirectory = isDirectory)
        val dstUrl = buildDavUrl(peer, newRemotePath, isDirectory = isDirectory)
        val reqBuilder = Request.Builder()
            .url(srcUrl)
            .method("MOVE", null)
            .header("Destination", dstUrl)
            .header("Overwrite", "F")
        buildAuthHeader(credentials)?.let { reqBuilder.header("Authorization", it) }

        clientFor(peer).newCall(reqBuilder.build()).execute().use { resp ->
            checkResponseCode(resp.code, resp.message)
        }
        newRemotePath
    }

    suspend fun moveEntry(
        peer: LanPeer,
        srcRemotePath: String,
        destDirPath: String,
        destName: String,
        isDirectory: Boolean,
        overwrite: Boolean = false,
        credentials: PeerCredentials? = null
    ): String = withContext(Dispatchers.IO) {
        val clean = destName.trim().replace('/', '_').replace('\\', '_')
        require(clean.isNotEmpty() && clean != "." && clean != "..") { "名称不合法" }
        val normalizedSrc = WebDavXmlParser.normalizeDavPath(srcRemotePath)
        val newRemotePath = joinRemotePath(destDirPath, clean)
        val srcUrl = buildDavUrl(peer, normalizedSrc, isDirectory = isDirectory)
        val dstUrl = buildDavUrl(peer, newRemotePath, isDirectory = isDirectory)
        val reqBuilder = Request.Builder()
            .url(srcUrl)
            .method("MOVE", null)
            .header("Destination", dstUrl)
            .header("Overwrite", if (overwrite) "T" else "F")
        buildAuthHeader(credentials)?.let { reqBuilder.header("Authorization", it) }

        clientFor(peer).newCall(reqBuilder.build()).execute().use { resp ->
            checkResponseCode(resp.code, resp.message)
        }
        newRemotePath
    }

    suspend fun copyEntry(
        peer: LanPeer,
        srcRemotePath: String,
        destDirPath: String,
        destName: String,
        isDirectory: Boolean,
        overwrite: Boolean = false,
        credentials: PeerCredentials? = null
    ): String = withContext(Dispatchers.IO) {
        val clean = destName.trim().replace('/', '_').replace('\\', '_')
        require(clean.isNotEmpty() && clean != "." && clean != "..") { "名称不合法" }
        val normalizedSrc = WebDavXmlParser.normalizeDavPath(srcRemotePath)
        val newRemotePath = joinRemotePath(destDirPath, clean)
        val srcUrl = buildDavUrl(peer, normalizedSrc, isDirectory = isDirectory)
        val dstUrl = buildDavUrl(peer, newRemotePath, isDirectory = isDirectory)
        val reqBuilder = Request.Builder()
            .url(srcUrl)
            .method("COPY", null)
            .header("Destination", dstUrl)
            .header("Overwrite", if (overwrite) "T" else "F")
            .header("Depth", "infinity")
        buildAuthHeader(credentials)?.let { reqBuilder.header("Authorization", it) }

        clientFor(peer).newCall(reqBuilder.build()).execute().use { resp ->
            checkResponseCode(resp.code, resp.message)
        }
        newRemotePath
    }

    /**
     * HTTP Range-resumable WebDAV file download:
     * - Automatically resumes from `.blinktmp` via `Range: bytes=<offset>-` when a prior partial
     *   transfer exists and the server responds `206 Partial Content` with matching offset.
     * - Falls back cleanly to full stream overwrite if the server returns `200 OK` or `416`.
     * - Preserves non-empty `.blinktmp` on network interruption so retrying continues seamlessly!
     */
    suspend fun downloadFile(
        peer: LanPeer,
        remotePath: String,
        destFile: File,
        credentials: PeerCredentials? = null,
        onProgress: (bytesCopied: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ) = withContext(Dispatchers.IO) {
        destFile.parentFile?.mkdirs()
        val resumeFiles = DownloadResumeTracker.filesFor(destFile)
        val url = buildDavUrl(peer, remotePath)
        val auth = buildAuthHeader(credentials)
        val client = clientFor(peer)

        val candidateExisting = if (resumeFiles.tempFile.isFile) resumeFiles.tempFile.length() else 0L
        var attemptedRange = candidateExisting > 0L

        fun buildGetRequest(rangeStart: Long): Request {
            val rb = Request.Builder()
                .url(url)
                .get()
                .header("Accept-Encoding", "identity")
            auth?.let { rb.header("Authorization", it) }
            if (rangeStart > 0L) {
                rb.header("Range", "bytes=$rangeStart-")
            }
            return rb.build()
        }

        var knownTotal = -1L
        try {
            var resp = client.newCall(buildGetRequest(if (attemptedRange) candidateExisting else 0L)).execute()
            if (attemptedRange && resp.code == 416) {
                resp.close()
                DownloadResumeTracker.discard(resumeFiles)
                attemptedRange = false
                resp = client.newCall(buildGetRequest(0L)).execute()
            }

            resp.use { r ->
                checkResponseCode(r.code, r.message)
                val body = r.body ?: throw IOException("响应内容为空")
                val contentRange = r.header("Content-Range")
                val isValidResume206 = attemptedRange &&
                    r.code == 206 &&
                    (contentRange == null || contentRange.startsWith("bytes $candidateExisting-", ignoreCase = true))

                val baseOffset = if (isValidResume206) candidateExisting else 0L
                val bodyLen = body.contentLength()
                val totalFromRange = RemoteStreamProxyServer.parseTotalFromContentRange(contentRange)
                knownTotal = when {
                    totalFromRange > 0L -> totalFromRange
                    bodyLen > 0L && baseOffset > 0L -> baseOffset + bodyLen
                    bodyLen > 0L -> bodyLen
                    else -> -1L
                }

                if (baseOffset == 0L && resumeFiles.tempFile.exists()) {
                    DownloadResumeTracker.discard(resumeFiles)
                }
                if (knownTotal > 0L) {
                    DownloadResumeTracker.writeMeta(resumeFiles.metaFile, knownTotal, 0L)
                }

                body.byteStream().use { input ->
                    BufferedOutputStream(FileOutputStream(resumeFiles.tempFile, baseOffset > 0L), IO_BUFFER_BYTES).use { output ->
                        val buffer = ByteArray(IO_BUFFER_BYTES)
                        var copied = baseOffset
                        if (copied > 0L) onProgress(copied, knownTotal)
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            copied += read
                            onProgress(copied, knownTotal)
                        }
                        output.flush()
                    }
                }
                DownloadResumeTracker.commitCompleted(resumeFiles, destFile)
            }
        } catch (e: Throwable) {
            DownloadResumeTracker.handleFailureCleanup(resumeFiles, knownTotal)
            throw e
        }
    }

    suspend fun uploadFile(
        peer: LanPeer,
        remoteDirPath: String,
        localFile: File,
        credentials: PeerCredentials? = null,
        onProgress: (bytesSent: Long, totalBytes: Long) -> Unit = { _, _ -> },
        remoteFileName: String = localFile.name
    ) = withContext(Dispatchers.IO) {
        require(localFile.exists() && localFile.isFile) { "本地文件不存在" }
        val cleanRemoteName = remoteFileName.trim().ifEmpty { localFile.name }
        val targetPath = joinRemotePath(remoteDirPath, cleanRemoteName)
        val totalBytes = localFile.length()

        val body = object : RequestBody() {
            override fun contentType(): MediaType = OCTET_STREAM_MEDIA_TYPE
            override fun contentLength(): Long = totalBytes
            override fun writeTo(sink: BufferedSink) {
                val buffer = ByteArray(IO_BUFFER_BYTES)
                var sent = 0L
                FileInputStream(localFile).use { fis ->
                    while (true) {
                        val read = fis.read(buffer)
                        if (read <= 0) break
                        sink.write(buffer, 0, read)
                        sent += read
                        onProgress(sent, totalBytes)
                    }
                }
            }
        }

        val reqBuilder = Request.Builder()
            .url(buildDavUrl(peer, targetPath))
            .put(body)
        buildAuthHeader(credentials)?.let { reqBuilder.header("Authorization", it) }

        clientFor(peer).newCall(reqBuilder.build()).execute().use { resp ->
            checkResponseCode(resp.code, resp.message)
        }
    }

    suspend fun readHeadBytes(
        peer: LanPeer,
        remotePath: String,
        maxBytes: Int,
        credentials: PeerCredentials? = null
    ): ByteArray? = readRangeBytes(peer, remotePath, 0L, maxBytes, credentials)

    suspend fun readRangeBytes(
        peer: LanPeer,
        remotePath: String,
        offset: Long,
        maxBytes: Int,
        credentials: PeerCredentials? = null
    ): ByteArray? = withContext(Dispatchers.IO) {
        readRangeBytesBlocking(peer, remotePath, offset, maxBytes, credentials)
    }

    internal fun readRangeBytesBlocking(
        peer: LanPeer,
        remotePath: String,
        offset: Long,
        maxBytes: Int,
        credentials: PeerCredentials? = null
    ): ByteArray? {
        if (offset < 0L || maxBytes <= 0) return ByteArray(0)
        return runCatching {
            val endInclusive = offset + maxBytes.toLong() - 1L
            val reqBuilder = Request.Builder()
                .url(buildDavUrl(peer, remotePath))
                .get()
                .header("Accept-Encoding", "identity")
                .header("Range", "bytes=$offset-$endInclusive")
            buildAuthHeader(credentials)?.let { reqBuilder.header("Authorization", it) }
            clientFor(peer).newCall(reqBuilder.build()).execute().use { resp ->
                if (resp.code !in 200..299) return@runCatching null
                resp.body?.byteStream()?.use { input ->
                    if (resp.code == 200 && offset > 0L) {
                        if (offset > 16L * 1024L * 1024L || !skipFully(input, offset)) {
                            return@runCatching null
                        }
                    }
                    val buf = ByteArray(maxBytes)
                    var total = 0
                    while (total < maxBytes) {
                        val read = input.read(buf, total, maxBytes - total)
                        if (read <= 0) break
                        total += read
                    }
                    if (total == maxBytes) buf else buf.copyOf(total)
                }
            }
        }.getOrNull()
    }

    /**
     * Pure in-memory bounded WebDAV image reader (`0` `.blinktmp` / `.blinktmp.meta` disk writes).
     */
    suspend fun readBoundedBytes(
        peer: LanPeer,
        remotePath: String,
        expectedSize: Long,
        maxBytes: Int,
        credentials: PeerCredentials? = null,
        onCancelCheck: () -> Unit = {}
    ): ByteArray? = withContext(Dispatchers.IO) {
        if (maxBytes <= 0 || expectedSize > maxBytes.toLong()) return@withContext null
        val reqBuilder = Request.Builder()
            .url(buildDavUrl(peer, remotePath))
            .get()
            .header("Accept-Encoding", "identity")
        buildAuthHeader(credentials)?.let { reqBuilder.header("Authorization", it) }
        clientFor(peer).newCall(reqBuilder.build()).execute().use { resp ->
            if (resp.code !in 200..299) return@withContext null
            val body = resp.body ?: return@withContext null
            val len = body.contentLength()
            if (len > maxBytes.toLong()) return@withContext null
            body.byteStream().use { input ->
                val known = when {
                    expectedSize in 1L..maxBytes.toLong() -> expectedSize.toInt()
                    len in 1L..maxBytes.toLong() -> len.toInt()
                    else -> -1
                }
                if (known > 0) {
                    val buf = ByteArray(known)
                    var total = 0
                    while (total < known) {
                        onCancelCheck()
                        val chunk = minOf(64 * 1024, known - total)
                        val r = input.read(buf, total, chunk)
                        if (r <= 0) break
                        total += r
                    }
                    if (total == known) buf else buf.copyOf(total)
                } else {
                    val out = ByteArrayOutputStream(256 * 1024)
                    val scratch = ByteArray(64 * 1024)
                    var total = 0
                    while (total <= maxBytes) {
                        onCancelCheck()
                        val r = input.read(scratch)
                        if (r <= 0) break
                        total += r
                        if (total > maxBytes) return@use null
                        out.write(scratch, 0, r)
                    }
                    out.toByteArray()
                }
            }
        }
    }

    suspend fun streamToTempRaw(
        peer: LanPeer,
        remotePath: String,
        destFile: File,
        credentials: PeerCredentials? = null,
        onCancelCheck: () -> Unit = {}
    ) = withContext(Dispatchers.IO) {
        destFile.parentFile?.mkdirs()
        val reqBuilder = Request.Builder()
            .url(buildDavUrl(peer, remotePath))
            .get()
            .header("Accept-Encoding", "identity")
        buildAuthHeader(credentials)?.let { reqBuilder.header("Authorization", it) }
        clientFor(peer).newCall(reqBuilder.build()).execute().use { resp ->
            checkResponseCode(resp.code, resp.message)
            val body = resp.body ?: throw IOException("响应内容为空")
            body.byteStream().use { input ->
                BufferedOutputStream(FileOutputStream(destFile), IO_BUFFER_BYTES).use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        onCancelCheck()
                        val r = input.read(buf)
                        if (r <= 0) break
                        out.write(buf, 0, r)
                    }
                    out.flush()
                }
            }
        }
    }

    private fun skipFully(input: InputStream, bytesToSkip: Long): Boolean {
        var rem = bytesToSkip
        val scratch = ByteArray(32 * 1024)
        while (rem > 0L) {
            val s = input.skip(rem)
            if (s > 0L) {
                rem -= s
            } else {
                val r = input.read(scratch, 0, minOf(scratch.size.toLong(), rem).toInt())
                if (r <= 0) return false
                rem -= r
            }
        }
        return true
    }

    private fun checkResponseCode(code: Int, message: String) {
        when (code) {
            in 200..299 -> return
            401 -> throw BlinkRemoteException.AuthRequired()
            403 -> throw BlinkRemoteException.ReadOnlyShare()
            404 -> throw BlinkRemoteException.NotFound()
            else -> throw BlinkRemoteException.ServerError(code, message)
        }
    }

    companion object {
        private const val IO_BUFFER_BYTES = 256 * 1024
        private const val MAX_SERVER_THUMB_BYTES = 2L * 1024L * 1024L
        private val XML_MEDIA_TYPE = "application/xml; charset=utf-8".toMediaType()
        private val OCTET_STREAM_MEDIA_TYPE = "application/octet-stream".toMediaType()

        const val MINIMAL_PROPFIND_XML =
            "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
                "<D:propfind xmlns:D=\"DAV:\"><D:prop>" +
                "<D:resourcetype/><D:getcontentlength/><D:getlastmodified/><D:displayname/>" +
                "</D:prop></D:propfind>"

        internal val serverThumbCapabilities = ConcurrentHashMap<String, BlinkServerThumbCapability>()
        private val legacyAllPropHosts = ConcurrentHashMap<String, Boolean>()

        val sharedLanHttpClient: OkHttpClient by lazy { defaultHttpClient() }
        val sharedSelfSignedHttpClient: OkHttpClient by lazy { buildSelfSignedClient(sharedLanHttpClient) }

        val sharedStreamingHttpClient: OkHttpClient by lazy {
            sharedLanHttpClient.newBuilder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(120, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                .retryOnConnectionFailure(true)
                .build()
        }
        val sharedSelfSignedStreamingHttpClient: OkHttpClient by lazy {
            buildSelfSignedClient(sharedStreamingHttpClient)
        }

        fun httpClientForPeer(peer: LanPeer): OkHttpClient =
            if (peer.useHttps && peer.allowSelfSigned) sharedSelfSignedHttpClient else sharedLanHttpClient

        fun streamingHttpClientForPeer(peer: LanPeer): OkHttpClient =
            if (peer.useHttps && peer.allowSelfSigned) sharedSelfSignedStreamingHttpClient else sharedStreamingHttpClient

        fun joinRemotePath(parent: String, child: String): String {
            val base = WebDavXmlParser.normalizeDavPath(parent)
            val cleanChild = child.trim('/')
            return if (base == "/") "/$cleanChild" else "$base/$cleanChild"
        }

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .socketFactory(LanNetworkUtils.lanAwareSocketFactory)
            .proxySelector(LanNetworkUtils.lanAwareProxySelector)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()

        fun buildSelfSignedClient(base: OkHttpClient): OkHttpClient {
            val trustManager = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            val sslContext = SSLContext.getInstance("TLS").apply {
                init(null, arrayOf<TrustManager>(trustManager), SecureRandom())
            }
            return base.newBuilder()
                .sslSocketFactory(sslContext.socketFactory, trustManager)
                .hostnameVerifier { _, _ -> true }
                .build()
        }
    }
}
