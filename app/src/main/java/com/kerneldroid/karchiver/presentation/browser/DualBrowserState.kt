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


/** The main toolbar is attached to the physical first pane while both panes
 * are displayed. A single/folded pane owns the toolbar regardless of its id. */
internal fun dualToolbarPane(active: BrowserPane, expanded: Boolean): BrowserPane =
    if (expanded) BrowserPane.A else active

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

internal const val DUAL_SPLIT_MIN = 0.30f
internal const val DUAL_SPLIT_MAX = 0.70f
internal fun dualSplitRatio(request: Float, minimum: Float = DUAL_SPLIT_MIN): Float {
    val min = minimum.coerceIn(DUAL_SPLIT_MIN, 0.5f)
    return if (request.isFinite()) request.coerceIn(min, 1f - min) else 0.5f
}

internal fun dualCollapseTarget(request: Float): BrowserPane? = when {
    request <= 0.18f -> BrowserPane.B
    request >= 0.82f -> BrowserPane.A
    else -> null
}


internal data class DualPaneMetrics(val horizontal: Boolean, val canExpand: Boolean, val minRatio: Float)

/** Use constrained content size after the app bar/insets, not device size or orientation. */
internal fun dualPaneMetrics(width: Float, height: Float, fontScale: Float): DualPaneMetrics {
    val font = fontScale.coerceAtLeast(1f)
    val horizontal = width >= 680f * font.coerceAtMost(1.4f) && height >= 224f * font
    val minimum = if (horizontal) 260f * font.coerceAtMost(1.4f) else 190f * font
    val available = ((if (horizontal) width else height) - 48f).coerceAtLeast(1f)
    val crossAxis = if (horizontal) height else width
    // Keep real 48dp targets and at least 32dp of usable resize travel. At the
    // exact two-pane minimum a divider would appear movable but remain fixed.
    return DualPaneMetrics(horizontal, available >= minimum * 2f + 32f && crossAxis >= 144f,
        (minimum / available).coerceIn(DUAL_SPLIT_MIN, 0.5f))
}


/** After a constrained fold, wait for enough additional vertical clearance to
 * absorb the different main toolbar/breadcrumb height. An explicit dock tap
 * may retry at the normal minimum, but resize must not cause a fold/reopen loop. */
internal fun dualCanAutoExpand(width: Float, height: Float, fontScale: Float, constrainedFold: Boolean): Boolean {
    val metrics = dualPaneMetrics(width, height, fontScale)
    if (!metrics.canExpand || !constrainedFold) return metrics.canExpand
    val reserve = 56f * fontScale.coerceAtLeast(1f)
    val restored = dualPaneMetrics(width, (height - reserve).coerceAtLeast(0f), fontScale)
    return restored.canExpand && restored.horizontal == metrics.horizontal
}

internal const val DualInactiveFilesScrollTag = "dual-inactive-files-scroll"
internal fun dualHasPassiveHeader(stoppedSearch: Boolean, partialAccess: Boolean): Boolean =
    stoppedSearch || partialAccess
