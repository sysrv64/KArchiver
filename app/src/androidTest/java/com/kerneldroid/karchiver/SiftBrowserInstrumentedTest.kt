package com.kerneldroid.karchiver

import android.content.Context
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kerneldroid.karchiver.presentation.browser.BrowserViewModel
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
