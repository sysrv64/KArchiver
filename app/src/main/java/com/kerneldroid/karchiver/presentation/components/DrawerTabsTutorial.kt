@file:OptIn(ExperimentalMaterial3Api::class)

package com.kerneldroid.karchiver.presentation.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.kerneldroid.karchiver.R
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun DrawerGuidePromptDialog(
    onStartGuide: () -> Unit,
    onSkip: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onSkip,
        icon = { Icon(AppSymbols.Menu, null) },
        title = {
            Text(stringResource(R.string.library_drawer_tutorial_title))
        },
        text = {
            Text(
                text = stringResource(R.string.library_drawer_guide_prompt_body),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        },
        confirmButton = {
            Button(onClick = onStartGuide) {
                Text(stringResource(R.string.library_drawer_guide_start))
            }
        },
        dismissButton = {
            TextButton(onClick = onSkip) {
                Text(stringResource(R.string.library_drawer_guide_skip))
            }
        }
    )
}

@Composable
fun DrawerAnimatedGuideOverlay(
    targetTabRect: Rect?,
    nextTabRect: Rect?,
    emptyAreaRect: Rect?,
    onDemoDragUpdate: (index: Int, offsetPx: Float) -> Unit,
    onDemoShowRemoveMenu: (show: Boolean) -> Unit,
    onDemoShowAddMenu: (offset: Offset?) -> Unit,
    onFinished: () -> Unit,
    modifier: Modifier = Modifier
) {
    val density = LocalDensity.current
    val primaryColor = MaterialTheme.colorScheme.primary
    val onPrimaryColor = MaterialTheme.colorScheme.onPrimary
    val onSurface = MaterialTheme.colorScheme.onSurface

    var step by remember { mutableIntStateOf(0) } // 0 = drag right, 1 = hold left remove, 2 = hold empty add

    val fingerX = remember { Animatable(0f) }
    val fingerY = remember { Animatable(0f) }
    val fingerAlpha = remember { Animatable(0f) }
    val pressScale = remember { Animatable(1f) }
    val rippleProgress = remember { Animatable(0f) }
    val highlightAlpha = remember { Animatable(0f) }
    val highlightLeft = remember { Animatable(0f) }
    val highlightTop = remember { Animatable(0f) }
    val highlightWidth = remember { Animatable(0f) }
    val highlightHeight = remember { Animatable(0f) }
    val dragOffsetAnim = remember { Animatable(0f) }

    DisposableEffect(Unit) {
        onDispose {
            onDemoDragUpdate(-1, 0f)
            onDemoShowRemoveMenu(false)
            onDemoShowAddMenu(null)
        }
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.16f))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = {}
            )
    ) {
        val widthPx = with(density) { maxWidth.toPx() }
        val heightPx = with(density) { maxHeight.toPx() }
        val insetPx = with(density) { 12.dp.toPx() }
        val leftZonePx = with(density) { 128.dp.toPx() }

        val ready = targetTabRect != null && targetTabRect.height > 1f
        LaunchedEffect(ready) {
            if (!ready) return@LaunchedEffect
            val r1 = targetTabRect!!
            val stepDy = if (nextTabRect != null && nextTabRect.top > r1.top) {
                nextTabRect.top - r1.top
            } else {
                r1.height
            }

            // Let drawer open animation finish cleanly
            delay(360L)

            // --- STEP 1: Real drag of tab 1 down & back ---
            step = 0
            val rightZoneLeft = (r1.left + leftZonePx).coerceAtMost(r1.right - insetPx)
            val rightZoneWidth = (r1.right - insetPx - rightZoneLeft).coerceAtLeast(with(density) { 64.dp.toPx() })
            val dragX = rightZoneLeft + rightZoneWidth * 0.5f
            val startY = r1.center.y

            fingerX.snapTo(dragX)
            fingerY.snapTo(startY)
            highlightLeft.snapTo(rightZoneLeft)
            highlightTop.snapTo(r1.top + with(density) { 2.dp.toPx() })
            highlightWidth.snapTo(rightZoneWidth)
            highlightHeight.snapTo((r1.height - with(density) { 4.dp.toPx() }).coerceAtLeast(1f))

            fingerAlpha.animateTo(1f, tween(220))
            pressScale.animateTo(0.82f, tween(160))
            launch {
                rippleProgress.snapTo(0f)
                rippleProgress.animateTo(1f, tween(420, easing = FastOutSlowInEasing))
            }
            highlightAlpha.animateTo(1f, tween(200))
            onDemoDragUpdate(1, 0f)
            delay(260L)

            // Drag real tab down 1 slot
            dragOffsetAnim.snapTo(0f)
            highlightAlpha.animateTo(0f, tween(140))
            val dragDownJob = launch {
                dragOffsetAnim.animateTo(stepDy, tween(620, easing = FastOutSlowInEasing)) {
                    onDemoDragUpdate(1, value)
                }
            }
            fingerY.animateTo(startY + stepDy, tween(620, easing = FastOutSlowInEasing))
            dragDownJob.join()
            delay(320L)

            // Return real tab smoothly to original slot so user order stays untouched
            val dragBackJob = launch {
                dragOffsetAnim.animateTo(0f, tween(460, easing = FastOutSlowInEasing)) {
                    onDemoDragUpdate(1, value)
                }
            }
            fingerY.animateTo(startY, tween(460, easing = FastOutSlowInEasing))
            dragBackJob.join()
            onDemoDragUpdate(-1, 0f)
            pressScale.animateTo(1f, tween(140))
            delay(220L)

            // --- STEP 2: Hold left zone (icon/label) -> open REAL remove menu ---
            step = 1
            val leftHighlightLeft = r1.left + insetPx
            val leftHighlightWidth = (leftZonePx - insetPx).coerceAtMost(r1.width * 0.55f)
            val leftX = leftHighlightLeft + leftHighlightWidth * 0.48f

            highlightLeft.snapTo(leftHighlightLeft)
            highlightTop.snapTo(r1.top + with(density) { 2.dp.toPx() })
            highlightWidth.snapTo(leftHighlightWidth)
            highlightHeight.snapTo((r1.height - with(density) { 4.dp.toPx() }).coerceAtLeast(1f))

            launch { fingerX.animateTo(leftX, tween(340, easing = FastOutSlowInEasing)) }
            fingerY.animateTo(startY, tween(340, easing = FastOutSlowInEasing))

            pressScale.animateTo(0.82f, tween(160))
            launch {
                rippleProgress.snapTo(0f)
                rippleProgress.animateTo(1f, tween(420, easing = FastOutSlowInEasing))
            }
            highlightAlpha.animateTo(1f, tween(200))
            delay(320L)

            // Open the REAL DropdownMenuPopup on tab 1
            onDemoShowRemoveMenu(true)
            delay(1150L)
            onDemoShowRemoveMenu(false)

            pressScale.animateTo(1f, tween(140))
            highlightAlpha.animateTo(0f, tween(180))
            delay(200L)

            // --- STEP 3: Hold empty area -> open REAL restore menu ---
            step = 2
            val captionReservePx = with(density) { 150.dp.toPx() }
            val emptyTop = emptyAreaRect?.top ?: (r1.bottom + stepDy * 3f)
            val emptyBottom = (emptyAreaRect?.bottom ?: (heightPx - captionReservePx))
                .coerceAtMost(heightPx - captionReservePx)
            val emptyCenterY = ((emptyTop + emptyBottom) * 0.5f)
                .coerceIn(emptyTop + with(density) { 28.dp.toPx() }, (heightPx - captionReservePx).coerceAtLeast(emptyTop + with(density) { 28.dp.toPx() }))
            val emptyX = widthPx * 0.45f
            val emptyBoxH = with(density) { 64.dp.toPx() }

            highlightLeft.snapTo(insetPx)
            highlightTop.snapTo(emptyCenterY - emptyBoxH / 2f)
            highlightWidth.snapTo((widthPx - insetPx * 2f).coerceAtLeast(1f))
            highlightHeight.snapTo(emptyBoxH)

            launch { fingerX.animateTo(emptyX, tween(360, easing = FastOutSlowInEasing)) }
            fingerY.animateTo(emptyCenterY, tween(360, easing = FastOutSlowInEasing))

            pressScale.animateTo(0.82f, tween(160))
            launch {
                rippleProgress.snapTo(0f)
                rippleProgress.animateTo(1f, tween(420, easing = FastOutSlowInEasing))
            }
            highlightAlpha.animateTo(0.9f, tween(200))
            delay(320L)

            // Open the REAL restore DropdownMenuPopup at the finger coordinates
            onDemoShowAddMenu(Offset(emptyX, emptyCenterY))
            delay(1150L)
            onDemoShowAddMenu(null)

            pressScale.animateTo(1f, tween(140))
            highlightAlpha.animateTo(0f, tween(180))
            fingerAlpha.animateTo(0f, tween(220))
            delay(120L)
            onFinished()
        }

        // Pixel-exact highlight + touch circle + hold ripple
        Canvas(modifier = Modifier.fillMaxSize()) {
            val hAlpha = highlightAlpha.value
            if (hAlpha > 0.01f) {
                val radius = with(density) { 28.dp.toPx() }
                val topLeft = Offset(highlightLeft.value, highlightTop.value)
                val boxSize = Size(highlightWidth.value, highlightHeight.value)
                drawRoundRect(
                    color = primaryColor.copy(alpha = 0.20f * hAlpha),
                    topLeft = topLeft,
                    size = boxSize,
                    cornerRadius = CornerRadius(radius, radius)
                )
                drawRoundRect(
                    color = primaryColor.copy(alpha = 0.85f * hAlpha),
                    topLeft = topLeft,
                    size = boxSize,
                    cornerRadius = CornerRadius(radius, radius),
                    style = Stroke(width = with(density) { 2.dp.toPx() })
                )
            }

            val fAlpha = fingerAlpha.value
            if (fAlpha > 0.01f) {
                val center = Offset(fingerX.value, fingerY.value)
                val baseR = with(density) { 17.dp.toPx() }
                val rip = rippleProgress.value
                if (rip in 0.01f..0.99f) {
                    drawCircle(
                        color = primaryColor.copy(alpha = (1f - rip) * 0.55f * fAlpha),
                        radius = baseR + with(density) { 26.dp.toPx() } * rip,
                        center = center,
                        style = Stroke(width = with(density) { 2.5.dp.toPx() })
                    )
                }
                drawCircle(
                    color = primaryColor.copy(alpha = 0.92f * fAlpha),
                    radius = baseR * pressScale.value,
                    center = center
                )
                drawCircle(
                    color = onPrimaryColor.copy(alpha = 0.95f * fAlpha),
                    radius = baseR * 0.36f * pressScale.value,
                    center = center
                )
            }
        }

        // Bottom caption card with step indicator & Skip button
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = 6.dp,
            shadowElevation = 8.dp,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 12.dp, vertical = 14.dp)
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "${step + 1} / 3",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = primaryColor
                    )
                    TextButton(onClick = onFinished) {
                        Text(stringResource(R.string.library_drawer_guide_skip))
                    }
                }
                AnimatedContent(
                    targetState = step,
                    transitionSpec = { fadeIn(tween(180)) togetherWith fadeOut(tween(140)) },
                    label = "guideStepText"
                ) { currentStep ->
                    val textRes = when (currentStep) {
                        0 -> R.string.library_drawer_tutorial_move
                        1 -> R.string.library_drawer_tutorial_remove
                        else -> R.string.library_drawer_tutorial_add
                    }
                    Text(
                        text = stringResource(textRes),
                        style = MaterialTheme.typography.bodyMedium,
                        color = onSurface
                    )
                }
            }
        }
    }
}
