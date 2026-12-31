package com.kerneldroid.karchiver

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.kerneldroid.karchiver.data.elevation.OrdinarySpaceQuote
import com.kerneldroid.karchiver.data.elevation.OrdinarySpaceRow
import com.kerneldroid.karchiver.data.lowspace.LowSpacePlan
import com.kerneldroid.karchiver.presentation.browser.BrowserOrdinarySpaceResult
import com.kerneldroid.karchiver.presentation.browser.EngineSpaceCheckContent
import com.kerneldroid.karchiver.presentation.browser.SpaceCheckActions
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
    @Test fun retryRemainsInSingleActionRowAcrossLoadingStaleAndBusyStates() {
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
                    SpaceCheckActions(
                        onBack = {},
                        onChooseFolder = {},
                        refreshEnabled = !active.value && ordinary.value != null,
                        onRefresh = {}
                    )
                }
            }
        }
        val button = compose.onNodeWithContentDescription(refresh).assertIsDisplayed().assertIsNotEnabled()
        fun assertSameRow() {
            val retry = button.fetchSemanticsNode().boundsInRoot
            val folder = compose.onNodeWithText(choose).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val back = compose.onNodeWithText(ctx.getString(R.string.bridge_back)).assertIsDisplayed()
                .fetchSemanticsNode().boundsInRoot
            assertEquals(retry.center.y, folder.center.y, 2f)
            assertEquals(retry.center.y, back.center.y, 2f)
        }
        assertSameRow()
        compose.runOnIdle { ordinary.value = BrowserOrdinarySpaceResult.Stale }
        button.assertIsDisplayed().assertIsEnabled()
        assertSameRow()
        compose.runOnIdle { active.value = true }
        button.assertIsDisplayed().assertIsNotEnabled()
        assertSameRow()
    }

    @Test fun sharedCapacityWithUnknownArchiveMetadataShowsOneBudgetAndAnExplicitLimitation() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val destination = File("/fixture/output")
        val quote = OrdinarySpaceQuote(
            OrdinarySpaceRow(destination, "app", 1024L, null, "output"),
            OrdinarySpaceRow(File("/fixture/cache"), "app", 1024L, null, "cache"),
            sharedUpperBound = true
        )
        compose.setContent {
            MaterialTheme {
                Column(Modifier.width(280.dp)) {
                    EngineSpaceCheckContent(
                        destination = destination,
                        ordinary = BrowserOrdinarySpaceResult.Estimate(
                            quote = quote, sourceMode = "nightzuku", refresh = { quote }
                        ),
                        plan = null, moltSupported = false, moltExpired = false,
                        moltBudgetUnavailable = false, activeWork = false, onRefresh = {}
                    )
                }
            }
        }
        compose.onNodeWithText(ctx.getString(R.string.space_check_combined_volume)).assertIsDisplayed()
        compose.onAllNodesWithText(ctx.getString(R.string.space_check_free)).assertCountEquals(1)
        compose.onAllNodesWithText(ctx.getString(R.string.space_check_need)).assertCountEquals(1)
        compose.onNodeWithText(ctx.getString(R.string.space_check_metadata_unavailable)).assertIsDisplayed()
    }

}
