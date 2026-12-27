package com.kerneldroid.karchiver

import android.content.Context
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kerneldroid.karchiver.data.elevation.ElevatedScopes
import com.kerneldroid.karchiver.presentation.browser.BrowserViewModel
import com.kerneldroid.karchiver.presentation.browser.BrowserPane
import java.io.File
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Uses the packaged JNI library, browser state and private app storage. No storage grant is needed. */
@RunWith(AndroidJUnit4::class)
class SiftBrowserInstrumentedTest {
    @Test
    fun exclusionAppliesToOrdinarySearchInBothPanesButNotBrowsing() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        // An app-owned internal directory is safe to fixture but falls under
        // the Android system-path exclusion. No Root, Shizuku, or grant needed.
        val root = File(context.cacheDir, "search-scope-${UUID.randomUUID()}")
        assertTrue(root.mkdir())
        val needle = File(root, "needle.txt").apply { writeText("fixture") }
        val ordinary = File(root, "ordinary.txt").apply { writeText("fixture") }
        val owner = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
        try {
            withContext(Dispatchers.Main) {
                val vm = ViewModelProvider(owner, ViewModelProvider.NewInstanceFactory())[BrowserViewModel::class.java]
                vm.repository.elevatedScopes = ElevatedScopes(excludeFromSearch = false)
                vm.initialize(root.absolutePath, hideHidden = false, appContext = context)
                withTimeout(10_000) { vm.state.first { !it.isLoading && it.items.size == 2 } }
                vm.setQuery("needle")
                withTimeout(10_000) { vm.state.first { !it.isLoading && it.items.map { row -> row.file } == listOf(needle) } }
                assertTrue(!vm.state.value.searchDeep)
                vm.setDualModeEnabled(true)
                withTimeout(10_000) {
                    vm.dualBrowser.first { it.inactive?.let { pane -> pane.items.size == 2 && !pane.isLoading } == true }
                }
                assertTrue(vm.activateBrowserPane(BrowserPane.B))

                // As on changing settings, refresh while A retains its ordinary
                // search and B retains a browsing listing in the same folder.
                vm.repository.elevatedScopes = ElevatedScopes(excludeFromSearch = true)
                vm.refresh()
                withTimeout(10_000) {
                    vm.dualBrowser.first {
                        it.inactive?.let { pane -> pane.query == "needle" && !pane.isLoading && pane.items.isEmpty() } == true
                    }
                }
                withTimeout(10_000) { vm.state.first { !it.isLoading && it.items.size == 2 } }
                assertEquals(setOf(needle, ordinary), vm.state.value.items.map { it.file }.toSet())
                assertTrue(vm.activateBrowserPane(BrowserPane.A))
                assertTrue(vm.state.value.items.isEmpty())

                // Active filename search follows the same exclusion, without Sift.
                vm.repository.elevatedScopes = ElevatedScopes(excludeFromSearch = false)
                vm.refresh()
                withTimeout(10_000) { vm.state.first { !it.isLoading && it.items.map { row -> row.file } == listOf(needle) } }
                vm.repository.elevatedScopes = ElevatedScopes(excludeFromSearch = true)
                vm.refresh()
                withTimeout(10_000) { vm.state.first { !it.isLoading && it.items.isEmpty() } }
                assertTrue(!vm.state.value.searchDeep)
                vm.setQuery("")
                withTimeout(10_000) { vm.state.first { !it.isLoading && it.items.size == 2 } }
            }
        } finally {
            withContext(Dispatchers.Main) { owner.viewModelStore.clear() }
            root.deleteRecursively()
        }
        Unit
    }

    @Test
    fun archiveResultIsActionableAndOldRowsDisappearWhenTyping() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val root = File(requireNotNull(context.getExternalFilesDir(null)), "sift-${UUID.randomUUID()}")
        val archive = File(root, "fixture.zip")
        val owner = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
        try {
            assertTrue(root.mkdir())
            ZipOutputStream(archive.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("logs/день.txt"))
                zip.write("first line\nПривет, Sift!\n".toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            withContext(Dispatchers.Main) {
                val vm = ViewModelProvider(owner, ViewModelProvider.NewInstanceFactory())[BrowserViewModel::class.java]
                vm.initialize(root.absolutePath, hideHidden = false, appContext = context)
                withTimeout(10_000) { vm.state.first { !it.isLoading && it.items.any { row -> row.file == archive } } }
                val query = "entry:*.txt content:Привет"
                vm.setQuery(query)
                val found = withTimeout(10_000) {
                    vm.state.first { it.query == query && it.searchDeep && !it.isLoading }
                }
                val row = found.items.single()
                assertEquals(archive, row.file)
                val description = row.snippet.orEmpty()
                assertTrue(description.contains("zip", ignoreCase = true))
                assertTrue(description.contains("logs/день.txt:2"))
                assertTrue(description.contains("Привет"))

                // Streaming a refresh must not discard a selected real file when a batch is incomplete.
                vm.setSelection(setOf(archive.absolutePath))
                vm.refresh()
                val refreshed = withTimeout(10_000) { vm.state.first { !it.isLoading } }
                assertEquals(setOf(archive.absolutePath), refreshed.selected)
                vm.setSelection(emptySet())

                vm.setQuery("archive:день")
                assertTrue(vm.state.value.items.isEmpty())
                val absent = "content:definitely-absent"
                vm.setQuery(absent)
                val empty = withTimeout(10_000) {
                    vm.state.first { it.query == absent && it.searchDeep && !it.isLoading }
                }
                assertTrue(empty.items.isEmpty())
            }
        } finally {
            withContext(Dispatchers.Main) { owner.viewModelStore.clear() }
            root.deleteRecursively()
        }
        Unit
    }
}
