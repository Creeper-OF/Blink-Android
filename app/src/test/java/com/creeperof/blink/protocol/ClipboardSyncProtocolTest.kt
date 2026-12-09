package com.creeperof.blink.protocol

import com.creeperof.blink.data.RemoteSavedRegistry
import com.creeperof.blink.data.SavedRemoteRecord
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import kotlin.concurrent.thread
import kotlin.random.Random

class ClipboardSyncProtocolTest {

    @Test
    fun roundTripsHelloAndAckPacketsMatchingWindowsFormat() {
        val hello = ClipboardSyncProtocol.buildHelloPacket(
            isAck = false,
            originId = "dev1234567890abc",
            roomKey = "my-secret",
            deviceName = "Pixel|9",
            localIp = "192.168.1.50",
            port = 52442
        )
        assertTrue(hello.startsWith("BLINK_CLIP_HELLO|"))
        val parsed = ClipboardSyncProtocol.parseHelloPacket(hello)
        assertNotNull(parsed)
        parsed!!
        assertFalse(parsed.isAck)
        assertEquals("dev1234567890abc", parsed.originId)
        assertEquals(ClipboardSyncProtocol.roomHash("my-secret"), parsed.roomHash)
        assertEquals("Pixel_9", parsed.deviceName)
        assertEquals("192.168.1.50", parsed.advertisedIp)
        assertEquals(52442, parsed.port)
    }

    @Test
    fun roundTripsClipPacketAndRejectsCorruptedSha256() {
        val text = "你好 Blink! Line 1 | with pipe\nLine 2"
        val sha = ClipboardSyncProtocol.sha256Hex(text)
        val pkt = ClipboardSyncProtocol.buildClipPacket(
            originId = "pc001",
            seq = 7,
            sha256 = sha,
            roomKey = "",
            senderName = "Desktop-PC",
            utf8Text = text
        )
        val parsed = ClipboardSyncProtocol.parseClipPacket(pkt)
        assertNotNull(parsed)
        parsed!!
        assertEquals("public", parsed.roomHash)
        assertEquals(7L, parsed.seq)
        assertEquals(text, parsed.text)

        // Tamper with payload -> must fail SHA-256 check
        assertNull(ClipboardSyncProtocol.parseClipPacket(pkt + "x"))
    }

    @Test
    fun stormGuardBlocksSelfEchoCooldownAndStaleSeq() {
        val guard = ClipboardStormGuard("android-1")
        val first = guard.shouldBroadcastLocal("hello", 1000L)
        assertNotNull(first)
        // Duplicate text blocked
        assertNull(guard.shouldBroadcastLocal("hello", 2000L))
        // Cooldown < 250ms blocked
        assertNull(guard.shouldBroadcastLocal("world", 1100L))
        assertNotNull(guard.shouldBroadcastLocal("world", 1300L))

        val remoteSha = ClipboardSyncProtocol.sha256Hex("from-pc")
        // Self origin rejected
        assertFalse(guard.shouldAcceptRemote("android-1", 1, remoteSha, 2000L))
        // Novel remote accepted
        assertTrue(guard.shouldAcceptRemote("pc-1", 1, remoteSha, 2000L))
        // Stale seq rejected
        assertFalse(guard.shouldAcceptRemote("pc-1", 1, ClipboardSyncProtocol.sha256Hex("other"), 2100L))
        // Echo suppression window blocks immediate re-broadcast of applied text
        assertNull(guard.shouldBroadcastLocal("from-pc", 2500L))
    }

    @Test
    fun blinkClipImgV1BinaryRoundTripOverTcpAnd18ByteMagicSplit() {
        // Build realistic non-UTF8 PNG-like binary payload (> 256 KB to test 18-byte magic split!)
        val pngHeader = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, '|'.code.toByte(), 0x00, 0xFF.toByte())
        val bodyRest = Random(20261209).nextBytes(320 * 1024)
        val rawPng = pngHeader + bodyRest
        val sha = ClipboardSyncProtocol.sha256Hex(rawPng)

        val headerBytes = ClipboardSyncProtocol.buildClipImageHeaderBytes(
            originId = "a1b2c3d4e5f60718",
            seq = 42L,
            sha256 = sha,
            roomKey = "lan-room",
            senderName = "Win11|Workstation",
            mime = "image/png",
            width = 2560,
            height = 1440
        )

        var receivedFrame: TcpClipboardFrame? = null
        ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { ss ->
            val port = ss.localPort
            val rx = thread(start = true) {
                ss.accept().use { cli ->
                    cli.soTimeout = ClipboardSyncProtocol.TCP_IO_TIMEOUT_MS
                    receivedFrame = ClipboardSyncProtocol.readTcpClipboardFrame(cli.getInputStream())
                }
            }
            Socket("127.0.0.1", port).use { tx ->
                ClipboardSyncProtocol.writeTcpSegmentedFrame(
                    out = tx.getOutputStream(),
                    partA = headerBytes,
                    partB = rawPng,
                    maxAllowedBytes = ClipboardSyncProtocol.MAX_TCP_IMAGE_FRAME_BYTES
                )
            }
            rx.join(5_000)
        }

        assertTrue(receivedFrame is TcpClipboardFrame.Image)
        val rawPayload = (receivedFrame as TcpClipboardFrame.Image).rawPayload
        val parsed = ClipboardSyncProtocol.parseClipImagePayload(rawPayload)
        assertNotNull(parsed)
        parsed!!
        assertEquals("a1b2c3d4e5f60718", parsed.originId)
        assertEquals(42L, parsed.seq)
        assertEquals(sha, parsed.sha256)
        assertEquals(ClipboardSyncProtocol.roomHash("lan-room"), parsed.roomHash)
        assertEquals("Win11_Workstation", parsed.senderName)
        assertEquals("image/png", parsed.mime)
        assertEquals(2560, parsed.width)
        assertEquals(1440, parsed.height)
        assertArrayEquals(rawPng, parsed.rawBytes)

        // Tamper 1 byte in binary image -> SHA-256 verification must reject
        val tampered = rawPayload.copyOf()
        tampered[tampered.lastIndex] = (tampered.last().toInt() xor 0x5A).toByte()
        assertNull(ClipboardSyncProtocol.parseClipImagePayload(tampered))

        // Verify 18-byte magic split rejects > 256 KB BLINK_CLIP_V1| text frames
        val oversizedTextBytes = ("BLINK_CLIP_V1|pc|1|sha|public|PC|" + "A".repeat(270 * 1024)).toByteArray(Charsets.UTF_8)
        val oversizedOut = ByteArrayOutputStream()
        ClipboardSyncProtocol.writeTcpSegmentedFrame(
            out = oversizedOut,
            partA = oversizedTextBytes,
            maxAllowedBytes = ClipboardSyncProtocol.MAX_TCP_IMAGE_FRAME_BYTES
        )
        assertNull(ClipboardSyncProtocol.readTcpClipboardFrame(ByteArrayInputStream(oversizedOut.toByteArray())))
    }

    @Test
    fun whiteComposited16x16DigestMatchesWindowsFormulaAndSuppressesReencodeEcho() {
        // 32x32 image: top half transparent over dark RGB -> must composite to pure white (255,255,255);
        // bottom half 50% alpha (a=128) over (R=0, G=100, B=200).
        val w = 32
        val h = 32
        val digestA = ClipboardSyncProtocol.computeWhiteComposited16x16RgbDigest(
            width = w,
            height = h,
            isPremultiplied = false
        ) { y, row ->
            val argb = if (y < 16) {
                (0 shl 24) or (10 shl 16) or (20 shl 8) or 30
            } else {
                (128 shl 24) or (0 shl 16) or (100 shl 8) or 200
            }
            row.fill(argb)
        }
        assertEquals(768, digestA.size)
        // Top-left cell (gy=0, gx=0) -> white (255, 255, 255)
        assertEquals(255, digestA[0].toInt() and 0xFF)
        assertEquals(255, digestA[1].toInt() and 0xFF)
        assertEquals(255, digestA[2].toInt() and 0xFF)

        // Bottom-left cell (gy=15, gx=0) -> exact Windows formula: (c * 128 + 255 * 127 + 127) / 255
        val bottomIdx = (15 * 16 + 0) * 3
        val expR = (0 * 128 + 255 * 127 + 127) / 255
        val expG = (100 * 128 + 255 * 127 + 127) / 255
        val expB = (200 * 128 + 255 * 127 + 127) / 255
        assertEquals(expR, digestA[bottomIdx].toInt() and 0xFF)
        assertEquals(expG, digestA[bottomIdx + 1].toInt() and 0xFF)
        assertEquals(expB, digestA[bottomIdx + 2].toInt() and 0xFF)

        // Simulate OS re-encoding PNG -> JPEG: different raw bytes & SHA-256, +/- 2 quantization jitter
        val reencodedDigest = ByteArray(768) { i ->
            val v = (digestA[i].toInt() and 0xFF)
            (v - 2).coerceIn(0, 255).toByte()
        }
        assertTrue(ClipboardSyncProtocol.isSameImageDigest(digestA, reencodedDigest))

        val guard = ClipboardStormGuard("android-dev-01")
        val remotePng = byteArrayOf(1, 2, 3, 4, 5)
        val remoteSha = ClipboardSyncProtocol.sha256Hex(remotePng)
        assertTrue(guard.shouldAcceptRemote("win-pc-01", 10L, remoteSha, nowMs = 1_000L))
        guard.recordRemoteImageDigest(digestA, nowMs = 1_000L)

        // Even after 1500ms suppression window expires (nowMs = 5_000L), re-encoded copy with brand-new bytes is blocked!
        val reencodedJpegBytes = byteArrayOf(9, 8, 7, 6, 5, 4, 3)
        assertNull(guard.shouldBroadcastLocalImage(reencodedJpegBytes, reencodedDigest, nowMs = 5_000L))

        // Distinctly different new screenshot (dark blue screen) broadcasts cleanly with monotonic seq = 1
        val distinctDigest = ByteArray(768) { 20 }
        assertFalse(ClipboardSyncProtocol.isSameImageDigest(digestA, distinctDigest))
        val out = guard.shouldBroadcastLocalImage(byteArrayOf(42, 43, 44), distinctDigest, nowMs = 5_500L)
        assertNotNull(out)
        assertEquals(1L, out!!.first)
    }

    @Test
    fun remoteSavedRegistryHonors2SecondRfc1123ToleranceAndDetectsSameLengthTamper() {
        val tmpDir = Files.createTempDirectory("blink_saved_reg_v090").toFile()
        try {
            val f = File(tmpDir, "doc.txt").apply { writeText("hello-blink-1234") }
            val origMtime = 1_765_000_000_000L
            f.setLastModified(origMtime)

            val entry = WebDavEntry(
                name = "doc.txt",
                remotePath = "/Share/doc.txt",
                isDirectory = false,
                sizeBytes = f.length(),
                lastModified = origMtime
            )
            val rec = SavedRemoteRecord(
                remoteKey = RemoteSavedRegistry.keyOf("id:a1b2c3d4e5f60718:WEBDAV", entry.remotePath),
                localPath = f.absolutePath,
                remoteSizeBytes = entry.sizeBytes,
                remoteLastModified = entry.lastModified,
                localSizeBytes = f.length(),
                localLastModified = f.lastModified()
            )

            // 1.5s RFC 1123 rounding delta -> still valid
            val roundedEntry = entry.copy(lastModified = origMtime + 1_500L)
            assertNotNull(RemoteSavedRegistry.validateRecord(rec, roundedEntry))

            // Same-length local edit advancing local mtime by 10s -> invalidated!
            f.writeText("HELLO-BLINK-9999")
            f.setLastModified(origMtime + 10_000L)
            assertNull(RemoteSavedRegistry.validateRecord(rec, entry))
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
