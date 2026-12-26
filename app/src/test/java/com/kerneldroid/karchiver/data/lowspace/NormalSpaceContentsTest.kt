// SPDX-License-Identifier: GPL-3.0-only
package com.kerneldroid.karchiver.data.lowspace

import com.kerneldroid.karchiver.data.RustBridge
import java.io.File
import java.nio.file.Files
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NormalSpaceContentsTest {
    @get:Rule val tmp = TemporaryFolder()
    private val journal get() = File(tmp.root, "private-journal")
    private fun zip(): File = tmp.newFile("input.zip").apply {
        ZipOutputStream(outputStream()).use { zip ->
            for ((path, data) in mapOf("d/n/first" to byteArrayOf(9), "d/other" to byteArrayOf(7),
                    "d/n/empty" to byteArrayOf(), "extra/" to byteArrayOf())) {
                zip.putNextEntry(ZipEntry(path))
                zip.write(data)
                zip.closeEntry()
            }
        }
    }.canonicalFile

    @Test fun roundsEachAllocationAndCountsImplicitDirectoriesWithoutSourceCredit() {
        val path = zip()
        val before = path.readBytes()
        val quote = checkNotNull(LowSpaceZipEngine(journal).inspectNormalContents(path))
        assertEquals(before.size.toLong(), quote.packedBytes)
        assertEquals(2L, quote.totalBytes)
        assertEquals(3, quote.fileCount)
        assertEquals(3, quote.dirCount) // d, d/n, extra
        val block = 16_384L
        val tree = (3 + 3 + 1 + 2) * block
        val fixed = 65L * 1024 * 1024
        val input = 3 * block // input file, staging root and one block of source data
        assertEquals(fixed + tree, quote.requiredBytes(block))
        assertEquals(fixed + 2 * tree + input, quote.requiredBytes(block, treeCopies = 2, sourceCopy = true))
        assertEquals(fixed + input, quote.requiredBytes(block, treeCopies = 0, sourceCopy = true))
        assertNull(quote.requiredBytes(0))
        assertNull(quote.requiredBytes(Long.MAX_VALUE))
        assertNull(quote.requiredBytes(block, treeCopies = 0))
        assertFalse(journal.exists())
        assertArrayEquals(before, path.readBytes())
    }

    @Test fun regular7zUsesLogicalFilesNotContainerLength() {
        assumeTrue("7z fixture requires the native metadata decoder", RustBridge.isLoaded())
        val archive = tmp.newFile("two.7z").apply {
            writeBytes(checkNotNull(NormalSpaceContentsTest::class.java.getResourceAsStream("/molt/recovery-two-store.7z")).use { it.readBytes() })
        }
        val seven = checkNotNull(LowSpaceZipEngine(journal).inspectNormalContents(archive))
        assertEquals(11L, seven.totalBytes)
        assertEquals(2, seven.fileCount)
        assertFalse(journal.exists())
    }

    @Test fun plainTarUsesLogicalFilesNotContainerLength() {
        val tar = tmp.newFile("two.tar").apply { writeBytes(tarBytes()) }
        val scan = checkNotNull(LowSpaceZipEngine(journal).inspectNormalContents(tar))
        assertEquals(2, scan.fileCount)
        assertEquals(1, scan.dirCount)
        assertEquals(11L, scan.totalBytes)
        assertFalse(journal.exists())
    }

    @Test fun estimatesAcrossARealDifferentFilesystemWithoutMakingMoltEligible() {
        val alternate = File("/dev/shm")
        assumeTrue(alternate.isDirectory && alternate.canWrite())
        val archive = zip()
        val path = Files.createTempDirectory(alternate.toPath(), "karchiver-check-").toFile()
        try {
            fun device(file: File) = Files.getAttribute(file.toPath(), "unix:dev")
            assumeTrue(device(archive) != device(path))
            val engine = LowSpaceZipEngine(journal)
            val molt = engine.inspect(archive, path)
            assertFalse(molt.eligible)
            assertEquals(LowSpaceFailure.DIFFERENT_VOLUME, molt.failure)
            assertNotNull(engine.inspectNormalContents(archive)?.requiredBytes(4096))
            assertTrue(path.list()!!.isEmpty())
            assertFalse(journal.exists())
        } finally {
            assertTrue(path.delete())
        }
    }

    @Test fun ordinaryReaderNeverReopensBorrowedSourceOrAsksForWrite() {
        val payload = zip().readBytes()
        val chosen = File(tmp.root, "protected/not-visible.zip") // intentionally absent
        var valid = true
        var changed = false
        var timestamp = 100L
        val access = object : LowSpaceArchiveAccess {
            override val archive = chosen
            override val device = 1L
            override val inode = 42L
            override val identity = "shizuku:2000:1:42"
            override val writable = false
            override fun verifyNamedSource() = valid
            override fun sourceModifiedMillis() = timestamp
            override val length get() = payload.size.toLong()
            override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
                payload.copyInto(buffer, dstOffset, offset.toInt(), offset.toInt() + count)
                if (changed) timestamp++
            }
            override fun writeFully(offset: Long, buffer: ByteArray, srcOffset: Int, count: Int) = error("write")
            override fun sync() = error("sync")
            override fun truncate(newLength: Long) = error("truncate")
            override fun close() = error("borrowed")
        }
        val engine = LowSpaceZipEngine(journal, archiveAccess = access)
        assertEquals(2L, checkNotNull(engine.inspectNormalContents(chosen)).totalBytes)
        changed = true
        assertNull(engine.inspectNormalContents(chosen))
        changed = false
        valid = false
        assertNull(engine.inspectNormalContents(chosen))
        assertFalse(chosen.exists())
        assertFalse(journal.exists())
    }

    @Test fun cancellationAndIncompleteGeometryNeverProduceAnEstimate() {
        val archive = zip()
        val engine = LowSpaceZipEngine(journal)
        assertNull(engine.inspectNormalContents(archive, isCancelled = { true }))
        archive.writeBytes(archive.readBytes().dropLast(10).toByteArray())
        assertNull(engine.inspectNormalContents(archive))
        assertFalse(journal.exists())
    }

    @Test fun nativeFrameCountsDecodedOutputAndRejectsTruncation() {
        assumeTrue(RustBridge.isLoaded())
        val tar = tarBytes()
        val engine = LowSpaceZipEngine(journal)
        val archive = tmp.newFile("two.tar.gz").apply { GZIPOutputStream(outputStream()).use { it.write(tar) } }
        val tree = checkNotNull(engine.inspectNormalContents(archive))
        assertEquals(2, tree.fileCount)
        assertEquals(11L, tree.totalBytes)
        val single = tmp.newFile("bundle.gz").apply { writeBytes(archive.readBytes()) }
        val stream = checkNotNull(engine.inspectNormalContents(single))
        assertEquals(1, stream.fileCount)
        assertEquals(tar.size.toLong(), stream.totalBytes)
        assertTrue(stream.packedBytes < stream.totalBytes)
        single.writeBytes(single.readBytes().dropLast(1).toByteArray())
        assertNull(engine.inspectNormalContents(single))
        assertFalse(journal.exists())
    }

    @Test fun rar5CompressedScratchIsNotMistakenForADirectTree() {
        assumeTrue(RustBridge.isLoaded())
        fun inspect(name: String) = checkNotNull(LowSpaceZipEngine(journal).inspectNormalContents(
            tmp.newFile(name).apply { writeBytes(checkNotNull(NormalSpaceContentsTest::class.java.getResourceAsStream("/molt/$name")).use { it.readBytes() }) }))
        for (name in listOf("proof-rar4-store.rar", "proof-rar5-store.rar")) {
            val stored = inspect(name)
            assertTrue(stored.fileCount > 0)
            assertFalse(stored.cacheScratchUnknown)
            assertNotNull(stored.requiredBytes(4096))
        }
        val compressed = inspect("rar5-compressed-copy.rar")
        assertTrue(compressed.totalBytes > 0)
        assertTrue(compressed.cacheScratchUnknown)
        assertNull(compressed.requiredBytes(4096, 2, true))
        assertFalse(journal.exists())
    }

    private fun tarBytes(): ByteArray {
        val tar = java.io.ByteArrayOutputStream()
        for ((name, contents) in listOf("one" to "first", "inside/two" to "second")) {
            val header = ByteArray(512)
            fun field(at: Int, text: String) = text.toByteArray(Charsets.US_ASCII).copyInto(header, at)
            field(0, name)
            field(100, "0000644"); field(108, "0000000"); field(116, "0000000")
            field(124, contents.length.toString(8).padStart(11, '0'))
            field(136, "00000000000"); field(148, "        "); field(156, "0"); field(257, "ustar"); field(263, "00")
            field(148, header.sumOf { it.toInt() and 255 }.toString(8).padStart(6, '0') + "\u0000 ")
            tar.write(header)
            tar.write(contents.toByteArray().copyOf(512))
        }
        tar.write(ByteArray(1024))
        return tar.toByteArray()
    }
}
