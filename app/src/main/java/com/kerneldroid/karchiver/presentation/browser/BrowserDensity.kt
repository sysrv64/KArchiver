package com.kerneldroid.karchiver.presentation.browser

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Shared by the main browser, dual panes, library tabs and archive previews. Default keeps the existing layout. */
internal val LocalCompactBrowserRows = staticCompositionLocalOf { false }

// One set of density tokens for rows, grid cards, chips, dual panes and library tabs.
internal val CompactBrowserListPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp)
internal val CompactBrowserTextGap = 1.dp
internal val CompactBrowserMinimumRow = 48.dp
internal val CompactBrowserGridIcon = 40.dp
internal val CompactBrowserGridMinimum = 104.dp
internal val CompactChipSpacing = 6.dp
internal val CompactChipHeight = 28.dp
internal val CompactChipIconSize = 15.dp
internal val CompactChipMinTouch = 32.dp

@Composable
internal fun CompactChipStrip(content: @Composable () -> Unit) {
    val compact = LocalCompactBrowserRows.current
    if (compact) {
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides CompactChipMinTouch) {
            content()
        }
    } else {
        content()
    }
}

internal fun chipSpacing(compact: Boolean): Dp = if (compact) CompactChipSpacing else 8.dp
internal fun chipIconSize(compact: Boolean): Dp = if (compact) CompactChipIconSize else 18.dp
internal fun compactChipModifier(compact: Boolean): Modifier =
    if (compact) Modifier.heightIn(min = CompactChipHeight) else Modifier

@Composable
internal fun compactChipTextStyle(compact: Boolean): TextStyle =
    if (compact) MaterialTheme.typography.labelSmall else MaterialTheme.typography.labelLarge
