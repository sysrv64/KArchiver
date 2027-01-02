package com.kerneldroid.karchiver

import android.content.ComponentName
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.provider.MediaStore
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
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
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.ExternalEditHooks
import com.kerneldroid.karchiver.data.ExternalLocalDocuments
import com.kerneldroid.karchiver.data.KArchiverTextBackend
import com.kerneldroid.karchiver.externaldocs.ExternalDocumentLaunchActivity
import com.kerneldroid.karchiver.externaldocs.ExternalDocumentTestProvider
import com.kerneldroid.karchiver.text.api.KArchiverTextRuntime
import com.kerneldroid.karchiver.text.api.LineEnding
import com.kerneldroid.karchiver.text.api.TextAccessMode
import com.kerneldroid.karchiver.text.api.TextDocumentSource
import com.kerneldroid.karchiver.text.api.TextSessionStore
import com.kerneldroid.karchiver.text.ui.KArchiverTextActivity
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException
import android.app.ActivityManager
import android.content.pm.ActivityInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class ExternalTextEditingInstrumentedTest {

    @get:Rule
    val compose = createEmptyComposeRule()

    private lateinit var context: Context

    // These negative tests specifically need the app-owned Android/media tree.
    // MediaStore insertion would test a different path and ownership policy.
    @Suppress("DEPRECATION")
    private fun managedMediaDirectory() =
        requireNotNull(context.externalMediaDirs.firstOrNull()).apply { mkdirs() }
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
        grantFixtureStorageAccessOnce()
        val documents = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
        workDir = File(documents, "karchiver-external-${UUID.randomUUID()}").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        val failures = mutableListOf<Throwable>()
        fun cleanup(action: () -> Unit) {
            try {
                action()
            } catch (failure: Exception) {
                failures += failure
            } catch (failure: AssertionError) {
                failures += failure
            }
        }
        cleanup { finishTextActivities() }
        openedUris.distinct().forEach { uri ->
            cleanup { TextSessionStore.remove("uri:$uri") }
            cleanup { releaseFixtureGrant(uri) }
        }
        extraCleanup.forEach { file -> cleanup { assertTrue("fixture file cleanup failed: $file", file.deleteRecursively()) } }
        if (::workDir.isInitialized) cleanup { assertTrue("fixture directory cleanup failed: $workDir", workDir.deleteRecursively()) }
        MultipleFailureException.assertEmpty(failures)
    }

    private fun shell(cmd: String): String = Companion.shell(cmd)

    private fun grantFixtureStorageAccessOnce() {
        if (previousStorageAppOp != null) return
        previousStorageAppOp = shell("appops get --uid $testPackage MANAGE_EXTERNAL_STORAGE")
            .substringAfter("MANAGE_EXTERNAL_STORAGE:", "")
            .substringBefore(';')
            .trim()
            .takeIf { it in setOf("allow", "ignore", "deny", "default", "foreground") }
            ?: "default"
        fixturePackage = testPackage
        if (previousStorageAppOp != "allow") {
            shell("appops set --uid $testPackage MANAGE_EXTERNAL_STORAGE allow")
            Thread.sleep(1_000)
        }
    }

    companion object {
        private var previousStorageAppOp: String? = null
        private var fixturePackage: String? = null

        private fun shell(cmd: String): String {
            val pfd = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(cmd)
            return ParcelFileDescriptor.AutoCloseInputStream(pfd).bufferedReader().readText()
        }

        @JvmStatic
        @AfterClass
        fun restoreFixtureStorageAccess() {
            val previous = previousStorageAppOp ?: return
            val pkg = fixturePackage ?: return
            if (previous != "allow") shell("appops set --uid $pkg MANAGE_EXTERNAL_STORAGE $previous")
            previousStorageAppOp = null
        }
    }

    private fun trustedTestProviderBackend(hooks: ExternalEditHooks = ExternalEditHooks.NONE): KArchiverTextBackend =
        KArchiverTextBackend(context, { it.packageName == testPackage }, hooks)

    private fun saveError(@androidx.annotation.StringRes outcome: Int): String = context.getString(outcome)

    private fun providerUri(mode: String, file: File, displayName: String? = null): Uri =
        ExternalDocumentTestProvider.buildUri("$testPackage.externaldocs", mode, file, displayName)
            .also { openedUris += it }

    private fun scanIntoMediaStore(file: File, mime: String = "text/plain"): Uri? {
        val latch = CountDownLatch(1)
        var scanned: Uri? = null
        MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), arrayOf(mime)) { _, uri ->
            scanned = uri
            latch.countDown()
        }
        assertTrue(latch.await(30, TimeUnit.SECONDS))
        val id = scanned?.let { ContentUris.parseId(it) }?.takeIf { it > 0 } ?: return null
        return MediaStore.Files.getContentUri("external", id).also { openedUris += it }
    }

    private fun indexedDocument(file: File, mime: String = "text/plain"): Uri {
        val uri = requireNotNull(scanIntoMediaStore(file, mime))
        assertEquals("0", mediaColumn(uri, MediaStore.MediaColumns.IS_PENDING))
        assertEquals(file.absolutePath, mediaColumn(uri, MediaStore.MediaColumns.DATA))
        return uri
    }

    private fun mediaColumn(uri: Uri, column: String): String? =
        context.contentResolver.query(uri, arrayOf(column), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }

    private fun launcherIntent(uri: Uri, action: String, grant: String): Intent =
        Intent()
            .setClassName(testPackage, ExternalDocumentLaunchActivity::class.java.name)
            .putExtra(ExternalDocumentLaunchActivity.EXTRA_URI, uri.toString())
            .putExtra(ExternalDocumentLaunchActivity.EXTRA_ACTION, action)
            .putExtra(ExternalDocumentLaunchActivity.EXTRA_GRANT, grant)
            .putExtra(ExternalDocumentLaunchActivity.EXTRA_TARGET_PACKAGE, context.packageName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    private fun hasGrant(uri: Uri, mode: Int): Boolean =
        context.checkUriPermission(uri, Process.myPid(), Process.myUid(), mode) ==
            PackageManager.PERMISSION_GRANTED

    private fun hasReadGrant(uri: Uri): Boolean = hasGrant(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)

    private fun hasWriteGrant(uri: Uri): Boolean = hasGrant(uri, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)

    private fun waitFor(timeoutMs: Long = 10_000L, condition: () -> Boolean) =
        waitForCondition("condition not met in time", timeoutMs, condition)

    private fun waitForCondition(message: String, timeoutMs: Long = 10_000L, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (!condition()) {
            assertTrue(message, SystemClock.elapsedRealtime() < deadline)
            Thread.sleep(100)
        }
    }

    private fun releaseFixtureGrant(uri: Uri) {
        if (!hasReadGrant(uri) && !hasWriteGrant(uri)) return
        // Cleanup is performed by the recipient, after its editor activities finish.
        // A MediaStore fixture can lose provider access when its row is deleted or
        // aliased, so the external launcher may no longer be able to revoke the
        // ownerless grant. The recipient can relinquish its own grant. Keep this
        // scoped to this app and the per-test URI; do not clear unrelated grants.
        context.revokeUriPermission(
            context.packageName,
            uri,
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        )
        waitForCondition("fixture URI grant remained after cleanup: $uri") {
            !hasReadGrant(uri) && !hasWriteGrant(uri)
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
        waitForCondition("external fixture did not revoke URI grant: $uri") { !hasReadGrant(uri) }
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
        val appMedia = managedMediaDirectory()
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
    fun mediaStoreDocumentWithReadGrantIsEditedInPlace() {
        assumeIndexedMediaStoreEditing()
        val file = File(workDir, "indexed.txt")
        val original = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "first line\r\nsecond line\r\n".toByteArray()
        file.writeBytes(original)
        val uri = indexedDocument(file)
        val inode = Os.lstat(file.absolutePath).st_ino
        grantToApp(uri)
        val backend = KArchiverTextBackend(context)
        val doc = load(backend, readOnlyLaunch(uri, "provider label.txt"))
        assertEquals(TextAccessMode.LOCAL_WRITABLE, doc.accessMode)
        assertArrayEquals(original, doc.bytes)
        assertEquals(3, doc.bomLength)
        assertEquals(LineEnding.CRLF, doc.lineEnding)
        assertEquals("indexed.txt", doc.source.displayName)

        assertTrue(save(backend, doc.source, "short").isSuccess)
        assertEquals("short", file.readText())
        val longer = "a much longer replacement that grows the document well past its original length\n"
        assertTrue(save(backend, doc.source, longer).isSuccess)
        assertEquals(longer, file.readText())
        assertTrue(save(backend, doc.source, "third").isSuccess)
        assertEquals("third", file.readText())
        assertEquals(inode, Os.lstat(file.absolutePath).st_ino)
        noTempFiles()
        waitFor { mediaColumn(uri, MediaStore.MediaColumns.SIZE) == "5" }
        assertEquals(file.absolutePath, mediaColumn(uri, MediaStore.MediaColumns.DATA))
        assertEquals("indexed.txt", mediaColumn(uri, MediaStore.MediaColumns.DISPLAY_NAME))

        val reopened = load(KArchiverTextBackend(context), readOnlyLaunch(uri))
        assertEquals(TextAccessMode.LOCAL_WRITABLE, reopened.accessMode)
        assertEquals("third", String(reopened.bytes))
    }

    private fun assumeIndexedMediaStoreEditing() =
        assumeTrue(Build.VERSION.SDK_INT >= ExternalLocalDocuments.MIN_MEDIA_STORE_EDIT_SDK)

    @Test
    fun indexedMediaStoreDocumentStaysReadOnlyBeforeAndroid12() {
        assumeTrue(Build.VERSION.SDK_INT < ExternalLocalDocuments.MIN_MEDIA_STORE_EDIT_SDK)
        val file = File(workDir, "indexed-api30.txt").apply { writeText("indexed before Android 12") }
        val uri = indexedDocument(file)
        grantToApp(uri)
        assertTrue(hasReadGrant(uri))
        val backend = KArchiverTextBackend(context)
        val doc = load(backend, readOnlyLaunch(uri))
        assertEquals(TextAccessMode.SAF_READ_ONLY, doc.accessMode)
        assertTrue(save(backend, doc.source, "overwrite").isFailure)
        assertEquals("indexed before Android 12", file.readText())
        noTempFiles()
    }

    @Test
    fun mediaStoreDocumentWithoutReadGrantStaysReadOnly() {
        val file = File(workDir, "no-grant.txt").apply { writeText("visible through All files access") }
        val uri = indexedDocument(file)
        assertFalse(hasReadGrant(uri))
        val backend = KArchiverTextBackend(context)
        val doc = load(backend, readOnlyLaunch(uri))
        assertEquals(TextAccessMode.SAF_READ_ONLY, doc.accessMode)
        assertTrue(save(backend, doc.source, "overwrite").isFailure)
        assertEquals("visible through All files access", file.readText())
    }

    @Test
    fun ineligibleMediaStoreItemsStayReadOnly() {
        val backend = KArchiverTextBackend(context)
        val checked = mutableListOf<String>()
        fun assertReadOnly(label: String, uri: Uri, file: File) {
            val before = file.readBytes()
            grantToApp(uri)
            val result = runBlocking { backend.loadDocument(readOnlyLaunch(uri)) }
            result.getOrNull()?.let { doc ->
                assertEquals(label, TextAccessMode.SAF_READ_ONLY, doc.accessMode)
                assertTrue(label, save(backend, doc.source, "overwrite").isFailure)
            }
            assertArrayEquals(label, before, file.readBytes())
            checked += label
        }

        val image = File(workDir, "looks-like-text.png").apply { writeText("not really an image") }
        scanIntoMediaStore(image, "image/png")?.let { uri ->
            assertNotEquals("6", mediaColumn(uri, MediaStore.Files.FileColumns.MEDIA_TYPE))
            assertReadOnly("image media type", uri, image)
        }

        val appMedia = managedMediaDirectory()
        val managed = File(appMedia, "managed-${UUID.randomUUID()}.txt").apply { writeText("app managed") }
        extraCleanup += managed
        assertReadOnly("Android/media item", indexedDocument(managed), managed)

        val pending = File(workDir, "pending.txt").apply { writeText("pending payload") }
        val pendingUri = indexedDocument(pending)
        val pendingValues = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 1) }
        assertEquals(1, context.contentResolver.update(pendingUri, pendingValues, null, null))
        val pendingFile = File(requireNotNull(mediaColumn(pendingUri, MediaStore.MediaColumns.DATA)))
        assertReadOnly("pending item", pendingUri, pendingFile)

        val trashed = File(workDir, "trashed.txt").apply { writeText("trashed payload") }
        val trashedUri = indexedDocument(trashed)
        val trashValues = ContentValues().apply { put(MediaStore.MediaColumns.IS_TRASHED, 1) }
        if (runCatching { context.contentResolver.update(trashedUri, trashValues, null, null) }.getOrDefault(0) == 1) {
            val args = Bundle().apply { putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE) }
            val trashedPath = context.contentResolver.query(
                trashedUri, arrayOf(MediaStore.MediaColumns.DATA), args, null
            )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
            val trashedFile = File(requireNotNull(trashedPath))
            extraCleanup += trashedFile
            assertReadOnly("trashed item", trashedUri, trashedFile)
        }
        android.util.Log.i("ExternalTextEditing", "ineligible MediaStore cases checked: $checked")
        assertTrue(checked.containsAll(listOf("Android/media item", "pending item")))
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
        assertEquals(saveError(R.string.data_text_save_changed), changed.exceptionOrNull()?.message)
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
    fun mediaStoreSaveRefusesExternalChangesRevocationAndRemoval() {
        assumeIndexedMediaStoreEditing()
        val file = File(workDir, "media-conflict.txt").apply { writeText("loaded media text") }
        val uri = indexedDocument(file)
        grantToApp(uri)
        val backend = KArchiverTextBackend(context)
        val source = readOnlyLaunch(uri)
        val doc = load(backend, source)
        assertEquals(TextAccessMode.LOCAL_WRITABLE, doc.accessMode)

        file.appendText(" plus external edit")
        val changed = save(backend, doc.source, "mine")
        assertTrue(changed.isFailure)
        assertEquals(saveError(R.string.data_text_save_changed), changed.exceptionOrNull()?.message)
        assertEquals("loaded media text plus external edit", file.readText())

        val reloaded = load(backend, source)
        assertTrue(save(backend, reloaded.source, "after reload").isSuccess)
        assertEquals("after reload", file.readText())

        val stamp = file.lastModified()
        file.writeText("AFTER RELOAD")
        file.setLastModified(stamp)
        assertTrue(save(backend, reloaded.source, "lost update").isFailure)
        assertEquals("AFTER RELOAD", file.readText())

        val beforeRevoke = load(backend, source)
        revokeFromApp(uri)
        val revoked = save(backend, beforeRevoke.source, "after revoke")
        assertTrue(revoked.isFailure)
        assertEquals(saveError(R.string.data_text_save_no_access), revoked.exceptionOrNull()?.message)
        assertEquals("AFTER RELOAD", file.readText())
        assertEquals(TextAccessMode.SAF_READ_ONLY, load(backend, source).accessMode)

        grantToApp(uri)
        val beforeRemoval = load(backend, source)
        assertEquals(TextAccessMode.LOCAL_WRITABLE, beforeRemoval.accessMode)
        assertTrue(file.delete())
        val removedSave = save(backend, beforeRemoval.source, "stale session")
        assertTrue(removedSave.isFailure)
        assertFalse("a failed save recreated the removed file", file.exists())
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
    fun independentMediaStoreSessionsAndSimultaneousSavesKeepOneWinner() {
        assumeIndexedMediaStoreEditing()
        val file = File(workDir, "media-sessions.txt").apply { writeText("media baseline") }
        val uri = indexedDocument(file)
        grantToApp(uri)
        val backend = KArchiverTextBackend(context)
        val launch = readOnlyLaunch(uri)
        val first = load(backend, launch)
        val second = load(backend, launch)
        assertTrue(save(backend, first.source, "first media edit").isSuccess)
        assertTrue(save(backend, second.source, "second media edit").isFailure)
        assertEquals("first media edit", file.readText())

        repeat(5) { round ->
            val a = load(backend, launch)
            val b = load(backend, launch)
            val texts = listOf("round $round from a", "round $round from b, longer text")
            val results = runBlocking {
                listOf(
                    async(Dispatchers.IO) { backend.saveDocument(a.source, texts[0].toByteArray()) },
                    async(Dispatchers.IO) { backend.saveDocument(b.source, texts[1].toByteArray()) }
                ).awaitAll()
            }
            assertEquals("round $round", 1, results.count { it.isSuccess })
            assertEquals(texts[results.indexOfFirst { it.isSuccess }], file.readText())
        }
    }

    @Test
    fun differentRoutesToOneFileDetectEachOthersSaves() {
        assumeIndexedMediaStoreEditing()
        val file = File(workDir, "aliases.txt").apply { writeText("alias baseline") }
        val providerUri = providerUri(ExternalDocumentTestProvider.MODE_FILE, file)
        grantToApp(providerUri)
        val backend = trustedTestProviderBackend()

        val mediaUri = indexedDocument(file)
        grantToApp(mediaUri)
        val viaProvider = load(backend, readOnlyLaunch(providerUri))
        val viaMedia = load(backend, readOnlyLaunch(mediaUri))
        assertEquals(TextAccessMode.LOCAL_WRITABLE, viaProvider.accessMode)
        assertEquals(TextAccessMode.LOCAL_WRITABLE, viaMedia.accessMode)
        val mediaSave = save(backend, viaMedia.source, "saved through MediaStore")
        assertTrue(mediaSave.exceptionOrNull()?.message.orEmpty(), mediaSave.isSuccess)
        assertTrue(save(backend, viaProvider.source, "stale provider session").isFailure)
        assertEquals("saved through MediaStore", file.readText())

        val written = context.contentResolver.openFileDescriptor(mediaUri, "r")!!.use { Os.fstat(it.fileDescriptor) }
        waitFor {
            Os.lstat(file.absolutePath).let { it.st_size == written.st_size && it.st_mtime == written.st_mtime }
        }
        val providerAgain = load(backend, readOnlyLaunch(providerUri))
        val mediaAgain = load(backend, readOnlyLaunch(mediaUri))
        val providerSave = save(backend, providerAgain.source, "saved through provider")
        assertTrue(providerSave.exceptionOrNull()?.message.orEmpty(), providerSave.isSuccess)
        assertTrue(save(backend, mediaAgain.source, "stale media session").isFailure)
        assertEquals("saved through provider", file.readText())

        val local = TextDocumentSource.LocalFile(file.absolutePath, TextAccessMode.LOCAL_WRITABLE)
        val viaUri = load(backend, readOnlyLaunch(providerUri))
        val viaPath = load(backend, local)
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
    fun localSavesNeverExposeAMissingTarget() {
        val file = File(workDir, "replace-check.txt").apply { writeText("v0") }
        val backend = KArchiverTextBackend(context)
        val provider = providerUri(ExternalDocumentTestProvider.MODE_FILE, file)
        grantToApp(provider)
        val trusted = trustedTestProviderBackend()
        val indirect = TextDocumentSource.LocalFile(file.absolutePath, TextAccessMode.LOCAL_WRITABLE)
        val stop = AtomicBoolean(false)
        val reads = AtomicInteger()
        val firstFailure = AtomicReference<Throwable>()
        val reader = thread {
            val byte = ByteArray(1)
            while (!stop.get() && firstFailure.get() == null) {
                runCatching {
                    // FileInputStream also stats the opened descriptor. A failing stat of an
                    // inode already replaced on FUSE does not mean the pathname went missing.
                    val fd = Os.open(file.absolutePath, OsConstants.O_RDONLY, 0)
                    try {
                        check(Os.read(fd, byte, 0, 1) == 1) { "Empty document during replacement" }
                        reads.incrementAndGet()
                    } finally {
                        try {
                            Os.close(fd)
                        } catch (e: ErrnoException) {
                            // FUSE can report the superseded inode gone on a read-only close.
                            // The open and read being checked have already completed.
                            if (e.errno != OsConstants.EIO && e.errno != OsConstants.ENOENT) throw e
                        }
                    }
                }.onFailure {
                    firstFailure.compareAndSet(null, it)
                }
            }
        }
        try {
            repeat(60) { i -> assertTrue(save(backend, indirect, "indirect $i").isSuccess) }
            val direct = load(trusted, readOnlyLaunch(provider))
            assertEquals(TextAccessMode.LOCAL_WRITABLE, direct.accessMode)
            repeat(60) { i -> assertTrue(save(trusted, direct.source, "direct $i").isSuccess) }
        } finally {
            stop.set(true)
            reader.join()
        }
        assertNull("Continuous reads during replacement", firstFailure.get())
        assertTrue("The reader must have opened the document during the saves", reads.get() > 0)
        assertEquals("direct 59", file.readText())
        noTempFiles()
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
    fun directChooserLaunchEditsIndexedDocumentAndReopensSavedBytes() {
        assumeIndexedMediaStoreEditing()
        val file = File(workDir, "direct.txt").apply { writeText("direct original") }
        val uri = indexedDocument(file)
        launchThroughChooserLikeIntent(uri, "text/plain")
        waitForText("direct original")
        assertEquals(1, textActivities().size)
        assertFalse(hasText(readOnlyBanner()))

        editAndSave("direct first save")
        waitFor { file.readText() == "direct first save" }
        editAndSave("direct second save, longer than before")
        waitFor { file.readText() == "direct second save, longer than before" }
        noTempFiles()

        finishTextActivities()
        TextSessionStore.remove("uri:$uri")
        launchThroughChooserLikeIntent(uri, "text/plain")
        waitForText("direct second save, longer than before")
        assertFalse(hasText(readOnlyBanner()))
    }

    @Test
    fun directChooserLaunchEditsIndexedMarkdownDocument() {
        assumeIndexedMediaStoreEditing()
        val file = File(workDir, "readme.md").apply { writeText("# Title\n\nBody text") }
        val uri = indexedDocument(file, "text/markdown")
        launchThroughChooserLikeIntent(uri, "text/markdown")
        waitForText("Body text")
        assertFalse(hasText(readOnlyBanner()))
        editAndSave("# Title\n\nEdited body")
        waitFor { file.readText() == "# Title\n\nEdited body" }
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

    @Test
    fun saveConflictKeepsUnsavedEditsInEditor() {
        assumeIndexedMediaStoreEditing()
        val file = File(workDir, "keep-edits.txt").apply { writeText("loaded for conflict") }
        val uri = indexedDocument(file)
        launchThroughChooserLikeIntent(uri, "text/plain")
        waitForText("loaded for conflict")
        assertFalse(hasText(readOnlyBanner()))
        file.writeText("changed by another app")
        editAndSave("my unsaved edit")
        val failedPrefix = context.getString(com.kerneldroid.karchiver.text.R.string.kt_save_failed, "")
        waitForText(failedPrefix.trim())
        assertTrue(hasText("my unsaved edit"))
        assertEquals("changed by another app", file.readText())
    }


    @Test
    fun mediaProviderUrisInOtherFormsStayReadOnly() {
        val file = File(workDir, "forms.txt").apply { writeText("media forms payload") }
        val uri = indexedDocument(file)
        val id = ContentUris.parseId(uri)
        context.contentResolver.openFileDescriptor(uri, "r")!!.use {
            android.util.Log.i("ExternalTextEditing", "MediaProvider descriptor link: " + Os.readlink("/proc/self/fd/${it.fd}"))
        }
        val backend = trustedTestProviderBackend()
        listOf(
            uri.buildUpon().appendQueryParameter("limit", "1").build(),
            uri.buildUpon().fragment("x").build(),
            MediaStore.Files.getContentUri("external_primary", id),
            Uri.parse("content://media/external/downloads/$id")
        ).forEach { form ->
            if (runCatching { context.contentResolver.openFileDescriptor(form, "r")?.close() }.isFailure) return@forEach
            openedUris += form
            grantToApp(form)
            val result = runBlocking { backend.loadDocument(readOnlyLaunch(form)) }
            result.getOrNull()?.let { doc ->
                if (form.pathSegments.firstOrNull() == "external_primary" &&
                    Build.VERSION.SDK_INT >= ExternalLocalDocuments.MIN_MEDIA_STORE_EDIT_SDK
                ) {
                    assertEquals(form.toString(), TextAccessMode.LOCAL_WRITABLE, doc.accessMode)
                } else {
                    assertEquals(form.toString(), TextAccessMode.SAF_READ_ONLY, doc.accessMode)
                    assertTrue(form.toString(), save(backend, doc.source, "overwrite").isFailure)
                }
            }
            assertEquals("media forms payload", file.readText())
        }
    }


    @Test
    fun oversizedOrGrowingDocumentsAreNeverReadPastTheLimit() {
        val big = File(workDir, "big.txt").apply { writeText("x") }
        RandomAccessFile(big, "rw").use { it.setLength(64L * 1024 * 1024) }
        val bigUri = indexedDocument(big)
        grantToApp(bigUri)
        val backend = KArchiverTextBackend(context)
        assertTrue(runBlocking { backend.loadDocument(readOnlyLaunch(bigUri)) }.getOrNull()?.accessMode != TextAccessMode.LOCAL_WRITABLE)

        val indexedEditing = Build.VERSION.SDK_INT >= ExternalLocalDocuments.MIN_MEDIA_STORE_EDIT_SDK
        val growing = File(workDir, "grows-media.txt").apply { writeText("small") }
        val growingUri = indexedDocument(growing)
        if (!indexedEditing) {
            grantToApp(growingUri)
            val readOnly = load(backend, readOnlyLaunch(growingUri))
            assertEquals(TextAccessMode.SAF_READ_ONLY, readOnly.accessMode)
            assertTrue(save(backend, readOnly.source, "mine").isFailure)
            assertEquals("small", growing.readText())
        }
        listOfNotNull(
            if (indexedEditing) growingUri to backend else null,
            providerUri(ExternalDocumentTestProvider.MODE_FILE, File(workDir, "grows-path.txt").apply { writeText("small") }) to
                trustedTestProviderBackend()
        ).forEach { (uri, owner) ->
            grantToApp(uri)
            val doc = load(owner, readOnlyLaunch(uri))
            assertEquals(TextAccessMode.LOCAL_WRITABLE, doc.accessMode)
            val file = File(workDir, if (uri.authority == "media") "grows-media.txt" else "grows-path.txt")
            val stamp = file.lastModified()
            RandomAccessFile(file, "rw").use { it.setLength(256L * 1024 * 1024) }
            file.setLastModified(stamp)
            val result = save(owner, doc.source, "mine")
            assertEquals(saveError(R.string.data_text_save_changed), result.exceptionOrNull()?.message)
            assertEquals(256L * 1024 * 1024, file.length())
        }

        val pathCap = File(workDir, "cap-path.txt").apply { writeText("cap") }
        listOfNotNull(
            if (indexedEditing) indexedDocument(File(workDir, "cap.txt").apply { writeText("cap") }) to backend else null,
            providerUri(ExternalDocumentTestProvider.MODE_FILE, pathCap) to trustedTestProviderBackend()
        ).forEach { (uri, owner) ->
            grantToApp(uri)
            val file = if (uri.authority == "media") File(workDir, "cap.txt") else pathCap
            val doc = load(owner, readOnlyLaunch(uri))
            assertEquals(TextAccessMode.LOCAL_WRITABLE, doc.accessMode)
            val tooLarge = save(owner, doc.source, "y".repeat(2 * 1024 * 1024 + 1))
            assertEquals(saveError(R.string.data_text_save_too_large), tooLarge.exceptionOrNull()?.message)
            assertEquals("cap", file.readText())
            assertTrue(save(owner, doc.source, "still bound").isSuccess)
        }
    }


    private class CountingHooks(
        val beforeWriteOpen: () -> Unit = {},
        val afterWrite: () -> Unit = {},
        val beforeCommit: (File) -> Unit = {}
    ) : ExternalEditHooks {
        val writableOpens = AtomicInteger()
        override fun beforeProviderWriteOpen() {
            writableOpens.incrementAndGet()
            beforeWriteOpen()
        }
        override fun afterProviderWrite() = afterWrite()
        override fun beforeLocalCommitChecks(staged: File) = beforeCommit(staged)
    }

    @Test
    fun openingAndLeavingAMediaStoreDocumentNeverOpensItForWriting() {
        val file = File(workDir, "open-exit.txt").apply { writeText("open and exit") }
        val uri = indexedDocument(file)
        grantToApp(uri)
        val hooks = CountingHooks()
        val backend = trustedTestProviderBackend(hooks)
        val expected = if (Build.VERSION.SDK_INT >= ExternalLocalDocuments.MIN_MEDIA_STORE_EDIT_SDK) {
            TextAccessMode.LOCAL_WRITABLE
        } else {
            TextAccessMode.SAF_READ_ONLY
        }
        repeat(3) { assertEquals(expected, load(backend, readOnlyLaunch(uri)).accessMode) }
        assertEquals(0, hooks.writableOpens.get())
        assertEquals("open and exit", file.readText())
        assertTrue(file.delete())
        Thread.sleep(500)
        assertFalse(file.exists())
    }

    @Test
    fun recipientCleanupReleasesDeletedMediaGrantWithoutTouchingOtherGrants() {
        val file = File(workDir, "cleanup-deleted.txt").apply { writeText("delete me") }
        val uri = indexedDocument(file)
        val otherFile = File(workDir, "cleanup-control.txt").apply { writeText("keep me") }
        val other = indexedDocument(otherFile)
        grantToApp(uri)
        grantToApp(other)
        assertTrue(file.delete())

        releaseFixtureGrant(uri)
        assertFalse(hasReadGrant(uri))
        assertFalse(hasWriteGrant(uri))
        assertTrue("cleanup revoked an unrelated fixture", hasReadGrant(other))
        assertEquals("keep me", otherFile.readText())
        releaseFixtureGrant(uri) // Already released: cleanup is idempotent.
        releaseFixtureGrant(other)
        assertFalse(hasReadGrant(other))
    }

    @Test
    fun mediaStoreSaveInterleavedWithDeletionEditOrReplacementWritesNothing() {
        assumeIndexedMediaStoreEditing()
        data class Case(val label: String, val act: (File) -> Unit, val expectExists: Boolean, val expectText: String?)
        listOf(
            Case("deleted", { assertTrue(it.delete()) }, false, null),
            Case("edited", { f ->
                val stamp = f.lastModified()
                f.writeText("EXTERNAL")
                f.setLastModified(stamp)
            }, true, "EXTERNAL"),
            Case("replaced", { f ->
                val incoming = File(f.parentFile, f.name + ".incoming").apply { writeText("REPLACEMENT") }
                assertTrue(incoming.renameTo(f))
            }, true, "REPLACEMENT")
        ).forEach { case ->
            val file = File(workDir, "interleave-${case.label}.txt").apply { writeText("baseline") }
            val uri = indexedDocument(file)
            grantToApp(uri)
            val hooks = CountingHooks(beforeWriteOpen = { case.act(file) })
            val backend = trustedTestProviderBackend(hooks)
            val doc = load(backend, readOnlyLaunch(uri))
            assertEquals(case.label, TextAccessMode.LOCAL_WRITABLE, doc.accessMode)
            val result = save(backend, doc.source, "mine")
            assertTrue(case.label, result.isFailure)
            assertEquals(case.label, 1, hooks.writableOpens.get())
            android.util.Log.i("ExternalTextEditing", "interleave ${case.label}: ${result.exceptionOrNull()?.message}; exists=${file.exists()} size=${file.length()}")
            if (case.expectExists) {
                assertEquals(case.label, case.expectText, file.readText())
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                assertFalse("${case.label}: the save recreated the removed file", file.exists())
            } else {
                assertTrue(case.label, !file.exists() || file.length() == 0L)
            }
        }
    }


    @Test
    fun pathSaveInterleavedWithReplacementEditDeletionOrNewParentKeepsTheirFile() {
        data class Case(val label: String, val act: (File) -> Unit, val expectText: String?)
        listOf(
            Case("replaced", { f ->
                val incoming = File(f.parentFile, f.name + ".incoming").apply { writeText("REPLACEMENT") }
                assertTrue(incoming.renameTo(f))
            }, "REPLACEMENT"),
            Case("edited", { f ->
                val stamp = f.lastModified()
                f.writeText("EXTERNAL")
                f.setLastModified(stamp)
            }, "EXTERNAL"),
            Case("deleted", { assertTrue(it.delete()) }, null),
            Case("new parent", { f ->
                val dir = f.parentFile!!
                assertTrue(dir.renameTo(File(dir.parentFile, dir.name + "-moved")))
                assertTrue(dir.mkdirs())
                File(dir, f.name).writeText("NEW PARENT")
            }, "NEW PARENT")
        ).forEach { case ->
            val dir = File(workDir, "stage-${case.label.replace(' ', '-')}").apply { mkdirs() }
            val file = File(dir, "doc.txt").apply { writeText("baseline") }
            val uri = providerUri(ExternalDocumentTestProvider.MODE_FILE, file)
            grantToApp(uri)
            var stagedSeen: File? = null
            val backend = trustedTestProviderBackend(
                CountingHooks(beforeCommit = { staged ->
                    stagedSeen = staged
                    assertEquals("baseline-replacement", staged.readText())
                    case.act(file)
                })
            )
            val doc = load(backend, readOnlyLaunch(uri))
            assertEquals(case.label, TextAccessMode.LOCAL_WRITABLE, doc.accessMode)
            val result = save(backend, doc.source, "baseline-replacement")
            assertEquals(case.label, saveError(R.string.data_text_save_changed), result.exceptionOrNull()?.message)
            assertNotNull(case.label, stagedSeen)
            if (case.expectText == null) {
                assertFalse("${case.label}: the save recreated the removed file", file.exists())
            } else {
                assertEquals(case.label, case.expectText, file.readText())
            }
            noTempFiles(dir)
        }
    }


    @Test
    fun failureAfterWritingAsksForReopenAndKeepsTheBindingBlocked() {
        assumeIndexedMediaStoreEditing()
        val file = File(workDir, "post-write.txt").apply { writeText("before") }
        val uri = indexedDocument(file)
        grantToApp(uri)
        var fail = true
        val backend = trustedTestProviderBackend(
            CountingHooks(afterWrite = { if (fail) throw IOException("injected failure after writing") })
        )
        val doc = load(backend, readOnlyLaunch(uri))
        val first = save(backend, doc.source, "written but unverified")
        assertEquals(saveError(R.string.data_text_save_unverified), first.exceptionOrNull()?.message)
        fail = false
        val second = save(backend, doc.source, "second attempt")
        assertEquals(saveError(R.string.data_text_save_reopen), second.exceptionOrNull()?.message)
        assertEquals("written but unverified", file.readText())
        val reopened = load(backend, readOnlyLaunch(uri))
        assertEquals("written but unverified", String(reopened.bytes))
        assertTrue(save(backend, reopened.source, "after reopen").isSuccess)
        assertEquals("after reopen", file.readText())
    }


    @Test
    fun pathRouteNeedsASupportedProviderThatStaysTheSame() {
        val file = File(workDir, "continuity.txt").apply { writeText("continuity") }
        val uri = providerUri(ExternalDocumentTestProvider.MODE_FILE, file)
        grantToApp(uri)
        var supported = true
        val backend = KArchiverTextBackend(context, { supported && it.packageName == testPackage }, ExternalEditHooks.NONE)
        val doc = load(backend, readOnlyLaunch(uri))
        assertEquals(TextAccessMode.LOCAL_WRITABLE, doc.accessMode)
        supported = false
        val result = save(backend, doc.source, "after the provider lost support")
        assertEquals(saveError(R.string.data_text_save_no_access), result.exceptionOrNull()?.message)
        assertEquals("continuity", file.readText())
        assertEquals(TextAccessMode.SAF_READ_ONLY, load(backend, readOnlyLaunch(uri)).accessMode)
    }

    @Test
    fun sharedStorageSnapshotFromAnUnsupportedProviderStaysReadOnly() {
        val file = File(workDir, "snap.txt").apply { writeText("original") }
        val uri = providerUri(ExternalDocumentTestProvider.MODE_SHARED_SNAPSHOT, file)
        grantToApp(uri)
        val backend = KArchiverTextBackend(context)
        val doc = load(backend, readOnlyLaunch(uri, "snap.txt"))
        assertEquals(TextAccessMode.SAF_READ_ONLY, doc.accessMode)
        assertTrue(save(backend, doc.source, "edit").isFailure)
        assertEquals("original", file.readText())
        assertEquals("original", File(workDir, "snapshot-snap.txt").readText())
    }

    @Test
    fun sameNameInAnotherDirectoryIsNeverWritten() {
        val a = File(workDir, "a").apply { mkdirs() }.let { File(it, "same.txt").apply { writeText("in a") } }
        val b = File(workDir, "b").apply { mkdirs() }.let { File(it, "same.txt").apply { writeText("in b") } }
        val uri = providerUri(ExternalDocumentTestProvider.MODE_FILE, a, displayName = "same.txt")
        grantToApp(uri)
        val backend = trustedTestProviderBackend()
        val doc = load(backend, readOnlyLaunch(uri, "same.txt"))
        assertEquals(TextAccessMode.LOCAL_WRITABLE, doc.accessMode)
        assertTrue(save(backend, doc.source, "saved to a").isSuccess)
        assertEquals("saved to a", a.readText())
        assertEquals("in b", b.readText())
        assertEquals(TextAccessMode.SAF_READ_ONLY, load(KArchiverTextBackend(context), readOnlyLaunch(uri)).accessMode)
    }


    @Test
    fun testProviderRefusesPathsOutsideItsFixtures() {
        val outside = listOf(
            File(context.filesDir, "private.txt").apply { writeText("app private") },
            File(workDir.parentFile, "not-a-fixture-${UUID.randomUUID()}.txt").apply { writeText("other") }.also { extraCleanup += it },
            File(workDir, "../../Download/x.txt")
        )
        outside.forEach { f ->
            val uri = ExternalDocumentTestProvider.buildUri("$testPackage.externaldocs", ExternalDocumentTestProvider.MODE_FILE, f, null)
            assertTrue(f.path, runCatching {
                InstrumentationRegistry.getInstrumentation().context.contentResolver.openFileDescriptor(uri, "r")?.close()
            }.isFailure)
        }
        File(context.filesDir, "private.txt").delete()
    }


    private fun liveTextActivityInTask(taskId: Int): KArchiverTextActivity? =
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

    private fun frontEditorText(): String? =
        compose.onAllNodes(hasSetTextAction()).fetchSemanticsNodes()
            .singleOrNull()?.config?.getOrNull(SemanticsProperties.EditableText)?.text

    private fun rotateAndRecreate(taskId: Int) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val activity = requireNotNull(liveTextActivityInTask(taskId))
        instrumentation.runOnMainSync { activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
        instrumentation.waitForIdleSync()
        instrumentation.runOnMainSync { activity.recreate() }
        instrumentation.waitForIdleSync()
        waitFor { liveTextActivityInTask(taskId).let { it != null && it !== activity } }
        bringToFront(taskId)
    }

    @Test
    fun twoLiveWindowsOfOneDocumentCannotSaveOverEachOther() {
        assumeIndexedMediaStoreEditing()
        val saveDesc = context.getString(com.kerneldroid.karchiver.text.R.string.kt_save)
        val file = File(workDir, "two-windows.txt").apply { writeText("shared baseline") }
        val uri = indexedDocument(file)
        launchThroughChooserLikeIntent(uri, "text/plain")
        waitForText("shared baseline")
        val first = textActivities().single().taskId
        compose.onNode(hasSetTextAction()).performTextReplacement("draft from window one")
        context.startActivity(
            launcherIntent(uri, Intent.ACTION_VIEW, ExternalDocumentLaunchActivity.GRANT_READ)
                .putExtra(ExternalDocumentLaunchActivity.EXTRA_MIME, "text/plain")
                .putExtra(ExternalDocumentLaunchActivity.EXTRA_TARGET_CLASS, ExternalDocumentLaunchActivity.TEXT_ALIAS)
                .putExtra(
                    ExternalDocumentLaunchActivity.EXTRA_LAUNCH_FLAGS,
                    Intent.FLAG_ACTIVITY_MULTIPLE_TASK or Intent.FLAG_ACTIVITY_NEW_DOCUMENT
                )
        )
        waitFor { textActivities().any { it.taskId != first && !it.isFinishing } }
        val second = textActivities().first { it.taskId != first }.taskId
        bringToFront(second)
        compose.waitUntil(15_000) { frontEditorText() == "draft from window one" }

        compose.onNode(hasSetTextAction()).performTextReplacement("edit from window two")

        bringToFront(first)
        compose.waitUntil(15_000) { frontEditorText() == "draft from window one" }
        editAndSave("edit from window one")
        rotateAndRecreate(first)
        waitFor { file.readText() == "edit from window one" }
        compose.waitUntil(15_000) { frontEditorText() == "edit from window one" }
        rotateAndRecreate(second)
        compose.waitUntil(15_000) { frontEditorText() == "edit from window two" }

        compose.onNodeWithContentDescription(saveDesc).performClick()
        val staleId = context.resources.getIdentifier("kt_save_stale_view", "string", context.packageName)
        val staleShown = staleId != 0 && runCatching { waitForText(context.getString(staleId).take(40)) }.isSuccess
        Thread.sleep(1_500)
        android.util.Log.i(
            "ExternalTextEditing",
            "two windows: file='${file.readText()}' staleShown=$staleShown texts=" +
                compose.onAllNodes(androidx.compose.ui.test.hasText("", substring = true), useUnmergedTree = true)
                    .fetchSemanticsNodes().mapNotNull { it.config.getOrNull(SemanticsProperties.Text)?.joinToString() }
        )
        assertEquals("a window with an outdated baseline overwrote the other window's save", "edit from window one", file.readText())
        assertEquals("the refused window lost its unsaved edits", "edit from window two", frontEditorText())
        assertTrue("the stale-window message was not shown", staleShown)

        bringToFront(first)
        compose.waitUntil(15_000) { frontEditorText() == "edit from window one" }
        editAndSave("second save from window one")
        waitFor { file.readText() == "second save from window one" }
        listOf(first, second).forEach { task ->
            liveTextActivityInTask(task)?.let { a ->
                InstrumentationRegistry.getInstrumentation().runOnMainSync {
                    a.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                }
            }
        }
    }
}
