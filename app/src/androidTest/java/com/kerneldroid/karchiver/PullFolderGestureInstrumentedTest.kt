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
import com.kerneldroid.karchiver.presentation.browser.BrowserFilesScrollTag
import com.kerneldroid.karchiver.presentation.browser.BrowserPullInfoTag
import com.kerneldroid.karchiver.presentation.browser.BrowserScreen
import com.kerneldroid.karchiver.presentation.browser.BrowserViewModel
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

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class PullFolderGestureInstrumentedTest {
    @get:Rule val compose = createComposeRule()

    @Test fun realBrowserCardExistsOnlyWhileThePullPointerIsHeld() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val root = File(requireNotNull(context.getExternalFilesDir(null)), "p2r-gesture-${UUID.randomUUID()}")
        val owner = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
        try {
            assertTrue(root.mkdir())
            repeat(48) { File(root, "file-$it.bin").writeBytes(ByteArray(100)) }
            val vm = runBlocking {
                withContext(Dispatchers.Main) {
                    ViewModelProvider(owner, ViewModelProvider.NewInstanceFactory())[BrowserViewModel::class.java]
                        .also {
                            it.initialize(root.absolutePath, hideHidden = false, appContext = context)
                            withTimeout(10_000) { it.state.first { row -> !row.isLoading && row.items.size == 48 } }
                        }
                }
            }
            compose.setContent {
                KArchiverTheme {
                    BrowserScreen(vm = vm, barLifted = false, onOpenDrawer = {})
                }
            }
            val list = compose.onNodeWithTag(BrowserFilesScrollTag)
            val p2r = compose.onNodeWithTag(BrowserPullInfoTag)
            p2r.assertDoesNotExist()
            list.performTouchInput {
                down(Offset(width * .5f, height * .15f))
                moveBy(Offset(0f, height * .65f))
            }
            try {
                compose.waitUntil(5_000) {
                    compose.onAllNodesWithTag(BrowserPullInfoTag).fetchSemanticsNodes().isNotEmpty()
                }
                p2r.assertIsDisplayed()
            } finally {
                list.performTouchInput { up() }
            }
            compose.waitUntil(5_000) {
                compose.onAllNodesWithTag(BrowserPullInfoTag).fetchSemanticsNodes().isEmpty()
            }
            // Release may have started a normal listing refresh, or the scan may have
            // completed before release. Neither may mount the card again.
            compose.waitUntil(10_000) {
                val size = vm.folderSize.value
                !size.isCalculating && size.bytes == 4800L && !vm.refreshing.value
            }
            p2r.assertDoesNotExist()
        } finally {
            runBlocking { withContext(Dispatchers.Main) { owner.viewModelStore.clear() } }
            root.deleteRecursively()
        }
    }
}
