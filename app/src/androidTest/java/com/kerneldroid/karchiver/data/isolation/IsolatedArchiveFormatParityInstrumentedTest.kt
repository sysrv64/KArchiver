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
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Real archive fixtures; this suite intentionally requires an enabled worker
 * and a device. It is not a mocked renderer/parser test. */
@RunWith(AndroidJUnit4::class)
class IsolatedArchiveFormatParityInstrumentedTest {
    private fun fixtureRoot(): File {
        assumeTrue(Build.VERSION.SDK_INT >= 29 && BuildConfig.ISOLATED_ZIP_INSPECTION)
        val context = ApplicationProvider.getApplicationContext<Context>()
        IsolatedZipInspector.attach(context)
        assertTrue(RustBridge.isLoaded())
        return File(context.cacheDir, "isolated-parity-" + UUID.randomUUID()).apply { check(mkdir()) }
    }

    @Test fun allSingleFileFormatFamiliesMatchTheExistingCatalog() = runBlocking {
        val root = fixtureRoot()
        try {
            val input = File(root, "fixture β.txt").apply { writeText("archive inspection fixture") }
            val repository = FileSystemRepository()
            val extensions = listOf("zip", "7z", "rar", "tar", "tar.gz", "tar.bz2", "tar.xz",
                "tar.zst", "tar.lz4", "gz", "bz2", "xz", "zst", "lz4")
            for ((i, extension) in extensions.withIndex()) {
                val archive = File(root, "sample.$extension")
                assertEquals(extension, RustBridge.CODE_OK,
                    RustBridge.compress(6200L + i, arrayOf(input.absolutePath), archive.absolutePath, 3))
                val before = archive.readBytes()
                val expected = parsePreviewJson(RustBridge.listArchiveDetailed(archive.absolutePath))
                val actual = repository.previewArchive(archive).getOrThrow()
                assertEquals(extension, expected, actual)
                val destination = File(root, "out-$extension")
                repository.extract(archive, destination).getOrThrow()
                assertArrayEquals(extension, input.readBytes(), File(destination, actual.entries.single().name).readBytes())
                assertArrayEquals(extension, before, archive.readBytes())
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun headerEncryptedRarUsesTheSamePasswordContract() = runBlocking {
        val root = fixtureRoot()
        val password = "fixture пароль 🔑".toCharArray()
        val encoded = "fixture пароль 🔑".toByteArray()
        val wrong = "wrong fixture".toCharArray()
        try {
            val input = File(root, "file.txt").apply { writeText("private fixture") }
            val archive = File(root, "fixture.rar")
            assertEquals(RustBridge.CODE_OK, RustBridge.compressWithPasswordOptions(
                6301L, arrayOf(input.absolutePath), archive.absolutePath, 3, encoded, true
            ))
            val before = archive.readBytes()
            val repo = FileSystemRepository()
            val required = repo.previewArchive(archive).exceptionOrNull()
            assertEquals(ArchiveInspectionStatus.PASSWORD_REQUIRED, (required as? IsolatedInspectionException)?.status)
            val failed = repo.previewArchive(archive, passwordChars = wrong).exceptionOrNull()
            assertEquals(ArchiveInspectionStatus.WRONG_PASSWORD, (failed as? IsolatedInspectionException)?.status)
            val expected = parsePreviewJson(RustBridge.listArchiveDetailedWithPassword(archive.absolutePath, encoded))
            assertEquals(expected, repo.previewArchive(archive, passwordChars = password).getOrThrow())
            assertArrayEquals(before, archive.readBytes())
        } finally {
            password.fill('\u0000')
            encoded.fill(0)
            wrong.fill('\u0000')
            root.deleteRecursively()
        }
    }
}
