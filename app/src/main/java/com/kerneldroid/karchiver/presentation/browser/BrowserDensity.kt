package com.kerneldroid.karchiver.presentation.browser

import androidx.compose.runtime.staticCompositionLocalOf

/** Shared by the main browser, dual panes and archive previews. Default keeps the existing layout. */
internal val LocalCompactBrowserRows = staticCompositionLocalOf { false }
