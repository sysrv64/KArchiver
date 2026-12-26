package com.kerneldroid.karchiver.data.lowspace

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class MoltZipArchiveMetadataTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun payload(index: Int) = "Molt test record $index".toByteArray()

    private fun archive(count: Int, zip64: Boolean, comment: ByteArray, extension: ByteArray = byteArrayOf()): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            repeat(count) { index ->
                val entry = ZipEntry("nested/file-$index.txt").apply { this.comment = "entry-$index" }
                zip.putNextEntry(entry)
                zip.write(payload(index))
                zip.closeEntry()
            }
        }
        val classic = out.toByteArray()
        val end = classic.size - 22
        val b = ByteBuffer.wrap(classic).order(ByteOrder.LITTLE_ENDIAN)
        b.putShort(end + 20, comment.size.toShort())
        if (!zip64) return classic + comment
        val cdSize = b.getInt(end + 12).toLong()
        val cdOffset = b.getInt(end + 16).toLong()
        b.putShort(end + 8, 0xffff.toShort()).putShort(end + 10, 0xffff.toShort())
        b.putInt(end + 12, -1).putInt(end + 16, -1)
        val records = ByteBuffer.allocate(76 + extension.size).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0x06064b50).putLong(44L + extension.size).putShort(45).putShort(45)
            .putInt(0).putInt(0).putLong(count.toLong()).putLong(count.toLong()).putLong(cdSize).putLong(cdOffset)
            .put(extension).putInt(0x07064b50).putInt(0).putLong(end.toLong()).putInt(1).array()
        return classic.copyOfRange(0, end) + records + classic.copyOfRange(end, classic.size) + comment
    }

    @Test fun keepsMaximumOpaqueCommentAcrossBatchBoundariesAndHonorsNoDeletion() {
        // Binary (including NUL and non-UTF-8 bytes) and the maximum 16-bit length.
        val comment = ByteArray(65535) { (it % 251).toByte() }
        val count = MoltBatchWindow.MAX_FILES + 1
        for (zip64 in listOf(false, true)) {
            val file = tmp.newFile("opaque-$zip64.zip").apply { writeBytes(archive(count, zip64, comment)) }
            val dest = tmp.newFolder()
            val engine = LowSpaceZipEngine(tmp.newFolder())
            assertTrue(engine.inspect(file, dest).eligible)
            var pause = false
            val first = engine.run(file, dest, deleteEmptyZip = true, onProgress = {
                if (it.phase == LowSpacePhase.SHRINKING) pause = true
            }, isCancelled = { pause })
            assertTrue(first.toString(), first is LowSpaceRunResult.Paused)
            ZipFile(file, Charsets.ISO_8859_1).use { zip ->
                assertEquals(1, zip.size())
                assertArrayEquals(comment, zip.comment.toByteArray(Charsets.ISO_8859_1))
                val entry = zip.getEntry("nested/file-0.txt")
                assertEquals("entry-0", entry.comment)
                assertArrayEquals(payload(0), zip.getInputStream(entry).use { it.readBytes() })
            }
            val done = engine.resumePendingJob(expectedArchive = file, expectedDestination = dest)
            assertTrue(done.toString(), done is LowSpaceRunResult.Completed)
            assertFalse((done as LowSpaceRunResult.Completed).deletedEmptyZip)
            assertEquals((22 + comment.size).toLong(), file.length())
            ZipFile(file, Charsets.ISO_8859_1).use { zip ->
                assertEquals(0, zip.size())
                assertArrayEquals(comment, zip.comment.toByteArray(Charsets.ISO_8859_1))
            }
            repeat(count) { index ->
                assertArrayEquals(payload(index), File(dest, "nested/file-$index.txt").readBytes())
            }
            assertEquals(LowSpaceFailure.EMPTY, engine.inspect(file, dest).failure)
        }
    }

    @Test fun oldCommentDroppingJournalRefusesResumeAndCanRollBackEvenAfterPartialWrite() {
        val comment = "Archive note: 唯一の説明".toByteArray()
        for (zip64 in listOf(false, true)) for (torn in listOf(false, true)) {
            val original = archive(1, zip64, comment)
            assertLegacyRefusal(original, "comment-$zip64-$torn", torn, LowSpaceFailure.VERIFY_FAILED)
        }
    }

    @Test fun unknownZip64EndMetadataFailsClosedButOlderJournalCanStillRestoreTheOriginal() {
        // An opaque extension with a private field identifier and five payload bytes.
        val extension = ByteBuffer.allocate(11).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(0x7c77.toShort()).putInt(5).put(byteArrayOf(1, 2, 3, 4, 5)).array()
        val original = archive(1, true, "user comment".toByteArray(), extension)
        val file = tmp.newFile("unsupported-extension.zip").apply { writeBytes(original) }
        val dest = tmp.newFolder()
        val engine = LowSpaceZipEngine(tmp.newFolder())
        assertEquals(LowSpaceFailure.UNSUPPORTED_METHOD, engine.inspect(file, dest).failure)
        val result = engine.run(file, dest)
        assertTrue(result.toString(), result is LowSpaceRunResult.Failed)
        assertEquals(LowSpaceFailure.UNSUPPORTED_METHOD, (result as LowSpaceRunResult.Failed).failure)
        assertArrayEquals(original, file.readBytes())
        assertTrue(dest.listFiles()!!.isEmpty())
        assertEquals(LowSpacePendingStatus.None, engine.pendingJobStatus())
        assertLegacyRefusal(original, "opaque-extension", true, LowSpaceFailure.UNSUPPORTED_METHOD)
    }

    /** Construct the exact legacy 22-byte empty trailer, with its original recovery evidence. */
    private fun assertLegacyRefusal(original: ByteArray, name: String, torn: Boolean, failure: LowSpaceFailure) {
        val file = tmp.newFile("legacy-$name.zip").apply { writeBytes(original) }
        val dest = tmp.newFolder()
        val output = File(dest, "nested/file-0.txt").apply { parentFile!!.mkdirs(); writeBytes(payload(0)) }
        val dir = tmp.newFolder()
        val id = "${Files.getAttribute(file.toPath(), "unix:dev")}:${Files.getAttribute(file.toPath(), "unix:ino")}"
        val patch = ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN).putInt(0x06054b50).array()
        val old = original.copyOf(patch.size)
        LowSpaceZipJournal(dir).saveIntent(CutIntent(
            file.canonicalPath, dest.canonicalPath, id, true, 0L, original.size.toLong(), patch.size.toLong(),
            sha256Hex(old), sha256Hex(patch), sha256Hex(original.copyOfRange(patch.size, original.size)),
            0, 1, 1, (original.size - patch.size).toLong(), patch, old, LowSpaceFormatKind.ZIP,
            listOf(CutOutput("nested/file-0.txt", false, output.length(), sha256Hex(payload(0))))
        ))
        if (torn) RandomAccessFile(file, "rw").use { it.write(patch, 0, 11) }
        val before = file.readBytes()
        val engine = LowSpaceZipEngine(dir)
        val resumed = engine.resumePendingJob(expectedArchive = file, expectedDestination = dest)
        assertTrue(resumed.toString(), resumed is LowSpaceRunResult.Failed)
        assertEquals(failure, (resumed as LowSpaceRunResult.Failed).failure)
        assertArrayEquals(before, file.readBytes())
        assertNotNull(engine.loadPendingJob())
        assertEquals(LowSpaceRecoveryResult.RolledBack, engine.rollbackPendingCut(file, dest))
        assertArrayEquals(original, file.readBytes())
        assertArrayEquals(payload(0), output.readBytes())
        assertEquals(LowSpacePendingStatus.None, engine.pendingJobStatus())
    }
}
