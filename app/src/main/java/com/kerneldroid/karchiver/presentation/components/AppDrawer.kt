package com.kerneldroid.karchiver.presentation.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.kerneldroid.karchiver.ui.theme.LocalMicroAnimationsEnabled

internal val DrawerItemHeight = 60.dp
internal val DrawerItemCornerRadius = 30.dp
internal val DrawerItemShape = RoundedCornerShape(DrawerItemCornerRadius)

@Composable
fun CustomNavigationDrawerItem(
    selected: Boolean,
    onSelected: () -> Unit,
    icon: AppSymbol,
    text: String,
    modifier: Modifier = Modifier,
    onLongClick: (() -> Unit)? = null,
    onTouchBounds: ((LayoutCoordinates) -> Unit)? = null,
    onLabelBounds: ((LayoutCoordinates) -> Unit)? = null,
    leadingContent: (@Composable (Color) -> Unit)? = null
) {
    val microAnimations = LocalMicroAnimationsEnabled.current
    val containerColor by animateColorAsState(
        targetValue = if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent,
        animationSpec = if (microAnimations) tween(160) else snap(),
        label = "drawerBg"
    )
    val contentColor by animateColorAsState(
        targetValue = if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
        animationSpec = if (microAnimations) tween(160) else snap(),
        label = "drawerFg"
    )
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
    ) {
        // Measure the actual clipped touch surface, excluding the outer layout padding.
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(DrawerItemHeight)
                .then(if (onTouchBounds != null) Modifier.onGloballyPositioned(onTouchBounds) else Modifier)
                .clip(DrawerItemShape)
                .combinedClickable(onClick = onSelected, onLongClick = onLongClick)
                .padding(horizontal = 8.dp, vertical = 2.dp),
            contentAlignment = Alignment.CenterStart
        ) {
            Row(
                modifier = Modifier
                    .height(56.dp)
                    .then(if (onLabelBounds != null) Modifier.onGloballyPositioned(onLabelBounds) else Modifier)
                    .clip(DrawerItemShape)
                    .background(containerColor)
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (leadingContent != null) leadingContent(contentColor) else SymbolIcon(
                    symbol = icon,
                    contentDescription = null,
                    tint = contentColor,
                    filled = selected
                )
                Text(
                    text = text,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    color = contentColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(start = 12.dp, end = 4.dp)
                )
            }
        }
    }
}
