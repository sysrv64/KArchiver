package com.kerneldroid.karchiver

import android.view.KeyEvent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import com.kerneldroid.karchiver.data.PreviewEntry
import com.kerneldroid.karchiver.data.PreviewListing
import org.junit.Assert.assertTrue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.test.platform.app.InstrumentationRegistry
import com.kerneldroid.karchiver.presentation.browser.ArchivePreviewUiState
import com.kerneldroid.karchiver.presentation.browser.PreviewSheet
import com.kerneldroid.karchiver.presentation.browser.ViewMode
import java.io.File
import org.junit.Rule
import org.junit.Test

class PreviewLoadingInstrumentedTest {
    @get:Rule val compose = createComposeRule()

    @Test fun backOnTheLoadingPreviewReturnsToItsParent() {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val working = instrument.targetContext.getString(R.string.browser_working_with_archive)
        val previewVisible = mutableStateOf(true)
        val file = File("/storage/emulated/0/Download/provider.zip")
        compose.setContent {
            MaterialTheme {
                if (previewVisible.value) {
                    PreviewSheet(
                        archive = file,
                        preview = ArchivePreviewUiState(file = file, isLoading = true),
                        viewMode = ViewMode.LIST,
                        onDismiss = { previewVisible.value = false },
                        onExitToFolder = {},
                        onUnlock = {}
                    )
                } else Text("incoming parent")
            }
        }
        compose.onNodeWithText(working).assertIsDisplayed()
        instrument.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        compose.waitUntil(5_000) {
            compose.onAllNodesWithText("incoming parent").fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test fun nestedPreviewBackClearsSelectionAndWalksFoldersBeforeReturning() {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val visible = mutableStateOf(true)
        val file = File(instrument.targetContext.cacheDir, "nested-back.zip")
        val listing = PreviewListing(
            listOf(
                PreviewEntry("outer/inner/readme.txt", 17, false, false),
                PreviewEntry("root.txt", 4, false, false)
            ),
            encrypted = false
        )
        val close = instrument.targetContext.getString(R.string.action_close)
        val selected = instrument.targetContext.getString(R.string.browser_selected_count, 1)
        compose.setContent {
            MaterialTheme {
                if (visible.value) {
                    PreviewSheet(
                        archive = file,
                        preview = ArchivePreviewUiState(file = file, listing = listing),
                        viewMode = ViewMode.LIST,
                        onDismiss = { visible.value = false },
                        onExitToFolder = {},
                        onUnlock = {}
                    )
                } else Text("incoming parent")
            }
        }
        fun awaitText(text: String) {
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
            }
        }
        fun back() {
            instrument.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            compose.waitForIdle()
        }

        fun row(name: String) = compose.onNode(
            hasText(name) and SemanticsMatcher.keyIsDefined(SemanticsActions.OnLongClick)
        )
        awaitText("outer")
        row("outer").performClick()
        awaitText("inner")
        row("inner").performClick()
        awaitText("readme.txt")
        row("readme.txt").performTouchInput { longClick() }
        awaitText(selected)
        compose.onNodeWithText(selected).assertIsDisplayed()
        // Back must target the focused modal, not the underlying Activity
        // or Material's unconditional whole-sheet dismissal.
        back()
        compose.onNodeWithText("readme.txt").assertIsDisplayed()
        compose.onNodeWithContentDescription(close).assertIsDisplayed()
        assertTrue(compose.onAllNodesWithText(selected).fetchSemanticsNodes().isEmpty())
        assertTrue(visible.value)
        back()
        row("inner").assertIsDisplayed()
        row("readme.txt").assertDoesNotExist()
        assertTrue(visible.value)
        back()
        row("root.txt").assertIsDisplayed()
        row("inner").assertDoesNotExist()
        assertTrue(visible.value)
        back()
        awaitText("incoming parent")
    }
}
