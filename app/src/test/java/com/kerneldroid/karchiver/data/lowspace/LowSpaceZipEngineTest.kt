package com.kerneldroid.karchiver.data.lowspace

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.util.Random
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class LowSpaceZipEngineTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun makeEngine() = LowSpaceZipEngine(tmp.newFolder("journal-${System.nanoTime()}"))

    private fun writeNestedZip(
        target: File,
        entries: LinkedHashMap<String, ByteArray?>,
        comment: String = "",
        storeEven: Boolean = true
    ) {
        ZipOutputStream(FileOutputStream(target), StandardCharsets.UTF_8).use { zos ->
            if (comment.isNotEmpty()) zos.setComment(comment)
            var idx = 0
            for ((name, bytes) in entries) {
                val entry = ZipEntry(name)
                if (bytes == null) {
                    zos.putNextEntry(entry)
                    zos.closeEntry()
                } else {
                    if (storeEven && idx % 2 == 0) {
                        entry.method = ZipEntry.STORED
                        entry.size = bytes.size.toLong()
                        entry.compressedSize = bytes.size.toLong()
                        entry.crc = CRC32().apply { update(bytes) }.value
                    }
                    entry.comment = "entry-$idx"
                    zos.putNextEntry(entry)
                    zos.write(bytes)
                    zos.closeEntry()
                }
                idx++
            }
        }
    }

    @Test
    fun extractsNestedFoldersUnicodeAndCommentsAndDeletesEmptyZip() {
        val rng = Random(42)
        val entries = linkedMapOf<String, ByteArray?>(
            "SignalRoom-0.2.0/" to null,
            "SignalRoom-0.2.0/empty-dir/" to null,
            "SignalRoom-0.2.0/.gitignore" to "build/\n.gradle/\n".toByteArray(),
            "SignalRoom-0.2.0/README.md" to "Привет мир\n".repeat(500).toByteArray(),
            "SignalRoom-0.2.0/src/main/App.kt" to ByteArray(90_000).also { rng.nextBytes(it) },
            "SignalRoom-0.2.0/docs/документ.txt" to "Unicode path test".toByteArray()
        )
        val archive = tmp.newFile("SignalRoom-0.2.0-Source.zip")
        writeNestedZip(archive, entries, comment = "GitHub source archive comment")
        val dest = tmp.newFolder("out")
        val engine = makeEngine()

        val plan = engine.inspect(archive, dest)
        assertTrue("Expected eligible: ${plan.failure} ${plan.failureDetail}", plan.eligible)
        assertEquals(4, plan.fileCount)
        assertEquals(2, plan.dirCount)
        assertTrue(plan.lowSpaceRequiredBytes < plan.normalRequiredBytes)

        val result = engine.run(archive, dest, deleteEmptyZip = true)
        assertTrue("Expected Completed, got $result", result is LowSpaceRunResult.Completed)
        val done = result as LowSpaceRunResult.Completed
        assertEquals(4, done.filesExtracted)
        assertTrue(done.deletedEmptyZip)
        assertFalse(archive.exists())
        assertTrue(File(dest, "SignalRoom-0.2.0/empty-dir").isDirectory)
        for ((name, bytes) in entries) {
            if (bytes != null) {
                assertArrayEquals(name, bytes, File(dest, name).readBytes())
            }
        }
    }

    @Test
    fun extractsOver120FilesInBatchesAndKeepsValidEmptyZip() {
        val rng = Random(99)
        val entries = linkedMapOf<String, ByteArray?>()
        for (i in 0 until 120) {
            val dir = "pkg/sub${i % 6}"
            entries["$dir/file_$i.bin"] = ByteArray(1024 + i).also { rng.nextBytes(it) }
        }
        val archive = tmp.newFile("many.zip")
        writeNestedZip(archive, entries)
        val dest = tmp.newFolder("many-out")
        val engine = makeEngine()

        val result = engine.run(archive, dest, deleteEmptyZip = false)
        assertTrue("Expected Completed, got $result", result is LowSpaceRunResult.Completed)
        assertTrue(archive.exists())
        assertEquals(22L, archive.length())
        ZipFile(archive).use { zf ->
            assertEquals(0, zf.size())
        }
        for ((name, bytes) in entries) {
            assertArrayEquals(name, bytes, File(dest, name).readBytes())
        }
    }

    @Test
    fun refusesToOverwriteConflictingExistingFile() {
        val entries = linkedMapOf<String, ByteArray?>(
            "a/one.txt" to "fresh-content".toByteArray(),
            "a/two.txt" to "second-content".toByteArray()
        )
        val archive = tmp.newFile("conflict.zip")
        writeNestedZip(archive, entries)
        val dest = tmp.newFolder("conflict-out")
        val conflict = File(dest, "a/two.txt").apply {
            parentFile!!.mkdirs()
            writeText("USER DATA DO NOT CLOBBER")
        }
        val engine = makeEngine()
        val result = engine.run(archive, dest)
        assertTrue(result is LowSpaceRunResult.Failed)
        assertEquals(LowSpaceFailure.OVERWRITE_CONFLICT, (result as LowSpaceRunResult.Failed).failure)
        assertEquals("USER DATA DO NOT CLOBBER", conflict.readText())
        assertTrue(archive.exists())
    }

    @Test
    fun reusesAlreadyVerifiedFileAfterSimulatedPreCutStop() {
        val payload = "already extracted before cut".toByteArray()
        val entries = linkedMapOf<String, ByteArray?>(
            "dir/first.txt" to "first".toByteArray(),
            "dir/second.txt" to payload
        )
        val archive = tmp.newFile("reuse.zip")
        writeNestedZip(archive, entries)
        val dest = tmp.newFolder("reuse-out")
        File(dest, "dir/second.txt").apply {
            parentFile!!.mkdirs()
            writeBytes(payload)
        }
        val result = makeEngine().run(archive, dest, deleteEmptyZip = true)
        assertTrue("Expected Completed, got $result", result is LowSpaceRunResult.Completed)
        assertEquals("first", File(dest, "dir/first.txt").readText())
        assertArrayEquals(payload, File(dest, "dir/second.txt").readBytes())
    }

    @Test
    fun recoversFromMidPatchAndAfterTruncateCutIntents() {
        val entries = linkedMapOf<String, ByteArray?>(
            "dir/a.txt" to "alpha".repeat(200).toByteArray(),
            "dir/b.txt" to "beta".repeat(200).toByteArray()
        )
        val archive = tmp.newFile("recover.zip")
        writeNestedZip(archive, entries)
        val dest = tmp.newFolder("recover-out")
        val journalDir = tmp.newFolder("recover-journal")
        val journal = LowSpaceZipJournal(journalDir)
        val engine = LowSpaceZipEngine(journalDir)

        // Prepare a real CUT_INTENT removing the second entry.
        val parsed = RandomAccessFile(archive, "r").use { raf ->
            LowSpaceZipFormat.parse(object : RandomAccessSource {
                override val length: Long get() = raf.length()
                override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
                    raf.seek(offset); raf.readFully(buffer, dstOffset, count)
                }
                override fun close() {}
            })
        }
        val trailer = parsed.buildTrailer(1)
        val boundary = parsed.physicalEntries[1].localOffset
        val oldSize = archive.length()
        val newSize = boundary + trailer.size
        val oldPatch = ByteArray(trailer.size).also { buf ->
            RandomAccessFile(archive, "r").use { it.seek(boundary); it.readFully(buf) }
        }
        // Extract dir/b.txt manually as if extraction completed before crash.
        File(dest, "dir/b.txt").apply {
            parentFile!!.mkdirs()
            writeBytes(entries["dir/b.txt"]!!)
        }
        val id = "${java.nio.file.Files.getAttribute(archive.toPath(), "unix:dev")}:${java.nio.file.Files.getAttribute(archive.toPath(), "unix:ino")}"
        journal.saveIntent(
            CutIntent(
                archivePath = archive.canonicalPath,
                destDir = dest.canonicalPath,
                sourceId = id,
                deleteEmptyZip = true,
                boundary = boundary,
                oldSize = oldSize,
                newSize = newSize,
                oldFileSha = sha256Hex(oldPatch),
                newFileSha = sha256Hex(trailer),
                suffixSha = "",
                remainingEntries = 1,
                filesDone = 1,
                filesTotal = 2,
                reclaimedBytes = oldSize - newSize,
                patch = trailer,
                oldPatch = oldPatch
            )
        )
        // Simulate mid-patch crash: write first half of new trailer.
        RandomAccessFile(archive, "rw").use { raf ->
            raf.seek(boundary)
            raf.write(trailer, 0, trailer.size / 2)
        }
        assertNotNull(engine.loadPendingJob())
        val recovered = engine.resumePendingJob()
        assertTrue("Expected Completed after recovery, got $recovered", recovered is LowSpaceRunResult.Completed)
        assertNull(engine.loadPendingJob())
        assertArrayEquals(entries["dir/a.txt"], File(dest, "dir/a.txt").readBytes())
        assertArrayEquals(entries["dir/b.txt"], File(dest, "dir/b.txt").readBytes())
    }

    @Test
    fun rejectsTraversalAndAbsolutePaths() {
        assertNull(LowSpaceZipFormat.sanitizeRelativePath("../escape.txt", false))
        assertNull(LowSpaceZipFormat.sanitizeRelativePath("a/../../escape.txt", false))
        assertNull(LowSpaceZipFormat.sanitizeRelativePath("/abs/path.txt", false))
        assertNull(LowSpaceZipFormat.sanitizeRelativePath("C:\\Windows\\system.ini", false))
        assertNull(LowSpaceZipFormat.sanitizeRelativePath("dir/CON.txt", false))
        assertEquals("src/main/App.kt", LowSpaceZipFormat.sanitizeRelativePath("src\\main\\App.kt", false))
        assertEquals("folder/sub", LowSpaceZipFormat.sanitizeRelativePath("folder/sub/", true))
    }

    @Test
    fun rejectsEmptyZipCleanly() {
        val empty = tmp.newFile("empty.zip")
        ZipOutputStream(FileOutputStream(empty)).use { /* empty */ }
        val plan = makeEngine().inspect(empty, tmp.newFolder("empty-out"))
        assertFalse(plan.eligible)
        assertEquals(LowSpaceFailure.EMPTY, plan.failure)
    }
}
