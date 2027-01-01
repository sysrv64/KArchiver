package com.kerneldroid.karchiver.data.lowspace

import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.CRC32

class MoltSevenZLzma2GroupsTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun fixture(kind: String): ByteArray {
        if (kind !in setOf("bridge", "wide-bridge", "mixed-bridge", "over-limit-bridge")) return checkNotNull(
            javaClass.getResourceAsStream("/molt/lzma2-groups-$kind.7z")
        ).use { it.readBytes() }
        // Change only the file index of a stock continuous LZMA2 stream.
        // Shift only the file boundaries, keeping the original packed bytes.
        // Lengths and CRCs computed from the generator's original data using
        // Python's independent liblzma decoder (no Molt implementation).
        val bytes = fixture("replay")
        val original = LowSpaceSevenZ.parse(view(bytes), LowSpaceLimits()).entries
        val first = original.first()
        val (sizes, crcs) = when (kind) {
            // Each carry is relative to a different non-reset chunk.
            "wide-bridge" -> listOf(100001L, 4122708L, 4173552L, 4186651L) to
                listOf(2006350649L, 3213421463L, 1703973920L, 2007603658L)
            "mixed-bridge" -> listOf(100001L, 4089957L, 4206303L, 4186651L) to
                listOf(2006350649L, 93614664L, 1623275494L, 2007603658L)
            "over-limit-bridge" -> listOf(100001L, 4122709L, 4189936L, 4170266L) to
                listOf(2006350649L, 2925627601L, 4155127636L, 2826550037L)
            else -> listOf(100001L, 4089957L, 4189972L, 4202982L) to
                listOf(2006350649L, 93614664L, 1906978176L, 4035429462L)
        }
        val folder = first.sevenZ!!.copy(sizes = sizes)
        val rows = original.mapIndexed { i, m -> m.copy(size = sizes[i], crc32 = crcs[i], sevenZ = folder) }
        val end = first.memberEndOffset
        val trailer = LowSpaceSevenZ.trailer(rows, end, null, null, {})
        return trailer.prefix + bytes.copyOfRange(first.dataOffset.toInt(), end.toInt()) + trailer.bytes
    }

    private fun view(input: ByteArray) = object : RandomAccessSource {
        override val length = input.size.toLong()
        override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
            input.copyInto(buffer, dstOffset, offset.toInt(), offset.toInt() + count)
        }
        override fun close() = Unit
    }

    private fun hashes(kind: String): List<String> = listOf("93b345da0da5a0a6c88650d8406094dd38afca257e297d80dcc669a140f9da7d") +
        if (kind == "replay") listOf(
            "f604e53d4cb0d193f3dfa0fddd1e4340ebfaf74a6bb6952cf87ddc949a08b298",
            "a9925c434f6335a3dc9a20770e7ff10c10bb71dc221cba94c64f891bcf3582b5",
            "dc7646381229f64cd7255c4f524edc976fc8d45ab6fa8f071150bf63ed7e7c02"
        ) else if (kind == "bridge") listOf(
            "aa1151f95e9828998daa234c39b5ad10ea1e286160aa9e24e1e9723e882acbf9",
            "f6f791971d27e7deb3130c86d4c030b35e776803cf4682db9648d4238fa47235",
            "054929be9197b7a58f3051420f637942f804363a654f1a2f58c11a560a91604b"
        ) else if (kind == "wide-bridge") listOf(
            "95296f25ea6b79a3514db80faeae6de70bd69a2e01e2af598916625d2c946c32",
            "b48716958820fcf3cbc70171d568f879bc31edf6a2e368d15a813ee9c3f194bb",
            "21d4b140c305e12a1217a25688599009e341488ed3cb4bb89946189ff85d6c69"
        ) else listOf(
            "b1b5b69691b5e7752c5762719df63accc59635c6d0841068215be485904995e0",
            "0bdc8dd806533b7340e79d3289a0e063709b9b1bcd520a636df9ab2b3c859ae7",
            "a5d024aff262fcee4cb23512a7c7e8b865876ce54bf310e3c49c1107319bf524",
            "1009000217a255b9f8057ded4b48978dc9cf9e4825d0992a55299af412b80b50"
        )

    private fun exactOutputs(dir: File, hashes: List<String>) {
        assertEquals(hashes.size, dir.listFiles()!!.size)
        hashes.forEachIndexed { n, sha ->
            assertEquals(sha, sha256Hex(File(dir, "member$n.bin").readBytes()))
        }
    }

    // Reopen the new archive as one ordinary solid folder. No projection,
    // replay metadata, or previous private journal participates in this read.
    private fun verifyStandardRemainder(remainder: ByteArray, expected: List<String>) {
        val source = view(remainder)
        val entries = LowSpaceSevenZ.parse(source, LowSpaceLimits()).entries
        assertEquals(expected.size, entries.size)
        assertSame(entries.first().sevenZ, entries.last().sevenZ)
        assertFalse(checkNotNull(entries.first().sevenZ).lzma2Restart)
        val actual = mutableListOf<String>()
        val sha = sha256Digest()
        SevenZKeys(null).use { keys ->
            LowSpaceSevenZ.streamMembers(source, entries, keys, {}, {},
                { _, data, off, n -> sha.update(data, off, n) }, { actual += sha.digest().toHex() })
        }
        assertEquals(expected, actual)
    }

    private fun roundTrip(kind: String) {
        assumeTrue("native decoder unavailable", LowSpaceRustBridge.isAvailable())
        val bytes = fixture(kind)
        val expected = hashes(kind)
        val source = view(bytes)
        val original = LowSpaceSevenZ.parse(source, LowSpaceLimits())
        val plan = MoltSevenZLzma2Restart.project(source, original, LowSpaceLimits()) {}
        val groups = plan.entries.filter { it.substream == 0 }
        assertEquals(3, groups.size)
        assertEquals(2, groups.first().sevenZ!!.sizes.size)
        if (kind == "bridge") {
            assertEquals(listOf(21, 57, 1), groups.map { it.sevenZ!!.lzma2Replay!!.tail.size })
            assertEquals(listOf(0, 20, 56), groups.map { it.sevenZ!!.lzma2Replay!!.creditDeduction })
        } else if (kind == "wide-bridge") {
            assertEquals(listOf(32772, 16388, 1), groups.map { it.sevenZ!!.lzma2Replay!!.tail.size })
            assertEquals(listOf(0, 32771, 16387), groups.map { it.sevenZ!!.lzma2Replay!!.creditDeduction })
        }
        assertTrue(groups.drop(1).all { it.sevenZ!!.lzma2Replay!!.skip > 0 })
        assertEquals(sha256Hex(bytes), MoltSevenZBrotliRestart.bindSource(source, plan) {})

        val archive = tmp.newFile("$kind.7z").apply { writeBytes(bytes) }
        val dest = tmp.newFolder()
        val journal = tmp.newFolder()
        val engine = LowSpaceZipEngine(journal).also { it.availableSpaceCeiling = 30L shl 20 }
        var pause = false
        val first = engine.run(archive, dest, false, onProgress = {
            if (it.phase == LowSpacePhase.SHRINKING) pause = true
        }, isCancelled = { pause })
        assertTrue(first.toString(), first is LowSpaceRunResult.Paused && first.filesDone == 1)
        assertTrue(archive.length() < bytes.size)
        val remainder = archive.readBytes()
        verifyStandardRemainder(remainder, expected.dropLast(1))
        val fresh = LowSpaceZipEngine(journal).also { it.availableSpaceCeiling = 30L shl 20 }
        val pending = checkNotNull(fresh.loadPendingJob())
        assertEquals(MoltRecoveryStage.COMMITTED_REMAINDER, pending.recoveryStage)
        val changed = remainder.clone().also { it[65] = (it[65].toInt() xor 1).toByte() }
        archive.writeBytes(changed)
        val refused = fresh.resumePendingJob(expectedArchive = archive, expectedDestination = dest,
            expectedGeneration = pending.journalGeneration)
        assertTrue(refused.toString(), refused is LowSpaceRunResult.Failed)
        assertArrayEquals(changed, archive.readBytes())
        archive.writeBytes(remainder)
        val done = fresh.resumePendingJob(expectedArchive = archive, expectedDestination = dest,
            expectedGeneration = pending.journalGeneration)
        assertTrue(done.toString(), done is LowSpaceRunResult.Completed)
        assertEquals(34L, archive.length())
        exactOutputs(dest, expected)
    }

    @Test fun sharedDictionaryWithoutAnotherResetCanReclaimThreeGroups() = roundTrip("replay")
    @Test fun deltaStateIsRebuiltFromExactVerifiedInput() = roundTrip("delta")
    @Test fun x86BranchesAndTheirPrefixOffsetsSurviveARealCut() = roundTrip("bcj")
    @Test fun anUnalignedFileCutSealsTheExactDecodedCarry() = roundTrip("bridge")
    @Test fun widerCarryFallbackRetainsAStandardArchiveAndResumes() = roundTrip("wide-bridge")

    @Test fun wideningDoesNotAlterLegacyCandidateOrExceedCarryBudget() {
        assumeTrue("native decoder unavailable", LowSpaceRustBridge.isAvailable())
        val mixed = view(fixture("mixed-bridge"))
        val mixedLayout = LowSpaceSevenZ.parse(mixed, LowSpaceLimits())
        val mixedPlan = MoltSevenZLzma2Restart.project(mixed, mixedLayout, LowSpaceLimits()) {}
        val mixedGroups = mixedPlan.entries.filter { it.substream == 0 }
        assertEquals(listOf(21, 1), mixedGroups.map { it.sevenZ!!.lzma2Replay!!.tail.size })
        val overLimit = view(fixture("over-limit-bridge"))
        val original = LowSpaceSevenZ.parse(overLimit, LowSpaceLimits())
        assertSame(original, MoltSevenZLzma2Restart.project(overLimit, original, LowSpaceLimits()) {})
    }

    @Test fun originalPackCrcMustCoverTheRealEndMarker() {
        assumeTrue("native decoder unavailable", LowSpaceRustBridge.isAvailable())
        val bytes = fixture("replay")
        val base = LowSpaceSevenZ.parse(view(bytes), LowSpaceLimits())
        val first = base.entries.first()
        val start = first.dataOffset.toInt()
        val end = first.memberEndOffset.toInt()
        for (n in listOf(end - start, end - start - 1)) {
            val crc = CRC32().apply { update(bytes, start, n) }.value
            val folder = first.sevenZ!!.copy(packedCrcs = listOf(crc))
            val rows = base.entries.map { it.copy(sevenZ = folder) }
            val trailer = LowSpaceSevenZ.trailer(rows, end.toLong(), null, null, {})
            val modified = trailer.prefix + bytes.copyOfRange(start, end) + trailer.bytes
            val source = view(modified)
            val layout = LowSpaceSevenZ.parse(source, LowSpaceLimits())
            val projected = MoltSevenZLzma2Restart.project(source, layout, LowSpaceLimits()) {}
            if (n == end - start) assertEquals(3, projected.entries.count { it.substream == 0 })
            else assertSame(layout, projected)
        }
    }

    @Test fun fourRootBcj2SolidFolderNeverBorrowsOneStreamRestartCredit() {
        assumeTrue("native decoder unavailable", LowSpaceRustBridge.isAvailable())
        val original = checkNotNull(javaClass.getResourceAsStream("/molt/bcj2-large.7z")).use { it.readBytes() }
        val large = LowSpaceSevenZ.parse(view(original), LowSpaceLimits()).entries.single { it.relativePath == "nested/large.exe" }
        val packed = original.copyOfRange(large.dataOffset.toInt(), large.memberEndOffset.toInt())
        val sizes = listOf(3145728L, 6291573L)
        val four = large.sevenZ!!.copy(sizes = sizes)
        assertEquals(4, four.packedParts.size)
        assertEquals(-21, four.streamCodec)
        val end = LowSpaceSevenZ.PREFIX_SIZE.toLong() + packed.size
        val rows = sizes.mapIndexed { i, n -> large.copy(relativePath = "file$i", size = n,
            memberStartOffset = 32, dataOffset = 32, memberEndOffset = end, sevenZ = four,
            substream = i, crc32 = listOf(3803754879L, 604343220L)[i]) }
        val index = LowSpaceSevenZ.index(rows)
        val bytes = LowSpaceSevenZ.prefix(end, index) + packed + index
        val source = view(bytes)
        val layout = LowSpaceSevenZ.parse(source, LowSpaceLimits())
        assertSame(layout, MoltSevenZLzma2Restart.project(source, layout, LowSpaceLimits()) {})
        verifyStandardRemainder(bytes, listOf("398dd50702e2364537a55751b2f065248786b3fbc7205a537c8d013baf154e55",
            "14eee1f4b555cda90167c449cec428f1f4c9ec1646219fce90d672e487b75c3b"))
        val archive = tmp.newFile("bcj2.7z").apply { writeBytes(bytes) }
        val dest = tmp.newFolder()
        val engine = LowSpaceZipEngine(tmp.newFolder()).also { it.availableSpaceCeiling = 24L shl 20 }
        val failed = engine.run(archive, dest, false)
        assertTrue(failed.toString(), failed is LowSpaceRunResult.Failed && failed.failure == LowSpaceFailure.INSUFFICIENT_SPACE)
        assertArrayEquals(bytes, archive.readBytes())
        assertTrue(dest.listFiles()!!.isEmpty())
    }

    @Test fun reversibleCutRejectsAChangedCarryEvenWithMatchingJournalChecksumAndIndex() {
        assumeTrue("native decoder unavailable", LowSpaceRustBridge.isAvailable())
        val before = fixture("bridge")
        val dest = tmp.newFolder()
        val journal = tmp.newFolder()
        val archive = File(tmp.root, "not-a-real-path/bridge.7z")
        val held = MoltSevenZLzma2RestartTest.TornAccess(archive, dest, before)
        val start = LowSpaceZipEngine(journal, archiveAccess = held).also { it.availableSpaceCeiling = 30L shl 20 }
        assertTrue(start.run(archive, dest, false) is LowSpaceRunResult.Failed)
        val intent = checkNotNull(LowSpaceZipJournal(journal).loadIntent())
        val wrong = intent.patch.clone().apply { this[3] = (this[3].toInt() xor 1).toByte() }
        assertEquals(1, wrong[0].toInt()) // change only the verified raw carry, not the 7z index
        // Resume from the reversible, untouched original. A changed transaction
        // can be internally self-consistent and still not describe those bytes.
        held.bytes = before.clone()
        val restart = tmp.newFolder()
        val generation = LowSpaceZipJournal(restart).saveIntent(intent.copy(
            patch = wrong, newFileSha = sha256Hex(wrong), journalGeneration = null))
        val fresh = LowSpaceZipEngine(restart, archiveAccess = held)
        val failed = fresh.resumePendingJob(expectedArchive = archive, expectedDestination = dest,
            expectedGeneration = generation)
        assertTrue(failed.toString(), failed is LowSpaceRunResult.Failed && failed.failure == LowSpaceFailure.VERIFY_FAILED)
        assertEquals(0, held.truncates)
        assertArrayEquals(before, held.bytes)
    }

    @Test fun tornFilteredAndContinuousCutsRollbackOrRedoTheExactOriginalSuffix() {
        assumeTrue("native decoder unavailable", LowSpaceRustBridge.isAvailable())
        for (kind in listOf("bcj", "replay", "bridge", "wide-bridge")) for (undo in listOf(true, false)) {
            val before = fixture(kind)
            val dest = tmp.newFolder()
            val journal = tmp.newFolder()
            val archive = File(tmp.root, "not-a-real-path/$kind.7z")
            val held = MoltSevenZLzma2RestartTest.TornAccess(archive, dest, before)
            val engine = LowSpaceZipEngine(journal, archiveAccess = held).also { it.availableSpaceCeiling = 30L shl 20 }
            val failed = engine.run(archive, dest, false)
            assertTrue(failed.toString(), failed is LowSpaceRunResult.Failed)
            assertEquals(0, held.truncates)
            val job = checkNotNull(engine.loadPendingJob())
            assertEquals(MoltRecoveryStage.CUT_INTENT, job.recoveryStage)
            val fresh = LowSpaceZipEngine(journal, archiveAccess = held).also { it.availableSpaceCeiling = 30L shl 20 }
            if (undo) {
                assertEquals(LowSpaceRecoveryResult.RolledBack, fresh.rollbackPendingCut(archive, dest,
                    expectedGeneration = job.journalGeneration))
                assertArrayEquals(before, held.bytes)
            } else {
                val done = fresh.resumePendingJob(expectedArchive = archive, expectedDestination = dest,
                    expectedGeneration = job.journalGeneration)
                assertTrue(done.toString(), done is LowSpaceRunResult.Completed)
                assertEquals(34L, held.length)
                exactOutputs(dest, hashes(kind))
            }
        }
    }
}
