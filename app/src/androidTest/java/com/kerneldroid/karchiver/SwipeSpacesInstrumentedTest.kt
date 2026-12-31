package com.kerneldroid.karchiver

import android.content.Context
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Use the actual horizontal pager and main browser, not a stand-alone gesture mock. */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class SwipeSpacesInstrumentedTest {
    @get:Rule val compose = createComposeRule()

    private fun swipeSpace(left: Boolean) {
        compose.onNodeWithTag(SwipeSpacesHostTag).performTouchInput {
            val startX = width * if (left) 0.82f else 0.18f
            val endX = width * if (left) 0.18f else 0.82f
            swipe(Offset(startX, height * 0.55f), Offset(endX, height * 0.55f), 240L)
        }
        compose.waitForIdle()
    }

    private fun awaitFolder(vm: BrowserViewModel, pane: BrowserPane, directory: File) {
        compose.waitUntil(10_000) {
            vm.dualBrowser.value.active == pane && vm.state.value.currentDir == directory && !vm.state.value.isLoading
        }
        compose.waitForIdle()
    }

    private fun title(name: String) {
        compose.onNodeWithTag(BrowserFolderTitleTag, useUnmergedTree = true)
            .assertIsDisplayed().assertTextEquals(name)
    }

    private fun position(context: Context, page: Int) {
        compose.onNodeWithTag(SwipeSpacePositionTag, useUnmergedTree = true)
            .assertIsDisplayed()
            .assertContentDescriptionEquals(context.getString(R.string.swipe_spaces_position, page, 2))
    }

    private fun fixture(test: (Context, BrowserViewModel, File, File, File) -> Unit) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val root = File(requireNotNull(context.getExternalFilesDir(null)), "swipe-spaces-${UUID.randomUUID()}")
        val a = File(root, "Documents")
        val b = File(root, "Downloads")
        val owner = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
        try {
            assertTrue(a.mkdirs())
            assertTrue(b.mkdir())
            repeat(8) {
                File(a, "document-$it.txt").writeText("source $it")
                File(b, "download-$it.txt").writeText("destination $it")
            }
            val vm = runBlocking { withContext(Dispatchers.Main) {
                ViewModelProvider(owner, ViewModelProvider.NewInstanceFactory())[BrowserViewModel::class.java].also {
                    it.initialize(root.absolutePath, hideHidden = false, appContext = context)
                    withTimeout(10_000) { it.state.first { state -> !state.isLoading && state.items.size == 2 } }
                }
            } }
            compose.setContent { KArchiverTheme(dynamicColor = false, microAnimations = true) {
                BrowserScreen(vm = vm, dualMode = true, barLifted = false, onOpenDrawer = {})
            } }
            compose.waitUntil(10_000) { vm.dualBrowser.value.inactive?.isLoading == false }
            compose.waitForIdle()
            compose.onNodeWithTag(SwipeSpacesHostTag).assertIsDisplayed()
            compose.onNodeWithTag("dual-dock").assertDoesNotExist()
            compose.onNodeWithTag("dual-grip").assertDoesNotExist()
            test(context, vm, root, a, b)
        } finally {
            runBlocking { withContext(Dispatchers.Main) { owner.viewModelStore.clear() } }
            root.deleteRecursively()
        }
    }

    @Test fun swipesKeepBothFullScreenPathsAndSearchIndependent() = fixture { context, vm, root, a, b ->
        compose.onNode(hasText(a.name) and SemanticsMatcher.keyIsDefined(SemanticsActions.OnLongClick)).performClick()
        awaitFolder(vm, BrowserPane.A, a)
        title(a.name)
        position(context, 1)
        compose.onNodeWithTag(BrowserChipsTag).assertIsDisplayed()
        swipeSpace(left = true)
        awaitFolder(vm, BrowserPane.B, root)
        position(context, 2)
        compose.onNode(hasText(b.name) and SemanticsMatcher.keyIsDefined(SemanticsActions.OnLongClick)).performClick()
        awaitFolder(vm, BrowserPane.B, b)
        title(b.name)
        compose.onNodeWithTag(BrowserChipsTag).assertIsDisplayed()
        assertEquals(a, vm.dualBrowser.value.inactive?.currentDir)
        compose.onNodeWithContentDescription(context.getString(R.string.action_search)).performClick()
        compose.onNode(hasSetTextAction()).performTextInput("download-1")
        compose.waitUntil(10_000) {
            vm.state.value.query == "download-1" && !vm.state.value.isLoading &&
                vm.state.value.items.map { it.name } == listOf("download-1.txt")
        }
        compose.onNodeWithTag(SwipeSpacePositionTag, useUnmergedTree = true).assertDoesNotExist()
        compose.onNode(hasSetTextAction()).performImeAction()
        swipeSpace(left = false)
        awaitFolder(vm, BrowserPane.A, a)
        title(a.name)
        position(context, 1)
        assertEquals("", vm.state.value.query)
        assertEquals("download-1", vm.dualBrowser.value.inactive?.query)
        compose.onNodeWithTag(BrowserChipsTag).assertIsDisplayed()
        swipeSpace(left = true)
        awaitFolder(vm, BrowserPane.B, b)
        assertEquals("download-1", vm.state.value.query)
        compose.onNode(hasSetTextAction()).assertIsDisplayed()
        compose.onNodeWithTag(SwipeSpacePositionTag, useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithContentDescription(context.getString(R.string.library_desc_back)).performClick()
        compose.waitUntil(10_000) { vm.state.value.query.isEmpty() }
        title(b.name)
        position(context, 2)
        assertEquals(a, vm.dualBrowser.value.inactive?.currentDir)
    }

    @Test fun selectionPreventsPageSwitchButSharedClipboardSurvivesIt() = fixture { context, vm, root, a, b ->
        compose.onNode(hasText(a.name) and SemanticsMatcher.keyIsDefined(SemanticsActions.OnLongClick)).performClick()
        awaitFolder(vm, BrowserPane.A, a)
        val source = File(a, "document-0.txt")
        compose.onNodeWithText(source.name).performTouchInput { longClick() }
        compose.waitUntil(10_000) { vm.state.value.selected == setOf(source.absolutePath) }
        swipeSpace(left = true)
        assertEquals(BrowserPane.A, vm.dualBrowser.value.active)
        assertEquals(a, vm.state.value.currentDir)
        assertEquals("A blocked page swipe must not alter the selection", setOf(source.absolutePath), vm.state.value.selected)
        assertTrue(vm.state.value.isSelectionMode)
        // Exercise a horizontal drag wholly inside another clickable row.
        // Without a horizontal consumer, a disabled pager can turn the UP
        // into that row's ordinary selection toggle.
        val other = File(a, "document-1.txt")
        val otherRow = compose.onNode(hasText(other.name) and SemanticsMatcher.keyIsDefined(SemanticsActions.OnLongClick))
        otherRow.performTouchInput {
            swipe(Offset(width * 0.82f, height * 0.5f), Offset(width * 0.18f, height * 0.5f), 240L)
        }
        compose.waitForIdle()
        assertEquals("In-row horizontal drag must not select another file", setOf(source.absolutePath), vm.state.value.selected)
        assertEquals(BrowserPane.A, vm.dualBrowser.value.active)
        // Real taps must still toggle a row while page switching is locked.
        otherRow.performClick()
        compose.waitUntil(10_000) { vm.state.value.selected == setOf(source.absolutePath, other.absolutePath) }
        otherRow.performClick()
        compose.waitUntil(10_000) { vm.state.value.selected == setOf(source.absolutePath) }
        compose.onNodeWithContentDescription(context.getString(R.string.action_copy)).assertIsDisplayed().assertIsEnabled().performClick()
        compose.waitForIdle()
        // Split the original combined assertion so failures identify the
        // clipboard contents or selection exit instead of a generic timeout.
        assertEquals("Copy must preserve exactly the selected file", listOf(source) to false, vm.clipboard)
        compose.waitUntil(10_000) { !vm.state.value.isSelectionMode }
        assertTrue(vm.state.value.selected.isEmpty())
        swipeSpace(left = true)
        awaitFolder(vm, BrowserPane.B, root)
        compose.onNode(hasText(b.name) and SemanticsMatcher.keyIsDefined(SemanticsActions.OnLongClick)).performClick()
        awaitFolder(vm, BrowserPane.B, b)
        compose.onNodeWithText(context.getString(R.string.browser_paste_count, 1)).assertIsDisplayed()
        assertEquals(listOf(source), vm.clipboard?.first)
        assertEquals(a, vm.dualBrowser.value.inactive?.currentDir)
        compose.onNodeWithText(context.getString(R.string.browser_paste_count, 1)).performClick()
        val copied = File(b, source.name)
        compose.waitUntil(30_000) { copied.isFile && copied.readText() == source.readText() }
        assertTrue(source.isFile)
    }
}
