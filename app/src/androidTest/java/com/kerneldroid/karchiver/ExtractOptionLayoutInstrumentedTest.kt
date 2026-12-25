package com.kerneldroid.karchiver

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.kerneldroid.karchiver.data.lowspace.LowSpacePlan
import com.kerneldroid.karchiver.presentation.browser.UnifiedSpaceAndLowSpaceCard
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import java.io.File

class ExtractOptionLayoutInstrumentedTest {
    @get:Rule val compose = createComposeRule()

    @Test fun resolvingSpaceAndRouteKeepsTheOrdinaryCardAtItsInitialHeight() {
        val ready = mutableStateOf(false)
        val plan = LowSpacePlan(
            archive = File("/fixture/archive.zip"),
            destDir = File("/fixture/output"),
            eligible = true,
            normalRequiredBytes = 16L * 1024 * 1024,
            lowSpaceRequiredBytes = 8L * 1024 * 1024,
            availableBytes = 256L * 1024 * 1024
        )
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val moltLabel = context.getString(R.string.low_space_zip_mode_low_space)
        compose.setContent {
            MaterialTheme {
                Column(Modifier.width(280.dp).testTag("extract-space-card")) {
                    UnifiedSpaceAndLowSpaceCard(
                        canCheckSpace = true,
                        showLowSpaceToggle = true,
                        lowSpaceToggleEnabled = ready.value,
                        plan = if (ready.value) plan else null,
                        lowSpaceEnabled = false,
                        onToggleLowSpace = {},
                        onOpenSpaceCheck = {},
                        hasPendingJob = false,
                        pendingJobDone = 0,
                        pendingJobTotal = 0,
                        onResumePending = {}
                    )
                }
            }
        }
        compose.onNodeWithText(moltLabel).assertIsDisplayed()
        val initial = compose.onNodeWithTag("extract-space-card").fetchSemanticsNode().boundsInRoot.height
        compose.runOnIdle { ready.value = true }
        compose.waitForIdle()
        compose.onNodeWithText(moltLabel).assertIsDisplayed()
        val settled = compose.onNodeWithTag("extract-space-card").fetchSemanticsNode().boundsInRoot.height
        assertEquals(initial, settled, 1f)
    }
}
