package com.kerneldroid.karchiver.presentation.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FolderMeasurementBoundsTest {
    @Test fun partialDirectoryRetainsKnownSiblingBytesButNotExactClaim() {
        val result = selectedFileMeasurement(40L)
            .plusMeasurement(FolderMeasurement(30L, skipped = 1))
            .plusMeasurement(FolderMeasurement(20L, limited = true))
        assertEquals(90L, result.bytes)
        assertEquals(FolderMeasurement(90L, skipped = 1, limited = true), result)
        assertNull(result.exactBytes)
    }

    @Test fun missingAndOverflowDoNotConvertToExactZero() {
        assertNull(selectedFileMeasurement(-1L).exactBytes)
        val overflow = FolderMeasurement(Long.MAX_VALUE).plusMeasurement(FolderMeasurement(1L))
        assertEquals(Long.MAX_VALUE, overflow.bytes)
        assertNull(overflow.exactBytes)
    }

    @Test fun verifiedPartSizesDoNotInferOutputSize() {
        assertEquals(70L, sumArchivePartSizes(listOf(30L, 40L)))
        assertNull(sumArchivePartSizes(emptyList()))
        assertNull(sumArchivePartSizes(listOf(30L, -1L)))
        assertNull(sumArchivePartSizes(listOf(Long.MAX_VALUE, 1L)))
    }
}
