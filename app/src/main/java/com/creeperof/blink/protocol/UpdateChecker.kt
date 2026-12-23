package com.creeperof.blink.protocol

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit

data class ReleaseUpdateInfo(
    val tagName: String,
    val releaseNotes: String,
    val htmlUrl: String,
    val apkDownloadUrl: String?,
    val apkSizeBytes: Long,
    val resolvedRouteLabel: String = "GitHub 直连"
)

data class UpdateMirrorNode(
    val label: String,
    val mirrorBaseUrl: String? // null == direct GitHub
)

/**
 * Configurable update check & APK download route (`v0.9.10` VPN-free Mirror Acceleration):
 * - Defaults to [MIRROR_AUTO], which automatically cascades through verified fast mirror nodes
 *   (`EdgeOne 镜像` -> `GH-Proxy 主线` -> `香港镜像` -> `CDN 镜像` -> `GitHub 直连`),
 *   so mainland users can check and download updates directly without turning on a VPN/proxy!
 * - Also supports pinning a specific mirror, direct GitHub, or a user-provided custom mirror domain.
 */
enum class UpdateRouteMode(
    val code: String,
    val label: String,
    val fixedMirrorBaseUrl: String? = null
) {
    MIRROR_AUTO("mirror_auto", "镜像优选（免梯推荐）", null),
    MIRROR_EDGEONE("mirror_edgeone", "EdgeOne 镜像", "https://edgeone.gh-proxy.org"),
    MIRROR_GHPROXY("mirror_ghproxy", "GH-Proxy 镜像", "https://gh-proxy.com"),
    MIRROR_HK("mirror_hk", "香港镜像", "https://hk.gh-proxy.org"),
    DIRECT_GITHUB("direct_github", "GitHub 直连", null),
    CUSTOM_MIRROR("custom_mirror", "自定义镜像", null);

    companion object {
        fun fromCode(code: String?): UpdateRouteMode =
            entries.firstOrNull { it.code.equals(code, ignoreCase = true) } ?: MIRROR_AUTO
    }
}

object UpdateChecker {
    private const val OWNER_REPO = "Creeper-OF/Blink-Android"
    internal const val DIRECT_API_LATEST = "https://api.github.com/repos/$OWNER_REPO/releases/latest"
    internal const val DIRECT_RELEASES_ATOM = "https://github.com/$OWNER_REPO/releases.atom"
    internal const val DIRECT_RAW_GRADLE = "https://raw.githubusercontent.com/$OWNER_REPO/main/app/build.gradle.kts"
    internal const val JSDELIVR_RAW_GRADLE = "https://testingcf.jsdelivr.net/gh/$OWNER_REPO@main/app/build.gradle.kts"

    internal val BUILTIN_MIRROR_NODES = listOf(
        UpdateMirrorNode("EdgeOne 镜像", "https://edgeone.gh-proxy.org"),
        UpdateMirrorNode("GH-Proxy 镜像", "https://gh-proxy.com"),
        UpdateMirrorNode("香港镜像", "https://hk.gh-proxy.org"),
        UpdateMirrorNode("CDN 备用镜像", "https://cdn.gh-proxy.org"),
        UpdateMirrorNode("GitHub 直连", null)
    )

    private val probeClient = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val downloadClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    fun normalizeMirrorBaseUrl(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty().trimEnd('/')
        if (trimmed.isEmpty()) return null
        val withScheme = if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            trimmed
        } else {
            "https://$trimmed"
        }
        return withScheme.trimEnd('/')
    }

    /**
     * Resolves the ordered list of candidate [UpdateMirrorNode]s for a given [routeMode]:
     * - [UpdateRouteMode.MIRROR_AUTO]: tries all verified mirrors first, then falls back to Direct GitHub.
     * - Specific mirror / Custom mirror: tries the chosen mirror first, then gracefully falls back to
     *   remaining mirrors so a single node outage never leaves the user stranded!
     * - [UpdateRouteMode.DIRECT_GITHUB]: uses Direct GitHub only.
     */
    internal fun candidateNodesFor(
        routeMode: UpdateRouteMode,
        customMirrorUrl: String? = null
    ): List<UpdateMirrorNode> {
        return when (routeMode) {
            UpdateRouteMode.DIRECT_GITHUB -> listOf(UpdateMirrorNode("GitHub 直连", null))
            UpdateRouteMode.MIRROR_AUTO -> BUILTIN_MIRROR_NODES
            UpdateRouteMode.CUSTOM_MIRROR -> {
                val norm = normalizeMirrorBaseUrl(customMirrorUrl)
                    ?: throw IOException("请先填写有效的自定义镜像站地址（如 https://gh-proxy.com）")
                val list = ArrayList<UpdateMirrorNode>()
                list += UpdateMirrorNode("自定义镜像", norm)
                BUILTIN_MIRROR_NODES.filterTo(list) { it.mirrorBaseUrl != norm }
                list
            }
            else -> {
                val primary = UpdateMirrorNode(routeMode.label, routeMode.fixedMirrorBaseUrl)
                val list = ArrayList<UpdateMirrorNode>()
                list += primary
                BUILTIN_MIRROR_NODES.filterTo(list) { it.mirrorBaseUrl != primary.mirrorBaseUrl }
                list
            }
        }
    }

    /**
     * Rewrites a `https://github.com/...` asset URL through `mirrorBaseUrl` (`null` -> unchanged).
     */
    fun buildMirroredAssetUrl(rawGithubUrl: String, mirrorBaseUrl: String?): String {
        val cleanAsset = rawGithubUrl.trim()
        val base = normalizeMirrorBaseUrl(mirrorBaseUrl) ?: return cleanAsset
        if (cleanAsset.startsWith("$base/", ignoreCase = true)) return cleanAsset
        return "$base/$cleanAsset"
    }

    internal fun buildDeterministicReleaseApkUrl(tagName: String): String {
        val cleanTag = if (tagName.startsWith("v", ignoreCase = true)) tagName else "v$tagName"
        return "https://github.com/$OWNER_REPO/releases/download/$cleanTag/Blink-$cleanTag-release.apk"
    }

    suspend fun fetchLatestRelease(
        routeMode: UpdateRouteMode = UpdateRouteMode.MIRROR_AUTO,
        customMirrorUrl: String? = null,
        httpClient: OkHttpClient = probeClient
    ): ReleaseUpdateInfo = withContext(Dispatchers.IO) {
        val nodes = candidateNodesFor(routeMode, customMirrorUrl)
        var lastErr: Throwable? = null

        for (node in nodes) {
            try {
                val info = probeLatestReleaseOnNode(node, httpClient)
                if (info != null && isValidVersionTag(info.tagName)) {
                    return@withContext info.copy(resolvedRouteLabel = node.label)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                lastErr = t
            }
        }

        // Final emergency metadata fallback for mirror users if all mirror API/Atom endpoints were blocked:
        // check jsDelivr global CDN `app/build.gradle.kts` (`versionName = "X.Y.Z"`)!
        if (routeMode != UpdateRouteMode.DIRECT_GITHUB) {
            runCatching {
                val body = executeTextGet(httpClient, JSDELIVR_RAW_GRADLE)
                parseGradleVersionAsRelease(body)?.copy(resolvedRouteLabel = "CDN 元数据镜像")
            }.getOrNull()?.let { return@withContext it }
        }

        throw IOException(lastErr?.message ?: "所有更新线路均连接超时，请稍后重试或切换线路", lastErr)
    }

    private fun probeLatestReleaseOnNode(
        node: UpdateMirrorNode,
        httpClient: OkHttpClient
    ): ReleaseUpdateInfo? {
        val mirrorBase = normalizeMirrorBaseUrl(node.mirrorBaseUrl)
        if (mirrorBase == null) {
            val json = executeTextGet(httpClient, DIRECT_API_LATEST, acceptJson = true)
            return parseReleaseJson(json).takeIf { isValidVersionTag(it.tagName) }
                ?: throw IOException("GitHub API 返回格式异常")
        }

        // 1. No-scheme API path (`<mirror>/api.github.com/repos/.../releases/latest` — verified on gh-proxy.com & *.gh-proxy.org)
        val noSchemeApi = "$mirrorBase/api.github.com/repos/$OWNER_REPO/releases/latest"
        runCatching {
            val json = executeTextGet(httpClient, noSchemeApi, acceptJson = true)
            parseReleaseJson(json).takeIf { isValidVersionTag(it.tagName) }
        }.getOrNull()?.let { return it }

        // 2. Full-scheme API path (`<mirror>/https://api.github.com/...` — used by custom Cloudflare Worker gh-proxy scripts)
        val fullSchemeApi = "$mirrorBase/$DIRECT_API_LATEST"
        runCatching {
            val json = executeTextGet(httpClient, fullSchemeApi, acceptJson = true)
            parseReleaseJson(json).takeIf { isValidVersionTag(it.tagName) }
        }.getOrNull()?.let { return it }

        // 3. GitHub Releases Atom XML feed (`<mirror>/https://github.com/.../releases.atom`)
        val atomUrl = "$mirrorBase/$DIRECT_RELEASES_ATOM"
        runCatching {
            val xml = executeTextGet(httpClient, atomUrl, acceptJson = false)
            parseReleasesAtomXml(xml).takeIf { it != null && isValidVersionTag(it.tagName) }
        }.getOrNull()?.let { return it }

        // 4. Mirrored `raw.githubusercontent.com` `app/build.gradle.kts`
        val rawGradleUrl = "$mirrorBase/$DIRECT_RAW_GRADLE"
        val gradleText = executeTextGet(httpClient, rawGradleUrl, acceptJson = false)
        return parseGradleVersionAsRelease(gradleText)
            ?: throw IOException("${node.label} 未返回有效的版本信息")
    }

    private fun executeTextGet(
        httpClient: OkHttpClient,
        url: String,
        acceptJson: Boolean = false
    ): String {
        val rb = Request.Builder()
            .url(url)
            .header("User-Agent", "Blink-Android")
        if (acceptJson) {
            rb.header("Accept", "application/vnd.github+json")
        }
        httpClient.newCall(rb.build()).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("HTTP ${resp.code}")
            }
            return resp.body?.string().orEmpty()
        }
    }

    /**
     * Downloads the release APK with automatic mirror failover and strict `PK\x03\x04` APK magic
     * signature verification (so an HTML maintenance page returned with HTTP 200 by a dead mirror
     * is immediately rejected and retried on the next healthy mirror!).
     */
    suspend fun downloadApk(
        url: String,
        destFile: File,
        routeMode: UpdateRouteMode = UpdateRouteMode.MIRROR_AUTO,
        customMirrorUrl: String? = null,
        expectedSizeBytes: Long = 0L,
        minValidApkBytes: Long = DEFAULT_MIN_VALID_APK_BYTES,
        httpClient: OkHttpClient = downloadClient,
        onRouteAttempt: (routeLabel: String) -> Unit = {},
        onProgress: (copied: Long, total: Long) -> Unit = { _, _ -> }
    ): Pair<File, String> = withContext(Dispatchers.IO) {
        val nodes = candidateNodesFor(routeMode, customMirrorUrl)
        var lastErr: Throwable? = null

        for (node in nodes) {
            val candidateUrl = buildMirroredAssetUrl(url, node.mirrorBaseUrl)
            onRouteAttempt(node.label)
            val tmpFile = File(destFile.parentFile ?: destFile.absoluteFile.parentFile, "${destFile.name}.part")
            try {
                downloadAndVerifySingleApk(
                    targetUrl = candidateUrl,
                    tmpFile = tmpFile,
                    expectedSizeBytes = expectedSizeBytes,
                    minValidApkBytes = minValidApkBytes,
                    httpClient = httpClient,
                    onProgress = onProgress
                )
                destFile.parentFile?.mkdirs()
                if (destFile.exists()) destFile.delete()
                if (!tmpFile.renameTo(destFile)) {
                    tmpFile.copyTo(destFile, overwrite = true)
                    tmpFile.delete()
                }
                return@withContext destFile to node.label
            } catch (ce: CancellationException) {
                tmpFile.delete()
                throw ce
            } catch (t: Throwable) {
                tmpFile.delete()
                lastErr = t
            }
        }
        throw IOException("安装包下载失败：${lastErr?.message ?: "无可用镜像节点"}", lastErr)
    }

    private fun downloadAndVerifySingleApk(
        targetUrl: String,
        tmpFile: File,
        expectedSizeBytes: Long,
        minValidApkBytes: Long,
        httpClient: OkHttpClient,
        onProgress: (Long, Long) -> Unit
    ) {
        val req = Request.Builder()
            .url(targetUrl)
            .header("User-Agent", "Blink-Android")
            .header("Accept-Encoding", "identity")
            .build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("HTTP ${resp.code}")
            }
            val ct = resp.header("Content-Type").orEmpty().lowercase(Locale.ROOT)
            if (ct.startsWith("text/html")) {
                throw IOException("镜像节点返回了网页而非 APK 二进制流")
            }
            val body = resp.body ?: throw IOException("安装包响应为空")
            val total = body.contentLength().takeIf { it > 0L } ?: expectedSizeBytes

            tmpFile.parentFile?.mkdirs()
            body.byteStream().use { input ->
                FileOutputStream(tmpFile).use { output ->
                    val buf = ByteArray(64 * 1024)
                    var copied = 0L
                    var headerChecked = false
                    val magic = ByteArray(4)
                    var magicFilled = 0

                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break

                        if (!headerChecked) {
                            val need = minOf(4 - magicFilled, read)
                            System.arraycopy(buf, 0, magic, magicFilled, need)
                            magicFilled += need
                            if (magicFilled == 4) {
                                headerChecked = true
                                if (!hasZipApkMagic(magic)) {
                                    throw IOException("返回数据非有效 APK 安装包格式")
                                }
                            }
                        }

                        output.write(buf, 0, read)
                        copied += read
                        onProgress(copied, total)
                    }
                    output.flush()

                    if (!headerChecked || !hasZipApkMagic(magic)) {
                        throw IOException("安装包体积过小或已损坏")
                    }
                    if (expectedSizeBytes > 0L && copied != expectedSizeBytes) {
                        throw IOException("安装包大小校验不匹配 ($copied / $expectedSizeBytes)")
                    }
                    if (expectedSizeBytes <= 0L && copied < minValidApkBytes) {
                        throw IOException("安装包下载不完整 ($copied bytes)")
                    }
                }
            }
        }
    }

    internal fun hasZipApkMagic(firstFourBytes: ByteArray): Boolean {
        return firstFourBytes.size >= 4 &&
            firstFourBytes[0] == 0x50.toByte() && // 'P'
            firstFourBytes[1] == 0x4B.toByte() && // 'K'
            firstFourBytes[2] == 0x03.toByte() &&
            firstFourBytes[3] == 0x04.toByte()
    }

    /**
     * Pure-Kotlin RFC-8259 GitHub Release JSON parser (immune to Android unit-test stub `org.json.JSONObject`!).
     * Prefers `Blink-v*-release.apk`, then `app-release.apk`, never selecting `debug` APKs.
     */
    internal fun parseReleaseJson(json: String): ReleaseUpdateInfo {
        val trimmed = json.trimStart()
        if (!trimmed.startsWith("{")) {
            return ReleaseUpdateInfo("", "", "https://github.com/$OWNER_REPO/releases", null, 0L)
        }
        val tag = extractJsonStringField(json, "tag_name").orEmpty()
        val notes = extractJsonStringField(json, "body").orEmpty().trim()
        val htmlUrl = extractJsonStringField(json, "html_url")
            ?.takeIf { it.isNotBlank() }
            ?: "https://github.com/$OWNER_REPO/releases"

        data class ParsedAsset(val name: String, val url: String, val size: Long)
        val parsedAssets = ArrayList<ParsedAsset>()

        val assetsIdx = json.indexOf("\"assets\"")
        if (assetsIdx >= 0) {
            val arrStart = json.indexOf('[', assetsIdx)
            if (arrStart >= 0) {
                var depth = 0
                var objStart = -1
                var inStr = false
                var esc = false
                for (i in arrStart until json.length) {
                    val ch = json[i]
                    if (inStr) {
                        if (esc) esc = false
                        else if (ch == '\\') esc = true
                        else if (ch == '"') inStr = false
                        continue
                    }
                    when (ch) {
                        '"' -> inStr = true
                        '[' -> if (depth == 0) depth = 1 else depth++
                        ']' -> {
                            depth--
                            if (depth <= 0) break
                        }
                        '{' -> {
                            if (depth == 1) objStart = i
                            depth++
                        }
                        '}' -> {
                            depth--
                            if (depth == 1 && objStart >= 0) {
                                val objSlice = json.substring(objStart, i + 1)
                                val name = extractJsonStringField(objSlice, "name").orEmpty()
                                val dl = extractJsonStringField(objSlice, "browser_download_url").orEmpty()
                                val sz = extractJsonLongField(objSlice, "size") ?: 0L
                                if (name.isNotEmpty() && dl.isNotEmpty()) {
                                    parsedAssets += ParsedAsset(name, dl, sz)
                                }
                                objStart = -1
                            }
                        }
                    }
                }
            }
        }

        val releaseApks = parsedAssets.filter {
            it.name.endsWith(".apk", ignoreCase = true) && !it.name.contains("debug", ignoreCase = true)
        }
        val chosen = releaseApks.firstOrNull { it.name.startsWith("Blink-", ignoreCase = true) }
            ?: releaseApks.firstOrNull { it.name.equals("app-release.apk", ignoreCase = true) }
            ?: releaseApks.firstOrNull()

        val fallbackApkUrl = if (chosen == null && isValidVersionTag(tag)) {
            buildDeterministicReleaseApkUrl(tag)
        } else null

        return ReleaseUpdateInfo(
            tagName = tag,
            releaseNotes = notes,
            htmlUrl = htmlUrl,
            apkDownloadUrl = chosen?.url ?: fallbackApkUrl,
            apkSizeBytes = chosen?.size ?: 0L
        )
    }

    internal fun parseReleasesAtomXml(xml: String): ReleaseUpdateInfo? {
        if (!xml.contains("<feed", ignoreCase = true)) return null
        val entryMatch = Regex("<entry>([\\s\\S]*?)</entry>", RegexOption.IGNORE_CASE).find(xml) ?: return null
        val entryXml = entryMatch.groupValues[1]
        val tagFromLink = Regex("/releases/tag/([^\"'<\\s?/]+)").find(entryXml)?.groupValues?.get(1)
        val tagFromId = Regex("Repository/\\d+/([^<\\s]+)").find(entryXml)?.groupValues?.get(1)
        val tag = (tagFromLink ?: tagFromId).orEmpty().trim()
        if (!isValidVersionTag(tag)) return null
        return ReleaseUpdateInfo(
            tagName = tag,
            releaseNotes = "",
            htmlUrl = "https://github.com/$OWNER_REPO/releases/tag/$tag",
            apkDownloadUrl = buildDeterministicReleaseApkUrl(tag),
            apkSizeBytes = 0L
        )
    }

    internal fun parseGradleVersionAsRelease(gradleContent: String): ReleaseUpdateInfo? {
        val m = Regex("""versionName\s*=\s*"([0-9]+\.[0-9]+(?:\.[0-9]+)*)"""").find(gradleContent) ?: return null
        val ver = m.groupValues[1]
        val tag = "v$ver"
        return ReleaseUpdateInfo(
            tagName = tag,
            releaseNotes = "",
            htmlUrl = "https://github.com/$OWNER_REPO/releases/tag/$tag",
            apkDownloadUrl = buildDeterministicReleaseApkUrl(tag),
            apkSizeBytes = 0L
        )
    }

    internal fun isValidVersionTag(tag: String): Boolean {
        val clean = tag.trim().removePrefix("v").removePrefix("V")
        return clean.isNotEmpty() && Regex("""^\d+\.\d+(?:\.\d+)*(?:-[A-Za-z0-9._-]+)?$""").matches(clean)
    }

    fun isNewerVersion(remoteTag: String, currentVersion: String): Boolean {
        if (!isValidVersionTag(remoteTag)) return false
        val remoteParts = parseSemver(remoteTag)
        val currentParts = parseSemver(currentVersion)
        val maxLen = maxOf(remoteParts.size, currentParts.size)
        for (i in 0 until maxLen) {
            val r = remoteParts.getOrElse(i) { 0 }
            val c = currentParts.getOrElse(i) { 0 }
            if (r != c) return r > c
        }
        return false
    }

    private fun parseSemver(raw: String): List<Int> {
        val clean = raw.trim().removePrefix("v").removePrefix("V").substringBefore('-')
        return clean.split('.').map { it.toIntOrNull() ?: 0 }
    }

    private fun extractJsonStringField(json: String, key: String): String? {
        val token = "\"$key\""
        var searchFrom = 0
        while (searchFrom < json.length) {
            val idx = json.indexOf(token, searchFrom)
            if (idx < 0) return null
            var p = idx + token.length
            while (p < json.length && json[p].isWhitespace()) p++
            if (p >= json.length || json[p] != ':') {
                searchFrom = idx + token.length
                continue
            }
            p++
            while (p < json.length && json[p].isWhitespace()) p++
            if (p >= json.length) return null
            if (json.startsWith("null", p)) return null
            if (json[p] != '"') {
                searchFrom = p + 1
                continue
            }
            p++
            val sb = StringBuilder()
            while (p < json.length) {
                val c = json[p++]
                if (c == '"') return sb.toString()
                if (c == '\\' && p < json.length) {
                    when (val esc = json[p++]) {
                        '"', '\\', '/' -> sb.append(esc)
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> if (p + 4 <= json.length) {
                            val hex = json.substring(p, p + 4)
                            hex.toIntOrNull(16)?.let { sb.append(it.toChar()) }
                            p += 4
                        }
                        else -> sb.append(esc)
                    }
                } else {
                    sb.append(c)
                }
            }
            return null
        }
        return null
    }

    private fun extractJsonLongField(json: String, key: String): Long? {
        val m = Regex("\"${Regex.escape(key)}\"\\s*:\\s*(-?\\d+)").find(json) ?: return null
        return m.groupValues[1].toLongOrNull()
    }

    private const val DEFAULT_MIN_VALID_APK_BYTES = 1024L * 1024L // 1 MiB floor for real Blink APKs
}
