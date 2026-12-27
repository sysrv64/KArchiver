package com.kerneldroid.karchiver

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.core.app.ApplicationProvider
import com.kerneldroid.karchiver.data.AppSettings
import com.kerneldroid.karchiver.data.FileItem
import com.kerneldroid.karchiver.data.SettingsRepository
import com.kerneldroid.karchiver.presentation.browser.FileRow
import com.kerneldroid.karchiver.presentation.browser.LocalCompactBrowserRows
import com.kerneldroid.karchiver.presentation.browser.ParentFolderRow
import com.kerneldroid.karchiver.ui.theme.KArchiverTheme
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class CompactBrowserDensityInstrumentedTest {
    @get:Rule val compose = createComposeRule()

    @Test fun compactListUsesLessHeightWithoutShrinkingBelowTouchTargetOrLosingClick() {
        val compact = mutableStateOf(false)
        var clicked = false
        val context = ApplicationProvider.getApplicationContext<Context>()
        val minimumTouchHeight = 48f * context.resources.displayMetrics.density
        compose.setContent {
            KArchiverTheme(dynamicColor = false, microAnimations = false) {
                CompositionLocalProvider(LocalCompactBrowserRows provides compact.value) {
                    Column {
                        Box(Modifier.testTag("parent-density-row")) {
                            ParentFolderRow(index = 0, count = 2, onClick = {})
                        }
                        Box(Modifier.testTag("file-density-row")) {
                            FileRow(item = FileItem(file = File("/fixture/example.txt"), name = "example.txt", isDirectory = false, size = 130L, lastModified = 0L),
                                index = 1, count = 2, selected = false, onClick = { clicked = true },
                                onLongClick = {}, enableThumbnails = false)
                        }
                    }
                }
            }
        }
        val parent = compose.onNodeWithTag("parent-density-row")
        val file = compose.onNodeWithTag("file-density-row")
        val normalParent = parent.fetchSemanticsNode().boundsInRoot.height
        val normalFile = file.fetchSemanticsNode().boundsInRoot.height
        compose.runOnIdle { compact.value = true }
        val compactParent = parent.fetchSemanticsNode().boundsInRoot.height
        val compactFile = file.fetchSemanticsNode().boundsInRoot.height
        assertTrue(compactParent < normalParent)
        assertTrue(compactFile < normalFile)
        assertTrue(compactParent >= minimumTouchHeight - 1f)
        assertTrue(compactFile >= minimumTouchHeight - 1f)
        compose.onNodeWithText("example.txt").assertIsDisplayed().performClick()
        compose.runOnIdle { assertTrue(clicked) }
    }

    @Test fun compactRowsGrowNaturallyForLargeSystemText() {
        val scale = mutableStateOf(1f)
        compose.setContent {
            KArchiverTheme(dynamicColor = false, microAnimations = false) {
                val density = LocalDensity.current.density
                CompositionLocalProvider(
                    LocalCompactBrowserRows provides true,
                    LocalDensity provides Density(density, scale.value)
                ) {
                    Box(Modifier.width(240.dp).testTag("scaled-compact-row")) {
                        ParentFolderRow(index = 0, count = 1, onClick = {})
                    }
                }
            }
        }
        val row = compose.onNodeWithTag("scaled-compact-row")
        val initial = row.fetchSemanticsNode().boundsInRoot.height
        compose.runOnIdle { scale.value = 1.8f }
        val larger = row.fetchSemanticsNode().boundsInRoot.height
        assertTrue(larger > initial)
        val label = ApplicationProvider.getApplicationContext<Context>()
            .getString(R.string.browser_parent_folder)
        compose.onNodeWithText(label).assertIsDisplayed()
    }

    @Test fun compactPreferenceDefaultsOffAndRoundTrips() = runBlocking {
        assertFalse(AppSettings().compactBrowserRows)
        val repo = SettingsRepository(ApplicationProvider.getApplicationContext<Context>())
        val before = repo.settings.first().compactBrowserRows
        try {
            repo.setCompactBrowserRows(true)
            assertTrue(repo.settings.first().compactBrowserRows)
            repo.setCompactBrowserRows(false)
            assertFalse(repo.settings.first().compactBrowserRows)
        } finally { repo.setCompactBrowserRows(before) }
    }
}
