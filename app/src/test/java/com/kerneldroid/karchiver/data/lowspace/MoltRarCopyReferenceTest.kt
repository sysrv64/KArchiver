package com.kerneldroid.karchiver.data.lowspace

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import java.util.zip.CRC32

class MoltRarCopyReferenceTest {
    @get:Rule val tmp = TemporaryFolder()
    private val payload = ByteArray(10240) { it.toByte() }

    private fun fixture(many: Boolean = false, compressed: Boolean = false) = checkNotNull(javaClass.getResourceAsStream(
        "/molt/rar5-${if (compressed) "compressed" else "stored"}-copy${if (many) "-many" else ""}.rar"
    )).use { it.readBytes() }

    private fun layout(file: File) = openDirectLowSpaceArchive(file, false).use {
        LowSpaceRar5.parse(it, LowSpaceLimits())
    }

    @Test fun stockFileCopiesMaterializeAndKeepTheirSourceUntilTheLastDependentCut() = verifyCopies(false)

    @Test fun compressedSourceReferencesMaterializeBeforeTheirIndependentSource() = verifyCopies(true)

    private fun verifyCopies(compressed: Boolean) {
        if (compressed) org.junit.Assume.assumeTrue(LowSpaceRustBridge.isAvailable())
        val archive = tmp.newFile("copies.rar").apply { writeBytes(fixture(many = true, compressed = compressed)) }
        val destination = tmp.newFolder()
        val journal = tmp.newFolder()
        val engine = LowSpaceZipEngine(journal)
        val original = archive.readBytes()
        val index = layout(archive)
        assertEquals(64, index.entries.count { it.rarCopySource != null })
        assertTrue(index.entries.filter { it.rarCopySource != null }.all { it.rarCopySource!!.encoded == compressed })
        val source = index.entries.single { !it.isDirectory && it.rarCopySource == null }
        assertTrue(engine.inspect(archive, destination).eligible)
        var pause = false
        val interrupted = engine.run(archive, destination, false, onProgress = {
            if (it.phase == LowSpacePhase.SHRINKING) pause = true
        }, isCancelled = { pause })
        assertTrue(interrupted.toString(), interrupted is LowSpaceRunResult.Paused)
        assertTrue(archive.length() < original.size)
        val retained = layout(archive)
        assertTrue(retained.entries.any { it.relativePath == source.relativePath })
        assertTrue(retained.entries.any { it.rarCopySource != null })
        assertFalse(File(destination, source.relativePath).exists())
        retained.entries.filter { it.rarCopySource != null }.forEach {
            assertEquals(source.memberStartOffset, it.rarCopySource!!.memberStartOffset)
        }
        destination.walkTopDown().filter { it.isFile }.forEach { assertArrayEquals(payload, it.readBytes()) }
        val done = LowSpaceZipEngine(journal).resumePendingJob(expectedArchive = archive, expectedDestination = destination)
        assertTrue(done.toString(), done is LowSpaceRunResult.Completed)
        repeat(65) { assertArrayEquals(payload, File(destination, "many/file-${it.toString().padStart(3, '0')}.bin").readBytes()) }
        assertEquals(65, destination.walkTopDown().count(File::isFile))
        assertNull(engine.loadPendingJob())
    }

    @Test fun targetAliasesChainsAndMutationCannotLeadToATruncate() = verifyUnsafeTargets(false)

    @Test fun compressedTargetsStillRejectAliasesChainsAndMutation() = verifyUnsafeTargets(true)

    private fun verifyUnsafeTargets(compressed: Boolean) {
        if (compressed) org.junit.Assume.assumeTrue(LowSpaceRustBridge.isAvailable())
        val original = fixture(compressed = compressed)
        val archive = tmp.newFile("copy.rar").apply { writeBytes(original) }
        val destination = tmp.newFolder()
        val engine = LowSpaceZipEngine(tmp.newFolder())
        val ref = layout(archive).entries.first { it.rarCopySource != null }
        val refs = layout(archive).entries.filter { it.rarCopySource != null }
        // The vendor writes the direct target path as the last bytes of its
        // reference extra field. Keep every defining header CRC valid.
        fun retarget(member: StoredMember, name: String): ByteArray {
            val bad = original.clone()
            val wire = name.toByteArray()
            val end = member.dataOffset.toInt()
            wire.copyInto(bad, end - wire.size)
            val at = member.memberStartOffset.toInt()
            val crc = CRC32().apply { update(bad, at + 4, end - at - 4) }.value
            repeat(4) { bad[at + it] = (crc ushr (8 * it)).toByte() }
            return bad
        }
        for (bad in listOf(retarget(ref, ref.relativePath), retarget(ref, "../bad.bin"),
            retarget(refs.last(), ref.relativePath))) {
            archive.writeBytes(bad)
            assertFalse(engine.inspect(archive, destination).eligible)
            assertTrue(engine.run(archive, destination, false) is LowSpaceRunResult.Failed)
            assertArrayEquals(bad, archive.readBytes())
            assertTrue(destination.listFiles()!!.isEmpty())
        }

        // A different real archive forces a partial cut with an earlier
        // source member retained. A same-length mutation after staging
        // must be caught by the retained source-history proof.
        val many = fixture(many = true, compressed = compressed)
        archive.writeBytes(many)
        val target = checkNotNull(layout(archive).entries.first { it.rarCopySource != null }.rarCopySource)
        var changed = false
        val result = engine.run(archive, destination, false, onProgress = {
            if (!changed && it.phase == LowSpacePhase.SHRINKING) {
                changed = true
                RandomAccessFile(archive, "rw").use { f ->
                    f.seek(target.dataOffset)
                    f.write(many[target.dataOffset.toInt()].toInt() xor 1)
                }
            }
        })
        assertTrue(changed)
        assertTrue(result.toString(), result is LowSpaceRunResult.Failed)
        val expected = many.clone().apply { this[target.dataOffset.toInt()] = (this[target.dataOffset.toInt()].toInt() xor 1).toByte() }
        assertArrayEquals(expected, archive.readBytes())
    }

    @Test fun damagedCompressedSourceCannotRemoveUnrelatedTrailingMembers() {
        org.junit.Assume.assumeTrue(LowSpaceRustBridge.isAvailable())
        val bytes = fixture(compressed = true)
        val archive = tmp.newFile("compressed-copy.rar").apply { writeBytes(bytes) }
        val target = checkNotNull(layout(archive).entries.first { it.rarCopySource != null }.rarCopySource)
        assertTrue(target.encoded)
        val damaged = bytes.clone().apply { this[target.dataOffset.toInt()] = (this[target.dataOffset.toInt()].toInt() xor 127).toByte() }
        archive.writeBytes(damaged)
        val destination = tmp.newFolder()
        val engine = LowSpaceZipEngine(tmp.newFolder())
        assertTrue(engine.inspect(archive, destination).eligible)
        assertTrue(engine.run(archive, destination, false) is LowSpaceRunResult.Failed)
        assertArrayEquals(damaged, archive.readBytes())
        assertTrue(destination.listFiles()!!.isEmpty())
        assertNull(engine.loadPendingJob())
    }

    @Test fun oldSizeRecoveryWithoutRetainedReferenceSourceProofRefusesAndCanUndo() = verifyMissingHistory(false)

    @Test fun oldSizeRecoveryNeverTrustsUnprovenCompressedReferenceSource() = verifyMissingHistory(true)

    private fun verifyMissingHistory(compressed: Boolean) {
        if (compressed) org.junit.Assume.assumeTrue(LowSpaceRustBridge.isAvailable())
        val original = fixture(compressed = compressed)
        val archive = tmp.newFile("unproven-copy.rar").apply { writeBytes(original) }.canonicalFile
        val destination = tmp.newFolder()
        val journal = tmp.newFolder()
        val parsed = layout(archive)
        val retained = 1
        assertEquals(parsed.entries[retained].rarCopySource?.memberStartOffset, parsed.entries.first().memberStartOffset)
        val boundary = parsed.entries[retained].memberStartOffset
        val patch = LowSpaceRar5.endHeader
        val newSize = boundary + patch.size
        val before = original.copyOfRange(boundary.toInt(), newSize.toInt())
        val outputs = parsed.entries.drop(retained).map { entry ->
            val path = File(destination, entry.relativePath)
            if (entry.isDirectory) {
                path.mkdirs()
                CutOutput(entry.relativePath, true, 0, "")
            } else {
                val bytes = if (entry.rarCopySource != null) payload else "other".repeat(100).toByteArray()
                path.parentFile!!.mkdirs()
                path.writeBytes(bytes)
                CutOutput(entry.relativePath, false, bytes.size.toLong(), sha256Hex(bytes))
            }
        }
        LowSpaceZipJournal(journal).saveIntent(CutIntent(
            archivePath = archive.path, destDir = destination.canonicalPath,
            sourceId = directNamedIdentity(archive).toString(), deleteEmptyZip = false,
            boundary = boundary, oldSize = original.size.toLong(), newSize = newSize,
            oldFileSha = sha256Hex(before), newFileSha = sha256Hex(patch),
            suffixSha = sha256Hex(original.copyOfRange(newSize.toInt(), original.size)),
            remainingEntries = retained, filesDone = outputs.count { !it.isDirectory },
            filesTotal = parsed.entries.count { !it.isDirectory },
            reclaimedBytes = original.size - newSize, patch = patch, oldPatch = before,
            formatKind = LowSpaceFormatKind.RAR, outputs = outputs,
            cumulativeOutputBytes = outputs.sumOf { it.length }
        ))
        RandomAccessFile(archive, "rw").use { it.seek(boundary); it.write(patch, 0, 3) }
        val stranded = archive.readBytes()
        val engine = LowSpaceZipEngine(journal)
        val refused = engine.resumePendingJob(expectedArchive = archive, expectedDestination = destination)
        assertEquals(refused.toString(), LowSpaceFailure.JOURNAL_CORRUPT, (refused as LowSpaceRunResult.Failed).failure)
        assertArrayEquals(stranded, archive.readBytes())
        assertNotNull(engine.loadPendingJob())
        assertEquals(LowSpaceRecoveryResult.RolledBack, engine.rollbackPendingCut(archive, destination))
        assertArrayEquals(original, archive.readBytes())
        assertNull(engine.loadPendingJob())
    }
}
