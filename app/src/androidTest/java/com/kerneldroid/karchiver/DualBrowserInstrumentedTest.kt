package com.kerneldroid.karchiver

import android.content.Context
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.test.core.app.ApplicationProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kerneldroid.karchiver.presentation.browser.BrowserViewModel
import com.kerneldroid.karchiver.presentation.browser.BrowserPane
import com.kerneldroid.karchiver.data.BrowserQuickFilter
import com.kerneldroid.karchiver.data.TypeFilter
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DualBrowserInstrumentedTest {
    @Test fun passiveBackAndFiltersStayIndependentAcrossSwitchesAndDisable() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val root = File(requireNotNull(context.getExternalFilesDir(null)), "dual-back-${UUID.randomUUID()}")
        val a = File(root, "A")
        val b = File(root, "B")
        val owner = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
        assertTrue(a.mkdirs())
        assertTrue(b.mkdirs())
        File(a, "a.zip").writeText("archive fixture")
        File(b, "b.txt").writeText("document fixture")
        try {
            withContext(Dispatchers.Main) {
                val vm = ViewModelProvider(owner, ViewModelProvider.NewInstanceFactory())[BrowserViewModel::class.java]
                vm.initialize(a.absolutePath, hideHidden = false, appContext = context)
                withTimeout(10_000) { vm.state.first { !it.isLoading && it.currentDir == a } }
                vm.setDualModeEnabled(true)
                withTimeout(10_000) { vm.dualBrowser.first { it.inactive?.isLoading == false } }
                // A fold can happen while a normal filesystem route is authorizing on IO.
                assertTrue(vm.navigateInactivePane(BrowserPane.B, a, b))
                vm.cancelInactiveNavigation()
                delay(200)
                assertEquals(a, vm.dualBrowser.value.inactive?.currentDir)
                assertEquals(a, vm.state.value.currentDir)
                vm.setQuickFilter(BrowserQuickFilter.ARCHIVES)
                vm.setTypeFilter(TypeFilter.FILES)
                withTimeout(10_000) { vm.state.first { !it.isLoading && it.typeFilter == TypeFilter.FILES } }
                assertTrue(vm.navigateInactivePane(BrowserPane.B, a, b))
                withTimeout(10_000) { vm.dualBrowser.first { it.inactive?.let { p -> p.currentDir == b && !p.isLoading } == true } }
                assertEquals(BrowserPane.A, vm.dualBrowser.value.active)
                assertEquals(a, vm.state.value.currentDir)
                assertEquals(BrowserQuickFilter.ARCHIVES, vm.state.value.quickFilter)
                assertNull(vm.dualBrowser.value.inactive?.quickFilter)
                assertEquals(TypeFilter.ALL, vm.dualBrowser.value.inactive?.typeFilter)

                val oldEpoch = vm.dualBrowser.value.activeEpoch
                assertTrue(vm.activateBrowserPane(BrowserPane.B))
                vm.setQuickFilter(BrowserQuickFilter.DOCUMENTS)
                withTimeout(10_000) { vm.state.first { !it.isLoading && it.quickFilter == BrowserQuickFilter.DOCUMENTS } }
                assertTrue(vm.activateBrowserPane(BrowserPane.A))
                assertFalse(vm.isActiveBrowserPane(BrowserPane.A, a, oldEpoch))
                assertEquals(BrowserQuickFilter.ARCHIVES, vm.state.value.quickFilter)
                assertEquals(TypeFilter.FILES, vm.state.value.typeFilter)
                assertTrue(vm.navigateInactivePaneUp(BrowserPane.B, b))
                withTimeout(10_000) { vm.dualBrowser.first { it.inactive?.let { p -> p.currentDir == root && !p.isLoading } == true } }
                assertEquals(BrowserPane.A, vm.dualBrowser.value.active)
                assertEquals(a, vm.state.value.currentDir)
                assertEquals(BrowserQuickFilter.DOCUMENTS, vm.dualBrowser.value.inactive?.quickFilter)
                assertFalse(vm.navigateInactivePaneUp(BrowserPane.B, b)) // stale row

                // Global default changes are for a new pane, not an override of existing filters.
                vm.applyDefaultTypeFilter(TypeFilter.FOLDERS)
                assertEquals(TypeFilter.FILES, vm.state.value.typeFilter)
                assertEquals(TypeFilter.ALL, vm.dualBrowser.value.inactive?.typeFilter)
                vm.setDualModeEnabled(false)
                assertEquals(TypeFilter.FILES, vm.state.value.typeFilter)
                assertEquals(a, vm.state.value.currentDir)
                vm.setDualModeEnabled(true)
                withTimeout(10_000) { vm.dualBrowser.first { it.inactive?.isLoading == false } }
                assertEquals(TypeFilter.FOLDERS, vm.dualBrowser.value.inactive?.typeFilter)
                assertNull(vm.dualBrowser.value.inactive?.quickFilter)
            }
        } finally {
            withContext(Dispatchers.Main) { owner.viewModelStore.clear() }
            root.deleteRecursively()
        }
    }

    @Test fun acceptedRoutesFinishInTheirOwnPaneAcrossAnImmediateHandoffAndFold() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val root = File(requireNotNull(context.getExternalFilesDir(null)), "dual-handoff-${UUID.randomUUID()}")
        val a = File(root, "A")
        val b = File(root, "B")
        val child = File(a, "child")
        val owner = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
        assertTrue(child.mkdirs())
        assertTrue(b.mkdirs())
        try {
            withContext(Dispatchers.Main) {
                val vm = ViewModelProvider(owner, ViewModelProvider.NewInstanceFactory())[BrowserViewModel::class.java]
                vm.initialize(a.absolutePath, hideHidden = false, appContext = context)
                withTimeout(10_000) { vm.state.first { !it.isLoading && it.currentDir == a } }
                vm.setDualModeEnabled(true)
                withTimeout(10_000) { vm.dualBrowser.first { it.inactive?.isLoading == false } }

                // B's directory check is suspended on IO while the toolbar changes
                // owner. Both requests must complete in their original physical pane.
                vm.navigateTo(child)
                assertTrue(vm.navigateInactivePane(BrowserPane.B, a, b))
                assertTrue(vm.activateBrowserPane(BrowserPane.B))
                withTimeout(10_000) { vm.state.first { it.currentDir == b && !it.isLoading } }
                withTimeout(10_000) { vm.dualBrowser.first {
                    it.inactive?.let { pane -> pane.currentDir == child && !pane.isLoading } == true
                } }
                assertEquals(b, vm.state.value.currentDir)
                assertEquals(child, vm.dualBrowser.value.inactive?.currentDir)

                // An edge fold toward A must not discard A's own pending Back.
                assertTrue(vm.navigateInactivePaneUp(BrowserPane.A, child))
                assertTrue(vm.activateBrowserPane(BrowserPane.A))
                vm.cancelHiddenPaneNavigation(BrowserPane.B)
                withTimeout(10_000) { vm.state.first { it.currentDir == a && !it.isLoading } }
                assertEquals(BrowserPane.A, vm.dualBrowser.value.active)
                assertEquals(b, vm.dualBrowser.value.inactive?.currentDir)
            }
        } finally {
            withContext(Dispatchers.Main) { owner.viewModelStore.clear() }
            root.deleteRecursively()
        }
    }

    @Test fun realIndependentFoldersOwnTheirSelectionAndPasteDestination() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val root = File(requireNotNull(context.getExternalFilesDir(null)), "dual-${UUID.randomUUID()}")
        val a = File(root, "A")
        val b = File(root, "B")
        val third = File(root, "third")
        assertTrue(a.mkdirs())
        assertTrue(b.mkdirs())
        assertTrue(third.mkdirs())
        val source = File(a, "needle.txt")
        source.writeText("dual pane fixture")
        val replacement = File(a, "new-clipboard.txt").apply { writeText("new") }
        val owner = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            withContext(Dispatchers.Main) {
                val vm = ViewModelProvider(owner, ViewModelProvider.NewInstanceFactory())[BrowserViewModel::class.java]
                vm.initialize(a.absolutePath, hideHidden = false, appContext = context)
                withTimeout(10_000) { vm.state.first { !it.isLoading && it.currentDir == a } }
                vm.setDualModeEnabled(true)
                withTimeout(10_000) { vm.dualBrowser.first { it.inactive?.isLoading == false } }
                assertTrue(vm.activateBrowserPane(BrowserPane.B))
                vm.navigateTo(b)
                withTimeout(10_000) { vm.state.first { !it.isLoading && it.currentDir == b } }
                assertTrue(vm.activateBrowserPane(BrowserPane.A))
                assertEquals(a, vm.state.value.currentDir)
                vm.setQuery("needle")
                withTimeout(10_000) { vm.state.first { !it.isLoading && it.items.size == 1 && it.items[0].file == source } }
                vm.toggleSelect(source.absolutePath)
                assertFalse(vm.activateBrowserPane(BrowserPane.B))
                assertEquals(a, vm.state.value.currentDir)
                vm.copySelection()
                assertTrue(vm.activateBrowserPane(BrowserPane.B))
                assertEquals(b, vm.state.value.currentDir)
                assertTrue(vm.state.value.selected.isEmpty())
                assertEquals("", vm.state.value.query)
                assertEquals(listOf(source), vm.clipboard?.first)

                // User can navigate immediately after accepting Paste. The operation must
                // retain B, rather than retargeting the third directory after listNames.
                val completion = CompletableDeferred<Result<Unit>>()
                vm.paste { completion.complete(it) }
                vm.navigateTo(third)
                withTimeout(10_000) { vm.state.first { !it.isLoading && it.currentDir == third } }
                val result = withTimeout(30_000) { completion.await() }
                assertTrue(result.isSuccess)
                assertFalse(File(third, source.name).exists())
                assertEquals(source.readText(), File(b, source.name).readText())

                assertTrue(vm.activateBrowserPane(BrowserPane.A))
                assertEquals(a, vm.state.value.currentDir)
                assertEquals("needle", vm.state.value.query)
                vm.setQuery("")
                withTimeout(10_000) { vm.state.first { !it.isLoading && it.items.any { row -> row.file == replacement } } }
                vm.toggleSelect(replacement.path)
                vm.copySelection()
                assertTrue(vm.activateBrowserPane(BrowserPane.B))
                vm.setDualModeEnabled(false)
                assertEquals(third, vm.state.value.currentDir)
                assertNull(vm.dualBrowser.value.inactive)
                assertEquals(listOf(replacement), vm.clipboard?.first)
            }
        } finally {
            withContext(Dispatchers.Main) { owner.viewModelStore.clear() }
            scenario.close()
            root.deleteRecursively()
        }
    }
}
