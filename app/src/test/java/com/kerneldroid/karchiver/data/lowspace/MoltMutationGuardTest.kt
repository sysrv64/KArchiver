package com.kerneldroid.karchiver.data.lowspace

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class MoltMutationGuardTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun sourceAncestorsAndDestinationRootAreProtectedWithoutBlockingUnrelatedDescendants() {
        val root = tmp.newFolder().canonicalFile
        val source = File(root, "source/Archive.zip.001")
        val dest = File(root, "output")
        val journal = tmp.newFolder()
        val job = PendingLowSpaceJob(
            source.path, dest.path, 2, 4, 2, 64, false,
            sourceIdentity = "split-v1:10:100,101,102", journalGeneration = "generation"
        )
        val status = LowSpacePendingStatus.Pending(job, discardCandidate = true)
        fun allowed(path: File) = moltMutationMayTouch(status, listOf(path), journal)
        for (candidate in listOf(root, source.parentFile, source, File(source.parentFile, "Archive.zip.002"),
            File(source.parentFile, "archive.ZIP.003"), File(source.parentFile, "Archive.zip.004"),
            File(source.parentFile, "Archive.zip.0009/subdirectory"), dest, journal, File(journal, "low-space-zip.state"))) {
            assertFalse(candidate.path, allowed(candidate))
        }
        for (candidate in listOf(File(source.parentFile, "Another.zip"), File(source.parentFile, "Archive.zip.004.bak"),
            File(dest, "other.txt"), File(root, "unrelated"), File(journal, "unrelated-private-file"))) {
            assertTrue(candidate.path, allowed(candidate))
        }
        assertFalse(moltMutationMayTouch(LowSpacePendingStatus.Unreadable("bad"), listOf(source), journal))
        assertTrue(moltMutationMayTouch(LowSpacePendingStatus.None, listOf(source), journal))
    }


    @Test fun extractionAndManualCreationCannotIntroduceUnrecordedNumberedVolumes() {
        val root = tmp.newFolder().canonicalFile
        val journal = tmp.newFolder()
        for ((anchor, fresh, unrelated) in listOf(
            Triple("Archive.zip.001", "archive.ZIP.009", "Archive.zip.notes"),
            Triple("Archive.7z.001", "archive.7z.1000", "Archive2.7z.003"),
            Triple("Archive.part01.rar", "archive.PART009.RAR", "Archive2.part03.rar"),
        )) {
            val status = LowSpacePendingStatus.Pending(PendingLowSpaceJob(
                File(root, anchor).path, File(root, "out").path, 1, 2, 1, 64, false,
                sourceIdentity = "split-v1:10:100,101", journalGeneration = "generation"
            ), discardCandidate = true)
            val candidate = File(root, fresh)
            assertFalse(anchor, moltMutationMayTouch(status, listOf(candidate), journal))
            assertFalse(anchor, moltOrdinaryExtractionDestinationAllowed(status, File(candidate, "nested")))
            assertTrue(anchor, moltMutationMayTouch(status, listOf(File(root, unrelated)), journal))
            assertTrue(anchor, moltOrdinaryExtractionDestinationAllowed(status, File(root, unrelated)))
        }
    }

    @Test fun conventionalSplitNamespaceAlsoRemainsPinnedAcrossNewWrites() {
        val root = tmp.newFolder().canonicalFile
        val journal = tmp.newFolder()
        val status = LowSpacePendingStatus.Pending(PendingLowSpaceJob(
            File(root, "Archive.zip").path, File(root, "out").path, 1, 2, 1, 64, false,
            sourceIdentity = "classic-v1:10:100,101", journalGeneration = "generation"
        ), discardCandidate = true)
        for (candidate in listOf("Archive.z01", "archive.z09", "Archive.Z100", "Archive.z002/nested")) {
            assertFalse(candidate, moltMutationMayTouch(status, listOf(File(root, candidate)), journal))
            assertFalse(candidate, moltOrdinaryExtractionDestinationAllowed(status, File(root, candidate)))
        }
        for (unrelated in listOf("Archive.z01.bak", "Archive2.z03", "Archive.zip.notes")) {
            assertTrue(unrelated, moltMutationMayTouch(status, listOf(File(root, unrelated)), journal))
            assertTrue(unrelated, moltOrdinaryExtractionDestinationAllowed(status, File(root, unrelated)))
        }
    }

    @Test fun inodeAliasAndLexicalSymlinkCannotMoveARecordedDirectSource() {
        val parent = tmp.newFolder().canonicalFile
        val source = File(parent, "source.zip").apply { writeText("source") }
        val identity = directNamedIdentity(source).toString()
        val moved = File(parent, "renamed.zip")
        val status = LowSpacePendingStatus.Pending(PendingLowSpaceJob(
            source.path, File(parent, "out").path, 1, 2, 1, 64, false,
            sourceIdentity = identity, journalGeneration = "generation"
        ), discardCandidate = true)
        val journal = tmp.newFolder()
        Files.move(source.toPath(), moved.toPath())
        assertFalse(moltMutationMayTouch(status, listOf(moved), journal))
        val alias = File(parent, "alias.zip")
        Files.createSymbolicLink(alias.toPath(), moved.toPath())
        assertFalse(moltMutationMayTouch(status, listOf(alias), journal))
        val hardLink = File(parent, "hard-link.zip")
        Files.createLink(hardLink.toPath(), moved.toPath())
        assertFalse(moltMutationMayTouch(status, listOf(hardLink), journal))
        assertFalse(moltMutationMayTouch(status, listOf(moved), journal))
        val other = File(parent, "unrelated.zip").apply { writeText("other") }
        assertTrue(moltMutationMayTouch(status, listOf(other), journal))
    }

    @Test fun extractionCannotPublishIntoAnAncestorOfTheRecordedSource() {
        val root = tmp.newFolder().canonicalFile
        val source = File(root, "nested/archive.zip")
        val dest = File(root, "out")
        val status = LowSpacePendingStatus.Pending(PendingLowSpaceJob(
            source.path, dest.path, 1, 2, 1, 64, false,
            sourceIdentity = "12:34", journalGeneration = "generation"
        ), discardCandidate = true)
        assertFalse(moltOrdinaryExtractionDestinationAllowed(status, root))
        assertFalse(moltOrdinaryExtractionDestinationAllowed(status, checkNotNull(source.parentFile)))
        assertFalse(moltOrdinaryExtractionDestinationAllowed(status, dest))
        assertTrue(moltOrdinaryExtractionDestinationAllowed(status, File(root, "unrelated-output")))
        assertTrue(moltOrdinaryExtractionDestinationAllowed(status, File(source.parentFile, "new-subfolder")))
        assertTrue(moltOrdinaryExtractionDestinationAllowed(status, File(dest, "new-subfolder")))
    }

    @Test fun liveCommittedCheckpointBlocksOrdinarySourceMutationAndAllowsUnrelatedWork() = runBlocking {
        val parent = tmp.newFolder().canonicalFile
        val source = File(parent, "pending.zip")
        ZipOutputStream(source.outputStream()).use { out ->
            repeat(MoltBatchWindow.MAX_FILES + 3) { index ->
                out.putNextEntry(ZipEntry("member-$index.txt"))
                out.write("output-$index".toByteArray())
                out.closeEntry()
            }
        }
        val destination = File(parent, "out")
        val journal = tmp.newFolder()
        val engine = LowSpaceZipEngine(journal)
        var paused = false
        val initial = engine.run(source, destination, onProgress = {
            if (it.phase == LowSpacePhase.SHRINKING) paused = true
        }, isCancelled = { paused })
        assertTrue(initial.toString(), initial is LowSpaceRunResult.Paused)
        val saved = engine.pendingJobStatus() as LowSpacePendingStatus.Pending
        assertEquals(MoltRecoveryStage.COMMITTED_REMAINDER, saved.job.recoveryStage)
        val remainder = source.readBytes()
        val refused = withMoltFileMutation<Unit>(journal, listOf(source)) {
            error("The recorded archive must not reach a manual delete or rename")
        }
        assertTrue(refused.exceptionOrNull() is MoltMutationDenied)
        val unrelated = File(parent, "note.txt")
        assertTrue(withMoltFileMutation(journal, listOf(unrelated)) {
            unrelated.writeText("allowed")
            Result.success(Unit)
        }.isSuccess)
        val extraction = withMoltOrdinaryExtraction<Unit>(journal, source, File(parent, "other-output")) {
            error("An ordinary extraction may not open the pending source")
        }
        assertTrue(extraction.exceptionOrNull() is MoltMutationDenied)
        val opaqueUriSave = withMoltOpaqueFileMutation<Unit>(journal) {
            error("An opaque URI has no proven unrelated target")
        }
        assertTrue(opaqueUriSave.exceptionOrNull() is MoltMutationDenied)
        assertArrayEquals(remainder, source.readBytes())
        val resumed = engine.resumePendingJob(
            expectedArchive = source, expectedDestination = destination,
            expectedGeneration = saved.job.journalGeneration
        )
        assertTrue(resumed.toString(), resumed is LowSpaceRunResult.Completed)
        assertEquals(LowSpacePendingStatus.None, engine.pendingJobStatus())
    }

    @Test fun liveSplitCheckpointRefusesPreQueueDirectoryReservationWithoutChangingTheSourceSet() = runBlocking {
        val parent = tmp.newFolder().canonicalFile
        val bytes = ByteArrayOutputStream().apply {
            ZipOutputStream(this).use { out ->
                repeat(MoltBatchWindow.MAX_FILES + 3) { index ->
                    out.putNextEntry(ZipEntry("file-$index.txt"))
                    out.write("content-$index".repeat(40).toByteArray())
                    out.closeEntry()
                }
            }
        }.toByteArray()
        bytes.toList().chunked(1024).forEachIndexed { index, part ->
            File(parent, "parts.zip.${(index + 1).toString().padStart(3, '0')}").writeBytes(part.toByteArray())
        }
        val source = File(parent, "parts.zip.001")
        val destination = tmp.newFolder().canonicalFile
        val journal = tmp.newFolder()
        val engine = LowSpaceZipEngine(journal)
        var pause = false
        val first = engine.run(source, destination, onProgress = {
            if (it.phase == LowSpacePhase.SHRINKING) pause = true
        }, isCancelled = { pause })
        assertTrue(first.toString(), first is LowSpaceRunResult.Paused)
        val saved = (engine.pendingJobStatus() as LowSpacePendingStatus.Pending).job
        assertEquals(MoltRecoveryStage.COMMITTED_REMAINDER, saved.recoveryStage)
        val parts = MoltSplitArchiveAccess.discover(source)
        val before = parts.map(File::readBytes)
        val prospective = File(parent, "parts.zip.099")
        assertFalse(prospective.exists())
        val ordinaryArchive = File(parent, "unrelated.zip").apply { writeBytes(bytes) }
        val refused = withMoltOrdinaryExtraction<Unit>(journal, ordinaryArchive, prospective) {
            error("A pre-queue destination reservation must not create a new numbered volume")
        }
        assertTrue(refused.exceptionOrNull() is MoltMutationDenied)
        val manual = withMoltFileMutation<Unit>(journal, listOf(prospective)) {
            error("A manual mutation must not create a new numbered volume")
        }
        assertTrue(manual.exceptionOrNull() is MoltMutationDenied)
        assertFalse(prospective.exists())
        assertEquals(parts, MoltSplitArchiveAccess.discover(source))
        parts.zip(before).forEach { (part, content) -> assertArrayEquals(content, part.readBytes()) }
        val resumed = engine.resumePendingJob(expectedArchive = source, expectedDestination = destination,
            expectedGeneration = saved.journalGeneration)
        assertTrue(resumed.toString(), resumed is LowSpaceRunResult.Completed)
        assertEquals(LowSpacePendingStatus.None, engine.pendingJobStatus())
    }

    @Test fun unknownJournalDirectoryNeverAuthorizesMutationCallbacks() = runBlocking {
        val target = tmp.newFile("target.txt")
        val manual = withMoltFileMutation<Unit>(null, listOf(target)) {
            error("Mutation must await the application recovery context")
        }
        val extraction = withMoltOrdinaryExtraction<Unit>(null, target, tmp.newFolder()) {
            error("Extraction must await the application recovery context")
        }
        val opaque = withMoltOpaqueFileMutation<Unit>(null) {
            error("URI write must await the application recovery context")
        }
        assertTrue(manual.exceptionOrNull() is MoltMutationDenied)
        assertTrue(extraction.exceptionOrNull() is MoltMutationDenied)
        assertTrue(opaque.exceptionOrNull() is MoltMutationDenied)
        assertEquals(0L, target.length())
    }

    @Test fun ordinaryMutationRunsOnEmptyJournalAndReleasesOnFailure() = runBlocking {
        val journal = tmp.newFolder()
        val target = tmp.newFile("normal.txt")
        val result = withMoltFileMutation(journal, listOf(target)) {
            target.writeText("updated")
            Result.success(Unit)
        }
        assertTrue(result.isSuccess)
        assertEquals("updated", target.readText())
        assertTrue(withMoltOpaqueFileMutation(journal) { Result.success(Unit) }.isSuccess)
    }

    @Test fun concurrentStatusChecksAndOrdinaryMutationsNeverSpuriouslyReportBusy() = runBlocking {
        val journal = tmp.newFolder().canonicalFile
        val workDir = tmp.newFolder().canonicalFile
        val workers = 12
        val iterations = 150
        val barrier = java.util.concurrent.CyclicBarrier(workers)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(workers)
        try {
            val futures = (0 until workers).map { worker ->
                pool.submit<Unit> {
                    val target = File(workDir, "copy-$worker.txt")
                    barrier.await()
                    repeat(iterations) { step ->
                        val engine = LowSpaceZipEngine(journal)
                        assertEquals("worker=$worker step=$step", LowSpacePendingStatus.None, engine.pendingConflictStatus())
                        assertEquals("worker=$worker step=$step", LowSpacePendingStatus.None, engine.pendingJobStatus())
                        assertTrue(engine.listQuarantinedJobs().isEmpty())
                        val outcome = runBlocking {
                            withMoltFileMutation(journal, listOf(target)) {
                                Result.success(step)
                            }
                        }
                        assertTrue(outcome.toString(), outcome.isSuccess)
                    }
                }
            }
            futures.forEach { it.get() }
        } finally {
            pool.shutdownNow()
        }
    }
}
