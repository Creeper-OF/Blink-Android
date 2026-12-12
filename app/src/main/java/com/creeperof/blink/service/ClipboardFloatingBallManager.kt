package com.creeperof.blink.service

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.ClipDescription
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.DragEvent
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.Toast
import com.creeperof.blink.data.AppSettingsStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * On-demand (`按需开启`) edge-docked mini floating capsule for Android 10–16 clipboard push:
 * - Default OFF (`AppSettingsStore.clipboardFloatingBallEnabled == false`); only shown when the
 *   user turns it ON and Clipboard Sync is running.
 * - Rests semi-transparently (`alpha = 0.52f`) on the left or right screen edge with
 *   `FLAG_NOT_FOCUSABLE`, never interfering with typing, IME, or system back gestures.
 * - On tap: temporarily removes `FLAG_NOT_FOCUSABLE` (with `FLAG_ALT_FOCUSABLE_IM` so the soft
 *   keyboard is untouched) for ~30ms to acquire true Window Focus, reads the current system
 *   clipboard (text or image URI), pushes it to connected PCs, and immediately restores
 *   `FLAG_NOT_FOCUSABLE`.
 * - Supports direct drag-and-drop (`View.OnDragListener`) of text or images from any app onto
 *   the capsule, free vertical/horizontal repositioning with animated edge snap, and stationary
 *   long-press to hide on the spot.
 */
object ClipboardFloatingBallManager {
    private const val IDLE_ALPHA = 0.52f
    private const val ACTIVE_ALPHA = 0.96f
    private const val IDLE_FADE_DELAY_MS = 2400L
    private const val LONG_PRESS_HIDE_MS = 720L

    private const val BASE_NON_FOCUSABLE_FLAGS =
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN

    private const val TRANSIENT_FOCUS_FLAGS =
        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val _isShowing = MutableStateFlow(false)
    val isShowing: StateFlow<Boolean> = _isShowing.asStateFlow()

    private var attachedView: EdgeCapsuleView? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    fun canDrawOverlays(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Settings.canDrawOverlays(context)
        } else {
            true
        }
    }

    fun openOverlayPermissionSettings(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        val direct = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:${context.packageName}")
        ).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (runCatching { context.startActivity(direct) }.isFailure) {
            val fallback = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(fallback) }
        }
    }

    /**
     * Pure predicate deciding whether the floating ball should be visible.
     */
    internal fun shouldDisplayFloatingBall(
        clipboardSyncRunning: Boolean,
        userToggleEnabled: Boolean,
        overlayPermissionGranted: Boolean
    ): Boolean {
        return clipboardSyncRunning && userToggleEnabled && overlayPermissionGranted
    }

    fun syncState(context: Context) {
        val appCtx = context.applicationContext
        val action = Runnable {
            val settings = AppSettingsStore(appCtx)
            val clipState = ClipboardSyncManager.state.value
            val shouldShow = shouldDisplayFloatingBall(
                clipboardSyncRunning = clipState.isRunning,
                userToggleEnabled = settings.clipboardFloatingBallEnabled,
                overlayPermissionGranted = canDrawOverlays(appCtx)
            )
            if (shouldShow) {
                showOrRefreshInternal(appCtx, onlinePeerCount = clipState.onlinePeers.size)
            } else {
                hideInternal(appCtx)
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action.run()
        } else {
            mainHandler.post(action)
        }
    }

    private fun showOrRefreshInternal(appCtx: Context, onlinePeerCount: Int) {
        val existing = attachedView
        if (existing != null) {
            existing.setOnlinePeerCount(onlinePeerCount)
            _isShowing.value = true
            return
        }
        val wm = appCtx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        val settings = AppSettingsStore(appCtx)
        val dm = appCtx.resources.displayMetrics
        val density = dm.density
        val ballW = (40f * density + 0.5f).toInt()
        val ballH = (38f * density + 0.5f).toInt()
        val screenW = dm.widthPixels.coerceAtLeast(ballW)
        val screenH = dm.heightPixels.coerceAtLeast(ballH * 3)
        val minY = (48f * density).toInt()
        val maxY = (screenH - ballH - (84f * density).toInt()).coerceAtLeast(minY)
        val sideRight = settings.clipboardFloatingBallSideRight
        val initialY = (minY + ((maxY - minY) * settings.clipboardFloatingBallYRatio)).toInt().coerceIn(minY, maxY)

        val params = WindowManager.LayoutParams(
            ballW,
            ballH,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            },
            BASE_NON_FOCUSABLE_FLAGS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = if (sideRight) (screenW - ballW) else 0
            y = initialY
        }

        val view = EdgeCapsuleView(
            appCtx = appCtx,
            wm = wm,
            params = params,
            initialSideRight = sideRight,
            initialPeerCount = onlinePeerCount
        )

        runCatching {
            wm.addView(view, params)
            attachedView = view
            layoutParams = params
            _isShowing.value = true
        }.onFailure {
            attachedView = null
            layoutParams = null
            _isShowing.value = false
        }
    }

    private fun hideInternal(appCtx: Context) {
        val view = attachedView
        attachedView = null
        layoutParams = null
        _isShowing.value = false
        if (view != null) {
            view.cleanupCallbacks()
            val wm = appCtx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            runCatching { wm?.removeViewImmediate(view) }
        }
    }

    private enum class FeedbackState {
        NORMAL,
        SUCCESS,
        WARN,
        DRAG_HOVER
    }

    @SuppressLint("ViewConstructor")
    private class EdgeCapsuleView(
        private val appCtx: Context,
        private val wm: WindowManager,
        private val params: WindowManager.LayoutParams,
        initialSideRight: Boolean,
        initialPeerCount: Int
    ) : View(appCtx) {

        private val density = resources.displayMetrics.density
        private val touchSlop = ViewConfiguration.get(appCtx).scaledTouchSlop
        private var dockedRight: Boolean = initialSideRight
        private var isDragging: Boolean = false
        private var onlinePeerCount: Int = initialPeerCount
        private var feedbackState: FeedbackState = FeedbackState.NORMAL
        private var snapAnimator: ValueAnimator? = null

        private val pendingFocusRead = AtomicBoolean(false)
        private var focusFallbackRunnable: Runnable? = null

        private val idleFadeRunnable = Runnable {
            if (!isDragging && feedbackState == FeedbackState.NORMAL && !pendingFocusRead.get()) {
                animate().alpha(IDLE_ALPHA).setDuration(260L).start()
            }
        }
        private val resetFeedbackRunnable = Runnable {
            feedbackState = FeedbackState.NORMAL
            invalidate()
            scheduleIdleFade()
        }

        private var downRawX = 0f
        private var downRawY = 0f
        private var startParamX = 0
        private var startParamY = 0
        private var movedBeyondSlop = false
        private var longPressConsumed = false

        private val longPressRunnable = Runnable {
            if (!movedBeyondSlop && !isDragging) {
                longPressConsumed = true
                AppSettingsStore(appCtx).clipboardFloatingBallEnabled = false
                Toast.makeText(appCtx, "已隐藏剪贴板悬浮球（可在 Blink 剪贴板同步中再次按需开启）", Toast.LENGTH_SHORT).show()
                syncState(appCtx)
            }
        }

        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.25f * density
        }
        private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.85f * density
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = Color.WHITE
        }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val capsulePath = Path()
        private val rectF = RectF()

        init {
            isFocusable = true
            isFocusableInTouchMode = true
            alpha = ACTIVE_ALPHA
            scheduleIdleFade()
            setupDragAndDropReceiver()
        }

        fun setOnlinePeerCount(count: Int) {
            if (onlinePeerCount != count) {
                onlinePeerCount = count
                invalidate()
            }
        }

        fun cleanupCallbacks() {
            snapAnimator?.cancel()
            removeCallbacks(idleFadeRunnable)
            removeCallbacks(resetFeedbackRunnable)
            removeCallbacks(longPressRunnable)
            focusFallbackRunnable?.let { removeCallbacks(it) }
        }

        private fun wakeAlpha() {
            removeCallbacks(idleFadeRunnable)
            animate().cancel()
            alpha = ACTIVE_ALPHA
        }

        private fun scheduleIdleFade() {
            removeCallbacks(idleFadeRunnable)
            postDelayed(idleFadeRunnable, IDLE_FADE_DELAY_MS)
        }

        override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
            super.onLayout(changed, left, top, right, bottom)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && width > 0 && height > 0) {
                systemGestureExclusionRects = listOf(Rect(0, 0, width, height))
            }
        }

        override fun onConfigurationChanged(newConfig: Configuration?) {
            super.onConfigurationChanged(newConfig)
            val settings = AppSettingsStore(appCtx)
            val dm = appCtx.resources.displayMetrics
            val screenW = dm.widthPixels.coerceAtLeast(params.width)
            val screenH = dm.heightPixels.coerceAtLeast(params.height * 3)
            val minY = (48f * density).toInt()
            val maxY = (screenH - params.height - (84f * density).toInt()).coerceAtLeast(minY)
            dockedRight = settings.clipboardFloatingBallSideRight
            params.x = if (dockedRight) (screenW - params.width) else 0
            params.y = (minY + ((maxY - minY) * settings.clipboardFloatingBallYRatio)).toInt().coerceIn(minY, maxY)
            runCatching { wm.updateViewLayout(this, params) }
            invalidate()
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    snapAnimator?.cancel()
                    wakeAlpha()
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startParamX = params.x
                    startParamY = params.y
                    movedBeyondSlop = false
                    longPressConsumed = false
                    postDelayed(longPressRunnable, LONG_PRESS_HIDE_MS)
                    return true
                }

                MotionEvent.ACTION_MOVE -> {
                    if (longPressConsumed) return true
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!movedBeyondSlop && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        movedBeyondSlop = true
                        isDragging = true
                        removeCallbacks(longPressRunnable)
                        invalidate()
                    }
                    if (movedBeyondSlop) {
                        val dm = appCtx.resources.displayMetrics
                        val maxX = (dm.widthPixels - width).coerceAtLeast(0)
                        val minY = (36f * density).toInt()
                        val maxY = (dm.heightPixels - height - (64f * density).toInt()).coerceAtLeast(minY)
                        params.x = (startParamX + dx.toInt()).coerceIn(0, maxX)
                        params.y = (startParamY + dy.toInt()).coerceIn(minY, maxY)
                        runCatching { wm.updateViewLayout(this, params) }
                    }
                    return true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    removeCallbacks(longPressRunnable)
                    if (longPressConsumed) return true
                    if (movedBeyondSlop) {
                        isDragging = false
                        snapToNearestEdgeAndPersist()
                    } else if (event.actionMasked == MotionEvent.ACTION_UP) {
                        triggerTransientFocusClipboardPush()
                    } else {
                        scheduleIdleFade()
                    }
                    return true
                }
            }
            return super.onTouchEvent(event)
        }

        private fun snapToNearestEdgeAndPersist() {
            val dm = appCtx.resources.displayMetrics
            val screenW = dm.widthPixels.coerceAtLeast(width)
            val screenH = dm.heightPixels.coerceAtLeast(height * 3)
            val minY = (48f * density).toInt()
            val maxY = (screenH - height - (84f * density).toInt()).coerceAtLeast(minY)

            val centerX = params.x + width / 2
            dockedRight = centerX >= screenW / 2
            val targetX = if (dockedRight) (screenW - width) else 0
            val clampedY = params.y.coerceIn(minY, maxY)
            params.y = clampedY

            val ratio = if (maxY > minY) {
                (clampedY - minY).toFloat() / (maxY - minY).toFloat()
            } else 0.38f
            val settings = AppSettingsStore(appCtx)
            settings.clipboardFloatingBallSideRight = dockedRight
            settings.clipboardFloatingBallYRatio = ratio

            val fromX = params.x
            if (fromX == targetX) {
                invalidate()
                scheduleIdleFade()
                return
            }
            snapAnimator = ValueAnimator.ofInt(fromX, targetX).apply {
                duration = 190L
                interpolator = DecelerateInterpolator()
                addUpdateListener { anim ->
                    params.x = anim.animatedValue as Int
                    runCatching { wm.updateViewLayout(this@EdgeCapsuleView, params) }
                }
                start()
            }
            invalidate()
            scheduleIdleFade()
        }

        /**
         * Temporarily switches the overlay window to focusable (`FLAG_ALT_FOCUSABLE_IM`) for ~30ms,
         * reads the system clipboard while Blink holds true Window Focus, pushes to online PCs,
         * and immediately restores `FLAG_NOT_FOCUSABLE`.
         */
        private fun triggerTransientFocusClipboardPush() {
            if (!pendingFocusRead.compareAndSet(false, true)) return
            wakeAlpha()
            params.flags = TRANSIENT_FOCUS_FLAGS
            runCatching {
                wm.updateViewLayout(this, params)
                requestFocus()
            }.onFailure {
                pendingFocusRead.set(false)
                restoreNonFocusable()
                return
            }

            if (hasWindowFocus()) {
                performFocusedClipboardReadAndRelease()
            } else {
                val fallback = Runnable {
                    if (pendingFocusRead.get()) {
                        performFocusedClipboardReadAndRelease()
                    }
                }
                focusFallbackRunnable = fallback
                postDelayed(fallback, 65L)
            }
        }

        override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
            super.onWindowFocusChanged(hasWindowFocus)
            if (hasWindowFocus && pendingFocusRead.get()) {
                performFocusedClipboardReadAndRelease()
            }
        }

        private fun performFocusedClipboardReadAndRelease() {
            if (!pendingFocusRead.compareAndSet(true, false)) return
            focusFallbackRunnable?.let { removeCallbacks(it) }
            focusFallbackRunnable = null

            try {
                ClipboardSyncManager.pushCurrentAndroidClipboard(appCtx) { ok, msg ->
                    showFeedback(if (ok) FeedbackState.SUCCESS else FeedbackState.WARN, msg)
                }
            } finally {
                // Immediately release Window Focus back to the underlying foreground app!
                restoreNonFocusable()
            }
        }

        private fun restoreNonFocusable() {
            if (params.flags != BASE_NON_FOCUSABLE_FLAGS) {
                params.flags = BASE_NON_FOCUSABLE_FLAGS
                runCatching { wm.updateViewLayout(this, params) }
            }
        }

        private fun setupDragAndDropReceiver() {
            setOnDragListener { _, event ->
                when (event.action) {
                    DragEvent.ACTION_DRAG_STARTED -> {
                        val desc = event.clipDescription
                        val supported = desc != null && (
                            desc.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN) ||
                                desc.hasMimeType(ClipDescription.MIMETYPE_TEXT_HTML) ||
                                desc.hasMimeType(ClipDescription.MIMETYPE_TEXT_URILIST) ||
                                desc.hasMimeType("image/*")
                            )
                        if (supported) {
                            wakeAlpha()
                            true
                        } else {
                            false
                        }
                    }

                    DragEvent.ACTION_DRAG_ENTERED -> {
                        feedbackState = FeedbackState.DRAG_HOVER
                        scaleX = 1.12f
                        scaleY = 1.12f
                        invalidate()
                        true
                    }

                    DragEvent.ACTION_DRAG_EXITED -> {
                        feedbackState = FeedbackState.NORMAL
                        scaleX = 1.0f
                        scaleY = 1.0f
                        invalidate()
                        true
                    }

                    DragEvent.ACTION_DROP -> {
                        scaleX = 1.0f
                        scaleY = 1.0f
                        val clip = event.clipData
                        if (clip != null && clip.itemCount > 0) {
                            ClipboardSyncManager.pushClipDataDirectly(appCtx, clip) { ok, msg ->
                                showFeedback(if (ok) FeedbackState.SUCCESS else FeedbackState.WARN, msg)
                            }
                        } else {
                            showFeedback(FeedbackState.WARN, "未识别到可发送的拖入内容")
                        }
                        true
                    }

                    DragEvent.ACTION_DRAG_ENDED -> {
                        scaleX = 1.0f
                        scaleY = 1.0f
                        if (feedbackState == FeedbackState.DRAG_HOVER) {
                            feedbackState = FeedbackState.NORMAL
                            invalidate()
                            scheduleIdleFade()
                        }
                        true
                    }

                    else -> true
                }
            }
        }

        private fun showFeedback(state: FeedbackState, toastMsg: String) {
            removeCallbacks(resetFeedbackRunnable)
            wakeAlpha()
            feedbackState = state
            invalidate()
            if (toastMsg.isNotBlank()) {
                Toast.makeText(appCtx, toastMsg, Toast.LENGTH_SHORT).show()
            }
            postDelayed(resetFeedbackRunnable, 950L)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return

            val inset = 1.2f * density
            rectF.set(inset, inset, w - inset, h - inset)
            val bigR = (h / 2f)
            val edgeR = 4f * density
            val radii = when {
                isDragging -> floatArrayOf(bigR, bigR, bigR, bigR, bigR, bigR, bigR, bigR)
                dockedRight -> floatArrayOf(bigR, bigR, edgeR, edgeR, edgeR, edgeR, bigR, bigR)
                else -> floatArrayOf(edgeR, edgeR, bigR, bigR, bigR, bigR, edgeR, edgeR)
            }

            bgPaint.color = when (feedbackState) {
                FeedbackState.SUCCESS -> Color.argb(236, 5, 150, 105) // Emerald
                FeedbackState.WARN -> Color.argb(236, 217, 119, 6)    // Amber
                FeedbackState.DRAG_HOVER -> Color.argb(242, 14, 165, 233) // Sky highlight
                FeedbackState.NORMAL -> Color.argb(218, 30, 41, 59)   // Crystal Slate
            }
            borderPaint.color = when (feedbackState) {
                FeedbackState.SUCCESS -> Color.argb(210, 110, 231, 183)
                FeedbackState.WARN -> Color.argb(210, 253, 230, 138)
                FeedbackState.DRAG_HOVER -> Color.argb(240, 125, 211, 252)
                FeedbackState.NORMAL -> Color.argb(135, 56, 189, 248)
            }

            capsulePath.reset()
            capsulePath.addRoundRect(rectF, radii, Path.Direction.CW)
            canvas.drawPath(capsulePath, bgPaint)
            canvas.drawPath(capsulePath, borderPaint)

            val cx = w / 2f + when {
                isDragging -> 0f
                dockedRight -> 1.2f * density
                else -> -1.2f * density
            }
            val cy = h / 2f

            if (feedbackState == FeedbackState.SUCCESS) {
                // Crisp checkmark icon
                val p = Path().apply {
                    moveTo(cx - 5.5f * density, cy + 0.5f * density)
                    lineTo(cx - 1.5f * density, cy + 4.5f * density)
                    lineTo(cx + 6.0f * density, cy - 4.2f * density)
                }
                canvas.drawPath(p, iconPaint)
            } else {
                // Crisp clipboard board + upward send arrow
                val bw = 11.5f * density
                val bh = 13.5f * density
                val boardRect = RectF(cx - bw / 2f, cy - bh / 2f + 1.2f * density, cx + bw / 2f, cy + bh / 2f + 1.2f * density)
                canvas.drawRoundRect(boardRect, 2.2f * density, 2.2f * density, iconPaint)
                // Top clip bar
                canvas.drawLine(
                    cx - 2.8f * density,
                    boardRect.top - 1.0f * density,
                    cx + 2.8f * density,
                    boardRect.top - 1.0f * density,
                    iconPaint
                )
                // Up-send arrow inside board
                canvas.drawLine(cx, cy + 4.0f * density, cx, cy - 1.8f * density, iconPaint)
                canvas.drawLine(cx - 2.6f * density, cy + 0.8f * density, cx, cy - 1.8f * density, iconPaint)
                canvas.drawLine(cx + 2.6f * density, cy + 0.8f * density, cx, cy - 1.8f * density, iconPaint)

                // Online peer indicator dot at bottom-right of icon
                dotPaint.color = if (onlinePeerCount > 0) {
                    Color.rgb(16, 185, 129) // Green = PC online
                } else {
                    Color.rgb(148, 163, 184) // Muted slate = waiting for peer
                }
                canvas.drawCircle(boardRect.right + 1.5f * density, boardRect.bottom - 0.5f * density, 2.6f * density, dotPaint)
            }
        }
    }
}
