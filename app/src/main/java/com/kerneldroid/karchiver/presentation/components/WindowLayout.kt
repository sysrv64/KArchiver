package com.kerneldroid.karchiver.presentation.components

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

enum class WindowWidthClass {
    COMPACT,
    MEDIUM,
    EXPANDED
}

data class AdaptiveLayoutInfo(
    val widthClass: WindowWidthClass,
    val widthDp: Dp
) {
    val isExpanded: Boolean get() = widthClass == WindowWidthClass.EXPANDED
    val isMediumOrExpanded: Boolean get() = widthClass != WindowWidthClass.COMPACT
}

@Composable
fun rememberAdaptiveLayoutInfo(): AdaptiveLayoutInfo {
    val widthDp = LocalConfiguration.current.screenWidthDp.dp
    val widthClass = when {
        widthDp >= 840.dp -> WindowWidthClass.EXPANDED
        widthDp >= 600.dp -> WindowWidthClass.MEDIUM
        else -> WindowWidthClass.COMPACT
    }
    return AdaptiveLayoutInfo(widthClass = widthClass, widthDp = widthDp)
}

fun isChromeOsDevice(context: Context): Boolean {
    val pm = context.packageManager
    return pm.hasSystemFeature("org.chromium.arc") ||
        pm.hasSystemFeature("org.chromium.arc.device_management")
}
