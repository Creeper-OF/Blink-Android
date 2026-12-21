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
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.URLEncoder
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

sealed class BlinkRemoteException(message: String, cause: Throwable? = null) : IOException(message, cause) {
    class AuthRequired : BlinkRemoteException("需要输入远端存储的账号与密码")
    class ReadOnlyShare : BlinkRemoteException("该共享目录为只读模式，无法写入或删除")
    class NotFound : BlinkRemoteException("远端文件或目录不存在")
    class ServerError(val code: Int, detail: String) : BlinkRemoteException("服务器返回错误 ($code)：$detail")
}

data class PeerCredentials(
    val username: String = "blink",
    val password: String = ""
)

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

    /**
     * Requests only the 4 essential RFC 4918 properties (`resourcetype`, `getcontentlength`,
     * `getlastmodified`, `displayname`) instead of empty-body `allprop` (cutting XML payload by
     * 50%-80% on Synology/Nextcloud/Alist/Apache), and streams directly into SAX parser.
     * Automatically falls back to empty-body `PROPFIND` if a non-standard server returns 400/415.
     */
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

    /**
     * Blink dual-end ultra-fast server-side thumbnail endpoint (`GET /dav/...?blink_thumb=<px>`):
     * - When talking to another Blink server (Android or Windows), fetches a ~10-25 KB pre-sampled
     *   WebP/JPEG thumbnail directly without downloading 10-50 MB PNGs/RAWs or probing 4K videos!
     * - Safe circuit-breaker for third-party WebDAV servers (Nextcloud, Synology, Alist, Apache)
     *   that ignore unknown query parameters and try to return the full raw file:
     *   requires `X-Blink-Thumb: 1` response header; if missing, immediately closes the connection
     *   before reading body bytes and permanently remembers `UNSUPPORTED` for that peer!
     */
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
                    // 200 OK WITHOUT X-Blink-Thumb means server ignored ?blink_thumb and started
                    // streaming the raw file; 400/405/501 means query unsupported -> mark UNSUPPORTED!
                    if (resp.code in 200..299 || resp.code == 501 || resp.code == 400) {
                        serverThumbCapabilities[peerKey] = BlinkServerThumbCapability.UNSUPPORTED
                    } else if (resp.header("X-Blink-Thumb") == "0") {
                        // Blink server explicitly reports it understands blink_thumb, just not for this file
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

    suspend fun downloadFile(
        peer: LanPeer,
        remotePath: String,
        destFile: File,
        credentials: PeerCredentials? = null,
        onProgress: (bytesCopied: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ) = withContext(Dispatchers.IO) {
        val reqBuilder = Request.Builder()
            .url(buildDavUrl(peer, remotePath))
            .get()
            .header("Accept-Encoding", "identity")
        buildAuthHeader(credentials)?.let { reqBuilder.header("Authorization", it) }

        clientFor(peer).newCall(reqBuilder.build()).execute().use { resp ->
            checkResponseCode(resp.code, resp.message)
            val body = resp.body ?: throw IOException("响应内容为空")
            val total = body.contentLength()
            destFile.parentFile?.mkdirs()
            val tempFile = File(destFile.parentFile, ".${destFile.name}.blinktmp")
            try {
                body.byteStream().use { input ->
                    BufferedOutputStream(FileOutputStream(tempFile), IO_BUFFER_BYTES).use { output ->
                        val buffer = ByteArray(IO_BUFFER_BYTES)
                        var copied = 0L
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            copied += read
                            onProgress(copied, total)
                        }
                        output.flush()
                    }
                }
                if (destFile.exists()) destFile.delete()
                if (!tempFile.renameTo(destFile)) {
                    tempFile.copyTo(destFile, overwrite = true)
                    tempFile.delete()
                }
            } catch (e: Exception) {
                tempFile.delete()
                throw e
            }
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
    ): ByteArray? = withContext(Dispatchers.IO) {
        runCatching {
            val reqBuilder = Request.Builder()
                .url(buildDavUrl(peer, remotePath))
                .get()
                .header("Range", "bytes=0-${maxBytes - 1}")
            buildAuthHeader(credentials)?.let { reqBuilder.header("Authorization", it) }
            clientFor(peer).newCall(reqBuilder.build()).execute().use { resp ->
                if (resp.code !in 200..299) return@runCatching null
                resp.body?.byteStream()?.use { input ->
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
