package com.kerneldroid.karchiver.presentation.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon as MaterialIcon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

/**
 * Standalone magnifying-glass-with-slash vector so "nothing found" states use a distinct icon
 * without requiring a glyph missing from the subsetted Material Symbols TTF fonts.
 */
val SearchOffVector: ImageVector by lazy(LazyThreadSafetyMode.NONE) {
    ImageVector.Builder(
        name = "SearchOff",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f
    ).apply {
        val stroke = SolidColor(Color.Black)
        path(
            stroke = stroke,
            strokeLineWidth = 2f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            moveTo(5.20f, 13.32f)
            arcTo(
                horizontalEllipseRadius = 6f,
                verticalEllipseRadius = 6f,
                theta = 0f,
                isMoreThanHalf = false,
                isPositiveArc = true,
                x1 = 13.32f,
                y1 = 5.20f
            )
        }
        path(
            stroke = stroke,
            strokeLineWidth = 2f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            moveTo(15.80f, 7.68f)
            arcTo(
                horizontalEllipseRadius = 6f,
                verticalEllipseRadius = 6f,
                theta = 0f,
                isMoreThanHalf = false,
                isPositiveArc = true,
                x1 = 7.68f,
                y1 = 15.80f
            )
        }
        path(
            stroke = stroke,
            strokeLineWidth = 2f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            moveTo(14.8f, 14.8f)
            lineTo(20f, 20f)
        }
        path(
            stroke = stroke,
            strokeLineWidth = 2f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            moveTo(3.5f, 17.5f)
            lineTo(17.5f, 3.5f)
        }
    }.build()
}

@Composable
fun EmptyStateView(
    symbol: AppSymbol,
    title: String,
    subtitle: String? = null,
    filled: Boolean = false,
    modifier: Modifier = Modifier
) {
    EmptyStateLayout(
        title = title,
        subtitle = subtitle,
        modifier = modifier
    ) {
        SymbolIcon(
            symbol = symbol,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            filled = filled,
            modifier = Modifier.size(56.dp)
        )
    }
}

@Composable
fun EmptyStateView(
    imageVector: ImageVector,
    title: String,
    subtitle: String? = null,
    modifier: Modifier = Modifier
) {
    EmptyStateLayout(
        title = title,
        subtitle = subtitle,
        modifier = modifier
    ) {
        MaterialIcon(
            imageVector = imageVector,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(56.dp)
        )
    }
}

@Composable
private fun EmptyStateLayout(
    title: String,
    subtitle: String?,
    modifier: Modifier = Modifier,
    icon: @Composable () -> Unit
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        icon()
        Spacer(Modifier.height(12.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center
        )
        if (subtitle != null) {
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 6.dp)
            )
        }
    }
}
