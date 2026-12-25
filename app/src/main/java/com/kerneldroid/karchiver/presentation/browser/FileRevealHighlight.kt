package com.kerneldroid.karchiver.presentation.browser

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.ui.theme.KArchiverMotion
import com.kerneldroid.karchiver.ui.theme.LocalMicroAnimationsEnabled

/** Same short accent pulse as the elevation settings reveal. */
@Composable
internal fun Modifier.fileRevealHighlight(active: Boolean): Modifier {
    if (!active) return this
    val animated = LocalMicroAnimationsEnabled.current && KArchiverMotion.enabled
    val alpha = remember { Animatable(if (animated) 0f else 0.22f) }
    val color = MaterialTheme.colorScheme.primary
    val description = stringResource(R.string.library_file_highlighted)
    LaunchedEffect(animated) {
        if (animated) repeat(2) {
            alpha.animateTo(0.22f, tween(180))
            alpha.animateTo(0f, tween(500))
        } else alpha.snapTo(0.22f)
    }
    return semantics {
        stateDescription = description
        liveRegion = LiveRegionMode.Polite
    }.drawWithContent {
        drawContent()
        drawRoundRect(color.copy(alpha = alpha.value), cornerRadius = CornerRadius(12.dp.toPx()))
    }
}
