@file:OptIn(
    ExperimentalMaterial3Api::class,
    ExperimentalMaterial3ExpressiveApi::class
)

package com.kerneldroid.karchiver.presentation.components

import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.kerneldroid.karchiver.R

@Composable
fun ScrollTopButton(
    visible: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    standalone: Boolean = false
) {
    val motionScheme = MaterialTheme.motionScheme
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
            // Match FloatingActionButtonMenu's internal 16.dp horizontal/bottom inset so standalone
            // scroll-to-top FABs align identically to the main Create FAB in BrowserScreen.
            Box(modifier = Modifier.padding(end = 16.dp, bottom = 16.dp)) {
                FloatingActionButton(
                    onClick = onClick,
                    containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                    contentColor = MaterialTheme.colorScheme.onTertiaryContainer
                ) {
                    Icon(AppSymbols.KeyboardArrowUp, stringResource(R.string.browser_scroll_to_top))
                }
            }
        } else {
            Box(modifier = Modifier.padding(start = 12.dp, top = 12.dp, end = 12.dp, bottom = 6.dp)) {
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
