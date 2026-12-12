package com.creeperof.blink.protocol

import com.creeperof.blink.service.ClipboardFloatingBallManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipboardFloatingBallAndManualPushTest {

    @Test
    fun floatingBall_isStrictlyOnDemandAndRequiresAllThreeConditions() {
        // Default state (userToggleEnabled = false) must NEVER display floating ball even when
        // clipboard sync is running and overlay permission is already granted.
        assertFalse(
            ClipboardFloatingBallManager.shouldDisplayFloatingBall(
                clipboardSyncRunning = true,
                userToggleEnabled = false,
                overlayPermissionGranted = true
            )
        )

        val bools = listOf(false, true)
        for (running in bools) {
            for (enabled in bools) {
                for (permission in bools) {
                    val expected = running && enabled && permission
                    assertEquals(
                        "running=$running, enabled=$enabled, permission=$permission",
                        expected,
                        ClipboardFloatingBallManager.shouldDisplayFloatingBall(
                            clipboardSyncRunning = running,
                            userToggleEnabled = enabled,
                            overlayPermissionGranted = permission
                        )
                    )
                }
            }
        }
    }

    @Test
    fun stormGuard_forceManualAllowsExplicitCapsuleRepushAfterCooldown() {
        val guard = ClipboardStormGuard("android-dev-01")
        val first = guard.shouldBroadcastLocal("hello-pc", nowMs = 1_000L)
        assertNotNull(first)
        assertEquals(1L, first!!.first)

        // Automatic background listener must still suppress identical hash
        assertNull(guard.shouldBroadcastLocal("hello-pc", nowMs = 2_000L, forceManual = false))

        // Explicit user tap on floating capsule (forceManual = true) succeeds after 250ms cooldown
        val manualRepush = guard.shouldBroadcastLocal("hello-pc", nowMs = 2_000L, forceManual = true)
        assertNotNull(manualRepush)
        assertEquals(2L, manualRepush!!.first)

        // Rapid double-tap within 250ms cooldown is still debounced
        assertNull(guard.shouldBroadcastLocal("hello-pc", nowMs = 2_120L, forceManual = true))

        // After 250ms cooldown passes, manual tap can push again
        val third = guard.shouldBroadcastLocal("hello-pc", nowMs = 2_300L, forceManual = true)
        assertNotNull(third)
        assertEquals(3L, third!!.first)
    }

    @Test
    fun stormGuard_forceManualImageAllowsExplicitCapsuleDropRepushAfterCooldown() {
        val guard = ClipboardStormGuard("android-dev-01")
        val rawPng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3, 4)
        val digest = ByteArray(ClipboardSyncProtocol.IMAGE_DIGEST_BYTES) { 0x80.toByte() }

        val first = guard.shouldBroadcastLocalImage(rawPng, digest, nowMs = 5_000L, forceManual = false)
        assertNotNull(first)
        assertEquals(1L, first!!.first)

        // Automatic background path blocks duplicate digest/hash
        assertNull(guard.shouldBroadcastLocalImage(rawPng, digest, nowMs = 6_000L, forceManual = false))

        // Explicit manual drag-drop or capsule tap re-pushes with incremented sequence
        val manual = guard.shouldBroadcastLocalImage(rawPng, digest, nowMs = 6_000L, forceManual = true)
        assertNotNull(manual)
        assertTrue(manual!!.first > first.first)
    }
}
