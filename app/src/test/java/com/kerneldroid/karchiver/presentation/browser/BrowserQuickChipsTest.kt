package com.kerneldroid.karchiver.presentation.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserQuickChipsTest {
    @Test fun clearingRowsDuringNavigationDoesNotRemoveHeaderOrShiftFilePrefix() {
        val settled = browserQuickChipsVisible(true, false, false, false, false)
        val loading = browserQuickChipsVisible(false, false, false, true, settled)
        val finished = browserQuickChipsVisible(true, false, false, false, loading)
        assertTrue(settled && loading && finished)
        for (visible in listOf(settled, loading, finished)) {
            assertEquals(2, browserFileRowPrefix(browserHasListHeader(visible, false, false), true))
        }
    }

    @Test fun emptyToEmptyNavigationDoesNotInventAFlashAndEmptyToNonemptyAppearsOnce() {
        val empty = browserQuickChipsVisible(false, false, false, false, true)
        assertFalse(empty)
        assertFalse(browserQuickChipsVisible(false, false, false, true, empty))
        assertFalse(browserQuickChipsVisible(false, false, false, false, empty))
        assertTrue(browserQuickChipsVisible(true, false, false, false, empty))
    }

    @Test fun filteredEmptyAndBlockedDirectoriesRetainTheirExistingPolicy() {
        assertTrue(browserQuickChipsVisible(false, true, false, false, false))
        assertTrue(browserQuickChipsVisible(false, true, false, true, false))
        for (loading in listOf(false, true)) {
            assertFalse(browserQuickChipsVisible(true, true, true, loading, true))
        }
        assertFalse(browserQuickChipsVisible(false, false, false, false, true))
    }

    @Test fun oppositePaneNeedsItsOwnSettledVisibility() {
        val lastA = browserQuickChipsVisible(true, false, false, false, false)
        val lastB = browserQuickChipsVisible(false, false, false, false, false)
        assertTrue(browserQuickChipsVisible(false, false, false, true, lastA))
        assertFalse(browserQuickChipsVisible(false, false, false, true, lastB))
    }
}
