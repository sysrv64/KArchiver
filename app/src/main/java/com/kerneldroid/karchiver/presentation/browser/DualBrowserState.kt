package com.kerneldroid.karchiver.presentation.browser

import java.io.File

internal data class DualBrowserState(
    val active: BrowserPane = BrowserPane.A,
    val inactive: BrowserUiState? = null,
    val activeEpoch: Long = 0L
)

/** Capture both flows as a single UI frame; never attach old directory rows to the new pane. */
internal data class BrowserRenderState(val state: BrowserUiState, val pair: DualBrowserState) {
    // A pane's stored snapshot owns navigation, not preferences. The passive UI
    // must render the latest global layout/clipboard/access settings even when
    // no listing request has run since the setting changed.
    val presentedPair: DualBrowserState get() = pair.copy(
        inactive = pair.inactive?.let { state.withPaneNavigation(it).asInactivePane() }
    )
}


internal fun DualBrowserState.snapshotFor(pane: BrowserPane, current: BrowserUiState): BrowserUiState? =
    if (pane == active) current else inactive

internal fun browserRenderStateOrNull(state: BrowserUiState, pair: DualBrowserState): BrowserRenderState? =
    if (state.paneEpoch == pair.activeEpoch) BrowserRenderState(state, pair) else null

/** Project pane-local navigation, search and filters into the active browser. Global
 * preferences, elevation, clipboard, reveal and selection belong to the live model. */
internal fun BrowserUiState.withPaneNavigation(pane: BrowserUiState): BrowserUiState = copy(
    currentDir = pane.currentDir,
    items = pane.items,
    selected = emptySet(),
    isSelectionMode = false,
    query = pane.query,
    quickFilter = pane.quickFilter,
    typeFilter = pane.typeFilter,
    isLoading = pane.isLoading,
    searchDeep = pane.searchDeep,
    searchScanned = pane.searchScanned,
    searchCapped = pane.searchCapped,
    searchSkippedEncrypted = pane.searchSkippedEncrypted,
    searchSkippedLimited = pane.searchSkippedLimited,
    searchPhase = null,
    searchStopped = pane.searchStopped || pane.searchDeep && pane.isLoading,
    searchFailed = pane.searchFailed,
    searchCompletedAtMillis = pane.searchCompletedAtMillis,
    accessIssue = pane.accessIssue,
    fileReveal = null
)

internal fun BrowserUiState.asInactivePane(): BrowserUiState = copy(
    selected = emptySet(),
    isSelectionMode = false,
    fileReveal = null,
    searchPhase = null,
    isLoading = if (searchDeep) false else isLoading,
    searchStopped = searchStopped || searchDeep && isLoading
)

/** A route change in the passive pane must never mutate the active pane or leave a
 * stopped Sift run attached to a different directory. Keep the pane's local filters. */
internal fun BrowserUiState.forInactiveDirectory(directory: File): BrowserUiState =
    asInactivePane().copy(
        currentDir = directory, items = emptyList(), query = "", isLoading = true,
        searchDeep = false, searchStopped = false, searchFailed = false,
        searchScanned = 0, searchCapped = false, searchSkippedEncrypted = 0,
        searchSkippedLimited = 0, searchCompletedAtMillis = null, accessIssue = null
    )

/** Map physical routes without depending on whichever pane owns the toolbar. */
internal fun DualBrowserState.routes(activeDirectory: File): PaneRoutes =
    PaneRoutes(active, activeDirectory, inactive?.currentDir)

/** A reveal can bypass filters for its active row. Such a listing must never
 * populate another pane, even when both paths and filters are identical. */
internal fun BrowserUiState.canShareOrdinaryListing(other: BrowserUiState): Boolean =
    !searchDeep && !other.searchDeep && fileReveal == null && other.fileReveal == null &&
        samePaneListing(other)

/** Only immutable listing facts may be shared, not selection, reveal or navigation. */
internal fun BrowserUiState.withOrdinaryListingFrom(source: BrowserUiState): BrowserUiState =
    asInactivePane().copy(items = source.items, isLoading = false, accessIssue = source.accessIssue)

internal fun BrowserUiState.samePaneListing(other: BrowserUiState): Boolean =
    currentDir == other.currentDir && query == other.query && sortBy == other.sortBy &&
        ascending == other.ascending && foldersFirst == other.foldersFirst &&
        hideHidden == other.hideHidden && quickFilter == other.quickFilter &&
        typeFilter == other.typeFilter && elevationMode == other.elevationMode &&
        systemBrowsing == other.systemBrowsing

internal data class PaneSelectionProof(val generation: Long, val path: File, val selected: Set<String>)
