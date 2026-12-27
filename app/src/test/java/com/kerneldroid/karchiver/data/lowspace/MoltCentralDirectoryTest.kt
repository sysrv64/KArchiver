package com.kerneldroid.karchiver.data.lowspace

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class MoltCentralDirectoryTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun payload(index: Int) = byteArrayOf(23, index.toByte(), 42)
    private fun comment(index: Int) = if (index == 0) "X".repeat(65535) else "comment/$index:" + "a".repeat(2000)
    private fun name(index: Int) = "nested/файл-$index.txt"

    private fun createArchive(file: File, entries: Int) {
        ZipOutputStream(file.outputStream()).use { out ->
            repeat(entries) { index ->
                val bytes = payload(index)
                val entry = ZipEntry(name(index)).apply {
                    method = ZipEntry.STORED
                    size = bytes.size.toLong()
                    crc = CRC32().apply { update(bytes) }.value
                    comment = this@MoltCentralDirectoryTest.comment(index)
                }
                out.putNextEntry(entry)
                out.write(bytes)
                out.closeEntry()
            }
        }
    }

    private class TrackedZip(private val bytes: ByteArray) : RandomAccessSource {
        private val footer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        private val start = footer.getInt(bytes.size - 6).toLong()
        private val end = bytes.size - 22L
        val directoryReads = ArrayList<Int>()
        override val length = bytes.size.toLong()
        override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
            if (offset >= start && offset + count <= end && count > 46) directoryReads += count
            bytes.copyInto(buffer, dstOffset, offset.toInt(), offset.toInt() + count)
        }
        override fun close() = Unit
    }

    @Test fun buffersDirectoryAndKeepsExactCommentsAcrossPauseAndResume() {
        val tail = MoltBatchWindow.MAX_FILES
        val count = tail + 6
        val archive = tmp.newFile("metadata.zip").also { createArchive(it, count) }
        val source = TrackedZip(archive.readBytes())
        val parsed = LowSpaceZipFormat.parse(source)
        assertEquals(count, parsed.centralEntries.size)
        assertTrue(source.directoryReads.size > 2)
        assertTrue(source.directoryReads.all { it <= 64 * 1024 })
        assertEquals(parsed.cdSize, source.directoryReads.sumOf(Int::toLong))

        val dest = tmp.newFolder()
        val engine = LowSpaceZipEngine(tmp.newFolder())
        var pause = false
        val partial = engine.run(archive, dest, deleteEmptyZip = false, onProgress = {
            if (it.phase == LowSpacePhase.SHRINKING) pause = true
        }, isCancelled = { pause })
        assertTrue(partial.toString(), partial is LowSpaceRunResult.Paused)
        ZipFile(archive).use { left ->
            assertEquals(6, left.size())
            for (index in 0 until 6) {
                val entry = left.getEntry(name(index))
                assertEquals(comment(index), entry.comment)
                assertArrayEquals(payload(index), left.getInputStream(entry).use { it.readBytes() })
            }
        }
        val result = engine.resumePendingJob(expectedArchive = archive, expectedDestination = dest)
        assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
        assertEquals(22L, archive.length())
        for (index in 0 until count) assertArrayEquals(payload(index), File(dest, name(index)).readBytes())
    }

    @Test fun rejectsImpossibleCountAndHeapBudgetBeforeLoadingDirectory() {
        val archive = tmp.newFile("index-budget.zip").also { createArchive(it, 10) }
        val bytes = archive.readBytes()
        val source = TrackedZip(bytes)
        val memoryError = assertThrows(LowSpaceException::class.java) {
            LowSpaceZipFormat.parse(source, maxHeapBytes = 128L * 1024L)
        }
        assertEquals(LowSpaceFailure.RATIO_LIMIT_EXCEEDED, memoryError.failure)
        assertTrue(source.directoryReads.isEmpty())

        val broken = bytes.copyOf()
        ByteBuffer.wrap(broken).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(broken.size - 14, 32000)
            putShort(broken.size - 12, 32000)
        }
        val inconsistentCount = TrackedZip(broken)
        val formatError = assertThrows(LowSpaceException::class.java) {
            LowSpaceZipFormat.parse(inconsistentCount)
        }
        assertEquals(LowSpaceFailure.NOT_ZIP, formatError.failure)
        assertTrue(inconsistentCount.directoryReads.isEmpty())
    }
}
