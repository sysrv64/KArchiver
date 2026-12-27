package com.kerneldroid.karchiver

import android.view.KeyEvent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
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
}
