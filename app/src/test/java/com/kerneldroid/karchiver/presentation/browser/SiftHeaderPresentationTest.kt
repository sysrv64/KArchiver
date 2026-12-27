package com.kerneldroid.karchiver.presentation.browser

import org.junit.Assert.*
import org.junit.Test

class SiftHeaderPresentationTest {
    @Test fun completionDeadlineIsNotExtendedByRecompositionOrScrolling() {
        assertEquals(2500L, siftCompletionRemainingMillis(100L, 100L))
        assertEquals(1000L, siftCompletionRemainingMillis(100L, 1600L))
        assertEquals(0L, siftCompletionRemainingMillis(100L, 2600L))
        assertEquals(0L, siftCompletionRemainingMillis(100L, 10_000L))
    }

    @Test fun missingOrInvalidCompletionTimeCannotReviveFinishedCard() {
        assertEquals(0L, siftCompletionRemainingMillis(null, 10_000L))
        assertEquals(0L, siftCompletionRemainingMillis(10_001L, 10_000L))
        assertEquals(0L, siftCompletionRemainingMillis(-1L, 10_000L))
    }

    @Test fun joinsParentOrFirstFileOnlyWhenFullWidthAndAdjacent() {
        assertTrue(siftHeaderJoinsNextRow(true, true, true, false))
        assertTrue(siftHeaderJoinsNextRow(true, true, false, true))
        assertFalse(siftHeaderJoinsNextRow(true, true, false, false))
        assertFalse(siftHeaderJoinsNextRow(true, false, true, true))
        assertFalse(siftHeaderJoinsNextRow(false, true, true, true))
        // The joined segment must not add a second header index.
        assertEquals(2, browserFileRowPrefix(true, true))
        assertEquals(1, browserFileRowPrefix(false, true))
    }
}
