@file:OptIn(
    ExperimentalMaterial3Api::class,
    ExperimentalMaterial3ExpressiveApi::class,
    ExperimentalFoundationApi::class
)

package com.kerneldroid.karchiver.presentation.browser


import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridItemInfo
import androidx.compose.foundation.lazy.grid.LazyGridLayoutInfo
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/**
 * Requires intentional finger movement in root/window coordinates past [touchSlopPx]
 * after long-press triggers selection mode, so layout shifts beneath a stationary finger
 * (such as collapsing breadcrumbs/top bar) do not select adjacent items.
 */
internal class DragSelectGate(private val touchSlopPx: Float) {
    private var origin: Offset? = null
    var isActive: Boolean = false
        private set

    fun recordPreTracking(rootPosition: Offset) {
        origin = rootPosition
    }

    fun onTrackingMove(rootPosition: Offset): Boolean {
        if (isActive) return true
        val start = origin ?: rootPosition.also { origin = it }
        if ((rootPosition - start).getDistance() >= touchSlopPx) {
            isActive = true
        }
        return isActive
    }
}

private fun LazyListLayoutInfo.itemIndexAtY(y: Float): Int? {
    val py = y.roundToInt()
    return visibleItemsInfo.lastOrNull { it.offset <= py }?.index
}

private fun LazyGridLayoutInfo.itemIndexAt(x: Float, y: Float): Int? {
    val px = x.roundToInt()
    val py = y.roundToInt()
    val row = visibleItemsInfo.lastOrNull {
        it.row != LazyGridItemInfo.UnknownRow && it.offset.y <= py
    } ?: return null
    val rowTop = row.offset.y
    return visibleItemsInfo.asSequence()
        .filter { it.offset.y == rowTop && it.offset.x <= px }
        .maxByOrNull { it.offset.x }
        ?.index
}

internal fun Modifier.dragSelectList(
    listState: LazyListState,
    layoutCoords: State<LayoutCoordinates?>,
    longPressTick: State<Int>,
    anchorIndex: State<Int>,
    baseSelection: State<Set<String>>,
    pathForIndex: State<(Int) -> String?>,
    onSelectionChange: State<(Set<String>) -> Unit>
): Modifier = pointerInput(listState) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val tickAtDown = longPressTick.value
        val gate = DragSelectGate(viewConfiguration.touchSlop)
        fun toRoot(local: Offset): Offset {
            val c = layoutCoords.value
            return if (c != null && c.isAttached) c.localToRoot(local) else local
        }
        gate.recordPreTracking(toRoot(down.position))
        var tracking = false
        var lastLo = -1
        var lastHi = -1
        var lastEmitted: Set<String>? = null
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            val change = event.changes.firstOrNull { it.id == down.id } ?: break
            if (!change.pressed) {
                if (tracking) event.changes.forEach { it.consume() }
                break
            }
            if (!tracking) {
                if (longPressTick.value != tickAtDown) {
                    tracking = true
                } else {
                    gate.recordPreTracking(toRoot(change.position))
                    continue
                }
            }
            event.changes.forEach { it.consume() }
            if (!gate.onTrackingMove(toRoot(change.position))) continue
            val y = change.position.y
            val edge = 56.dp.toPx()
            val scrollDelta = when {
                y < edge -> y - edge
                y > size.height - edge -> y - (size.height - edge)
                else -> 0f
            }
            if (scrollDelta != 0f) listState.dispatchRawDelta(scrollDelta * 0.5f)
            val idx = listState.layoutInfo.itemIndexAtY(y) ?: continue
            val lo = minOf(anchorIndex.value, idx)
            val hi = maxOf(anchorIndex.value, idx)
            if (lo == lastLo && hi == lastHi) continue
            lastLo = lo
            lastHi = hi
            val paths = baseSelection.value + (lo..hi).mapNotNull(pathForIndex.value)
            if (paths != lastEmitted) {
                lastEmitted = paths
                onSelectionChange.value(paths)
            }
        }
    }
}

internal fun Modifier.dragSelectGrid(
    gridState: LazyGridState,
    layoutCoords: State<LayoutCoordinates?>,
    longPressTick: State<Int>,
    anchorIndex: State<Int>,
    baseSelection: State<Set<String>>,
    pathForIndex: State<(Int) -> String?>,
    onSelectionChange: State<(Set<String>) -> Unit>
): Modifier = pointerInput(gridState) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val tickAtDown = longPressTick.value
        val gate = DragSelectGate(viewConfiguration.touchSlop)
        fun toRoot(local: Offset): Offset {
            val c = layoutCoords.value
            return if (c != null && c.isAttached) c.localToRoot(local) else local
        }
        gate.recordPreTracking(toRoot(down.position))
        var tracking = false
        var lastLo = -1
        var lastHi = -1
        var lastEmitted: Set<String>? = null
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            val change = event.changes.firstOrNull { it.id == down.id } ?: break
            if (!change.pressed) {
                if (tracking) event.changes.forEach { it.consume() }
                break
            }
            if (!tracking) {
                if (longPressTick.value != tickAtDown) {
                    tracking = true
                } else {
                    gate.recordPreTracking(toRoot(change.position))
                    continue
                }
            }
            event.changes.forEach { it.consume() }
            if (!gate.onTrackingMove(toRoot(change.position))) continue
            val x = change.position.x
            val y = change.position.y
            val edge = 56.dp.toPx()
            val scrollDelta = when {
                y < edge -> y - edge
                y > size.height - edge -> y - (size.height - edge)
                else -> 0f
            }
            if (scrollDelta != 0f) gridState.dispatchRawDelta(scrollDelta * 0.5f)
            val idx = gridState.layoutInfo.itemIndexAt(x, y) ?: continue
            val lo = minOf(anchorIndex.value, idx)
            val hi = maxOf(anchorIndex.value, idx)
            if (lo == lastLo && hi == lastHi) continue
            lastLo = lo
            lastHi = hi
            val paths = baseSelection.value + (lo..hi).mapNotNull(pathForIndex.value)
            if (paths != lastEmitted) {
                lastEmitted = paths
                onSelectionChange.value(paths)
            }
        }
    }
}
