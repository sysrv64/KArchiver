package com.kerneldroid.karchiver.presentation.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import com.kerneldroid.karchiver.ui.theme.LocalMicroAnimationsEnabled
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

private val TopCornerRadius = 32.dp
private val WideScreenThreshold = 840.dp
private val WideContentMaxWidth = 840.dp
private const val BAR_TINT_MILLIS = 600

@Composable
fun RoundedTopScaffold(
    modifier: Modifier = Modifier,
    barLifted: Boolean = false,
    topBar: @Composable () -> Unit = {},
    floatingActionButton: @Composable () -> Unit = {},
    snackbarHost: @Composable () -> Unit = {},
    contentOverlay: @Composable () -> Unit = {},
    content: @Composable (PaddingValues) -> Unit
) {
    val layoutDirection = LocalLayoutDirection.current
    val bandColor by animateColorAsState(
        targetValue = if (barLifted) MaterialTheme.colorScheme.surfaceContainer
        else MaterialTheme.colorScheme.surface,
        animationSpec = if (LocalMicroAnimationsEnabled.current) tween(BAR_TINT_MILLIS) else snap(),
        label = "barBand"
    )
    Scaffold(
        modifier = modifier,
        containerColor = bandColor,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = topBar,
        floatingActionButton = floatingActionButton,
        snackbarHost = snackbarHost
    ) { innerPadding ->
        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val maxContentWidth: Dp =
                if (maxWidth >= WideScreenThreshold) WideContentMaxWidth else Dp.Unspecified
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.TopCenter
            ) {
                Surface(
                    modifier = Modifier
                        .fillMaxSize()
                        .widthIn(max = maxContentWidth)
                        .padding(top = innerPadding.calculateTopPadding()),
                    shape = RoundedCornerShape(topStart = TopCornerRadius, topEnd = TopCornerRadius),
                    color = MaterialTheme.colorScheme.surface
                ) {
                    content(
                        PaddingValues(
                            start = innerPadding.calculateStartPadding(layoutDirection),
                            end = innerPadding.calculateEndPadding(layoutDirection),
                            bottom = innerPadding.calculateBottomPadding()
                        )
                    )
                }
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(top = innerPadding.calculateTopPadding())
                ) {
                    contentOverlay()
                }
            }
        }
    }
}
