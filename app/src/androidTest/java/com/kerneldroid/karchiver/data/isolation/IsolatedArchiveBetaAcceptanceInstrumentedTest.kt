package com.kerneldroid.karchiver.data.isolation

import android.content.Context
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kerneldroid.karchiver.BuildConfig
import com.kerneldroid.karchiver.data.FileSystemRepository
import com.kerneldroid.karchiver.data.RustBridge
import com.kerneldroid.karchiver.data.parsePreviewJson
import java.io.File
import java.security.MessageDigest
import java.util.Random
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Ordinary generated files only, in app-private storage. Requires a real Android worker. */
@RunWith(AndroidJUnit4::class)
class IsolatedArchiveBetaAcceptanceInstrumentedTest {
    private fun root(): File {
        assumeTrue(Build.VERSION.SDK_INT >= 29 && BuildConfig.ISOLATED_ZIP_INSPECTION)
        val context = ApplicationProvider.getApplicationContext<Context>()
        IsolatedZipInspector.attach(context)
        assertTrue("Native archive backend not available", RustBridge.isLoaded())
        return File(context.cacheDir, "inspection-beta-" + UUID.randomUUID()).apply { check(mkdir()) }
    }

    private fun digest(file: File): ByteArray {
        val sha = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                sha.update(buffer, 0, read)
            }
        }
        return sha.digest()
    }

    private fun assertUnchanged(archive: File, before: ByteArray, length: Long, modified: Long) {
        assertEquals("Source length", length, archive.length())
        assertEquals("Source modified time", modified, archive.lastModified())
        assertArrayEquals("Source SHA-256", before, digest(archive))
    }

    @Test fun nestedOrdinaryCatalogsMatchAndSourcesRemainUnchanged() = runBlocking {
        val root = root()
        try {
            val source = File(root, "fixture").apply { check(mkdir()) }
            val sub = File(source, "nested folder").apply { check(mkdir()) }
            File(source, "empty-dir").apply { check(mkdir()) }
            File(sub, "notes β.txt").writeText("normal archive preview fixture")
            File(sub, "empty.txt").writeBytes(ByteArray(0))
            File(source, "payload.bin").writeBytes(ByteArray(65_537).also(Random(6101L)::nextBytes))
            val repository = FileSystemRepository()
            val extensions = listOf("zip", "7z", "rar", "tar", "tar.gz", "tar.bz2", "tar.xz", "tar.zst", "tar.lz4")
            for ((index, ext) in extensions.withIndex()) {
                val archive = File(root, "sample.$ext")
                assertEquals(ext, RustBridge.CODE_OK,
                    RustBridge.compress(71_000L + index, arrayOf(source.absolutePath), archive.absolutePath, 3))
                val before = digest(archive)
                val length = archive.length()
                val modified = archive.lastModified()
                val expected = parsePreviewJson(RustBridge.listArchiveDetailed(archive.absolutePath))
                assertTrue("$ext missing expected fixture", expected.entries.any { it.name.endsWith("notes β.txt") && !it.isDir })
                val actual = withTimeout(35_000) { repository.previewArchive(archive).getOrThrow() }
                assertEquals(ext, expected, actual)
                assertUnchanged(archive, before, length, modified)
                assertEquals("Unexpected change on second open: $ext", actual,
                    withTimeout(35_000) { repository.previewArchive(archive).getOrThrow() })
                assertUnchanged(archive, before, length, modified)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun largeLegitimateCatalogReopensAfterClientCancellation() = runBlocking {
        val root = root()
        try {
            val archive = File(root, "large-library.zip")
            val count = 2_048
            val payload = ByteArray(2_048)
            val random = Random(6102L)
            ZipOutputStream(archive.outputStream()).use { zip ->
                repeat(count) { index ->
                    random.nextBytes(payload)
                    zip.putNextEntry(ZipEntry("documents/entry-${index.toString().padStart(4, '0')}.bin"))
                    zip.write(payload)
                    zip.closeEntry()
                }
            }
            val before = digest(archive)
            val length = archive.length()
            val modified = archive.lastModified()
            val expected = parsePreviewJson(RustBridge.listArchiveDetailed(archive.absolutePath))
            assertEquals(count, expected.entries.count { !it.isDir })
            val repository = FileSystemRepository()
            assertEquals(expected, withTimeout(35_000) { repository.previewArchive(archive).getOrThrow() })
            // An immediate cancellation models leaving a preview shortly after selecting it.
            // A fast device may finish a request before cancellation; try a bounded number
            // of normal requests, requiring one observed cancelled coroutine.
            var cancelled = false
            repeat(3) {
                if (!cancelled) {
                    val request = async(start = CoroutineStart.UNDISPATCHED) {
                        repository.previewArchive(archive).getOrThrow()
                    }
                    withTimeout(35_000) { request.cancelAndJoin() }
                    cancelled = request.isCancelled
                }
            }
            assertTrue("No client cancellation was observed", cancelled)
            assertUnchanged(archive, before, length, modified)
            assertEquals("Preview must reopen after cancellation", expected,
                withTimeout(35_000) { repository.previewArchive(archive).getOrThrow() })
            assertUnchanged(archive, before, length, modified)
        } finally {
            root.deleteRecursively()
        }
    }
}
