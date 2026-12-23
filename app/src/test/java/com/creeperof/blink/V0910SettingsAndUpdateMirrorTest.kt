package com.creeperof.blink

import com.creeperof.blink.protocol.UpdateChecker
import com.creeperof.blink.protocol.UpdateRouteMode
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.TimeUnit

class V0910SettingsAndUpdateMirrorTest {

    @Test
    fun `UpdateRouteMode defaults to MIRROR_AUTO and normalizes custom mirror URLs cleanly`() {
        assertEquals(UpdateRouteMode.MIRROR_AUTO, UpdateRouteMode.fromCode(null))
        assertEquals(UpdateRouteMode.MIRROR_AUTO, UpdateRouteMode.fromCode("unknown_mode"))
        assertEquals(UpdateRouteMode.MIRROR_EDGEONE, UpdateRouteMode.fromCode("mirror_edgeone"))
        assertEquals(UpdateRouteMode.CUSTOM_MIRROR, UpdateRouteMode.fromCode("custom_mirror"))

        assertEquals("https://gh-proxy.com", UpdateChecker.normalizeMirrorBaseUrl("  gh-proxy.com/  "))
        assertEquals("https://edgeone.gh-proxy.org", UpdateChecker.normalizeMirrorBaseUrl("https://edgeone.gh-proxy.org///"))
        assertEquals(
            "https://edgeone.gh-proxy.org/https://github.com/Creeper-OF/Blink-Android/releases/download/v0.9.10/Blink-v0.9.10-release.apk",
            UpdateChecker.buildMirroredAssetUrl(
                "https://github.com/Creeper-OF/Blink-Android/releases/download/v0.9.10/Blink-v0.9.10-release.apk",
                "edgeone.gh-proxy.org/"
            )
        )
    }

    @Test
    fun `parseReleaseJson prefers named Blink release APK over debug APK and rejects HTML maintenance pages`() {
        val sampleJson = """
            {
              "tag_name": "v0.9.10",
              "html_url": "https://github.com/Creeper-OF/Blink-Android/releases/tag/v0.9.10",
              "body": "### Release Notes\n- VPN-free mirror update",
              "assets": [
                {
                  "name": "app-debug.apk",
                  "size": 12345678,
                  "browser_download_url": "https://github.com/Creeper-OF/Blink-Android/releases/download/v0.9.10/app-debug.apk"
                },
                {
                  "name": "app-release.apk",
                  "size": 8395000,
                  "browser_download_url": "https://github.com/Creeper-OF/Blink-Android/releases/download/v0.9.10/app-release.apk"
                },
                {
                  "name": "Blink-v0.9.10-release.apk",
                  "size": 8395000,
                  "browser_download_url": "https://github.com/Creeper-OF/Blink-Android/releases/download/v0.9.10/Blink-v0.9.10-release.apk"
                }
              ]
            }
        """.trimIndent()

        val info = UpdateChecker.parseReleaseJson(sampleJson)
        assertEquals("v0.9.10", info.tagName)
        assertEquals(8395000L, info.apkSizeBytes)
        assertEquals(
            "https://github.com/Creeper-OF/Blink-Android/releases/download/v0.9.10/Blink-v0.9.10-release.apk",
            info.apkDownloadUrl
        )
        assertTrue(UpdateChecker.isNewerVersion("v0.9.10", "0.9.9"))
        assertFalse(UpdateChecker.isNewerVersion("v0.9.10", "0.9.10"))

        // HTML landing page returned with HTTP 200 by a misconfigured mirror must NOT parse as a valid tag!
        val htmlPage = "<!DOCTYPE html><html><body>Welcome to GitHub Proxy</body></html>"
        val bogus = UpdateChecker.parseReleaseJson(htmlPage)
        assertFalse(UpdateChecker.isValidVersionTag(bogus.tagName))
        assertFalse(UpdateChecker.isNewerVersion(bogus.tagName, "0.9.9"))
    }

    @Test
    fun `Atom XML feed and raw build_gradle_kts fallbacks synthesize valid release metadata when API is blocked`() {
        val atomXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <feed xmlns="http://www.w3.org/2005/Atom">
              <entry>
                <id>tag:github.com,2008:Repository/999999/v0.9.10</id>
                <link rel="alternate" type="text/html" href="https://github.com/Creeper-OF/Blink-Android/releases/tag/v0.9.10"/>
                <title>Blink Android v0.9.10</title>
              </entry>
            </feed>
        """.trimIndent()

        val fromAtom = UpdateChecker.parseReleasesAtomXml(atomXml)
        assertNotNull(fromAtom)
        assertEquals("v0.9.10", fromAtom!!.tagName)
        assertEquals(
            "https://github.com/Creeper-OF/Blink-Android/releases/download/v0.9.10/Blink-v0.9.10-release.apk",
            fromAtom.apkDownloadUrl
        )

        val gradleText = """
            defaultConfig {
                applicationId = "com.creeperof.blink"
                versionCode = 41
                versionName = "0.9.10"
            }
        """.trimIndent()
        val fromGradle = UpdateChecker.parseGradleVersionAsRelease(gradleText)
        assertNotNull(fromGradle)
        assertEquals("v0.9.10", fromGradle!!.tagName)
    }

    @Test
    fun `fetchLatestRelease and downloadApk fail over past broken HTML mirror to healthy APK mirror`() = runBlocking {
        // Mirror 1 (custom): returns poisoned HTTP 200 HTML page for both API and APK!
        val brokenMirror = MockWebServer()
        brokenMirror.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "text/html; charset=utf-8")
                    .setBody("<html><body>502 Mirror Maintenance</body></html>")
            }
        }
        brokenMirror.start()

        // Healthy Mirror 2: serves Atom XML when API returns HTML, and serves real PK\x03\x04 APK bytes!
        val fakeApkBytes = ByteArray(16 * 1024) { idx ->
            when (idx) {
                0 -> 0x50.toByte() // 'P'
                1 -> 0x4B.toByte() // 'K'
                2 -> 0x03.toByte()
                3 -> 0x04.toByte()
                else -> (idx and 0xFF).toByte()
            }
        }
        val healthyServer = MockWebServer()
        healthyServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                return when {
                    p.contains("releases.atom") -> MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "application/atom+xml")
                        .setBody(
                            """
                            <feed xmlns="http://www.w3.org/2005/Atom">
                              <entry>
                                <link href="https://github.com/Creeper-OF/Blink-Android/releases/tag/v0.9.10"/>
                              </entry>
                            </feed>
                            """.trimIndent()
                        )
                    p.endsWith(".apk") -> MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "application/vnd.android.package-archive")
                        .setHeader("Content-Length", fakeApkBytes.size)
                        .setBody(Buffer().write(fakeApkBytes))
                    else -> MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "text/html")
                        .setBody("<html>Proxy landing page</html>")
                }
            }
        }
        healthyServer.start()

        val tmpDir = Files.createTempDirectory("blink_upd_test").toFile()
        try {
            val fastClient = OkHttpClient.Builder()
                .connectTimeout(2, TimeUnit.SECONDS)
                .readTimeout(2, TimeUnit.SECONDS)
                .build()

            val healthyBase = "http://${healthyServer.hostName}:${healthyServer.port}"
            val brokenBase = "http://${brokenMirror.hostName}:${brokenMirror.port}"

            // 1. Verify healthy mirror falls back cleanly from HTML landing page on `/api.github.com` to `releases.atom`!
            val releaseInfo = UpdateChecker.fetchLatestRelease(
                routeMode = UpdateRouteMode.CUSTOM_MIRROR,
                customMirrorUrl = healthyBase,
                httpClient = fastClient
            )
            assertEquals("v0.9.10", releaseInfo.tagName)
            assertEquals("自定义镜像", releaseInfo.resolvedRouteLabel)

            // 2. Verify APK magic check rejects brokenMirror's HTTP 200 HTML response
            var rejectedHtmlApk = false
            val destBroken = java.io.File(tmpDir, "broken.apk")
            try {
                // Force single direct URL against broken mirror
                UpdateChecker.downloadApk(
                    url = "$brokenBase/Blink-v0.9.10-release.apk",
                    destFile = destBroken,
                    routeMode = UpdateRouteMode.DIRECT_GITHUB,
                    expectedSizeBytes = fakeApkBytes.size.toLong(),
                    minValidApkBytes = 1024L,
                    httpClient = fastClient
                )
            } catch (_: Throwable) {
                rejectedHtmlApk = true
            }
            assertTrue("HTML response masquerading as HTTP 200 APK must be rejected", rejectedHtmlApk)
            assertFalse(destBroken.exists())

            // 3. Verify healthy mirror downloads & validates `PK\x03\x04` APK bytes cleanly!
            val destOk = java.io.File(tmpDir, "Blink-v0.9.10-release.apk")
            val (savedFile, usedRoute) = UpdateChecker.downloadApk(
                url = releaseInfo.apkDownloadUrl!!,
                destFile = destOk,
                routeMode = UpdateRouteMode.CUSTOM_MIRROR,
                customMirrorUrl = healthyBase,
                expectedSizeBytes = fakeApkBytes.size.toLong(),
                minValidApkBytes = 1024L,
                httpClient = fastClient
            )
            assertEquals("自定义镜像", usedRoute)
            assertTrue(savedFile.isFile)
            assertArrayEquals(fakeApkBytes, savedFile.readBytes())
        } finally {
            tmpDir.deleteRecursively()
            brokenMirror.shutdown()
            healthyServer.shutdown()
        }
    }
}
