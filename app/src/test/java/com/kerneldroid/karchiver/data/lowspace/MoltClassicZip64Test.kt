package com.kerneldroid.karchiver.data.lowspace

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class MoltClassicZip64Test {
    @get:Rule val temp = TemporaryFolder()

    private fun newFixture() = MoltClassicZipTest.fixture(temp.newFolder(), "classic-split-zip64-fixture.zip")

    @Test fun stockInfoZipForcedZip64RetainsFixedEndAndResumes() {
        val final = newFixture()
        val original = MoltClassicZipTest.lengths(final)
        val dest = temp.newFolder()
        val journal = temp.newFolder()
        val id = MoltClassicZipAccess.namedIdentity(final).toString()
        val engine = LowSpaceZipEngine(journal, expectedDirectIdentity = id)
        val plan = engine.inspect(final, dest)
        assertTrue(plan.toString(), plan.eligible && plan.usesZip64)
        assertEquals(72, plan.fileCount)
        var pause = false
        val first = engine.run(final, dest,
            onProgress = { if (it.phase == LowSpacePhase.SHRINKING) pause = true },
            isCancelled = { pause })
        assertTrue(first.toString(), first is LowSpaceRunResult.Paused)
        MoltClassicZipAccess.open(final, false).use { source ->
            val parsed = LowSpaceZipFormat.parse(source)
            assertTrue(parsed.usesZip64)
            assertEquals(8, parsed.physicalEntries.size)
            assertArrayEquals(MoltClassicZipTest.comment, parsed.archiveComment)
        }
        val remaining = MoltClassicZipTest.lengths(final)
        assertTrue(remaining.sum() < original.sum() && remaining.dropLast(1).drop(1).any { it == 0L })
        val committed = (engine.pendingJobStatus() as LowSpacePendingStatus.Pending).job
        assertEquals(MoltRecoveryStage.COMMITTED_REMAINDER, committed.recoveryStage)
        val completed = engine.resumePendingJob(expectedArchive = final, expectedDestination = dest,
            expectedGeneration = committed.journalGeneration)
        assertTrue(completed.toString(), completed is LowSpaceRunResult.Completed)
        MoltClassicZipTest.verifyAll(dest)
        assertEquals(id, MoltClassicZipAccess.namedIdentity(final).toString())
        assertEquals(listOf(4L) + List(original.size - 2) { 0L } + (22L + MoltClassicZipTest.comment.size),
            MoltClassicZipTest.lengths(final))
        assertFalse((completed as LowSpaceRunResult.Completed).deletedEmptyZip)
    }

    @Test fun tornZip64FinalDirectoryAndVolumeCutsRecoverWithoutChangingOffsetWidth() {
        repeat(2) { afterParts ->
            val final = newFixture()
            val dest = temp.newFolder()
            val journal = temp.newFolder()
            val intent = MoltClassicZipTest.prepare(final, dest, journal, retain = 8)
            val proof = requireNotNull(intent.classic)
            MoltClassicZipTest.tear(final, intent, afterParts)
            val engine = LowSpaceZipEngine(journal)
            val target = proof.parts.map { it.newLength }
            val recovered = engine.resumePendingJob(expectedArchive = final, expectedDestination = dest,
                isCancelled = { MoltClassicZipTest.lengths(final) == target })
            assertTrue(recovered.toString(), recovered is LowSpaceRunResult.Paused)
            MoltClassicZipAccess.open(final, false).use {
                val parsed = LowSpaceZipFormat.parse(it)
                assertTrue(parsed.usesZip64)
                assertEquals(8, parsed.physicalEntries.size)
            }
            val result = engine.resumePendingJob(expectedArchive = final, expectedDestination = dest)
            assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
            MoltClassicZipTest.verifyAll(dest)
        }
    }

    @Test fun fixedZip64LocatorAndLegacyEndMustAgree() {
        val final = newFixture()
        val dest = temp.newFolder()
        val before = MoltClassicZipTest.bytes(final)
        val original = final.readBytes()
        val eocd = original.size - 22 - MoltClassicZipTest.comment.size
        val locator = eocd - 20
        val eocd64 = locator - 56
        val engine = LowSpaceZipEngine(temp.newFolder())
        for (offset in listOf(locator + 8, eocd64 + 4, eocd + 6)) {
            final.writeBytes(original.copyOf().also { it[offset] = (it[offset].toInt() xor 1).toByte() })
            assertFalse("accepted altered footer byte at $offset", engine.inspect(final, dest).eligible)
            assertTrue(engine.run(final, dest) is LowSpaceRunResult.Failed)
            assertTrue(dest.listFiles()!!.isEmpty())
        }
        final.writeBytes(original)
        MoltClassicZipTest.verifyUnchanged(before, final)
    }

    /** Synthetic header geometry only; no giant decoded output or physical
     * archive allocation is needed to exercise both 64-bit address slots.
     * The real sparse >4 GiB fixture is an independent host QA case. */
    @Test fun wideNormalizedOffsetUsesExistingZip64SlotOrRefuses() {
        fun trailer(wide: Boolean): ByteArray {
            val name = "tail.bin".toByteArray()
            val extra = if (wide) 4 + 8 + 4 else 0
            val cdSize = 46 + name.size + extra
            val cd = ByteBuffer.allocate(cdSize + 76 + 22).order(ByteOrder.LITTLE_ENDIAN)
            cd.putInt(0x02014b50).putShort(45).putShort(45)
                .putShort(0).putShort(0).putInt(0).putInt(0).putInt(1).putInt(1)
                .putShort(name.size.toShort()).putShort(extra.toShort()).putShort(0)
                .putShort(if (wide) (-1).toShort() else 2.toShort()).putShort(0).putInt(0)
                .putInt(if (wide) -1 else 8).put(name)
            if (wide) cd.putShort(1).putShort(12).putLong(8).putInt(2)
            cd.putInt(0x06064b50).putLong(44).putShort(45).putShort(45)
                .putInt(2).putInt(2).putLong(1).putLong(1).putLong(cdSize.toLong()).putLong(128)
                .putInt(0x07064b50).putInt(2).putLong(128L + cdSize).putInt(3)
                .putInt(0x06054b50).putShort(2).putShort(2).putShort(1).putShort(1)
                .putInt(cdSize).putInt(-1).putShort(0)
            return cd.array()
        }
        val physical = trailer(true)
        val lengths = listOf(1L shl 31, 1L shl 31, 128L + physical.size)
        val normalized = MoltClassicZipAccess.normalizeTrailer(physical, lengths, 128)
        val bb = ByteBuffer.wrap(normalized).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(-1, bb.getInt(42))
        assertEquals(-1, bb.getShort(34).toInt())
        val slot = 46 + "tail.bin".length + 4
        assertEquals((1L shl 32) + 4, bb.getLong(slot))
        assertEquals(0, bb.getInt(slot + 8))
        val e64 = normalized.size - 22 - 76
        assertEquals((1L shl 32) + 124, bb.getLong(e64 + 48))
        assertEquals((1L shl 32) + 124 + e64, bb.getLong(e64 + 56 + 8))
        assertEquals(1, bb.getInt(e64 + 56 + 16))
        val narrow = trailer(false)
        val failure = assertThrows(LowSpaceException::class.java) {
            MoltClassicZipAccess.normalizeTrailer(narrow, lengths.dropLast(1) + (128L + narrow.size), 128)
        }
        assertEquals(LowSpaceFailure.MULTI_VOLUME, failure.failure)
        // Missing required ZIP64 field, an impossible disk ordinal, and
        // a value beyond signed Long must all be refused before any plan.
        for (bad in listOf(
            physical.copyOf().also { it[46 + "tail.bin".length] = 2 },
            physical.copyOf().also { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putInt(slot + 8, 3) },
            physical.copyOf().also { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putLong(slot, -1L) }
        )) {
            assertThrows(LowSpaceException::class.java) {
                MoltClassicZipAccess.normalizeTrailer(bad, lengths, 128)
            }
        }
    }
}
