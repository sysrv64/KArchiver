package com.kerneldroid.karchiver.data.lowspace

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MoltStreamingRecoveryTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun authenticatedWindowPinsItsFileAndNeverExposesModifiedBlocks() {
        val size = 3 * CUT_WINDOW_BLOCK_BYTES + 11
        val bytes = ByteArray(size) { (it % 251).toByte() }
        val patch = tmp.newFile().apply { writeBytes(bytes) }
        val expected = sha256Hex(bytes)
        VerifiedCutWindow.open(patch, size, expected).use { window ->
            val moved = File(tmp.root, "original")
            Files.move(patch.toPath(), moved.toPath())
            patch.writeBytes(ByteArray(size) { 0x42 })
            val read = ByteArray(4 * 1024)
            val start = CUT_WINDOW_BLOCK_BYTES - 9
            window.readFully(start, read, 0, read.size)
            assertArrayEquals(bytes.copyOfRange(start, start + read.size), read)
            // Mutation in a later, not-yet-readable block of the descriptor
            // must be detected even though the replacement filename is irrelevant.
            val corrupted = 2 * CUT_WINDOW_BLOCK_BYTES + 7
            RandomAccessFile(moved, "rw").use { raf ->
                raf.seek(corrupted.toLong())
                raf.write(bytes[corrupted].toInt() xor 1)
            }
            val sentinel = byteArrayOf(99)
            assertEquals(LowSpaceFailure.JOURNAL_CORRUPT, assertThrows(LowSpaceException::class.java) {
                window.readFully(corrupted, sentinel, 0, 1)
            }.failure)
            assertArrayEquals(byteArrayOf(99), sentinel)
        }
    }

    @Test fun projectedZipVerifierDoesNotRetainOpaqueCentralRecordsOrRelaxLayoutChecks() {
        val archive = tmp.newFile()
        writeArchive(archive, 12, "long opaque record comment".repeat(2500))
        val bytes = archive.readBytes()
        val smallHeap = 256L * 1024L
        val source = byteSource(bytes)
        assertEquals(LowSpaceFailure.RATIO_LIMIT_EXCEEDED, assertThrows(LowSpaceException::class.java) {
            LowSpaceZipFormat.parse(source, maxHeapBytes = smallHeap)
        }.failure)
        assertEquals(12, LowSpaceZipFormat.verifyLayout(source, LowSpaceLimits(), maxHeapBytes = smallHeap))
        // Prove verification does not stop at the first well-formed central record.
        val broken = bytes.copyOf().also {
            val cd = ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).getInt(it.size - 6)
            val recordLength = 46 + "entry-00".length + "long opaque record comment".repeat(2500).toByteArray().size
            it[cd + 8 * recordLength] = 0
        }
        assertEquals(LowSpaceFailure.NOT_ZIP, assertThrows(LowSpaceException::class.java) {
            LowSpaceZipFormat.verifyLayout(byteSource(broken), LowSpaceLimits(), maxHeapBytes = smallHeap)
        }.failure)
    }

    @Test fun streamedQuarantineCanBeActivatedAndReplayedWithoutTouchingSourceDuringActivation() {
        val fixture = pendingCut(129, "record comment".repeat(600))
        RandomAccessFile(fixture.archive, "rw").use { raf ->
            raf.seek(fixture.intent.boundary)
            raf.write(fixture.intent.patch, 0, fixture.intent.patch.size / 2)
        }
        val torn = fixture.archive.readBytes()
        val engine = LowSpaceZipEngine(fixture.journal)
        assertEquals(LowSpaceDiscardResult.Discarded, engine.quarantinePendingJob())
        val backup = engine.listQuarantinedJobs(fixture.archive).single()
        assertTrue(engine.activateQuarantinedJob(backup.id, fixture.archive, fixture.destination)
            is LowSpaceRecoveryResult.Activated)
        assertArrayEquals(torn, fixture.archive.readBytes())
        assertEquals(LowSpaceRecoveryResult.RolledBack, engine.rollbackPendingCut(fixture.archive, fixture.destination))
        assertArrayEquals(fixture.original, fixture.archive.readBytes())
        // Reactivate the preserved copy and actually resume all extraction.
        assertTrue(engine.activateQuarantinedJob(backup.id, fixture.archive, fixture.destination)
            is LowSpaceRecoveryResult.Activated)
        val done = engine.resumePendingJob()
        assertTrue(done.toString(), done is LowSpaceRunResult.Completed)
        for (i in 0 until 129) assertArrayEquals(payload(i), File(fixture.destination, name(i)).readBytes())
        assertEquals(LowSpacePendingStatus.None, engine.pendingJobStatus())
    }

    @Test fun metadataOnlyConflictAdmissionProtectsRecordedPathsEvenWithDamagedSidecars() {
        val fixture = pendingCut(65, "opaque").also {
            assertTrue(File(it.journal, "low-space-zip.patch").delete())
        }
        val engine = LowSpaceZipEngine(fixture.journal)
        assertTrue(engine.pendingJobStatus() is LowSpacePendingStatus.Unreadable)
        val conflict = engine.pendingConflictStatus() as LowSpacePendingStatus.Pending
        assertEquals(fixture.archive.canonicalPath, conflict.job.archivePath)
        assertFalse(conflict.discardCandidate)
        assertFalse(moltMutationMayTouch(conflict, listOf(fixture.archive), fixture.journal))
        assertFalse(ordinaryArchiveMayExtract(fixture.archive, fixture.journal))
        val unrelated = tmp.newFile("unrelated.txt")
        assertTrue(moltMutationMayTouch(conflict, listOf(unrelated), fixture.journal))
        val refused = engine.resumePendingJob(expectedGeneration = conflict.job.journalGeneration)
        assertTrue(refused.toString(), refused is LowSpaceRunResult.Failed)
        assertArrayEquals(fixture.original, fixture.archive.readBytes())
        // Invalid metadata cannot identify the protected scope; fail closed.
        RandomAccessFile(File(fixture.journal, "low-space-zip.state"), "rw").use { file ->
            file.seek(0)
            file.write('x'.code)
        }
        val unknown = engine.pendingConflictStatus()
        assertTrue(unknown is LowSpacePendingStatus.Unreadable)
        assertFalse(moltMutationMayTouch(unknown, listOf(unrelated), fixture.journal))
        assertFalse(moltOrdinaryExtractionDestinationAllowed(unknown, tmp.newFolder()))
    }

    @Test fun incompleteLegacyOrMalformedEvidenceCannotConsumeSourceOrClearTheJournal() {
        val fixture = pendingCut(2, "")
        val journal = LowSpaceZipJournal(fixture.journal)
        val engine = LowSpaceZipEngine(fixture.journal)
        for (omitOutputEvidence in listOf(false, true)) {
            journal.clear()
            val intent = if (omitOutputEvidence) fixture.intent.copy(outputs = null) else
                fixture.intent.copy(suffixSha = "")
            fixture.archive.writeBytes(fixture.original)
            journal.saveIntent(intent)
            if (omitOutputEvidence) {
                // Simulate a historical journal with no retained output proof and
                // a length that already matches its claimed target. This must not
                // silently resume extracting the remainder or clear that evidence.
                RandomAccessFile(fixture.archive, "rw").use { raf ->
                    raf.seek(intent.boundary)
                    raf.write(intent.patch)
                    raf.setLength(intent.newSize)
                }
            }
            val before = fixture.archive.readBytes()
            val result = engine.resumePendingJob()
            assertEquals(LowSpaceFailure.JOURNAL_CORRUPT, (result as LowSpaceRunResult.Failed).failure)
            assertEquals(LowSpaceFailure.JOURNAL_CORRUPT,
                (engine.rollbackPendingCut(fixture.archive, fixture.destination) as LowSpaceRecoveryResult.Refused).failure)
            assertTrue(engine.discardPendingJob(fixture.archive) is LowSpaceDiscardResult.Refused)
            assertTrue(journal.hasPending())
            assertArrayEquals(before, fixture.archive.readBytes())
            assertEquals(LowSpaceDiscardResult.Discarded, engine.quarantinePendingJob())
        }
        assertArrayEquals(payload(1), File(fixture.destination, name(1)).readBytes())
        assertFalse(File(fixture.destination, name(0)).exists())
    }

    @Test fun completeDigestWithoutMatchingRemovedMemberProofsCannotAuthorizeZipCut() {
        val fixture = pendingCut(2, "metadata")
        val journal = LowSpaceZipJournal(fixture.journal)
        val engine = LowSpaceZipEngine(fixture.journal)
        val actual = fixture.intent.outputs!!.single()
        for (wrong in listOf(emptyList(), listOf(actual.copy(relativePath = name(0))),
            listOf(actual.copy(length = actual.length + 1)), listOf(actual.copy(isDirectory = true, length = 0L, digest = "")))) {
            journal.clear()
            journal.saveIntent(fixture.intent.copy(outputs = wrong))
            assertEquals(LowSpaceFailure.JOURNAL_CORRUPT,
                (engine.resumePendingJob() as LowSpaceRunResult.Failed).failure)
            assertArrayEquals(fixture.original, fixture.archive.readBytes())
            assertEquals(LowSpaceDiscardResult.Discarded, engine.quarantinePendingJob())
            // Find the just-quarantined generation by its matching evidence, avoiding a
            // tie in coarse filesystem modification times.
            val ids = engine.listQuarantinedJobs(fixture.archive)
            assertTrue(ids.isNotEmpty())
            for (backup in ids) assertEquals(LowSpaceFailure.JOURNAL_CORRUPT,
                (engine.activateQuarantinedJob(backup.id, fixture.archive, fixture.destination)
                    as LowSpaceRecoveryResult.Refused).failure)
            assertArrayEquals(fixture.original, fixture.archive.readBytes())
        }
        // All rejected generations retained their evidence, and existing output is untouched.
        assertArrayEquals(payload(1), File(fixture.destination, name(1)).readBytes())
        assertFalse(File(fixture.destination, name(0)).exists())
    }

    @Test fun abandonedPrivateTemporaryWindowsAreReclaimedOnlyWithoutActiveState() {
        val journalDir = tmp.newFolder("private")
        val journal = LowSpaceZipJournal(journalDir)
        val tempNames = listOf("low-space-zip.state.tmp", "low-space-zip.patch.tmp", "low-space-zip.oldpatch.tmp")
        val names = tempNames.map { File(journalDir, it) }
        names.forEach { RandomAccessFile(it, "rw").use { f -> f.setLength(1024 * 1024) } }
        val backup = File(journalDir, "low-space-quarantine-safe").apply { mkdir() }
        val preserved = File(backup, "low-space-zip.patch.tmp").apply { writeText("backup evidence") }
        val state = File(journalDir, "low-space-zip.state").apply { writeText("unreadable") }
        journal.clearUnusedTemporaryFiles()
        assertTrue(names.all(File::exists))
        assertEquals("backup evidence", preserved.readText())
        assertTrue(state.delete())
        // A nonregular path could be unrelated; neither follow nor delete it.
        assertTrue(names[2].delete())
        val external = tmp.newFile("external").apply { writeText("keep me") }
        Files.createSymbolicLink(names[2].toPath(), external.toPath())
        journal.clearUnusedTemporaryFiles()
        assertFalse(names[0].exists())
        assertFalse(names[1].exists())
        assertTrue(Files.isSymbolicLink(names[2].toPath()))
        assertEquals("keep me", external.readText())
        assertEquals("backup evidence", preserved.readText())
    }

    @Test fun cleanupCannotDeleteASelectedArchiveUsingReservedTemporaryName() {
        val journal = tmp.newFolder()
        val archive = File(journal, "low-space-zip.patch.tmp")
        writeArchive(archive, 1, "reserved source")
        val before = archive.readBytes()
        val result = LowSpaceZipEngine(journal).run(archive, tmp.newFolder(), deleteEmptyZip = false)
        assertEquals(LowSpaceFailure.RECOVERY_PATH_CONFLICT, (result as LowSpaceRunResult.Failed).failure)
        assertArrayEquals(before, archive.readBytes())
    }

    private data class Fixture(val archive: File, val original: ByteArray, val journal: File,
                               val destination: File, val intent: CutIntent)

    private fun pendingCut(count: Int, comment: String): Fixture {
        val archive = tmp.newFile("pending.zip")
        writeArchive(archive, count, comment)
        val original = archive.readBytes()
        val destination = tmp.newFolder()
        val journal = tmp.newFolder()
        val parsed = LowSpaceZipFormat.parse(byteSource(original))
        val boundary = parsed.physicalEntries[count - 1].localOffset
        val patch = parsed.buildTrailer(count - 1)
        val newSize = (boundary + patch.size).toInt()
        val old = original.copyOfRange(boundary.toInt(), newSize)
        val data = payload(count - 1)
        File(destination, name(count - 1)).writeBytes(data)
        // Sanity-check fixture compatibility with an independent ZIP parser.
        ZipFile(archive).use { assertEquals(count, it.size()) }
        val intent = CutIntent(
            archive.canonicalPath, destination.canonicalPath, directNamedIdentity(archive.canonicalFile).toString(),
            false, boundary, original.size.toLong(), newSize.toLong(),
            sha256Hex(old), sha256Hex(patch), sha256Hex(original.copyOfRange(newSize, original.size)),
            count - 1, 1, count, (original.size - newSize).toLong(), patch, old,
            outputs = listOf(CutOutput(name(count - 1), false, data.size.toLong(), sha256Hex(data)))
        )
        LowSpaceZipJournal(journal).saveIntent(intent)
        return Fixture(archive, original, journal, destination, intent)
    }

    private fun name(i: Int) = "entry-" + i.toString().padStart(2, '0')
    private fun payload(i: Int) = byteArrayOf(1, 2, i.toByte(), 4)

    private fun writeArchive(file: File, count: Int, comment: String) {
        ZipOutputStream(file.outputStream()).use { out ->
            for (i in 0 until count) {
                val data = payload(i)
                out.putNextEntry(ZipEntry(name(i)).apply {
                    method = ZipEntry.STORED
                    size = data.size.toLong()
                    crc = CRC32().apply { update(data) }.value
                    this.comment = comment
                })
                out.write(data)
                out.closeEntry()
            }
        }
    }

    private fun byteSource(bytes: ByteArray) = object : RandomAccessSource {
        override val length: Long get() = bytes.size.toLong()
        override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
            bytes.copyInto(buffer, dstOffset, offset.toInt(), offset.toInt() + count)
        }
        override fun close() = Unit
    }
}
