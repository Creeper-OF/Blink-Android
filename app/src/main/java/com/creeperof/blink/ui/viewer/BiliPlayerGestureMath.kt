package com.creeperof.blink.ui.viewer

import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

enum class BiliGestureMode {
    NONE,
    BRIGHTNESS,
    VOLUME,
    FINE_SEEK
}

data class FineSeekCalcResult(
    val targetPositionMs: Long,
    val deltaSeconds: Long,
    val isCancelledBySwipeUp: Boolean
)

/**
 * Pure-Kotlin Bilibili-style mobile/VR player gesture & buffered progress bar math (`v0.9.9`):
 *
 * 1. **Fine Horizontal Swipe Seek (`9.dp = 1 second`)**:
 *    - Completely decoupled from total video duration and container percentage width!
 *    - Every `9.dp` of horizontal finger travel after touch-slop advances or rewinds by `1 second`
 *      (quantized to `1_000ms` whole-second steps), giving identical muscle memory on a 2-minute clip
 *      and a 3-hour movie across portrait, landscape, tablet, and VR viewports.
 *    - Lifting the finger upward by `>= 56.dp` above the initial touch-down Y engages **Swipe-Up Cancel**
 *      (`isCancelledBySwipeUp = true`), allowing the user to release without flushing ExoPlayer's RAM buffer.
 * 2. **System Edge Gesture Guard (`20.dp` horizontal / `24.dp` vertical)**:
 *    - Ignores drags originating inside Android's back-gesture side edges or top/bottom system bar zones.
 * 3. **Three-Layer Buffered Progress Fractions**:
 *    - Computes clamped `[0f, 1f]` `playedFraction` and `bufferedFraction` so the gray-white
 *      semi-transparent secondary buffer track faithfully shows real-time RAM buffer headway even while scrubbing.
 */
object BiliPlayerGestureMath {

    const val HORIZONTAL_SEEK_DP_PER_SECOND = 9f
    const val SWIPE_UP_CANCEL_THRESHOLD_DP = 56f
    const val EDGE_GUARD_HORIZONTAL_DP = 20f
    const val EDGE_GUARD_VERTICAL_DP = 24f
    const val GESTURE_TOUCH_SLOP_DP = 10f
    const val DIRECTION_LOCK_RATIO = 1.25f

    /**
     * Returns `true` if the initial touch-down point `(startX, startY)` falls inside the safe interior
     * of the player viewport (outside Android's side-back and top/bottom system gesture zones).
     */
    fun isInsideSafeGestureZone(
        startX: Float,
        startY: Float,
        containerWidthPx: Int,
        containerHeightPx: Int,
        density: Float
    ): Boolean {
        if (containerWidthPx <= 0 || containerHeightPx <= 0) return false
        val safeDensity = density.coerceAtLeast(0.5f)
        val guardX = EDGE_GUARD_HORIZONTAL_DP * safeDensity
        val guardY = EDGE_GUARD_VERTICAL_DP * safeDensity
        // If viewport is unusually tiny, avoid locking out the whole surface
        if (containerWidthPx <= guardX * 3f || containerHeightPx <= guardY * 3f) return true
        return startX in guardX..(containerWidthPx - guardX) &&
            startY in guardY..(containerHeightPx - guardY)
    }

    /**
     * Classifies initial drag direction once finger displacement exceeds `GESTURE_TOUCH_SLOP_DP`.
     */
    fun classifyDragGesture(
        startX: Float,
        dx: Float,
        dy: Float,
        containerWidthPx: Int,
        density: Float
    ): BiliGestureMode {
        if (containerWidthPx <= 0) return BiliGestureMode.NONE
        val slopPx = GESTURE_TOUCH_SLOP_DP * density.coerceAtLeast(0.5f)
        val absDx = abs(dx)
        val absDy = abs(dy)
        return when {
            absDx > slopPx && absDx > absDy * DIRECTION_LOCK_RATIO -> BiliGestureMode.FINE_SEEK
            absDy > slopPx && absDy > absDx * DIRECTION_LOCK_RATIO -> {
                if (startX < containerWidthPx / 2f) BiliGestureMode.BRIGHTNESS else BiliGestureMode.VOLUME
            }
            else -> BiliGestureMode.NONE
        }
    }

    /**
     * Computes fine-grained second-stepped target position (`9.dp = 1s`) and swipe-up cancellation state.
     */
    fun computeFineSeek(
        startPositionMs: Long,
        durationMs: Long,
        dxPx: Float,
        dyPx: Float,
        density: Float,
        dpPerSecond: Float = HORIZONTAL_SEEK_DP_PER_SECOND
    ): FineSeekCalcResult {
        val safeDensity = density.coerceAtLeast(0.5f)
        val slopPx = GESTURE_TOUCH_SLOP_DP * safeDensity
        val effectiveDx = when {
            dxPx > slopPx -> dxPx - slopPx
            dxPx < -slopPx -> dxPx + slopPx
            else -> 0f
        }
        val pxPerSecond = (dpPerSecond * safeDensity).coerceAtLeast(1f)
        val rawDeltaSec = (effectiveDx / pxPerSecond).roundToLong()

        val safeStart = startPositionMs.coerceAtLeast(0L)
        val safeDuration = durationMs.coerceAtLeast(0L)
        val unclampedTarget = safeStart + rawDeltaSec * 1_000L
        val targetMs = if (safeDuration > 0L) {
            unclampedTarget.coerceIn(0L, safeDuration)
        } else {
            unclampedTarget.coerceAtLeast(0L)
        }
        val effectiveDeltaSec = ((targetMs - safeStart) / 1_000.0).roundToLong()
        val cancelPx = SWIPE_UP_CANCEL_THRESHOLD_DP * safeDensity
        val cancelled = (-dyPx) >= cancelPx

        return FineSeekCalcResult(
            targetPositionMs = targetMs,
            deltaSeconds = effectiveDeltaSec,
            isCancelledBySwipeUp = cancelled
        )
    }

    /**
     * Computes normalized `[0f, 1f]` `(playedFraction, bufferedFraction)` for the 3-layer seekbar:
     * - `playedFraction` reflects `displayPositionMs` (either live playback or active scrub preview).
     * - `bufferedFraction` reflects `maxOf(bufferedPositionMs, livePlaybackPositionMs)` so scrubbing
     *   ahead/behind lets the user visually see whether their target lies inside the gray-white buffer!
     */
    fun computeProgressAndBufferFractions(
        displayPositionMs: Long,
        livePlaybackPositionMs: Long,
        bufferedPositionMs: Long,
        durationMs: Long
    ): Pair<Float, Float> {
        if (durationMs <= 0L) return 0f to 0f
        val durF = durationMs.toFloat()
        val played = (displayPositionMs.coerceIn(0L, durationMs).toFloat() / durF).coerceIn(0f, 1f)
        val effectiveBufferedMs = maxOf(bufferedPositionMs, livePlaybackPositionMs.coerceAtLeast(0L))
            .coerceIn(0L, durationMs)
        val buffered = (effectiveBufferedMs.toFloat() / durF).coerceIn(0f, 1f)
        return played to buffered
    }

    /**
     * Symmetric floating-point volume gesture mapping returning `(streamVolumeIndex, displayPercent)`.
     */
    fun computeVolumeStep(
        startVolume: Float,
        dyPx: Float,
        containerHeightPx: Int,
        maxVolume: Int
    ): Pair<Int, Int> {
        val safeMax = maxVolume.coerceAtLeast(1)
        val spanPx = (containerHeightPx * 0.65f).coerceAtLeast(1f)
        val delta = (-dyPx / spanPx) * safeMax.toFloat()
        val exact = (startVolume + delta).coerceIn(0f, safeMax.toFloat())
        val streamIdx = exact.roundToInt().coerceIn(0, safeMax)
        val pct = ((exact / safeMax.toFloat()) * 100f).roundToInt().coerceIn(0, 100)
        return streamIdx to pct
    }

    /**
     * Brightness gesture mapping returning `(windowBrightnessFloat, displayPercent)`.
     */
    fun computeBrightnessStep(
        startBrightness: Float,
        dyPx: Float,
        containerHeightPx: Int
    ): Pair<Float, Int> {
        val spanPx = (containerHeightPx * 0.65f).coerceAtLeast(1f)
        val delta = -dyPx / spanPx
        val next = (startBrightness + delta).coerceIn(0.02f, 1.0f)
        val pct = (next * 100f).roundToInt().coerceIn(2, 100)
        return next to pct
    }
}
