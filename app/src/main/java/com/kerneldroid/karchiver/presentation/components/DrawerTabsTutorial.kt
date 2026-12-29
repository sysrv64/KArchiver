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
import com.kerneldroid.karchiver.presentation.components.StableAlertDialog as AlertDialog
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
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
    targetTouchRect: Rect?,
    targetLabelRect: Rect?,
    nextTabRect: Rect?,
    emptyAreaRect: Rect?,
    onDemoDragUpdate: (index: Int, offsetPx: Float) -> Unit,
    onDemoShowRemoveMenu: (show: Boolean) -> Unit,
    onDemoShowAddMenu: (offset: Offset?) -> Unit,
    onFinished: () -> Unit,
    onRevealEmptyArea: suspend () -> Unit = {},
    canRestoreTabs: Boolean = true,
    favoriteToggleRect: Rect? = null,
    favoriteRowRect: Rect? = null,
    nextFavoriteRowRect: Rect? = null,
    onShowFavoriteDemo: (Boolean) -> Unit = {},
    onDemoFavoriteCollapsed: (Boolean) -> Unit = {},
    onDemoFavoriteDrag: (Int, Float) -> Unit = { _, _ -> },
    onRevealFavorites: suspend () -> Unit = {},
    onCaptionHeightChanged: (Int) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val density = LocalDensity.current
    val primaryColor = MaterialTheme.colorScheme.primary
    val onPrimaryColor = MaterialTheme.colorScheme.onPrimary
    val onSurface = MaterialTheme.colorScheme.onSurface

    var step by remember { mutableIntStateOf(0) }
    var captionHeightPx by remember { mutableIntStateOf(0) }
    val latestTarget by rememberUpdatedState(targetTabRect)
    val latestTouch by rememberUpdatedState(targetTouchRect)
    val latestLabel by rememberUpdatedState(targetLabelRect)
    val latestNext by rememberUpdatedState(nextTabRect)
    val latestEmptyArea by rememberUpdatedState(emptyAreaRect)
    val latestCaptionHeight by rememberUpdatedState(captionHeightPx)
    val latestRevealEmptyArea by rememberUpdatedState(onRevealEmptyArea)
    val latestFinished by rememberUpdatedState(onFinished)
    val latestFavoriteToggle by rememberUpdatedState(favoriteToggleRect)
    val latestFavoriteRow by rememberUpdatedState(favoriteRowRect)
    val latestNextFavoriteRow by rememberUpdatedState(nextFavoriteRowRect)
    val latestRevealFavorites by rememberUpdatedState(onRevealFavorites)
    val latestCanRestore by rememberUpdatedState(canRestoreTabs)
    BackHandler { latestFinished() }

    val fingerX = remember { Animatable(0f) }
    val fingerY = remember { Animatable(0f) }
    val fingerAlpha = remember { Animatable(0f) }
    val pressScale = remember { Animatable(1f) }
    val rippleProgress = remember { Animatable(1f) }
    val highlightAlpha = remember { Animatable(0f) }
    var highlightReorder by remember { mutableStateOf<Boolean?>(null) }

    DisposableEffect(Unit) {
        onDispose {
            onDemoDragUpdate(-1, 0f)
            onDemoShowRemoveMenu(false)
            onDemoShowAddMenu(null)
            onDemoFavoriteDrag(-1, 0f)
            onShowFavoriteDemo(false)
        }
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .clipToBounds()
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
        val leftZonePx = with(density) { DrawerLongPressZoneWidth.toPx() }
        val cornerRadiusPx = with(density) { DrawerItemCornerRadius.toPx() }
        val outlineWidthPx = with(density) { 1.5.dp.toPx() }

        val ready = targetTabRect != null && targetTabRect.height > 1f &&
            targetTouchRect != null && targetLabelRect != null && captionHeightPx > 0
        LaunchedEffect(ready, widthPx, heightPx, targetTabIndex) {
            if (!ready) return@LaunchedEffect
            // Wait until the drawer has settled before reading the real row bounds.
            delay(300L)
            val row = latestTarget ?: return@LaunchedEffect
            val adjacent = latestNext
            val dragDistance = adjacent?.let { it.center.y - row.center.y } ?: 0f
            fun target(reorder: Boolean): DrawerGuideTarget? {
                val currentRow = latestTarget ?: return null
                val touch = latestTouch ?: return null
                val label = latestLabel ?: return null
                val viewport = Rect(0f, 0f, widthPx, (heightPx - latestCaptionHeight).coerceAtLeast(0f))
                return drawerGuideTarget(currentRow, touch, label, viewport, leftZonePx, reorder)
            }
            val dragTarget = target(true)
            if (dragTarget == null || target(false) == null) {
                latestFinished()
                return@LaunchedEffect
            }
            val startY = dragTarget.press.y

            suspend fun press() {
                rippleProgress.snapTo(0f)
                launch {
                    rippleProgress.animateTo(1f, tween(540, easing = FastOutSlowInEasing))
                }
                launch { pressScale.animateTo(0.76f, tween(180)) }
                if (highlightReorder != null) highlightAlpha.animateTo(1f, tween(200))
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
                highlightReorder = true
                fingerX.snapTo(dragTarget.press.x)
                fingerY.snapTo(startY)
                launch { fingerAlpha.animateTo(1f, tween(200)) }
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
                // The drag changes the row transform. Resolve its real label again after settling.
                target(false)?.let { removeTarget ->
                    highlightReorder = false
                    moveFinger(removeTarget.press.x, removeTarget.press.y)
                    press()
                    onDemoShowRemoveMenu(true)
                    delay(1250L)
                    onDemoShowRemoveMenu(false)
                    release()
                }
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
                    highlightReorder = null
                    moveFinger(center.x, center.y, 430)
                    press()
                    if (latestCanRestore) {
                        onDemoShowAddMenu(center)
                        delay(1000L)
                        onDemoShowAddMenu(null)
                    }
                    release()
                } else {
                    // Small windows may not have enough room for a safe touch target.
                    delay(1100L)
                }
                step = 3
                highlightReorder = null
                onShowFavoriteDemo(true)
                onDemoFavoriteCollapsed(false)
                delay(200L)
                latestRevealFavorites()
                delay(250L)
                val toggle = latestFavoriteToggle
                val visibleBottom = heightPx - latestCaptionHeight
                fun visible(rect: Rect?) = rect != null && rect.top >= 0f && rect.bottom <= visibleBottom &&
                    rect.left >= 0f && rect.right <= widthPx
                if (toggle != null && visible(toggle)) {
                    moveFinger(toggle.center.x, toggle.center.y)
                    press()
                    onDemoFavoriteCollapsed(true)
                    release()
                    delay(500L)
                    press()
                    onDemoFavoriteCollapsed(false)
                    release()
                    delay(500L)
                }
                val favorite = latestFavoriteRow
                val nextFavorite = latestNextFavoriteRow
                step = 4
                if (favorite != null && nextFavorite != null && visible(favorite) && visible(nextFavorite)) {
                    val x = favorite.center.x
                    val y = favorite.center.y
                    moveFinger(x, y)
                    press()
                    val distance = nextFavorite.center.y - y
                    onDemoFavoriteDrag(0, 0f)
                    fingerY.animateTo(y + distance, tween(650, easing = FastOutSlowInEasing)) {
                        onDemoFavoriteDrag(0, value - y)
                    }
                    delay(280L)
                    fingerY.animateTo(y, tween(480, easing = FastOutSlowInEasing)) {
                        onDemoFavoriteDrag(0, value - y)
                    }
                    onDemoFavoriteDrag(-1, 0f)
                    release()
                }
                delay(850L)
                fingerAlpha.animateTo(0f, tween(220))
                latestFinished()
            } finally {
                onDemoDragUpdate(-1, 0f)
                onDemoShowRemoveMenu(false)
                onDemoShowAddMenu(null)
                onDemoFavoriteDrag(-1, 0f)
                onShowFavoriteDemo(false)
            }
        }

        // Draw the complete selection in a single coordinate space; the stroke stays inside it.
        Canvas(modifier = Modifier.fillMaxSize()) {
            val hAlpha = highlightAlpha.value
            // Read the live measured item, including any layout/graphics transform, every draw.
            val bounds = when (highlightReorder) {
                true -> latestTouch
                false -> latestLabel
                null -> null
            }?.takeIf { it.left >= 0f && it.top >= 0f && it.right <= size.width &&
                it.bottom <= size.height - latestCaptionHeight }
            val radius = bounds?.let { minOf(cornerRadiusPx, it.width / 2f, it.height / 2f) } ?: 0f
            if (hAlpha > 0.01f && bounds != null && bounds.width > outlineWidthPx && bounds.height > outlineWidthPx) {
                val halfStroke = outlineWidthPx / 2f
                drawRoundRect(
                    color = primaryColor.copy(alpha = 0.12f * hAlpha),
                    topLeft = bounds.topLeft,
                    size = bounds.size,
                    cornerRadius = CornerRadius(radius)
                )
                drawRoundRect(
                    color = primaryColor.copy(alpha = 0.90f * hAlpha),
                    topLeft = bounds.topLeft + Offset(halfStroke, halfStroke),
                    size = Size(bounds.width - outlineWidthPx, bounds.height - outlineWidthPx),
                    cornerRadius = CornerRadius((radius - halfStroke).coerceAtLeast(0f)),
                    style = Stroke(width = outlineWidthPx)
                )
            }

            val fAlpha = fingerAlpha.value
            if (fAlpha > 0.01f) {
                val center = Offset(fingerX.value, fingerY.value)
                val baseR = with(density) { 14.dp.toPx() }
                val rip = rippleProgress.value
                if (rip in 0.01f..0.99f) {
                    val drawRipple: androidx.compose.ui.graphics.drawscope.DrawScope.() -> Unit = {
                        drawCircle(
                            color = primaryColor.copy(alpha = (1f - rip) * 0.45f * fAlpha),
                            radius = baseR + with(density) { 16.dp.toPx() } * rip,
                            center = center,
                            style = Stroke(width = outlineWidthPx)
                        )
                    }
                    if (bounds != null && hAlpha > 0.01f) {
                        val outline = Path().apply { addRoundRect(RoundRect(bounds, CornerRadius(radius))) }
                        clipPath(outline, block = drawRipple)
                    } else drawRipple()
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
                .onSizeChanged {
                    captionHeightPx = it.height
                    onCaptionHeightChanged(it.height)
                }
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
                            repeat(5) { index ->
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
                            text = "${step + 1} / 5",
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
                        2 -> R.string.library_drawer_tutorial_add
                        3 -> R.string.library_drawer_tutorial_favorites
                        else -> R.string.library_drawer_tutorial_favorites_reorder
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
