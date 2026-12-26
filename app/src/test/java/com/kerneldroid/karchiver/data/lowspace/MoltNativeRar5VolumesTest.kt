package com.kerneldroid.karchiver.data.lowspace

import com.kerneldroid.karchiver.data.RustBridge
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.security.MessageDigest

class MoltNativeRar5VolumesTest {
    @get:Rule val tmp = TemporaryFolder()
    private val capacity = 4096
    private fun payload(i: Int) = (0 until 64).flatMap { j ->
        MessageDigest.getInstance("SHA-256").digest("Molt native RAR volume $i:$j".toByteArray()).asIterable()
    }.toByteArray()
    private fun name(i: Int) = "item-${i.toString().padStart(2, '0')}.bin"
    private fun manifest() = (0 until 70).associate { name(it) to payload(it) }

    /** Actual vendor RAR 7.30, `rar a -m0 -tsm+ -v4096b archive.rar *.bin`.
     * All 38 physical volumes concatenated unchanged for the unit fixture. */
    private fun parts(): List<File> {
        val archived = checkNotNull(javaClass.getResourceAsStream("/molt/native-rar5-store-volumes.bin")).use { it.readBytes() }
        val root = tmp.newFolder()
        return (archived.indices step capacity).mapIndexed { index, offset ->
            File(root, "archive.part${(index + 1).toString().padStart(2, '0')}.rar").apply {
                writeBytes(archived.copyOfRange(offset, minOf(archived.size, offset + capacity)))
            }
        }
    }
    private fun original(parts: List<File>) = parts.map(File::readBytes)
    private fun identities(parts: List<File>) = parts.map(::directNamedIdentity)
    private fun assertSet(parts: List<File>, ids: List<DirectSourceIdentity>, bytes: List<ByteArray>) {
        assertEquals(ids, identities(parts))
        parts.forEachIndexed { i, part -> assertArrayEquals(part.name, bytes[i], part.readBytes()) }
    }
    private fun assertAllOutputs(dest: File) {
        val expected = manifest()
        assertEquals(expected.keys, dest.walkTopDown().filter(File::isFile).map { it.relativeTo(dest).path }.toSet())
        expected.forEach { (path, data) -> assertArrayEquals(path, data, File(dest, path).readBytes()) }
    }

    @Test fun vendorZeroLengthSplitAfterRecordsDoNotCreateDuplicateOutputs() {
        // Vendor archive with four nearly volume-sized Store files. Even
        // when no payload needs to span, RAR writes a zero-byte split-after
        // header followed by a complete split-before fragment in next part.
        val bytes = checkNotNull(javaClass.getResourceAsStream("/molt/native-rar5-zero-continuation.bin")).use { it.readBytes() }
        val root = tmp.newFolder()
        val parts = (bytes.indices step capacity).mapIndexed { i, offset ->
            File(root, "zero.part${i + 1}.rar").apply {
                writeBytes(bytes.copyOfRange(offset, minOf(bytes.size, offset + capacity)))
            }
        }
        val source = parts.first()
        val parsed = MoltSplitArchiveAccess.open(source, false).use { access ->
            MoltRar5Volumes.parse(access, capacity.toLong(), LowSpaceLimits())
        }
        assertEquals(4, parsed.entries.size)
        assertTrue(parsed.entries.drop(1).all { entry -> entry.rarStoredParts!!.first().length == 0L })
        val dest = tmp.newFolder()
        val done = LowSpaceZipEngine(tmp.newFolder()).run(source, dest, false)
        assertTrue(done.toString(), done is LowSpaceRunResult.Completed)
        assertEquals((0 until 4).map { "$it.txt" }.toSet(), dest.listFiles()!!.map(File::getName).toSet())
        repeat(4) { i -> assertArrayEquals(ByteArray(if (i == 0) 3968 else 3967) { (65 + i).toByte() }, File(dest, "$i.txt").readBytes()) }
    }

    @Test fun actualVendorNativeStoreFragmentsCanShrinkAndResume() {
        val parts = parts()
        val ids = identities(parts)
        val source = parts.first()
        val dest = tmp.newFolder()
        val journal = tmp.newFolder()
        val engine = LowSpaceZipEngine(journal)
        val plan = engine.inspect(source, dest)
        assertTrue(plan.toString(), plan.eligible)
        assertEquals(70, plan.fileCount)
        var pause = false
        val result = engine.run(source, dest, deleteEmptyZip = true, onProgress = {
            if (it.phase == LowSpacePhase.SHRINKING) pause = true
        }, isCancelled = { pause })
        assertTrue(result.toString(), result is LowSpaceRunResult.Paused)
        assertEquals(64, (result as LowSpaceRunResult.Paused).filesDone)
        assertEquals(6, engine.inspect(source, dest).fileCount)
        assertEquals(ids, identities(parts))
        val committed = LowSpaceZipEngine(journal).resumePendingJob(expectedArchive = source, expectedDestination = dest)
        assertTrue(committed.toString(), committed is LowSpaceRunResult.Completed)
        assertFalse((committed as LowSpaceRunResult.Completed).deletedEmptyZip)
        assertAllOutputs(dest)
        if (RustBridge.isLoaded()) repeat(70) { i ->
            assertEquals(1_704_164_645_000L + i, Files.getLastModifiedTime(File(dest, name(i)).toPath()).toMillis())
        }
        assertEquals(ids, identities(parts))
        assertTrue(parts.drop(1).all { it.length() == 0L })
        assertEquals(LowSpaceFailure.EMPTY, engine.inspect(source, dest).failure)
        assertArrayEquals(MoltRar5Volumes.endHeader, source.readBytes().takeLast(8).toByteArray())
    }

    @Test fun packedContinuationCorruptionAndWrongVolumeOrdinalRefuseBeforeCut() {
        val parts = parts()
        val source = parts.first()
        val member = MoltSplitArchiveAccess.open(source, false).use { access ->
            MoltRar5Volumes.parse(access, capacity.toLong(), LowSpaceLimits()).entries.last {
                it.rarStoredParts!!.any { part -> part.packedCrc != null && part.length > 0 }
            }
        }
        val fragment = member.rarStoredParts!!.first { it.packedCrc != null && it.length > 0 }
        val file = parts[(fragment.offset / capacity).toInt()]
        RandomAccessFile(file, "rw").use { io ->
            val offset = fragment.offset % capacity
            io.seek(offset); val value = io.read(); io.seek(offset); io.write(value xor 0x40)
        }
        val bad = original(parts)
        val ids = identities(parts)
        val dest = tmp.newFolder()
        val engine = LowSpaceZipEngine(tmp.newFolder())
        val result = engine.run(source, dest, false)
        assertEquals(result.toString(), LowSpaceFailure.VERIFY_FAILED, (result as LowSpaceRunResult.Failed).failure)
        assertSet(parts, ids, bad)
        assertTrue(dest.walkTopDown().none(File::isFile))
        // A complete early volume substituted at another ordinal is not accepted.
        parts[2].writeBytes(parts[1].readBytes())
        assertFalse(engine.inspect(source, dest).eligible)
    }

    private data class Setup(val parts: List<File>, val originals: List<ByteArray>, val ids: List<DirectSourceIdentity>,
                             val dest: File, val journal: File, val intent: CutIntent)
    private fun pending(): Setup {
        val parts = parts()
        val before = original(parts)
        val ids = identities(parts)
        val dest = tmp.newFolder()
        val journal = tmp.newFolder()
        val expected = manifest()
        val intent = MoltSplitArchiveAccess.open(parts.first(), true).use { source ->
            val parsed = MoltRar5Volumes.parse(source, capacity.toLong(), LowSpaceLimits())
            val remaining = 40
            val boundary = parsed.entries[remaining].memberStartOffset
            val replacement = MoltRar5Volumes.endHeader
            val newSize = boundary + replacement.size
            val outputs = parsed.entries.drop(remaining).map { entry ->
                val data = checkNotNull(expected[entry.relativePath])
                FileOutputStream(File(dest, entry.relativePath)).use { out -> out.write(data); out.fd.sync() }
                CutOutput(entry.relativePath, false, data.size.toLong(), sha256Hex(data))
            }
            val oldPatch = LowSpaceZipFormat.readBytes(source, boundary, replacement.size)
            val suffix = LowSpaceZipFormat.readBytes(source, newSize, (source.length - newSize).toInt())
            CutIntent(
                archivePath = parts.first().absolutePath, destDir = dest.absolutePath, sourceId = source.identity,
                deleteEmptyZip = false, boundary = boundary, oldSize = source.length, newSize = newSize,
                oldFileSha = sha256Hex(oldPatch), newFileSha = sha256Hex(replacement), suffixSha = sha256Hex(suffix),
                remainingEntries = remaining, filesDone = outputs.size, filesTotal = 70, reclaimedBytes = source.length - newSize,
                patch = replacement, oldPatch = oldPatch, formatKind = LowSpaceFormatKind.RAR, outputs = outputs,
                cumulativeOutputBytes = outputs.sumOf { it.length }, split = source.captureCut(source.length, newSize) {}
            )
        }
        LowSpaceZipJournal(journal).saveIntent(intent)
        return Setup(parts, before, ids, dest, journal, intent)
    }

    @Test fun reversibleTornVolumeEndMarkerRollsBackExactly() {
        val setup = pending()
        val intent = setup.intent
        MoltSplitArchiveAccess.open(setup.parts.first(), true).use { src ->
            src.writeFully(intent.boundary, intent.patch, 0, 4)
            src.sync()
        }
        val rolled = LowSpaceZipEngine(setup.journal).rollbackPendingCut(setup.parts.first(), setup.dest)
        assertTrue(rolled.toString(), rolled is LowSpaceRecoveryResult.RolledBack)
        assertSet(setup.parts, setup.ids, setup.originals)
    }

    @Test fun interruptedPhysicalTailRetirementResumesOnlyWithProvenOutputs() {
        val setup = pending()
        val intent = setup.intent
        val cut = checkNotNull(intent.split)
        val source = setup.parts.first()
        MoltSplitArchiveAccess.open(source, true).use { access ->
            access.writeFully(intent.boundary, intent.patch, 0, intent.patch.size); access.sync()
            var calls = 0
            try {
                access.truncateVerified(cut, intent.oldSize, intent.newSize) {
                    if (++calls == 2) throw IOException("interrupted physical volume")
                }
                fail("Expected volume interruption")
            } catch (e: IOException) { assertEquals("interrupted physical volume", e.message) }
            assertEquals(MoltSplitArchiveAccess.State.BETWEEN, access.state(cut, intent.oldSize, intent.newSize))
        }
        val interrupted = original(setup.parts)
        val engine = LowSpaceZipEngine(setup.journal)
        val refused = engine.rollbackPendingCut(source, setup.dest)
        assertTrue(refused.toString(), refused is LowSpaceRecoveryResult.Refused)
        assertSet(setup.parts, setup.ids, interrupted)
        val recorded = checkNotNull(intent.outputs).last()
        val missing = File(setup.dest, recorded.relativePath)
        val correct = missing.readBytes(); missing.delete()
        val bad = engine.resumePendingJob(expectedArchive = source, expectedDestination = setup.dest)
        assertTrue(bad.toString(), bad is LowSpaceRunResult.Failed)
        assertSet(setup.parts, setup.ids, interrupted)
        missing.writeBytes(correct)
        val restored = engine.resumePendingJob(expectedArchive = source, expectedDestination = setup.dest)
        assertTrue(restored.toString(), restored is LowSpaceRunResult.Completed)
        assertAllOutputs(setup.dest); assertEquals(setup.ids, identities(setup.parts))
        assertTrue(setup.parts.drop(1).all { it.length() == 0L })
    }
}
