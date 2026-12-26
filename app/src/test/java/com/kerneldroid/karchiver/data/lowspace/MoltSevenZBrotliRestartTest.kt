package com.kerneldroid.karchiver.data.lowspace

import java.io.File
import java.io.IOException
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MoltSevenZBrotliRestartTest {
    @get:Rule val tmp = TemporaryFolder()
    private val hashes = listOf(
        "5d68d1af6e2bf69107bd50b696609a9896120894458d20f4f6dcaa3abb02f51d",
        "e29339f1b63c0b3ff9da8b657c6b152c8e183366e2302b06f3690c7f10f0bbdf",
        "ce970e94ff374ee0504250ebd10525b2b4c017e4ad69eafcf819ea5a93784901",
        "8f673f0eb484601dc806a03130b481922474e8bab372a6cdff502c7d34df45a6",
        "7962ba0fe4512e170245a070c5b46d666d14e94b21d4d4253bccd84b5988d0ba",
        "7b87eaade1005f80ec77f12c75d534f85c3250f7696b101b8c430b43bbb7e079",
        "b85098e38272d139b526b117741d7be330899ee9a0a40602da5fb10405236885",
        "88e29319f7e4f211e2aec2ff54537fe4fcf439f5fe0d8cdfbc0038957e5556aa",
        "ffd999ec851569e0df1b1f7468e9264f214cacd0005966281179924af63efc8f",
        "614be9098f8fa98c2fabb5ebdf02755948d73e3769aa53328afef51b7f371cb1"
    )
    private fun fixture(aligned: Boolean = true) = checkNotNull(javaClass.getResourceAsStream(
        "/molt/brotli-${if (aligned) "aligned" else "unaligned"}-solid.7z")) .use { it.readBytes() }
    private fun source(data: ByteArray) = object : RandomAccessSource {
        override val length = data.size.toLong()
        override fun close() = Unit
        override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
            data.copyInto(buffer, dstOffset, offset.toInt(), offset.toInt()+count)
        }
    }
    private fun verifyOutputs(dest: File) {
        assertEquals(10, dest.listFiles()!!.size)
        hashes.forEachIndexed { i, hash ->
            val f = File(dest, "member-%02d.bin".format(i))
            assertEquals(5L * 1024 * 1024, f.length())
            assertEquals(hash, f.inputStream().use { input ->
                val md = sha256Digest()
                val buf = ByteArray(65536)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    md.update(buf, 0, n)
                }
                md.digest().toHex()
            })
        }
    }

    @Test fun alignedFramesBecomeIndependentOnlyAfterExactProof() {
        org.junit.Assume.assumeTrue("native decoder unavailable", LowSpaceRustBridge.isAvailable())
        val original = fixture()
        val src = source(original)
        val atomic = LowSpaceSevenZ.parse(src, LowSpaceLimits())
        assertEquals(10, atomic.entries.size)
        assertSame(atomic.entries.first().sevenZ, atomic.entries.last().sevenZ)
        val projected = MoltSevenZBrotliRestart.project(src, atomic, LowSpaceLimits()) {}
        assertEquals(10, projected.entries.size)
        assertTrue(projected.entries.all { member ->
            val f = checkNotNull(member.sevenZ)
            member.substream == 0 && f.sizes.isEmpty() && f.packedCrcs.singleOrNull() != null && f.restartPackedSha != null
        })
        assertTrue(projected.entries.zipWithNext().all { (a,b) -> a.memberEndOffset == b.memberStartOffset })
        assertEquals(sha256Hex(original), MoltSevenZBrotliRestart.bindSource(src, projected) {})
        val altered = original.clone().apply { this[40] = (this[40].toInt() xor 1).toByte() }
        val error = assertThrows(LowSpaceException::class.java) {
            MoltSevenZBrotliRestart.bindSource(source(altered), projected) {}
        }
        assertEquals(LowSpaceFailure.SOURCE_CHANGED, error.failure)
        // A malformed frame or mismatched geometry cannot authorize projection.
        val bad = original.clone().apply { this[100] = (this[100].toInt() xor 128).toByte() }
        assertSame(atomic, MoltSevenZBrotliRestart.project(source(bad), atomic, LowSpaceLimits()) {})
    }

    @Test fun cancelDuringProofNeverChangesSource() {
        org.junit.Assume.assumeTrue("native decoder unavailable", LowSpaceRustBridge.isAvailable())
        val bytes = fixture()
        val original = bytes.clone()
        val layout = LowSpaceSevenZ.parse(source(bytes), LowSpaceLimits())
        var checks = 0
        val failure = assertThrows(LowSpaceException::class.java) {
            MoltSevenZBrotliRestart.project(source(bytes), layout, LowSpaceLimits()) {
                if (++checks >= 30) throw LowSpaceException(LowSpaceFailure.CANCELLED, "cancelled")
            }
        }
        assertEquals(LowSpaceFailure.CANCELLED, failure.failure)
        assertArrayEquals(original, bytes)
    }

    @Test fun unalignedVendorFolderRemainsAtomicAndExtractable() {
        org.junit.Assume.assumeTrue("native decoder unavailable", LowSpaceRustBridge.isAvailable())
        val bytes = fixture(false)
        val layout = LowSpaceSevenZ.parse(source(bytes), LowSpaceLimits())
        assertEquals(2, layout.entries.size)
        assertSame(layout.entries[0].sevenZ, layout.entries[1].sevenZ)
        assertSame(layout, MoltSevenZBrotliRestart.project(source(bytes), layout, LowSpaceLimits()) {})
        // Forged hints that appear to align the frames to 4/6 MiB are not
        // proof. The actual decoder must confirm length and CRC.
        val forged = bytes.clone()
        val firstPacked = java.nio.ByteBuffer.wrap(bytes, 40, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int
        val secondHeader = 32 + 16 + firstPacked
        forged[46] = 64
        forged[secondHeader+14] = 96
        assertSame(layout, MoltSevenZBrotliRestart.project(source(forged), layout, LowSpaceLimits()) {})
        val archive = tmp.newFile().apply { writeBytes(bytes) }
        val dest = tmp.newFolder()
        val done = LowSpaceZipEngine(tmp.newFolder()).run(archive, dest, false)
        assertTrue(done.toString(), done is LowSpaceRunResult.Completed)
        assertEquals("387ba00e0d07ad1ff4a6c61c7460b9f2429ef40176a2f1c8f364102da9bc7bf6", sha256Hex(File(dest,"file-0.bin").readBytes()))
        assertEquals("5c59ac0ff604fcf9c66f2a416d6b536195e4768f7f12dba7e405cb11afa636c5", sha256Hex(File(dest,"file-1.bin").readBytes()))
        assertEquals(34L, archive.length())
    }

    @Test fun actualPartialCutAndCommittedTamperProtection() {
        org.junit.Assume.assumeTrue("native decoder unavailable", LowSpaceRustBridge.isAvailable())
        val bytes = fixture()
        val archive = tmp.newFile().apply { writeBytes(bytes) }
        val dest = tmp.newFolder()
        val journal = tmp.newFolder()
        val engine = LowSpaceZipEngine(journal)
        var stop = false
        val paused = engine.run(archive, dest, false, onProgress = {
            if (it.phase == LowSpacePhase.SHRINKING) stop = true
        }, isCancelled = { stop })
        assertTrue(paused.toString(), paused is LowSpaceRunResult.Paused)
        assertEquals(6, (paused as LowSpaceRunResult.Paused).filesDone)
        assertTrue(archive.length() < bytes.size)
        val retained = archive.readBytes()
        val remainder = LowSpaceSevenZ.parse(source(retained), LowSpaceLimits())
        assertEquals(4, remainder.entries.size)
        assertTrue(remainder.entries.all { it.substream == 0 && it.sevenZ?.packedCrcs?.singleOrNull() != null })
        val pending = checkNotNull(engine.loadPendingJob())
        assertEquals(MoltRecoveryStage.COMMITTED_REMAINDER, pending.recoveryStage)
        val tampered = retained.clone().apply { this[100] = (this[100].toInt() xor 1).toByte() }
        archive.writeBytes(tampered)
        val refused = engine.resumePendingJob(expectedArchive = archive, expectedDestination = dest,
            expectedGeneration = pending.journalGeneration)
        assertEquals(refused.toString(), LowSpaceFailure.SOURCE_CHANGED, (refused as LowSpaceRunResult.Failed).failure)
        assertArrayEquals(tampered, archive.readBytes())
        assertEquals(6, dest.listFiles()!!.size)
        archive.writeBytes(retained)
        val done = engine.resumePendingJob(expectedArchive = archive, expectedDestination = dest,
            expectedGeneration = pending.journalGeneration)
        assertTrue(done.toString(), done is LowSpaceRunResult.Completed)
        verifyOutputs(dest)
        assertEquals(34L, archive.length())
        assertNull(engine.loadPendingJob())
    }

    private class CutAccess(override val archive: File, dest: File, val original: ByteArray,
                            val mutateRetained: Boolean): LowSpaceArchiveAccess {
        override val inode = 834L
        override val device = (Files.getAttribute(dest.toPath(), "unix:dev") as Number).toLong()
        override val identity = "test:$device:$inode"
        var bytes = original.clone()
        var interrupt = true
        var truncates = 0
        override val length get() = bytes.size.toLong()
        override fun verifyNamedSource() = true
        override fun close() = Unit
        override fun sync() = Unit
        override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
            bytes.copyInto(buffer, dstOffset, offset.toInt(), offset.toInt()+count)
        }
        override fun writeFully(offset: Long, buffer: ByteArray, srcOffset: Int, count: Int) {
            if (offset == 0L && interrupt) {
                interrupt = false
                if (mutateRetained) {
                    buffer.copyInto(bytes, 0, srcOffset, srcOffset+count)
                    bytes[100] = (bytes[100].toInt() xor 1).toByte()
                    return
                }
                buffer.copyInto(bytes, 0, srcOffset, srcOffset+14)
                throw IOException("simulated torn 7z start header")
            }
            buffer.copyInto(bytes, offset.toInt(), srcOffset, srcOffset+count)
        }
        override fun truncate(newLength: Long) { truncates++; bytes = bytes.copyOf(newLength.toInt()) }
    }

    @Test fun tornStartHeaderCanReplayOrRollback() {
        org.junit.Assume.assumeTrue("native decoder unavailable", LowSpaceRustBridge.isAvailable())
        val bytes = fixture()
        for (rollback in listOf(true,false)) {
            val dest = tmp.newFolder()
            val journal = tmp.newFolder()
            val archive = File(tmp.root, "missing/aligned.7z")
            val access = CutAccess(archive, dest, bytes, false)
            val engine = LowSpaceZipEngine(journal, archiveAccess = access)
            val failed = engine.run(archive, dest, false)
            assertTrue(failed.toString(), failed is LowSpaceRunResult.Failed)
            assertEquals(bytes.size.toLong(), access.length)
            assertEquals(0, access.truncates)
            val pending = checkNotNull(engine.loadPendingJob())
            assertEquals(MoltRecoveryStage.CUT_INTENT, pending.recoveryStage)
            if (rollback) {
                assertEquals(LowSpaceRecoveryResult.RolledBack, engine.rollbackPendingCut(archive, dest,
                    expectedGeneration = pending.journalGeneration))
                assertArrayEquals(bytes, access.bytes)
            } else {
                val done = engine.resumePendingJob(expectedArchive = archive, expectedDestination = dest,
                    expectedGeneration = pending.journalGeneration)
                assertTrue(done.toString(), done is LowSpaceRunResult.Completed)
                verifyOutputs(dest)
                assertEquals(34L, access.length)
            }
        }
    }

    @Test fun retainedPackedMutationAfterHeaderWriteNeverTruncates() {
        org.junit.Assume.assumeTrue("native decoder unavailable", LowSpaceRustBridge.isAvailable())
        val bytes = fixture()
        val dest = tmp.newFolder()
        val archive = File(tmp.root, "missing/mutated.7z")
        val access = CutAccess(archive, dest, bytes, true)
        val engine = LowSpaceZipEngine(tmp.newFolder(), archiveAccess = access)
        val failed = engine.run(archive, dest, false)
        assertEquals(failed.toString(), LowSpaceFailure.SOURCE_CHANGED, (failed as LowSpaceRunResult.Failed).failure)
        assertEquals(0, access.truncates)
        assertEquals(bytes.size.toLong(), access.length)
        val pending = checkNotNull(engine.loadPendingJob())
        val refused = engine.rollbackPendingCut(archive, dest, expectedGeneration = pending.journalGeneration)
        assertNotEquals(LowSpaceRecoveryResult.RolledBack, refused)
        access.bytes[100] = bytes[100]
        assertEquals(LowSpaceRecoveryResult.RolledBack, engine.rollbackPendingCut(archive, dest,
            expectedGeneration = pending.journalGeneration))
        assertArrayEquals(bytes, access.bytes)
    }
}
