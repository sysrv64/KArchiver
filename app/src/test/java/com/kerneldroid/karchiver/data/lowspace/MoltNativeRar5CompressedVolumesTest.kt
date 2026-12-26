package com.kerneldroid.karchiver.data.lowspace

import com.kerneldroid.karchiver.data.RustBridge
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.CRC32

class MoltNativeRar5CompressedVolumesTest {
    @get:Rule val tmp = TemporaryFolder()
    private val capacity = 16384
    private fun payload(i: Int): ByteArray {
        val random = (0 until 196).flatMap { j ->
            MessageDigest.getInstance("SHA-256").digest("Molt native compressed volume $i:$j".toByteArray()).asIterable()
        }.toByteArray()
        return random + "Native RAR5 split compressed member proof.\n".repeat(100).toByteArray().copyOf(8192 - random.size)
    }
    private fun name(i: Int) = "item-${i.toString().padStart(2, '0')}.bin"

    /** Actual vendor RAR 7.30: -m3 -s- -md1m -tsm+ -qo- -v16384b.
     * 28 native volumes, 70 independent compressed members, 27 physical spans. */
    private fun parts(): List<File> {
        val bytes = checkNotNull(javaClass.getResourceAsStream("/molt/native-rar5-compressed-volumes.bin")).use { it.readBytes() }
        val root = tmp.newFolder()
        return (bytes.indices step capacity).mapIndexed { i, offset ->
            File(root, "archive.part${(i + 1).toString().padStart(2, '0')}.rar").apply {
                writeBytes(bytes.copyOfRange(offset, minOf(bytes.size, offset + capacity)))
            }
        }
    }

    @Test fun actualIndependentCompressedVolumeMembersDecodeAndResumeWithoutSyntheticFileWrites() {
        assumeTrue(RustBridge.isLoaded())
        val parts = parts()
        val source = parts.first()
        val ids = parts.map(::directNamedIdentity)
        val parsed = MoltSplitArchiveAccess.open(source, false).use { access ->
            MoltRar5Volumes.parse(access, capacity.toLong(), LowSpaceLimits())
        }
        assertEquals(70, parsed.entries.size)
        assertEquals(27, parsed.entries.count { it.rarStoredParts!!.size > 1 })
        assertTrue(parsed.entries.all { it.rarVolumeCompressedHeader != null && it.rar5Encoded })
        val dest = tmp.newFolder()
        val journal = tmp.newFolder()
        val engine = LowSpaceZipEngine(journal)
        var pause = false
        val first = engine.run(source, dest, true, onProgress = {
            if (it.phase == LowSpacePhase.SHRINKING) pause = true
        }, isCancelled = { pause })
        assertTrue(first.toString(), first is LowSpaceRunResult.Paused)
        assertEquals(64, (first as LowSpaceRunResult.Paused).filesDone)
        assertEquals(6, engine.inspect(source, dest).fileCount)
        val done = LowSpaceZipEngine(journal).resumePendingJob(expectedArchive = source, expectedDestination = dest)
        assertTrue(done.toString(), done is LowSpaceRunResult.Completed)
        assertFalse((done as LowSpaceRunResult.Completed).deletedEmptyZip)
        assertEquals(ids, parts.map(::directNamedIdentity))
        assertTrue(parts.drop(1).all { it.length() == 0L })
        assertEquals(LowSpaceFailure.EMPTY, engine.inspect(source, dest).failure)
        assertEquals(70, dest.listFiles()!!.size)
        repeat(70) { i ->
            val out = File(dest, name(i))
            assertArrayEquals(out.name, payload(i), out.readBytes())
            assertEquals(1_704_164_645_000L + i, Files.getLastModifiedTime(out.toPath()).toMillis())
        }
    }

    @Test fun changedCompressedPackedContinuationRefusesBeforePublishingAndLeavesVolumesExact() {
        assumeTrue(RustBridge.isLoaded())
        val parts = parts()
        val source = parts.first()
        val fragment = MoltSplitArchiveAccess.open(source, false).use { access ->
            MoltRar5Volumes.parse(access, capacity.toLong(), LowSpaceLimits()).entries.last {
                it.rarStoredParts!!.any { part -> part.packedCrc != null && part.length > 0L }
            }.rarStoredParts!!.first { it.packedCrc != null && it.length > 0L }
        }
        RandomAccessFile(parts[(fragment.offset / capacity).toInt()], "rw").use { io ->
            val at = fragment.offset % capacity
            io.seek(at); val byte = io.read(); io.seek(at); io.write(byte xor 0x40)
        }
        val before = parts.map(File::readBytes)
        val ids = parts.map(::directNamedIdentity)
        val dest = tmp.newFolder()
        val result = LowSpaceZipEngine(tmp.newFolder()).run(source, dest, false)
        assertEquals(result.toString(), LowSpaceFailure.VERIFY_FAILED, (result as LowSpaceRunResult.Failed).failure)
        assertTrue(result.detail.orEmpty().contains("packed CRC"))
        assertEquals(ids, parts.map(::directNamedIdentity))
        parts.forEachIndexed { i, part -> assertArrayEquals(part.name, before[i], part.readBytes()) }
        assertTrue(dest.walkTopDown().none(File::isFile))
    }

    private fun vint(value: Int): ByteArray {
        var rest = value
        val out = ByteArrayOutputStream()
        while (rest >= 128) { out.write((rest and 127) or 128); rest = rest ushr 7 }
        out.write(rest)
        return out.toByteArray()
    }
    private fun word(value: Long) = ByteArray(4) { (value ushr (8 * it)).toByte() }
    private fun crc(bytes: ByteArray) = CRC32().apply { update(bytes) }.value
    private fun header(body: ByteArray) = (vint(body.size) + body).let { word(crc(it)) + it }
    private fun syntheticVolume(paths: List<String>): ByteArray {
        // One physical final native volume with a simple volume main header
        // and valid independent Store records, used only for admission bounds.
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(82, 97, 114, 33, 26, 7, 1, 0))
        out.write(header(byteArrayOf(1, 4, 1)))
        for (path in paths) {
            val bytes = path.toByteArray()
            val data = byteArrayOf(7)
            val body = byteArrayOf(2, 2, 1, 4, 1) + vint(0x81a4) + word(crc(data)) +
                byteArrayOf(0, 1) + vint(bytes.size) + bytes
            out.write(header(body)); out.write(data)
        }
        out.write(MoltRar5Volumes.endHeader)
        return out.toByteArray()
    }
    private fun source(bytes: ByteArray) = object : RandomAccessSource {
        override val length = bytes.size.toLong()
        override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
            bytes.copyInto(buffer, dstOffset, offset.toInt(), offset.toInt() + count)
        }
        override fun close() = Unit
    }

    @Test fun encodedPathAndPotentialAncestorKeysAreBoundedBeforeOutput() {
        val tooLong = syntheticVolume(listOf("a/".repeat(2100) + "x"))
        assertThrows(LowSpaceException::class.java) {
            MoltRar5Volumes.parse(source(tooLong), tooLong.size.toLong(), LowSpaceLimits())
        }
        val manyAncestors = syntheticVolume(List(20) { i -> "root$i/" + "a/".repeat(2000) + "x" })
        val failure = assertThrows(LowSpaceException::class.java) {
            MoltRar5Volumes.parse(source(manyAncestors), manyAncestors.size.toLong(), LowSpaceLimits())
        }
        assertTrue(failure.message.orEmpty().contains("heap budget"))
    }
}
