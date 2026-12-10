package com.creeperof.blink

import com.creeperof.blink.data.ConflictPolicy
import com.creeperof.blink.data.LocalFileItem
import com.creeperof.blink.data.LocalFileRepository
import com.creeperof.blink.data.RemoteSavedRegistry
import com.creeperof.blink.data.SavedPeerStore
import com.creeperof.blink.data.SavedRemoteRecord
import com.creeperof.blink.data.ZipArchiveBrowser
import com.creeperof.blink.protocol.BlinkLocalWebDavServer
import com.creeperof.blink.protocol.BlinkWebDavClient
import com.creeperof.blink.protocol.ClipboardStormGuard
import com.creeperof.blink.protocol.ClipboardSyncProtocol
import com.creeperof.blink.protocol.LanDiscoveryClient
import com.creeperof.blink.protocol.LanInterfaceInfo
import com.creeperof.blink.protocol.LanNetworkUtils
import com.creeperof.blink.protocol.LanPeer
import com.creeperof.blink.protocol.PeerCredentials
import com.creeperof.blink.protocol.PhoneShareConfig
import com.creeperof.blink.protocol.RemoteProtocol
import com.creeperof.blink.protocol.RemoteStreamProxyServer
import com.creeperof.blink.protocol.WebDavEntry
import com.creeperof.blink.protocol.WebDavXmlParser
import com.creeperof.blink.service.TransferManager
import com.creeperof.blink.ui.components.BatchRenameMode
import com.creeperof.blink.ui.components.BatchRenamePlanner
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.nio.charset.Charset
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread

/**
 * VM-executable loopback integration tests covering Blink-Android v0.8.9 end-to-end protocols & features.
 */
class BlinkIntegrationTest {

    @Test
    fun remoteStreamProxyServesFullAnd206RangeAnd416() {
        val payload = ByteArray(1024) { i -> (i % 251).toByte() }
        val url = RemoteStreamProxyServer.registerLocalBytesForTest("测试视频.mp4", payload)

        val fullConn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 5000
            readTimeout = 5000
        }
        assertEquals(200, fullConn.responseCode)
        val fullBody = fullConn.inputStream.use { it.readBytes() }
        assertArrayEquals(payload, fullBody)
        fullConn.disconnect()

        val rangeConn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            setRequestProperty("Range", "bytes=100-299")
            connectTimeout = 5000
            readTimeout = 5000
        }
        assertEquals(206, rangeConn.responseCode)
        assertEquals("bytes 100-299/1024", rangeConn.getHeaderField("Content-Range"))
        val slice = rangeConn.inputStream.use { it.readBytes() }
        assertArrayEquals(payload.copyOfRange(100, 300), slice)
        rangeConn.disconnect()

        val badRangeConn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            setRequestProperty("Range", "bytes=2048-4096")
            connectTimeout = 5000
            readTimeout = 5000
        }
        assertEquals(416, badRangeConn.responseCode)
        badRangeConn.disconnect()
    }

    @Test
    fun remoteStreamProxyProxiesAuthProtectedWebDavWithRange() {
        val tempRoot = Files.createTempDirectory("blink_dav_proxy_test").toFile()
        val freePort = ServerSocket(0).use { it.localPort }
        val videoBytes = ByteArray(4096) { idx -> ((idx * 7) and 0xFF).toByte() }
        File(tempRoot, "clip.mp4").writeBytes(videoBytes)

        val server = BlinkLocalWebDavServer(
            PhoneShareConfig(
                rootDir = tempRoot,
                shareAlias = "Phone",
                deviceName = "Pixel-Share",
                port = freePort,
                readOnly = false,
                requireAuth = true,
                username = "blink",
                password = "secret-pass-99",
                deviceId = "1122334455667788"
            )
        )
        try {
            server.start()
            Thread.sleep(100)

            val peer = LanPeer(
                deviceName = "Pixel-Share",
                ip = "127.0.0.1",
                port = freePort,
                requireAuth = true,
                protocol = RemoteProtocol.WEBDAV
            )
            val creds = PeerCredentials("blink", "secret-pass-99")
            val proxyUrl = RemoteStreamProxyServer.registerStream(
                peer = peer,
                remotePath = "/Phone/clip.mp4",
                fileName = "clip.mp4",
                sizeBytes = videoBytes.size.toLong(),
                credentials = creds
            )

            // External player / Stagefright connects to localhost proxy WITHOUT knowing Basic Auth
            val conn = (URL(proxyUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("Range", "bytes=500-999")
                connectTimeout = 5000
                readTimeout = 5000
            }
            assertEquals(206, conn.responseCode)
            assertEquals("bytes 500-999/4096", conn.getHeaderField("Content-Range"))
            val body = conn.inputStream.use { it.readBytes() }
            assertArrayEquals(videoBytes.copyOfRange(500, 1000), body)
            conn.disconnect()
        } finally {
            server.stop()
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun webDavClientMoveCopyAndZeroCopyRenamedUploadOverLoopback() = runBlocking {
        val tempRoot = Files.createTempDirectory("blink_zero_copy_upload").toFile()
        val freePort = ServerSocket(0).use { it.localPort }
        val server = BlinkLocalWebDavServer(
            PhoneShareConfig(
                rootDir = tempRoot,
                shareAlias = "Phone",
                deviceName = "TestPhone",
                port = freePort,
                readOnly = false,
                requireAuth = false
            )
        )
        try {
            server.start()
            Thread.sleep(100)
            val peer = LanPeer(
                deviceName = "TestPhone",
                ip = "127.0.0.1",
                port = freePort,
                protocol = RemoteProtocol.WEBDAV
            )
            val client = BlinkWebDavClient()

            // Zero-double-copy upload with custom remoteFileName
            val srcLocal = File(tempRoot, "source_local.bin").apply {
                writeBytes("ZeroCopyPayload2026".toByteArray(Charsets.UTF_8))
            }
            val resolvedName = TransferManager.resolveRemoteName(
                "report.txt",
                setOf("report.txt"),
                ConflictPolicy.AUTO_RENAME
            )
            assertEquals("report (1).txt", resolvedName)

            client.uploadFile(
                peer = peer,
                remoteDirPath = "/Phone",
                localFile = srcLocal,
                credentials = null,
                remoteFileName = resolvedName!!
            )
            val remoteWritten = File(tempRoot, "report (1).txt")
            assertTrue(remoteWritten.exists())
            assertEquals("ZeroCopyPayload2026", remoteWritten.readText(Charsets.UTF_8))

            // Native WebDAV COPY & MOVE against BlinkLocalWebDavServer
            client.createDirectory(peer, "/Phone", "archive")
            val copied = client.copyEntry(peer, "/Phone/report (1).txt", "/Phone/archive", "backup.txt", isDirectory = false)
            assertEquals("/Phone/archive/backup.txt", copied)
            assertEquals("ZeroCopyPayload2026", File(tempRoot, "archive/backup.txt").readText(Charsets.UTF_8))

            val moved = client.moveEntry(peer, "/Phone/archive/backup.txt", "/Phone/archive", "final.txt", isDirectory = false)
            assertEquals("/Phone/archive/final.txt", moved)
            assertFalse(File(tempRoot, "archive/backup.txt").exists())
            assertEquals("ZeroCopyPayload2026", File(tempRoot, "archive/final.txt").readText(Charsets.UTF_8))
        } finally {
            server.stop()
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun gbkZipArchiveBrowsingAndExtraction() = runBlocking {
        val tempRoot = Files.createTempDirectory("blink_gbk_zip_test").toFile()
        try {
            val zipFile = File(tempRoot, "windows_gbk.zip")
            val gbk = Charset.forName("GBK")
            ZipOutputStream(FileOutputStream(zipFile), gbk).use { zos ->
                zos.putNextEntry(ZipEntry("中文目录/测试文档.txt"))
                zos.write("你好 Blink Android".toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }

            val rootEntries = ZipArchiveBrowser.listZipDirectory(zipFile, "")
            assertEquals(1, rootEntries.size)
            assertEquals("中文目录", rootEntries[0].name)
            assertTrue(rootEntries[0].isDirectory)

            val innerEntries = ZipArchiveBrowser.listZipDirectory(zipFile, "中文目录")
            assertEquals(1, innerEntries.size)
            assertEquals("测试文档.txt", innerEntries[0].name)

            val outDir = File(tempRoot, "unzipped")
            val repo = LocalFileRepository()
            repo.unzipFile(zipFile, outDir)
            val extracted = File(outDir, "中文目录/测试文档.txt")
            assertTrue(extracted.exists())
            assertEquals("你好 Blink Android", extracted.readText(Charsets.UTF_8))
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun localCreateFileLazyDirCountAndConflictPolicies() = runBlocking {
        val tempRoot = Files.createTempDirectory("blink_conflict_test").toFile()
        try {
            val srcDir = File(tempRoot, "src").apply { mkdirs() }
            val dstDir = File(tempRoot, "dst").apply { mkdirs() }
            val repo = LocalFileRepository()

            // Verify LocalFileItem.fromFile does NOT synchronously enumerate child directories
            val dirItem = LocalFileItem.fromFile(srcDir)
            assertEquals(-1, dirItem.childCount)

            val created = repo.createFile(srcDir, "hello.txt")
            assertTrue(created.exists() && created.isFile)
            created.writeText("NEW")

            val existing = File(dstDir, "hello.txt").apply { writeText("OLD") }

            repo.copyFiles(listOf(created), dstDir, ConflictPolicy.SKIP)
            assertEquals("OLD", existing.readText())

            repo.copyFiles(listOf(created), dstDir, ConflictPolicy.AUTO_RENAME)
            assertEquals("OLD", existing.readText())
            val renamed = File(dstDir, "hello (1).txt")
            assertTrue(renamed.exists())
            assertEquals("NEW", renamed.readText())

            repo.copyFiles(listOf(created), dstDir, ConflictPolicy.OVERWRITE)
            assertEquals("NEW", existing.readText())
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun remoteBatchRenamePlannerWorks() {
        val entries = listOf(
            WebDavEntry(name = "clipA.mp4", remotePath = "/v/clipA.mp4", isDirectory = false, sizeBytes = 100L),
            WebDavEntry(name = "clipB.mp4", remotePath = "/v/clipB.mp4", isDirectory = false, sizeBytes = 200L)
        )
        val seq = BatchRenamePlanner.planRemote(entries, BatchRenameMode.SEQUENCE, "Trip", "")
        assertEquals("Trip_001.mp4", seq[0].newName)
        assertEquals("Trip_002.mp4", seq[1].newName)

        val rep = BatchRenamePlanner.planRemote(entries, BatchRenameMode.FIND_REPLACE, "clip", "video")
        assertEquals("videoA.mp4", rep[0].newName)
        assertEquals("videoB.mp4", rep[1].newName)
    }

    @Test
    fun lanDiscoveryProtocolAndNicFilteringWorks() {
        assertTrue(LanNetworkUtils.isVirtualOrCellularInterface("tun0"))
        assertTrue(LanNetworkUtils.isVirtualOrCellularInterface("rmnet_data0"))
        assertTrue(LanNetworkUtils.isVirtualOrCellularInterface("ccmni1"))
        assertTrue(!LanNetworkUtils.isVirtualOrCellularInterface("wlan0"))

        val fakeIp = InetAddress.getByName("198.18.0.1") as Inet4Address
        val lanIp = InetAddress.getByName("192.168.1.88") as Inet4Address
        assertTrue(!LanNetworkUtils.isPrivateLanIpv4(fakeIp))
        assertTrue(LanNetworkUtils.isPrivateLanIpv4(lanIp))

        val davPeer = LanDiscoveryClient.parseAnnouncePayload(
            "BLINK_PEER_V1|52440|1|1|3|My-PC|192.168.1.50|1|2222",
            "192.168.1.50"
        )!!
        assertEquals(RemoteProtocol.WEBDAV, davPeer.protocol)
        assertEquals(52440, davPeer.port)
        assertEquals("My-PC", davPeer.deviceName)

        val sftpOnlyPeer = LanDiscoveryClient.parseAnnouncePayload(
            "BLINK_PEER_V1|52440|1|0|2|NAS-SFTP|192.168.1.60|1|2222",
            "192.168.1.60"
        )!!
        assertEquals(RemoteProtocol.SFTP, sftpOnlyPeer.protocol)
        assertEquals(2222, sftpOnlyPeer.port)

        val sock1 = LanNetworkUtils.createReusableUdpSocket(0, soTimeoutMs = 200)
        val boundPort = sock1.localPort
        sock1.close()
        val sock2 = LanNetworkUtils.createReusableUdpSocket(boundPort, soTimeoutMs = 200)
        assertEquals(boundPort, sock2.localPort)
        sock2.close()
    }

    @Test
    fun remoteSavedRegistryStrictMatchingAndInvalidation() {
        val tempRoot = Files.createTempDirectory("blink_saved_reg_test").toFile()
        try {
            val savedApk = File(tempRoot, "app.apk").apply { writeBytes(ByteArray(256) { 7 }) }
            val entryA = WebDavEntry(
                name = "app.apk",
                remotePath = "/folderA/app.apk",
                isDirectory = false,
                sizeBytes = 256L,
                lastModified = 1700000000000L
            )
            val entryB = WebDavEntry(
                name = "app.apk",
                remotePath = "/folderB/app.apk",
                isDirectory = false,
                sizeBytes = 256L,
                lastModified = 1700000000000L
            )

            val keyA = RemoteSavedRegistry.keyOf("smb:192.168.1.2:445:", entryA.remotePath)
            val keyB = RemoteSavedRegistry.keyOf("smb:192.168.1.2:445:", entryB.remotePath)
            assertTrue(keyA != keyB)

            val rec = SavedRemoteRecord(
                remoteKey = keyA,
                localPath = savedApk.absolutePath,
                remoteSizeBytes = entryA.sizeBytes,
                remoteLastModified = entryA.lastModified,
                localSizeBytes = savedApk.length(),
                localLastModified = savedApk.lastModified()
            )

            assertEquals(savedApk.absolutePath, RemoteSavedRegistry.validateRecord(rec, entryA)?.absolutePath)

            val updatedRemote = entryA.copy(sizeBytes = 512L)
            assertEquals(null, RemoteSavedRegistry.validateRecord(rec, updatedRemote))
            val newerRemote = entryA.copy(lastModified = 1700000099999L)
            assertEquals(null, RemoteSavedRegistry.validateRecord(rec, newerRemote))

            savedApk.writeBytes(ByteArray(128) { 1 })
            assertEquals(null, RemoteSavedRegistry.validateRecord(rec, entryA))

            savedApk.delete()
            assertEquals(null, RemoteSavedRegistry.validateRecord(rec, entryA))
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun lanDiscovery9FieldDeviceIdAndCrossSubnetSourceIpPreference() {
        val localIfaces = listOf(
            LanInterfaceInfo(
                name = "wlan0",
                ip = InetAddress.getByName("192.168.10.25") as Inet4Address,
                broadcast = InetAddress.getByName("192.168.10.255"),
                prefixLength = 24,
                priority = 0
            )
        )
        val peer9 = LanDiscoveryClient.parseAnnouncePayload(
            "BLINK_PEER_V1|52440|1|1|2|Win-PC|192.168.10.88|1|2222|a1b2c3d4e5f60708",
            "192.168.10.88",
            localIfaces
        )!!
        assertEquals("a1b2c3d4e5f60708", peer9.deviceId)
        assertEquals("192.168.10.88", peer9.ip)

        val dualNicPeer = LanDiscoveryClient.parseAnnouncePayload(
            "BLINK_PEER_V1|52440|0|1|1|DualNIC-PC|10.0.50.2|0|2222|deadbeef00112233",
            "192.168.10.99",
            localIfaces
        )!!
        assertEquals("192.168.10.99", dualNicPeer.ip)
        assertEquals("deadbeef00112233", dualNicPeer.deviceId)

        val legacyPeer = LanDiscoveryClient.parseAnnouncePayload(
            "BLINK_PEER_V1|52440|1|1|1|Legacy-PC|192.168.10.77|0|2222",
            "192.168.10.77",
            localIfaces
        )!!
        assertEquals("", legacyPeer.deviceId)
        assertEquals("192.168.10.77", legacyPeer.ip)
    }

    @Test
    fun realSubnetMaskBroadcastAndSameSubnetChecks() {
        val ip16 = InetAddress.getByName("10.20.3.5") as Inet4Address
        assertEquals("10.20.255.255", LanNetworkUtils.deriveBroadcastAddress(ip16, 16)?.hostAddress)
        assertTrue(LanNetworkUtils.isSameSubnet("10.20.3.5", "10.20.99.42", 16))
        assertTrue(!LanNetworkUtils.isSameSubnet("10.20.3.5", "10.21.3.5", 16))

        val ip22 = InetAddress.getByName("172.16.5.12") as Inet4Address
        assertEquals("172.16.7.255", LanNetworkUtils.deriveBroadcastAddress(ip22, 22)?.hostAddress)
        assertTrue(LanNetworkUtils.isSameSubnet("172.16.5.12", "172.16.7.200", 22))
        assertTrue(!LanNetworkUtils.isSameSubnet("172.16.5.12", "172.16.8.1", 22))

        val ip20 = InetAddress.getByName("192.168.20.8") as Inet4Address
        assertEquals("192.168.31.255", LanNetworkUtils.deriveBroadcastAddress(ip20, 20)?.hostAddress)

        assertTrue(!LanNetworkUtils.isVirtualOrCellularInterface("softap0"))
        assertTrue(!LanNetworkUtils.isVirtualOrCellularInterface("swlan0"))
        assertTrue(!LanNetworkUtils.isVirtualOrCellularInterface("ap0"))
        assertTrue(!LanNetworkUtils.isVirtualOrCellularInterface("rndis0"))
        assertTrue(LanNetworkUtils.interfacePriority("softap0", ip20) < LanNetworkUtils.interfacePriority("eth0", ip20))
    }

    @Test
    fun dhcpIpChangeReconcilesSavedPeerAndReturnsMigrationPair() {
        val oldSaved = LanPeer(
            deviceName = "Office-PC",
            ip = "192.168.1.100",
            port = 52440,
            requireAuth = true,
            protocol = RemoteProtocol.WEBDAV,
            deviceId = "0123456789abcdef",
            isManual = false
        )
        val discoveredAfterDhcp = LanPeer(
            deviceName = "Office-PC",
            ip = "192.168.1.188",
            port = 52445,
            requireAuth = false,
            protocol = RemoteProtocol.WEBDAV,
            deviceId = "0123456789abcdef"
        )
        val (reconciled, migrations) = SavedPeerStore.reconcileDiscoveredPeers(
            listOf(oldSaved),
            listOf(discoveredAfterDhcp)
        )
        assertEquals(1, reconciled.size)
        assertEquals("192.168.1.188", reconciled[0].ip)
        assertEquals(52445, reconciled[0].port)
        assertEquals(false, reconciled[0].requireAuth)
        assertEquals(listOf(oldSaved.id to reconciled[0].id), migrations)
    }

    @Test
    fun localWebDavServerFullRfc4918Class2DynamicHrefKeepAliveAndBrowserUi() {
        val tempRoot = Files.createTempDirectory("blink_local_dav_v089").toFile()
        File(tempRoot, ".gitignore").writeText("*.blinktmp\n")
        File(tempRoot, ".partial.blinktmp").writeText("transient")
        val freePort = ServerSocket(0).use { it.localPort }
        val mutatedPaths = mutableListOf<String>()
        val server = BlinkLocalWebDavServer(
            PhoneShareConfig(
                rootDir = tempRoot,
                shareAlias = "Phone",
                deviceName = "TestPhone",
                port = freePort,
                readOnly = false,
                requireAuth = false,
                deviceId = "fedcba9876543210",
                onPathsMutated = { mutatedPaths.addAll(it) }
            )
        )
        try {
            val announce = server.buildAnnouncePayload()
            val fields = announce.removePrefix(LanDiscoveryClient.REPLY_PREFIX).split('|')
            assertEquals(9, fields.size)
            assertEquals("fedcba9876543210", fields[8])

            server.start()
            Thread.sleep(120)

            fun rawHttpClose(requestText: String): String {
                Socket("127.0.0.1", freePort).use { sock ->
                    sock.soTimeout = 5000
                    sock.getOutputStream().write(requestText.toByteArray(Charsets.UTF_8))
                    sock.getOutputStream().flush()
                    return sock.getInputStream().readBytes().toString(Charsets.UTF_8)
                }
            }

            // 1. OPTIONS reports Class 1, 2 + LOCK/UNLOCK/PROPPATCH/MOVE/COPY
            val optResp = rawHttpClose("OPTIONS /dav/ HTTP/1.1\r\nHost: 127.0.0.1:$freePort\r\nConnection: close\r\n\r\n")
            assertTrue(optResp.contains("200 OK"))
            assertTrue(optResp.contains("DAV: 1, 2"))
            assertTrue(optResp.contains("LOCK") && optResp.contains("UNLOCK") && optResp.contains("PROPPATCH"))

            // 2. Dynamic <D:href> mount prefix: `/` (Windows Blink LAN discovery) vs `/dav/` (manual mount)
            val rootPropXml = rawHttpClose(
                "PROPFIND / HTTP/1.1\r\nHost: 127.0.0.1:$freePort\r\nDepth: 1\r\nConnection: close\r\n\r\n"
            ).substringAfter("\r\n\r\n")
            assertFalse(rootPropXml.contains("<D:href>/dav"))
            assertTrue(rootPropXml.contains("<D:href>/</D:href>"))
            assertTrue(rootPropXml.contains("<D:href>/Phone/</D:href>"))
            val parsedRoot = WebDavXmlParser.parsePropfindResponse(rootPropXml, "/")
            assertEquals(1, parsedRoot.size)
            assertEquals("Phone", parsedRoot[0].name)

            val davPropXml = rawHttpClose(
                "PROPFIND /dav/ HTTP/1.1\r\nHost: 127.0.0.1:$freePort\r\nDepth: 1\r\nConnection: close\r\n\r\n"
            ).substringAfter("\r\n\r\n")
            assertTrue(davPropXml.contains("<D:href>/dav/</D:href>"))
            assertTrue(davPropXml.contains("<D:href>/dav/Phone/</D:href>"))
            val parsedDav = WebDavXmlParser.parsePropfindResponse(davPropXml, "/")
            assertEquals(1, parsedDav.size)
            assertEquals("Phone", parsedDav[0].name)

            // 3. Persistent Keep-Alive socket: PROPFIND with XML body -> LOCK -> PROPPATCH -> UNLOCK -> PUT If-None-Match
            Socket("127.0.0.1", freePort).use { kaSock ->
                kaSock.soTimeout = 5000
                val kaIn = BufferedInputStream(kaSock.getInputStream())
                val kaOut = kaSock.getOutputStream()

                fun readKeepAliveResponse(input: InputStream): Pair<String, String> {
                    val hdrBuf = ByteArrayOutputStream()
                    var state = 0
                    while (true) {
                        val b = input.read()
                        check(b >= 0) { "Unexpected EOF on Keep-Alive socket" }
                        hdrBuf.write(b)
                        state = when {
                            state == 0 && b == '\r'.code -> 1
                            state == 1 && b == '\n'.code -> 2
                            state == 2 && b == '\r'.code -> 3
                            state == 3 && b == '\n'.code -> 4
                            b == '\r'.code -> 1
                            else -> 0
                        }
                        if (state == 4) break
                    }
                    val hdrStr = hdrBuf.toString(Charsets.ISO_8859_1.name())
                    val lenLine = hdrStr.split("\r\n").firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
                    val len = lenLine?.substringAfter(':')?.trim()?.toIntOrNull() ?: 0
                    val bodyBytes = ByteArray(len)
                    var off = 0
                    while (off < len) {
                        val r = input.read(bodyBytes, off, len - off)
                        check(r > 0)
                        off += r
                    }
                    return hdrStr to String(bodyBytes, Charsets.UTF_8)
                }

                // 3a. PROPFIND with non-empty XML body (must be drained cleanly without breaking stream framing!)
                val propBody = """<?xml version="1.0" encoding="utf-8"?><D:propfind xmlns:D="DAV:"><D:allprop/></D:propfind>"""
                val propBytes = propBody.toByteArray(Charsets.UTF_8)
                kaOut.write(
                    ("PROPFIND /Phone/ HTTP/1.1\r\nHost: 127.0.0.1:$freePort\r\nDepth: 1\r\n" +
                        "Content-Type: application/xml\r\nContent-Length: ${propBytes.size}\r\n\r\n").toByteArray()
                )
                kaOut.write(propBytes)
                kaOut.flush()
                val (pHdr, pXml) = readKeepAliveResponse(kaIn)
                assertTrue(pHdr.contains("207 Multi-Status"))
                // User dotfile `.gitignore` MUST be visible, while `.partial.blinktmp` MUST be hidden!
                assertTrue(pXml.contains(".gitignore"))
                assertFalse(pXml.contains(".blinktmp"))

                // 3b. LOCK on same socket
                val lockXml = """<?xml version="1.0" encoding="utf-8"?><D:lockinfo xmlns:D="DAV:"><D:lockscope><D:exclusive/></D:lockscope><D:locktype><D:write/></D:locktype></D:lockinfo>"""
                val lockBytes = lockXml.toByteArray(Charsets.UTF_8)
                kaOut.write(
                    ("LOCK /Phone/locked.txt HTTP/1.1\r\nHost: 127.0.0.1:$freePort\r\n" +
                        "Content-Length: ${lockBytes.size}\r\n\r\n").toByteArray()
                )
                kaOut.write(lockBytes)
                kaOut.flush()
                val (lHdr, lBody) = readKeepAliveResponse(kaIn)
                assertTrue(lHdr.contains("200 OK"))
                assertTrue(lHdr.contains("Lock-Token: <opaquelocktoken:"))
                assertTrue(lBody.contains("opaquelocktoken:"))

                // 3c. PROPPATCH on same socket
                val patchBytes = "<D:propertyupdate xmlns:D=\"DAV:\"/>".toByteArray()
                kaOut.write(
                    ("PROPPATCH /Phone/locked.txt HTTP/1.1\r\nHost: 127.0.0.1:$freePort\r\n" +
                        "Content-Length: ${patchBytes.size}\r\n\r\n").toByteArray()
                )
                kaOut.write(patchBytes)
                kaOut.flush()
                val (ppHdr, _) = readKeepAliveResponse(kaIn)
                assertTrue(ppHdr.contains("207 Multi-Status"))

                // 3d. UNLOCK on same socket
                kaOut.write(
                    ("UNLOCK /Phone/locked.txt HTTP/1.1\r\nHost: 127.0.0.1:$freePort\r\n" +
                        "Lock-Token: <opaquelocktoken:test>\r\nContent-Length: 0\r\n\r\n").toByteArray()
                )
                kaOut.flush()
                val (uHdr, _) = readKeepAliveResponse(kaIn)
                assertTrue(uHdr.contains("204 No Content"))
            }

            // 4. Chunked PUT -> 201 Created,Overwrite PUT -> 204 No Content, If-None-Match: * -> 412
            val chunk1 = "Hello "
            val chunk2 = "Blink Chunked!"
            val chunkedReq = "PUT /dav/Phone/chunked.txt HTTP/1.1\r\n" +
                "Host: 127.0.0.1:$freePort\r\n" +
                "Connection: close\r\n" +
                "Transfer-Encoding: chunked\r\n\r\n" +
                "${chunk1.length.toString(16)}\r\n$chunk1\r\n" +
                "${chunk2.length.toString(16)}\r\n$chunk2\r\n" +
                "0\r\n\r\n"
            assertTrue(rawHttpClose(chunkedReq).contains("201 Created"))
            assertEquals("Hello Blink Chunked!", File(tempRoot, "chunked.txt").readText(Charsets.UTF_8))
            assertTrue(mutatedPaths.any { it.endsWith("chunked.txt") })

            val ifNoneMatchReq = "PUT /dav/Phone/chunked.txt HTTP/1.1\r\n" +
                "Host: 127.0.0.1:$freePort\r\n" +
                "If-None-Match: *\r\n" +
                "Content-Length: 3\r\n" +
                "Connection: close\r\n\r\nABC"
            assertTrue(rawHttpClose(ifNoneMatchReq).contains("412 Precondition Failed"))
            assertEquals("Hello Blink Chunked!", File(tempRoot, "chunked.txt").readText(Charsets.UTF_8))

            // 5. HTML5 Browser Share Center on GET / and GET /browse/Phone/
            val rootHtml = rawHttpClose("GET / HTTP/1.1\r\nHost: 127.0.0.1:$freePort\r\nConnection: close\r\n\r\n")
            assertTrue(rootHtml.contains("200 OK") && rootHtml.contains("text/html") && rootHtml.contains("/browse/Phone/"))
            assertTrue(rootHtml.contains("Blink 局域网文件共享"))
            val dirHtml = rawHttpClose("GET /browse/Phone/ HTTP/1.1\r\nHost: 127.0.0.1:$freePort\r\nConnection: close\r\n\r\n")
            assertTrue(dirHtml.contains("200 OK") && dirHtml.contains("chunked.txt"))

            // 6. Out-of-range GET -> 416
            val range416 = rawHttpClose(
                "GET /dav/Phone/chunked.txt HTTP/1.1\r\nHost: 127.0.0.1:$freePort\r\nRange: bytes=9999-\r\nConnection: close\r\n\r\n"
            )
            assertTrue(range416.contains("416 Range Not Satisfiable"))
            assertTrue(range416.contains("Content-Range: bytes */20"))
        } finally {
            server.stop()
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun clipboardTcpLargePacketLoopbackAndStormGuard() {
        val guardA = ClipboardStormGuard("aaaa1111bbbb2222")
        val guardB = ClipboardStormGuard("cccc3333dddd4444")

        val largeText = buildString {
            repeat(2048) { idx -> append("Blink大文本TCP通道测试#$idx|中文内容\n") }
        }
        val utf8Size = largeText.toByteArray(Charsets.UTF_8).size
        assertTrue(utf8Size > 60_000 && utf8Size <= ClipboardSyncProtocol.MAX_CLIP_TEXT_BYTES)

        val (seq, sha) = guardA.shouldBroadcastLocal(largeText, nowMs = 10_000L)!!
        assertEquals(null, guardA.shouldBroadcastLocal(largeText, nowMs = 15_000L))

        val wirePacket = ClipboardSyncProtocol.buildClipPacket(
            originId = guardA.localDeviceId,
            seq = seq,
            sha256 = sha,
            roomKey = "secret-room",
            senderName = "Pixel-Test",
            utf8Text = largeText
        )
        val frame = ClipboardSyncProtocol.encodeTcpFrame(wirePacket)

        var receivedRaw: String? = null
        ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { ss ->
            val port = ss.localPort
            val receiver = thread(start = true) {
                ss.accept().use { client ->
                    receivedRaw = ClipboardSyncProtocol.readTcpFrame(client.getInputStream())
                }
            }
            Socket("127.0.0.1", port).use { sender ->
                sender.getOutputStream().write(frame)
                sender.getOutputStream().flush()
            }
            receiver.join(5000)
        }

        val parsed = ClipboardSyncProtocol.parseClipPacket(receivedRaw!!)!!
        assertEquals(largeText, parsed.text)
        assertEquals(ClipboardSyncProtocol.roomHash("secret-room"), parsed.roomHash)
        assertTrue(guardB.shouldAcceptRemote(parsed.originId, parsed.seq, parsed.sha256, nowMs = 10_100L))
        assertTrue(!guardB.shouldAcceptRemote(parsed.originId, parsed.seq, parsed.sha256, nowMs = 10_200L))
        assertEquals(null, guardB.shouldBroadcastLocal(parsed.text, nowMs = 10_500L))
    }

    @Test
    fun localWebDavHotPortSwitchBindsNewPortAndReleasesOldPort() {
        val tempRoot = Files.createTempDirectory("blink_hot_port_v091").toFile()
        File(tempRoot, "ping.txt").writeText("pong-v091")
        val portA = ServerSocket(0).use { it.localPort }
        var portB = ServerSocket(0).use { it.localPort }
        while (portB == portA) {
            portB = ServerSocket(0).use { it.localPort }
        }

        val srvA = BlinkLocalWebDavServer(
            PhoneShareConfig(
                rootDir = tempRoot,
                shareAlias = "Phone",
                deviceName = "BlinkPhone",
                port = portA,
                readOnly = false,
                requireAuth = false
            )
        )
        var srvB: BlinkLocalWebDavServer? = null
        try {
            srvA.start()
            Thread.sleep(80)
            val connA = (URL("http://127.0.0.1:$portA/Phone/ping.txt").openConnection() as HttpURLConnection)
            assertEquals(200, connA.responseCode)
            assertEquals("pong-v091", connA.inputStream.bufferedReader().readText())
            connA.disconnect()

            // Simulate user changing port and tapping "完成" -> hot stop + start on new port
            srvA.stop()
            srvB = BlinkLocalWebDavServer(
                PhoneShareConfig(
                    rootDir = tempRoot,
                    shareAlias = "Phone",
                    deviceName = "BlinkPhone",
                    port = portB,
                    readOnly = true,
                    requireAuth = false
                )
            )
            srvB.start()
            Thread.sleep(80)

            val oldClosed = runCatching {
                Socket("127.0.0.1", portA).close()
                false
            }.getOrDefault(true)
            assertTrue(oldClosed)

            val connB = (URL("http://127.0.0.1:$portB/Phone/ping.txt").openConnection() as HttpURLConnection)
            assertEquals(200, connB.responseCode)
            assertEquals("pong-v091", connB.inputStream.bufferedReader().readText())
            connB.disconnect()
        } finally {
            runCatching { srvA.stop() }
            runCatching { srvB?.stop() }
            tempRoot.deleteRecursively()
        }
    }
}
