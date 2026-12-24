package com.kerneldroid.karchiver.data.lowspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MoltBatchWindowTest {
    @Test fun protectsReserveAndLargestCopyWhenSpaceIsTight() {
        val window = MoltBatchWindow(100_000, 80_000)
        assertEquals(20_000L, window.available)
        assertTrue(window.include(8_000))
        assertTrue(window.include(4_000))
        assertFalse(window.include(1))
        assertEquals(0L, MoltBatchWindow(100, 101).available)
    }

    @Test fun keepsLargeEntriesAloneAndCapsJournalRecords() {
        val window = MoltBatchWindow(1_000_000_000, 16_000_000)
        assertTrue(window.include(100_000_000))
        assertFalse(window.include(1))
        val directories = MoltBatchWindow(0, 0)
        repeat(64) { assertTrue(directories.include(0)) }
        assertFalse(directories.include(0))
    }

    @Test fun adaptsToLiveFreeSpaceBetweenCuts() {
        val small = MoltBatchWindow(8_000_000, 4_000_000)
        val large = MoltBatchWindow(100_000_000, 4_000_000)
        for (window in listOf(small, large)) assertTrue(window.include(1_000_000))
        assertFalse(small.include(1_000_000))
        assertTrue(large.include(1_000_000))
    }
}
