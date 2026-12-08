package com.kerneldroid.karchiver.presentation.components

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect

internal data class DrawerGuideTarget(val outline: Rect, val press: Offset)

/** Use the measured surface for the outline and the actual gesture split for the touch. */
internal fun drawerGuideTarget(
    row: Rect,
    touchSurface: Rect,
    labelSurface: Rect,
    viewport: Rect,
    leftZoneWidthPx: Float,
    reorder: Boolean
): DrawerGuideTarget? {
    val outline = if (reorder) touchSurface else labelSurface
    if (row.width <= 0f || row.height <= 0f || outline.width <= 0f || outline.height <= 0f) return null
    // Never shrink an outline into a different shape when its item is clipped.
    if (outline.left < viewport.left || outline.top < viewport.top ||
        outline.right > viewport.right || outline.bottom > viewport.bottom) return null
    val split = (row.left + leftZoneWidthPx).coerceIn(row.left, row.right)
    val left = maxOf(outline.left, if (reorder) split else row.left)
    val right = minOf(outline.right, if (reorder) row.right else split)
    if (right <= left) return null
    return DrawerGuideTarget(outline, Offset((left + right) / 2f, outline.center.y))
}
