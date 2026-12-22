package com.creeperof.blink

import com.creeperof.blink.ui.viewer.BiliGestureMode
import com.creeperof.blink.ui.viewer.BiliPlayerGestureMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class V099BiliPlayerGestureAndBufferTest {

    @Test
    fun `fine horizontal swipe steps in whole seconds at 9dp per second regardless of total video duration`() {
        val density = 3.0f // 1 dp = 3 px -> slop = 30 px, 9 dp = 27 px per second

        // Move right by slop (30px) + 15 * 27px (+15 seconds) on a 3-minute short clip (180_000 ms)
        val dxPlus15s = 30f + 15f * 27f
        val shortClip = BiliPlayerGestureMath.computeFineSeek(
            startPositionMs = 40_000L,
            durationMs = 180_000L,
            dxPx = dxPlus15s,
            dyPx = 0f,
            density = density
        )
        assertEquals(15L, shortClip.deltaSeconds)
        assertEquals(55_000L, shortClip.targetPositionMs)
        assertFalse(shortClip.isCancelledBySwipeUp)

        // Exact same finger travel on a 3-hour movie (10_800_000 ms) yields THE EXACT SAME +15s step!
        val threeHourMovie = BiliPlayerGestureMath.computeFineSeek(
            startPositionMs = 3_600_000L,
            durationMs = 10_800_000L,
            dxPx = dxPlus15s,
            dyPx = 0f,
            density = density
        )
        assertEquals(15L, threeHourMovie.deltaSeconds)
        assertEquals(3_615_000L, threeHourMovie.targetPositionMs)
        assertFalse(threeHourMovie.isCancelledBySwipeUp)

        // Move left by slop (30px) + 7 * 27px (-7 seconds) and verify clamping at 0ms
        val dxMinus7s = -(30f + 7f * 27f)
        val rewindClamped = BiliPlayerGestureMath.computeFineSeek(
            startPositionMs = 4_000L,
            durationMs = 600_000L,
            dxPx = dxMinus7s,
            dyPx = 0f,
            density = density
        )
        assertEquals(0L, rewindClamped.targetPositionMs)
        assertEquals(-4L, rewindClamped.deltaSeconds)
    }

    @Test
    fun `swipe up 56dp cancels fine seek and dropping back below threshold resumes seek`() {
        val density = 2.5f // 56 dp = 140 px
        val dx = 25f + 10f * (9f * density) // +10s

        // Upward lift of 120px (< 140px threshold) -> NOT cancelled
        val active = BiliPlayerGestureMath.computeFineSeek(
            startPositionMs = 20_000L,
            durationMs = 300_000L,
            dxPx = dx,
            dyPx = -120f,
            density = density
        )
        assertFalse(active.isCancelledBySwipeUp)
        assertEquals(30_000L, active.targetPositionMs)

        // Upward lift of 145px (>= 140px / 56dp threshold) -> CANCELLED!
        val cancelled = BiliPlayerGestureMath.computeFineSeek(
            startPositionMs = 20_000L,
            durationMs = 300_000L,
            dxPx = dx,
            dyPx = -145f,
            density = density
        )
        assertTrue(cancelled.isCancelledBySwipeUp)

        // Downward movement (+150px) -> NOT cancelled
        val downward = BiliPlayerGestureMath.computeFineSeek(
            startPositionMs = 20_000L,
            durationMs = 300_000L,
            dxPx = dx,
            dyPx = 150f,
            density = density
        )
        assertFalse(downward.isCancelledBySwipeUp)
    }

    @Test
    fun `system edge guard blocks Android back-swipe edges while allowing left brightness and right volume`() {
        val density = 3.0f // horizontal guard = 60px (20dp), vertical guard = 72px (24dp)
        val width = 2400
        val height = 1080

        // Left system back-swipe edge (x = 24px < 60px) -> blocked!
        assertFalse(BiliPlayerGestureMath.isInsideSafeGestureZone(24f, 540f, width, height, density))
        // Right system back-swipe edge (x = 2365px > 2340px) -> blocked!
        assertFalse(BiliPlayerGestureMath.isInsideSafeGestureZone(2365f, 540f, width, height, density))
        // Top status bar pull-down (y = 40px < 72px) -> blocked!
        assertFalse(BiliPlayerGestureMath.isInsideSafeGestureZone(1200f, 40f, width, height, density))

        // Interior left half -> allowed & classified as BRIGHTNESS on vertical drag
        assertTrue(BiliPlayerGestureMath.isInsideSafeGestureZone(400f, 540f, width, height, density))
        assertEquals(
            BiliGestureMode.BRIGHTNESS,
            BiliPlayerGestureMath.classifyDragGesture(startX = 400f, dx = 5f, dy = -80f, containerWidthPx = width, density = density)
        )

        // Interior right half -> allowed & classified as VOLUME on vertical drag
        assertTrue(BiliPlayerGestureMath.isInsideSafeGestureZone(1900f, 540f, width, height, density))
        assertEquals(
            BiliGestureMode.VOLUME,
            BiliPlayerGestureMath.classifyDragGesture(startX = 1900f, dx = -8f, dy = 85f, containerWidthPx = width, density = density)
        )

        // Horizontal drag on EITHER side -> classified as FINE_SEEK
        assertEquals(
            BiliGestureMode.FINE_SEEK,
            BiliPlayerGestureMath.classifyDragGesture(startX = 350f, dx = 75f, dy = 10f, containerWidthPx = width, density = density)
        )
        assertEquals(
            BiliGestureMode.FINE_SEEK,
            BiliPlayerGestureMath.classifyDragGesture(startX = 2050f, dx = -75f, dy = 12f, containerWidthPx = width, density = density)
        )
    }

    @Test
    fun `three-layer buffered progress fractions keep true buffered headway independent of scrub preview`() {
        // Video is 100s long, currently playing at 20s, RAM buffered up to 45s
        val (playedNormal, bufNormal) = BiliPlayerGestureMath.computeProgressAndBufferFractions(
            displayPositionMs = 20_000L,
            livePlaybackPositionMs = 20_000L,
            bufferedPositionMs = 45_000L,
            durationMs = 100_000L
        )
        assertEquals(0.20f, playedNormal, 0.0001f)
        assertEquals(0.45f, bufNormal, 0.0001f)

        // User scrubs preview forward to 70s (beyond 45s buffer): played preview moves to 0.70,
        // while gray-white buffered bar honestly stays at 0.45 so user sees 70s is unbuffered!
        val (playedScrubAhead, bufScrubAhead) = BiliPlayerGestureMath.computeProgressAndBufferFractions(
            displayPositionMs = 70_000L,
            livePlaybackPositionMs = 20_000L,
            bufferedPositionMs = 45_000L,
            durationMs = 100_000L
        )
        assertEquals(0.70f, playedScrubAhead, 0.0001f)
        assertEquals(0.45f, bufScrubAhead, 0.0001f)

        // Zero/unknown duration safety
        val (pZero, bZero) = BiliPlayerGestureMath.computeProgressAndBufferFractions(1_000L, 1_000L, 5_000L, 0L)
        assertEquals(0f, pZero, 0.0001f)
        assertEquals(0f, bZero, 0.0001f)
    }

    @Test
    fun `symmetric floating-point volume and brightness mapping respond smoothly in both directions`() {
        val height = 1000 // span = 650px
        val maxVol = 15

        // Upward drag by half span (-325px) from volume 7 -> +7.5 -> rounds to 15 (97%~100%)
        val (upIdx, upPct) = BiliPlayerGestureMath.computeVolumeStep(7f, -325f, height, maxVol)
        assertEquals(15, upIdx)
        assertTrue(upPct in 96..100)

        // Tiny downward drag (+15px -> -0.34 vol) from volume 7 stays at 7 instead of truncating prematurely to 6!
        val (tinyDownIdx, _) = BiliPlayerGestureMath.computeVolumeStep(7f, 15f, height, maxVol)
        assertEquals(7, tinyDownIdx)

        // Brightness clamps safely between 2% (0.02f) and 100% (1.0f)
        val (minBright, minPct) = BiliPlayerGestureMath.computeBrightnessStep(0.3f, 800f, height)
        assertEquals(0.02f, minBright, 0.0001f)
        assertEquals(2, minPct)
    }
}
