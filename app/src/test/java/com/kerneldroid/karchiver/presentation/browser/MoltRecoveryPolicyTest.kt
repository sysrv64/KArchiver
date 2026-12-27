package com.kerneldroid.karchiver.presentation.browser

import com.kerneldroid.karchiver.data.lowspace.LowSpaceFailure
import com.kerneldroid.karchiver.data.lowspace.LowSpacePendingStatus
import com.kerneldroid.karchiver.data.lowspace.LowSpacePhase
import com.kerneldroid.karchiver.data.lowspace.LowSpaceProgress
import com.kerneldroid.karchiver.data.lowspace.MoltRecoveryStage
import com.kerneldroid.karchiver.data.lowspace.PendingLowSpaceJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class MoltRecoveryPolicyTest {
    @get:Rule val tmp = TemporaryFolder()
    private val job = PendingLowSpaceJob(
        archivePath = "/archive.zip", destDir = "/out", filesDone = 1, filesTotal = 2,
        remainingEntries = 1, reclaimedBytes = 128, deleteEmptyZip = false,
        sourceIdentity = "12:34", journalGeneration = "generation"
    )
    private val pending = LowSpacePendingStatus.Pending(job, discardCandidate = true)

    @Test fun standardOptionsCanBeReviewedAfterAnUncommittedCompatibilityFailure() {
        val failed = LowSpaceProgress(LowSpacePhase.FAILED, filesTotal = 31)
        val noJournal = LowSpacePendingStatus.None
        assertTrue(canReviewStandardAfterMoltFailure(LowSpaceFailure.UNSAFE_STAGING, failed, noJournal))
        assertTrue(canReviewStandardAfterMoltFailure(LowSpaceFailure.UNSUPPORTED_METHOD, failed, noJournal))
        assertFalse(canReviewStandardAfterMoltFailure(LowSpaceFailure.UNSAFE_PATH, failed, noJournal))
        assertFalse(canReviewStandardAfterMoltFailure(LowSpaceFailure.SYMLINK, failed, noJournal))
        assertFalse(canReviewStandardAfterMoltFailure(LowSpaceFailure.RECOVERY_PATH_CONFLICT, failed, noJournal))
        assertFalse(canReviewStandardAfterMoltFailure(LowSpaceFailure.RATIO_LIMIT_EXCEEDED, failed, noJournal))
    }

    @Test fun standardOptionsNeedFreshEmptyRecoveryStatusAndNoCommittedProgress() {
        val failure = LowSpaceFailure.UNSAFE_STAGING
        val failed = LowSpaceProgress(LowSpacePhase.FAILED, filesTotal = 31)
        val noJournal = LowSpacePendingStatus.None
        for (status in listOf(null, LowSpacePendingStatus.Busy, LowSpacePendingStatus.Unreadable(null), pending)) {
            assertFalse(canReviewStandardAfterMoltFailure(failure, failed, status))
        }
        for (progress in listOf(null, failed.copy(phase = LowSpacePhase.SCANNING), failed.copy(filesDone = 1),
            failed.copy(bytesDone = 1L), failed.copy(reclaimedBytes = 1L))) {
            assertFalse(canReviewStandardAfterMoltFailure(failure, progress, noJournal))
        }
    }

    @Test fun committedProgressCanResumeButNeverRollBackAlreadyRemovedData() {
        val saved = pending.copy(job = job.copy(recoveryStage = MoltRecoveryStage.COMMITTED_REMAINDER))
        assertTrue(moltRecoveryControls(true, false, saved, true).canResume)
        for (actor in listOf(false, true)) assertFalse(canRollbackMoltRecovery(saved, actor))
        assertTrue(canRollbackMoltRecovery(pending, false))
        val cannotDiscard = pending.copy(discardCandidate = false)
        assertFalse(canRollbackMoltRecovery(cannotDiscard, false))
        assertTrue(canRollbackMoltRecovery(cannotDiscard, true))
        assertFalse(canRollbackMoltRecovery(pending.copy(job = job.copy(journalGeneration = null)), true))
    }

    @Test fun partialOutputRecoveryNeverOffersRollbackButKeepsResumeAvailable() {
        val partial = pending.copy(job = job.copy(partialOutput = true))
        assertTrue(moltRecoveryControls(true, false, partial, true).canResume)
        for (actor in listOf(false, true)) assertFalse(canRollbackMoltRecovery(partial, actor))
    }

    @Test fun anotherRecordedSplitVolumeCannotExtractOrDeleteButCannotResumeAsAnchorEither() {
        val controls = moltRecoveryControls(
            true, true, pending, false, selectedMemberOfPending = true
        )
        assertFalse(controls.canResume)
        assertFalse(controls.canStartFresh)
        assertFalse(controls.canExtractNormally)
        assertFalse(controls.canDeleteOriginal)
    }

    @Test fun missingSourceRouteRequiresAuthenticatedFinalCleanupAndExactDirectName() {
        val selected = File(tmp.root.canonicalFile, "finished.zip")
        val final = job.copy(
            archivePath = selected.path, filesDone = 2, filesTotal = 2, remainingEntries = 0,
            deleteEmptyZip = true, recoveryStage = MoltRecoveryStage.COMMITTED_REMAINDER,
            finalCleanupAuthorized = true
        )
        assertTrue(isMissingMoltFinalCleanup(final, selected))
        for (invalid in listOf(
            final.copy(finalCleanupAuthorized = false),
            final.copy(recoveryStage = MoltRecoveryStage.CUT_INTENT),
            final.copy(remainingEntries = 1),
            final.copy(filesDone = 1),
            final.copy(deleteEmptyZip = false),
            final.copy(journalGeneration = null),
            final.copy(sourceIdentity = "saf:authority:12:34"),
            final.copy(sourceIdentity = "nightzuku:0:12:34"),
            final.copy(sourceIdentity = "split-v1:12:34,35")
        )) assertFalse(isMissingMoltFinalCleanup(invalid, selected))
        assertFalse(isMissingMoltFinalCleanup(final, File(tmp.root, "other.zip")))
        selected.writeText("replacement")
        assertFalse(isMissingMoltFinalCleanup(final, selected))
        assertTrue(selected.delete())
        Files.createSymbolicLink(selected.toPath(), File(tmp.root, "missing-target").toPath())
        assertFalse(isMissingMoltFinalCleanup(final, selected))
    }

    @Test fun routeProofCannotAuthorizeAChangedGenerationActorDestinationOrRequest() {
        val request = Any()
        val proof = MoltResumeRouteProof(request, job, issue = null)
        assertTrue(proof.matches(request, job))
        assertFalse(proof.matches(Any(), job))
        assertFalse(proof.matches(request, job.copy(journalGeneration = "new-generation")))
        assertFalse(proof.matches(request, job.copy(sourceIdentity = "12:99")))
        assertFalse(proof.matches(request, job.copy(destDir = "/different")))
        assertFalse(proof.matches(request, null))
    }

    @Test fun recordedDestinationMustExistAsItsOwnCanonicalDirectory() {
        val existing = tmp.newFolder().canonicalFile
        assertTrue(recordedMoltDestinationReady(job.copy(destDir = existing.path)))
        val missing = File(existing, "missing")
        assertFalse(recordedMoltDestinationReady(job.copy(destDir = missing.path)))
        val file = File(existing, "replacement").apply { writeText("not a directory") }
        assertFalse(recordedMoltDestinationReady(job.copy(destDir = file.path)))
        val symlink = File(tmp.root, "directory-alias")
        Files.createSymbolicLink(symlink.toPath(), existing.toPath())
        assertFalse(recordedMoltDestinationReady(job.copy(destDir = symlink.absolutePath)))
    }

    @Test fun recoveryDestinationMustRemainOnTheRecordedSourceDeviceForEveryRoute() {
        val destination = tmp.newFolder().canonicalFile
        val device = (Files.getAttribute(destination.toPath(), "unix:dev") as Number).toLong()
        val wrongDevice = device xor 1L
        fun identities(dev: Long) = listOf(
            "$dev:34", "saf:com.android.externalstorage.documents:$dev:34",
            "shizuku:0:$dev:34", "shizuku:2000:$dev:34",
            "nightzuku:0:$dev:34", "nightzuku:2000:$dev:34",
            "split-v1:$dev:34,35", "classic-v1:$dev:34,35"
        )
        for (identity in identities(device)) {
            assertEquals(identity, device, recordedMoltSourceDevice(identity))
            assertNull(identity, recordedMoltDestinationIssue(job.copy(destDir = destination.path, sourceIdentity = identity)))
        }
        for (identity in identities(wrongDevice)) {
            assertEquals(identity, MoltRecoveryIssue.DIFFERENT_VOLUME,
                recordedMoltDestinationIssue(job.copy(destDir = destination.path, sourceIdentity = identity)))
        }
        for (identity in listOf(null, "12", "saf:unknown:$device:34", "shizuku:1000:$device:34", "split-v1:$device:34,34", "prefix:$device:34")) {
            assertNull(recordedMoltSourceDevice(identity))
            assertEquals(MoltRecoveryIssue.SOURCE_UNAVAILABLE,
                recordedMoltDestinationIssue(job.copy(destDir = destination.path, sourceIdentity = identity)))
        }
        assertEquals(MoltRecoveryIssue.DESTINATION_UNAVAILABLE,
            recordedMoltDestinationIssue(job.copy(destDir = File(destination, "absent").path, sourceIdentity = "$device:34")))
        val failure = MoltResumeRouteProof(Any(), job, MoltRecoveryIssue.DIFFERENT_VOLUME)
        assertFalse(failure.available)
    }

    @Test fun optingOutPreventsFreshRunsButDoesNotHideASelectedRecovery() {
        val controls = moltRecoveryControls(true, false, pending, true)
        assertTrue(controls.canRecover)
        assertTrue(controls.canResume)
        assertFalse(controls.canStartFresh)
        assertFalse(controls.canExtractNormally)
        assertFalse(controls.canDeleteOriginal)
    }

    @Test fun optingOutWithNoJournalOnlyAllowsOrdinaryExtraction() {
        val controls = moltRecoveryControls(true, false, LowSpacePendingStatus.None, false)
        assertFalse(controls.canStartFresh)
        assertFalse(controls.canResume)
        assertTrue(controls.canExtractNormally)
        assertTrue(controls.canDeleteOriginal)
    }

    @Test fun aFreshRunNeedsOptInAndAnActuallyEmptyJournal() {
        for (status in listOf(null, pending, LowSpacePendingStatus.Busy, LowSpacePendingStatus.Unreadable(null))) {
            assertFalse(moltRecoveryControls(true, true, status, false).canStartFresh)
        }
        assertTrue(moltRecoveryControls(true, true, LowSpacePendingStatus.None, false).canStartFresh)
    }

    @Test fun otherArchivesCanStillUseNormalExtractButNeverResumeAnotherJob() {
        val controls = moltRecoveryControls(true, true, pending, false)
        assertTrue(controls.canExtractNormally)
        assertTrue(controls.canDeleteOriginal)
        assertFalse(controls.canResume)
        assertFalse(controls.canStartFresh)
    }

    @Test fun recoveryRequiresGenerationForResumeAndACompatiblePlatform() {
        val noGeneration = pending.copy(job = job.copy(journalGeneration = null))
        assertFalse(moltRecoveryControls(true, false, noGeneration, true).canResume)
        val unsupported = moltRecoveryControls(false, true, pending, true)
        assertFalse(unsupported.canRecover)
        assertFalse(unsupported.canResume)
        assertFalse(unsupported.canStartFresh)
    }

    @Test fun loadingOrBusyCannotAuthorizeOrdinaryExtractionOrDeletion() {
        for (status in listOf(null, LowSpacePendingStatus.Busy)) {
            val controls = moltRecoveryControls(true, false, status, false)
            assertFalse(controls.canExtractNormally)
            assertFalse(controls.canDeleteOriginal)
        }
    }

    @Test fun unclassifiedJournalCannotAuthorizeOrdinaryPublicationOrAutomaticDeletion() {
        val controls = moltRecoveryControls(true, false, LowSpacePendingStatus.Unreadable(null), false)
        assertFalse(controls.canExtractNormally)
        assertFalse(controls.canDeleteOriginal)
    }

    @Test fun readableConflictMetadataProtectsItsArchiveWithoutBlockingUnrelatedStandardExtraction() {
        val damaged = LowSpacePendingStatus.Unreadable("patch damaged")
        val unrelated = moltRecoveryControls(true, false, damaged, false, conflictStatus = pending)
        assertTrue(unrelated.canExtractNormally)
        assertFalse(unrelated.canDeleteOriginal)
        assertFalse(unrelated.canResume)
        val selected = moltRecoveryControls(
            true, false, damaged, false, selectedMemberOfPending = true, conflictStatus = pending
        )
        assertFalse(selected.canExtractNormally)
        assertFalse(selected.canDeleteOriginal)
    }

    @Test fun pendingJournalWithUnresolvedSelectedPathFailsClosed() {
        val controls = moltRecoveryControls(true, true, pending, false, selectedPathKnown = false)
        assertFalse(controls.canExtractNormally)
        assertFalse(controls.canDeleteOriginal)
        assertFalse(controls.canResume)
    }

    @Test fun unsupportedOrdinaryFormatsAreNotBlockedByMoltUiProbe() {
        val controls = moltRecoveryControls(false, false, null, false)
        assertTrue(controls.canExtractNormally)
        assertTrue(controls.canDeleteOriginal)
    }
}
