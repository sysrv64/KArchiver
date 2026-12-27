package com.kerneldroid.karchiver.presentation.browser

import java.io.File

internal enum class BrowserPane { A, B;
    fun other() = if (this == A) B else A
}

internal data class DualBrowserState(
    val active: BrowserPane = BrowserPane.A,
    val inactive: BrowserUiState? = null
)

/** Project only the navigation/search fields into the active browser. Preferences, history,
 * elevation, filters, clipboard, reveal and selection always belong to the live global model. */
internal fun BrowserUiState.withPaneNavigation(pane: BrowserUiState): BrowserUiState = copy(
    currentDir = pane.currentDir,
    items = pane.items,
    selected = emptySet(),
    isSelectionMode = false,
    query = pane.query,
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


internal const val DualInactiveFilesScrollTag = "dual-inactive-files-scroll"
internal fun dualHasPassiveHeader(stoppedSearch: Boolean, partialAccess: Boolean): Boolean =
    stoppedSearch || partialAccess
