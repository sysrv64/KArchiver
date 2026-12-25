package com.kerneldroid.karchiver.presentation.browser

import org.junit.Assert.*
import org.junit.Test

class ExtractOptionSlotsTest {
    private fun slots(
        route: ExtractDisplayRoute, current: Boolean,
        checked: Boolean, plan: Boolean, destination: Boolean = true, supports: Boolean = true
    ) = extractOptionSlots(supports, destination, route, current, checked, plan)

    @Test fun pendingDirectChecksReserveTheSameRowsAsTheReadyDialogWithoutEnablingThem() {
        val opening = slots(ExtractDisplayRoute.PENDING, false, false, false)
        val directBeforeDeletion = slots(ExtractDisplayRoute.DIRECT, true, false, false)
        val ready = slots(ExtractDisplayRoute.DIRECT, true, true, true)
        assertTrue(opening.showMolt && opening.showDelete)
        assertFalse(opening.enableMolt || opening.enableDelete)
        assertEquals(opening.showMolt, directBeforeDeletion.showMolt)
        assertEquals(opening.showDelete, directBeforeDeletion.showDelete)
        assertFalse(directBeforeDeletion.enableDelete)
        assertEquals(opening.showMolt, ready.showMolt)
        assertEquals(opening.showDelete, ready.showDelete)
        assertTrue(ready.enableMolt && ready.enableDelete)
    }

    @Test fun staleClassificationPreservesRowsButCannotEnableOperationsForAnotherDestination() {
        val stale = slots(ExtractDisplayRoute.DIRECT, false, true, true)
        assertTrue(stale.showMolt && stale.showDelete)
        assertFalse(stale.enableMolt || stale.enableDelete)
    }

    @Test fun unavailableDescriptorAndMissingDestinationDoNotExposeDeletion() {
        val descriptor = slots(ExtractDisplayRoute.DESCRIPTOR, true, true, true)
        assertTrue(descriptor.showMolt && descriptor.enableMolt)
        assertFalse(descriptor.showDelete || descriptor.enableDelete)
        val unavailable = slots(ExtractDisplayRoute.UNAVAILABLE, true, true, true)
        assertFalse(unavailable.showMolt || unavailable.enableMolt ||
            unavailable.showDelete || unavailable.enableDelete)
        val noDestination = slots(ExtractDisplayRoute.PENDING, false, false, false, destination = false)
        assertFalse(noDestination.showMolt || noDestination.showDelete)
    }

    @Test fun completedNegativeDeletionCheckHidesItsPlaceholderAndUnsupportedFormatHidesMolt() {
        val noDeletion = slots(ExtractDisplayRoute.DIRECT, true, true, false)
        assertFalse(noDeletion.showDelete || noDeletion.enableDelete)
        val nonMolt = slots(ExtractDisplayRoute.DIRECT, true, true, true, supports = false)
        assertFalse(nonMolt.showMolt || nonMolt.enableMolt)
        assertTrue(nonMolt.showDelete && nonMolt.enableDelete)
    }
}
