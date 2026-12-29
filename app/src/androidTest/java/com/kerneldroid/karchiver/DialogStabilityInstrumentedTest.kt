package com.kerneldroid.karchiver

import android.content.Context
import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import androidx.compose.ui.window.DialogWindowProvider
import android.view.Window
import androidx.compose.foundation.layout.Column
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
import com.kerneldroid.karchiver.data.space.SpaceCheckRequest
import com.kerneldroid.karchiver.data.space.SpaceCheckResult
import com.kerneldroid.karchiver.presentation.browser.SpaceCheckDialog
import com.kerneldroid.karchiver.presentation.browser.BrowserExtractFlows
import com.kerneldroid.karchiver.presentation.browser.BrowserViewModel
import com.kerneldroid.karchiver.presentation.components.rememberDialogChildAction
import com.kerneldroid.karchiver.text.ui.FolderPickerItem
import com.kerneldroid.karchiver.text.ui.KArchiverFolderPickerDialog
import com.kerneldroid.karchiver.ui.theme.KArchiverTheme
import com.kerneldroid.karchiver.presentation.components.CreateKind
import com.kerneldroid.karchiver.presentation.components.CreateNameDialog
import com.kerneldroid.karchiver.presentation.components.StableAlertDialog
import com.kerneldroid.karchiver.presentation.components.StableDialogScrollColumn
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
import org.junit.Rule
import org.junit.Test

class DialogStabilityInstrumentedTest {
    @get:Rule val compose = createComposeRule()

    private fun Window.screenBounds(): Rect {
        val xy = IntArray(2)
        decorView.getLocationOnScreen(xy)
        return Rect(xy[0], xy[1], xy[0] + decorView.width, xy[1] + decorView.height)
    }

    @Test fun realNativeWindowAndFooterDoNotResizeWhenAsyncBodyChangesOrReopens() {
        val open = mutableStateOf(true)
        val expanded = mutableStateOf(false)
        val extraActions = mutableStateOf(false)
        val windowRef = AtomicReference<Window?>()
        compose.setContent {
            MaterialTheme {
                if (open.value) StableAlertDialog(
                    stableWidth = true,
                    stableHeight = 360.dp,
                    onDismissRequest = { open.value = false },
                    title = { Text("Archive information") },
                    text = {
                        val view = LocalView.current
                        SideEffect { windowRef.set(dialogWindowFromView(view)) }
                        StableDialogScrollColumn(180.dp, 4.dp, Modifier.testTag("stable-body")) {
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
        val body = compose.onNodeWithTag("stable-body").assertIsDisplayed()
        val initialButton = button.fetchSemanticsNode().boundsInRoot
        val initialBody = body.fetchSemanticsNode().boundsInRoot
        val native = compose.runOnIdle { requireNotNull(windowRef.get()) }
        val initialWindow = compose.runOnIdle {
            assertEquals(R.style.Animation_KArchiver_Dialog, native.attributes.windowAnimations)
            native.screenBounds()
        }

        compose.runOnIdle { expanded.value = true }
        compose.waitForIdle()
        assertEquals(initialButton, button.fetchSemanticsNode().boundsInRoot)
        assertEquals(initialBody, body.fetchSemanticsNode().boundsInRoot)
        compose.onNodeWithText("Result 23").performScrollTo().assertIsDisplayed()
        assertEquals(initialButton, button.fetchSemanticsNode().boundsInRoot)
        compose.runOnIdle {
            assertSame(native, windowRef.get())
            assertEquals(initialWindow, native.screenBounds())
            extraActions.value = true
        }
        compose.onNodeWithText("Additional action B").assertIsDisplayed()
        button.assertIsDisplayed()
        compose.runOnIdle {
            // The extra footer may consume vertical text space, but the actual
            // native window must keep both its edges and center unchanged.
            assertEquals(initialWindow, native.screenBounds())
            open.value = false
        }
        button.assertDoesNotExist()
        compose.runOnIdle { open.value = true }
        button.assertIsDisplayed()
        compose.runOnIdle {
            val reopened = requireNotNull(windowRef.get())
            assertNotSame(native, reopened)
            assertEquals(initialWindow, reopened.screenBounds())
            assertEquals(R.style.Animation_KArchiver_Dialog, reopened.attributes.windowAnimations)
        }
    }

    @Test fun actualSpaceCheckDialogRetryStaysInPlaceAcrossResultAndRefresh() {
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
        val initial = refresh.fetchSemanticsNode().boundsInRoot
        pending.get().complete(SpaceCheckResult.Unavailable(SpaceCheckResult.Reason.STALE))
        compose.waitUntil(5_000) {
            val node = refresh.fetchSemanticsNode()
            !node.config.contains(androidx.compose.ui.semantics.SemanticsProperties.Disabled)
        }
        refresh.assertIsEnabled()
        assertEquals(initial, refresh.fetchSemanticsNode().boundsInRoot)
        pending.set(CompletableDeferred())
        refresh.performClick()
        refresh.assertIsNotEnabled()
        assertEquals(initial, refresh.fetchSemanticsNode().boundsInRoot)
        pending.get().complete(SpaceCheckResult.Unavailable())
        compose.waitUntil(5_000) {
            !refresh.fetchSemanticsNode().config.contains(androidx.compose.ui.semantics.SemanticsProperties.Disabled)
        }
        assertEquals(initial, refresh.fetchSemanticsNode().boundsInRoot)
    }

    @SdkSuppress(minSdkVersion = 29)
    @Test fun realExtractionDialogCheckSpaceRefreshBackAndNestedPickerKeepNativeRect() {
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
            val rect = compose.runOnIdle { main.screenBounds() }

            // A fast initial result should never change the native frame during the
            // actual Options -> Check Space fade, even if its body/footer change.
            val checkSpace = compose.onNodeWithText(spaceLabel).performScrollTo()
            compose.mainClock.autoAdvance = false
            checkSpace.performClick()
            sampleNativeFrames(main, rect)
            compose.mainClock.autoAdvance = true
            val refresh = compose.onNodeWithContentDescription(refreshLabel).assertIsDisplayed()
            compose.waitUntil(5_000) { inspections.get() >= 1 }
            refresh.assertIsEnabled()
            compose.runOnIdle {
                assertSame(main, visibleDialogWindows().single())
                assertEquals(rect, main.screenBounds())
            }

            val prior = inspections.get()
            pending.set(CompletableDeferred())
            compose.mainClock.autoAdvance = false
            refresh.performClick()
            sampleNativeFrames(main, rect)
            compose.mainClock.autoAdvance = true
            refresh.assertIsNotEnabled()
            pending.get().complete(SpaceCheckResult.Unavailable())
            compose.waitUntil(5_000) { inspections.get() > prior }
            refresh.assertIsEnabled()
            compose.runOnIdle { assertEquals(rect, main.screenBounds()) }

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
            compose.runOnIdle { assertEquals(rect, main.screenBounds()) }

            compose.mainClock.autoAdvance = false
            compose.onNodeWithText(context.getString(R.string.bridge_back)).performClick()
            sampleNativeFrames(main, rect)
            compose.mainClock.autoAdvance = true
            compose.onNodeWithText(archive.name).assertIsDisplayed()
            compose.runOnIdle { assertSame(main, visibleDialogWindows().single()) }
            compose.onNodeWithText(spaceLabel).performScrollTo().performClick()
            refresh.assertIsEnabled()
            compose.runOnIdle { assertEquals(rect, main.screenBounds()) }

            // The actual Space Check folder picker must stack over, not recreate,
            // the extraction alert. Back returns to the original native window.
            compose.onNodeWithText(context.getString(R.string.bridge_choose_folder)).performClick()
            compose.waitUntil(5_000) { visibleDialogWindowsOnMain().size == 2 }
            compose.runOnIdle {
                assertTrue(visibleDialogWindows().contains(main))
                assertEquals(rect, main.screenBounds())
            }
            androidx.test.espresso.Espresso.pressBack()
            compose.waitUntil(5_000) { visibleDialogWindowsOnMain().size == 1 }
            refresh.assertIsDisplayed()
            compose.runOnIdle {
                assertSame(main, visibleDialogWindows().single())
                assertEquals(rect, main.screenBounds())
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

    private fun sampleNativeFrames(window: Window, expected: Rect) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        repeat(14) {
            compose.mainClock.advanceTimeByFrame()
            instrumentation.waitForIdleSync()
            instrumentation.runOnMainSync { assertEquals(expected, window.screenBounds()) }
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
}
