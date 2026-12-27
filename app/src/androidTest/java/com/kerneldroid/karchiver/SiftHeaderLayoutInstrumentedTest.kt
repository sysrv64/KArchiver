package com.kerneldroid.karchiver

import android.content.Context
import android.os.SystemClock
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kerneldroid.karchiver.data.search.DeepSearchPhase
import com.kerneldroid.karchiver.presentation.browser.BrowserFilesScrollTag
import com.kerneldroid.karchiver.presentation.browser.BrowserPullInfoTag
import com.kerneldroid.karchiver.presentation.browser.BrowserSiftHeaderTag
import com.kerneldroid.karchiver.presentation.browser.BrowserScreen
import com.kerneldroid.karchiver.presentation.browser.BrowserUiState
import com.kerneldroid.karchiver.presentation.browser.BrowserViewModel
import com.kerneldroid.karchiver.presentation.browser.DeepSearchStatusCard
import com.kerneldroid.karchiver.presentation.browser.rememberSiftHeaderPresentation
import com.kerneldroid.karchiver.presentation.browser.ViewMode
import com.kerneldroid.karchiver.ui.theme.KArchiverTheme
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class SiftHeaderLayoutInstrumentedTest {
    @get:Rule val compose = createComposeRule()

    @Test fun searchHeaderScrollsOffScreenInListAndGridAndPullInfoIsAboveItDuringDrag() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val root = File(requireNotNull(context.getExternalFilesDir(null)), "sift-header-${UUID.randomUUID()}")
        val owner = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
        try {
            assertTrue(root.mkdir())
            repeat(80) { File(root, "match-$it.txt").writeText("fixture needle") }
            val vm = runBlocking {
                withContext(Dispatchers.Main) {
                    ViewModelProvider(owner, ViewModelProvider.NewInstanceFactory())[BrowserViewModel::class.java].also {
                        it.initialize(root.absolutePath, hideHidden = false, appContext = context)
                        withTimeout(10_000) { it.state.first { state -> !state.isLoading && state.items.size == 80 } }
                    }
                }
            }
            compose.setContent {
                KArchiverTheme(dynamicColor = false, microAnimations = false) {
                    BrowserScreen(vm = vm, barLifted = false, onOpenDrawer = {})
                }
            }
            // Enter through the actual browser search field, not a replica of its list.
            compose.onNodeWithContentDescription(context.getString(R.string.action_search)).performClick()
            compose.onNode(hasSetTextAction()).performTextInput("content:needle")
            compose.onNode(hasSetTextAction()).performImeAction()
            compose.waitUntil(10_000) { vm.state.value.searchDeep && !vm.state.value.isLoading && vm.state.value.items.size == 80 }
            // Use the real search results, then hold the paused presentation deterministically.
            // A separate test verifies the actual completed-state expiry.
            compose.runOnIdle {
                vm._state.value = vm.state.value.copy(searchPhase = DeepSearchPhase.PAUSED,
                    searchCompletedAtMillis = null)
            }
            val list = compose.onNodeWithTag(BrowserFilesScrollTag)
            val sift = compose.onNodeWithTag(BrowserSiftHeaderTag)
            for (mode in listOf(ViewMode.LIST, ViewMode.GRID)) {
                compose.runOnIdle { vm.setViewMode(mode) }
                list.performScrollToIndex(0)
                sift.assertIsDisplayed()
                list.performScrollToIndex(45)
                sift.assertIsNotDisplayed()
                list.performScrollToIndex(0)
                sift.assertIsDisplayed()
            }
            // Keep the pointer down: P2R is deliberately present only while pulling.
            list.performTouchInput {
                down(Offset(center.x, height * 0.35f))
                repeat(5) { moveBy(Offset(0f, height * 0.11f), delayMillis = 32L) }
            }
            try {
                compose.waitUntil(5_000) {
                    compose.onAllNodesWithTag(BrowserPullInfoTag).fetchSemanticsNodes().isNotEmpty()
                }
                val p2r = compose.onNodeWithTag(BrowserPullInfoTag).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                val search = sift.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                assertTrue("P2R must be above Sift while pulling", p2r.bottom <= search.top + 1f)
            } finally {
                list.performTouchInput { up() }
            }
        } finally {
            runBlocking { withContext(Dispatchers.Main) { owner.viewModelStore.clear() } }
            root.deleteRecursively()
        }
    }

    @Test fun expiredSuccessDoesNotReappearAndStoppedCardRemainsAvailable() {
        val state = mutableStateOf(BrowserUiState(
            currentDir = File("/fixture"), query = "content:needle", searchDeep = true,
            searchCompletedAtMillis = SystemClock.elapsedRealtime() - 3000L
        ))
        compose.setContent {
            KArchiverTheme(dynamicColor = false, microAnimations = false) {
                val presentation = rememberSiftHeaderPresentation(state.value)
                if (presentation.composed) DeepSearchStatusCard(
                    state = state.value, onPause = {}, onContinue = {}, onStop = {},
                    onRestart = {}, visibilityFraction = presentation.fraction)
            }
        }
        val card = compose.onNodeWithTag(BrowserSiftHeaderTag)
        card.assertDoesNotExist()
        compose.runOnIdle {
            state.value = state.value.copy(searchCompletedAtMillis = SystemClock.elapsedRealtime())
        }
        card.assertIsDisplayed()
        compose.waitUntil(5_000) {
            compose.onAllNodesWithTag(BrowserSiftHeaderTag).fetchSemanticsNodes().isEmpty()
        }
        compose.runOnIdle {
            state.value = state.value.copy(searchStopped = true, searchCompletedAtMillis = null)
        }
        card.assertIsDisplayed()
    }

    @Test fun iconControlsKeepTheirLabelsAndCardHeightAcrossPause() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val phase = mutableStateOf(DeepSearchPhase.RUNNING)
        val pause = context.getString(R.string.browser_deep_search_pause)
        val resume = context.getString(R.string.browser_deep_search_continue)
        val stop = context.getString(R.string.browser_deep_search_stop)
        var stopped = false
        compose.setContent {
            KArchiverTheme(dynamicColor = false) {
                DeepSearchStatusCard(
                    state = BrowserUiState(currentDir = File("/fixture"), searchPhase = phase.value, searchScanned = 319),
                    onPause = { phase.value = DeepSearchPhase.PAUSED },
                    onContinue = { phase.value = DeepSearchPhase.RUNNING },
                    onStop = { stopped = true },
                    onRestart = {}
                )
            }
        }
        val bounds = compose.onNodeWithTag(BrowserSiftHeaderTag).fetchSemanticsNode().boundsInRoot
        compose.onNodeWithText(pause).assertDoesNotExist()
        compose.onNodeWithText(stop).assertDoesNotExist()
        compose.onNodeWithContentDescription(pause).assertIsDisplayed().performClick()
        compose.onNodeWithContentDescription(resume).assertIsDisplayed()
        val paused = compose.onNodeWithTag(BrowserSiftHeaderTag).fetchSemanticsNode().boundsInRoot
        assertEquals(bounds.height, paused.height, 1f)
        compose.onNodeWithContentDescription(resume).performClick()
        compose.onNodeWithContentDescription(stop).performClick()
        compose.runOnIdle { assertTrue(stopped) }
    }
    @Test fun narrowLargeTextCardKeepsControlsReachableAndDoesNotJumpOnPause() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val phase = mutableStateOf(DeepSearchPhase.RUNNING)
        val pause = context.getString(R.string.browser_deep_search_pause)
        val resume = context.getString(R.string.browser_deep_search_continue)
        val stop = context.getString(R.string.browser_deep_search_stop)
        compose.setContent {
            KArchiverTheme(dynamicColor = false) {
                val density = LocalDensity.current.density
                CompositionLocalProvider(LocalDensity provides Density(density, 1.7f)) {
                    Box(Modifier.width(176.dp)) {
                        DeepSearchStatusCard(
                            state = BrowserUiState(currentDir = File("/fixture"), searchPhase = phase.value,
                                searchScanned = 319, searchSkippedEncrypted = 2, searchSkippedLimited = 4741),
                            onPause = { phase.value = DeepSearchPhase.PAUSED },
                            onContinue = { phase.value = DeepSearchPhase.RUNNING },
                            onStop = {}, onRestart = {}
                        )
                    }
                }
            }
        }
        val card = compose.onNodeWithTag(BrowserSiftHeaderTag).assertIsDisplayed()
        val bounds = card.fetchSemanticsNode().boundsInRoot
        val minimumTouch = context.resources.displayMetrics.density * 48f
        fun verifyControl(label: String) {
            val target = compose.onNodeWithContentDescription(label).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue(target.width >= minimumTouch - 1f && target.height >= minimumTouch - 1f)
            assertTrue(target.left >= bounds.left - 1f && target.right <= bounds.right + 1f)
        }
        verifyControl(pause)
        verifyControl(stop)
        compose.onNodeWithContentDescription(pause).performClick()
        verifyControl(resume)
        verifyControl(stop)
        assertEquals(bounds.height, card.fetchSemanticsNode().boundsInRoot.height, 1f)
        // Sizing text is not another accessibility entry.
        compose.onNodeWithText(context.getString(R.string.browser_deep_search_running)).assertDoesNotExist()
    }
}
