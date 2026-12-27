package com.kerneldroid.karchiver.data.lowspace

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.Properties
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MoltCommittedCheckpointTest {
    @get:Rule val tmp = TemporaryFolder()

    private data class Fixture(val archive: File, val destination: File, val journal: File, val count: Int) {
        fun engine(access: LowSpaceArchiveAccess? = null) = LowSpaceZipEngine(journal, archiveAccess = access)
        val state: File get() = File(journal, "low-space-zip.state")
        val parent: File get() = File(journal, "low-space-zip.progress")
    }

    private fun name(i: Int) = "nested/entry-$i.txt"
    private fun data(i: Int) = "payload-$i".toByteArray()
    private fun fixture(count: Int = 2 * MoltBatchWindow.MAX_FILES + 3): Fixture {
        val archive = tmp.newFile("fixture-${UUID.randomUUID()}.zip")
        ZipOutputStream(archive.outputStream()).use { out ->
            repeat(count) { index ->
                val data = data(index)
                out.putNextEntry(ZipEntry(name(index)).apply {
                    method = ZipEntry.STORED
                    size = data.size.toLong()
                    crc = CRC32().apply { update(data) }.value
                })
                out.write(data)
                out.closeEntry()
            }
        }
        return Fixture(archive, tmp.newFolder(), tmp.newFolder(), count)
    }

    private fun pauseAfterFirst(f: Fixture): PendingLowSpaceJob {
        var pause = false
        val engine = f.engine()
        val result = engine.run(f.archive, f.destination, deleteEmptyZip = false, onProgress = {
            if (it.phase == LowSpacePhase.SHRINKING) pause = true
        }, isCancelled = { pause })
        assertEquals(64, (result as LowSpaceRunResult.Paused).filesDone)
        return committed(f, 64)
    }

    private fun committed(f: Fixture, done: Int): PendingLowSpaceJob {
        val job = checkNotNull(f.engine().loadPendingJob())
        assertEquals(MoltRecoveryStage.COMMITTED_REMAINDER, job.recoveryStage)
        assertEquals(done, job.filesDone)
        assertEquals(f.count, job.filesTotal)
        assertEquals(f.count - done, job.remainingEntries)
        assertTrue(job.bytesDoneExact)
        assertEquals((f.count - done until f.count).sumOf { data(it).size.toLong() }, job.bytesDone)
        assertEquals("6", properties(f.state).getProperty("version"))
        assertEquals("COMMITTED_REMAINDER", properties(f.state).getProperty("phase"))
        assertFalse(File(f.journal, "low-space-zip.patch").exists())
        assertFalse(File(f.journal, "low-space-zip.oldpatch").exists())
        assertFalse(f.parent.exists())
        return job
    }

    private fun assertComplete(f: Fixture, result: LowSpaceRunResult) {
        assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
        result as LowSpaceRunResult.Completed
        assertEquals(f.count, result.filesExtracted)
        assertEquals((0 until f.count).sumOf { data(it).size.toLong() }, result.bytesExtracted)
        repeat(f.count) { i -> assertArrayEquals(data(i), File(f.destination, name(i)).readBytes()) }
        ZipFile(f.archive).use { assertEquals(0, it.size()) }
        assertEquals(LowSpacePendingStatus.None, f.engine().pendingJobStatus())
    }

    @Test fun survivesPauseDuringFollowingBatchWithNoTrailerBlobsAndExactCounters() {
        val f = fixture()
        var pause = false
        val engine = f.engine()
        val result = engine.run(f.archive, f.destination, false, onProgress = {
            if (it.phase == LowSpacePhase.EXTRACTING && it.filesDone > 64) pause = true
        }, isCancelled = { pause })
        assertEquals(64, (result as LowSpaceRunResult.Paused).filesDone)
        val committed = committed(f, 64)
        val before = f.archive.readBytes()
        val reopened = f.engine()
        assertEquals(LowSpaceFailure.JOB_PENDING, (reopened.run(f.archive, f.destination) as LowSpaceRunResult.Failed).failure)
        assertEquals(LowSpaceFailure.JOB_PENDING, (reopened.resumePendingJob(expectedDestination = tmp.newFolder())
            as LowSpaceRunResult.Failed).failure)
        assertEquals(LowSpaceFailure.SOURCE_CHANGED, (reopened.resumePendingJob(expectedGeneration = "stale")
            as LowSpaceRunResult.Failed).failure)
        assertEquals(LowSpaceFailure.SOURCE_CHANGED, (reopened.rollbackPendingCut(f.archive, f.destination,
            committed.journalGeneration) as LowSpaceRecoveryResult.Refused).failure)
        assertArrayEquals(before, f.archive.readBytes())
        assertComplete(f, reopened.resumePendingJob(expectedArchive = f.archive, expectedDestination = f.destination,
            expectedGeneration = committed.journalGeneration))
    }

    @Test fun wrongOrMissingPasswordAfterCommittedCutKeepsSourceAndGeneration() {
        val f = fixture(64)
        appendProtectedPrefix(f.archive, 64)
        val engine = f.engine()
        var pause = false
        val stopped = engine.run(f.archive, f.destination, false, password = "molt-test".toCharArray(),
            onProgress = { if (it.phase == LowSpacePhase.SHRINKING) pause = true }, isCancelled = { pause })
        assertEquals(64, (stopped as LowSpaceRunResult.Paused).filesDone)
        val pending = checkNotNull(engine.loadPendingJob())
        assertEquals(MoltRecoveryStage.COMMITTED_REMAINDER, pending.recoveryStage)
        assertEquals(66, pending.filesTotal)
        val remainder = f.archive.readBytes()
        for ((key, failure) in listOf(null to LowSpaceFailure.PASSWORD_REQUIRED,
            "wrong".toCharArray() to LowSpaceFailure.WRONG_PASSWORD)) {
            val resume = f.engine().resumePendingJob(password = key, expectedGeneration = pending.journalGeneration)
            assertEquals(resume.toString(), failure, (resume as LowSpaceRunResult.Failed).failure)
            assertEquals(pending, f.engine().loadPendingJob())
            assertArrayEquals(remainder, f.archive.readBytes())
            assertFalse(File(f.destination, "one").exists())
            assertFalse(File(f.destination, "two").exists())
        }
        val done = f.engine().resumePendingJob(password = "molt-test".toCharArray(),
            expectedGeneration = pending.journalGeneration) as LowSpaceRunResult.Completed
        assertEquals(66, done.filesExtracted)
        assertEquals("hello", File(f.destination, "one").readText())
        assertEquals("world", File(f.destination, "two").readText())
    }

    @Test fun reversibleEncryptedFinalCutRequiresAuthenticationEvenWithPublishedOutputs() {
        val archive = tmp.newFile("protected.zip").apply { writeBytes(protectedZip) }
        val destination = tmp.newFolder()
        val dir = tmp.newFolder()
        File(destination, "one").writeText("hello")
        File(destination, "two").writeText("world")
        val parsed = LowSpaceZipFormat.parse(source(protectedZip))
        val patch = parsed.buildTrailer(0)
        val before = protectedZip.copyOf(patch.size)
        val intent = CutIntent(archive.canonicalPath, destination.canonicalPath,
            directNamedIdentity(archive.canonicalFile).toString(), false, 0L,
            protectedZip.size.toLong(), patch.size.toLong(), sha256Hex(before), sha256Hex(patch),
            sha256Hex(protectedZip.copyOfRange(patch.size, protectedZip.size)),
            0, 2, 2, (protectedZip.size - patch.size).toLong(), patch, before,
            outputs = listOf("one" to "hello", "two" to "world").map { (name, text) ->
                CutOutput(name, false, text.length.toLong(), sha256Hex(text.toByteArray()))
            }, cumulativeOutputBytes = 10L)
        val journal = LowSpaceZipJournal(dir)
        val generation = journal.saveIntent(intent)
        for ((key, expected) in listOf(null to LowSpaceFailure.PASSWORD_REQUIRED,
            "bad".toCharArray() to LowSpaceFailure.WRONG_PASSWORD)) {
            val engine = LowSpaceZipEngine(dir)
            val events = mutableListOf<LowSpaceProgress>()
            val failed = engine.resumePendingJob(password = key, expectedGeneration = generation, onProgress = events::add)
            assertEquals(expected, (failed as LowSpaceRunResult.Failed).failure)
            assertEquals(LowSpacePhase.FAILED, events.last().phase)
            assertEquals(0, events.last().filesDone)
            assertEquals(0L, events.last().bytesDone)
            assertEquals(0L, events.last().reclaimedBytes)
            assertArrayEquals(protectedZip, archive.readBytes())
            assertEquals(generation, engine.loadPendingJob()?.journalGeneration)
        }
        val done = LowSpaceZipEngine(dir).resumePendingJob(password = "molt-test".toCharArray(),
            expectedGeneration = generation) as LowSpaceRunResult.Completed
        assertEquals(2, done.filesExtracted)
        assertEquals(10L, done.bytesExtracted)
        ZipFile(archive).use { assertEquals(0, it.size()) }
    }

    @Test fun statePublicationFailureAfterSyncedTruncateKeepsRecoverableActiveWal() {
        val f = fixture()
        val blocker = File(f.journal, "low-space-zip.state.tmp")
        DiskAccess(f.archive).use { source ->
            source.afterTruncateSync = {
                blocker.mkdir()
                File(blocker, "nonempty").writeText("inject state replacement failure")
                source.afterTruncateSync = {}
            }
            val failed = f.engine(source).run(f.archive, f.destination, false)
            assertEquals(LowSpaceFailure.IO_ERROR, (failed as LowSpaceRunResult.Failed).failure)
        }
        val active = checkNotNull(f.engine().loadPendingJob())
        assertEquals(MoltRecoveryStage.CUT_INTENT, active.recoveryStage)
        assertTrue(File(f.journal, "low-space-zip.patch").exists())
        assertTrue(File(f.journal, "low-space-zip.oldpatch").exists())
        ZipFile(f.archive).use { assertEquals(f.count - 64, it.size()) }
        assertTrue(blocker.deleteRecursively())
        assertComplete(f, f.engine().resumePendingJob(expectedGeneration = active.journalGeneration))
    }

    @Test fun followingCutPublicationFailurePreservesPriorAuthorityAndCanReuseOutputs() {
        val f = fixture()
        val prior = pauseAfterFirst(f)
        val before = f.archive.readBytes()
        val blocker = File(f.journal, "low-space-zip.patch.tmp")
        val failed = f.engine().resumePendingJob(expectedGeneration = prior.journalGeneration, onProgress = {
            if (it.phase == LowSpacePhase.SHRINKING && !blocker.exists()) {
                blocker.mkdir()
                File(blocker, "nonempty").writeText("inject sidecar replacement failure")
            }
        })
        assertEquals(LowSpaceFailure.IO_ERROR, (failed as LowSpaceRunResult.Failed).failure)
        assertEquals(prior, f.engine().loadPendingJob())
        assertArrayEquals(before, f.archive.readBytes())
        assertTrue(f.parent.exists()) // Duplicate predecessor before the unpublised active cut.
        assertTrue(blocker.deleteRecursively())
        assertComplete(f, f.engine().resumePendingJob(expectedGeneration = prior.journalGeneration))
    }

    @Test fun rollingBackOrDiscardingFollowingActiveCutRestoresEarlierCheckpointWithNewGeneration() {
        for (tear in listOf(false, true)) {
            val f = fixture()
            val prior = pauseAfterFirst(f)
            val before = f.archive.readBytes()
            DiskAccess(f.archive, tear = tear, failWrite = true).use { source ->
                val failed = f.engine(source).resumePendingJob(expectedGeneration = prior.journalGeneration)
                assertEquals(LowSpaceFailure.IO_ERROR, (failed as LowSpaceRunResult.Failed).failure)
            }
            val active = checkNotNull(f.engine().loadPendingJob())
            assertEquals(MoltRecoveryStage.CUT_INTENT, active.recoveryStage)
            assertEquals(prior.journalGeneration, properties(f.state).getProperty("checkpointParent"))
            assertTrue(f.parent.isFile)
            if (tear) assertEquals(LowSpaceRecoveryResult.RolledBack, f.engine().rollbackPendingCut(
                f.archive, f.destination, active.journalGeneration))
            else assertEquals(LowSpaceDiscardResult.Discarded, f.engine().discardPendingJob(f.archive, active.journalGeneration))
            val restored = committed(f, 64)
            assertNotEquals(prior.journalGeneration, restored.journalGeneration)
            assertNotEquals(active.journalGeneration, restored.journalGeneration)
            assertArrayEquals(before, f.archive.readBytes())
            assertComplete(f, f.engine().resumePendingJob(expectedGeneration = restored.journalGeneration))
        }
    }

    @Test fun legacySecondCutWithoutCumulativeBytesKeepsOnlyVerifiedLowerBoundThroughResume() {
        val f = fixture()
        val prior = pauseAfterFirst(f)
        DiskAccess(f.archive, tear = true, failWrite = true).use { source ->
            assertTrue(f.engine(source).resumePendingJob(expectedGeneration = prior.journalGeneration) is LowSpaceRunResult.Failed)
        }
        // Earlier app versions cleared the first batch's WAL, and v3 did
        // not always include cumulative byte totals in the following intent.
        // All original second-batch proof fields remain byte-identical.
        val legacy = properties(f.state).apply {
            setProperty("version", "3")
            remove("cutVersion")
            remove("checkpointParent")
            remove("intentNonce")
            remove("outputBytes")
            remove("outputBytesExact")
        }
        writeProperties(f.state, legacy)
        assertTrue(f.parent.delete())
        val engine = f.engine()
        val active = checkNotNull(engine.loadPendingJob())
        val secondBatchBytes = (3 until 67).sumOf { data(it).size.toLong() }
        assertEquals(MoltRecoveryStage.CUT_INTENT, active.recoveryStage)
        assertFalse(active.bytesDoneExact)
        assertEquals(secondBatchBytes, active.bytesDone)
        val recoveredEvents = mutableListOf<LowSpaceProgress>()
        val paused = engine.resumePendingJob(expectedGeneration = active.journalGeneration,
            onProgress = recoveredEvents::add, isCancelled = {
                properties(f.state).getProperty("phase") == "COMMITTED_REMAINDER"
            }) as LowSpaceRunResult.Paused
        assertEquals(128, paused.filesDone)
        assertTrue(recoveredEvents.all { !it.bytesDoneExact && it.bytesTotal == 0L })
        val observed = checkNotNull(f.engine().loadPendingJob())
        assertEquals(MoltRecoveryStage.COMMITTED_REMAINDER, observed.recoveryStage)
        assertEquals(secondBatchBytes, observed.bytesDone)
        assertFalse(observed.bytesDoneExact)
        val events = mutableListOf<LowSpaceProgress>()
        val complete = f.engine().resumePendingJob(expectedGeneration = observed.journalGeneration,
            onProgress = events::add) as LowSpaceRunResult.Completed
        assertEquals(f.count, complete.filesExtracted)
        assertEquals((0 until 67).sumOf { data(it).size.toLong() }, complete.bytesExtracted)
        assertFalse(complete.bytesExtractedExact)
        assertTrue(events.all { !it.bytesDoneExact && it.bytesTotal == 0L })
        assertEquals(1f, events.last().fraction)
        repeat(f.count) { i -> assertArrayEquals(data(i), File(f.destination, name(i)).readBytes()) }
        ZipFile(f.archive).use { assertEquals(0, it.size()) }
        assertEquals(LowSpacePendingStatus.None, f.engine().pendingJobStatus())
    }

    @Test fun activeRedoCannotForgetMissingOrChangedPredecessorOutputs() {
        for (replace in listOf(false, true)) {
            val f = fixture()
            val prior = pauseAfterFirst(f)
            DiskAccess(f.archive, tear = true, failWrite = true).use { source ->
                assertTrue(f.engine(source).resumePendingJob(expectedGeneration = prior.journalGeneration) is LowSpaceRunResult.Failed)
            }
            val active = checkNotNull(f.engine().loadPendingJob())
            val torn = f.archive.readBytes()
            val oldOutput = File(f.destination, name(f.count - 1))
            if (replace) oldOutput.writeBytes(data(f.count - 1).also { it[0] = (it[0].toInt() xor 1).toByte() })
            else assertTrue(oldOutput.delete())

            val failed = f.engine().resumePendingJob(expectedGeneration = active.journalGeneration)
            assertTrue(failed.toString(), failed is LowSpaceRunResult.Failed)
            assertEquals(LowSpaceFailure.VERIFY_FAILED, (failed as LowSpaceRunResult.Failed).failure)
            assertArrayEquals(torn, f.archive.readBytes())
            assertEquals(active, f.engine().loadPendingJob())
            assertTrue(f.parent.isFile)

            oldOutput.writeBytes(data(f.count - 1))
            assertComplete(f, f.engine().resumePendingJob(expectedGeneration = active.journalGeneration))
        }
    }

    @Test fun reversibleQuarantineActivationPreservesMissingPredecessorAndStillAllowsRollback() {
        val f = fixture()
        val prior = pauseAfterFirst(f)
        val before = f.archive.readBytes()
        DiskAccess(f.archive, tear = true, failWrite = true).use { source ->
            assertTrue(f.engine(source).resumePendingJob(expectedGeneration = prior.journalGeneration) is LowSpaceRunResult.Failed)
        }
        val torn = f.archive.readBytes()
        val oldOutput = File(f.destination, name(f.count - 1))
        assertTrue(oldOutput.delete())
        assertEquals(LowSpaceDiscardResult.Discarded, f.engine().quarantinePendingJob())
        val backup = f.engine().listQuarantinedJobs(f.archive).single()
        val activated = f.engine().activateQuarantinedJob(backup.id, f.archive, f.destination) as LowSpaceRecoveryResult.Activated
        assertEquals(MoltRecoveryStage.CUT_INTENT, activated.job.recoveryStage)
        val failed = f.engine().resumePendingJob(expectedGeneration = activated.job.journalGeneration)
        assertEquals(LowSpaceFailure.VERIFY_FAILED, (failed as LowSpaceRunResult.Failed).failure)
        assertArrayEquals(torn, f.archive.readBytes())
        // Undo reconstructs the still-held source; unlike continuation it
        // does not need already-retired output proof to be available.
        assertEquals(LowSpaceRecoveryResult.RolledBack, f.engine().rollbackPendingCut(f.archive, f.destination, activated.job.journalGeneration))
        assertArrayEquals(before, f.archive.readBytes())
        val restored = committed(f, 64)
        assertEquals(LowSpaceFailure.VERIFY_FAILED, (f.engine().resumePendingJob(expectedGeneration = restored.journalGeneration)
            as LowSpaceRunResult.Failed).failure)
        oldOutput.writeBytes(data(f.count - 1))
        assertComplete(f, f.engine().resumePendingJob(expectedGeneration = restored.journalGeneration))
    }

    @Test fun alreadyShortenedActiveCutKeepsPredecessorEvidenceUntilItsOutputsReturn() {
        val f = fixture()
        val prior = pauseAfterFirst(f)
        val blocker = File(f.journal, "low-space-zip.state.tmp")
        DiskAccess(f.archive).use { source ->
            source.afterTruncateSync = {
                blocker.mkdir()
                File(blocker, "nonempty").writeText("inject second state replacement failure")
                source.afterTruncateSync = {}
            }
            val failed = f.engine(source).resumePendingJob(expectedGeneration = prior.journalGeneration)
            assertEquals(LowSpaceFailure.IO_ERROR, (failed as LowSpaceRunResult.Failed).failure)
        }
        val active = checkNotNull(f.engine().loadPendingJob())
        assertEquals(MoltRecoveryStage.CUT_INTENT, active.recoveryStage)
        assertTrue(f.parent.isFile)
        assertTrue(blocker.deleteRecursively())
        val shortened = f.archive.readBytes()
        val oldOutput = File(f.destination, name(f.count - 1))
        assertTrue(oldOutput.delete())
        val failed = f.engine().resumePendingJob(expectedGeneration = active.journalGeneration)
        assertEquals(LowSpaceFailure.VERIFY_FAILED, (failed as LowSpaceRunResult.Failed).failure)
        assertArrayEquals(shortened, f.archive.readBytes())
        assertEquals(active, f.engine().loadPendingJob())
        assertTrue(f.parent.isFile)
        assertEquals(LowSpaceDiscardResult.Discarded, f.engine().quarantinePendingJob())
        val backup = f.engine().listQuarantinedJobs(f.archive).single()
        val activation = f.engine().activateQuarantinedJob(backup.id, f.archive, f.destination)
        assertEquals(LowSpaceFailure.VERIFY_FAILED, (activation as LowSpaceRecoveryResult.Refused).failure)
        assertArrayEquals(shortened, f.archive.readBytes())
        assertEquals(LowSpacePendingStatus.None, f.engine().pendingJobStatus())
        oldOutput.writeBytes(data(f.count - 1))
        val restored = f.engine().activateQuarantinedJob(backup.id, f.archive, f.destination) as LowSpaceRecoveryResult.Activated
        assertEquals(MoltRecoveryStage.COMMITTED_REMAINDER, restored.job.recoveryStage)
        assertComplete(f, f.engine().resumePendingJob(expectedGeneration = restored.job.journalGeneration))
    }

    @Test fun predecessorStampChangeDuringActiveRecoveryPreventsRetirementOrHandoff() {
        for (afterCut in listOf(false, true)) {
            val f = fixture()
            val prior = pauseAfterFirst(f)
            DiskAccess(f.archive, tear = true, failWrite = true).use { source ->
                assertTrue(f.engine(source).resumePendingJob(expectedGeneration = prior.journalGeneration) is LowSpaceRunResult.Failed)
            }
            val oldSize = f.archive.length()
            val active = checkNotNull(f.engine().loadPendingJob())
            val priorFile = File(f.destination, name(f.count - 1))
            var removed = false
            DiskAccess(f.archive).use { source ->
                val remove = {
                    if (!removed) {
                        assertTrue(priorFile.delete())
                        removed = true
                    }
                }
                if (afterCut) source.afterTruncateSync = remove else source.afterNonTruncateSync = remove
                val failed = f.engine(source).resumePendingJob(expectedGeneration = active.journalGeneration)
                assertEquals(LowSpaceFailure.VERIFY_FAILED, (failed as LowSpaceRunResult.Failed).failure)
            }
            assertTrue(removed)
            if (afterCut) assertTrue(f.archive.length() < oldSize) else assertEquals(oldSize, f.archive.length())
            assertEquals(active, f.engine().loadPendingJob())
            assertTrue(f.parent.isFile)
            priorFile.writeBytes(data(f.count - 1))
            assertComplete(f, f.engine().resumePendingJob(expectedGeneration = active.journalGeneration))
        }
    }

    @Test fun predecessorTamperCannotBeSubstitutedByAnotherValidGeneration() {
        val f = fixture()
        val prior = pauseAfterFirst(f)
        DiskAccess(f.archive, tear = true, failWrite = true).use { source ->
            assertTrue(f.engine(source).resumePendingJob(expectedGeneration = prior.journalGeneration) is LowSpaceRunResult.Failed)
        }
        val torn = f.archive.readBytes()
        val props = properties(f.parent).apply { setProperty("intentNonce", UUID.randomUUID().toString()) }
        writeProperties(f.parent, props)
        val tampered = f.parent.readBytes()
        assertTrue(f.engine().pendingJobStatus() is LowSpacePendingStatus.Unreadable)
        assertEquals(LowSpaceFailure.JOURNAL_CORRUPT, (f.engine().resumePendingJob() as LowSpaceRunResult.Failed).failure)
        assertTrue(f.engine().rollbackPendingCut(f.archive, f.destination) is LowSpaceRecoveryResult.Refused)
        assertArrayEquals(torn, f.archive.readBytes())
        assertEquals(LowSpaceDiscardResult.Discarded, f.engine().quarantinePendingJob())
        val backup = f.journal.listFiles()!!.single { it.name.startsWith("low-space-quarantine-") }
        assertArrayEquals(tampered, File(backup, f.parent.name).readBytes())
        assertEquals(LowSpacePendingStatus.None, f.engine().pendingJobStatus())
    }

    @Test fun quarantinedCommittedAndActiveWithPredecessorCanBeReactivatedReadOnly() {
        for (tear in listOf(false, true)) {
            val f = fixture()
            val prior = pauseAfterFirst(f)
            if (tear) DiskAccess(f.archive, tear = true, failWrite = true).use { source ->
                assertTrue(f.engine(source).resumePendingJob(expectedGeneration = prior.journalGeneration) is LowSpaceRunResult.Failed)
            }
            val old = checkNotNull(f.engine().loadPendingJob())
            val snapshot = f.archive.readBytes()
            assertEquals(LowSpaceDiscardResult.Discarded, f.engine().quarantinePendingJob())
            val backup = f.engine().listQuarantinedJobs(f.archive).single()
            assertEquals(old.recoveryStage, backup.job.recoveryStage)
            val activated = f.engine().activateQuarantinedJob(backup.id, f.archive, f.destination)
                as LowSpaceRecoveryResult.Activated
            assertEquals(old.recoveryStage, activated.job.recoveryStage)
            assertNotEquals(old.journalGeneration, activated.job.journalGeneration)
            assertArrayEquals(snapshot, f.archive.readBytes())
            if (tear) {
                assertEquals(LowSpaceRecoveryResult.RolledBack, f.engine().rollbackPendingCut(f.archive, f.destination,
                    activated.job.journalGeneration))
                assertEquals(64, committed(f, 64).filesDone)
            }
            assertComplete(f, f.engine().resumePendingJob())
        }
    }

    @Test fun authorizedEmptyCleanupCanFinishAfterNameDisappearedButNeverDeletesReplacement() {
        val f = fixture(1)
        val original = f.archive.readBytes()
        val patch = LowSpaceZipFormat.parse(source(original)).buildTrailer(0)
        val old = original.copyOf(patch.size)
        val output = File(f.destination, name(0)).apply { parentFile!!.mkdirs(); writeBytes(data(0)) }
        val intent = CutIntent(f.archive.canonicalPath, f.destination.canonicalPath,
            directNamedIdentity(f.archive.canonicalFile).toString(), true, 0, original.size.toLong(), patch.size.toLong(),
            sha256Hex(old), sha256Hex(patch), sha256Hex(original.copyOfRange(patch.size, original.size)), 0, 1, 1,
            (original.size - patch.size).toLong(), patch, old, outputs = listOf(
                CutOutput(name(0), false, data(0).size.toLong(), sha256Hex(data(0)))), cumulativeOutputBytes = data(0).size.toLong())
        val journal = LowSpaceZipJournal(f.journal)
        val generation = journal.saveIntent(intent)
        RandomAccessFile(f.archive, "rw").use { src -> src.write(patch); src.setLength(patch.size.toLong()); src.fd.sync() }
        journal.commitProgress(generation)
        val marker = journal.markFinalCleanup(checkNotNull(journal.committedRecord()!!.job.journalGeneration))
        // Simulate death after the actual authorized unlink, before clearing the marker.
        assertTrue(f.archive.delete())
        output.writeText("changed")
        assertEquals(LowSpaceFailure.VERIFY_FAILED, (f.engine().resumePendingJob(expectedGeneration = marker.journalGeneration)
            as LowSpaceRunResult.Failed).failure)
        output.writeBytes(data(0))
        f.archive.writeBytes(original) // A replacement name, not the recorded inode.
        val replacement = f.archive.readBytes()
        assertEquals(LowSpaceFailure.SOURCE_CHANGED, (f.engine().resumePendingJob(expectedGeneration = marker.journalGeneration)
            as LowSpaceRunResult.Failed).failure)
        assertArrayEquals(replacement, f.archive.readBytes())
        assertTrue(f.archive.delete())
        // The archived record remains discoverable even after the source name
        // is gone. Activation is generation-bound, read-only and never creates
        // an empty replacement or removes a different name.
        assertEquals(LowSpaceDiscardResult.Discarded, f.engine().quarantinePendingJob())
        val backup = f.engine().listQuarantinedJobs().single()
        assertTrue(backup.job.finalCleanupAuthorized)
        assertEquals(marker.journalGeneration, backup.job.journalGeneration)
        assertEquals(LowSpaceFailure.SOURCE_CHANGED, (f.engine().activateQuarantinedJob(
            backup.id, f.archive, f.destination, expectedGeneration = "stale") as LowSpaceRecoveryResult.Refused).failure)
        val activated = f.engine().activateQuarantinedJob(backup.id, f.archive, f.destination,
            expectedGeneration = marker.journalGeneration) as LowSpaceRecoveryResult.Activated
        assertFalse(f.archive.exists())
        assertTrue(activated.job.finalCleanupAuthorized)
        val done = f.engine().resumePendingJob(expectedArchive = f.archive, expectedDestination = f.destination,
            expectedGeneration = activated.job.journalGeneration) as LowSpaceRunResult.Completed
        assertTrue(done.deletedEmptyZip)
        assertEquals(original.size.toLong(), done.bytesReclaimed)
        assertEquals(LowSpacePendingStatus.None, f.engine().pendingJobStatus())
    }

    @Test fun inaccessiblePrivateStateIsNotMistakenForAbsent() {
        val f = fixture(1)
        val path = f.journal.toPath()
        val permissions = Files.getPosixFilePermissions(path)
        try {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("---------"))
            assumeTrue(!Files.isReadable(path))
            assertTrue(LowSpaceZipJournal(f.journal).hasPending())
            assertTrue(f.engine().pendingJobStatus() is LowSpacePendingStatus.Unreadable)
            val before = f.archive.readBytes()
            assertEquals(LowSpaceFailure.JOB_PENDING, (f.engine().run(f.archive, f.destination)
                as LowSpaceRunResult.Failed).failure)
            assertArrayEquals(before, f.archive.readBytes())
            assertTrue(f.destination.listFiles()!!.isEmpty())
        } finally {
            Files.setPosixFilePermissions(path, permissions)
        }
    }

    private fun properties(file: File): Properties {
        val bytes = file.readBytes()
        return Properties().apply { load(bytes.copyOfRange(65, bytes.size).inputStream()) }
    }

    private fun writeProperties(file: File, props: Properties) {
        val body = java.io.ByteArrayOutputStream().apply { props.store(this, "test tamper") }.toByteArray()
        file.writeBytes((sha256Hex(body) + "\n").toByteArray(Charsets.US_ASCII) + body)
    }

    private fun source(bytes: ByteArray) = object : RandomAccessSource {
        override val length = bytes.size.toLong()
        override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
            bytes.copyInto(buffer, dstOffset, offset.toInt(), offset.toInt() + count)
        }
        override fun close() = Unit
    }

    private class DiskAccess(source: File, private val tear: Boolean = false, private val failWrite: Boolean = false) :
        LowSpaceArchiveAccess {
        override val archive = source.canonicalFile
        private val file = RandomAccessFile(archive, "rw")
        private val named = directNamedIdentity(archive)
        override val identity = named.toString()
        override val device = named.device
        override val inode = named.inode
        override val length get() = file.length()
        private var truncated = false
        var afterTruncateSync: () -> Unit = {}
        var afterNonTruncateSync: () -> Unit = {}
        override fun verifyNamedSource() = runCatching { directNamedIdentity(archive) == named }.getOrDefault(false)
        override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
            synchronized(file) { file.seek(offset); file.readFully(buffer, dstOffset, count) }
        }
        override fun writeFully(offset: Long, buffer: ByteArray, srcOffset: Int, count: Int) {
            file.seek(offset)
            if (failWrite) {
                if (tear) {
                    file.write(buffer, srcOffset, maxOf(1, count / 2))
                    file.fd.sync()
                }
                throw IOException("injected trailer write failure")
            }
            file.write(buffer, srcOffset, count)
        }
        override fun truncate(newLength: Long) { file.setLength(newLength); truncated = true }
        override fun sync() {
            file.fd.sync()
            if (truncated) afterTruncateSync() else afterNonTruncateSync()
        }
        override fun close() = file.close()
    }

    private val protectedZip = (
        "504b03040a00090000000000215c86a610361100000005000000030000006f6e6507f5b1729538f7233f8b5cfce4" +
        "7ee4c815504b070886a610361100000005000000504b03040a00090000000000215c4311773a1100000005000000" +
        "0300000074776f79f8a3388ab5929e3dd9211258b0335bef504b07084311773a1100000005000000504b01021e03" +
        "0a00090000000000215c86a610361100000005000000030000000000000000000000a481000000006f6e65504b01" +
        "021e030a00090000000000215c4311773a1100000005000000030000000000000000000000a4814200000074776f" +
        "504b0506000000000200020062000000840000000000"
    ).chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun appendProtectedPrefix(archive: File, count: Int) {
        val tail = archive.readBytes()
        val buffer = ByteBuffer.wrap(tail).order(ByteOrder.LITTLE_ENDIAN)
        val end = tail.size - 22
        val central = buffer.getInt(end + 16)
        var at = central
        repeat(count) {
            buffer.putInt(at + 42, buffer.getInt(at + 42) + 132)
            at += 46 + (buffer.getShort(at + 28).toInt() and 0xFFFF) +
                (buffer.getShort(at + 30).toInt() and 0xFFFF) + (buffer.getShort(at + 32).toInt() and 0xFFFF)
        }
        assertEquals(end, at)
        buffer.putShort(end + 8, (count + 2).toShort())
        buffer.putShort(end + 10, (count + 2).toShort())
        buffer.putInt(end + 12, end - central + 98)
        buffer.putInt(end + 16, central + 132)
        archive.writeBytes(protectedZip.copyOf(132) + tail.copyOf(central) +
            protectedZip.copyOfRange(132, 230) + tail.copyOfRange(central, tail.size))
    }
}
