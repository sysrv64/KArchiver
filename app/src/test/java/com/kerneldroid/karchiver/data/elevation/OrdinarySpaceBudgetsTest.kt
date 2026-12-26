// SPDX-License-Identifier: GPL-3.0-only
package com.kerneldroid.karchiver.data.elevation

import com.kerneldroid.karchiver.data.lowspace.NormalArchiveContents
import org.junit.Assert.*
import org.junit.Test

class OrdinarySpaceBudgetsTest {
    private val contents = NormalArchiveContents.from(listOf(1L, 65537L), 3519, true, false, {},
        { "dir/file$it" }, { false }, { it })

    @Test fun normalDestinationNeverGetsArchiveDeletionCredit() {
        assertEquals(contents.requiredBytes(4096) to null,
            ordinaryRequiredPair(contents, 4096, null, true, false, false, false))
    }

    @Test fun sharedOrUnprovedStoresChargeConcurrentTreesAndSourceConservatively() {
        val both = contents.requiredBytes(65536, treeCopies = 2, sourceCopy = true)
        assertNotNull(both)
        assertEquals(both to both, ordinaryRequiredPair(contents, 4096, 65536, true, true, true, false))
        val input = contents.requiredBytes(4096, treeCopies = 1, sourceCopy = true)
        assertEquals(input to input, ordinaryRequiredPair(contents, 4096, 4096, true, false, true, false))
    }

    @Test fun provenDifferentStoresChargeTheirOwnUnitsAndOnlyTheirOwnWrites() {
        assertEquals(contents.requiredBytes(4096) to contents.requiredBytes(65536, 1, true),
            ordinaryRequiredPair(contents, 4096, 65536, true, true, true, true))
        assertEquals(contents.requiredBytes(4096) to contents.requiredBytes(65536, 0, true),
            ordinaryRequiredPair(contents, 4096, 65536, true, false, true, true))
    }

    @Test fun missingCacheOrUnverifiedDestinationNeverProducesAnAllFitQuote() {
        assertEquals(null to null, ordinaryRequiredPair(contents, 4096, null, true, true, false, false))
        assertEquals(null to null, ordinaryRequiredPair(contents, 4096, 4096, false, false, false, true))
        assertEquals(null to null, ordinaryRequiredPair(null, 4096, 4096, true, true, true, false))
        assertEquals(null to null, ordinaryRequiredPair(contents, null, 4096, true, true, true, true))
    }
}
