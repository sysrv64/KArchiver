package com.kerneldroid.karchiver.presentation.browser

internal const val BrowserSiftHeaderTag = "browser-sift-header"
internal const val BrowserPullInfoTag = "browser-pull-info"
internal const val BrowserFilesScrollTag = "browser-files-scroll"

/** Chips, Sift and an access notice share exactly one ordinary lazy item. */
internal fun browserHasListHeader(hasChips: Boolean, hasSift: Boolean, hasAccessBanner: Boolean): Boolean =
    hasChips || hasSift || hasAccessBanner

/** P2R is above the lazy collection and does not consume a lazy item index. */
internal fun browserFileRowPrefix(hasHeader: Boolean, hasParentRow: Boolean): Int =
    (if (hasHeader) 1 else 0) + (if (hasParentRow) 1 else 0)
