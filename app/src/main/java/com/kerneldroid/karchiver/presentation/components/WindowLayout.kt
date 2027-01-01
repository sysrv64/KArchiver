package com.kerneldroid.karchiver.presentation.components

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.material3.adaptive.ExperimentalMaterial3AdaptiveApi
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfoV2
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.Dp
import androidx.window.core.layout.WindowSizeClass

enum class WindowWidthClass {
    COMPACT,
    MEDIUM,
    EXPANDED
}

data class AdaptiveLayoutInfo(
    val widthClass: WindowWidthClass,
    val widthDp: Dp,
    val windowSizeClass: WindowSizeClass
) {
    val isExpanded: Boolean get() = widthClass == WindowWidthClass.EXPANDED
    val isMediumOrExpanded: Boolean get() = widthClass != WindowWidthClass.COMPACT
}

@OptIn(ExperimentalMaterial3AdaptiveApi::class)
@Composable
fun rememberAdaptiveLayoutInfo(): AdaptiveLayoutInfo {
    val windowSizeClass = currentWindowAdaptiveInfoV2().windowSizeClass
    val widthDp = LocalWindowInfo.current.containerDpSize.width
    val widthClass = when {
        windowSizeClass.isWidthAtLeastBreakpoint(WindowSizeClass.WIDTH_DP_EXPANDED_LOWER_BOUND) ->
            WindowWidthClass.EXPANDED
        windowSizeClass.isWidthAtLeastBreakpoint(WindowSizeClass.WIDTH_DP_MEDIUM_LOWER_BOUND) ->
            WindowWidthClass.MEDIUM
        else -> WindowWidthClass.COMPACT
    }
    return AdaptiveLayoutInfo(
        widthClass = widthClass,
        widthDp = widthDp,
        windowSizeClass = windowSizeClass
    )
}

/**
 * Detects native Android desktop PC form factors (e.g. Googlebook OS / Android 17 Desktop).
 */
fun isDesktopPcDevice(context: Context): Boolean {
    val pm = context.packageManager
    val pcFeature = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
        PackageManager.FEATURE_PC
    } else {
        "android.hardware.type.pc"
    }
    return pm.hasSystemFeature(pcFeature)
}

/**
 * Detects ChromeOS ARCVM / ARC++ Android containers.
 */
fun isChromeOsArcvm(context: Context): Boolean {
    val pm = context.packageManager
    return pm.hasSystemFeature("org.chromium.arc") ||
        pm.hasSystemFeature("org.chromium.arc.device_management")
}
