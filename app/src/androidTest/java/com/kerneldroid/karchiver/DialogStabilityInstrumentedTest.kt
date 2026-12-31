package com.kerneldroid.karchiver

import android.content.Context
import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import androidx.compose.ui.window.DialogWindowProvider
import android.view.Window
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.material3.SnackbarHostState
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.core.app.ApplicationProvider
import androidx.test.filters.SdkSuppress
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.kerneldroid.karchiver.data.CompressFormat
import com.kerneldroid.karchiver.data.FileItem
import com.kerneldroid.karchiver.data.space.SpaceCheckRequest
import com.kerneldroid.karchiver.data.space.SpaceCheckResult
import com.kerneldroid.karchiver.presentation.browser.BatchExtractDialog
import com.kerneldroid.karchiver.presentation.browser.BatchRenameDialog
import com.kerneldroid.karchiver.presentation.browser.BrowserCompressFlow
import com.kerneldroid.karchiver.presentation.browser.SpaceCheckDialog
import com.kerneldroid.karchiver.presentation.browser.BrowserExtractFlows
import com.kerneldroid.karchiver.presentation.browser.BrowserViewModel
import com.kerneldroid.karchiver.presentation.components.StableDialogCardTag
import com.kerneldroid.karchiver.presentation.components.rememberDialogChildAction
import com.kerneldroid.karchiver.text.ui.FolderPickerItem
import com.kerneldroid.karchiver.text.ui.KArchiverFolderPickerDialog
import com.kerneldroid.karchiver.ui.theme.KArchiverTheme
import com.kerneldroid.karchiver.presentation.components.CreateKind
import com.kerneldroid.karchiver.presentation.components.CreateNameDialog
import com.kerneldroid.karchiver.presentation.components.StableAlertDialog
import com.kerneldroid.karchiver.presentation.components.DialogScrollColumn
import com.kerneldroid.karchiver.presentation.components.KArchiverPasswordField
import com.kerneldroid.karchiver.presentation.components.dialogWindowFromView
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicInteger
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

class DialogStabilityInstrumentedTest {
    @get:Rule val compose = createComposeRule()

    private fun Window.screenBounds(): Rect {
        val xy = IntArray(2)
        decorView.getLocationOnScreen(xy)
        return Rect(xy[0], xy[1], xy[0] + decorView.width, xy[1] + decorView.height)
    }

    @Test fun nativeDialogWrapsContentAndKeepsFooterReachableAcrossUpdates() {
        val open = mutableStateOf(true)
        val expanded = mutableStateOf(false)
        val extraActions = mutableStateOf(false)
        val windowRef = AtomicReference<Window?>()
        compose.setContent {
            MaterialTheme {
                if (open.value) StableAlertDialog(
                    stableWidth = true,
                    onDismissRequest = { open.value = false },
                    title = { Text("Archive information") },
                    text = {
                        val view = LocalView.current
                        SideEffect { windowRef.set(dialogWindowFromView(view)) }
                        DialogScrollColumn(4.dp, Modifier.testTag("dialog-body")) {
                            Text("First line")
                            if (expanded.value) repeat(24) { Text("Result $it") }
                        }
                    },
                    confirmButton = { TextButton(onClick = {}, modifier = Modifier.testTag("stable-confirm")) { Text("Confirm") } },
                    dismissButton = {
                        if (extraActions.value) Column {
                            TextButton(onClick = {}) { Text("Additional action A") }
                            TextButton(onClick = {}) { Text("Additional action B") }
                        }
                    },
                )
            }
        }
        val button = compose.onNodeWithTag("stable-confirm").assertIsDisplayed()
        val body = compose.onNodeWithTag("dialog-body").assertIsDisplayed()
        val initialBody = body.fetchSemanticsNode().boundsInRoot
        val native = compose.runOnIdle { requireNotNull(windowRef.get()) }
        val initialWindow = compose.runOnIdle {
            assertEquals(R.style.Animation_KArchiver_Dialog, native.attributes.windowAnimations)
            native.screenBounds()
        }

        compose.runOnIdle { expanded.value = true }
        val expandedBody = body.fetchSemanticsNode().boundsInRoot
        assertTrue(expandedBody.height > initialBody.height)
        val expandedButton = button.fetchSemanticsNode().boundsInRoot
        compose.onNodeWithText("Result 23").performScrollTo().assertIsDisplayed()
        assertEquals(expandedButton, button.fetchSemanticsNode().boundsInRoot)
        compose.runOnIdle {
            assertSame(native, windowRef.get())
            assertEquals(initialWindow.width(), native.screenBounds().width())
            extraActions.value = true
        }
        compose.onNodeWithText("Additional action B").assertIsDisplayed()
        button.assertIsDisplayed()
        val finalRect = compose.runOnIdle {
            assertSame(native, windowRef.get())
            native.screenBounds()
        }
        compose.runOnIdle { open.value = false }
        button.assertDoesNotExist()
        compose.runOnIdle { open.value = true }
        button.assertIsDisplayed()
        compose.runOnIdle {
            val reopened = requireNotNull(windowRef.get())
            assertNotSame(native, reopened)
            assertEquals(finalRect, reopened.screenBounds())
            assertEquals(R.style.Animation_KArchiver_Dialog, reopened.attributes.windowAnimations)
        }
    }

    @Test fun fittingLongFormShowsEntirePasswordWithoutScrolling() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val config = context.resources.configuration
        assumeTrue(config.screenHeightDp >= 780 && config.fontScale <= 1.3f)
        val scroll = AtomicReference<ScrollState>()
        compose.setContent {
            MaterialTheme {
                StableAlertDialog(
                    stableWidth = true,
                    onDismissRequest = {},
                    title = { Text("Archive") },
                    text = {
                        val state = rememberScrollState()
                        SideEffect { scroll.set(state) }
                        DialogScrollColumn(spacing = 6.dp, scrollState = state) {
                            // Representative long options body that still fits the
                            // available window. The password must not be cut off by
                            // an artificial form-height cap.
                            Spacer(Modifier.height(355.dp))
                            KArchiverPasswordField("", {}, label = "Password")
                        }
                    },
                    confirmButton = { TextButton(onClick = {}) { Text("Extract") } },
                    dismissButton = { TextButton(onClick = {}) { Text("Cancel") } }
                )
            }
        }
        compose.onNode(hasSetTextAction()).assertIsDisplayed()
        compose.onNodeWithText("Extract").assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, scroll.get().maxValue) }
    }

    @Test fun constrainedDialogScrollsBodyButNotActions() {
        val scroll = AtomicReference<ScrollState>()
        compose.setContent {
            MaterialTheme {
                StableAlertDialog(
                    modifier = Modifier.heightIn(max = 300.dp),
                    stableWidth = true,
                    onDismissRequest = {},
                    title = { Text("Archive") },
                    text = {
                        val state = rememberScrollState()
                        SideEffect { scroll.set(state) }
                        DialogScrollColumn(spacing = 6.dp, scrollState = state) {
                            Spacer(Modifier.height(355.dp))
                            KArchiverPasswordField("", {}, label = "Password")
                        }
                    },
                    confirmButton = { TextButton(onClick = {}) { Text("Extract") } }
                )
            }
        }
        val button = compose.onNodeWithText("Extract").assertIsDisplayed()
        val before = button.fetchSemanticsNode().boundsInRoot
        compose.runOnIdle { assertTrue(scroll.get().maxValue > 0) }
        compose.onNode(hasSetTextAction()).performScrollTo().assertIsDisplayed()
        assertEquals(before, button.fetchSemanticsNode().boundsInRoot)
    }

    @Test fun actualSpaceCheckDialogRetryRemainsAvailableAcrossResultAndRefresh() {
        val pending = AtomicReference(CompletableDeferred<SpaceCheckResult>())
        val request = SpaceCheckRequest(
            archive = File("/fixture/archive.zip"),
            destination = File("/fixture/output"),
            volumes = emptyList(),
        )
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val refreshLabel = context.getString(R.string.bridge_refresh)
        compose.setContent {
            MaterialTheme {
                SpaceCheckDialog(request, onDismiss = {}, onChooseFolder = {},
                    inspect = { pending.get().await() })
            }
        }
        val refresh = compose.onNodeWithContentDescription(refreshLabel).assertIsDisplayed().assertIsNotEnabled()
        pending.get().complete(SpaceCheckResult.Unavailable(SpaceCheckResult.Reason.STALE))
        compose.waitUntil(5_000) {
            val node = refresh.fetchSemanticsNode()
            !node.config.contains(androidx.compose.ui.semantics.SemanticsProperties.Disabled)
        }
        refresh.assertIsEnabled()
        refresh.assertIsDisplayed()
        pending.set(CompletableDeferred())
        refresh.performClick()
        refresh.assertIsNotEnabled()
        refresh.assertIsDisplayed()
        pending.get().complete(SpaceCheckResult.Unavailable())
        compose.waitUntil(5_000) {
            !refresh.fetchSemanticsNode().config.contains(androidx.compose.ui.semantics.SemanticsProperties.Disabled)
        }
        refresh.assertIsDisplayed()
    }

    @SdkSuppress(minSdkVersion = 29)
    @Test fun realExtractionDialogCheckSpaceRefreshBackAndNestedPickerKeepNativeWindow() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val root = File(requireNotNull(context.getExternalFilesDir(null)), "dialog-check-${UUID.randomUUID()}")
        assertTrue(root.mkdirs())
        val archive = File(root, "fixture.zip")
        ZipOutputStream(archive.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("readme.txt"))
            zip.write(byteArrayOf(1, 2, 3))
            zip.closeEntry()
        }
        val storeOwner = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
        val lifecycleOwner = object : LifecycleOwner {
            private val registry = LifecycleRegistry(this)
            override val lifecycle: LifecycleRegistry get() = registry
        }
        val pending = AtomicReference(CompletableDeferred<SpaceCheckResult>().apply {
            complete(SpaceCheckResult.Unavailable(SpaceCheckResult.Reason.STALE))
        })
        val inspections = AtomicInteger()
        val opened = mutableStateOf<File?>(archive)
        val refreshLabel = context.getString(R.string.bridge_refresh)
        val spaceLabel = context.getString(R.string.bridge_check_space)
        try {
            val vm = runBlocking {
                withContext(Dispatchers.Main) {
                    lifecycleOwner.lifecycle.currentState = Lifecycle.State.RESUMED
                    ViewModelProvider(storeOwner, ViewModelProvider.NewInstanceFactory())[BrowserViewModel::class.java].also {
                        it.initialize(root.absolutePath, hideHidden = false, appContext = context)
                        withTimeout(10_000) { it.state.first { row -> !row.isLoading && row.currentDir == root } }
                    }
                }
            }
            compose.setContent {
                CompositionLocalProvider(LocalLifecycleOwner provides lifecycleOwner) {
                    KArchiverTheme(dynamicColor = false, microAnimations = true) {
                        BrowserExtractFlows(
                            vm = vm, currentDir = root, pendingExtract = opened.value,
                            previewVisible = false, onPendingExtractChange = { opened.value = it },
                            snackbar = remember { SnackbarHostState() }, scope = rememberCoroutineScope(),
                            spaceCheckEnabled = true,
                            inspectSpace = { inspections.incrementAndGet(); pending.get().await() }
                        )
                    }
                }
            }
            compose.onNodeWithText(archive.name).assertIsDisplayed()
            val main = compose.runOnIdle { visibleDialogWindows().single() }
            val width = compose.runOnIdle { main.screenBounds().width() }

            // Changing modes may require more or less space, but must keep
            // the same native dialog and stable width through the fade.
            val checkSpace = compose.onNodeWithText(spaceLabel).performScrollTo()
            compose.mainClock.autoAdvance = false
            checkSpace.performClick()
            sampleNativeFrames(main, width)
            compose.mainClock.autoAdvance = true
            val refresh = compose.onNodeWithContentDescription(refreshLabel).assertIsDisplayed()
            compose.waitUntil(5_000) { inspections.get() >= 1 }
            refresh.assertIsEnabled()
            compose.runOnIdle {
                assertSame(main, visibleDialogWindows().single())
                assertEquals(width, main.screenBounds().width())
            }

            val prior = inspections.get()
            pending.set(CompletableDeferred())
            compose.mainClock.autoAdvance = false
            refresh.performClick()
            sampleNativeFrames(main, width)
            compose.mainClock.autoAdvance = true
            refresh.assertIsNotEnabled()
            pending.get().complete(SpaceCheckResult.Unavailable())
            compose.waitUntil(5_000) { inspections.get() > prior }
            refresh.assertIsEnabled()
            compose.runOnIdle { assertEquals(width, main.screenBounds().width()) }

            // Exercise the same foreground refresh effect used by production while
            // holding the actual alert window open.
            val beforeResume = inspections.get()
            compose.runOnIdle {
                lifecycleOwner.lifecycle.currentState = Lifecycle.State.CREATED
                pending.set(CompletableDeferred<SpaceCheckResult>().apply {
                    complete(SpaceCheckResult.Unavailable())
                })
                lifecycleOwner.lifecycle.currentState = Lifecycle.State.RESUMED
            }
            compose.waitUntil(5_000) { inspections.get() > beforeResume }
            compose.runOnIdle { assertEquals(width, main.screenBounds().width()) }

            compose.mainClock.autoAdvance = false
            compose.onNodeWithText(context.getString(R.string.bridge_back)).performClick()
            sampleNativeFrames(main, width)
            compose.mainClock.autoAdvance = true
            compose.onNodeWithText(archive.name).assertIsDisplayed()
            compose.runOnIdle { assertSame(main, visibleDialogWindows().single()) }
            compose.onNodeWithText(spaceLabel).performScrollTo().performClick()
            refresh.assertIsEnabled()
            compose.runOnIdle { assertEquals(width, main.screenBounds().width()) }

            // The actual Space Check folder picker must stack over, not recreate,
            // the extraction alert. Back returns to the original native window.
            val pickerParentRect = compose.runOnIdle { main.screenBounds() }
            compose.onNodeWithText(context.getString(R.string.bridge_choose_folder)).performClick()
            compose.waitUntil(5_000) { visibleDialogWindowsOnMain().size == 2 }
            compose.runOnIdle {
                assertTrue(visibleDialogWindows().contains(main))
                assertEquals(pickerParentRect, main.screenBounds())
            }
            androidx.test.espresso.Espresso.pressBack()
            compose.waitUntil(5_000) { visibleDialogWindowsOnMain().size == 1 }
            refresh.assertIsDisplayed()
            compose.runOnIdle {
                assertSame(main, visibleDialogWindows().single())
                assertEquals(pickerParentRect, main.screenBounds())
                opened.value = null
            }
        } finally {
            compose.mainClock.autoAdvance = true
            runBlocking { withContext(Dispatchers.Main) {
                lifecycleOwner.lifecycle.currentState = Lifecycle.State.DESTROYED
                storeOwner.viewModelStore.clear()
            } }
            root.deleteRecursively()
        }
    }

    @SdkSuppress(minSdkVersion = 29)
    @Test fun actualFolderPickerOverParentRetainsParentWindowWhileLoadingAndClosing() {
        val childOpen = mutableStateOf(false)
        val pending = CompletableDeferred<List<FolderPickerItem>>()
        compose.setContent {
            MaterialTheme {
                StableAlertDialog(
                    title = { Text("Parent") }, text = { Text("Parent content") },
                    onDismissRequest = {},
                    confirmButton = {
                        val openChild = rememberDialogChildAction { childOpen.value = true }
                        TextButton(onClick = openChild) { Text("Open picker") }
                    }
                )
                if (childOpen.value) KArchiverFolderPickerDialog(
                    startPath = "/fixture", title = "Child folder picker",
                    confirmLabel = "Pick here", cancelLabel = "Cancel picker", emptyLabel = "Empty",
                    upContentDescription = "Up", listSubfolders = { pending.await() },
                    onPick = { _, _ -> childOpen.value = false },
                    onDismiss = { childOpen.value = false }
                )
            }
        }
        compose.onNodeWithText("Parent").assertIsDisplayed()
        val parent = compose.runOnIdle { visibleDialogWindows().single() }
        val rect = compose.runOnIdle { parent.screenBounds() }
        compose.onNodeWithText("Open picker").performClick()
        compose.onNodeWithText("Child folder picker").assertIsDisplayed()
        val child = compose.runOnIdle {
            assertEquals(rect, parent.screenBounds())
            visibleDialogWindows().single { it !== parent }
        }
        val childRect = compose.runOnIdle { child.screenBounds() }
        compose.onNodeWithText("Pick here").assertIsNotEnabled()
        pending.complete(listOf(FolderPickerItem("/fixture/subfolder", "Folder child")))
        compose.onNodeWithText("Folder child").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(rect, parent.screenBounds())
            assertEquals(childRect, child.screenBounds())
        }
        compose.onNodeWithText("Cancel picker").performClick()
        compose.onNodeWithText("Child folder picker").assertDoesNotExist()
        compose.runOnIdle {
            assertSame(parent, visibleDialogWindows().single())
            assertEquals(rect, parent.screenBounds())
        }
    }

    private fun visibleDialogWindows(): List<Window> {
        fun collect(view: View): List<Window> {
            val here = if (view is DialogWindowProvider) listOf(view.window) else emptyList()
            return if (view is ViewGroup) here + (0 until view.childCount).flatMap { collect(view.getChildAt(it)) }
                else here
        }
        return WindowInspector.getGlobalWindowViews().flatMap(::collect).distinct()
            .filter { it.decorView.isShown }
    }

    private fun visibleDialogWindowsOnMain(): List<Window> {
        val ref = AtomicReference<List<Window>>()
        InstrumentationRegistry.getInstrumentation().runOnMainSync { ref.set(visibleDialogWindows()) }
        return ref.get()
    }

    private fun sampleNativeFrames(window: Window, expectedWidth: Int) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        repeat(14) {
            compose.mainClock.advanceTimeByFrame()
            instrumentation.waitForIdleSync()
            instrumentation.runOnMainSync {
                assertSame(window, visibleDialogWindows().single())
                assertEquals(expectedWidth, window.screenBounds().width())
            }
        }
    }

    @Test fun createNameDialogDoesNotFocusTheEditorBeforeUserInput() {
        compose.setContent {
            MaterialTheme {
                CreateNameDialog(CreateKind.FILE, onConfirm = {}, onDismiss = {})
            }
        }
        compose.onNode(hasSetTextAction()).assertIsDisplayed().assertIsNotFocused()
    }

    @SdkSuppress(minSdkVersion = 29)
    @Test fun compressDialogResizesSmoothlyAcrossFormatsWithoutWindowJump() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val root = File(requireNotNull(context.getExternalFilesDir(null)), "compress-motion-${UUID.randomUUID()}")
        assertTrue(root.mkdirs())
        val sample = File(root, "sample.txt").apply { writeText("hello") }
        val storeOwner = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
        try {
            val vm = runBlocking {
                withContext(Dispatchers.Main) {
                    ViewModelProvider(storeOwner, ViewModelProvider.NewInstanceFactory())[BrowserViewModel::class.java].also {
                        it.initialize(root.absolutePath, hideHidden = false, appContext = context)
                        withTimeout(10_000) { it.state.first { row -> !row.isLoading && row.currentDir == root } }
                    }
                }
            }
            val selected = listOf(FileItem(sample, name = sample.name, isDirectory = false, extension = "txt", size = 5L))
            compose.setContent {
                KArchiverTheme(dynamicColor = false, microAnimations = true) {
                    BrowserCompressFlow(
                        visible = true, vm = vm, currentDir = root,
                        selectedItems = selected, defaultCompressFormat = CompressFormat.ZIP,
                        snackbar = remember { SnackbarHostState() }, scope = rememberCoroutineScope(),
                        onDismiss = {}
                    )
                }
            }
            val card = compose.onNodeWithTag(StableDialogCardTag).assertIsDisplayed()
            val confirmLabel = context.getString(R.string.browser_compress_title)
            compose.onNodeWithText(confirmLabel).assertIsDisplayed()
            val native = compose.runOnIdle { visibleDialogWindows().single() }
            val initialBounds = compose.runOnIdle { native.screenBounds() }
            val initialCard = card.fetchSemanticsNode().boundsInRoot
            val initialButton = compose.onNodeWithText(context.getString(R.string.action_cancel))
                .fetchSemanticsNode().boundsInRoot
            val initialFooterGap = initialCard.bottom - initialButton.bottom

            val heights = mutableListOf<Float>()
            compose.mainClock.autoAdvance = false
            compose.onNodeWithText(CompressFormat.TAR.label).performClick()
            repeat(40) {
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
                val frameBounds = compose.runOnIdle {
                    assertSame(native, visibleDialogWindows().single())
                    native.screenBounds()
                }
                assertEquals(initialBounds, frameBounds)
                val frameCard = card.fetchSemanticsNode().boundsInRoot
                val frameButton = compose.onNodeWithText(context.getString(R.string.action_cancel))
                    .fetchSemanticsNode().boundsInRoot
                assertEquals(initialFooterGap, frameCard.bottom - frameButton.bottom, 2f)
                heights.add(frameCard.height)
            }
            val finalHeight = heights.last()
            assertTrue("Expected TAR height ($finalHeight) < ZIP height (${initialCard.height})", finalHeight < initialCard.height - 20f)
            val intermediateShrink = heights.filter { it > finalHeight + 1f && it < initialCard.height - 1f }.distinct()
            assertTrue("Expected smooth multi-frame shrink, got intermediates=$intermediateShrink", intermediateShrink.size >= 4)
            assertMonotonicWithNoLateCliff("ZIP->TAR shrink", heights, shrinking = true)

            val expandHeights = mutableListOf<Float>()
            compose.onNodeWithText(CompressFormat.ZIP.label).performClick()
            repeat(40) {
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
                val frameBounds = compose.runOnIdle { native.screenBounds() }
                assertEquals(initialBounds, frameBounds)
                expandHeights.add(card.fetchSemanticsNode().boundsInRoot.height)
            }
            assertEquals(initialCard.height, expandHeights.last(), 2f)
            val intermediateExpand = expandHeights.filter { it > finalHeight + 1f && it < initialCard.height - 1f }.distinct()
            assertTrue("Expected smooth multi-frame expand, got intermediates=$intermediateExpand", intermediateExpand.size >= 4)
            assertMonotonicWithNoLateCliff("TAR->ZIP expand", expandHeights, shrinking = false)
        } finally {
            compose.mainClock.autoAdvance = true
            runBlocking { withContext(Dispatchers.Main) { storeOwner.viewModelStore.clear() } }
            root.deleteRecursively()
        }
    }

    private fun assertMonotonicWithNoLateCliff(label: String, heights: List<Float>, shrinking: Boolean) {
        var moved = false
        var settledSlowly = false
        for (i in 1 until heights.size) {
            val prev = heights[i - 1]
            val curr = heights[i]
            val delta = kotlin.math.abs(curr - prev)
            if (shrinking) {
                assertTrue("$label reversed at frame $i: $prev -> $curr (all=$heights)", curr <= prev + 0.5f)
            } else {
                assertTrue("$label reversed at frame $i: $prev -> $curr (all=$heights)", curr >= prev - 0.5f)
            }
            if (delta >= 8f) {
                assertFalse("$label snapped after settling at frame $i: $prev -> $curr (all=$heights)", settledSlowly)
                moved = true
            } else if (moved && delta < 8f) {
                settledSlowly = true
            }
        }
    }

    @SdkSuppress(minSdkVersion = 29)
    @Test fun batchRenamePreviewFitsThreeRowsTightlyAndScrollsOnOverflow() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val items = mutableStateOf(
            (0 until 3).map { i -> FileItem(File("/fixture/file_$i.txt"), name = "file_$i.txt", isDirectory = false, extension = "txt", size = 10L) }
        )
        compose.setContent {
            KArchiverTheme(dynamicColor = false, microAnimations = true) {
                BatchRenameDialog(
                    items = items.value,
                    existingNames = items.value.map { it.name }.toSet(),
                    onApply = {},
                    onDismiss = {}
                )
            }
        }
        val list = compose.onNodeWithTag("batch-rename-preview-list").assertIsDisplayed()
        compose.onNodeWithText("file_0.txt").assertIsDisplayed()
        compose.onNodeWithText("file_2.txt").assertIsDisplayed()
        val threeRowHeightDp = with(compose.density) { list.fetchSemanticsNode().boundsInRoot.height.toDp() }
        assertTrue("Expected tight 3-row preview height (< 125.dp), got $threeRowHeightDp", threeRowHeightDp < 125.dp)

        // Expand to 10 items: box stays capped at 3 rows and scrolls cleanly up and down.
        compose.runOnIdle {
            items.value = (0 until 10).map { i ->
                FileItem(File("/fixture/file_$i.txt"), name = "file_$i.txt", isDirectory = false, extension = "txt", size = 10L)
            }
        }
        val cappedHeightDp = with(compose.density) { list.fetchSemanticsNode().boundsInRoot.height.toDp() }
        assertTrue("Expected capped 3-row height (< 105.dp), got $cappedHeightDp", cappedHeightDp < 105.dp)
        assertEquals(threeRowHeightDp.value, cappedHeightDp.value, 8f)
        compose.onNodeWithText("file_9.txt").assertDoesNotExist()
        list.performScrollToIndex(9)
        compose.onNodeWithText("file_9.txt").assertIsDisplayed()
        list.performScrollToIndex(0)
        compose.onNodeWithText("file_0.txt").assertIsDisplayed()

        // Switching tabs keeps the fixed native window stationary.
        val native = compose.runOnIdle { visibleDialogWindows().single() }
        val bounds = compose.runOnIdle { native.screenBounds() }
        compose.onNodeWithText(context.getString(R.string.browser_batch_rename_tab_replace)).performClick()
        compose.onNodeWithText(context.getString(R.string.browser_batch_rename_tab_format)).performClick()
        compose.runOnIdle {
            assertSame(native, visibleDialogWindows().single())
            assertEquals(bounds, native.screenBounds())
        }
    }

    @Test fun batchExtractArchiveListFitsThreeRowsTightlyAndScrollsOnOverflow() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val root = File(requireNotNull(context.getExternalFilesDir(null)), "batch-extract-ui-${UUID.randomUUID()}")
        assertTrue(root.mkdirs())
        val storeOwner = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
        try {
            val vm = runBlocking {
                withContext(Dispatchers.Main) {
                    ViewModelProvider(storeOwner, ViewModelProvider.NewInstanceFactory())[BrowserViewModel::class.java].also {
                        it.initialize(root.absolutePath, hideHidden = false, appContext = context)
                        withTimeout(10_000) { it.state.first { row -> !row.isLoading && row.currentDir == root } }
                    }
                }
            }
            val files = (0 until 10).map { i -> File(root, "archive_$i.zip") }
            compose.setContent {
                KArchiverTheme(dynamicColor = false, microAnimations = false) {
                    BatchExtractDialog(
                        vm = vm, currentDir = root, archives = files,
                        onDismiss = {}, onStarted = {},
                        snackbar = remember { SnackbarHostState() },
                        scope = rememberCoroutineScope()
                    )
                }
            }
            val list = compose.onNodeWithTag("batch-extract-archive-list").assertIsDisplayed()
            val cappedHeightDp = with(compose.density) { list.fetchSemanticsNode().boundsInRoot.height.toDp() }
            assertTrue("Expected compact 3-row archive list (< 130.dp), got $cappedHeightDp", cappedHeightDp < 130.dp)
            compose.onNodeWithText("archive_9.zip").assertDoesNotExist()
            list.performScrollToIndex(9)
            compose.onNodeWithText("archive_9.zip").assertIsDisplayed()
            list.performScrollToIndex(0)
            compose.onNodeWithText("archive_0.zip").assertIsDisplayed()
        } finally {
            runBlocking { withContext(Dispatchers.Main) { storeOwner.viewModelStore.clear() } }
            root.deleteRecursively()
        }
    }
}
