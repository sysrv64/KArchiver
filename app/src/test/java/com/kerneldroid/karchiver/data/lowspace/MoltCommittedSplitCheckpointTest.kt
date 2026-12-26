package com.kerneldroid.karchiver.data.lowspace

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Distinct generations bind the whole vector even after some volumes are zero. */
class MoltCommittedSplitCheckpointTest {
    @get:Rule val tmp = TemporaryFolder()
    private val capacity = 4096L
    private val count = 150
    private fun name(index: Int) = "leaf-${index.toString().padStart(3, '0')}.dat"
    private fun data(index: Int) = ByteArray(1001 + index) { (index * 31 + it).toByte() }
    private data class Fixture(val archive: File, val destination: File, val journal: File) {
        fun engine() = LowSpaceZipEngine(journal)
        fun parts() = MoltSplitArchiveAccess.discover(archive)
        fun snapshot() = parts().map(File::readBytes)
    }

    private fun fixture(): Fixture {
        val directory = tmp.newFolder()
        val bytes = ByteArrayOutputStream().apply {
            ZipOutputStream(this).use { zip ->
                repeat(count) { i ->
                    val bytes = data(i)
                    zip.putNextEntry(ZipEntry(name(i)).apply {
                        method = ZipEntry.STORED
                        size = bytes.size.toLong()
                        crc = CRC32().apply { update(bytes) }.value
                    })
                    zip.write(bytes)
                    zip.closeEntry()
                }
            }
        }.toByteArray()
        var offset = 0
        var i = 1
        while (offset < bytes.size) {
            val end = minOf(bytes.size, offset + capacity.toInt())
            File(directory, "fixture.zip.${i.toString().padStart(3, '0')}").writeBytes(bytes.copyOfRange(offset, end))
            offset = end
            i++
        }
        return Fixture(File(directory, "fixture.zip.001").canonicalFile, tmp.newFolder(), tmp.newFolder())
    }

    private fun pauseFirst(f: Fixture): PendingLowSpaceJob {
        var pause = false
        val engine = f.engine()
        val result = engine.run(f.archive, f.destination, deleteEmptyZip = true,
            onProgress = { if (it.phase == LowSpacePhase.SHRINKING) pause = true }, isCancelled = { pause })
        assertEquals(64, (result as LowSpaceRunResult.Paused).filesDone)
        val job = checkNotNull(engine.loadPendingJob())
        assertEquals(MoltRecoveryStage.COMMITTED_REMAINDER, job.recoveryStage)
        assertEquals(64, job.filesDone)
        assertFalse(job.deleteEmptyZip)
        assertTrue(job.bytesDoneExact)
        return job
    }

    private fun assertSnapshot(f: Fixture, expected: List<ByteArray>) {
        assertEquals(expected.size, f.parts().size)
        f.parts().zip(expected).forEach { (file, bytes) -> assertArrayEquals(file.path, bytes, file.readBytes()) }
    }

    private fun secondCut(f: Fixture, prior: PendingLowSpaceJob): CutIntent {
        val journal = LowSpaceZipJournal(f.journal)
        val priorProof = checkNotNull(journal.committedRecord()?.split)
        return MoltSplitArchiveAccess.open(f.archive, true, checkNotNull(prior.sourceIdentity), priorProof.capacity).use { src ->
            val parsed = LowSpaceZipFormat.parse(src)
            val retain = parsed.physicalEntries.size - 64
            assertEquals(22, retain)
            val boundary = parsed.physicalEntries[retain].localOffset
            val patch = parsed.buildTrailer(retain)
            val newSize = boundary + patch.size
            val before = LowSpaceZipFormat.readBytes(src, boundary, patch.size)
            val suffix = LowSpaceZipFormat.readBytes(src, newSize, (src.length - newSize).toInt())
            val outputs = parsed.physicalEntries.drop(retain).map { entry ->
                val index = entry.relativePath.removePrefix("leaf-").removeSuffix(".dat").toInt()
                val bytes = data(index)
                File(f.destination, entry.relativePath).outputStream().use { it.write(bytes); it.fd.sync() }
                CutOutput(entry.relativePath, false, bytes.size.toLong(), sha256Hex(bytes))
            }
            val cut = CutIntent(
                archivePath = f.archive.path, destDir = f.destination.canonicalPath, sourceId = src.identity,
                deleteEmptyZip = false, boundary = boundary, oldSize = src.length, newSize = newSize,
                oldFileSha = sha256Hex(before), newFileSha = sha256Hex(patch), suffixSha = sha256Hex(suffix),
                remainingEntries = retain, filesDone = 128, filesTotal = count,
                reclaimedBytes = prior.reclaimedBytes + src.length - newSize, patch = patch, oldPatch = before,
                outputs = outputs, cumulativeOutputBytes = prior.bytesDone + outputs.sumOf { it.length },
                split = src.captureCut(src.length, newSize) {}
            )
            journal.saveIntent(cut)
            val active = checkNotNull(journal.loadIntent())
            assertEquals(prior.journalGeneration, active.parentProgressGeneration)
            assertEquals(cut.split, active.split)
            cut
        }
    }

    private fun complete(f: Fixture, expectedId: String) {
        val result = f.engine().resumePendingJob(expectedArchive = f.archive, expectedDestination = f.destination)
            as LowSpaceRunResult.Completed
        assertEquals(count, result.filesExtracted)
        assertEquals((0 until count).sumOf { data(it).size.toLong() }, result.bytesExtracted)
        assertFalse(result.deletedEmptyZip)
        repeat(count) { i -> assertArrayEquals(data(i), File(f.destination, name(i)).readBytes()) }
        assertEquals(count, f.destination.listFiles()!!.size)
        assertEquals(expectedId, MoltSplitArchiveAccess.namedIdentity(f.archive).toString())
        assertEquals(22L, f.parts().first().length())
        assertTrue(f.parts().drop(1).all { it.length() == 0L })
        assertEquals(LowSpacePendingStatus.None, f.engine().pendingJobStatus())
    }

    @Test fun replacedRetiredVolumeRefusesCommittedResumeAndRollbackRestoresPriorVector() {
        val f = fixture()
        val prior = pauseFirst(f)
        val exact = f.snapshot()
        val retired = f.parts().last()
        assertEquals(0L, retired.length())
        val backup = File(retired.parentFile, "preserved-volume")
        Files.move(retired.toPath(), backup.toPath(), StandardCopyOption.ATOMIC_MOVE)
        assertTrue(retired.createNewFile())
        val refused = f.engine().resumePendingJob(expectedGeneration = prior.journalGeneration)
        assertEquals(LowSpaceFailure.SOURCE_CHANGED, (refused as LowSpaceRunResult.Failed).failure)
        assertSnapshot(f, exact)
        Files.delete(retired.toPath())
        Files.move(backup.toPath(), retired.toPath(), StandardCopyOption.ATOMIC_MOVE)
        val cut = secondCut(f, prior)
        MoltSplitArchiveAccess.open(f.archive, true, cut.sourceId, capacity).use { src ->
            src.writeFully(cut.boundary, cut.patch, 0, cut.patch.size / 2)
            src.sync()
        }
        assertEquals(LowSpaceRecoveryResult.RolledBack, f.engine().rollbackPendingCut(f.archive, f.destination))
        assertSnapshot(f, exact)
        val restored = checkNotNull(f.engine().loadPendingJob())
        assertNotEquals(prior.journalGeneration, restored.journalGeneration)
        assertEquals(64, restored.filesDone)
        assertEquals(prior.bytesDone, restored.bytesDone)
        complete(f, checkNotNull(prior.sourceIdentity))
    }

    @Test fun partiallyRetiredSecondCutRemainsActiveThroughQuarantineActivation() {
        val f = fixture()
        val prior = pauseFirst(f)
        val cut = secondCut(f, prior)
        MoltSplitArchiveAccess.open(f.archive, true, cut.sourceId, capacity).use { src ->
            src.writeFully(cut.boundary, cut.patch, 0, cut.patch.size)
            src.sync()
            var allowed = 0
            assertThrows(IOException::class.java) {
                src.truncateVerified(checkNotNull(cut.split), cut.oldSize, cut.newSize) {
                    if (++allowed > 1) throw IOException("stop after one real volume cut")
                }
            }
            assertEquals(MoltSplitArchiveAccess.State.BETWEEN, src.state(checkNotNull(cut.split), cut.oldSize, cut.newSize))
        }
        val torn = f.snapshot()
        assertEquals(LowSpaceDiscardResult.Discarded, f.engine().quarantinePendingJob())
        val backup = f.engine().listQuarantinedJobs().single()
        val activated = f.engine().activateQuarantinedJob(backup.id, f.archive, f.destination,
            expectedGeneration = backup.job.journalGeneration) as LowSpaceRecoveryResult.Activated
        assertEquals(MoltRecoveryStage.CUT_INTENT, activated.job.recoveryStage)
        assertEquals(128, activated.job.filesDone)
        assertSnapshot(f, torn)
        assertTrue(f.engine().rollbackPendingCut(f.archive, f.destination) is LowSpaceRecoveryResult.Refused)
        assertSnapshot(f, torn)
        complete(f, checkNotNull(prior.sourceIdentity))
    }
}
