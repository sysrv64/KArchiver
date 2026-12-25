@file:OptIn(
    ExperimentalMaterial3Api::class,
    ExperimentalMaterial3ExpressiveApi::class
)

package com.kerneldroid.karchiver.presentation.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.ui.theme.KArchiverMotion

@Composable
fun ScrollTopButton(
    visible: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    standalone: Boolean = false
) {
    val motionScheme = MaterialTheme.motionScheme
    val translucent = LocalTranslucentFab.current
    val fabAlpha by animateFloatAsState(
        targetValue = if (translucent) 0.72f else 1f,
        animationSpec = KArchiverMotion.fastFade,
        label = "scrollTopFabAlpha"
    )
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = slideInVertically(
            initialOffsetY = { it / 2 },
            animationSpec = motionScheme.fastSpatialSpec()
        ) + scaleIn(
            initialScale = 0.82f,
            animationSpec = motionScheme.fastSpatialSpec()
        ) + fadeIn(
            animationSpec = motionScheme.fastEffectsSpec()
        ),
        exit = slideOutVertically(
            targetOffsetY = { it / 2 },
            animationSpec = motionScheme.fastSpatialSpec()
        ) + scaleOut(
            targetScale = 0.82f,
            animationSpec = motionScheme.fastSpatialSpec()
        ) + fadeOut(
            animationSpec = motionScheme.fastEffectsSpec()
        )
    ) {
        if (standalone) {
            // Keep 16.dp padding inside the alpha graphicsLayer so the offscreen buffer
            // never clips the FAB shadow halo, while end/bottom match CreateFabMenu.
            Box(
                modifier = Modifier
                    .graphicsLayer { alpha = fabAlpha }
                    .padding(16.dp)
            ) {
                FloatingActionButton(
                    onClick = onClick,
                    containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                    contentColor = MaterialTheme.colorScheme.onTertiaryContainer
                ) {
                    Icon(AppSymbols.KeyboardArrowUp, stringResource(R.string.browser_scroll_to_top))
                }
            }
        } else {
            // All-side shadow-bleed buffer inside alpha graphicsLayer prevents clipped halos.
            Box(
                modifier = Modifier
                    .graphicsLayer { alpha = fabAlpha }
                    .padding(start = 16.dp, top = 16.dp, end = 16.dp, bottom = 10.dp)
            ) {
                SmallFloatingActionButton(
                    onClick = onClick,
                    containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                    contentColor = MaterialTheme.colorScheme.onTertiaryContainer
                ) {
                    Icon(AppSymbols.KeyboardArrowUp, stringResource(R.string.browser_scroll_to_top))
                }
            }
        }
    }
}
