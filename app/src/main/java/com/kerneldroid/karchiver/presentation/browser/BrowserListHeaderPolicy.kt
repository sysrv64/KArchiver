package com.kerneldroid.karchiver.presentation.browser

internal const val BrowserSiftHeaderTag = "browser-sift-header"
internal const val BrowserPullInfoTag = "browser-pull-info"
internal const val BrowserFilesScrollTag = "browser-files-scroll"

/** A cleared in-flight listing is not evidence that the destination is empty.
 * Preserve the pane's last visible quick-filter strip until the new listing has settled. */
internal fun browserQuickChipsVisible(
    hasItems: Boolean,
    hasQuickFilter: Boolean,
    hasAccessIssue: Boolean,
    loading: Boolean,
    previouslyVisible: Boolean
): Boolean = !hasAccessIssue &&
    (hasQuickFilter || hasItems || (loading && previouslyVisible))

/** Chips, Sift and an access notice share exactly one ordinary lazy item. */
internal fun browserHasListHeader(hasChips: Boolean, hasSift: Boolean, hasAccessBanner: Boolean): Boolean =
    hasChips || hasSift || hasAccessBanner

/** P2R is above the lazy collection and does not consume a lazy item index. */
internal fun browserFileRowPrefix(hasHeader: Boolean, hasParentRow: Boolean): Int =
    (if (hasHeader) 1 else 0) + (if (hasParentRow) 1 else 0)

/** Only aligned, contiguous full-width list surfaces can form a segmented group. */
internal fun siftHeaderJoinsNextRow(
    statusVisible: Boolean,
    singleColumnList: Boolean,
    hasParentRow: Boolean,
    hasFiles: Boolean
): Boolean = statusVisible && singleColumnList && (hasParentRow || hasFiles)

internal const val SIFT_COMPLETION_HOLD_MILLIS = 2500L

/** A completion's expiry is anchored to the search, not to lazy-row composition time. */
internal fun siftCompletionRemainingMillis(completedAt: Long?, now: Long): Long =
    if (completedAt == null || completedAt > now || completedAt < 0L) 0L
    else (SIFT_COMPLETION_HOLD_MILLIS - (now - completedAt)).coerceAtLeast(0L)

internal const val BROWSER_EMPTY_MOTION_MILLIS = 180
internal const val BROWSER_CHIP_MODE_HIDDEN = 2

/** Keep an exiting strip as a normal lazy header until its height reaches zero.
 * Never drop the header on the same frame as the target changes to hidden. */
internal fun browserChipStripComposed(currentMode: Int, targetMode: Int): Boolean =
    currentMode != BROWSER_CHIP_MODE_HIDDEN || targetMode != BROWSER_CHIP_MODE_HIDDEN

/** Root empty states use the same scrolling host as populated and loading states.
 * Parent rows, Sift headers and explicit access errors retain their inline/blocked layouts. */
internal fun browserCenteredEmptyLayout(
    hasItems: Boolean,
    hasParent: Boolean,
    hasSift: Boolean,
    hasAccessIssue: Boolean
): Boolean = !hasItems && !hasParent && !hasSift && !hasAccessIssue

internal data class BrowserSizeCaption(val text: String?, val calculating: Boolean) {
    // New byte counts update in place; only the phase (or visibility) should animate.
    val motionKey: Int
        get() = when {
            text == null -> 0
            calculating -> 1
            else -> 2
        }
}
