@file:OptIn(ExperimentalMaterial3Api::class)

package com.kerneldroid.karchiver.presentation.components

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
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
import androidx.compose.runtime.rememberUpdatedState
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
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
    targetTabIndex: Int,
    targetTabRect: Rect?,
    nextTabRect: Rect?,
    emptyAreaRect: Rect?,
    onDemoDragUpdate: (index: Int, offsetPx: Float) -> Unit,
    onDemoShowRemoveMenu: (show: Boolean) -> Unit,
    onDemoShowAddMenu: (offset: Offset?) -> Unit,
    onFinished: () -> Unit,
    onRevealEmptyArea: suspend () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val density = LocalDensity.current
    val primaryColor = MaterialTheme.colorScheme.primary
    val onPrimaryColor = MaterialTheme.colorScheme.onPrimary
    val onSurface = MaterialTheme.colorScheme.onSurface

    var step by remember { mutableIntStateOf(0) }
    var captionHeightPx by remember { mutableIntStateOf(0) }
    val latestTarget by rememberUpdatedState(targetTabRect)
    val latestNext by rememberUpdatedState(nextTabRect)
    val latestEmptyArea by rememberUpdatedState(emptyAreaRect)
    val latestCaptionHeight by rememberUpdatedState(captionHeightPx)
    val latestRevealEmptyArea by rememberUpdatedState(onRevealEmptyArea)
    val latestFinished by rememberUpdatedState(onFinished)
    BackHandler { latestFinished() }

    val fingerX = remember { Animatable(0f) }
    val fingerY = remember { Animatable(0f) }
    val fingerAlpha = remember { Animatable(0f) }
    val pressScale = remember { Animatable(1f) }
    val rippleProgress = remember { Animatable(1f) }
    val highlightAlpha = remember { Animatable(0f) }
    val highlightLeft = remember { Animatable(0f) }
    val highlightTop = remember { Animatable(0f) }
    val highlightWidth = remember { Animatable(0f) }
    val highlightHeight = remember { Animatable(0f) }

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
            .background(Color.Black.copy(alpha = 0.10f))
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

        val ready = targetTabRect != null && targetTabRect.height > 1f && captionHeightPx > 0
        LaunchedEffect(ready, widthPx, heightPx, targetTabIndex) {
            if (!ready) return@LaunchedEffect
            // Wait until the drawer has settled before reading the real row bounds.
            delay(300L)
            val row = latestTarget ?: return@LaunchedEffect
            val adjacent = latestNext
            val dragDistance = adjacent?.let { it.center.y - row.center.y } ?: 0f
            val zoneBoundary = (row.left + leftZonePx).coerceIn(row.left, row.right)
            val right = (row.right - insetPx).coerceAtLeast(zoneBoundary)
            val startY = row.center.y
            val minHighlightHeight = with(density) { 4.dp.toPx() }

            suspend fun highlight(left: Float, top: Float, width: Float, height: Float) {
                highlightLeft.snapTo(left)
                highlightTop.snapTo(top)
                highlightWidth.snapTo(width.coerceAtLeast(1f))
                highlightHeight.snapTo(height.coerceAtLeast(1f))
            }

            suspend fun press() {
                rippleProgress.snapTo(0f)
                launch {
                    rippleProgress.animateTo(1f, tween(540, easing = FastOutSlowInEasing))
                }
                launch { pressScale.animateTo(0.76f, tween(180)) }
                highlightAlpha.animateTo(1f, tween(200))
                delay(350L)
            }

            suspend fun release() {
                launch { pressScale.animateTo(1f, tween(180)) }
                highlightAlpha.animateTo(0f, tween(180))
            }

            suspend fun moveFinger(x: Float, y: Float, duration: Int = 360) {
                val moveX = launch { fingerX.animateTo(x, tween(duration, easing = FastOutSlowInEasing)) }
                fingerY.animateTo(y, tween(duration, easing = FastOutSlowInEasing))
                moveX.join()
            }

            try {
                step = 0
                fingerX.snapTo((zoneBoundary + right) / 2f)
                fingerY.snapTo(startY)
                highlight(zoneBoundary, row.top + minHighlightHeight / 2f,
                    right - zoneBoundary, row.height - minHighlightHeight)
                fingerAlpha.animateTo(1f, tween(220))
                press()
                if (kotlin.math.abs(dragDistance) > 1f) {
                    onDemoDragUpdate(targetTabIndex, 0f)
                    highlightAlpha.animateTo(0f, tween(120))
                    // A single animation drives both the touch and the moving tab.
                    fingerY.animateTo(startY + dragDistance, tween(650, easing = FastOutSlowInEasing)) {
                        onDemoDragUpdate(targetTabIndex, value - startY)
                    }
                    delay(260L)
                    fingerY.animateTo(startY, tween(520, easing = FastOutSlowInEasing)) {
                        onDemoDragUpdate(targetTabIndex, value - startY)
                    }
                    onDemoDragUpdate(-1, 0f)
                }
                release()
                delay(230L)

                step = 1
                val left = row.left + insetPx
                val leftWidth = (zoneBoundary - left).coerceAtLeast(1f)
                highlight(left, row.top + minHighlightHeight / 2f, leftWidth, row.height - minHighlightHeight)
                moveFinger(left + leftWidth / 2f, startY)
                press()
                onDemoShowRemoveMenu(true)
                delay(1250L)
                onDemoShowRemoveMenu(false)
                release()
                delay(200L)

                step = 2
                val minimumSpace = with(density) { 56.dp.toPx() }
                fun visibleEmptyArea(): Rect? {
                    val area = latestEmptyArea ?: return null
                    val top = area.top.coerceAtLeast(insetPx)
                    val bottom = area.bottom.coerceAtMost(heightPx - latestCaptionHeight - insetPx)
                    return if (bottom - top >= minimumSpace) {
                        Rect(area.left.coerceAtLeast(0f), top, area.right.coerceAtMost(widthPx), bottom)
                    } else null
                }
                if (visibleEmptyArea() == null) {
                    latestRevealEmptyArea()
                    delay(120L)
                }
                val empty = visibleEmptyArea()
                if (empty != null) {
                    val center = empty.center
                    val highlightHeight = with(density) { 56.dp.toPx() }.coerceAtMost(empty.height)
                    highlight(empty.left + insetPx, center.y - highlightHeight / 2f,
                        empty.width - 2f * insetPx, highlightHeight)
                    moveFinger(center.x, center.y, 430)
                    press()
                    onDemoShowAddMenu(center)
                    delay(1250L)
                    onDemoShowAddMenu(null)
                    release()
                } else {
                    // Small windows may not have enough room for a safe touch target.
                    delay(1100L)
                }
                fingerAlpha.animateTo(0f, tween(220))
                latestFinished()
            } finally {
                onDemoDragUpdate(-1, 0f)
                onDemoShowRemoveMenu(false)
                onDemoShowAddMenu(null)
            }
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
                val baseR = with(density) { 14.dp.toPx() }
                val rip = rippleProgress.value
                if (rip in 0.01f..0.99f) {
                    drawCircle(
                        color = primaryColor.copy(alpha = (1f - rip) * 0.55f * fAlpha),
                        radius = baseR + with(density) { 20.dp.toPx() } * rip,
                        center = center,
                        style = Stroke(width = with(density) { 2.dp.toPx() })
                    )
                }
                drawCircle(
                    color = primaryColor.copy(alpha = 0.92f * fAlpha),
                    radius = baseR * pressScale.value,
                    center = center
                )
                drawCircle(
                    color = onPrimaryColor.copy(alpha = 0.95f * fAlpha),
                    radius = baseR * 0.42f * pressScale.value,
                    center = center
                )
            }
        }

        // Dock the caption to the drawer itself. The drawer clips its own outer corners.
        Surface(
            shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .onSizeChanged { captionHeightPx = it.height }
                .testTag("drawerGuideCaption")
        ) {
            Column(
                modifier = Modifier
                    .navigationBarsPadding()
                    .padding(start = 20.dp, end = 12.dp, top = 4.dp, bottom = 16.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                            repeat(3) { index ->
                                Box(
                                    Modifier
                                        .width(if (index == step) 16.dp else 6.dp)
                                        .height(4.dp)
                                        .clip(RoundedCornerShape(2.dp))
                                        .background(if (index <= step) primaryColor else MaterialTheme.colorScheme.outlineVariant)
                                )
                            }
                        }
                        Text(
                            text = "${step + 1} / 3",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = primaryColor
                        )
                    }
                    TextButton(onClick = { latestFinished() }, modifier = Modifier.testTag("drawerGuideSkip")) {
                        Text(stringResource(R.string.library_drawer_guide_skip))
                    }
                }
                AnimatedContent(
                    targetState = step,
                    transitionSpec = {
                        (fadeIn(tween(200)) + slideInVertically(tween(240)) { it / 5 }) togetherWith
                            (fadeOut(tween(140)) + slideOutVertically(tween(180)) { -it / 5 })
                    },
                    label = "guideStepText"
                ) { currentStep ->
                    val textRes = when (currentStep) {
                        0 -> R.string.library_drawer_tutorial_move
                        1 -> R.string.library_drawer_tutorial_remove
                        else -> R.string.library_drawer_tutorial_add
                    }
                    Text(
                        text = stringResource(textRes),
                        modifier = Modifier.padding(end = 8.dp).testTag("drawerGuideInstruction"),
                        style = MaterialTheme.typography.bodyMedium,
                        color = onSurface
                    )
                }
            }
        }
    }
}
