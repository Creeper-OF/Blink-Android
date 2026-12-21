package com.creeperof.blink

import com.creeperof.blink.protocol.ClipboardPeer
import com.creeperof.blink.service.BlinkResidentService
import com.creeperof.blink.service.ClipboardSyncManager
import com.creeperof.blink.service.ClipboardSyncService
import com.creeperof.blink.service.ClipboardSyncState
import com.creeperof.blink.service.PhoneShareService
import com.creeperof.blink.service.TransferForegroundService
import com.creeperof.blink.service.TransferNotificationThrottle
import com.creeperof.blink.ui.viewer.VideoPlaybackCoordinator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class V096VrNotificationAndWifiLockTest {

    @Test
    fun steadyStateHeartbeats_3040Packets_triggerZeroRedundantPeerPublications() {
        val peersMap = LinkedHashMap<String, ClipboardPeer>()
        var publishCount = 0

        // Initial discovery of 2 LAN peers (PC + Phone)
        val pcInitial = ClipboardPeer("pc-001", "Creeper-PC", "10.0.0.101", 52442, 1_000L)
        val phoneInitial = ClipboardPeer("ph-002", "Snapdragon8Elite", "10.0.0.108", 52442, 1_050L)

        if (ClipboardSyncManager.upsertPeerAndCheckMetadataChanged(peersMap, pcInitial)) publishCount++
        if (ClipboardSyncManager.upsertPeerAndCheckMetadataChanged(peersMap, phoneInitial)) publishCount++
        assertEquals(2, publishCount)

        // Simulate 3,040 steady-state HELLO / ACK packets over 17 minutes (only lastSeenMs advances)
        for (i in 1..3040) {
            val peer = if (i % 2 == 0) {
                pcInitial.copy(lastSeenMs = 1_000L + i * 330L)
            } else {
                phoneInitial.copy(lastSeenMs = 1_050L + i * 330L)
            }
            if (ClipboardSyncManager.upsertPeerAndCheckMetadataChanged(peersMap, peer)) {
                publishCount++
            }
        }
        // Zero redundant publications during all 3,040 steady-state heartbeats!
        assertEquals(2, publishCount)
        assertEquals(1_000L + 3040 * 330L, peersMap["pc-001"]?.lastSeenMs)

        // If PC IP or deviceName genuinely changes, metadataChanged immediately fires
        val pcRenamed = pcInitial.copy(ip = "10.0.0.102", lastSeenMs = 2_000_000L)
        assertTrue(ClipboardSyncManager.upsertPeerAndCheckMetadataChanged(peersMap, pcRenamed))
    }

    @Test
    fun clipboardOngoingNotificationSignature_ignoresHistoryAndTracksVisibleChangesOnly() {
        val peerA = ClipboardPeer("pc-001", "Creeper-PC", "10.0.0.101", 52442, 1_000L)
        val peerAUpdatedSeen = peerA.copy(lastSeenMs = 99_000L)

        val st1 = ClipboardSyncState(isRunning = true, port = 52442, onlinePeers = listOf(peerA))
        val st2 = ClipboardSyncState(isRunning = true, port = 52442, onlinePeers = listOf(peerAUpdatedSeen))
        assertEquals(
            ClipboardSyncService.computeOngoingSignature(st1),
            ClipboardSyncService.computeOngoingSignature(st2)
        )

        // Peer count change or new incoming image immediately alters the signature
        val stTwoPeers = st2.copy(
            onlinePeers = listOf(peerAUpdatedSeen, ClipboardPeer("ph-002", "Phone", "10.0.0.108", 52442, 99_000L))
        )
        assertNotEquals(
            ClipboardSyncService.computeOngoingSignature(st1),
            ClipboardSyncService.computeOngoingSignature(stTwoPeers)
        )

        val stWithImg = stTwoPeers.copy(
            latestReceivedImagePath = "/cache/clip_01.png",
            latestReceivedImageSender = "Creeper-PC",
            latestReceivedImageDims = "1920×1080"
        )
        assertNotEquals(
            ClipboardSyncService.computeOngoingSignature(stTwoPeers),
            ClipboardSyncService.computeOngoingSignature(stWithImg)
        )
    }

    @Test
    fun transferNotificationThrottle_limits60MbpsChunkCallbacksTo2HzAndDeduplicatesPct() {
        var lastTitle: String? = null
        var lastPct = -1
        var lastIndet = true
        var lastAt = 0L
        var notifyCalls = 0

        // Simulate 10 seconds at 30 callbacks/sec (300 callbacks, progressing 0% -> 100%)
        for (step in 0..300) {
            val nowMs = step * 33L // ~30 Hz
            val pct = (step * 100) / 300
            val title = "正在下载：4K_VR_Sample.mp4"
            if (TransferNotificationThrottle.shouldNotify(
                    prevTitle = lastTitle,
                    prevPct = lastPct,
                    prevIndeterminate = lastIndet,
                    prevAtMs = lastAt,
                    newTitle = title,
                    newPct = pct,
                    newIndeterminate = false,
                    nowMs = nowMs,
                    minIntervalMs = 500L
                )
            ) {
                notifyCalls++
                lastTitle = title
                lastPct = pct
                lastIndet = false
                lastAt = nowMs
            }
        }

        // Initial (0%) + ~19 throttled updates over 10s + final 100% <= 22 updates (down from 301!)
        assertTrue("Expected <= 23 notifications over 10s, got $notifyCalls", notifyCalls in 15..23)
        assertEquals(100, lastPct)

        // Repeating the exact same 100% even 5 seconds later must NOT re-notify
        assertFalse(
            TransferNotificationThrottle.shouldNotify(
                prevTitle = lastTitle,
                prevPct = lastPct,
                prevIndeterminate = lastIndet,
                prevAtMs = lastAt,
                newTitle = "正在下载：4K_VR_Sample.mp4",
                newPct = 100,
                newIndeterminate = false,
                nowMs = lastAt + 5_000L
            )
        )

        // Switching to the next queued file immediately notifies even within 50ms
        assertTrue(
            TransferNotificationThrottle.shouldNotify(
                prevTitle = lastTitle,
                prevPct = lastPct,
                prevIndeterminate = lastIndet,
                prevAtMs = lastAt,
                newTitle = "正在下载：Next_Episode.mkv",
                newPct = 0,
                newIndeterminate = false,
                nowMs = lastAt + 40L
            )
        )
    }

    @Test
    fun allForegroundServiceNotificationIds_areStrictlyDisjoint() {
        val ids = listOf(
            BlinkResidentService.NOTIFICATION_ID,
            PhoneShareService.NOTIFICATION_ID,
            ClipboardSyncService.NOTIFICATION_ID,
            TransferForegroundService.NOTIFICATION_ID
        )
        assertEquals("ForegroundService NOTIFICATION_IDs must not collide: $ids", ids.size, ids.toSet().size)
    }

    @Test
    fun videoPlaybackCoordinator_referenceCountingStaysBalanced() {
        while (VideoPlaybackCoordinator.isPlaybackActive) {
            VideoPlaybackCoordinator.onPlayerClosed()
        }
        assertEquals(0, VideoPlaybackCoordinator.activePlayerCount)

        VideoPlaybackCoordinator.onPlayerOpened(context = null)
        VideoPlaybackCoordinator.onPlayerOpened(context = null)
        assertTrue(VideoPlaybackCoordinator.isPlaybackActive)
        assertEquals(2, VideoPlaybackCoordinator.activePlayerCount)

        VideoPlaybackCoordinator.onPlayerClosed()
        assertTrue(VideoPlaybackCoordinator.isPlaybackActive)
        assertEquals(1, VideoPlaybackCoordinator.activePlayerCount)

        VideoPlaybackCoordinator.onPlayerClosed()
        assertFalse(VideoPlaybackCoordinator.isPlaybackActive)
        assertEquals(0, VideoPlaybackCoordinator.activePlayerCount)
    }
}
