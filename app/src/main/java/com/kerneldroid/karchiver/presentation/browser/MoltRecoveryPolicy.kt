package com.kerneldroid.karchiver.presentation.browser

import com.kerneldroid.karchiver.data.lowspace.LowSpacePendingStatus
import com.kerneldroid.karchiver.data.lowspace.MoltRecoveryStage
import com.kerneldroid.karchiver.data.lowspace.PendingLowSpaceJob
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import com.kerneldroid.karchiver.data.lowspace.moltJournalAllowsOrdinaryExtract
import com.kerneldroid.karchiver.data.lowspace.moltJournalAllowsOriginalDeletion

/**
 * The experimental-feature setting gates new destructive jobs, not access to
 * existing recovery evidence. A recorded resume is explicit and generation-bound.
 */
internal data class MoltRecoveryControls(
    val canRecover: Boolean,
    val canStartFresh: Boolean,
    val canResume: Boolean,
    val canExtractNormally: Boolean,
    val canDeleteOriginal: Boolean,
)

internal fun moltRecoveryControls(
    supportsArchive: Boolean,
    optedIn: Boolean,
    status: LowSpacePendingStatus?,
    pendingForThis: Boolean,
    selectedPathKnown: Boolean = true,
    selectedMemberOfPending: Boolean = pendingForThis,
    conflictStatus: LowSpacePendingStatus? = status,
): MoltRecoveryControls {
    val current = (status as? LowSpacePendingStatus.Pending)?.job
    val matchingPending = pendingForThis && current != null
    val protectedByPending = (pendingForThis || selectedMemberOfPending) &&
        conflictStatus is LowSpacePendingStatus.Pending
    return MoltRecoveryControls(
        canRecover = supportsArchive,
        canStartFresh = supportsArchive && optedIn && status == LowSpacePendingStatus.None,
        canResume = supportsArchive && matchingPending && selectedPathKnown && current.journalGeneration != null,
        canExtractNormally = !supportsArchive ||
            moltJournalAllowsOrdinaryExtract(conflictStatus, protectedByPending, selectedPathKnown),
        canDeleteOriginal = !supportsArchive ||
            moltJournalAllowsOriginalDeletion(status, protectedByPending, selectedPathKnown),
    )
}


/** Once the previous cut has committed, Resume is continuation, never undo. */
internal fun canRollbackMoltRecovery(status: LowSpacePendingStatus?, recordedActorAvailable: Boolean): Boolean =
    status is LowSpacePendingStatus.Pending &&
        status.job.recoveryStage == MoltRecoveryStage.CUT_INTENT &&
        status.job.journalGeneration != null &&
        (status.discardCandidate || recordedActorAvailable)


/**
 * This is only a UI-route candidate, not cleanup authorization. The engine
 * rechecks its authenticated v6 marker, output proofs, volume and generation.
 * Never reconstruct an archive or accept a symlink/replacement at this path.
 */
internal fun isMissingMoltFinalCleanup(job: PendingLowSpaceJob, selected: File): Boolean {
    val directIdentity = job.sourceIdentity?.split(':') ?: return false
    if (!job.finalCleanupAuthorized || job.recoveryStage != MoltRecoveryStage.COMMITTED_REMAINDER ||
        !job.deleteEmptyZip || job.remainingEntries != 0 || job.filesDone != job.filesTotal ||
        job.journalGeneration == null || directIdentity.size != 2 ||
        directIdentity.any { it.toLongOrNull() == null } ||
        !selected.isAbsolute || selected.absolutePath != job.archivePath
    ) return false
    return runCatching {
        selected.canonicalFile == selected && Files.notExists(selected.toPath(), LinkOption.NOFOLLOW_LINKS)
    }.getOrDefault(false)
}

/** The read-only route probe must belong to the current exact record and UI request. */
internal data class MoltResumeRouteProof(
    val request: Any,
    val job: PendingLowSpaceJob,
    val available: Boolean,
)

internal fun MoltResumeRouteProof.matches(request: Any, job: PendingLowSpaceJob?): Boolean =
    this.request === request && job != null && this.job == job && job.journalGeneration != null

/** Existing recovery outputs must be checked in their recorded canonical folder.
 * Parent write access alone is only sufficient when planning a fresh job. */
internal fun recordedMoltDestinationReady(job: PendingLowSpaceJob): Boolean = runCatching {
    val destination = File(job.destDir)
    destination.isAbsolute && destination.canonicalFile == destination &&
        Files.isDirectory(destination.toPath(), LinkOption.NOFOLLOW_LINKS) && destination.canWrite()
}.getOrDefault(false)
