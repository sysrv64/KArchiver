package com.kerneldroid.karchiver

import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.os.Environment
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.kerneldroid.karchiver.data.RustBridge
import com.kerneldroid.karchiver.text.api.KArchiverTextRuntime
import com.kerneldroid.karchiver.text.api.LoadedTextDocument
import com.kerneldroid.karchiver.text.api.TextAccessMode
import com.kerneldroid.karchiver.text.api.TextDocumentBackend
import com.kerneldroid.karchiver.text.api.TextDocumentSource
import com.kerneldroid.karchiver.text.api.TextSessionStore
import com.kerneldroid.karchiver.text.ui.KArchiverTextActivity
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class KArchiverTextLifecycleInstrumentedTest {

    @get:Rule
    val compose = createEmptyComposeRule()

    private class GatedBackend(private val real: TextDocumentBackend) : TextDocumentBackend by real {
        @Volatile var loadGate: CompletableDeferred<Unit>? = null
        val loadReached = CompletableDeferred<Unit>()
        @Volatile var saveGate: CompletableDeferred<Unit>? = null
        val saveReached = CompletableDeferred<Unit>()
        val saves = AtomicInteger()
        val saveFinished = CompletableDeferred<Unit>()

        override suspend fun loadDocument(source: TextDocumentSource, passwordChars: CharArray?): Result<LoadedTextDocument> {
            val result = real.loadDocument(source, passwordChars)
            android.util.Log.i("KArchiverTextLifecycle", "load ${source.displayName} gated=${loadGate != null}")
            loadGate?.let { gate ->
                loadGate = null
                loadReached.complete(Unit)
                gate.await()
            }
            return result
        }

        @Volatile var lastNotice: String? = null

        override fun consumeLastSaveNotice(): String? = real.consumeLastSaveNotice().also { lastNotice = it }

        override suspend fun getSourceModifiedMillis(source: TextDocumentSource): Long =
            real.getSourceModifiedMillis(source).also {
                android.util.Log.i("KArchiverTextLifecycle", "mtime ${source.displayName} = $it")
            }

        override suspend fun saveDocument(
            source: TextDocumentSource,
            bytes: ByteArray,
            passwordChars: CharArray?
        ): Result<TextAccessMode> {
            saves.incrementAndGet()
            try {
                val result = real.saveDocument(source, bytes, passwordChars)
                android.util.Log.i("KArchiverTextLifecycle", "save ${source.displayName} ok=${result.isSuccess} gated=${saveGate != null}")
                saveGate?.let { gate ->
                    saveGate = null
                    saveReached.complete(Unit)
                    gate.await()
                }
                return result
            } finally {
                saveFinished.complete(Unit)
            }
        }
    }

    private lateinit var context: Context
    private lateinit var workDir: File
    private var originalBackend: TextDocumentBackend? = null
    private lateinit var gated: GatedBackend
    private val sessionKeys = mutableListOf<String>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("karchiver_prefs", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("notif_perm_requested", true)
            .commit()
        val base = requireNotNull(context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS))
        workDir = File(base, "kt-lifecycle-${UUID.randomUUID()}").apply { mkdirs() }
        originalBackend = KArchiverTextRuntime.backend
        gated = GatedBackend(requireNotNull(originalBackend))
        KArchiverTextRuntime.backend = gated
    }

    @After
    fun tearDown() {
        gated.loadGate?.complete(Unit)
        gated.saveGate?.complete(Unit)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val activities = textActivities()
        instrumentation.runOnMainSync {
            activities.forEach {
                it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                it.finish()
            }
        }
        instrumentation.waitForIdleSync()
        KArchiverTextRuntime.backend = originalBackend
        sessionKeys.forEach { TextSessionStore.remove(it) }
        workDir.deleteRecursively()
    }

    private fun waitFor(timeoutMs: Long = 15_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            assertTrue("condition not met in time", System.currentTimeMillis() < deadline)
            Thread.sleep(100)
        }
    }

    private fun textActivities(): List<KArchiverTextActivity> {
        var found: List<KArchiverTextActivity> = emptyList()
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val monitor = ActivityLifecycleMonitorRegistry.getInstance()
            found = listOf(Stage.RESUMED, Stage.PAUSED, Stage.STARTED, Stage.CREATED, Stage.STOPPED)
                .flatMap { stage -> monitor.getActivitiesInStage(stage) }
                .filterIsInstance<KArchiverTextActivity>()
        }
        return found
    }

    private fun liveActivityInTask(taskId: Int): KArchiverTextActivity? =
        textActivities().firstOrNull { it.taskId == taskId && !it.isFinishing && !it.isDestroyed }

    private fun bringToFront(taskId: Int) {
        val am = context.getSystemService(ActivityManager::class.java)
        am.appTasks.first { it.taskInfo?.taskId == taskId }.moveToFront()
        waitFor {
            var resumed = false
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                resumed = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                    .any { it is KArchiverTextActivity && it.taskId == taskId }
            }
            resumed
        }
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
    }

    private fun recreate(taskId: Int) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val activity = requireNotNull(liveActivityInTask(taskId))
        instrumentation.runOnMainSync { activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
        instrumentation.waitForIdleSync()
        instrumentation.runOnMainSync { activity.recreate() }
        instrumentation.waitForIdleSync()
        waitFor { liveActivityInTask(taskId).let { it != null && it !== activity } }
        bringToFront(taskId)
    }

    private fun frontEditorText(): String? =
        compose.onAllNodes(hasSetTextAction()).fetchSemanticsNodes()
            .singleOrNull()?.config?.getOrNull(SemanticsProperties.EditableText)?.text

    private fun saveDescription() = context.getString(com.kerneldroid.karchiver.text.R.string.kt_save)

    private fun edit(text: String) = compose.onNode(hasSetTextAction()).performTextReplacement(text)

    private fun clickSave() {
        compose.waitUntil(5_000) {
            compose.onAllNodesWithContentDescription(saveDescription()).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithContentDescription(saveDescription()).performClick()
    }

    private fun openInNewWindow(source: TextDocumentSource, existingTasks: Set<Int>): Int {
        sessionKeys += source.sessionKey
        context.startActivity(
            KArchiverTextRuntime.createLaunchIntent(context, source).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK or Intent.FLAG_ACTIVITY_NEW_DOCUMENT
            )
        )
        waitFor { textActivities().any { it.taskId !in existingTasks && !it.isFinishing } }
        val task = textActivities().first { it.taskId !in existingTasks }.taskId
        bringToFront(task)
        return task
    }

    private fun changeExternally(file: File, text: String) {
        val previous = file.lastModified()
        file.writeText(text)
        val set = file.setLastModified(previous + 5_000L)
        android.util.Log.i("KArchiverTextLifecycle", "changed ${file.name}: $previous -> ${file.lastModified()} set=$set")
    }

    @Test
    fun cleanViewThenExternalChangeThenNewViewShowsCurrentBytes() {
        val file = File(workDir, "clean-reopen.txt").apply { writeText("version one") }
        val source = TextDocumentSource.LocalFile(file.absolutePath, TextAccessMode.LOCAL_WRITABLE)
        val first = openInNewWindow(source, emptySet())
        compose.waitUntil(15_000) { frontEditorText() == "version one" }

        changeExternally(file, "version two from another app")
        val second = openInNewWindow(source, setOf(first))
        val shown = runCatching {
            compose.waitUntil(10_000) { frontEditorText() == "version two from another app" }
        }
        android.util.Log.i("KArchiverTextLifecycle", "clean reopen shows '${frontEditorText()}'")
        assertTrue("a new view showed the stale cached text '${frontEditorText()}'", shown.isSuccess)

        edit("edited in the second view")
        clickSave()
        waitFor { file.readText() == "edited in the second view" }

        edit("unsaved draft of the second view")
        android.util.Log.i("KArchiverTextLifecycle", "before recreation shows '${frontEditorText()}'")
        recreate(second)
        val kept = runCatching { compose.waitUntil(15_000) { frontEditorText() == "unsaved draft of the second view" } }
        android.util.Log.i("KArchiverTextLifecycle", "after recreation shows '${frontEditorText()}'")
        assertTrue("recreation lost the draft", kept.isSuccess)
        assertEquals("edited in the second view", file.readText())
    }

    @Test
    fun loadThatCapturedOldBytesIsNotInstalledAfterAPeerSave() {
        val file = File(workDir, "load-overlap.txt").apply { writeText("base") }
        val source = TextDocumentSource.LocalFile(file.absolutePath, TextAccessMode.LOCAL_WRITABLE)
        val first = openInNewWindow(source, emptySet())
        compose.waitUntil(15_000) { frontEditorText() == "base" }

        changeExternally(file, "external update")
        val gate = CompletableDeferred<Unit>()
        gated.loadGate = gate
        val second = openInNewWindow(source, setOf(first))
        compose.waitUntil(15_000) { gated.loadReached.isCompleted }

        bringToFront(first)
        edit("saved by the first view")
        clickSave()
        waitFor { file.readText() == "saved by the first view" }

        gate.complete(Unit)
        bringToFront(second)
        val current = runCatching {
            compose.waitUntil(10_000) { frontEditorText() == "saved by the first view" }
        }
        android.util.Log.i("KArchiverTextLifecycle", "overlapping load shows '${frontEditorText()}'")
        assertTrue("an overlapping load installed old bytes '${frontEditorText()}'", current.isSuccess)
    }

    private fun syntheticEncryptedArchive(name: String, text: String): TextDocumentSource.ArchiveEntry {
        val entry = File(workDir, "secret.txt").apply { writeText(text) }
        val archive = File(workDir, name)
        val password = "synthetic-test-password".toByteArray()
        try {
            assertEquals(
                RustBridge.CODE_OK,
                RustBridge.compressWithPasswordOptions(9101L, arrayOf(entry.absolutePath), archive.absolutePath, 3, password, false)
            )
        } finally {
            password.fill(0)
        }
        entry.delete()
        return TextDocumentSource.ArchiveEntry(
            archivePath = archive.absolutePath,
            entryPath = "secret.txt",
            editable = true,
            isEncrypted = true
        ).also { sessionKeys += it.sessionKey }
    }

    private fun extractedEntry(archive: String, outName: String): String {
        val out = File(workDir, outName).apply { mkdirs() }
        val check = "synthetic-test-password".toByteArray()
        try {
            assertEquals(RustBridge.CODE_OK, RustBridge.extractWithPassword(9102L, archive, out.absolutePath, check))
        } finally {
            check.fill(0)
        }
        return File(out, "secret.txt").readText()
    }

    @Test
    fun draftEditedAndRecreatedBeforeTheNextFrameIsKept() {
        val file = File(workDir, "next-frame.txt").apply { writeText("saved text") }
        val source = TextDocumentSource.LocalFile(file.absolutePath, TextAccessMode.LOCAL_WRITABLE)
        sessionKeys += source.sessionKey
        ActivityScenario.launch<KArchiverTextActivity>(KArchiverTextRuntime.createLaunchIntent(context, source)).use { scenario ->
            compose.waitUntil(15_000) { frontEditorText() == "saved text" }
            val setText = requireNotNull(
                compose.onNode(hasSetTextAction()).fetchSemanticsNode().config[SemanticsActions.SetText].action
            )
            var before: Activity? = null
            scenario.onActivity { activity ->
                before = activity
                setText(AnnotatedString("draft typed just before recreation"))
                activity.recreate()
            }
            waitFor { textActivities().any { it !== before && !it.isFinishing && !it.isDestroyed } }
            val kept = runCatching { compose.waitUntil(15_000) { frontEditorText() == "draft typed just before recreation" } }
            android.util.Log.i("KArchiverTextLifecycle", "next-frame recreation shows '${frontEditorText()}'")
            assertTrue("recreation before the next frame lost the draft", kept.isSuccess)
            assertEquals("saved text", file.readText())
        }
    }

    @Test
    fun archiveSaveAndCloseSurvivesRecreationWhileItsMessageShows() {
        val source = syntheticEncryptedArchive("close.zip", "close version one")
        val intent = KArchiverTextRuntime.createLaunchIntent(context, source, "synthetic-test-password".toCharArray())
        ActivityScenario.launchActivityForResult<KArchiverTextActivity>(intent).use { scenario ->
            compose.waitUntil(20_000) { frontEditorText() == "close version one" }
            edit("close version two")
            scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            val gate = CompletableDeferred<Unit>()
            gated.saveGate = gate
            val dialogSave = hasText(saveDescription()) and hasClickAction()
            compose.waitUntil(5_000) { compose.onAllNodes(dialogSave).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(dialogSave).performClick()
            compose.waitUntil(20_000) { gated.saveReached.isCompleted }

            scenario.recreate()
            gate.complete(Unit)
            compose.waitUntil(30_000) { gated.saveFinished.isCompleted }
            val message = gated.lastNotice ?: context.getString(com.kerneldroid.karchiver.text.R.string.kt_saved)
            compose.waitUntil(10_000) { compose.onAllNodes(hasText(message, substring = true)).fetchSemanticsNodes().isNotEmpty() }
            assertEquals("the message must still show when recreating", androidx.lifecycle.Lifecycle.State.RESUMED, scenario.state)
            scenario.recreate()
            val closed = runCatching { compose.waitUntil(10_000) { scenario.state == androidx.lifecycle.Lifecycle.State.DESTROYED } }
            android.util.Log.i("KArchiverTextLifecycle", "save and close after recreation: closed=${closed.isSuccess}")
            assertTrue("the accepted Save and close was lost", closed.isSuccess)
            assertEquals(1, gated.saves.get())
            assertEquals(Activity.RESULT_OK, scenario.result.resultCode)
        }
        assertEquals("close version two", extractedEntry(source.archivePath, "out-close"))
    }

    @Test
    fun encryptedArchiveEditSavedDuringRecreationReportsResultToCaller() {
        val source = syntheticEncryptedArchive("synthetic.zip", "archive version one")
        val archive = File(source.archivePath)
        val intent = KArchiverTextRuntime.createLaunchIntent(context, source, "synthetic-test-password".toCharArray())
        ActivityScenario.launchActivityForResult<KArchiverTextActivity>(intent).use { scenario ->
            compose.waitUntil(20_000) { frontEditorText() == "archive version one" }
            val gate = CompletableDeferred<Unit>()
            gated.saveGate = gate
            edit("archive version two")
            clickSave()
            compose.waitUntil(20_000) { gated.saveReached.isCompleted }

            scenario.recreate()
            compose.waitUntil(15_000) { frontEditorText() == "archive version two" }
            val busyRetained = compose.onAllNodesWithContentDescription(saveDescription()).fetchSemanticsNodes().isEmpty()
            android.util.Log.i("KArchiverTextLifecycle", "save busy after recreation: $busyRetained")
            scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            assertEquals("back closed the editor while its save was pending", androidx.lifecycle.Lifecycle.State.RESUMED, scenario.state)
            gate.complete(Unit)
            compose.waitUntil(30_000) { gated.saveFinished.isCompleted }
            compose.waitUntil(15_000) {
                compose.onAllNodesWithContentDescription(saveDescription()).fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals("a second save started while the first was pending", 1, gated.saves.get())

            scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            waitFor { scenario.state == androidx.lifecycle.Lifecycle.State.DESTROYED }
            android.util.Log.i("KArchiverTextLifecycle", "archive result code ${scenario.result.resultCode}")
            assertTrue("save state was not retained across recreation", busyRetained)
            assertEquals("the caller did not get the archive edit result", Activity.RESULT_OK, scenario.result.resultCode)
        }
        assertEquals("archive version two", extractedEntry(archive.absolutePath, "out"))
    }
}
