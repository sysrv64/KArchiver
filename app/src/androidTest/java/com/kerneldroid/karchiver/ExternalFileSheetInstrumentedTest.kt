package com.kerneldroid.karchiver

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.view.KeyEvent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.kerneldroid.karchiver.data.SettingsRepository
import com.kerneldroid.karchiver.externaldocs.ExternalDocumentLaunchActivity
import com.kerneldroid.karchiver.externaldocs.ExternalDocumentTestProvider
import com.kerneldroid.karchiver.text.api.KArchiverTextRuntime
import com.kerneldroid.karchiver.text.api.TextAccessMode
import com.kerneldroid.karchiver.text.api.TextDocumentSource
import com.kerneldroid.karchiver.text.api.TextSessionStore
import com.kerneldroid.karchiver.text.ui.KArchiverTextActivity
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class ExternalFileSheetInstrumentedTest {

    @get:Rule
    val compose = createEmptyComposeRule()

    private lateinit var context: Context
    private lateinit var settingsRepo: SettingsRepository
    private lateinit var workDir: File
    private var useTextDefaultBefore = false

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        settingsRepo = SettingsRepository(context)
        context.getSharedPreferences("karchiver_prefs", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("notif_perm_requested", true)
            .commit()
        // The separately installed release gate never uses public Documents.
        val documents = if (context.packageName == "com.kerneldroid.karchiver.releasegate") {
            requireNotNull(context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS))
        } else Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
        workDir = File(documents, "karchiver-sheet-${UUID.randomUUID()}")
        workDir.mkdirs()
        runBlocking {
            useTextDefaultBefore = settingsRepo.settings.first().useKarchiverTextDefault
            settingsRepo.setDrawerGuideCompleted(true)
        }
    }

    @After
    fun tearDown() {
        finishActivities()
        if (::workDir.isInitialized) workDir.deleteRecursively()
        runBlocking {
            settingsRepo.setUseKarchiverTextDefault(useTextDefaultBefore)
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

    private fun incomingViewIntent(file: File, mime: String): Intent =
        Intent(Intent.ACTION_VIEW).apply {
            component = ComponentName(context.packageName, "com.kerneldroid.karchiver.MainActivity")
            setDataAndType(Uri.fromFile(file), mime)
        }

    private fun activitiesIn(vararg stages: Stage): List<android.app.Activity> {
        var found: List<android.app.Activity> = emptyList()
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val monitor = ActivityLifecycleMonitorRegistry.getInstance()
            found = stages.flatMap { stage -> monitor.getActivitiesInStage(stage) }
        }
        return found
    }

    private fun textActivities(): List<KArchiverTextActivity> =
        activitiesIn(Stage.RESUMED, Stage.PAUSED, Stage.STARTED, Stage.CREATED, Stage.STOPPED)
            .filterIsInstance<KArchiverTextActivity>()

    private fun mainActivityResumed(): Boolean =
        activitiesIn(Stage.RESUMED).any { it is MainActivity }

    private fun finishActivities() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val monitor = ActivityLifecycleMonitorRegistry.getInstance()
            listOf(Stage.RESUMED, Stage.PAUSED, Stage.STARTED, Stage.CREATED, Stage.STOPPED)
                .flatMap { stage -> monitor.getActivitiesInStage(stage) }
                .forEach { it.finish() }
        }
        instrumentation.waitForIdleSync()
    }

    private fun launchWithSheet(file: File, mime: String) {
        val openWith = context.getString(R.string.action_open_with)
        context.startActivity(
            incomingViewIntent(file, mime).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        )
        compose.waitUntil(15_000) {
            compose.onAllNodesWithText(openWith).fetchSemanticsNodes().isNotEmpty() &&
                compose.onAllNodesWithText(file.name).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun awaitText(text: String) {
        compose.waitUntil(15_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun pressBack() =
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)

    private fun archiveFixture(): File = File(workDir, "sheet_archive.zip").also { archive ->
        ZipOutputStream(FileOutputStream(archive)).use { zos ->
            zos.putNextEntry(ZipEntry("inside.txt"))
            zos.write("zip entry".toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
    }

    @Test
    fun externalTextSheetShowsOpenAboveOpenWith() {
        assumeStorageGranted()
        val file = File(workDir, "sheet_open.txt").apply { writeText("sheet payload") }
        val open = context.getString(R.string.action_open)
        val openWith = context.getString(R.string.action_open_with)
        launchWithSheet(file, "text/plain")
        val openNodes = compose.onAllNodesWithText(open).fetchSemanticsNodes()
        val openWithNodes = compose.onAllNodesWithText(openWith).fetchSemanticsNodes()
        assertEquals(1, openNodes.size)
        assertEquals(1, openWithNodes.size)
        assertTrue(openNodes.single().boundsInRoot.top < openWithNodes.single().boundsInRoot.top)
        listOf(
            R.string.action_share,
            R.string.action_properties,
            R.string.browser_copy_path
        ).forEach { id ->
            assertEquals(1, compose.onAllNodesWithText(context.getString(id)).fetchSemanticsNodes().size)
        }
        assertTrue(compose.onAllNodesWithText(context.getString(R.string.browser_preview)).fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun externalArchiveSheetKeepsArchiveActionsWithoutOpen() {
        assumeStorageGranted()
        launchWithSheet(archiveFixture(), "application/zip")
        listOf(
            R.string.browser_preview,
            R.string.action_extract,
            R.string.browser_verify,
            R.string.action_open_with
        ).forEach { id ->
            assertEquals(1, compose.onAllNodesWithText(context.getString(id)).fetchSemanticsNodes().size)
        }
        assertTrue(compose.onAllNodesWithText(context.getString(R.string.action_open)).fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun providerArchiveReturnsToIncomingActionsAndCanBePreviewedAgain() {
        assumeStorageGranted()
        val testPackage = InstrumentationRegistry.getInstrumentation().context.packageName
        val uri = Uri.Builder().scheme("content").authority("$testPackage.externaldocs")
            .appendPath(ExternalDocumentTestProvider.ARCHIVE_PIPE).build()
        context.startActivity(
            Intent().setClassName(testPackage, ExternalDocumentLaunchActivity::class.java.name)
                .putExtra(ExternalDocumentLaunchActivity.EXTRA_URI, uri.toString())
                .putExtra(ExternalDocumentLaunchActivity.EXTRA_ACTION, Intent.ACTION_VIEW)
                .putExtra(ExternalDocumentLaunchActivity.EXTRA_MIME, "application/zip")
                .putExtra(ExternalDocumentLaunchActivity.EXTRA_GRANT, ExternalDocumentLaunchActivity.GRANT_READ)
                .putExtra(ExternalDocumentLaunchActivity.EXTRA_TARGET_PACKAGE, context.packageName)
                .putExtra(ExternalDocumentLaunchActivity.EXTRA_TARGET_CLASS, ExternalDocumentLaunchActivity.ARCHIVE_BROWSER)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        val openWith = context.getString(R.string.action_open_with)
        val preview = context.getString(R.string.browser_preview)
        awaitText("provider-archive.zip")
        repeat(2) {
            awaitText(openWith)
            compose.onNodeWithText(preview).performClick()
            awaitText("from-provider.txt")
            pressBack()
            awaitText(openWith)
            assertTrue(mainActivityResumed())
        }
    }

    @Test
    fun checkSpaceSurvivesBackgroundAndRetainsSelectedDestination() {
        assumeStorageGranted()
        assumeTrue(BuildConfig.BRIDGE_SPACE_CHECK && Build.VERSION.SDK_INT >= 27)
        val archive = archiveFixture()
        ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java)).use { scenario ->
            // MainActivity clears the archive intent after consuming it.
            scenario.onActivity { activity ->
                val incoming = incomingViewIntent(archive, "application/zip").addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
                activity.startActivity(incoming)
            }
            awaitText(context.getString(R.string.action_open_with))
            compose.onNodeWithText(context.getString(R.string.action_extract)).performClick()
            val check = context.getString(R.string.bridge_check_space)
            val retry = context.getString(R.string.bridge_refresh)
            awaitText(check)
            val here = compose.onNodeWithText(context.getString(R.string.browser_extract_here))
            here.performClick()
            compose.onNodeWithText(check).performClick()
            compose.waitUntil(10_000) {
                compose.onAllNodesWithContentDescription(retry).fetchSemanticsNodes().isNotEmpty()
            }
            scenario.moveToState(Lifecycle.State.CREATED)
            scenario.moveToState(Lifecycle.State.RESUMED)
            compose.waitUntil(10_000) {
                compose.onAllNodesWithContentDescription(retry).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithContentDescription(retry).assertIsDisplayed()
            pressBack()
            awaitText(context.getString(R.string.browser_destination))
            here.assertIsSelected()
        }
    }

    @Test
    fun completedVerifyReturnsToIncomingActionsOnBack() {
        assumeStorageGranted()
        launchWithSheet(archiveFixture(), "application/zip")
        compose.onNodeWithText(context.getString(R.string.browser_verify)).performClick()
        awaitText(context.resources.getQuantityString(R.plurals.browser_archive_ok, 1, 1))
        assertTrue(compose.onAllNodesWithText(context.getString(R.string.action_open_with)).fetchSemanticsNodes().isEmpty())
        pressBack()
        awaitText(context.getString(R.string.action_open_with))
        compose.onNodeWithText(context.getString(R.string.browser_verify)).assertExists()
        pressBack()
        compose.waitUntil(5_000) {
            compose.onAllNodesWithText(context.getString(R.string.action_open_with)).fetchSemanticsNodes().isEmpty()
        }
    }

    @Test
    fun verifyAndPreviewReturnToExtractOptionsBeforeIncomingActions() {
        assumeStorageGranted()
        launchWithSheet(archiveFixture(), "application/zip")
        compose.onNodeWithText(context.getString(R.string.action_extract)).performClick()
        val destination = context.getString(R.string.browser_destination)
        awaitText(destination)
        compose.onNodeWithText(context.getString(R.string.browser_verify)).performClick()
        awaitText(context.resources.getQuantityString(R.plurals.browser_archive_ok, 1, 1))
        pressBack()
        awaitText(destination)
        compose.onNodeWithText(context.getString(R.string.browser_preview)).performClick()
        awaitText("inside.txt")
        pressBack()
        awaitText(destination)
        pressBack()
        awaitText(context.getString(R.string.action_open_with))
    }

    @Test
    fun nestedPreviewBackReturnsToExtractOptionsThenIncomingActions() {
        assumeStorageGranted()
        val archive = File(workDir, "nested-sheet.zip")
        ZipOutputStream(FileOutputStream(archive)).use { zos ->
            listOf("outer/inner/nested.txt", "root.txt").forEach { name ->
                zos.putNextEntry(ZipEntry(name))
                zos.write(name.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }
        launchWithSheet(archive, "application/zip")
        val destination = context.getString(R.string.browser_destination)
        val preview = context.getString(R.string.browser_preview)
        val openWith = context.getString(R.string.action_open_with)
        compose.onNodeWithText(context.getString(R.string.action_extract)).performClick()
        awaitText(destination)
        compose.onNodeWithText(preview).performClick()
        fun row(name: String) = compose.onNode(
            hasText(name) and SemanticsMatcher.keyIsDefined(SemanticsActions.OnLongClick)
        )
        awaitText("root.txt")
        row("outer").performClick()
        awaitText("inner")
        row("inner").performClick()
        awaitText("nested.txt")
        pressBack()
        row("inner").assertIsDisplayed()
        row("nested.txt").assertDoesNotExist()
        pressBack()
        row("root.txt").assertIsDisplayed()
        row("inner").assertDoesNotExist()
        pressBack()
        awaitText(destination)
        pressBack()
        awaitText(openWith)
        assertTrue(mainActivityResumed())
        // The restored incoming parent still owns the same archive.
        compose.onNodeWithText(preview).performClick()
        awaitText("root.txt")
        pressBack()
        awaitText(openWith)
        assertTrue(mainActivityResumed())
    }

    @Test
    fun openWithTextDefaultEnabledEditsOriginalFile() {
        assumeStorageGranted()
        runBlocking { settingsRepo.setUseKarchiverTextDefault(true) }
        val file = File(workDir, "sheet_edit.txt").apply { writeText("original external text") }
        val source = TextDocumentSource.LocalFile(file.absolutePath, TextAccessMode.LOCAL_WRITABLE)
        val saveDesc = context.getString(com.kerneldroid.karchiver.text.R.string.kt_save)
        try {
            launchWithSheet(file, "text/plain")
            compose.onNodeWithText(context.getString(R.string.action_open)).performClick()
            compose.waitUntil(15_000) {
                compose.onAllNodesWithText("original external text", substring = true)
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            assertEquals(1, textActivities().size)
            assertTrue(!mainActivityResumed())
            compose.onNode(hasSetTextAction()).performTextReplacement("edited through Open action")
            compose.waitUntil(5_000) {
                compose.onAllNodesWithContentDescription(saveDesc).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithContentDescription(saveDesc).performClick()
            compose.waitUntil(10_000) {
                file.readText(Charsets.UTF_8) == "edited through Open action"
            }
            assertEquals("edited through Open action", file.readText(Charsets.UTF_8))
            assertTrue(workDir.listFiles().orEmpty().none { it.name.endsWith(".kt-tmp") })
        } finally {
            TextSessionStore.remove(source.sessionKey)
        }
    }

    @Test
    fun openWithTextDefaultDisabledUsesChooserNotEditor() {
        assumeStorageGranted()
        runBlocking { settingsRepo.setUseKarchiverTextDefault(false) }
        val file = File(workDir, "sheet_chooser.txt").apply { writeText("chooser payload") }
        launchWithSheet(file, "text/plain")
        compose.onNodeWithText(context.getString(R.string.action_open)).performClick()
        compose.waitUntil(10_000) {
            !mainActivityResumed()
        }
        assertTrue(textActivities().isEmpty())
        context.startActivity(
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        )
        compose.waitUntil(15_000) {
            mainActivityResumed()
        }
        assertTrue(textActivities().isEmpty())
        assertEquals("chooser payload", file.readText(Charsets.UTF_8))
    }

    @Test
    fun stagedIncomingCopyOpenedLikeOpenActionStaysReadOnly() {
        val stageDir = File(File(context.cacheDir, "incoming"), UUID.randomUUID().toString()).apply { mkdirs() }
        val staged = File(stageDir, "staged_copy.txt").apply { writeText("staged incoming text") }
        val source = TextDocumentSource.LocalFile(staged.absolutePath, TextAccessMode.LOCAL_WRITABLE)
        try {
            val intent = KArchiverTextRuntime.createLaunchIntent(context, source)
            ActivityScenario.launch<KArchiverTextActivity>(intent).use { scenario ->
                compose.waitUntil(10_000) {
                    compose.onAllNodesWithText("staged incoming text", substring = true)
                        .fetchSemanticsNodes()
                        .isNotEmpty()
                }
                compose.waitUntil(5_000) {
                    compose.onAllNodesWithText(context.getString(com.kerneldroid.karchiver.text.R.string.kt_read_only_saf))
                        .fetchSemanticsNodes()
                        .isNotEmpty()
                }
                assertEquals(Lifecycle.State.RESUMED, scenario.state)
            }
            assertEquals("staged incoming text", staged.readText(Charsets.UTF_8))
        } finally {
            TextSessionStore.remove(source.sessionKey)
            stageDir.deleteRecursively()
        }
    }
}
