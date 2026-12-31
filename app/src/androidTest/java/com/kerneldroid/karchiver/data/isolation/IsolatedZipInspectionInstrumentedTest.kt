package com.kerneldroid.karchiver.data.isolation

import android.content.Context
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.Os
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kerneldroid.karchiver.BuildConfig
import com.kerneldroid.karchiver.data.FileSystemRepository
import com.kerneldroid.karchiver.data.RustBridge
import com.kerneldroid.karchiver.data.parsePreviewJson
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(AndroidJUnit4::class)
class IsolatedZipInspectionInstrumentedTest {
    @Test
    fun ordinaryLocalZipParsesInIsolatedWorker() = runBlocking {
        assumeTrue(Build.VERSION.SDK_INT >= 29 && BuildConfig.ISOLATED_ZIP_INSPECTION)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dir = File(context.cacheDir, "isolated-fixture-" + UUID.randomUUID()).apply { mkdirs() }
        val archive = File(dir, "sample.zip")
        try {
            ZipOutputStream(archive.outputStream()).use {
                it.putNextEntry(ZipEntry("sample.txt"))
                it.write("synthetic fixture".toByteArray())
                it.closeEntry()
            }
            IsolatedZipInspector.attach(context)
            assertTrue(RustBridge.isLoaded())
            val before = archive.readBytes()
            val expected = parsePreviewJson(RustBridge.listArchiveDetailed(archive.absolutePath))
            val isolated = ParcelFileDescriptor.open(archive, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                val listing = IsolatedZipInspector.inspectDescriptor(fd, archive.name, null)
                // The client borrows, rather than consumes, this descriptor.
                assertEquals(archive.length(), Os.fstat(fd.fileDescriptor).st_size)
                listing
            }
            // The callback uses the actual worker Binder UID and the service
            // refuses work unless running in an OS-isolated process.
            assertNotNull(isolated)
            assertEquals(expected, isolated)
            assertArrayEquals(before, archive.readBytes())
            assertEquals(expected, FileSystemRepository().previewArchive(archive).getOrThrow())
            // Repeated calls start a new isolated worker, not a shared persistent session.
            assertEquals(expected, FileSystemRepository().previewArchive(archive).getOrThrow())
            val splitMarker = File(dir, "sample.z01").apply { writeText("synthetic split marker") }
            assertTrue(FileSystemRepository().previewArchive(archive).exceptionOrNull() is SecurityException)
            assertTrue(splitMarker.delete())

            // A plain malformed fixture with an intact classic end record is selected,
            // but the worker rejects its invalid central-directory signature.
            // The application must surface the selected-route failure, not retry it.
            val malformed = before.copyOf()
            val eocd = malformed.size - 22 // fixture has no ZIP comment
            val centralOffset = (0..3).sumOf { i ->
                (malformed[eocd + 16 + i].toInt() and 0xff) shl (8 * i)
            }
            malformed[centralOffset] = 0
            archive.writeBytes(malformed)
            val failure = FileSystemRepository().previewArchive(archive).exceptionOrNull()
            assertTrue(failure is IsolatedInspectionException)
            ParcelFileDescriptor.open(archive, ParcelFileDescriptor.MODE_READ_WRITE).use { fd ->
                val rejected = runCatching {
                    IsolatedZipInspector.inspectDescriptor(fd, archive.name, null)
                }.exceptionOrNull()
                assertEquals(ArchiveInspectionStatus.INVALID, (rejected as? IsolatedInspectionException)?.status)
                assertEquals(archive.length(), Os.fstat(fd.fileDescriptor).st_size)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun encryptedZipAndTarMetadataMatchNormalBackend() = runBlocking {
        assumeTrue(Build.VERSION.SDK_INT >= 29 && BuildConfig.ISOLATED_ZIP_INSPECTION)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dir = File(context.cacheDir, "isolated-formats-" + UUID.randomUUID()).apply { mkdirs() }
        val fixture = File(dir, "sample.txt").apply { writeText("synthetic content") }
        val password = "әлем-fixture".toCharArray()
        val encoded = "әлем-fixture".toByteArray()
        try {
            IsolatedZipInspector.attach(context)
            assertTrue(RustBridge.isLoaded())
            val zip = File(dir, "sample.zip")
            assertEquals(RustBridge.CODE_OK, RustBridge.compressWithPasswordOptions(
                52L, arrayOf(fixture.absolutePath), zip.absolutePath, 3, encoded, false))
            val expected = parsePreviewJson(RustBridge.listArchiveDetailedWithPassword(zip.absolutePath, encoded))
            val original = zip.readBytes()
            suspend fun inspect(file: File, supplied: CharArray? = null): com.kerneldroid.karchiver.data.PreviewListing =
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                    IsolatedZipInspector.inspectDescriptor(fd, file.name, supplied)
                }
            assertEquals(expected, inspect(zip, password))
            val wrong = "wrong fixture password".toCharArray()
            try {
                val rejected = runCatching { inspect(zip, wrong) }.exceptionOrNull()
                assertEquals(ArchiveInspectionStatus.WRONG_PASSWORD, (rejected as? IsolatedInspectionException)?.status)
            } finally {
                wrong.fill('\u0000')
            }
            assertArrayEquals(original, zip.readBytes())

            val seven = File(dir, "sample.7z")
            assertEquals(RustBridge.CODE_OK, RustBridge.compressWithPasswordOptions(
                53L, arrayOf(fixture.absolutePath), seven.absolutePath, 3, encoded, true))
            val required = runCatching { inspect(seven) }.exceptionOrNull()
            assertEquals(ArchiveInspectionStatus.PASSWORD_REQUIRED, (required as? IsolatedInspectionException)?.status)
            val sevenExpected = parsePreviewJson(RustBridge.listArchiveDetailedWithPassword(seven.absolutePath, encoded))
            assertEquals(sevenExpected, inspect(seven, password))

            val tar = File(dir, "sample.tar.gz")
            assertEquals(RustBridge.CODE_OK, RustBridge.compress(
                54L, arrayOf(fixture.absolutePath), tar.absolutePath, 3))
            assertEquals(parsePreviewJson(RustBridge.listArchiveDetailed(tar.absolutePath)), inspect(tar))
        } finally {
            password.fill('\u0000')
            encoded.fill(0)
            dir.deleteRecursively()
        }
    }
}
