package com.kerneldroid.karchiver

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.kerneldroid.karchiver.data.lowspace.LowSpacePlan
import com.kerneldroid.karchiver.presentation.browser.BrowserOrdinarySpaceResult
import com.kerneldroid.karchiver.presentation.browser.EngineSpaceCheckContent
import com.kerneldroid.karchiver.presentation.browser.SpaceCheckRefreshButton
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
                        lowSpaceToggleEnabled = true,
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
        compose.mainClock.advanceTimeBy(550L)
        val pending = compose.onNodeWithTag("extract-space-card").fetchSemanticsNode().boundsInRoot.height
        assertEquals(initial, pending, 1f)
        compose.runOnIdle { ready.value = true }
        compose.waitForIdle()
        compose.onNodeWithText(moltLabel).assertIsDisplayed()
        val settled = compose.onNodeWithTag("extract-space-card").fetchSemanticsNode().boundsInRoot.height
        assertEquals(initial, settled, 1f)
    }
    @Test fun retryStartsInItsFinalPositionAndSurvivesStaleAndBusyStates() {
        val ordinary = mutableStateOf<BrowserOrdinarySpaceResult?>(null)
        val active = mutableStateOf(false)
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val refresh = ctx.getString(R.string.bridge_refresh)
        val choose = ctx.getString(R.string.bridge_choose_folder)
        compose.setContent {
            MaterialTheme {
                Column(Modifier.width(280.dp).testTag("space-check")) {
                    EngineSpaceCheckContent(
                        destination = File("/fixture/output"),
                        ordinary = ordinary.value, plan = null,
                        moltSupported = false, moltExpired = false, moltBudgetUnavailable = false,
                        activeWork = active.value, onRefresh = {}
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        TextButton(onClick = {}) { Text(choose) }
                        SpaceCheckRefreshButton(
                            enabled = !active.value && ordinary.value != null,
                            onClick = {}
                        )
                    }
                }
            }
        }
        val button = compose.onNodeWithContentDescription(refresh).assertIsDisplayed().assertIsNotEnabled()
        val bounds = button.fetchSemanticsNode().boundsInRoot
        val height = compose.onNodeWithTag("space-check").fetchSemanticsNode().boundsInRoot.height
        compose.runOnIdle { ordinary.value = BrowserOrdinarySpaceResult.Stale }
        button.assertIsEnabled()
        assertEquals(bounds.top, button.fetchSemanticsNode().boundsInRoot.top, 1f)
        compose.runOnIdle { active.value = true }
        button.assertIsDisplayed().assertIsNotEnabled()
        assertEquals(bounds.top, button.fetchSemanticsNode().boundsInRoot.top, 1f)
        assertEquals(height, compose.onNodeWithTag("space-check").fetchSemanticsNode().boundsInRoot.height, 1f)
    }

}
