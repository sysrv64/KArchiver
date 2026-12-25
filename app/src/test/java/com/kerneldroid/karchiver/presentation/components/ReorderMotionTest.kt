package com.kerneldroid.karchiver.presentation.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class ReorderMotionTest {
    @Test
    fun releaseOffsetsExactlyMatchReorderedSlotsInBothDirections() {
        val count = 8
        val step = 60f
        for (from in 0 until count) {
            for (to in 0 until count) {
                val offset = (to - from) * step
                val reordered = (0 until count).toMutableList().apply { add(to, removeAt(from)) }
                for (row in 0 until count) {
                    val translation = if (row == from) offset else reorderNeighborOffset(from, row, offset, step)
                    assertEquals(
                        "Moving $from to $to, item $row",
                        reordered.indexOf(row) * step, row * step + translation, 0.001f
                    )
                }
            }
        }
    }

    @Test
    fun neighborMotionIsContinuousThroughSlotBoundaries() {
        val step = 60f
        for (row in 0..6) {
            var previous = reorderNeighborOffset(3, row, -3 * step, step)
            for (pixel in -179..180) {
                val next = reorderNeighborOffset(3, row, pixel.toFloat(), step)
                assertTrue("Jump at $pixel for row $row", abs(next - previous) <= 2.2f)
                previous = next
            }
            assertEquals(0f, reorderNeighborOffset(3, row, 0f, step), 0.001f)
        }
    }

    @Test
    fun targetThresholdIsSymmetricAndClamped() {
        assertEquals(2, reorderTargetIndex(2, 29f, 60f, 5))
        assertEquals(2, reorderTargetIndex(2, -29f, 60f, 5))
        assertEquals(3, reorderTargetIndex(2, 30f, 60f, 5))
        assertEquals(1, reorderTargetIndex(2, -30f, 60f, 5))
        assertEquals(0, reorderTargetIndex(2, -999f, 60f, 5))
        assertEquals(4, reorderTargetIndex(2, 999f, 60f, 5))
        assertEquals(-1, reorderTargetIndex(0, 0f, 60f, 0))
    }
}
