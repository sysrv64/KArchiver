package com.kerneldroid.karchiver

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.Process
import android.system.Os
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.kerneldroid.karchiver.data.KArchiverTextBackend
import com.kerneldroid.karchiver.data.isSystemDocumentProvider
import com.kerneldroid.karchiver.externaldocs.ExternalDocumentLaunchActivity
import com.kerneldroid.karchiver.externaldocs.ExternalDocumentTestProvider
import com.kerneldroid.karchiver.text.api.KArchiverTextRuntime
import com.kerneldroid.karchiver.text.api.LineEnding
import com.kerneldroid.karchiver.text.api.TextAccessMode
import com.kerneldroid.karchiver.text.api.TextDocumentSource
import com.kerneldroid.karchiver.text.api.TextSessionStore
import com.kerneldroid.karchiver.text.ui.KArchiverTextActivity
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class ExternalTextEditingInstrumentedTest {

    @get:Rule
    val compose = createEmptyComposeRule()

    private lateinit var context: Context
    private lateinit var testPackage: String
    private lateinit var workDir: File
    private val openedUris = mutableListOf<Uri>()
    private val extraCleanup = mutableListOf<File>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        testPackage = InstrumentationRegistry.getInstrumentation().context.packageName
        context.getSharedPreferences("karchiver_prefs", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("notif_perm_requested", true)
            .commit()
        assumeTrue(
            "External text editing requires All files access on Android 11+",
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()
        )
        shell("appops set --uid $testPackage MANAGE_EXTERNAL_STORAGE allow")
        val documents = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
        workDir = File(documents, "karchiver-external-${UUID.randomUUID()}").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        finishTextActivities()
        openedUris.forEach { uri ->
            TextSessionStore.remove("uri:$uri")
            runCatching { revokeFromApp(uri) }
        }
        extraCleanup.forEach { it.deleteRecursively() }
        if (::workDir.isInitialized) workDir.deleteRecursively()
    }

    private fun shell(cmd: String): String {
        val pfd = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(cmd)
        return ParcelFileDescriptor.AutoCloseInputStream(pfd).bufferedReader().readText()
    }

    private fun trustedTestProviderBackend(): KArchiverTextBackend =
        KArchiverTextBackend(context) { isSystemDocumentProvider(it) || it.packageName == testPackage }

    private fun providerUri(mode: String, file: File, displayName: String? = null): Uri =
        ExternalDocumentTestProvider.buildUri("$testPackage.externaldocs", mode, file, displayName)
            .also { openedUris += it }

    private fun launcherIntent(uri: Uri, action: String, grant: String): Intent =
        Intent()
            .setClassName(testPackage, ExternalDocumentLaunchActivity::class.java.name)
            .putExtra(ExternalDocumentLaunchActivity.EXTRA_URI, uri.toString())
            .putExtra(ExternalDocumentLaunchActivity.EXTRA_ACTION, action)
            .putExtra(ExternalDocumentLaunchActivity.EXTRA_GRANT, grant)
            .putExtra(ExternalDocumentLaunchActivity.EXTRA_TARGET_PACKAGE, context.packageName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    private fun hasReadGrant(uri: Uri): Boolean =
        context.checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION) ==
            PackageManager.PERMISSION_GRANTED

    private fun waitFor(timeoutMs: Long = 10_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            assertTrue("condition not met in time", System.currentTimeMillis() < deadline)
            Thread.sleep(100)
        }
    }

    private fun grantToApp(uri: Uri, grant: String = ExternalDocumentLaunchActivity.GRANT_READ) {
        assertFalse(hasReadGrant(uri))
        context.startActivity(launcherIntent(uri, ExternalDocumentLaunchActivity.GRANT_TO_PACKAGE, grant))
        waitFor { hasReadGrant(uri) }
    }

    private fun revokeFromApp(uri: Uri) {
        context.startActivity(
            launcherIntent(uri, ExternalDocumentLaunchActivity.REVOKE_FROM_PACKAGE, ExternalDocumentLaunchActivity.GRANT_READ)
        )
        waitFor { !hasReadGrant(uri) }
    }

    private fun launchThroughChooserLikeIntent(uri: Uri, mime: String, grant: String = ExternalDocumentLaunchActivity.GRANT_READ) {
        context.startActivity(
            launcherIntent(uri, Intent.ACTION_VIEW, grant)
                .putExtra(ExternalDocumentLaunchActivity.EXTRA_MIME, mime)
                .putExtra(ExternalDocumentLaunchActivity.EXTRA_TARGET_CLASS, "com.kerneldroid.karchiver.text.ui.ExternalTextOpenActivity")
        )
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

    private fun finishTextActivities() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val activities = textActivities()
        instrumentation.runOnMainSync { activities.forEach { it.finish() } }
        instrumentation.waitForIdleSync()
        waitFor { textActivities().none { !it.isDestroyed } }
    }

    private fun waitForText(text: String, timeoutMs: Long = 15_000L) {
        compose.waitUntil(timeoutMs) {
            compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun hasText(text: String): Boolean =
        compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()

    private fun editAndSave(newText: String) {
        val saveDesc = context.getString(com.kerneldroid.karchiver.text.R.string.kt_save)
        compose.onNode(hasSetTextAction()).performTextReplacement(newText)
        compose.waitUntil(5_000) {
            compose.onAllNodesWithContentDescription(saveDesc).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithContentDescription(saveDesc).performClick()
    }

    private fun readOnlyBanner(): String =
        context.getString(com.kerneldroid.karchiver.text.R.string.kt_read_only_saf)

    private fun noTempFiles(dir: File = workDir) =
        assertTrue(dir.listFiles().orEmpty().none { it.name.endsWith(".kt-tmp") })

    private fun load(backend: KArchiverTextBackend, source: TextDocumentSource) =
        runBlocking { backend.loadDocument(source) }.getOrThrow()

    private fun save(backend: KArchiverTextBackend, source: TextDocumentSource, text: String) =
        runBlocking { backend.saveDocument(source, text.toByteArray()) }

    private fun readOnlyLaunch(uri: Uri, name: String = "document.txt") =
        TextDocumentSource.UriDocument(uri.toString(), name, canWrite = false)

    @Test
    fun backendEditsReadGrantedOriginalFileWithRepeatedSaves() {
        val file = File(workDir, "notes.txt")
        val original = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "alpha\r\nbeta\r\n".toByteArray()
        file.writeBytes(original)
        val uri = providerUri(ExternalDocumentTestProvider.MODE_FILE, file)
        grantToApp(uri)
        val backend = trustedTestProviderBackend()
        val source = readOnlyLaunch(uri, "notes.txt")

        val doc = load(backend, source)
        assertEquals(TextAccessMode.LOCAL_WRITABLE, doc.accessMode)
        assertArrayEquals(original, doc.bytes)
        assertEquals(3, doc.bomLength)
        assertEquals(LineEnding.CRLF, doc.lineEnding)
        assertEquals(source.copy(displayName = "notes.txt"), doc.source)

        assertTrue(save(backend, doc.source, "second").isSuccess)
        assertEquals("second", file.readText())
        assertTrue(save(backend, doc.source, "third save, which is longer").isSuccess)
        assertEquals("third save, which is longer", file.readText())
        noTempFiles()

        val reopened = load(trustedTestProviderBackend(), source)
        assertEquals(TextAccessMode.LOCAL_WRITABLE, reopened.accessMode)
        assertEquals("third save, which is longer", String(reopened.bytes))
    }

    @Test
    fun untrustedProviderDescriptorStaysReadOnly() {
        val file = File(workDir, "untrusted.txt").apply { writeText("untrusted provider payload") }
        val uri = providerUri(ExternalDocumentTestProvider.MODE_FILE, file)
        grantToApp(uri)
        val backend = KArchiverTextBackend(context)
        val doc = load(backend, readOnlyLaunch(uri))
        assertEquals(TextAccessMode.SAF_READ_ONLY, doc.accessMode)
        assertTrue(save(backend, doc.source, "overwrite").isFailure)
        assertEquals("untrusted provider payload", file.readText())
    }

    @Test
    fun backendShowsVerifiedFileNameInsteadOfProviderName() {
        val file = File(workDir, "real-target.txt").apply { writeText("real content") }
        val uri = providerUri(ExternalDocumentTestProvider.MODE_FILE, file, displayName = "harmless-scratch.txt")
        grantToApp(uri)
        val doc = load(trustedTestProviderBackend(), readOnlyLaunch(uri, "harmless-scratch.txt"))
        assertEquals(TextAccessMode.LOCAL_WRITABLE, doc.accessMode)
        assertEquals("real-target.txt", doc.source.displayName)
    }

    @Test
    fun backendKeepsPipesSnapshotsAndAppManagedFilesReadOnly() {
        val file = File(workDir, "shared.txt").apply { writeText("shared payload") }
        val appMedia = requireNotNull(context.externalMediaDirs.firstOrNull()).apply { mkdirs() }
        val managed = File(appMedia, "managed-${UUID.randomUUID()}.txt").apply { writeText("managed payload") }
        extraCleanup += managed
        val backend = trustedTestProviderBackend()
        listOf(
            providerUri(ExternalDocumentTestProvider.MODE_PIPE, file) to "shared payload",
            providerUri(ExternalDocumentTestProvider.MODE_COPY, file) to "shared payload",
            providerUri(ExternalDocumentTestProvider.MODE_FILE, managed) to "managed payload"
        ).forEach { (uri, expected) ->
            grantToApp(uri)
            val source = readOnlyLaunch(uri, "x.txt")
            val doc = load(backend, source)
            assertEquals(uri.toString(), TextAccessMode.SAF_READ_ONLY, doc.accessMode)
            assertEquals(expected, String(doc.bytes))
            assertEquals(source, doc.source)
            assertTrue(save(backend, doc.source, "overwrite").isFailure)
        }
        assertEquals("shared payload", file.readText())
        assertEquals("managed payload", managed.readText())
    }

    @Test
    fun backendRefusesSaveAfterExternalChangesAndRecoversOnReload() {
        val file = File(workDir, "conflict.txt").apply { writeText("loaded text") }
        val uri = providerUri(ExternalDocumentTestProvider.MODE_FILE, file)
        grantToApp(uri)
        val backend = trustedTestProviderBackend()
        val source = readOnlyLaunch(uri, "conflict.txt")
        val doc = load(backend, source)
        assertEquals(TextAccessMode.LOCAL_WRITABLE, doc.accessMode)

        file.appendText(" plus external edit")
        val changed = save(backend, doc.source, "mine")
        assertTrue(changed.isFailure)
        assertTrue(changed.exceptionOrNull()?.message.orEmpty().contains("Save As"))
        assertEquals("loaded text plus external edit", file.readText())

        val reloaded = load(backend, source)
        assertEquals(TextAccessMode.LOCAL_WRITABLE, reloaded.accessMode)
        assertTrue(save(backend, reloaded.source, "after reload").isSuccess)
        assertEquals("after reload", file.readText())

        val stamp = file.lastModified()
        file.writeText("AFTER RELOAD")
        file.setLastModified(stamp)
        assertTrue(save(backend, reloaded.source, "lost update").isFailure)
        assertEquals("AFTER RELOAD", file.readText())
    }

    @Test
    fun independentSessionsOfOneDocumentCannotOverwriteEachOther() {
        val file = File(workDir, "two-sessions.txt").apply { writeText("shared baseline") }
        val uri = providerUri(ExternalDocumentTestProvider.MODE_FILE, file)
        grantToApp(uri)
        val backend = trustedTestProviderBackend()
        val launch = readOnlyLaunch(uri, "two-sessions.txt")
        val first = load(backend, launch)
        val second = load(backend, launch)
        assertEquals(TextAccessMode.LOCAL_WRITABLE, first.accessMode)
        assertEquals(TextAccessMode.LOCAL_WRITABLE, second.accessMode)

        assertTrue(save(backend, first.source, "first session edit").isSuccess)
        val stale = save(backend, second.source, "second session edit")
        assertTrue("a stale session overwrote another session's save", stale.isFailure)
        assertEquals("first session edit", file.readText())
        assertTrue(save(backend, first.source, "first session again").isSuccess)
        assertEquals("first session again", file.readText())

        assertTrue(save(backend, launch, "unbound launch source").isFailure)
        assertTrue(save(backend, launch.copy(displayName = "two-sessions.txt"), "equal but unbound").isFailure)
        assertEquals("first session again", file.readText())
    }

    @Test
    fun directAndIndirectSessionsOfOneFileDetectEachOthersSaves() {
        val file = File(workDir, "aliases.txt").apply { writeText("alias baseline") }
        val providerUri = providerUri(ExternalDocumentTestProvider.MODE_FILE, file)
        grantToApp(providerUri)
        val backend = trustedTestProviderBackend()
        val local = TextDocumentSource.LocalFile(file.absolutePath, TextAccessMode.LOCAL_WRITABLE)
        val viaUri = load(backend, readOnlyLaunch(providerUri))
        val viaPath = load(backend, local)
        assertEquals(TextAccessMode.LOCAL_WRITABLE, viaUri.accessMode)
        assertEquals(TextAccessMode.LOCAL_WRITABLE, viaPath.accessMode)
        assertTrue(save(backend, viaPath.source, "saved through the indirect route").isSuccess)
        assertTrue(save(backend, viaUri.source, "stale direct session").isFailure)
        assertEquals("saved through the indirect route", file.readText())
    }

    @Test
    fun backendRefusesSaveAfterReplacementRemovalOrRevokedGrant() {
        val file = File(workDir, "replaced.txt").apply { writeText("same-size-1") }
        val uri = providerUri(ExternalDocumentTestProvider.MODE_FILE, file)
        grantToApp(uri)
        val backend = trustedTestProviderBackend()
        val source = readOnlyLaunch(uri, "replaced.txt")
        val doc = load(backend, source)
        assertEquals(TextAccessMode.LOCAL_WRITABLE, doc.accessMode)
        val inode = Os.lstat(file.absolutePath).st_ino

        val incoming = File(workDir, "replaced.txt.incoming").apply { writeText("same-size-2") }
        assertTrue(incoming.renameTo(file))
        assertNotEquals(inode, Os.lstat(file.absolutePath).st_ino)
        assertTrue(save(backend, doc.source, "mine").isFailure)
        assertEquals("same-size-2", file.readText())

        val beforeRecreate = load(backend, source)
        val stamp = file.lastModified()
        assertTrue(file.delete())
        File(workDir, "replaced.txt").writeText("same-size-3")
        file.setLastModified(stamp)
        assertTrue(save(backend, beforeRecreate.source, "mine").isFailure)
        assertEquals("same-size-3", file.readText())

        val reloaded = load(backend, source)
        assertEquals(TextAccessMode.LOCAL_WRITABLE, reloaded.accessMode)
        revokeFromApp(uri)
        assertTrue(save(backend, reloaded.source, "after revoke").isFailure)
        assertEquals("same-size-3", file.readText())

        grantToApp(uri)
        val again = load(backend, source)
        assertTrue(file.delete())
        assertTrue(runBlocking { backend.loadDocument(source) }.isFailure)
        assertTrue(save(backend, again.source, "stale session").isFailure)
        assertFalse(file.exists())
    }

    @Test
    fun backendKeepsExplicitWriteGrantOnExistingUriPath() {
        val file = File(workDir, "granted.txt").apply { writeText("granted text that is long") }
        val uri = providerUri(ExternalDocumentTestProvider.MODE_FILE, file)
        grantToApp(uri, ExternalDocumentLaunchActivity.GRANT_WRITE)
        val backend = KArchiverTextBackend(context)
        val source = TextDocumentSource.UriDocument(uri.toString(), "granted.txt", canWrite = true)
        val doc = load(backend, source)
        assertEquals(TextAccessMode.LOCAL_WRITABLE, doc.accessMode)
        assertEquals(source, doc.source)
        val inode = Os.lstat(file.absolutePath).st_ino
        assertTrue(save(backend, doc.source, "short").isSuccess)
        assertEquals("short", file.readText())
        assertEquals(inode, Os.lstat(file.absolutePath).st_ino)
    }

    @Test
    fun backendRejectsOwnProviderUriDocuments() {
        val file = File(workDir, "own.txt").apply { writeText("own provider") }
        val uri = androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.provider", file)
        val backend = KArchiverTextBackend(context)
        val source = readOnlyLaunch(uri, "own.txt")
        assertTrue(runBlocking { backend.loadDocument(source) }.isFailure)
        assertTrue(save(backend, source, "x").isFailure)
        assertEquals("own provider", file.readText())
    }

    @Test
    fun externalAliasIgnoresLaunchTokens() {
        val file = File(workDir, "token-target.txt").apply { writeText("token target") }
        val token = KArchiverTextRuntime.createLaunchIntent(
            context,
            TextDocumentSource.LocalFile(file.absolutePath, TextAccessMode.LOCAL_WRITABLE)
        ).getStringExtra(KArchiverTextRuntime.EXTRA_LAUNCH_TOKEN)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            component = ComponentName(context.packageName, "com.kerneldroid.karchiver.text.ui.ExternalTextOpenActivity")
            putExtra(KArchiverTextRuntime.EXTRA_LAUNCH_TOKEN, token)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        compose.waitUntil(10_000L) { textActivities().isNotEmpty() }
        compose.waitUntil(10_000L) { textActivities().all { it.isDestroyed || it.isFinishing } }
        assertEquals("token target", file.readText())
    }

    @Test
    fun directChooserLaunchFromUntrustedProviderStaysReadOnly() {
        val file = File(workDir, "untrusted-ui.txt").apply { writeText("untrusted ui payload") }
        val uri = providerUri(ExternalDocumentTestProvider.MODE_FILE, file)
        launchThroughChooserLikeIntent(uri, "text/plain")
        waitForText("untrusted ui payload")
        waitForText(readOnlyBanner())
        assertEquals("untrusted ui payload", file.readText())
    }

    @Test
    fun directChooserLaunchOfPipeStaysReadOnly() {
        val file = File(workDir, "piped.txt").apply { writeText("piped payload") }
        val uri = providerUri(ExternalDocumentTestProvider.MODE_PIPE, file)
        launchThroughChooserLikeIntent(uri, "text/plain")
        waitForText("piped payload")
        waitForText(readOnlyBanner())
        assertEquals("piped payload", file.readText())
    }
}
