package com.kerneldroid.karchiver.data.storage

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsProvider
import com.kerneldroid.karchiver.data.TransferLengthException
import java.io.File
import java.io.FileNotFoundException
import java.nio.file.FileAlreadyExistsException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

/** No external storage: the test owns every document and simulates provider replies. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35, 37], application = Application::class)
class SafWorkflowUiTest {
    @get:Rule val temp = TemporaryFolder()
    private val authority = "example.fixture.karchiver.documents"
    private val context get() = RuntimeEnvironment.getApplication()
    private val tree get() = DocumentsContract.buildTreeDocumentUri(authority, "root")
    private lateinit var provider: FixtureDocuments
    private lateinit var root: File
    private lateinit var local: File

    @Before
    fun setup() {
        root = temp.newFolder("remote")
        local = temp.newFolder("local")
        provider = FixtureDocuments(root)
        val info = ProviderInfo().apply {
            authority = this@SafWorkflowUiTest.authority
            exported = true
            grantUriPermissions = true
            readPermission = "android.permission.MANAGE_DOCUMENTS"
            writePermission = readPermission
        }
        provider.attachInfo(context, info)
        val adapter = QueryAdapter(provider).also { it.attachInfo(context, info) }
        ShadowContentResolver.registerProviderInternal(authority, adapter)
    }

    @Test
    fun providerFixtureCanRoundTripDocumentsWithoutTheApp() {
        val source = File(root, "original.txt").apply { writeText("one") }
        val resolver = context.contentResolver
        val parentUri = DocumentsContract.buildDocumentUriUsingTree(tree, "root")
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, "root")
        val child = DocumentsContract.buildDocumentUriUsingTree(tree, "root/original.txt")
        val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME)
        resolver.query(children, columns, null, null, null)!!.use {
            assertTrue(it.moveToFirst())
            assertEquals(source.name, it.getString(1))
        }
        val read = resolver.openInputStream(child)!!.bufferedReader().use { it.readText() }
        assertEquals("one", read)
        val created = requireNotNull(DocumentsContract.createDocument(resolver, parentUri, "text/plain", "new.txt"))
        resolver.openOutputStream(created, "w")!!.use { it.write("two".toByteArray()) }
        assertEquals("two", File(root, "new.txt").readText())
        val renamed = requireNotNull(DocumentsContract.renameDocument(resolver, created, "saved.txt"))
        assertTrue(DocumentsContract.deleteDocument(resolver, renamed))
        assertEquals(listOf("original.txt"), root.list()!!.toList())
    }

    private suspend fun publish(source: File): Boolean =
        SafFs.copyIn(context, tree, "", source, replaceExisting = true, mergeDirectories = true)

    @Test
    fun extractionMergesFoldersButDoesNotDiscardUnrelatedChildren() = runBlocking {
        val folder = File(root, "album").apply { mkdir() }
        File(folder, "keep.jpg").writeText("photo")
        val old = File(folder, "readme.txt").apply { writeText("old") }
        val newer = File(local, "album").apply { mkdir() }
        File(newer, old.name).writeText("new")
        assertTrue(publish(newer))
        assertEquals("new", old.readText())
        assertEquals("photo", File(folder, "keep.jpg").readText())
        assertEquals(setOf("keep.jpg", "readme.txt"), folder.list()!!.toSet())
    }

    @Test
    fun providerRejectingLastRenameRestoresExistingFile() = runBlocking {
        val target = File(root, "report.txt").apply { writeText("old") }
        val source = File(local, "report.txt").apply { writeText("new") }
        provider.rejectFinalRename = true
        assertFalse(publish(source))
        assertEquals(3, provider.renameAttempts) // original to backup, failed publish, restore
        assertEquals("old", target.readText())
        assertEquals(listOf("report.txt"), root.list()!!.toList())
    }

    @Test
    fun shortReadPreservesOldLocalDestination() = runBlocking {
        File(root, "record.txt").writeText("sample")
        val old = File(local, "record.txt").apply { writeText("old") }
        provider.sizeDelta = 1L
        val result = runCatching { SafFs.copyOut(context, tree, "record.txt", old) }
        assertTrue(result.exceptionOrNull() is TransferLengthException)
        assertEquals("old", old.readText())
        assertEquals(listOf("record.txt"), local.list()!!.toList())
    }

    @Test
    fun unknownProviderSizeStillCopiesTheWholeFile() = runBlocking {
        File(root, "record.txt").writeText("sample")
        val copy = File(local, "record.txt")
        provider.sizeDelta = null
        assertTrue(SafFs.copyOut(context, tree, "record.txt", copy))
        assertEquals("sample", copy.readText())
    }

    @Test
    fun loadingCursorIsNotAnEmptyDestination() = runBlocking {
        provider.loading = true
        assertNull(SafFs.listEntries(context, tree, ""))
        val source = File(local, "report.txt").apply { writeText("new") }
        assertFalse(publish(source))
        assertTrue(root.list()!!.isEmpty())
    }

    @Test
    fun conflictRefusalLeavesTheVisibleOriginal() = runBlocking {
        val old = File(root, "record.txt").apply { writeText("old") }
        val source = File(local, "record.txt").apply { writeText("new") }
        val result = runCatching { SafFs.copyIn(context, tree, "", source, replaceExisting = false) }
        assertTrue(result.exceptionOrNull() is FileAlreadyExistsException)
        assertEquals("old", old.readText())
    }

    @Test
    fun cancelledWriterLeavesNoPartialDocumentAndKeepsTheOriginal() = runBlocking {
        val target = File(root, "report.txt").apply { writeText("old") }
        val source = File(local, "report.txt").apply { writeText("x".repeat(140_000)) }
        val result = runCatching {
            SafFs.copyIn(context, tree, "", source, isCancelled = {
                root.listFiles()!!.any { it.name.endsWith("-part") && it.length() > 0L }
            })
        }
        assertTrue(result.exceptionOrNull() is CancellationException)
        assertEquals("old", target.readText())
        assertEquals(listOf("report.txt"), root.list()!!.toList())
    }

    @Test
    fun mismatchedProviderLengthPreventsPublishingTheTemporaryDocument() = runBlocking {
        val target = File(root, "report.txt").apply { writeText("old") }
        val source = File(local, "report.txt").apply { writeText("new") }
        provider.sizeDelta = -1
        val result = runCatching { publish(source) }
        assertTrue(result.exceptionOrNull() is TransferLengthException)
        assertEquals(0, provider.renameAttempts)
        assertEquals("old", target.readText())
        assertEquals(listOf("report.txt"), root.list()!!.toList())
    }

    @Test
    fun providerErrorDoesNotAuthorizeCreatingAReplacement() = runBlocking {
        File(root, "notes.txt").writeText("keep")
        provider.error = true
        assertNull(SafFs.listEntries(context, tree, ""))
        assertFalse(publish(File(local, "new.txt").apply { writeText("never") }))
        assertEquals(listOf("notes.txt"), root.list()!!.toList())
    }

    @Test
    fun ambiguousDisplayNamesCannotPickAnArbitraryDocumentForReplacement() = runBlocking {
        val target = File(root, "report.txt").apply { writeText("old") }
        val other = File(root, "alias").apply { writeText("other") }
        provider.displayAlias = target.name
        assertNull(SafFs.listEntries(context, tree, ""))
        assertFalse(publish(File(local, target.name).apply { writeText("new") }))
        assertEquals(0, provider.renameAttempts)
        assertEquals("old", target.readText())
        assertEquals("other", other.readText())
    }

    @Test
    fun skipMergesWithExistingFolderButNeverOverwritesAFileThatArrivedLate() = runBlocking {
        val target = File(root, "folder").apply { mkdir() }
        val existing = File(target, "old.txt").apply { writeText("old") }
        val folder = File(local, "folder").apply { mkdir() }
        val newFile = File(folder, "new.txt").apply { writeText("new") }
        assertTrue(SafFs.copyIn(context, tree, "", folder, replaceExisting = false, mergeDirectories = true))
        assertEquals("new", File(target, newFile.name).readText())
        assertEquals("old", existing.readText())
        newFile.writeText("not approved")
        val result = runCatching {
            SafFs.copyIn(context, tree, "", folder, replaceExisting = false, mergeDirectories = true)
        }
        assertTrue(result.exceptionOrNull() is FileAlreadyExistsException)
        assertEquals("new", File(target, newFile.name).readText())
        assertEquals("old", existing.readText())
    }

    // Robolectric's resolver calls the pre-O overload that DocumentsProvider rejects.
    // Forward just this query to its modern overload; keep document operations real.
    private class QueryAdapter(private val documents: FixtureDocuments) : ContentProvider() {
        override fun onCreate() = true
        override fun query(
            uri: Uri, projection: Array<out String>?, selection: String?,
            selectionArgs: Array<out String>?, sortOrder: String?,
        ) = documents.query(uri, projection, Bundle.EMPTY, null)
        override fun getType(uri: Uri) = documents.getType(uri)
        override fun openFile(uri: Uri, mode: String) = documents.openFile(uri, mode)
        override fun call(method: String, arg: String?, extras: Bundle?) = documents.call(method, arg, extras)
        override fun insert(uri: Uri, values: ContentValues?) = error("unused")
        override fun update(uri: Uri, values: ContentValues?, where: String?, args: Array<out String>?) = error("unused")
        override fun delete(uri: Uri, where: String?, args: Array<out String>?) = error("unused")
    }

    private class FixtureDocuments(val root: File) : DocumentsProvider() {
        var rejectFinalRename = false
        var sizeDelta: Long? = 0L
        var loading = false
        var error = false
        var renameAttempts = 0
        var displayAlias: String? = null
        override fun onCreate() = true
        override fun queryRoots(projection: Array<out String>?): Cursor = MatrixCursor(arrayOf("root_id"))
        private fun file(id: String): File = if (id == "root") root else {
            require(id.startsWith("root/"))
            File(root, id.removePrefix("root/")).also { require(it.canonicalFile.toPath().startsWith(root.canonicalFile.toPath())) }
        }
        private fun id(file: File): String =
            if (file == root) "root" else "root/" + file.relativeTo(root).invariantSeparatorsPath
        override fun isChildDocument(parentDocumentId: String, documentId: String) =
            documentId.startsWith(parentDocumentId + "/")
        private fun row(cursor: MatrixCursor, doc: File) {
            val builder = cursor.newRow()
            for (column in cursor.columnNames) {
                builder.add(when (column) {
                    Document.COLUMN_DOCUMENT_ID -> id(doc)
                    Document.COLUMN_DISPLAY_NAME -> if (doc.name == "alias") displayAlias ?: doc.name else doc.name
                    Document.COLUMN_MIME_TYPE -> if (doc.isDirectory) Document.MIME_TYPE_DIR else "text/plain"
                    Document.COLUMN_SIZE -> sizeDelta?.let { doc.length() + it }
                    Document.COLUMN_LAST_MODIFIED -> doc.lastModified()
                    else -> null
                })
            }
        }
        override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor =
            MatrixCursor(projection ?: arrayOf(Document.COLUMN_DOCUMENT_ID)).also {
                val doc = file(documentId)
                if (!doc.exists()) throw FileNotFoundException(documentId)
                row(it, doc)
            }
        override fun queryChildDocuments(
            parentDocumentId: String, projection: Array<out String>?, sortOrder: String?
        ): Cursor = MatrixCursor(projection ?: arrayOf(Document.COLUMN_DOCUMENT_ID)).also { cursor ->
            if (loading) cursor.extras = Bundle().apply { putBoolean(DocumentsContract.EXTRA_LOADING, true) }
            else if (error) cursor.extras = Bundle().apply { putString(DocumentsContract.EXTRA_ERROR, "Unavailable") }
            else file(parentDocumentId).listFiles()!!.forEach { row(cursor, it) }
        }
        override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
            val target = File(file(parentDocumentId), displayName)
            check(if (mimeType == Document.MIME_TYPE_DIR) target.mkdir() else target.createNewFile())
            return id(target)
        }
        override fun deleteDocument(documentId: String) { check(file(documentId).deleteRecursively()) }
        override fun renameDocument(documentId: String, displayName: String): String {
            renameAttempts++
            val before = file(documentId)
            if (rejectFinalRename && before.name.endsWith("-part")) throw FileNotFoundException("rename refused")
            val after = File(before.parentFile, displayName)
            check(!after.exists() && before.renameTo(after))
            return id(after)
        }
        override fun openDocument(
            documentId: String, mode: String, signal: CancellationSignal?
        ): ParcelFileDescriptor = ParcelFileDescriptor.open(file(documentId), ParcelFileDescriptor.parseMode(mode))
    }
}
