package com.kerneldroid.karchiver.presentation.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.kerneldroid.karchiver.ui.theme.LocalMicroAnimationsEnabled
import kotlin.math.abs
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private val DragSlop = 6.dp
internal val DrawerLongPressZoneWidth = 128.dp

private data class DrawerDragSession(
    val token: Any = Any(),
    val keys: List<Any>,
    val from: Int,
    val offset: Float = 0f,
    val moved: Boolean = false,
    val settleTarget: Int? = null
)

@Composable
fun <T> ReorderableColumn(
    items: List<T>,
    itemKey: (T) -> Any,
    onMove: (fromIndex: Int, toIndex: Int) -> Unit,
    itemHeight: Dp,
    itemSpacing: Dp,
    modifier: Modifier = Modifier,
    onDragMoveStarted: () -> Unit = {},
    onItemLongPress: ((T) -> Unit)? = null,
    demoDragIndex: Int = -1,
    demoDragOffsetPx: Float = 0f,
    content: @Composable ColumnScope.(item: T, index: Int, isDragging: Boolean) -> Unit
) {
    val microAnimations = LocalMicroAnimationsEnabled.current
    val haptics = LocalHapticFeedback.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val stepPx = with(density) { (itemHeight + itemSpacing).toPx() }
    val leftZonePx = with(density) { DrawerLongPressZoneWidth.toPx() }
    val dragSlopPx = with(density) { DragSlop.toPx() }
    val keys = items.map(itemKey)
    val currentKeys by rememberUpdatedState(keys)
    val currentOnMove by rememberUpdatedState(onMove)
    val currentOnDragMoveStarted by rememberUpdatedState(onDragMoveStarted)
    val currentOnItemLongPress by rememberUpdatedState(onItemLongPress)
    val currentMotionEnabled by rememberUpdatedState(microAnimations)

    var drag by remember { mutableStateOf<DrawerDragSession?>(null) }
    var settleJob by remember { mutableStateOf<Job?>(null) }

    // A removed/replaced/reordered backing list invalidates an in-flight drag.
    // Never apply an old pair of indices to an unrelated new set of rows.
    LaunchedEffect(keys) {
        if (drag?.keys?.let { it != keys } == true) {
            settleJob?.cancel()
            drag = null
        }
    }

    val active = drag?.takeIf { it.keys == keys }
    val effectiveDraggingIndex = active?.from ?: demoDragIndex
    val effectiveOffset = active?.offset ?: demoDragOffsetPx
    val targetIndex = active?.settleTarget ?: if (active?.moved == true) {
        reorderTargetIndex(active.from, active.offset, stepPx, keys.size)
    } else effectiveDraggingIndex

    LaunchedEffect(targetIndex, active?.token) {
        if (active?.moved == true && active.settleTarget == null && targetIndex != active.from) {
            haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
        }
    }

    Column(modifier) {
        items.forEachIndexed { index, item ->
            val identity = itemKey(item)
            key(identity) {
                // Keep motion state with the actual item rather than its old list slot.
                val currentItem by rememberUpdatedState(item)
                val isDragging = index == effectiveDraggingIndex
                val shift = if (isDragging) effectiveOffset else reorderNeighborOffset(
                    effectiveDraggingIndex, index, effectiveOffset, stepPx
                )
                val scale by animateFloatAsState(
                    targetValue = if (isDragging) 1.025f else 1f,
                    animationSpec = if (microAnimations) spring(dampingRatio = 0.82f, stiffness = 700f) else snap(),
                    label = "reorderScale"
                )
                val elevation by animateDpAsState(
                    targetValue = if (isDragging) 6.dp else 0.dp,
                    animationSpec = if (microAnimations) spring(dampingRatio = 0.88f, stiffness = 600f) else snap(),
                    label = "reorderElevation"
                )
                val background by animateColorAsState(
                    targetValue = if (isDragging) MaterialTheme.colorScheme.surfaceContainerHighest else Color.Transparent,
                    animationSpec = if (microAnimations) tween(140) else snap(),
                    label = "reorderBackground"
                )

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .zIndex(if (isDragging) 2f else 0f)
                        // Capture motion in the stationary slot, not inside a row
                        // whose graphics layer is itself being translated.
                        .pointerInput(identity, stepPx, leftZonePx, dragSlopPx) {
                            val touchSlop = viewConfiguration.touchSlop
                            val longPressMs = viewConfiguration.longPressTimeoutMillis
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                                if (drag != null) return@awaitEachGesture
                                val downPos = down.position
                                val upOrMoved = withTimeoutOrNull(longPressMs) {
                                    while (true) {
                                        val event = awaitPointerEvent(PointerEventPass.Initial)
                                        val change = event.changes.firstOrNull { it.id == down.id }
                                        if (change == null || change.changedToUpIgnoreConsumed()) {
                                            return@withTimeoutOrNull true
                                        }
                                        if ((change.position - downPos).getDistance() > touchSlop) {
                                            return@withTimeoutOrNull true
                                        }
                                    }
                                }
                                if (upOrMoved != null || drag != null) return@awaitEachGesture

                                // Left zone opens the existing context menu. The right
                                // zone (or entire favorite row) starts reordering.
                                val longPressAction = currentOnItemLongPress
                                if (longPressAction != null && downPos.x <= leftZonePx) {
                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                    longPressAction(currentItem)
                                    while (true) {
                                        val event = awaitPointerEvent(PointerEventPass.Initial)
                                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                        change.consume()
                                        if (change.changedToUpIgnoreConsumed()) break
                                    }
                                    return@awaitEachGesture
                                }

                                val startingKeys = currentKeys
                                val origin = startingKeys.indexOf(identity)
                                if (origin < 0) return@awaitEachGesture
                                val session = DrawerDragSession(keys = startingKeys, from = origin)
                                drag = session
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                var released = false
                                var handedToSettle = false
                                try {
                                    while (true) {
                                        val event = awaitPointerEvent(PointerEventPass.Initial)
                                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                        val current = drag?.takeIf { it.token === session.token && it.keys == currentKeys } ?: break
                                        if (change.changedToUpIgnoreConsumed()) {
                                            change.consume()
                                            released = true
                                            break
                                        }
                                        val delta = change.positionChange()
                                        change.consume()
                                        if (delta != Offset.Zero) {
                                            val minOffset = -origin * stepPx
                                            val maxOffset = (startingKeys.lastIndex - origin) * stepPx
                                            val nextOffset = (current.offset + delta.y).coerceIn(minOffset, maxOffset)
                                            val nextMoved = current.moved || abs(nextOffset) > dragSlopPx
                                            drag = current.copy(offset = nextOffset, moved = nextMoved)
                                            if (!current.moved && nextMoved) currentOnDragMoveStarted()
                                        }
                                    }

                                    val current = drag?.takeIf { it.token === session.token && it.keys == currentKeys }
                                    if (!released || current == null) return@awaitEachGesture
                                    val to = if (current.moved) reorderTargetIndex(origin, current.offset, stepPx, startingKeys.size) else origin
                                    if (to < 0) return@awaitEachGesture
                                    // Keep rendering the release offset until the
                                    // single shared settle animation advances it.
                                    drag = current.copy(settleTarget = to)
                                    handedToSettle = true
                                    settleJob = scope.launch {
                                        try {
                                            val settle = Animatable(current.offset)
                                            settle.animateTo(
                                                targetValue = (to - origin) * stepPx,
                                                animationSpec = if (currentMotionEnabled) spring(dampingRatio = 0.86f, stiffness = 520f) else snap()
                                            ) {
                                                val latest = drag
                                                if (latest?.token === session.token) drag = latest.copy(offset = value)
                                            }
                                            if (drag?.token === session.token && currentKeys == startingKeys && to != origin) {
                                                // At this exact offset all neighbors already
                                                // occupy their new positions. Commit and
                                                // clear translations in the same frame.
                                                currentOnMove(origin, to)
                                            }
                                        } finally {
                                            if (drag?.token === session.token) drag = null
                                        }
                                    }
                                } finally {
                                    if (!handedToSettle && drag?.token === session.token) drag = null
                                }
                            }
                        }
                        .graphicsLayer {
                            translationY = shift
                            scaleX = scale
                            scaleY = scale
                        }
                        .shadow(elevation, RoundedCornerShape(30.dp), clip = false)
                        .background(background, shape = RoundedCornerShape(30.dp))
                ) {
                    Column(Modifier.fillMaxWidth()) { content(item, index, isDragging) }
                }
            }
        }
    }
}
