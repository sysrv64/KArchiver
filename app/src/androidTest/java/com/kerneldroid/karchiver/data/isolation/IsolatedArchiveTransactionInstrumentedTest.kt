package com.kerneldroid.karchiver.data.isolation

import android.content.Context
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kerneldroid.karchiver.BuildConfig
import com.kerneldroid.karchiver.data.FileSystemRepository
import com.kerneldroid.karchiver.data.RustBridge
import com.kerneldroid.karchiver.data.KArchiverTextBackend
import com.kerneldroid.karchiver.data.readArchiveMemberIsolated
import com.kerneldroid.karchiver.text.api.TextDocumentSource
import com.kerneldroid.karchiver.text.api.TextAccessMode
import java.security.MessageDigest
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.cancelAndJoin
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class IsolatedArchiveTransactionInstrumentedTest {
    private fun root(external: Boolean = false): File {
        assumeTrue(Build.VERSION.SDK_INT >= 29 && BuildConfig.ISOLATED_ZIP_INSPECTION)
        val context = ApplicationProvider.getApplicationContext<Context>()
        IsolatedZipInspector.attach(context)
        assertTrue("Native archive backend not available", RustBridge.isLoaded())
        val parent = if (external) checkNotNull(context.getExternalFilesDir(null)) else context.cacheDir
        return File(parent, "isolated-transaction-" + UUID.randomUUID()).apply { check(mkdir()) }
    }

    private fun zip(file: File, entries: Map<String, String>) {
        ZipOutputStream(file.outputStream()).use { out ->
            entries.forEach { (name, content) ->
                out.putNextEntry(ZipEntry(name))
                out.write(content.toByteArray(Charsets.UTF_8))
                out.closeEntry()
            }
        }
    }

    private fun split(file: File): List<File> {
        val bytes = file.readBytes()
        val chunk = (bytes.size + 2) / 3
        return (0..2).map { index ->
            File(file.parentFile, "${file.name}.${(index + 1).toString().padStart(3, '0')}").apply {
                writeBytes(bytes.copyOfRange(index * chunk, minOf((index + 1) * chunk, bytes.size)))
            }
        }
    }

    @Test fun ordinaryZipPreviewAndFullAndSelectedExtraction() = runBlocking {
        val root = root()
        try {
            val archive = File(root, "ordinary.zip")
            zip(archive, linkedMapOf("folder/one.txt" to "first", "folder/two.txt" to "second"))
            val repository = FileSystemRepository()
            val entries = repository.previewArchive(archive).getOrThrow().entries.map { it.name }.toSet()
            assertEquals(setOf("folder/one.txt", "folder/two.txt"), entries)

            val full = File(root, "full")
            repository.extract(archive, full).getOrThrow()
            assertEquals("first", File(full, "folder/one.txt").readText())
            assertEquals("second", File(full, "folder/two.txt").readText())

            val selected = File(root, "selected")
            repository.extract(archive, selected, onlyNames = listOf("folder/two.txt")).getOrThrow()
            assertEquals("second", File(selected, "folder/two.txt").readText())
            assertFalse(File(selected, "folder/one.txt").exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun largeCatalogAndSelectionBeyondBackgroundSearchBudget() = runBlocking {
        val root = root()
        try {
            val archive = File(root, "many.zip")
            val last = 20_000
            ZipOutputStream(archive.outputStream().buffered()).use { out ->
                for (i in 1..last) {
                    out.putNextEntry(ZipEntry("items/$i.txt"))
                    if (i == last) out.write("tail".toByteArray())
                    out.closeEntry()
                }
            }
            val repo = FileSystemRepository()
            assertEquals(last, repo.previewArchive(archive).getOrThrow().entries.size)
            val out = File(root, "selection")
            repo.extract(archive, out, onlyNames = listOf("items/$last.txt")).getOrThrow()
            assertEquals("tail", File(out, "items/$last.txt").readText())
            assertEquals(1, File(out, "items").listFiles()!!.size)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun rawSplitZipCanBeOpenedFromSecondVolume() = runBlocking {
        val root = root()
        try {
            val archive = File(root, "parts.zip")
            zip(archive, linkedMapOf("nested/note.txt" to "split archive", "other.txt" to "other"))
            val volumes = split(archive)
            assertTrue(archive.delete())
            val repository = FileSystemRepository()
            val entries = repository.previewArchive(volumes[1]).getOrThrow().entries.map { it.name }.toSet()
            assertEquals(setOf("nested/note.txt", "other.txt"), entries)
            val out = File(root, "split-out")
            repository.extract(volumes[1], out).getOrThrow()
            assertEquals("split archive", File(out, "nested/note.txt").readText())
            assertEquals("other", File(out, "other.txt").readText())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun zipEditsPersistNamesContentAndMetadata() = runBlocking {
        val root = root()
        try {
            val archive = File(root, "edit.zip")
            zip(archive, linkedMapOf("original.txt" to "original", "remove.txt" to "remove"))
            val extra = File(root, "extra.txt").apply { writeText("new content") }
            val repository = FileSystemRepository()
            repository.renameArchiveEntry(archive, "original.txt", "renamed.txt").getOrThrow()
            repository.addFilesToArchive(archive, listOf(extra), "").getOrThrow()
            repository.deleteArchiveEntries(archive, listOf("remove.txt")).getOrThrow()
            val modified = 1_700_000_000_000L
            repository.setArchiveEntryMeta(archive, "renamed.txt", modified, 416).getOrThrow()

            val entries = repository.previewArchive(archive).getOrThrow().entries.associateBy { it.name }
            assertEquals(setOf("renamed.txt", "extra.txt"), entries.keys)
            assertEquals(modified, entries.getValue("renamed.txt").modified)
            assertEquals(416, entries.getValue("renamed.txt").mode)
            ZipFile(archive).use { result ->
                assertEquals("original", result.getInputStream(result.getEntry("renamed.txt")).bufferedReader().use { it.readText() })
                assertEquals("new content", result.getInputStream(result.getEntry("extra.txt")).bufferedReader().use { it.readText() })
                assertNull(result.getEntry("remove.txt"))
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun editsPreserveNestedAdditionsAndRejectSelfInclusion() = runBlocking {
        val root = root()
        try {
            val repo = FileSystemRepository()
            val input = File(root, "source.txt").apply { writeText("original") }
            val folder = File(root, "folder").apply { check(mkdir()) }
            File(folder, "empty").mkdir()
            val nested = File(folder, "nested.txt").apply { writeText("new content") }
            for (ext in listOf("tar.gz", "7z", "zip")) {
                val archive = File(root, "edited.$ext")
                assertEquals(0, RustBridge.compress(3104L, arrayOf(input.absolutePath), archive.absolutePath, 3))
                val before = archive.readBytes()
                assertTrue(repo.addFilesToArchive(archive, listOf(archive), "").isFailure)
                assertArrayEquals(before, archive.readBytes())
                repo.addFilesToArchive(archive, listOf(folder), "added").getOrThrow()
                repo.renameArchiveEntry(archive, "source.txt", "renamed.txt").getOrThrow()
                val out = File(root, "tree-$ext")
                repo.extract(archive, out).getOrThrow()
                assertTrue(ext, File(out, "added/folder/empty").isDirectory)
                assertArrayEquals(ext, nested.readBytes(), File(out, "added/folder/nested.txt").readBytes())
                assertArrayEquals(ext, input.readBytes(), File(out, "renamed.txt").readBytes())
                repo.deleteArchiveEntries(archive, listOf("added")).getOrThrow()
                assertEquals(listOf("renamed.txt"), repo.previewArchive(archive).getOrThrow().entries.map { it.name })
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun incompleteOrUnsafeArchiveCannotOverwriteExistingFile() = runBlocking {
        val root = root()
        try {
            val repository = FileSystemRepository()
            val archive = File(root, "broken.zip")
            zip(archive, mapOf("victim.txt" to "replacement"))
            val volumes = split(archive)
            assertTrue(archive.delete())
            assertTrue(volumes.last().delete())
            val out = File(root, "destination").apply { check(mkdir()) }
            val victim = File(out, "victim.txt").apply { writeText("preserve") }
            assertTrue(repository.extract(volumes[1], out).isFailure)
            assertEquals("preserve", victim.readText())

            val outside = File(root, "outside.txt").apply { writeText("outside") }
            val unsafe = File(root, "unsafe.zip")
            zip(unsafe, mapOf("../outside.txt" to "replacement"))
            assertTrue(repository.extract(unsafe, out).isFailure)
            assertEquals("outside", outside.readText())
            assertEquals("preserve", victim.readText())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun realRarVolumesFromMiddleAndMissingPart() = runBlocking {
        val root = root()
        try {
            val bytes = InstrumentationRegistry.getInstrumentation().context.assets
                .open("native-rar5-store-volumes.bin").use { it.readBytes() }
            val parts = (bytes.indices step 4096).mapIndexed { i, start ->
                File(root, "set.part${(i + 1).toString().padStart(2, '0')}.rar").apply {
                    writeBytes(bytes.copyOfRange(start, minOf(bytes.size, start + 4096)))
                }
            }
            val repo = FileSystemRepository()
            assertEquals(70, repo.previewArchive(parts[3]).getOrThrow().entries.size)
            assertTrue(repo.testArchive(parts[1]).getOrThrow().ok)
            val out = File(root, "rar-out")
            repo.extract(parts[5], out).getOrThrow()
            assertEquals(70, out.listFiles()?.size)
            repeat(70) { index ->
                val expected = (0 until 64).flatMap { j ->
                    MessageDigest.getInstance("SHA-256").digest("Molt native RAR volume $index:$j".toByteArray()).asIterable()
                }.toByteArray()
                assertArrayEquals(expected, File(out, "item-${index.toString().padStart(2, '0')}.bin").readBytes())
            }
            assertTrue(parts[2].delete())
            assertTrue(repo.previewArchive(parts.last()).isFailure)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun splitSevenZipAndClassicZipPreserveAllParts() = runBlocking {
        val root = root()
        try {
            val source = File(root, "note.txt").apply { writeText("word ".repeat(600)) }
            val repo = FileSystemRepository()
            for (ext in listOf("7z", "zip")) {
                val archive = File(root, "data.$ext")
                assertEquals(0, RustBridge.compress(3102L, arrayOf(source.absolutePath), archive.absolutePath, 3))
                val volumes = split(archive)
                val original = archive.readBytes()
                check(archive.delete())
                val parts = if (ext == "zip") volumes.mapIndexed { i, file ->
                    File(root, listOf("data.z01", "data.z02", "data.zip")[i]).also { check(file.renameTo(it)) }
                } else volumes
                assertTrue(repo.testArchive(parts.last()).getOrThrow().ok)
                assertArrayEquals(source.readBytes(), repo.readArchiveMemberIsolated(parts[1], source.name, 8192, null))
                val out = File(root, "result-$ext")
                repo.extract(parts.last(), out).getOrThrow()
                assertArrayEquals(source.readBytes(), File(out, source.name).readBytes())
                assertTrue(repo.deleteArchiveEntries(parts.last(), listOf(source.name)).isFailure)
                assertArrayEquals(original, parts.flatMap { it.readBytes().asIterable() }.toByteArray())
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun encryptedTextSaveUsesFreshVerifierAndKeepsOriginalOnWrongPassword() = runBlocking {
        val root = root(external = true)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val password = "worker β".toCharArray()
        try {
            val text = KArchiverTextBackend(context)
            val input = File(root, "note.txt").apply { writeText("original") }
            for (ext in listOf("7z", "zip")) {
                val archive = File(root, "secret.$ext")
                assertEquals(0, RustBridge.compressWithPasswordOptions(
                    3103L, arrayOf(input.absolutePath), archive.absolutePath, 3, String(password).toByteArray(), true))
                val before = archive.readBytes()
                val document = TextDocumentSource.ArchiveEntry(archive.absolutePath, input.name, true, true)
                val replacement = "сохранённый текст".toByteArray()
                assertTrue(text.saveDocument(document, replacement, "incorrect".toCharArray()).isFailure)
                assertArrayEquals(before, archive.readBytes())
                assertEquals(TextAccessMode.ARCHIVE_EDITABLE, text.saveDocument(document, replacement, password).getOrThrow())
                assertArrayEquals(replacement, text.loadDocument(document, password).getOrThrow().bytes)
                val out = File(root, "out-$ext")
                val repo = FileSystemRepository()
                assertTrue(repo.extract(archive, out, password = "incorrect").isFailure)
                assertFalse(File(out, input.name).exists())
                repo.extract(archive, out, passwordChars = password).getOrThrow()
                assertArrayEquals(replacement, File(out, input.name).readBytes())
            }
        } finally {
            password.fill('\u0000')
            root.deleteRecursively()
        }
    }

    @Test fun cancellationRebindAndLargeOutputBeyondMemberMapping() = runBlocking {
        val root = root()
        try {
            val archive = File(root, "large.zip")
            val block = ByteArray(1024 * 1024).also(java.util.Random(21)::nextBytes)
            ZipOutputStream(archive.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("large.bin"))
                repeat(17) { zip.write(block) }
                zip.closeEntry()
            }
            val repo = FileSystemRepository()
            val out = File(root, "out")
            val worker = launch { repo.extract(archive, out, taskId = 3133L).getOrThrow() }
            delay(25)
            worker.cancelAndJoin()
            assertTrue(worker.isCancelled)
            assertFalse(File(out, "large.bin").exists())
            repo.extract(archive, out, taskId = 3134L).getOrThrow()
            val result = File(out, "large.bin")
            assertEquals(17L * block.size, result.length())
            result.inputStream().buffered().use { input ->
                val actual = ByteArray(block.size)
                repeat(17) {
                    java.io.DataInputStream(input).readFully(actual)
                    assertArrayEquals(block, actual)
                }
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun overlappingEditsRetainBothChanges() = runBlocking {
        val root = root()
        try {
            val archive = File(root, "race.zip")
            zip(archive, mapOf("one" to "1", "two" to "2"))
            val repo = FileSystemRepository()
            val first = launch { repo.renameArchiveEntry(archive, "one", "first").getOrThrow() }
            val second = launch { repo.renameArchiveEntry(archive, "two", "second").getOrThrow() }
            first.join()
            second.join()
            ZipFile(archive).use { zip ->
                assertEquals(setOf("first", "second"), zip.entries().asSequence().map { it.name }.toSet())
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun gigabyteTarCanListVerifyAndExtractOnlyTheTail() = runBlocking {
        val root = root()
        try {
            val tar = File(root, "large.tar")
            val length = 1L shl 30
            val tail = "end of archive".toByteArray()
            // Holes keep the fixture cheap on disk. TAR still has to stream
            // the entire first entry to reach the second header.
            RandomAccessFile(tar, "rw").use { out ->
                fun header(name: String, size: Long) {
                    val bytes = ByteArray(512)
                    fun field(at: Int, value: String) = value.toByteArray().copyInto(bytes, at)
                    field(0, name)
                    field(100, "0000644")
                    field(108, "0000000")
                    field(116, "0000000")
                    field(124, size.toString(8).padStart(11, '0'))
                    field(136, "00000000000")
                    field(148, "        ")
                    field(156, "0")
                    field(257, "ustar")
                    field(263, "00")
                    val checksum = bytes.sumOf { it.toInt() and 255 }
                    field(148, checksum.toString(8).padStart(6, '0') + "\u0000 ")
                    out.write(bytes)
                }
                header("large.bin", length)
                out.seek(512 + length)
                header("tail.txt", tail.size.toLong())
                out.write(tail)
                out.setLength(length + 5 * 512)
            }
            val repo = FileSystemRepository()
            assertEquals(2, repo.previewArchive(tar).getOrThrow().entries.size)
            val report = repo.testArchive(tar).getOrThrow()
            assertTrue(report.ok)
            assertEquals(length + tail.size, report.totalSize)
            assertArrayEquals(tail, repo.readArchiveMemberIsolated(tar, "tail.txt", 128, null))
            val out = File(root, "selected")
            repo.extract(tar, out, onlyNames = listOf("tail.txt")).getOrThrow()
            assertArrayEquals(tail, File(out, "tail.txt").readBytes())
            assertFalse(File(out, "large.bin").exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun verifyAndFreshEditCheckStreamBeyondFormerLimit() = runBlocking {
        val root = root()
        try {
            val archive = File(root, "large-edit.zip")
            val block = ByteArray(16 * 1024).also(java.util.Random(31)::nextBytes)
            ZipOutputStream(archive.outputStream().buffered()).use { zip ->
                repeat(3) { index ->
                    zip.putNextEntry(ZipEntry("data-$index"))
                    repeat(86 * 64) { zip.write(block) }
                    zip.closeEntry()
                }
            }
            val repo = FileSystemRepository()
            val report = repo.testArchive(archive).getOrThrow()
            assertTrue(report.ok)
            assertEquals(258L * 1024 * 1024, report.totalSize)
            repo.renameArchiveEntry(archive, "data-1", "renamed").getOrThrow()
            ZipFile(archive).use { zip ->
                assertEquals(3, zip.size())
                assertEquals(86L * 1024 * 1024, zip.getEntry("renamed").size)
                assertNull(zip.getEntry("data-1"))
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun conflictPreviewDoesNotAuthorizeUnrelatedReplacements() = runBlocking {
        val root = root()
        try {
            val archive = File(root, "conflict.zip")
            zip(archive, linkedMapOf("first.txt" to "one", "second.txt" to "two"))
            val repo = FileSystemRepository()
            assertEquals(2, repo.previewArchiveForConflict(archive, null, "off", null).getOrThrow().entries.size)
            val out = File(root, "out").apply { check(mkdir()) }
            val existing = File(out, "second.txt").apply { writeText("keep") }
            assertTrue(repo.extract(archive, out, approvedReplacements = setOf("first.txt")).isFailure)
            assertFalse(File(out, "first.txt").exists())
            assertEquals("keep", existing.readText())
            repo.extract(archive, out, approvedReplacements = setOf("second.txt")).getOrThrow()
            assertEquals("two", existing.readText())
        } finally {
            root.deleteRecursively()
        }
    }
}
