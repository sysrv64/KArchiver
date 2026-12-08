package com.kerneldroid.karchiver.presentation.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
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
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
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
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

private val DragSlop = 6.dp
internal val DrawerLongPressZoneWidth = 128.dp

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
    val currentOnMove by rememberUpdatedState(onMove)
    val currentOnDragMoveStarted by rememberUpdatedState(onDragMoveStarted)
    val currentOnItemLongPress by rememberUpdatedState(onItemLongPress)
    val currentCount by rememberUpdatedState(items.size)

    var draggingIndex by remember { mutableIntStateOf(-1) }
    var dragOffset by remember { mutableFloatStateOf(0f) }
    var moved by remember { mutableStateOf(false) }
    var settling by remember { mutableStateOf(false) }
    val settleOffset = remember { Animatable(0f) }

    val effectiveDraggingIndex = if (draggingIndex >= 0) draggingIndex else demoDragIndex
    val effectiveDragOffset = if (draggingIndex >= 0) dragOffset else demoDragOffsetPx
    val effectiveMoved = if (draggingIndex >= 0) moved else (demoDragIndex >= 0 && kotlin.math.abs(demoDragOffsetPx) > 1f)

    val targetIndex = when {
        effectiveDraggingIndex < 0 || !effectiveMoved -> effectiveDraggingIndex
        else -> (effectiveDraggingIndex + (effectiveDragOffset / stepPx).roundToInt()).coerceIn(0, items.lastIndex.coerceAtLeast(0))
    }

    LaunchedEffect(targetIndex, draggingIndex) {
        if (draggingIndex >= 0 && moved && targetIndex != draggingIndex) {
            haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
        }
    }

    Column(modifier) {
        items.forEachIndexed { index, item ->
            val currentItem by rememberUpdatedState(item)
            val isDragging = index == effectiveDraggingIndex
            val shift = when {
                effectiveDraggingIndex < 0 || isDragging -> 0f
                effectiveDraggingIndex < targetIndex && index in (effectiveDraggingIndex + 1)..targetIndex -> -stepPx
                effectiveDraggingIndex > targetIndex && index in targetIndex until effectiveDraggingIndex -> stepPx
                else -> 0f
            }
            val animatedShift by animateFloatAsState(
                targetValue = shift,
                animationSpec = if (microAnimations) spring(
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    stiffness = Spring.StiffnessMedium
                ) else snap(),
                label = "reorderShift"
            )
            val scale by animateFloatAsState(
                targetValue = if (isDragging) 1.025f else 1f,
                animationSpec = if (microAnimations) spring(
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    stiffness = Spring.StiffnessMedium
                ) else snap(),
                label = "reorderScale"
            )
            val elevation by animateDpAsState(
                targetValue = if (isDragging) 6.dp else 0.dp,
                animationSpec = if (microAnimations) spring(
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    stiffness = Spring.StiffnessMedium
                ) else snap(),
                label = "reorderElevation"
            )
            val translation = when {
                isDragging && settling && draggingIndex >= 0 -> settleOffset.value
                isDragging -> effectiveDragOffset
                else -> animatedShift
            }

            key(itemKey(item)) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .zIndex(if (isDragging) 2f else 0f)
                        .shadow(elevation, RoundedCornerShape(30.dp), clip = false)
                        .background(
                            color = if (isDragging) MaterialTheme.colorScheme.surfaceContainerHighest else Color.Transparent,
                            shape = RoundedCornerShape(30.dp)
                        )
                        .graphicsLayer {
                            translationY = translation
                            scaleX = scale
                            scaleY = scale
                        }
                        .pointerInput(index) {
                            val touchSlop = viewConfiguration.touchSlop
                            val longPressMs = viewConfiguration.longPressTimeoutMillis
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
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
                                if (upOrMoved != null) {
                                    return@awaitEachGesture
                                }

                                // Left zone (icon + label) triggers context menu immediately without entering drag mode.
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

                                // Right zone (or all of row when no context menu exists) enters drag-to-reorder mode.
                                settling = false
                                draggingIndex = index
                                dragOffset = 0f
                                moved = false
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)

                                while (true) {
                                    val event = awaitPointerEvent(PointerEventPass.Initial)
                                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                    if (change.changedToUpIgnoreConsumed()) {
                                        change.consume()
                                        break
                                    }
                                    val delta = change.positionChange()
                                    if (delta != Offset.Zero) {
                                        change.consume()
                                        val minOffset = -index * stepPx
                                        val maxOffset = ((currentCount - 1).coerceAtLeast(0) - index) * stepPx
                                        dragOffset = (dragOffset + delta.y).coerceIn(minOffset, maxOffset)
                                        if (!moved && kotlin.math.abs(dragOffset) > with(density) { DragSlop.toPx() }) {
                                            moved = true
                                            currentOnDragMoveStarted()
                                        }
                                    } else {
                                        change.consume()
                                    }
                                }

                                val from = draggingIndex
                                val to = if (moved && from >= 0) {
                                    (from + (dragOffset / stepPx).roundToInt()).coerceIn(0, (currentCount - 1).coerceAtLeast(0))
                                } else from

                                if (from >= 0 && to != from) {
                                    settling = true
                                    val start = dragOffset
                                    val target = (to - from) * stepPx
                                    scope.launch {
                                        settleOffset.snapTo(start)
                                        settleOffset.animateTo(
                                            targetValue = target,
                                            animationSpec = if (microAnimations) spring(
                                                dampingRatio = Spring.DampingRatioNoBouncy,
                                                stiffness = Spring.StiffnessMedium
                                            ) else snap()
                                        )
                                        currentOnMove(from, to)
                                        draggingIndex = -1
                                        dragOffset = 0f
                                        moved = false
                                        settling = false
                                        settleOffset.snapTo(0f)
                                    }
                                } else {
                                    draggingIndex = -1
                                    dragOffset = 0f
                                    moved = false
                                }
                            }
                        }
                ) {
                    Column(Modifier.fillMaxWidth()) {
                        content(item, index, isDragging)
                    }
                }
            }
        }
    }
}
