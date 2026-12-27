package com.kerneldroid.karchiver.presentation.browser

import com.kerneldroid.karchiver.data.storage.AppVolume
import com.kerneldroid.karchiver.data.storage.VolumeKind
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class DualPaneFrameTest {
    @Test fun bothCollapsedPanesStartInTheSameFullViewportAboveDock() {
        for (horizontal in listOf(false, true)) {
            for (active in BrowserPane.entries) {
                val frame = dualPaneFrame(400, 600, horizontal, 0f, active, .5f, 48)
                val visible = if (active == BrowserPane.A) frame.a else frame.b
                assertEquals(PaneRect(0, 0, 400, 600), visible)
                assertEquals(PaneRect(0, 552, 400, 48), frame.dock)
            }
        }
    }

    @Test fun expandedGeometryPreservesRatioInBothOrientationsAndAllActivePanes() {
        for (active in BrowserPane.entries) {
            val vertical = dualPaneFrame(400, 648, false, 1f, active, .6f, 48)
            assertEquals(PaneRect(0, 0, 400, 360), vertical.a)
            assertEquals(PaneRect(0, 360, 400, 48), vertical.seam)
            assertEquals(PaneRect(0, 408, 400, 240), vertical.b)
            assertEquals(0, vertical.dock.height)
            val horizontal = dualPaneFrame(848, 400, true, 1f, active, .5f, 48)
            assertEquals(PaneRect(0, 0, 400, 400), horizontal.a)
            assertEquals(PaneRect(400, 0, 48, 400), horizontal.seam)
            assertEquals(PaneRect(448, 0, 400, 400), horizontal.b)
        }
    }

    @Test fun intermediateFramesHaveNoOverlapOrMissingPixelsWhenExpandingFromBottomPane() {
        var lastY = -1
        for (i in 0..100) {
            val frame = dualPaneFrame(391, 633, false, i / 100f, BrowserPane.B, .57f, 48)
            assertTrue(frame.b.y >= lastY)
            lastY = frame.b.y
            assertEquals(frame.a.height, frame.seam.y)
            assertEquals(frame.seam.y + frame.seam.height, frame.b.y)
            assertEquals(633, frame.b.y + frame.b.height)
            assertEquals(633, frame.dock.y + frame.dock.height)
        }
        for (i in 0..100) {
            val frame = dualPaneFrame(847, 401, true, i / 100f, BrowserPane.A, .42f, 48)
            assertEquals(frame.a.width, frame.seam.x)
            assertEquals(frame.seam.x + frame.seam.width, frame.b.x)
            assertEquals(847, frame.b.x + frame.b.width)
            assertEquals(401, frame.a.height)
            assertEquals(401, frame.dock.y + frame.dock.height)
        }
    }

    @Test fun dragMovesInBothDirectionsAndCanFoldEitherPaneWithoutLosingRawTravel() {
        val up = dualDragPosition(.5f, -120f, 600f, .3f)
        val down = dualDragPosition(.5f, 120f, 600f, .3f)
        assertEquals(.3f, up.visible, .001f)
        assertEquals(.7f, down.visible, .001f)
        val foldBottom = dualDragPosition(up.raw, -150f, 600f, .3f)
        val foldTop = dualDragPosition(down.raw, 150f, 600f, .3f)
        assertEquals(BrowserPane.B, dualCollapseTarget(foldBottom.raw))
        assertEquals(BrowserPane.A, dualCollapseTarget(foldTop.raw))
        assertEquals(.3f, foldBottom.visible, .001f)
        assertEquals(.7f, foldTop.visible, .001f)
        assertEquals(.5f, dualDragPosition(foldBottom.raw, 270f, 600f, .3f).visible, .001f)
        assertEquals(.5f, dualDragPosition(foldTop.raw, -270f, 600f, .3f).visible, .001f)
        assertEquals(.5f, dualDragPosition(Float.NaN, Float.NaN, 0f, .3f).visible, .001f)
        assertFalse(dualPaneMetrics(100f, 750f, 1f).canExpand)
    }

    @Test fun toolbarUsesStorageRootLabelAndRealNestedNameWithoutPanePrefix() {
        val primary = File("/storage/emulated/0")
        val sd = File("/storage/ABCD")
        val volumes = listOf(AppVolume("sd", "SD card", sd, true, false, VolumeKind.SD_CARD))
        assertEquals("Internal storage", browserFolderTitle(primary, volumes, primary, "Internal storage"))
        assertEquals("Download", browserFolderTitle(File(primary, "Download"), volumes, primary, "Internal storage"))
        assertEquals("0", browserFolderTitle(File(primary, "Download/0"), volumes, primary, "Internal storage"))
        assertEquals("SD card", browserFolderTitle(sd, volumes, primary, "Internal storage"))
        assertEquals("Pictures", browserFolderTitle(File(sd, "Pictures"), volumes, primary, "Internal storage"))
    }
}
