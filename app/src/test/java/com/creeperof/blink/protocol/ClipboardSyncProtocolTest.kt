package com.creeperof.blink.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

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
}
