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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BrowserInitializationInstrumentedTest {
    @Test
    fun cancelledSavedPathInitializationCanBeRetried() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val root = File(requireNotNull(context.getExternalFilesDir(null)), "browser-${UUID.randomUUID()}")
        val folder = File(root, "folder")
        val file = File(root, "file.txt")
        val owner = object : ViewModelStoreOwner {
            override val viewModelStore = ViewModelStore()
        }
        try {
            assertTrue(folder.mkdirs())
            file.writeText("fixture")
            withContext(Dispatchers.Main) {
                val vm = ViewModelProvider(owner, ViewModelProvider.NewInstanceFactory())[BrowserViewModel::class.java]
                val initial = launch(start = CoroutineStart.UNDISPATCHED) {
                    vm.initialize(root.absolutePath, hideHidden = true, appContext = context)
                }
                // The saved-path IO continuation cannot resume while Main is executing this block.
                initial.cancelAndJoin()
                vm.initialize(root.absolutePath, hideHidden = true, appContext = context)
                val loaded = withTimeout(10_000) {
                    vm.state.first { it.currentDir == root && !it.isLoading && it.items.size == 2 }
                }
                assertEquals(setOf(folder.name, file.name), loaded.items.map { it.name }.toSet())
                assertTrue(loaded.items.single { it.name == folder.name }.isDirectory)
            }
        } finally {
            withContext(Dispatchers.Main) { owner.viewModelStore.clear() }
            root.deleteRecursively()
        }
        Unit
    }
}
