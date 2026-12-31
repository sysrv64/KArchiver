package com.kerneldroid.karchiver.presentation.browser

import com.kerneldroid.karchiver.data.elevation.OrdinarySpaceQuote
import com.kerneldroid.karchiver.data.elevation.OrdinarySpaceRow
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class SpaceCheckPresentationTest {
    private val destination = OrdinarySpaceRow(File("/output"), "app", 100L, 20L, "output")
    private val cache = OrdinarySpaceRow(File("/cache"), "app", 100L, 20L, "cache")

    @Test fun identicalConservativeRowsCollapseButDoNotChangeQuote() {
        val quote = OrdinarySpaceQuote(destination, cache, sharedUpperBound = true)
        assertTrue(quote.hasIdenticalSharedRows())
        assertEquals(100L, quote.destination.availableBytes)
        assertEquals(100L, quote.staging?.availableBytes)
    }

    @Test fun differentActorOrCapacityOrRequirementOrIndependentStaySeparate() {
        assertFalse(OrdinarySpaceQuote(destination, cache).hasIdenticalSharedRows())
        assertFalse(OrdinarySpaceQuote(destination, null, true).hasIdenticalSharedRows())
        assertFalse(OrdinarySpaceQuote(destination, cache.copy(actor = "other"), true).hasIdenticalSharedRows())
        assertFalse(OrdinarySpaceQuote(destination, cache.copy(availableBytes = 90L), true).hasIdenticalSharedRows())
        assertFalse(OrdinarySpaceQuote(destination, cache.copy(requiredBytes = null), true).hasIdenticalSharedRows())
        assertFalse(OrdinarySpaceQuote(destination, cache.copy(requiredBytes = 30L), true).hasIdenticalSharedRows())
    }

    @Test fun unknownRequirementRemainsUnknownAfterDeduplication() {
        val quote = OrdinarySpaceQuote(destination.copy(requiredBytes = null), cache.copy(requiredBytes = null), true)
        assertTrue(quote.hasIdenticalSharedRows())
        assertNull(quote.destination.requiredBytes)
    }

    @Test fun initialOptionsRequireCompleteClassification() {
        assertFalse(initialExtractOptionsReady(false, true, true, true, true, true))
        assertFalse(initialExtractOptionsReady(true, true, false, true, true, true))
        assertFalse(initialExtractOptionsReady(true, true, true, false, true, true))
        assertFalse(initialExtractOptionsReady(true, true, true, true, true, false))
        assertTrue(initialExtractOptionsReady(true, true, true, true, true, true))
        assertTrue(initialExtractOptionsReady(true, false, false, true, false, false))
    }

    @Test fun incompleteZeroIsNeverDisplayedAsEmpty() {
        assertEquals(0L, FolderMeasurement(0L).displayBytes)
        assertNull(FolderMeasurement(0L, skipped = 1).displayBytes)
        assertNull(FolderMeasurement(0L, limited = true).displayBytes)
        assertEquals(42L, FolderMeasurement(42L, skipped = 1).displayBytes)
        assertEquals(42L, FolderMeasurement(42L, limited = true).displayBytes)
    }
}
