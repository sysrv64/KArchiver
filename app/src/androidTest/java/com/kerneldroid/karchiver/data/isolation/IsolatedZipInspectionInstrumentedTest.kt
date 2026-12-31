package com.kerneldroid.karchiver.data.isolation

import android.content.Context
import android.os.Build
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
            val isolated = IsolatedZipInspector.tryInspect(archive)
            // tryInspect checks the transferred response's worker UID differs from
            // the caller, and the worker refuses requests unless Process.isIsolated().
            assertNotNull(isolated)
            assertEquals(expected, isolated)
            assertArrayEquals(before, archive.readBytes())
            assertEquals(expected, FileSystemRepository().previewArchive(archive).getOrThrow())
            // Repeated calls start a new isolated worker, not a shared persistent session.
            assertEquals(expected, IsolatedZipInspector.tryInspect(archive))
            val splitMarker = File(dir, "sample.z01").apply { writeText("synthetic split marker") }
            assertNull(IsolatedZipInspector.tryInspect(archive))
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
        } finally {
            dir.deleteRecursively()
        }
    }
}
