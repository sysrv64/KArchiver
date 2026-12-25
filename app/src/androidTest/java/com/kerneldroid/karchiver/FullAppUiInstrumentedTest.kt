package com.kerneldroid.karchiver

import android.content.Context
import android.os.Build
import android.os.Environment
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kerneldroid.karchiver.data.CompressFormat
import com.kerneldroid.karchiver.data.SettingsRepository
import com.kerneldroid.karchiver.data.SortBy
import com.kerneldroid.karchiver.data.ThemeMode
import com.kerneldroid.karchiver.presentation.browser.ApkIconLoader
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class FullAppUiInstrumentedTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private lateinit var context: Context
    private lateinit var settingsRepo: SettingsRepository
    private lateinit var workDir: File

    @Before
    fun setUp() {
        runBlocking {
            context = ApplicationProvider.getApplicationContext()
            settingsRepo = SettingsRepository(context)
            context.getSharedPreferences("karchiver_prefs", Context.MODE_PRIVATE)
                .edit()
                .putBoolean("notif_perm_requested", true)
                .commit()
            val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            workDir = File(downloads, "karchiver-ui-${UUID.randomUUID()}")
            workDir.mkdirs()
        }
    }

    @After
    fun tearDown() {
        runBlocking {
            if (::workDir.isInitialized) {
                workDir.deleteRecursively()
            }
            if (::settingsRepo.isInitialized) {
                settingsRepo.setLastPath(null)
            }
        }
    }

    private fun assumeStorageGranted() {
        val granted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            true
        }
        assumeTrue("MANAGE_EXTERNAL_STORAGE must be granted before UI tests", granted)
    }

    private fun prepareBrowserDir() = runBlocking {
        File(workDir, "Documents").mkdirs()
        File(workDir, "alpha.txt").writeText("karchiver ui test payload")
        File(workDir, "beta.txt").writeText("second file")
        val archive = File(workDir, "sample.zip")
        ZipOutputStream(FileOutputStream(archive)).use { zos ->
            zos.putNextEntry(ZipEntry("inside.txt"))
            zos.write("zip entry content".toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        settingsRepo.resetAll(keepDrawerGuide = true)
        settingsRepo.setOpenLastFolder(true)
        settingsRepo.setLastPath(workDir.absolutePath)
        settingsRepo.setDefaultView("list")
        settingsRepo.setDefaultSort(SortBy.NAME)
        settingsRepo.setDefaultAscending(true)
        settingsRepo.setFoldersFirst(true)
        settingsRepo.setSeeDevicesInUi(true)
        settingsRepo.setMicroAnimations(false)
    }

    @Test
    fun browserSortFilterSearchCreateAndCompressFlow() {
        assumeStorageGranted()
        prepareBrowserDir()
        val sortDesc = context.getString(R.string.browser_sort_and_view)
        val gridLabel = context.getString(R.string.view_grid)
        val listLabel = context.getString(R.string.view_list)
        val foldersLabel = context.getString(R.string.library_history_filter_folders)
        val allLabel = context.getString(R.string.library_history_filter_all)
        val searchDesc = context.getString(R.string.action_search)
        val createDesc = context.getString(R.string.browser_create)
        val newFolderLabel = context.getString(R.string.browser_new_folder)
        val compressLabel = context.getString(R.string.action_compress)
        val compressTitle = context.getString(R.string.browser_compress_title)

        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(15_000) {
                compose.onAllNodesWithText("alpha.txt").fetchSemanticsNodes().isNotEmpty()
            }
            // "Documents" also matches the quick-filter chip, so assert on all matches.
            assertTrue(compose.onAllNodesWithText("Documents").fetchSemanticsNodes().isNotEmpty())
            compose.onNodeWithText("alpha.txt").assertIsDisplayed()

            compose.onNodeWithContentDescription(sortDesc).performClick()
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText(gridLabel).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText(gridLabel).performClick()
            compose.onNodeWithText(foldersLabel).performClick()
            compose.onNodeWithText(allLabel).performClick()
            compose.onNodeWithText(listLabel).performClick()
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(
                android.view.KeyEvent.KEYCODE_BACK
            )
            compose.waitForIdle()

            compose.onNodeWithContentDescription(searchDesc).performClick()
            val searchBackDesc = context.getString(R.string.library_desc_back)
            compose.waitUntil(5_000) {
                compose.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNode(hasSetTextAction()).performTextInput("alpha")
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText("alpha.txt").fetchSemanticsNodes().isNotEmpty() &&
                    compose.onAllNodesWithText("beta.txt").fetchSemanticsNodes().isEmpty()
            }
            compose.onNodeWithContentDescription(searchBackDesc).performClick()
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText("beta.txt").fetchSemanticsNodes().isNotEmpty()
            }

            compose.onNodeWithContentDescription(createDesc).performClick()
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText(newFolderLabel).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText(newFolderLabel).performClick()
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText(createDesc).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onAllNodesWithText(createDesc).onFirst().performClick()
            compose.waitUntil(10_000) {
                File(workDir, newFolderLabel).isDirectory
            }
            assertTrue(File(workDir, newFolderLabel).isDirectory)

            compose.onNodeWithText("alpha.txt").performTouchInput { longClick() }
            compose.waitUntil(5_000) {
                compose.onAllNodesWithContentDescription(compressLabel).fetchSemanticsNodes().isNotEmpty()
            }
            compose.waitForIdle()
            compose.onNodeWithContentDescription(compressLabel).performSemanticsAction(SemanticsActions.OnClick)
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText(compressTitle).fetchSemanticsNodes().isNotEmpty()
            }
            val expectedZip = File(
                workDir,
                com.kerneldroid.karchiver.data.suggestedArchiveName(
                    listOf("alpha.txt"),
                    CompressFormat.ZIP
                )
            )
            compose.onNodeWithText("7Z").performClick()
            compose.onNodeWithText("ZIP").performClick()
            compose.onNodeWithText(compressLabel).performClick()
            compose.waitUntil(20_000) {
                expectedZip.isFile && expectedZip.length() > 0L
            }
            assertTrue(expectedZip.isFile)
        }
    }

    @Test
    fun drawerAndSettingsNavigationFlow() {
        assumeStorageGranted()
        runBlocking {
            settingsRepo.resetAll(keepDrawerGuide = true)
            settingsRepo.setOpenLastFolder(false)
            settingsRepo.setLastPath(null)
            settingsRepo.setSeeDevicesInUi(true)
            settingsRepo.setMicroAnimations(false)
        }
        val menuDesc = context.getString(R.string.browser_menu)
        val homeLabel = context.getString(R.string.library_drawer_home)
        val recentsLabel = context.getString(R.string.library_drawer_recents)
        val historyLabel = context.getString(R.string.library_drawer_history)
        val settingsLabel = context.getString(R.string.library_drawer_settings)
        val appearanceLabel = context.getString(R.string.settings_category_appearance)
        val aboutLabel = context.getString(R.string.settings_category_about)
        val settingsBack = context.getString(R.string.settings_back)

        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(15_000) {
                compose.onAllNodesWithContentDescription(menuDesc).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithContentDescription(menuDesc).performClick()
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText(settingsLabel).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText(homeLabel).assertIsDisplayed()
            compose.onNodeWithText(recentsLabel).assertIsDisplayed()
            compose.onNodeWithText(historyLabel).assertIsDisplayed()

            compose.onNodeWithText(homeLabel).performClick()
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText(context.getString(R.string.library_home_storage))
                    .fetchSemanticsNodes().isNotEmpty()
            }

            compose.onNode(hasContentDescription(context.getString(R.string.library_desc_menu))).performClick()
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText(settingsLabel).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText(settingsLabel).performClick()
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText(appearanceLabel).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText(appearanceLabel).performClick()
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText(context.getString(R.string.settings_theme))
                    .fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithContentDescription(settingsBack).performClick()
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText(aboutLabel).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText(aboutLabel).performScrollTo().performClick()
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText(context.getString(R.string.settings_about_android))
                    .fetchSemanticsNodes().isNotEmpty()
            }
        }
    }

    @Test
    fun archiveTapShowsExtractDialogAndPreviewExplorer() {
        assumeStorageGranted()
        prepareBrowserDir()
        val previewLabel = context.getString(R.string.browser_preview)
        val extractLabel = context.getString(R.string.action_extract)

        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntil(15_000) {
                compose.onAllNodesWithText("sample.zip").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("sample.zip").performClick()
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText(previewLabel).fetchSemanticsNodes().isNotEmpty() &&
                    compose.onAllNodesWithText(extractLabel).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText(previewLabel).performClick()
            compose.waitUntil(10_000) {
                compose.onAllNodesWithText("inside.txt").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("inside.txt").assertIsDisplayed()
        }
    }

    @Test
    fun settingsRepositoryAndApkIconLoaderRoundTrip() {
        runBlocking {
            settingsRepo.resetAll(keepDrawerGuide = true)
            settingsRepo.setThemeMode(ThemeMode.DARK)
            settingsRepo.setDefaultSort(SortBy.SIZE)
            settingsRepo.setDefaultView("grid")
            settingsRepo.setDefaultCompressFormat(CompressFormat.SEVEN_Z)
            settingsRepo.setCompressionLevel(CompressFormat.SEVEN_Z, 7)
            settingsRepo.addSearchHistory("content:hello")
            val loaded = settingsRepo.settings.first()
            assertEquals(ThemeMode.DARK, loaded.themeMode)
            assertEquals(SortBy.SIZE, loaded.defaultSort)
            assertEquals("grid", loaded.defaultView)
            assertEquals(CompressFormat.SEVEN_Z.name, loaded.defaultCompressFormat)
            assertEquals(7, loaded.sevenZCompressionLevel)
            assertEquals(listOf("content:hello"), loaded.searchHistory)

            val selfApk = File(context.applicationInfo.sourceDir)
            val iconBitmap = ApkIconLoader.load(context, selfApk)
            assertNotNull("Expected non-null APK icon bitmap", iconBitmap)
            assertTrue(iconBitmap!!.width > 0 && iconBitmap.height > 0)
        }
    }
}
