package com.kerneldroid.karchiver.data.lowspace

import java.io.File
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MoltSevenZSolidGroupTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun source(bytes: ByteArray) = object : RandomAccessSource {
        override val length = bytes.size.toLong()
        override fun close() = Unit
        override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
            bytes.copyInto(buffer, dstOffset, offset.toInt(), offset.toInt() + count)
        }
    }

    // Re-index the ten real vendor frames from the repository's existing
    // fixture, keeping the payload unchanged. Frame 0 is eighty 64-KiB files;
    // the next two frames are ONE 10-MiB file. The digests below were obtained
    // independently from the original plaintext (see resources/molt/README).
    private fun fixture(wrongFileCrc: Boolean = false, wrongPackedCrc: Boolean = false): ByteArray {
        val original = checkNotNull(javaClass.getResourceAsStream("/molt/brotli-aligned-solid.7z")).use { it.readBytes() }
        val layout = LowSpaceSevenZ.parse(source(original), LowSpaceLimits())
        val first = layout.entries.first()
        val sizes = List(80) { 65536L } + (10L shl 20) + List(7) { 5L shl 20 }
        val end = first.memberEndOffset
        val packedCrc = java.util.zip.CRC32().apply {
            update(original, first.dataOffset.toInt(), (end - first.dataOffset).toInt())
        }.value
        val folder = checkNotNull(first.sevenZ).copy(sizes = sizes,
            packedCrcs = listOf(if (wrongPackedCrc) packedCrc xor 1L else packedCrc))
        val members = sizes.mapIndexed { i, size ->
            val crc = when {
                i < 80 -> CHUNK_CRC
                i == 80 -> 3732383524L
                else -> checkNotNull(layout.entries[i - 78].crc32)
            }
            first.copy(relativePath = "part-$i", size = size, substream = i, sevenZ = folder,
                crc32 = if (wrongFileCrc && i == 73) crc xor 1L else crc)
        }
        val trailer = LowSpaceSevenZ.trailer(members, end, null, null, {})
        return trailer.prefix + original.copyOfRange(LowSpaceSevenZ.PREFIX_SIZE, end.toInt()) + trailer.bytes
    }

    @Test fun groupedFramesReduceSpaceAndRemainRecoverableAfterRestart() {
        assumeTrue("native decoder unavailable", LowSpaceRustBridge.isAvailable())
        val bytes = fixture()
        val before = LowSpaceSevenZ.parse(source(bytes), LowSpaceLimits())
        assertEquals(88, before.entries.size)
        assertSame(before.entries.first().sevenZ, before.entries.last().sevenZ)
        val projected = MoltSevenZBrotliRestart.project(source(bytes), before, LowSpaceLimits()) {}
        val blocks = projected.entries.filter { it.substream == 0 }
        assertEquals(9, blocks.size)
        assertEquals(80, blocks[0].sevenZ!!.sizes.size)
        assertEquals(10L shl 20, blocks[1].size)
        assertEquals(sha256Hex(bytes), MoltSevenZBrotliRestart.bindSource(source(bytes), projected) {})

        val archive = tmp.newFile().apply { writeBytes(bytes) }
        val dest = tmp.newFolder()
        val wal = tmp.newFolder()
        var stop = false
        val paused = LowSpaceZipEngine(wal).run(archive, dest, false, onProgress = {
            if (it.phase == LowSpacePhase.SHRINKING) stop = true
        }, isCancelled = { stop })
        assertTrue(paused.toString(), paused is LowSpaceRunResult.Paused)
        assertTrue(archive.length() < bytes.size)
        val remainder = LowSpaceSevenZ.parse(source(archive.readBytes()), LowSpaceLimits())
        assertEquals(88 - (paused as LowSpaceRunResult.Paused).filesDone, remainder.entries.size)
        assertTrue(remainder.entries.size >= 80)
        assertEquals(80, remainder.entries.first().sevenZ!!.sizes.size)
        val fresh = LowSpaceZipEngine(wal)
        val pending = checkNotNull(fresh.loadPendingJob())
        val retained = archive.readBytes()
        val altered = retained.clone().apply { this[100] = (this[100].toInt() xor 1).toByte() }
        archive.writeBytes(altered)
        val refused = fresh.resumePendingJob(expectedArchive = archive, expectedDestination = dest,
            expectedGeneration = pending.journalGeneration)
        assertEquals(refused.toString(), LowSpaceFailure.SOURCE_CHANGED, (refused as LowSpaceRunResult.Failed).failure)
        assertArrayEquals(altered, archive.readBytes())
        archive.writeBytes(retained)
        val done = fresh.resumePendingJob(expectedArchive = archive, expectedDestination = dest,
            expectedGeneration = pending.journalGeneration)
        assertTrue(done.toString(), done is LowSpaceRunResult.Completed)
        assertEquals(34L, archive.length())
        assertNull(fresh.loadPendingJob())
        assertEquals(88, dest.listFiles()!!.size)
        val sha = sha256Digest()
        val buf = ByteArray(65536)
        before.entries.forEach { m ->
            val f = File(dest, m.relativePath)
            assertEquals(m.size, f.length())
            f.inputStream().use { stream ->
                while (true) {
                    val n = stream.read(buf)
                    if (n < 0) break
                    sha.update(buf, 0, n)
                }
            }
        }
        assertEquals("ddedc76149c48ed84a3d80448d0157c852ce375227887132396ace4da0f51db3", sha.digest().toHex())
    }

    @Test fun aBadMemberOrPackedCrcCannotAuthorizeACut() {
        assumeTrue("native decoder unavailable", LowSpaceRustBridge.isAvailable())
        for (bytes in listOf(fixture(wrongFileCrc = true), fixture(wrongPackedCrc = true))) {
            assertRefused(bytes)
        }
    }

    private fun assertRefused(bytes: ByteArray) {
        val parsed = LowSpaceSevenZ.parse(source(bytes), LowSpaceLimits())
        assertSame(parsed, MoltSevenZBrotliRestart.project(source(bytes), parsed, LowSpaceLimits()) {})
        val archive = tmp.newFile().apply { writeBytes(bytes) }
        val dest = tmp.newFolder()
        val result = LowSpaceZipEngine(tmp.newFolder()).run(archive, dest, false)
        assertTrue(result.toString(), result is LowSpaceRunResult.Failed)
        assertArrayEquals(bytes, archive.readBytes())
        assertTrue(dest.listFiles()!!.isEmpty())
    }

    @Test fun manySmallCutsAfterALargePrefixHaveABoundedProofBudget() {
        // Exercise the actual index writer and cut-image admission without
        // allocating giant payloads. Every individual extent would shrink.
        val mib = 1024L * 1024
        var at = LowSpaceSevenZ.PREFIX_SIZE.toLong()
        val members = (0 until 60).map { i ->
            val length = if (i == 0) 75 * mib else mib / 2
            val folder = SevenZFolder(byteArrayOf(1, 1, 0), LowSpaceSevenZ.encodedSize(length), true)
            StoredMember("f$i", false, at, at, length, at + length, 0L, sevenZ = folder)
                .also { at += length }
        }
        val prefix = members.take(32)
        assertTrue(MoltSevenZBrotliRestart.permitsRewrites(prefix, prefix.last().memberEndOffset + 65536) {})
        assertFalse(MoltSevenZBrotliRestart.permitsRewrites(members, at + 65536) {})
    }

    private companion object {
        const val CHUNK_CRC = 444100343L
    }
}
