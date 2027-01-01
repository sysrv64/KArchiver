package com.kerneldroid.karchiver

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Environment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.kerneldroid.karchiver.data.KArchiverTextBackend
import com.kerneldroid.karchiver.data.SettingsRepository
import com.kerneldroid.karchiver.presentation.browser.isKArchiverText
import com.kerneldroid.karchiver.presentation.browser.queryArchiveOpenWith
import com.kerneldroid.karchiver.presentation.browser.queryOpenWith
import com.kerneldroid.karchiver.text.api.KArchiverTextRuntime
import com.kerneldroid.karchiver.text.api.OwnProviderLaunchRegistry
import com.kerneldroid.karchiver.text.api.TextAccessMode
import com.kerneldroid.karchiver.text.api.TextDocumentSource
import com.kerneldroid.karchiver.text.api.TextSessionStore
import com.kerneldroid.karchiver.text.ui.KArchiverTextActivity
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class KArchiverTextInstrumentedTest {

    @get:Rule
    val composeRule = createEmptyComposeRule()

    private lateinit var context: Context
    private lateinit var workDir: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("karchiver_prefs", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("notif_perm_requested", true)
            .commit()
        val extBase = context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS)
            ?: File(Environment.getExternalStorageDirectory(), "Download")
        workDir = File(extBase, "kt-test-${UUID.randomUUID()}").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        workDir.deleteRecursively()
        runBlocking {
            SettingsRepository(context).setDynamicColor(true)
        }
    }

    @Test
    fun externalAliasOpensRegisteredOwnProviderUri() {
        val file = File(workDir, "chooser_repro.txt").apply {
            writeText("Chooser handoff verified content")
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.provider", file)
        val source = TextDocumentSource.LocalFile(file.absolutePath, TextAccessMode.LOCAL_WRITABLE)
        OwnProviderLaunchRegistry.register(uri.toString(), source)

        val intent = Intent(Intent.ACTION_VIEW).apply {
            component = ComponentName(
                context.packageName,
                "com.kerneldroid.karchiver.text.ui.ExternalTextOpenActivity"
            )
            setDataAndType(uri, "text/plain")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

        ActivityScenario.launch<KArchiverTextActivity>(intent).use { scenario ->
            composeRule.waitUntil(timeoutMillis = 10_000L) {
                composeRule.onAllNodesWithText("chooser_repro.txt").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithText("chooser_repro.txt").assertIsDisplayed()
            composeRule.waitUntil(timeoutMillis = 10_000L) {
                composeRule.onAllNodesWithText("Chooser handoff verified content", substring = true)
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            assertEquals(Lifecycle.State.RESUMED, scenario.state)
        }
        TextSessionStore.remove(source.sessionKey)
    }

    @Test
    fun externalAliasRejectsUnregisteredOwnProviderUri() {
        val file = File(workDir, "unregistered_secret.txt").apply {
            writeText("Should never open without registration")
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.provider", file)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            component = ComponentName(
                context.packageName,
                "com.kerneldroid.karchiver.text.ui.ExternalTextOpenActivity"
            )
            setDataAndType(uri, "text/plain")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

        ActivityScenario.launch<KArchiverTextActivity>(intent).use { scenario ->
            composeRule.waitUntil(timeoutMillis = 10_000L) {
                scenario.state == Lifecycle.State.DESTROYED
            }
            assertEquals(Lifecycle.State.DESTROYED, scenario.state)
        }
    }

    @Test
    fun directLaunchOpensLocalFileWithCustomSeedColor() {
        runBlocking {
            val repo = SettingsRepository(context)
            repo.setDynamicColor(false)
            repo.setSeedColor(Color(0xFF1E88E5).value.toLong())
        }
        val file = File(workDir, "direct_note.md").apply {
            writeText("# Direct Heading\nBody line for custom theme")
        }
        val source = TextDocumentSource.LocalFile(file.absolutePath, TextAccessMode.LOCAL_WRITABLE)
        val intent = KArchiverTextRuntime.createLaunchIntent(context, source)

        ActivityScenario.launch<KArchiverTextActivity>(intent).use { scenario ->
            composeRule.waitUntil(timeoutMillis = 10_000L) {
                composeRule.onAllNodesWithText("direct_note.md").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithText("direct_note.md").assertIsDisplayed()
            composeRule.waitUntil(timeoutMillis = 10_000L) {
                composeRule.onAllNodesWithText("Body line for custom theme", substring = true)
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            assertEquals(Lifecycle.State.RESUMED, scenario.state)
        }
        TextSessionStore.remove(source.sessionKey)
    }

    @Test
    fun largeLogUsesPagedReadOnlyViewAndCanJumpToEnd() {
        val file = File(workDir, "large-regression.log")
        file.outputStream().buffered().use { out ->
            out.write("FIRST_WINDOW_MARKER\n".toByteArray())
            val row = ("ordinary log message 😀 " + "x".repeat(4096) + "\n").toByteArray()
            repeat(1024) { out.write(row) }
            out.write("TAIL_WINDOW_MARKER\n".toByteArray())
        }
        val length = file.length()
        val originalModified = file.lastModified()
        val source = TextDocumentSource.LocalFile(file.absolutePath, TextAccessMode.LOCAL_WRITABLE)
        runBlocking {
            val backend = KArchiverTextBackend(context)
            val loaded = backend.loadDocument(source).getOrThrow()
            assertTrue(loaded.bytes.isEmpty())
            assertTrue(loaded.accessMode.isReadOnly)
            checkNotNull(loaded.pages).use { pages ->
                assertTrue(pages.canSeek)
                assertEquals(length, pages.size)
                assertTrue(pages.first().text.startsWith("FIRST_WINDOW_MARKER"))
                assertTrue(backend.saveDocument(loaded.source, "partial".toByteArray()).isFailure)
            }
        }
        val intent = KArchiverTextRuntime.createLaunchIntent(context, source)
        ActivityScenario.launch<KArchiverTextActivity>(intent).use { scenario ->
            composeRule.waitUntil(timeoutMillis = 10_000L) {
                composeRule.onAllNodesWithText("FIRST_WINDOW_MARKER", substring = true)
                    .fetchSemanticsNodes().isNotEmpty()
            }
            val toolsLabel = context.getString(com.kerneldroid.karchiver.text.R.string.kt_tools)
            val endLabel = context.getString(com.kerneldroid.karchiver.text.R.string.kt_large_end)
            composeRule.onNodeWithContentDescription(toolsLabel).performClick()
            composeRule.waitUntil(timeoutMillis = 10_000L) {
                composeRule.onAllNodesWithText(endLabel).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithText(endLabel).performClick()
            fun tailDisplayed() = composeRule.onAllNodesWithText("TAIL_WINDOW_MARKER", substring = true)
                .fetchSemanticsNodes().isNotEmpty()
            composeRule.waitUntil(timeoutMillis = 10_000L) { tailDisplayed() }
            assertEquals(Lifecycle.State.RESUMED, scenario.state)
            scenario.recreate()
            composeRule.waitUntil(timeoutMillis = 10_000L) { tailDisplayed() }
        }
        assertEquals(length, file.length())
        assertEquals(originalModified, file.lastModified())
        assertEquals(null, TextSessionStore.get(source.sessionKey))
    }

    @Test
    fun directLaunchOpensZipArchiveEntry() {
        val zipFile = File(workDir, "sample_notes.zip")
        ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
            zos.putNextEntry(ZipEntry("docs/inside.txt"))
            zos.write("Inside archive text payload".toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        val source = TextDocumentSource.ArchiveEntry(
            archivePath = zipFile.absolutePath,
            entryPath = "docs/inside.txt",
            editable = true,
            isEncrypted = false
        )
        val intent = KArchiverTextRuntime.createLaunchIntent(context, source)

        ActivityScenario.launch<KArchiverTextActivity>(intent).use { scenario ->
            composeRule.waitUntil(timeoutMillis = 10_000L) {
                composeRule.onAllNodesWithText("inside.txt").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithText("inside.txt").assertIsDisplayed()
            composeRule.waitUntil(timeoutMillis = 10_000L) {
                composeRule.onAllNodesWithText("Inside archive text payload", substring = true)
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            assertEquals(Lifecycle.State.RESUMED, scenario.state)
        }
        TextSessionStore.remove(source.sessionKey)
    }

    @Test
    fun editableArchiveRoundTripKeepsSiblingAndRejectsReadOnlySave() {
        val archive = File(workDir, "roundtrip.zip")
        ZipOutputStream(FileOutputStream(archive)).use { zip ->
            for ((name, text) in listOf("docs/note.txt" to "before", "sibling.dat" to "keep")) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.toByteArray())
                zip.closeEntry()
            }
        }
        val backend = KArchiverTextBackend(context)
        val source = TextDocumentSource.ArchiveEntry(
            archive.absolutePath, "docs/note.txt", editable = true, isEncrypted = false
        )
        runBlocking {
            val loaded = backend.loadDocument(source).getOrThrow()
            assertEquals(TextAccessMode.ARCHIVE_EDITABLE, loaded.accessMode)
            assertEquals("before", String(loaded.bytes))
            val original = archive.readBytes()
            assertTrue(backend.saveDocument(source.copy(editable = false), "bad".toByteArray()).isFailure)
            assertTrue(original.contentEquals(archive.readBytes()))
            backend.saveDocument(loaded.source, "after".toByteArray()).getOrThrow()
        }
        ZipFile(archive).use { zip ->
            fun content(name: String) = zip.getInputStream(zip.getEntry(name)).reader().use { it.readText() }
            assertEquals("after", content("docs/note.txt"))
            assertEquals("keep", content("sibling.dat"))
        }
    }

    @Test
    fun archivePickerFindsTextBeforeAnyEntryIsExtracted() {
        val name = "chooser-${UUID.randomUUID()}.md"
        val apps = runBlocking { queryArchiveOpenWith(context, "docs/$name") }
        assertTrue(apps.any { it.isKArchiverText(context) })
        assertTrue(!File(context.cacheDir, "explorer-chooser/$name").exists())
    }

    @Test
    fun openWithQueryIncludesExternalTextAlias() {
        val file = File(workDir, "query_check.txt").apply { writeText("hello") }
        val apps = runBlocking { queryOpenWith(context, file, "text/plain") }
        assertTrue(
            apps.any {
                it.activityInfo.packageName == context.packageName &&
                    it.activityInfo.name == "com.kerneldroid.karchiver.text.ui.ExternalTextOpenActivity"
            }
        )
    }

    @Test
    fun backendAllowsStagedCacheReadOnlyAndDeniesPrivateDataDir() {
        val backend = KArchiverTextBackend(context)
        val incomingDir = File(context.cacheDir, "incoming").apply { mkdirs() }
        val stagedFile = File(incomingDir, "staged_${UUID.randomUUID()}.txt").apply {
            writeText("Staged incoming text")
        }
        val privateFile = File(context.filesDir, "private_${UUID.randomUUID()}.txt").apply {
            writeText("Private secret")
        }
        try {
            val stagedSource = TextDocumentSource.LocalFile(stagedFile.absolutePath, TextAccessMode.LOCAL_WRITABLE)
            val loaded = runBlocking { backend.loadDocument(stagedSource) }
            assertTrue(loaded.isSuccess)
            val doc = loaded.getOrThrow()
            assertEquals(TextAccessMode.SAF_READ_ONLY, doc.accessMode)
            assertEquals("Staged incoming text", String(doc.bytes, Charsets.UTF_8))

            val saveRes = runBlocking { backend.saveDocument(stagedSource, "x".toByteArray()) }
            assertTrue(saveRes.isFailure)

            val privateSource = TextDocumentSource.LocalFile(privateFile.absolutePath, TextAccessMode.LOCAL_WRITABLE)
            val denied = runBlocking { backend.loadDocument(privateSource) }
            assertTrue(denied.isFailure)
        } finally {
            stagedFile.delete()
            privateFile.delete()
        }
    }

    @Test
    fun externalAliasOpensRegisteredOwnProviderArchiveEntryUri() {
        val zipFile = File(workDir, "picker_archive.zip")
        ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
            zos.putNextEntry(ZipEntry("notes/from_picker.txt"))
            zos.write("Opened from archive via system picker".toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        val stageDir = com.kerneldroid.karchiver.data.ShareStaging.createRequest(context.cacheDir)
        val stagedFile = File(stageDir, "from_picker.txt").apply {
            writeText("Opened from archive via system picker")
        }
        val source = TextDocumentSource.ArchiveEntry(
            archivePath = zipFile.absolutePath,
            entryPath = "notes/from_picker.txt",
            editable = true,
            isEncrypted = false
        )
        try {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.provider", stagedFile)
            OwnProviderLaunchRegistry.register(uri.toString(), source)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                component = ComponentName(
                    context.packageName,
                    "com.kerneldroid.karchiver.text.ui.ExternalTextOpenActivity"
                )
                setDataAndType(uri, "text/plain")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            ActivityScenario.launch<KArchiverTextActivity>(intent).use { scenario ->
                composeRule.waitUntil(timeoutMillis = 10_000L) {
                    composeRule.onAllNodesWithText("from_picker.txt").fetchSemanticsNodes().isNotEmpty()
                }
                composeRule.onNodeWithText("from_picker.txt").assertIsDisplayed()
                composeRule.waitUntil(timeoutMillis = 10_000L) {
                    composeRule.onAllNodesWithText("Opened from archive via system picker", substring = true)
                        .fetchSemanticsNodes()
                        .isNotEmpty()
                }
                assertEquals(Lifecycle.State.RESUMED, scenario.state)
            }
        } finally {
            TextSessionStore.remove(source.sessionKey)
            stageDir.deleteRecursively()
        }
    }

    @Test
    fun mainActivityHandsOffRegisteredOwnProviderArchiveTextUri() {
        val zipFile = File(workDir, "handoff_archive.zip")
        ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
            zos.putNextEntry(ZipEntry("handoff.txt"))
            zos.write("MainActivity picker handoff succeeded".toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        val stageDir = com.kerneldroid.karchiver.data.ShareStaging.createRequest(context.cacheDir)
        val stagedFile = File(stageDir, "handoff.txt").apply {
            writeText("MainActivity picker handoff succeeded")
        }
        val source = TextDocumentSource.ArchiveEntry(
            archivePath = zipFile.absolutePath,
            entryPath = "handoff.txt",
            editable = true,
            isEncrypted = false
        )
        try {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.provider", stagedFile)
            OwnProviderLaunchRegistry.register(uri.toString(), source)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                component = ComponentName(
                    context.packageName,
                    "com.kerneldroid.karchiver.MainActivity"
                )
                setDataAndType(uri, "text/plain")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    activity.startActivity(intent)
                }
                composeRule.waitUntil(timeoutMillis = 12_000L) {
                    composeRule.onAllNodesWithText("MainActivity picker handoff succeeded", substring = true)
                        .fetchSemanticsNodes()
                        .isNotEmpty()
                }
                composeRule.onNodeWithText("handoff.txt").assertIsDisplayed()
                InstrumentationRegistry.getInstrumentation().runOnMainSync {
                    val monitor = ActivityLifecycleMonitorRegistry.getInstance()
                    listOf(Stage.RESUMED, Stage.PAUSED, Stage.STARTED, Stage.CREATED)
                        .flatMap { stage -> monitor.getActivitiesInStage(stage) }
                        .filterIsInstance<KArchiverTextActivity>()
                        .forEach { it.finish() }
                }
                composeRule.waitUntil(timeoutMillis = 10_000L) {
                    scenario.state == Lifecycle.State.RESUMED
                }
            }
        } finally {
            TextSessionStore.remove(source.sessionKey)
            stageDir.deleteRecursively()
        }
    }

    @Test
    fun longDocumentRendersCleanlyWithSmartScrollbar() {
        val body = (1..180).joinToString("\n") { idx -> "Line $idx payload for smart scrollbar test" }
        val file = File(workDir, "long_doc.txt").apply { writeText(body) }
        val source = TextDocumentSource.LocalFile(file.absolutePath, TextAccessMode.LOCAL_WRITABLE)
        val intent = KArchiverTextRuntime.createLaunchIntent(context, source)
        ActivityScenario.launch<KArchiverTextActivity>(intent).use { scenario ->
            composeRule.waitUntil(timeoutMillis = 10_000L) {
                composeRule.onAllNodesWithText("long_doc.txt").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.waitUntil(timeoutMillis = 10_000L) {
                composeRule.onAllNodesWithText("Line 1 payload for smart scrollbar test", substring = true)
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            assertEquals(Lifecycle.State.RESUMED, scenario.state)
        }
        TextSessionStore.remove(source.sessionKey)
    }

    @Test
    fun backendAllowsStagedCacheArchiveEntryReadOnly() {
        val backend = KArchiverTextBackend(context)
        val incomingDir = File(context.cacheDir, "incoming").apply { mkdirs() }
        val stagedZip = File(incomingDir, "staged_${UUID.randomUUID()}.zip")
        ZipOutputStream(FileOutputStream(stagedZip)).use { zos ->
            zos.putNextEntry(ZipEntry("readme.txt"))
            zos.write("Staged archive entry text".toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        try {
            val src = TextDocumentSource.ArchiveEntry(
                archivePath = stagedZip.absolutePath,
                entryPath = "readme.txt",
                editable = true,
                isEncrypted = false
            )
            val loaded = runBlocking { backend.loadDocument(src) }
            assertTrue(loaded.isSuccess)
            val doc = loaded.getOrThrow()
            assertEquals(TextAccessMode.ARCHIVE_READ_ONLY, doc.accessMode)
            assertEquals("Staged archive entry text", String(doc.bytes, Charsets.UTF_8))

            val saveRes = runBlocking { backend.saveDocument(src, "blocked".toByteArray()) }
            assertTrue(saveRes.isFailure)
        } finally {
            stagedZip.delete()
        }
    }
}
