package com.creeperof.blink.ui.components

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.staggeredgrid.LazyStaggeredGridState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Unified right-swipe drag-range-select with edge auto-scroll:
 * - Slide right on any item (dx > 28px & horizontal) to trigger continuous range selection.
 * - Drag up/down (or across grid cells) to select all items between anchor and finger.
 * - Hold near top/bottom 15% edge to smoothly auto-scroll while selecting.
 * - Preserves normal vertical scroll, single-tap multi-select, and long-press untouched.
 */
fun Modifier.dragRangeSelect(
    listState: LazyListState,
    itemKeys: List<String>,
    selectedKeys: Set<String>,
    enabled: Boolean,
    onSelectionChange: (Set<String>) -> Unit
): Modifier = dragRangeSelectCore(
    itemKeys = itemKeys,
    selectedKeys = selectedKeys,
    enabled = enabled,
    onSelectionChange = onSelectionChange,
    hitTestIndex = { pos ->
        listState.layoutInfo.visibleItemsInfo.firstOrNull { info ->
            pos.y >= info.offset && pos.y <= info.offset + info.size
        }?.index
    },
    viewportHeight = { listState.layoutInfo.viewportSize.height.toFloat() },
    scrollByPx = { delta -> listState.scrollBy(delta) }
)

fun Modifier.dragRangeSelect(
    gridState: LazyGridState,
    itemKeys: List<String>,
    selectedKeys: Set<String>,
    enabled: Boolean,
    onSelectionChange: (Set<String>) -> Unit
): Modifier = dragRangeSelectCore(
    itemKeys = itemKeys,
    selectedKeys = selectedKeys,
    enabled = enabled,
    onSelectionChange = onSelectionChange,
    hitTestIndex = { pos ->
        gridState.layoutInfo.visibleItemsInfo.firstOrNull { info ->
            pos.x >= info.offset.x && pos.x <= info.offset.x + info.size.width &&
                pos.y >= info.offset.y && pos.y <= info.offset.y + info.size.height
        }?.index
    },
    viewportHeight = { gridState.layoutInfo.viewportSize.height.toFloat() },
    scrollByPx = { delta -> gridState.scrollBy(delta) }
)

fun Modifier.dragRangeSelect(
    staggeredState: LazyStaggeredGridState,
    itemKeys: List<String>,
    selectedKeys: Set<String>,
    enabled: Boolean,
    onSelectionChange: (Set<String>) -> Unit
): Modifier = dragRangeSelectCore(
    itemKeys = itemKeys,
    selectedKeys = selectedKeys,
    enabled = enabled,
    onSelectionChange = onSelectionChange,
    hitTestIndex = { pos ->
        staggeredState.layoutInfo.visibleItemsInfo.firstOrNull { info ->
            pos.x >= info.offset.x && pos.x <= info.offset.x + info.size.width &&
                pos.y >= info.offset.y && pos.y <= info.offset.y + info.size.height
        }?.index
    },
    viewportHeight = { staggeredState.layoutInfo.viewportSize.height.toFloat() },
    scrollByPx = { delta -> staggeredState.scrollBy(delta) }
)

private fun Modifier.dragRangeSelectCore(
    itemKeys: List<String>,
    selectedKeys: Set<String>,
    enabled: Boolean,
    onSelectionChange: (Set<String>) -> Unit,
    hitTestIndex: (Offset) -> Int?,
    viewportHeight: () -> Float,
    scrollByPx: suspend (Float) -> Float
): Modifier = composed {
    val latestKeys by rememberUpdatedState(itemKeys)
    val latestSelected by rememberUpdatedState(selectedKeys)
    val latestEnabled by rememberUpdatedState(enabled)
    val latestOnChange by rememberUpdatedState(onSelectionChange)

    var isDragging by remember { mutableStateOf(false) }
    var anchorIndex by remember { mutableStateOf(-1) }
    var baseSelected by remember { mutableStateOf<Set<String>>(emptySet()) }
    var lastPos by remember { mutableStateOf(Offset.Zero) }
    var autoScrollDelta by remember { mutableFloatStateOf(0f) }

    fun applyRangeAt(pos: Offset) {
        val anchor = anchorIndex
        if (anchor < 0) return
        val cur = hitTestIndex(pos) ?: return
        val keys = latestKeys
        if (keys.isEmpty()) return
        val from = min(anchor, cur).coerceIn(0, keys.lastIndex)
        val to = max(anchor, cur).coerceIn(0, keys.lastIndex)
        val rangeSet = HashSet<String>(baseSelected.size + (to - from + 1))
        rangeSet.addAll(baseSelected)
        for (i in from..to) {
            rangeSet.add(keys[i])
        }
        latestOnChange(rangeSet)
    }

    fun computeAutoScroll(pos: Offset): Float {
        val h = viewportHeight()
        if (h <= 0f) return 0f
        val edgeZone = (h * 0.15f).coerceIn(72f, 200f)
        return when {
            pos.y > h - edgeZone -> {
                val ratio = ((pos.y - (h - edgeZone)) / edgeZone).coerceIn(0.15f, 1.5f)
                22f * ratio
            }
            pos.y < edgeZone -> {
                val ratio = ((edgeZone - pos.y) / edgeZone).coerceIn(0.15f, 1.5f)
                -22f * ratio
            }
            else -> 0f
        }
    }

    LaunchedEffect(isDragging) {
        while (isActive && isDragging) {
            val delta = autoScrollDelta
            if (delta != 0f) {
                scrollByPx(delta)
                applyRangeAt(lastPos)
            }
            delay(16L)
        }
    }

    pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            if (!latestEnabled || latestKeys.isEmpty()) return@awaitEachGesture

            val startPos = down.position
            var lockedDrag = false
            var abortedToScroll = false

            try {
                while (true) {
                    val event = awaitPointerEvent()
                    val pressed = event.changes.filter { it.pressed }
                    if (pressed.isEmpty()) break
                    // Multi-touch (e.g. pinch-to-zoom) cancels drag-select
                    if (pressed.size >= 2) break

                    val change = pressed.first()
                    val curPos = change.position
                    val dx = curPos.x - startPos.x
                    val dy = curPos.y - startPos.y

                    if (!lockedDrag && !abortedToScroll) {
                        if (dx > 28f && dx > abs(dy) * 1.2f) {
                            val idx = hitTestIndex(startPos)
                            if (idx != null && idx in latestKeys.indices) {
                                lockedDrag = true
                                anchorIndex = idx
                                baseSelected = latestSelected
                                lastPos = curPos
                                isDragging = true
                                applyRangeAt(curPos)
                                autoScrollDelta = computeAutoScroll(curPos)
                                change.consume()
                            } else {
                                abortedToScroll = true
                            }
                        } else if (abs(dy) > 28f || dx < -28f) {
                            abortedToScroll = true
                        }
                    } else if (lockedDrag) {
                        lastPos = curPos
                        applyRangeAt(curPos)
                        autoScrollDelta = computeAutoScroll(curPos)
                        change.consume()
                    }
                }
            } finally {
                isDragging = false
                autoScrollDelta = 0f
                anchorIndex = -1
            }
        }
    }
}
