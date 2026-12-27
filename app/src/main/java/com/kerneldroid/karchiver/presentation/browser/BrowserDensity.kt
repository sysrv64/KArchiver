package com.kerneldroid.karchiver.presentation.browser

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.unit.dp

/** Shared by the main browser, dual panes and archive previews. Default keeps the existing layout. */
internal val LocalCompactBrowserRows = staticCompositionLocalOf { false }

// One set of density tokens for the parent, regular files, dual panes and previews.
internal val CompactBrowserListPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp)
internal val CompactBrowserTextGap = 1.dp
internal val CompactBrowserMinimumRow = 48.dp
internal val CompactBrowserGridIcon = 40.dp
internal val CompactBrowserGridMinimum = 104.dp
