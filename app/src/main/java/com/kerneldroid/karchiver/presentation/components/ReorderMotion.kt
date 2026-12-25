package com.kerneldroid.karchiver.presentation.components

import kotlin.math.abs
import kotlin.math.roundToInt

internal fun reorderTargetIndex(from: Int, offset: Float, step: Float, count: Int): Int {
    if (from !in 0 until count || step <= 0f || !step.isFinite() || !offset.isFinite()) return -1
    val slots = (abs(offset) / step).roundToInt().coerceAtMost(count - 1)
    return (from + if (offset < 0f) -slots else slots).coerceIn(0, count - 1)
}

/**
 * Move each affected slot as the dragged row passes it. A shared continuous
 * offset means dropping at a slot puts every neighbor at its destination on
 * the very same frame, before the backing list is reordered.
 */
internal fun reorderNeighborOffset(from: Int, index: Int, offset: Float, step: Float): Float {
    if (from < 0 || from == index || step <= 0f || !step.isFinite() || !offset.isFinite() ||
        (offset > 0f && index < from) || (offset < 0f && index > from)
    ) return 0f
    val passed = abs(offset) / step - (abs(index - from) - 1)
    // Brief dead zones at either end of a slot avoid movement on tiny finger
    // jitter and retain exact offsets once a slot has been crossed.
    val t = ((passed - 0.15f) / 0.7f).coerceIn(0f, 1f)
    val eased = t * t * (3f - 2f * t)
    return if (offset > 0f) -step * eased else step * eased
}
