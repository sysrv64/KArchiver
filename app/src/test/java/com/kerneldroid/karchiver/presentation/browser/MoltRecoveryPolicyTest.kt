package com.kerneldroid.karchiver.presentation.browser

import com.kerneldroid.karchiver.data.lowspace.LowSpacePendingStatus
import com.kerneldroid.karchiver.data.lowspace.PendingLowSpaceJob
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MoltRecoveryPolicyTest {
    private val job = PendingLowSpaceJob(
        archivePath = "/archive.zip", destDir = "/out", filesDone = 1, filesTotal = 2,
        remainingEntries = 1, reclaimedBytes = 128, deleteEmptyZip = false,
        sourceIdentity = "12:34", journalGeneration = "generation"
    )
    private val pending = LowSpacePendingStatus.Pending(job, discardCandidate = true)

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

    @Test fun unreadableJournalAllowsKeepingOriginalButNeverAutomaticDeletion() {
        val controls = moltRecoveryControls(true, false, LowSpacePendingStatus.Unreadable(null), false)
        assertTrue(controls.canExtractNormally)
        assertFalse(controls.canDeleteOriginal)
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
