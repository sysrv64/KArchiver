package com.kerneldroid.karchiver.data.lowspace

import java.io.File
import java.io.RandomAccessFile
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MoltIndexedZipTrailerTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun name(i: Int) = "part-" + i.toString().padStart(3, '0')
    private fun bytes(i: Int) = byteArrayOf(i.toByte(), 7, 42)
    private fun comment(i: Int) = "raw-entry-comment/$i:" + "x".repeat(60_000)

    private fun archive(file: File, count: Int) {
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.setComment("archive comment")
            repeat(count) { i ->
                val data = bytes(i)
                zip.putNextEntry(ZipEntry(name(i)).apply {
                    method = ZipEntry.STORED
                    size = data.size.toLong()
                    crc = CRC32().apply { update(data) }.value
                    comment = this@MoltIndexedZipTrailerTest.comment(i)
                })
                zip.write(data)
                zip.closeEntry()
            }
        }
    }

    private fun source(bytes: ByteArray) = object : RandomAccessSource {
        override val length: Long = bytes.size.toLong()
        override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
            bytes.copyInto(buffer, dstOffset, offset.toInt(), offset.toInt() + count)
        }
        override fun close() = Unit
    }

    @Test fun compactLocatorTrailerEqualsExactHeapTrailerAndRejectsChangedRecords() {
        val archive = tmp.newFile("raw.zip").also { archive(it, 24) }
        val original = archive.readBytes()
        val initial = LowSpaceZipFormat.parse(source(original))
        var next = initial.cdOffset.toInt()
        initial.centralEntries.asReversed().forEach { record ->
            record.centralRecord.copyInto(original, next)
            next += record.centralRecord.size
        }
        val mutable = original.copyOf()
        val normal = LowSpaceZipFormat.parse(source(original))
        val compact = LowSpaceZipFormat.parseForExtraction(source(mutable), LowSpaceLimits(),
            maxHeapBytes = 1024 * 1024L, liveHeapBytes = 0L)
        assertTrue(compact.streamedCentralRecords)
        assertTrue(compact.centralEntries.all { it.centralRecord.isEmpty() && it.centralRecordProof?.size == 32 })
        // Multiple physical cuts must preserve central entry order, opaque comments,
        // EOCD comment and exact ZIP64 offset semantics.
        for (keep in listOf(0, 1, 19, 24)) {
            val expected = normal.buildTrailer(keep)
            compact.buildTrailerWindow(keep, source(mutable)).use { window ->
                assertEquals(expected.size, window.size)
                assertArrayEquals(expected, window.smallBytes(expected.size))
                assertEquals(sha256Hex(expected), window.digestHex { false })
            }
        }
        // The old mutable source was changed after the proof was captured. The
        // compact index must not accidentally adopt different user metadata.
        // Central order is deliberately reversed; choose the physical first
        // member, which is still present in the 19-member projected trailer.
        val kept = compact.physicalEntries.first()
        val offset = kept.centralRecordOffset.toInt() + kept.centralRecordLength - 1
        mutable[offset] = (mutable[offset].toInt() xor 1).toByte()
        compact.buildTrailerWindow(19, source(mutable)).use { window ->
            assertEquals(LowSpaceFailure.SOURCE_CHANGED, assertThrows(LowSpaceException::class.java) {
                window.digestHex { false }
            }.failure)
        }
    }

    @Test fun budgetBeforeAllocateCanStreamAlreadyRetainedSmallRecords() {
        val archive = tmp.newFile("pressure.zip").also { archive(it, 24) }
        val data = archive.readBytes()
        val normal = LowSpaceZipFormat.parse(source(data))
        assertFalse(normal.streamedCentralRecords)
        val expected = normal.buildTrailer(19)
        val mib = 1024 * 1024L
        // The parser's raw small records are already available. Simulate a
        // busy application at a later cut; the engine must not allocate their
        // complete trailer and only then discover insufficient heap.
        normal.buildTrailerWindow(19, source(data), maxHeapBytes = 32 * mib, liveHeapBytes = 26 * mib).use {
            assertFalse(it is HeapCutWindow)
            assertArrayEquals(expected, it.smallBytes(expected.size))
        }
        val compact = LowSpaceZipFormat.parseForExtraction(source(data), LowSpaceLimits(),
            maxHeapBytes = 32 * mib, liveHeapBytes = 21 * mib)
        assertTrue(compact.streamedCentralRecords)
        assertEquals(LowSpaceFailure.RATIO_LIMIT_EXCEEDED, assertThrows(LowSpaceException::class.java) {
            LowSpaceZipFormat.parseForExtraction(source(data), LowSpaceLimits(),
                maxHeapBytes = 32 * mib, liveHeapBytes = 31 * mib)
        }.failure)
    }

    @Test fun rebindsCompactRecordsAcrossActualCutsAndKeepsComments() {
        // >4MiB raw central directory forces the production compact mode even
        // in a large CI JVM, without needing millions of archive members.
        val count = 2 * MoltBatchWindow.MAX_FILES + 12
        val archive = tmp.newFile("big-index.zip")
        archive(archive, count)
        val destination = tmp.newFolder()
        val journal = tmp.newFolder()
        val engine = LowSpaceZipEngine(journal)
        assertTrue(engine.inspect(archive, destination).eligible)
        val original = archive.readBytes()
        val parsed = LowSpaceZipFormat.parseForExtraction(source(original), LowSpaceLimits())
        assertTrue(parsed.streamedCentralRecords)
        var pause = false
        var cuts = 0
        val result = engine.run(archive, destination, deleteEmptyZip = true, onProgress = {
            if (it.phase == LowSpacePhase.SHRINKING && ++cuts == 2) pause = true
        }, isCancelled = { pause })
        assertTrue(result.toString(), result is LowSpaceRunResult.Paused)
        ZipFile(archive).use { zip ->
            assertEquals("archive comment", zip.comment)
            assertEquals(12, zip.size())
            repeat(12) { i ->
                val entry = zip.getEntry(name(i))
                assertEquals(comment(i), entry.comment)
                assertArrayEquals(bytes(i), zip.getInputStream(entry).use { it.readBytes() })
            }
        }
        val resumed = if (engine.pendingJobStatus() is LowSpacePendingStatus.Pending) engine.resumePendingJob()
            else engine.run(archive, destination)
        assertTrue(resumed.toString(), resumed is LowSpaceRunResult.Completed)
        ZipFile(archive).use { zip ->
            assertEquals("archive comment", zip.comment)
            assertEquals(0, zip.size())
        }
        repeat(count) { i -> assertArrayEquals(bytes(i), File(destination, name(i)).readBytes()) }
        assertEquals(LowSpacePendingStatus.None, engine.pendingJobStatus())
    }

    @Test fun detectsRetainedRecordChangeBeforeFreshSourceMutation() {
        val count = MoltBatchWindow.MAX_FILES + 12
        val archive = tmp.newFile("mutating.zip")
        archive(archive, count)
        val original = archive.readBytes()
        val parsed = LowSpaceZipFormat.parseForExtraction(source(original), LowSpaceLimits())
        assertTrue(parsed.streamedCentralRecords)
        val changed = original.copyOf()
        val offset = parsed.centralEntries[0].centralRecordOffset +
            parsed.centralEntries[0].centralRecordLength - 1
        val index = Math.toIntExact(offset)
        changed[index] = (changed[index].toInt() xor 1).toByte()
        val engine = LowSpaceZipEngine(tmp.newFolder())
        val destination = tmp.newFolder()
        var mutated = false
        val result = engine.run(archive, destination, onProgress = {
            if (it.phase == LowSpacePhase.EXTRACTING && !mutated) {
                mutated = true
                RandomAccessFile(archive, "rw").use { out ->
                    out.seek(offset); out.write(changed[index].toInt())
                }
            }
        })
        assertTrue(mutated)
        assertEquals(LowSpaceFailure.SOURCE_CHANGED, (result as LowSpaceRunResult.Failed).failure)
        assertArrayEquals(changed, archive.readBytes())
        assertEquals(LowSpacePendingStatus.None, engine.pendingJobStatus())
    }
}
