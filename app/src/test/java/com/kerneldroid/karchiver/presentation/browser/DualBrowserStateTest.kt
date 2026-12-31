package com.kerneldroid.karchiver.presentation.browser

import com.kerneldroid.karchiver.data.BrowserQuickFilter
import com.kerneldroid.karchiver.data.SortBy
import com.kerneldroid.karchiver.data.TypeFilter
import com.kerneldroid.karchiver.data.search.DeepSearchPhase
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class DualBrowserStateTest {
    @Test fun switchingNavigationKeepsLatestGlobalPreferencesAndRestoresPaneFilters() {
        val a = BrowserUiState(currentDir = File("/storage/emulated/0/Download"),
            sortBy = SortBy.SIZE, viewMode = ViewMode.GRID, typeFilter = TypeFilter.FOLDERS,
            quickFilter = BrowserQuickFilter.ARCHIVES,
            hideHidden = true, elevationMode = "off",
            selected = setOf("/storage/emulated/0/Download/a.zip"), isSelectionMode = true)
        val b = BrowserUiState(currentDir = File("/storage/0123-4567/Games"),
            sortBy = SortBy.NAME, elevationMode = "root", query = "query", searchScanned = 100,
            typeFilter = TypeFilter.FILES, quickFilter = BrowserQuickFilter.DOCUMENTS,
            searchDeep = true, searchStopped = true)
        val activated = a.withPaneNavigation(b)
        assertEquals(b.currentDir, activated.currentDir)
        assertEquals("query", activated.query)
        assertEquals(SortBy.SIZE, activated.sortBy)
        assertEquals(ViewMode.GRID, activated.viewMode)
        assertEquals(TypeFilter.FILES, activated.typeFilter)
        assertEquals(BrowserQuickFilter.DOCUMENTS, activated.quickFilter)
        assertEquals("off", activated.elevationMode)
        assertTrue(activated.hideHidden)
        assertTrue(activated.selected.isEmpty())
        assertFalse(activated.isSelectionMode)
        assertTrue(activated.searchStopped)
        assertFalse(activated.samePaneListing(b))
    }

    @Test fun fullScreenToolbarAlwaysUsesTheSettledSpaceSnapshot() {
        val a = BrowserUiState(currentDir = File("/A"), query = "first", quickFilter = BrowserQuickFilter.MEDIA)
        val b = BrowserUiState(currentDir = File("/B"), query = "second", quickFilter = BrowserQuickFilter.DOCUMENTS)
        val pair = DualBrowserState(BrowserPane.B, a)
        assertEquals(b, pair.snapshotFor(pair.active, b))
        assertEquals(a, pair.snapshotFor(BrowserPane.A, b))
        val switched = DualBrowserState(BrowserPane.A, b)
        assertEquals(a, switched.snapshotFor(switched.active, a))
        assertEquals("second", switched.snapshotFor(BrowserPane.B, a)?.query)
    }

    @Test fun identicalPathsWithDifferentFiltersDoNotShareListing() {
        val a = BrowserUiState(currentDir = File("/storage/emulated/0/Download"),
            typeFilter = TypeFilter.FOLDERS, quickFilter = BrowserQuickFilter.ARCHIVES)
        val b = a.copy(typeFilter = TypeFilter.ALL, quickFilter = null)
        assertFalse(a.samePaneListing(a.withPaneNavigation(b)))
        assertEquals(BrowserQuickFilter.ARCHIVES, a.quickFilter) // The source projection is immutable.
        assertNull(a.withPaneNavigation(b).quickFilter)
    }

    @Test fun passiveParentResetsOnlyLocalNavigationAndKeepsLocalFilters() {
        val a = BrowserUiState(currentDir = File("/storage/emulated/0/Download"), query = "keep",
            quickFilter = BrowserQuickFilter.MEDIA)
        val b = BrowserUiState(currentDir = File("/storage/emulated/0/Pictures/Camera"),
            query = "content:needle", searchDeep = true, isLoading = true, searchScanned = 400,
            searchPhase = DeepSearchPhase.PAUSED, searchSkippedEncrypted = 12,
            quickFilter = BrowserQuickFilter.DOCUMENTS, typeFilter = TypeFilter.FILES)
        val parent = b.forInactiveDirectory(b.currentDir.parentFile!!)
        assertEquals(b.currentDir.parentFile, parent.currentDir)
        assertEquals("", parent.query)
        assertFalse(parent.searchDeep)
        assertFalse(parent.searchStopped)
        assertEquals(0, parent.searchScanned)
        assertEquals(0, parent.searchSkippedEncrypted)
        assertNull(parent.searchPhase)
        assertTrue(parent.isLoading)
        assertEquals(b.quickFilter, parent.quickFilter)
        assertEquals(b.typeFilter, parent.typeFilter)
        assertEquals("keep", a.query)
        assertEquals(BrowserQuickFilter.MEDIA, a.quickFilter)
    }

    @Test fun outOfOrderActivationFramesAreNotRenderedUnderTheWrongPane() {
        val oldState = BrowserUiState(currentDir = File("/A"), paneEpoch = 0L)
        val newState = oldState.copy(currentDir = File("/B"), paneEpoch = 1L)
        val oldPair = DualBrowserState(active = BrowserPane.A)
        val newPair = DualBrowserState(active = BrowserPane.B, inactive = oldState, activeEpoch = 1L)
        assertNull(browserRenderStateOrNull(oldState, newPair))
        assertNull(browserRenderStateOrNull(newState, oldPair))
        assertEquals(BrowserRenderState(newState, newPair), browserRenderStateOrNull(newState, newPair))
        assertEquals(BrowserRenderState(oldState, oldPair), browserRenderStateOrNull(oldState, oldPair))
    }

    @Test fun passivePresentationUsesLatestGlobalViewWithoutChangingItsRouteOrFilters() {
        val active = BrowserUiState(currentDir = File("/A"), paneEpoch = 4L,
            viewMode = ViewMode.GRID, hideHidden = true, quickFilter = BrowserQuickFilter.MEDIA)
        val passive = BrowserUiState(currentDir = File("/B"), viewMode = ViewMode.LIST,
            query = "keep", quickFilter = BrowserQuickFilter.ARCHIVES)
        val render = BrowserRenderState(active, DualBrowserState(BrowserPane.A, passive, 4L))
        val shown = checkNotNull(render.presentedPair.inactive)
        assertEquals(ViewMode.GRID, shown.viewMode)
        assertTrue(shown.hideHidden)
        assertEquals(passive.currentDir, shown.currentDir)
        assertEquals("keep", shown.query)
        assertEquals(BrowserQuickFilter.ARCHIVES, shown.quickFilter)
        assertEquals(ViewMode.LIST, render.pair.inactive?.viewMode)
    }

    @Test fun activeRevealCannotShareItsListingWithPassivePane() {
        val ordinary = BrowserUiState(currentDir = File("/A"))
        val reveal = ordinary.copy(fileReveal = BrowserFileReveal("/A/.hidden", 7L))
        assertTrue(ordinary.canShareOrdinaryListing(ordinary))
        assertFalse(reveal.canShareOrdinaryListing(ordinary))
        assertFalse(ordinary.canShareOrdinaryListing(reveal))
    }

    @Test fun copyingListingNeverCopiesActiveSelectionNavigationOrReveal() {
        val passive = BrowserUiState(currentDir = File("/B"), query = "keep",
            quickFilter = BrowserQuickFilter.DOCUMENTS)
        val active = BrowserUiState(currentDir = File("/A"), selected = setOf("/A/file"),
            isSelectionMode = true, fileReveal = BrowserFileReveal("/A/file", 1L))
        val updated = passive.withOrdinaryListingFrom(active)
        assertEquals(passive.currentDir, updated.currentDir)
        assertEquals("keep", updated.query)
        assertEquals(BrowserQuickFilter.DOCUMENTS, updated.quickFilter)
        assertFalse(updated.isSelectionMode)
        assertTrue(updated.selected.isEmpty())
        assertNull(updated.fileReveal)
    }

    @Test fun departedSiftStopsWithoutDiscardingItsProgressOrLeavingAHiddenSelection() {
        val current = BrowserUiState(currentDir = File("/storage/emulated/0"), query = "content:needle",
            searchDeep = true, searchPhase = DeepSearchPhase.PAUSED, isLoading = true, searchScanned = 691,
            selected = setOf("/storage/emulated/0/file"), isSelectionMode = true)
        val departed = current.asInactivePane()
        assertNull(departed.searchPhase)
        assertTrue(departed.searchStopped)
        assertEquals(691, departed.searchScanned)
        assertFalse(departed.isLoading)
        assertTrue(departed.selected.isEmpty())
        assertFalse(departed.isSelectionMode)
        assertEquals(BrowserPane.B, BrowserPane.A.other())
        assertEquals(BrowserPane.A, BrowserPane.B.other())
    }

}
