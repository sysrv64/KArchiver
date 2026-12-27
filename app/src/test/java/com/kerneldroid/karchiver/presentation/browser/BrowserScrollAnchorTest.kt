package com.kerneldroid.karchiver.presentation.browser

import org.junit.Assert.assertEquals
import org.junit.Test

class BrowserScrollAnchorTest {
    private val original = (0..100).map { "/files/$it" }

    @Test fun retainsSameItemAcrossFilterAndHeaderChange() {
        val anchor = captureBrowserAnchor(original, 40, 19, BrowserScrollLayout.LIST)
        val filtered = original.filterIndexed { index, _ -> index % 2 == 0 }
        assertEquals(BrowserScrollTarget(22, 19), resolveBrowserAnchor(anchor, filtered, 2, BrowserScrollLayout.LIST))
    }

    @Test fun layoutChangeRetainsItemButResetsPixelOffset() {
        val anchor = captureBrowserAnchor(original, 40, 19, BrowserScrollLayout.LIST)
        assertEquals(BrowserScrollTarget(41, 0), resolveBrowserAnchor(anchor, original, 1, BrowserScrollLayout.TILE_GRID))
    }

    @Test fun missingAnchorPrefersNearestSurvivingNeighbor() {
        val anchor = captureBrowserAnchor(original, 40, 19, BrowserScrollLayout.LIST)
        val filtered = listOf(original[0], original[39], original[98])
        assertEquals(BrowserScrollTarget(3, 0), resolveBrowserAnchor(anchor, filtered, 2, BrowserScrollLayout.LIST))
    }

    @Test fun unrelatedListingClampsFallbackAndNeverUsesInvalidIndex() {
        val anchor = captureBrowserAnchor(original, 90, 19, BrowserScrollLayout.LIST)
        assertEquals(BrowserScrollTarget(2, 0), resolveBrowserAnchor(anchor, listOf("/new"), 2, BrowserScrollLayout.LIST))
        assertEquals(BrowserScrollTarget(0, 0), resolveBrowserAnchor(anchor, emptyList(), 2, BrowserScrollLayout.LIST))
        assertEquals(BrowserScrollTarget(0, 0), resolveBrowserAnchor(null, original, 2, BrowserScrollLayout.LIST))
    }

    @Test fun actualTopStaysAtTop() {
        val anchor = captureBrowserAnchor(original, -1, 24, BrowserScrollLayout.LIST)
        assertEquals(BrowserScrollTarget(0, 0), resolveBrowserAnchor(anchor, original, 1, BrowserScrollLayout.TILE_GRID))
    }
    @Test fun siftAndChipAndAccessContentOccupyExactlyOneHeaderIndex() {
        val anchor = captureBrowserAnchor(original, 40, 12, BrowserScrollLayout.LIST)
        val siftOnly = browserHasListHeader(false, true, false)
        val allHeaderContent = browserHasListHeader(true, true, true)
        assertEquals(true, siftOnly)
        assertEquals(true, allHeaderContent)
        assertEquals(false, browserHasListHeader(false, false, false))
        assertEquals(1, browserFileRowPrefix(siftOnly, false))
        assertEquals(2, browserFileRowPrefix(allHeaderContent, true))
        assertEquals(BrowserScrollTarget(42, 12), resolveBrowserAnchor(
            anchor, original, browserFileRowPrefix(siftOnly, true), BrowserScrollLayout.LIST
        ))
    }
}
