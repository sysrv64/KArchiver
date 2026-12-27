@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class
)

package com.kerneldroid.karchiver.presentation.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.DropdownMenuPopup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.kerneldroid.karchiver.ui.theme.KArchiverMotion
import kotlin.math.roundToInt

/**
 * Tactile Material 3 selection badge driven by a continuous reversible float spring in
 * [graphicsLayer], avoiding layout invalidations and mid-gesture snaps during drag-select.
 */
@Composable
internal fun FluidSelectionBadge(
    selected: Boolean,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    size: Dp = 22.dp,
    haloBorder: Boolean = false
) {
    val progress by animateFloatAsState(
        targetValue = if (selected) 1f else 0f,
        animationSpec = if (selected) KArchiverMotion.liquidBadgeIn else KArchiverMotion.liquidBadgeOut,
        label = "fluidSelectionBadge"
    )
    if (!selected && progress <= 0.01f) return
    val iconSize = (size.value * 0.64f).dp
    Box(
        modifier = modifier
            .size(size)
            .graphicsLayer {
                val clamped = progress.coerceIn(0f, 1.15f)
                val scale = 0.42f + 0.58f * clamped
                scaleX = scale
                scaleY = scale
                alpha = (progress * 1.2f).coerceIn(0f, 1f)
            }
            .then(
                if (haloBorder) {
                    Modifier.border(
                        width = 1.5.dp,
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        shape = CircleShape
                    )
                } else {
                    Modifier
                }
            )
            .background(MaterialTheme.colorScheme.primary, CircleShape),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = AppSymbols.Check,
            contentDescription = contentDescription,
            tint = MaterialTheme.colorScheme.onPrimary,
            modifier = Modifier.size(iconSize)
        )
    }
}

/**
 * Non-clipping horizontal dockbar slot that measures its action button at full natural bounds
 * (never squishing circular buttons) while interpolating the slot width with a single spring.
 */
@Composable
internal fun FluidDockSlot(
    visible: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    val progress by animateFloatAsState(
        targetValue = if (visible) 1f else 0f,
        animationSpec = if (visible) KArchiverMotion.dockSlotIn else KArchiverMotion.dockSlotOut,
        label = "fluidDockSlot"
    )
    if (!visible && progress <= 0.005f) return
    Box(
        modifier = modifier
            .layout { measurable, constraints ->
                val placeable = measurable.measure(constraints)
                val clamped = progress.coerceIn(0f, 1f)
                val slotWidth = (placeable.width * clamped).roundToInt()
                layout(slotWidth, placeable.height) {
                    val xOffset = ((slotWidth - placeable.width) / 2f).roundToInt()
                    placeable.placeRelative(xOffset, 0)
                }
            }
            .graphicsLayer {
                val clamped = progress.coerceIn(0f, 1.08f)
                val scale = 0.54f + 0.46f * clamped
                scaleX = scale
                scaleY = scale
                alpha = ((progress - 0.08f) / 0.78f).coerceIn(0f, 1f)
            },
        contentAlignment = Alignment.Center
    ) {
        content()
    }
}

/**
 * Compact concentric Material 3 overflow button for Grid cards. Sits cleanly inside the card's
 * top-end corner without colliding with the centered preview badge, and fades out smoothly when
 * multi-selection mode becomes active.
 */
@Composable
internal fun GridCornerMenuButton(
    visible: Boolean,
    expanded: Boolean,
    onExpandChange: (Boolean) -> Unit,
    contentDescription: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    menuContent: @Composable () -> Unit
) {
    val progress by animateFloatAsState(
        targetValue = if (visible) 1f else 0f,
        animationSpec = if (visible) KArchiverMotion.liquidBadgeIn else KArchiverMotion.liquidBadgeOut,
        label = "gridCornerMenu"
    )
    if (!visible && progress <= 0.01f) return
    Box(
        modifier = modifier
            .padding(top = 4.dp, end = 4.dp)
            .graphicsLayer {
                val clamped = progress.coerceIn(0f, 1.08f)
                val scale = 0.65f + 0.35f * clamped
                scaleX = scale
                scaleY = scale
                alpha = progress.coerceIn(0f, 1f)
            }
    ) {
        val interactionSource = remember { MutableInteractionSource() }
        Box(
            modifier = Modifier
                .size(30.dp)
                .clip(CircleShape)
                .clickable(
                    interactionSource = interactionSource,
                    indication = ripple(bounded = true, radius = 15.dp),
                    enabled = enabled && visible,
                    role = Role.Button,
                    onClick = { onExpandChange(true) }
                ),
            contentAlignment = Alignment.Center
        ) {
            Box(
                modifier = Modifier
                    .size(26.dp)
                    .background(
                        color = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.82f),
                        shape = CircleShape
                    ),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = AppSymbols.MoreVert,
                    contentDescription = contentDescription,
                    tint = if (enabled) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f)
                    },
                    modifier = Modifier.size(16.dp)
                )
            }
        }
        DropdownMenuPopup(
            expanded = expanded && enabled && visible,
            onDismissRequest = { onExpandChange(false) }
        ) {
            menuContent()
        }
    }
}
