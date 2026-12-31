package com.kerneldroid.karchiver

import android.content.Context
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kerneldroid.karchiver.presentation.browser.*
import com.kerneldroid.karchiver.ui.theme.KArchiverTheme
import java.io.File
import java.util.UUID
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Real browser entry point: pinned split toolbar, physical crumbs, and isolated navigation. */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class DualLayoutInstrumentedTest {
    @get:Rule val compose = createComposeRule()

    @Test fun ordinaryToolbarAndGlobalChipsSurviveSwitchResizeAndBothEdgeFolds() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val root = File(requireNotNull(context.getExternalFilesDir(null)), "dual-layout-${UUID.randomUUID()}")
        val a = File(root, "first")
        val b = File(root, "second")
        val owner = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
        try {
            assertTrue(a.mkdirs())
            assertTrue(b.mkdir())
            repeat(25) { File(a, "first-$it.txt").writeText("a"); File(b, "second-$it.txt").writeText("b") }
            val vm = runBlocking { withContext(Dispatchers.Main) {
                ViewModelProvider(owner, ViewModelProvider.NewInstanceFactory())[BrowserViewModel::class.java].also {
                    it.initialize(root.absolutePath, hideHidden = false, appContext = context)
                    withTimeout(10_000) { it.state.first { state -> !state.isLoading && state.items.size == 2 } }
                }
            } }
            compose.setContent { KArchiverTheme(dynamicColor = false, microAnimations = false) {
                BrowserScreen(vm = vm, dualMode = true, barLifted = false, onOpenDrawer = {})
            } }
            compose.waitUntil(10_000) { vm.dualBrowser.value.inactive?.isLoading == false }
            compose.onNodeWithText(a.name).performClick()
            compose.waitUntil(10_000) { vm.state.value.currentDir == a && !vm.state.value.isLoading }
            compose.onNodeWithContentDescription(context.getString(R.string.dual_switch_folder, root.absolutePath)).performClick()
            compose.waitUntil(10_000) { vm.state.value.currentDir == root && !vm.state.value.isLoading }
            compose.onNodeWithText(b.name).performClick()
            compose.waitUntil(10_000) { vm.state.value.currentDir == b && !vm.state.value.isLoading }
            val expand = context.getString(R.string.dual_expand)
            assumeTrue("Viewport too small for accessible split", compose.onAllNodesWithContentDescription(expand).fetchSemanticsNodes().isNotEmpty())
            compose.onNodeWithContentDescription(expand).performClick()
            val paneA = compose.onNodeWithTag(DualPaneATag).assertIsDisplayed()
            val paneB = compose.onNodeWithTag(DualPaneBTag).assertIsDisplayed()
            val chips = compose.onNodeWithTag(DualGlobalChipsTag).assertIsDisplayed()
            val initialChipTop = chips.fetchSemanticsNode().boundsInRoot.top
            val activePane = paneB.fetchSemanticsNode().boundsInRoot
            assertTrue(initialChipTop >= activePane.top - 1f)
            compose.onNodeWithTag(BrowserFolderTitleTag, useUnmergedTree = true)
                .assertIsDisplayed().assertTextEquals(a.name)
            compose.onNode(hasAnyAncestor(hasTestTag(DualUpperBreadcrumbsTag)) and hasText(a.name))
                .assertIsDisplayed()
            compose.onNode(hasAnyAncestor(hasTestTag(DualLowerBreadcrumbsTag)) and hasText(b.name))
                .assertIsDisplayed()
            compose.onNodeWithTag(DualUpperChipsTag).assertIsDisplayed()
            compose.onNodeWithText("B · ${b.name}").assertDoesNotExist()
            // Regression: independent physical crumbs and chips follow their own route,
            // while Back keeps operating on the active pane only.
            fun rowInPane(tag: String, text: String) =
                compose.onNode(hasAnyAncestor(hasTestTag(tag)) and hasText(text))
            val parentSymbol = context.getString(R.string.browser_parent_folder_symbol)
            rowInPane(DualPaneATag, parentSymbol).performClick()
            compose.waitUntil(10_000) {
                vm.dualBrowser.value.inactive?.let { it.currentDir == root && !it.isLoading } == true
            }
            assertEquals(BrowserPane.B, vm.dualBrowser.value.active)
            assertEquals(b, vm.state.value.currentDir)
            compose.onNodeWithTag(BrowserFolderTitleTag, useUnmergedTree = true).assertTextEquals(root.name)
            compose.onNode(hasAnyAncestor(hasTestTag(DualLowerBreadcrumbsTag)) and hasText(b.name))
                .assertIsDisplayed()
            assertEquals(1, compose.onAllNodes(hasTestTag(DualGlobalChipsTag) and
                hasAnyAncestor(hasTestTag(DualPaneBTag))).fetchSemanticsNodes().size)
            rowInPane(DualPaneATag, a.name).performClick()
            compose.waitUntil(10_000) {
                vm.dualBrowser.value.inactive?.let { it.currentDir == a && !it.isLoading } == true
            }
            compose.onNode(hasAnyAncestor(hasTestTag(DualLowerBreadcrumbsTag)) and hasText(root.name))
                .performClick()
            compose.waitUntil(10_000) { vm.state.value.currentDir == root && !vm.state.value.isLoading }
            compose.onNodeWithTag(BrowserFolderTitleTag, useUnmergedTree = true).assertTextEquals(a.name)
            compose.onNode(hasAnyAncestor(hasTestTag(DualUpperBreadcrumbsTag)) and hasText(a.name))
                .assertIsDisplayed()
            assertEquals(a, vm.dualBrowser.value.inactive?.currentDir)
            assertEquals(BrowserPane.B, vm.dualBrowser.value.active)
            rowInPane(DualPaneBTag, b.name).performClick()
            compose.waitUntil(10_000) { vm.state.value.currentDir == b && !vm.state.value.isLoading }
            androidx.test.espresso.Espresso.pressBack()
            compose.waitUntil(10_000) { vm.state.value.currentDir == root && !vm.state.value.isLoading }
            assertEquals(a, vm.dualBrowser.value.inactive?.currentDir)
            assertEquals(BrowserPane.B, vm.dualBrowser.value.active)
            rowInPane(DualPaneBTag, b.name).performClick()
            compose.waitUntil(10_000) { vm.state.value.currentDir == b && !vm.state.value.isLoading }

            // Chips must scroll away with the active list instead of staying pinned above dual panes.
            compose.onNodeWithTag(BrowserFilesScrollTag).performTouchInput {
                swipeUp(startY = centerY, endY = top)
            }
            compose.waitForIdle()
            val scrolledChips = compose.onAllNodesWithTag(DualGlobalChipsTag).fetchSemanticsNodes()
            assertTrue(
                "Chips must scroll away with the active pane list in dual mode",
                scrolledChips.isEmpty() || scrolledChips.first().boundsInRoot.top < initialChipTop - 10f
            )
            compose.onNodeWithTag(BrowserFilesScrollTag).performTouchInput {
                swipeDown(startY = centerY, endY = bottom)
            }
            compose.waitForIdle()

            val grip = compose.onNodeWithTag(DualGripTag).assertIsDisplayed()
            val initialA = paneA.fetchSemanticsNode().boundsInRoot
            val initialB = paneB.fetchSemanticsNode().boundsInRoot
            val horizontal = abs(initialA.top - initialB.top) < 1f
            val usable = if (horizontal) initialA.width + initialB.width else initialA.height + initialB.height
            val rtl = horizontal && context.resources.configuration.layoutDirection == android.view.View.LAYOUT_DIRECTION_RTL
            fun sizeA(): Float = paneA.fetchSemanticsNode().boundsInRoot.run { if (horizontal) width else height }
            fun drag(logicalDelta: Float) {
                val d = if (rtl) -logicalDelta else logicalDelta
                grip.performTouchInput {
                    val end = if (horizontal) Offset(center.x + d, center.y) else Offset(center.x, center.y + d)
                    swipe(center, end, durationMillis = 500)
                }
                compose.waitForIdle()
            }
            val initial = sizeA()
            // A modest drag should resize in both directions, without folding.
            drag(-usable * .08f)
            val smaller = sizeA()
            assertTrue("Dragging up/left must move the divider", smaller < initial)
            drag(usable * .16f)
            assertTrue("Dragging down/right must move the divider", sizeA() > smaller)
            // Both edge folds: first keep B, then activate A and fold there.
            val beforeFold = sizeA()
            drag((.08f - sizeA() / usable) * usable)
            compose.onNodeWithTag(DualDockTag).assertIsDisplayed()
            assertEquals(BrowserPane.B, vm.dualBrowser.value.active)
            compose.onNodeWithTag(DualInactiveFilesScrollTag).assertDoesNotExist()
            assertEquals(b, vm.state.value.currentDir)
            compose.onNodeWithTag(BrowserFolderTitleTag, useUnmergedTree = true).assertTextEquals(b.name)
            assertEquals(a, vm.dualBrowser.value.inactive?.currentDir)
            compose.onNodeWithContentDescription(expand).performClick()
            grip.assertIsDisplayed()
            assertEquals(beforeFold, sizeA(), 2f)
            assertEquals(a, vm.dualBrowser.value.inactive?.currentDir)
            drag((.92f - sizeA() / usable) * usable)
            compose.onNodeWithTag(DualDockTag).assertIsDisplayed()
            assertEquals(BrowserPane.A, vm.dualBrowser.value.active)
            assertEquals(a, vm.state.value.currentDir)
            compose.onNodeWithTag(DualInactiveFilesScrollTag).assertDoesNotExist()
            assertEquals(b, vm.dualBrowser.value.inactive?.currentDir)
            compose.onNodeWithText("A · ${a.name}").assertDoesNotExist()
            compose.onNodeWithTag(DualGlobalChipsTag).assertIsDisplayed()
        } finally {
            runBlocking { withContext(Dispatchers.Main) { owner.viewModelStore.clear() } }
            root.deleteRecursively()
        }
    }
    @Test fun searchButtonTargetsUpperPaneEvenAfterLowerPaneWasActivated() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val root = File(requireNotNull(context.getExternalFilesDir(null)), "dual-search-${UUID.randomUUID()}")
        val a = File(root, "upper")
        val b = File(root, "lower")
        val owner = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
        try {
            assertTrue(a.mkdirs())
            assertTrue(b.mkdir())
            File(a, "upper-match.txt").writeText("a")
            File(a, "other.txt").writeText("a")
            File(b, "lower-only.txt").writeText("b")
            val vm = runBlocking { withContext(Dispatchers.Main) {
                ViewModelProvider(owner, ViewModelProvider.NewInstanceFactory())[BrowserViewModel::class.java].also {
                    it.initialize(root.absolutePath, hideHidden = false, appContext = context)
                    withTimeout(10_000) { it.state.first { state -> !state.isLoading && state.items.size == 2 } }
                }
            } }
            compose.setContent { KArchiverTheme(dynamicColor = false, microAnimations = false) {
                BrowserScreen(vm = vm, dualMode = true, barLifted = false, onOpenDrawer = {})
            } }
            compose.waitUntil(10_000) { vm.dualBrowser.value.inactive?.isLoading == false }
            compose.onNodeWithText(a.name).performClick()
            compose.waitUntil(10_000) { vm.state.value.currentDir == a && !vm.state.value.isLoading }
            compose.onNodeWithContentDescription(context.getString(R.string.dual_switch_folder, root.absolutePath)).performClick()
            compose.waitUntil(10_000) { vm.state.value.currentDir == root && !vm.state.value.isLoading }
            compose.onNodeWithText(b.name).performClick()
            compose.waitUntil(10_000) { vm.state.value.currentDir == b && !vm.state.value.isLoading }
            val expand = context.getString(R.string.dual_expand)
            assumeTrue("Viewport too small for accessible split", compose.onAllNodesWithContentDescription(expand).fetchSemanticsNodes().isNotEmpty())
            compose.onNodeWithContentDescription(expand).performClick()
            compose.onNodeWithTag(DualUpperChipsTag).assertIsDisplayed()
            compose.onNodeWithContentDescription(context.getString(R.string.action_search)).performClick()
            compose.waitUntil(10_000) {
                vm.dualBrowser.value.active == BrowserPane.A && vm.state.value.currentDir == a
            }
            compose.onNode(hasSetTextAction()).performTextInput("upper-match")
            compose.waitUntil(10_000) {
                vm.state.value.query == "upper-match" && !vm.state.value.isLoading &&
                    vm.state.value.items.map { it.name } == listOf("upper-match.txt")
            }
            assertEquals(b, vm.dualBrowser.value.inactive?.currentDir)
            assertEquals("", vm.dualBrowser.value.inactive?.query)
            assertEquals(BrowserPane.A, vm.dualBrowser.value.active)
            compose.onNodeWithContentDescription(context.getString(R.string.library_desc_back)).performClick()
            compose.waitUntil(10_000) { vm.state.value.query.isEmpty() }
            assertEquals(b, vm.dualBrowser.value.inactive?.currentDir)
            assertEquals("", vm.dualBrowser.value.inactive?.query)
        } finally {
            runBlocking { withContext(Dispatchers.Main) { owner.viewModelStore.clear() } }
            root.deleteRecursively()
        }
    }

}
