package com.kerneldroid.karchiver

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.Process
import android.provider.DocumentsContract
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kerneldroid.karchiver.data.elevation.IPrivilegedFS
import com.kerneldroid.karchiver.data.elevation.PrivilegedFSService
import com.kerneldroid.karchiver.data.storage.SafFs
import com.kerneldroid.karchiver.data.storage.SafGrants
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StorageProviderInstrumentedTest {
    @Test
    fun realExternalDocumentsProviderRoundTrip() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assumeTrue(android.os.Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager())
        val name = "KArchiverSafTest-${UUID.randomUUID()}"
        val root = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), name)
        val local = File(context.cacheDir, name)
        assertTrue(root.mkdirs())
        assertTrue(local.mkdirs())
        val tree = DocumentsContract.buildTreeDocumentUri(
            SafGrants.EXTERNAL_STORAGE_AUTHORITY, "primary:Download/$name"
        )
        val automation = instrumentation.uiAutomation
        automation.adoptShellPermissionIdentity("android.permission.MANAGE_DOCUMENTS")
        try {
            val probeUri = DocumentsContract.buildDocumentUriUsingTree(tree, "primary:Download/$name")
            val hasExternalSafAccess = try {
                context.contentResolver.query(
                    probeUri,
                    arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID),
                    null,
                    null,
                    null
                )?.use { true } ?: false
            } catch (_: SecurityException) {
                false
            }
            assumeTrue("ExternalStorageProvider requires MANAGE_DOCUMENTS or persisted SAF grant", hasExternalSafAccess)
            val source = File(local, "source.txt").apply { writeText("original") }
            assertTrue(SafFs.makeDirs(context, tree, "nested"))
            assertTrue(SafFs.createFile(context, tree, "nested", "empty.txt"))
            assertTrue(SafFs.copyIn(context, tree, "nested", source, "copy.txt"))
            assertEquals("original", File(root, "nested/copy.txt").readText())
            source.writeText("replacement")
            assertTrue(SafFs.copyIn(context, tree, "nested", source, "copy.txt"))
            assertEquals("replacement", File(root, "nested/copy.txt").readText())
            val conflict = runCatching {
                SafFs.copyIn(context, tree, "nested", source, "copy.txt", replaceExisting = false)
            }
            assertTrue(conflict.exceptionOrNull() is java.nio.file.FileAlreadyExistsException)
            var checks = 0
            val cancelled = runCatching {
                SafFs.copyIn(context, tree, "nested", source, "copy.txt", isCancelled = { ++checks >= 4 })
            }
            assertTrue(cancelled.exceptionOrNull() is kotlinx.coroutines.CancellationException)
            assertEquals(setOf("empty.txt", "copy.txt"), File(root, "nested").list()!!.toSet())
            assertEquals("replacement", File(root, "nested/copy.txt").readText())
            val pfd = requireNotNull(SafFs.openReadPfd(context, tree, "nested/copy.txt"))
            assertEquals("replacement", ParcelFileDescriptor.AutoCloseInputStream(pfd).bufferedReader().use { it.readText() })
            assertTrue(SafFs.rename(context, tree, "nested/copy.txt", "renamed.txt"))
            val out = File(local, "out")
            assertTrue(SafFs.copyOut(context, tree, "nested", out))
            assertEquals("replacement", File(out, "renamed.txt").readText())
            assertTrue(File(out, "empty.txt").isFile)
            val dir = File(local, "directory").apply { mkdir() }
            assertFalse(SafFs.copyIn(context, tree, "nested", dir, "renamed.txt"))
            assertEquals("replacement", File(root, "nested/renamed.txt").readText())
            assertFalse(SafFs.deleteRecursively(context, tree, "."))
            assertFalse(SafFs.copyIn(context, tree, "", source, "../outside"))
            assertTrue(SafFs.deleteRecursively(context, tree, "nested"))
            assertEquals(emptyList<SafFs.SafEntry>(), SafFs.listEntries(context, tree, ""))
        } finally {
            automation.dropShellPermissionIdentity()
            root.deleteRecursively()
            local.deleteRecursively()
        }
    }

    @Test
    fun privilegedServiceFileContractOnAppPrivateFixture() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(context.cacheDir, "pfs-${UUID.randomUUID()}")
        // Exercise the same public Context constructor used by both managers.
        val service = PrivilegedFSService::class.java.getConstructor(Context::class.java).newInstance(context)
        val fs = IPrivilegedFS.Stub.asInterface(service.asBinder())
        try {
            assertEquals(Process.myUid(), fs.serviceUid())
            assertEquals(0, fs.makeDirs(root.absolutePath))
            val original = File(root, "original.txt")
            val created = requireNotNull(fs.openFile(original.absolutePath, PrivilegedFSService.OPEN_MODE_CREATE_EXCLUSIVE))
            ParcelFileDescriptor.AutoCloseOutputStream(created).use { it.write("payload".toByteArray()) }
            assertNull(fs.openFile(original.absolutePath, PrivilegedFSService.OPEN_MODE_CREATE_EXCLUSIVE))
            val copied = File(root, "copied.txt")
            assertEquals(0, fs.copyPath(original.absolutePath, copied.absolutePath))
            assertEquals("payload", copied.readText())
            val renamed = File(root, "renamed.txt")
            assertEquals(0, fs.renamePath(copied.absolutePath, renamed.absolutePath))
            assertEquals(0, fs.setMode(renamed.absolutePath, 0x180))
            assertEquals(0, fs.setLastModified(renamed.absolutePath, 1_700_000_000_000L))
            assertEquals(2, fs.listDirPaged(root.absolutePath, 0, 20)?.size)
            assertNotNull(fs.statPath(renamed.absolutePath))
            assertEquals(2, fs.openDirectory(root.absolutePath, true)?.nextPage()?.size)
            val read = requireNotNull(fs.openFile(renamed.absolutePath, PrivilegedFSService.OPEN_MODE_READ))
            assertEquals("payload", ParcelFileDescriptor.AutoCloseInputStream(read).bufferedReader().use { it.readText() })
            assertEquals(0, fs.deleteAll(listOf(renamed.absolutePath, original.absolutePath)))
            assertEquals(emptyList<String>(), fs.listDir(root.absolutePath))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun privilegedServiceRejectsMissingOrDifferentOwnerWithoutChangingAppPrivateFixture() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(context.cacheDir, "pfs-denied-${UUID.randomUUID()}").apply { mkdir() }
        val file = File(root, "original.txt").apply { writeText("unchanged") }
        val target = File(root, "not-created")
        val mismatchedContext = object : ContextWrapper(context) {
            override fun getApplicationInfo(): ApplicationInfo = ApplicationInfo(context.applicationInfo).apply {
                uid = context.applicationInfo.uid + 1
            }
        }
        try {
            val services = listOf(
                PrivilegedFSService::class.java.getConstructor().newInstance(),
                PrivilegedFSService(mismatchedContext)
            )
            for (service in services) {
                val fs = IPrivilegedFS.Stub.asInterface(service.asBinder())
                assertEquals(PrivilegedFSService.SERVICE_UID_UNAUTHORIZED, fs.serviceUid())
                assertNull(fs.statPath(file.absolutePath))
                assertNull(fs.listDir(root.absolutePath))
                assertNull(fs.listDirPaged(root.absolutePath, 0, 20))
                assertNull(fs.openDirectory(root.absolutePath, true))
                assertNull(fs.openMeasurementDirectory(root.absolutePath))
                assertNull(fs.observeSpaceDirectory(root.absolutePath, Process.myUid()))
                assertNull(fs.openLowSpaceSource(file.absolutePath, Process.myUid(), false))
                assertNull(fs.openFile(file.absolutePath, PrivilegedFSService.OPEN_MODE_READ))
                assertNull(fs.openFile(file.absolutePath, PrivilegedFSService.OPEN_MODE_PREVIEW_READ))
                assertNull(fs.openFile(file.absolutePath, PrivilegedFSService.OPEN_MODE_WRITE_TRUNCATE))
                assertNull(fs.openFile(target.absolutePath, PrivilegedFSService.OPEN_MODE_CREATE_EXCLUSIVE))
                assertNotEquals(0, fs.makeDirs(target.absolutePath))
                assertNotEquals(0, fs.copyPath(file.absolutePath, target.absolutePath))
                assertNotEquals(0, fs.renamePath(file.absolutePath, target.absolutePath))
                assertNotEquals(0, fs.replacePath(file.absolutePath, target.absolutePath))
                assertNotEquals(0, fs.setMode(file.absolutePath, 0x180))
                assertNotEquals(0, fs.setLastModified(file.absolutePath, 1_700_000_000_000L))
                assertNotEquals(0, fs.deleteAll(listOf(file.absolutePath)))
                // A denied lifecycle request must return without stopping this process.
                fs.destroy()
                assertEquals("unchanged", file.readText())
                assertFalse(target.exists())
            }
        } finally {
            root.deleteRecursively()
        }
    }
}
