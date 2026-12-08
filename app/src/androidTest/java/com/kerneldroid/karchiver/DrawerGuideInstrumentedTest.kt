package com.kerneldroid.karchiver

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kerneldroid.karchiver.presentation.components.DrawerAnimatedGuideOverlay
import com.kerneldroid.karchiver.presentation.components.CustomNavigationDrawerItem
import com.kerneldroid.karchiver.presentation.components.AppSymbols
import com.kerneldroid.karchiver.ui.theme.KArchiverTheme
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DrawerGuideInstrumentedTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun captionDocksToDrawerAndSkipClearsDemo() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        var lastDragIndex = -1
        var lastDragOffset = 0f
        var finished = false

        compose.mainClock.autoAdvance = false
        compose.setContent {
            KArchiverTheme {
                var visible by remember { mutableStateOf(true) }
                var rootCoordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
                var rowBounds by remember { mutableStateOf<Rect?>(null) }
                var touchBounds by remember { mutableStateOf<Rect?>(null) }
                var labelBounds by remember { mutableStateOf<Rect?>(null) }
                var nextBounds by remember { mutableStateOf<Rect?>(null) }
                fun localBounds(coords: LayoutCoordinates): Rect? = rootCoordinates?.takeIf { it.isAttached }
                    ?.localBoundingBoxOf(coords, clipBounds = false)
                val density = LocalDensity.current
                fun px(value: Int) = with(density) { value.dp.toPx() }
                Box(Modifier.fillMaxSize()) {
                    Surface(
                        modifier = Modifier.width(280.dp).fillMaxSize().testTag("guideHost"),
                        color = MaterialTheme.colorScheme.surfaceContainerLow
                    ) {
                        Box(Modifier.fillMaxSize().onGloballyPositioned { rootCoordinates = it }) {
                            Column {
                                Spacer(Modifier.height(20.dp))
                                CustomNavigationDrawerItem(true, {}, AppSymbols.Folder, "Files")
                                CustomNavigationDrawerItem(false, {}, AppSymbols.Home, "Home",
                                    modifier = Modifier.onGloballyPositioned { rowBounds = localBounds(it) },
                                    onTouchBounds = { touchBounds = localBounds(it) },
                                    onLabelBounds = { labelBounds = localBounds(it) })
                                CustomNavigationDrawerItem(false, {}, AppSymbols.Schedule, "Recents",
                                    modifier = Modifier.onGloballyPositioned { nextBounds = localBounds(it) })
                                CustomNavigationDrawerItem(false, {}, AppSymbols.History, "History")
                                CustomNavigationDrawerItem(false, {}, AppSymbols.Settings, "Settings")
                            }
                            if (visible) {
                                DrawerAnimatedGuideOverlay(
                                    targetTabIndex = 1,
                                    targetTabRect = rowBounds,
                                    targetTouchRect = touchBounds,
                                    targetLabelRect = labelBounds,
                                    nextTabRect = nextBounds,
                                    emptyAreaRect = Rect(0f, px(320), px(280), px(600)),
                                    onDemoDragUpdate = { index, offset ->
                                        lastDragIndex = index
                                        lastDragOffset = offset
                                    },
                                    onDemoShowRemoveMenu = {},
                                    onDemoShowAddMenu = {},
                                    onFinished = {
                                        finished = true
                                        visible = false
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }
        // Allow the measured caption height to reach the guide before advancing its clock.
        repeat(2) {
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
        }
        compose.mainClock.advanceTimeBy(650L)
        compose.waitForIdle()
        val host = compose.onNodeWithTag("guideHost", useUnmergedTree = true)
        val caption = compose.onNodeWithTag("drawerGuideCaption", useUnmergedTree = true)
        val skip = compose.onNodeWithTag("drawerGuideSkip", useUnmergedTree = true)
        val instruction = compose.onNodeWithTag("drawerGuideInstruction", useUnmergedTree = true)
        caption.assertIsDisplayed()
        skip.assertIsDisplayed()
        instruction.assertIsDisplayed()
        val hostBounds = host.fetchSemanticsNode().boundsInRoot
        val bounds = caption.fetchSemanticsNode().boundsInRoot
        val skipBounds = skip.fetchSemanticsNode().boundsInRoot
        val textBounds = instruction.fetchSemanticsNode().boundsInRoot
        val density = context.resources.displayMetrics.density
        assertEquals(hostBounds.left, bounds.left, 1f)
        assertEquals(hostBounds.right, bounds.right, 1f)
        assertEquals(hostBounds.bottom, bounds.bottom, 1f)
        assertTrue("Instruction is separated from the header", textBounds.top - skipBounds.bottom <= 8 * density)

        instrumentation.uiAutomation.takeScreenshot()?.let { screenshot ->
            File(context.cacheDir, "drawer-guide-highlight.png").outputStream().use {
                screenshot.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
            screenshot.recycle()
        }
        skip.performClick()
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        compose.runOnIdle {
            assertTrue(finished)
            assertEquals(-1, lastDragIndex)
            assertEquals(0f, lastDragOffset, 0f)
        }
        caption.assertDoesNotExist()
    }
}
