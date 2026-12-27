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
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DualBrowserInstrumentedTest {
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
