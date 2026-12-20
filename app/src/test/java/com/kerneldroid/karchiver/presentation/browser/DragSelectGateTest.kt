package com.kerneldroid.karchiver.presentation.browser

import androidx.compose.ui.geometry.Offset
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DragSelectGateTest {

    @Test
    fun stationaryFingerDuringLayoutShiftDoesNotActivateDragSelect() {
        val gate = DragSelectGate(touchSlopPx = 24f)
        gate.recordPreTracking(Offset(200f, 500f))
        // Even if the list shifts upward beneath the finger, root coordinates stay constant.
        assertFalse(gate.onTrackingMove(Offset(200f, 500f)))
        assertFalse(gate.onTrackingMove(Offset(204f, 506f)))
        assertFalse(gate.isActive)
    }

    @Test
    fun intentionalFingerMovementPastTouchSlopActivatesDragSelect() {
        val gate = DragSelectGate(touchSlopPx = 24f)
        gate.recordPreTracking(Offset(200f, 500f))
        assertFalse(gate.onTrackingMove(Offset(200f, 510f)))
        assertTrue(gate.onTrackingMove(Offset(200f, 526f)))
        assertTrue(gate.isActive)
        // Once active, moving back over the origin keeps drag selection active until release.
        assertTrue(gate.onTrackingMove(Offset(200f, 500f)))
    }

    @Test
    fun preTrackingJitterUpdatesOriginBeforeSelectionModeStarts() {
        val gate = DragSelectGate(touchSlopPx = 24f)
        gate.recordPreTracking(Offset(100f, 300f))
        gate.recordPreTracking(Offset(115f, 315f))
        assertFalse(gate.onTrackingMove(Offset(115f, 315f)))
        assertFalse(gate.onTrackingMove(Offset(120f, 320f)))
        assertTrue(gate.onTrackingMove(Offset(115f, 345f)))
    }
}
