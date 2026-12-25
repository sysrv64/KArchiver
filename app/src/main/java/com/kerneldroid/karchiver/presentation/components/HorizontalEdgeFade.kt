package com.kerneldroid.karchiver.presentation.components

import androidx.compose.foundation.ScrollState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Applies a soft alpha fade to the leading/trailing edges of a horizontally scrollable row
 * so single-line chip strips stay compact while signaling off-screen items on any surface.
 */
internal fun Modifier.horizontalEdgeFade(
    scrollState: ScrollState,
    fadeWidth: Dp = 24.dp
): Modifier = this
    .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
    .drawWithContent {
        drawContent()
        val width = size.width
        if (width <= 0f) return@drawWithContent
        val maxFadePx = fadeWidth.toPx().coerceAtMost(width / 2f)
        if (maxFadePx <= 0f) return@drawWithContent

        val startFadePx = (scrollState.value.toFloat()).coerceIn(0f, maxFadePx)
        val remaining = (scrollState.maxValue - scrollState.value).coerceAtLeast(0).toFloat()
        val endFadePx = remaining.coerceIn(0f, maxFadePx)

        if (startFadePx > 0f) {
            drawRect(
                brush = Brush.horizontalGradient(
                    colors = listOf(Color.Transparent, Color.Black),
                    startX = 0f,
                    endX = startFadePx
                ),
                blendMode = BlendMode.DstIn
            )
        }
        if (endFadePx > 0f) {
            drawRect(
                brush = Brush.horizontalGradient(
                    colors = listOf(Color.Black, Color.Transparent),
                    startX = width - endFadePx,
                    endX = width
                ),
                blendMode = BlendMode.DstIn
            )
        }
    }
