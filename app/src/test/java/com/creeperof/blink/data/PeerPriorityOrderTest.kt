package com.creeperof.blink.data

import com.creeperof.blink.protocol.LanPeer
import com.creeperof.blink.protocol.RemoteProtocol
import org.junit.Assert.assertEquals
import org.junit.Test

class PeerPriorityOrderTest {

    @Test
    fun manualSftpAndWebDavRankAboveLanAddedHosts() {
        val lanPc = LanPeer(
            deviceName = "Office-PC",
            ip = "192.168.1.10",
            port = 52440,
            isManual = false,
            protocol = RemoteProtocol.WEBDAV
        )
        val manualSftp = LanPeer(
            deviceName = "My-VPS",
            ip = "10.0.0.2",
            port = 22,
            isManual = true,
            protocol = RemoteProtocol.SFTP
        )
        val manualWebDav = LanPeer(
            deviceName = "Home-NAS",
            ip = "192.168.1.20",
            port = 5005,
            isManual = true,
            protocol = RemoteProtocol.WEBDAV
        )

        // Add LAN host first, then manual SFTP & WebDAV -> manual storages must sit above LAN host!
        var list = SavedPeerStore.insertWithPriority(emptyList(), lanPc)
        list = SavedPeerStore.insertWithPriority(list, manualSftp)
        list = SavedPeerStore.insertWithPriority(list, manualWebDav)

        assertEquals(listOf("My-VPS", "Home-NAS", "Office-PC"), list.map { it.deviceName })
    }
}
