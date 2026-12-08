package com.kerneldroid.karchiver.presentation.components

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DrawerGuideGeometryTest {
    private val row = Rect(0f, 80f, 280f, 140f)
    private val touch = Rect(12f, 80f, 268f, 140f)
    private val label = Rect(20f, 82f, 105f, 138f)
    private val viewport = Rect(0f, 0f, 280f, 600f)

    @Test
    fun outlinesMatchMeasuredSurfacesWithoutInventedInsets() {
        val drag = requireNotNull(drawerGuideTarget(row, touch, label, viewport, 128f, true))
        val remove = requireNotNull(drawerGuideTarget(row, touch, label, viewport, 128f, false))
        assertEquals(touch, drag.outline)
        assertEquals(label, remove.outline)
        assertEquals(Offset(198f, 110f), drag.press)
        assertEquals(Offset(62.5f, 110f), remove.press)
    }

    @Test
    fun longTranslatedLabelKeepsItsRealShapeAndPressStaysInGestureZone() {
        val translatedRow = Rect(30f, 150f, 310f, 210f)
        val translatedTouch = Rect(42f, 150f, 298f, 210f)
        val translatedLabel = Rect(50f, 152f, 240f, 208f)
        val target = requireNotNull(drawerGuideTarget(translatedRow, translatedTouch, translatedLabel,
            Rect(0f, 0f, 340f, 600f), 128f, false))
        assertEquals(translatedLabel, target.outline)
        assertEquals(Offset(104f, 180f), target.press)
    }

    @Test
    fun clippedItemDoesNotProduceAReshapedOutline() {
        assertNull(drawerGuideTarget(row, touch, label, Rect(0f, 90f, 280f, 600f), 128f, true))
        assertNull(drawerGuideTarget(row, touch, label, Rect(0f, 0f, 280f, 130f), 128f, false))
        assertNull(drawerGuideTarget(row, touch, label, viewport, 280f, true))
    }
}
