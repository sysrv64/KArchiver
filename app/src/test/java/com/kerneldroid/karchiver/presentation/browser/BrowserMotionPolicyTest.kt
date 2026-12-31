package com.kerneldroid.karchiver.presentation.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserMotionPolicyTest {
    @Test fun chipHeaderKeepsItsLazyIndexThroughExitAndEntry() {
        val hidden = BROWSER_CHIP_MODE_HIDDEN
        for (visible in listOf(0, 1)) {
            assertTrue(browserChipStripComposed(visible, hidden))
            assertTrue(browserChipStripComposed(hidden, visible))
            assertEquals(2, browserFileRowPrefix(browserChipStripComposed(visible, hidden), true))
            assertEquals(1, browserFileRowPrefix(browserChipStripComposed(hidden, hidden), true))
        }
        assertTrue(browserChipStripComposed(0, 1))
        assertTrue(browserChipStripComposed(1, 0))
        assertFalse(browserChipStripComposed(hidden, hidden))
    }

    @Test fun rootEmptyCentersWithoutTakingParentSiftOrAccessStatesOutOfTheirHosts() {
        assertTrue(browserCenteredEmptyLayout(false, false, false, false))
        assertFalse(browserCenteredEmptyLayout(true, false, false, false))
        assertFalse(browserCenteredEmptyLayout(false, true, false, false))
        assertFalse(browserCenteredEmptyLayout(false, false, true, false))
        assertFalse(browserCenteredEmptyLayout(false, false, false, true))
    }

    @Test fun selectionCaptionOnlyAnimatesAcrossPhasesNotEveryMeasuredByteCount() {
        val calculating = BrowserSizeCaption("Calculating…", true)
        val partialDuringCalculation = BrowserSizeCaption("10 MB · Calculating…", true)
        val moreDuringCalculation = BrowserSizeCaption("20 MB · Calculating…", true)
        assertEquals(calculating.motionKey, partialDuringCalculation.motionKey)
        assertEquals(partialDuringCalculation.motionKey, moreDuringCalculation.motionKey)
        val completed = BrowserSizeCaption("20 MB", false)
        assertTrue(completed.motionKey != calculating.motionKey)
        assertEquals(completed.motionKey, BrowserSizeCaption("Unknown", false).motionKey)
        assertTrue(completed.motionKey != BrowserSizeCaption(null, false).motionKey)
        assertTrue(calculating.motionKey != BrowserSizeCaption(null, false).motionKey)
    }
}
