package com.creeperof.blink.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LanDiscoveryParserTest {

    @Test
    fun parsesFullWindowsBlinkPayload() {
        val raw = "BLINK_PEER_V1|52440|1|1|3|Workstation-PC|192.168.1.42|1|2222"
        val peer = LanDiscoveryClient.parseAnnouncePayload(raw, "192.168.1.99")

        assertNotNull(peer)
        peer!!
        assertEquals("Workstation-PC", peer.deviceName)
        assertEquals("192.168.1.42", peer.ip)
        assertEquals(52440, peer.port)
        assertTrue(peer.requireAuth)
        assertTrue(peer.webDavEnabled)
        assertEquals(3, peer.shareCount)
        assertTrue(peer.sftpEnabled)
        assertEquals(2222, peer.sftpPort)
    }

    @Test
    fun fallsBackToSourceIpWhenAdvertisedIpMissingOrLoopback() {
        val raw = "BLINK_PEER_V1|52440|0|1|2|Laptop|127.0.0.1"
        val peer = LanDiscoveryClient.parseAnnouncePayload(raw, "10.0.0.15")

        assertNotNull(peer)
        peer!!
        assertEquals("10.0.0.15", peer.ip)
        assertFalse(peer.requireAuth)
        assertFalse(peer.sftpEnabled)
    }

    @Test
    fun rejectsMalformedOrUnrelatedPayloads() {
        assertNull(LanDiscoveryClient.parseAnnouncePayload("OTHER_PROTO|123", "192.168.1.5"))
        assertNull(LanDiscoveryClient.parseAnnouncePayload("BLINK_PEER_V1|52440|1", "192.168.1.5"))
        assertNull(LanDiscoveryClient.parseAnnouncePayload("BLINK_PEER_V1|99999|1|1|1|PC|192.168.1.5", "192.168.1.5"))
        assertNull(LanDiscoveryClient.parseAnnouncePayload("BLINK_PEER_V1|52440|1|1|1|PC|127.0.0.1", "127.0.0.1"))
    }

    @Test
    fun definesThreeFallbackDiscoveryPortsWithPrimaryFirst() {
        assertEquals(listOf(52441, 52451, 52461), LanDiscoveryClient.DISCOVERY_PORTS.toList())
        assertEquals(52441, LanDiscoveryClient.DISCOVERY_PORT)
    }
}
