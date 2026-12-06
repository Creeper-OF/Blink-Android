package com.creeperof.blink.protocol

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

data class ReleaseUpdateInfo(
    val tagName: String,
    val releaseNotes: String,
    val htmlUrl: String,
    val apkDownloadUrl: String?,
    val apkSizeBytes: Long
)

object UpdateChecker {
    private const val LATEST_RELEASE_API = "https://api.github.com/repos/Creeper-OF/Blink-Android/releases/latest"

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    suspend fun fetchLatestRelease(): ReleaseUpdateInfo = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url(LATEST_RELEASE_API)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "Blink-Android")
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("检查更新失败 (HTTP ${resp.code})")
            val body = resp.body?.string().orEmpty()
            parseReleaseJson(body)
        }
    }

    suspend fun downloadApk(
        url: String,
        destFile: File,
        onProgress: (Long, Long) -> Unit = { _, _ -> }
    ): File = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "Blink-Android")
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("下载安装包失败 (HTTP ${resp.code})")
            val body = resp.body ?: throw IOException("安装包响应为空")
            val total = body.contentLength()
            destFile.parentFile?.mkdirs()
            body.byteStream().use { input ->
                FileOutputStream(destFile).use { output ->
                    val buf = ByteArray(64 * 1024)
                    var copied = 0L
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        output.write(buf, 0, read)
                        copied += read
                        onProgress(copied, total)
                    }
                    output.flush()
                }
            }
        }
        destFile
    }

    internal fun parseReleaseJson(json: String): ReleaseUpdateInfo {
        val obj = JSONObject(json)
        val tag = obj.optString("tag_name", "")
        val notes = obj.optString("body", "").trim()
        val htmlUrl = obj.optString("html_url", "https://github.com/Creeper-OF/Blink-Android/releases")
        var apkUrl: String? = null
        var apkSize = 0L
        val assets = obj.optJSONArray("assets")
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                val name = a.optString("name", "")
                if (name.equals("app-release.apk", ignoreCase = true) ||
                    (apkUrl == null && name.endsWith(".apk", ignoreCase = true) && !name.contains("debug", true))
                ) {
                    apkUrl = a.optString("browser_download_url", "").ifBlank { null }
                    apkSize = a.optLong("size", 0L)
                }
            }
        }
        return ReleaseUpdateInfo(
            tagName = tag,
            releaseNotes = notes,
            htmlUrl = htmlUrl,
            apkDownloadUrl = apkUrl,
            apkSizeBytes = apkSize
        )
    }

    fun isNewerVersion(remoteTag: String, currentVersion: String): Boolean {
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
}
