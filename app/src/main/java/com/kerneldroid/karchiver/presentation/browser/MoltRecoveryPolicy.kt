package com.kerneldroid.karchiver.presentation.browser

import android.os.Build
import android.system.Os
import com.kerneldroid.karchiver.data.lowspace.LowSpaceFailure
import com.kerneldroid.karchiver.data.lowspace.LowSpacePendingStatus
import com.kerneldroid.karchiver.data.lowspace.LowSpacePhase
import com.kerneldroid.karchiver.data.lowspace.LowSpaceProgress
import com.kerneldroid.karchiver.data.lowspace.MoltRecoveryStage
import com.kerneldroid.karchiver.data.lowspace.PendingLowSpaceJob
import com.kerneldroid.karchiver.data.lowspace.MoltSplitArchiveAccess
import com.kerneldroid.karchiver.data.lowspace.mappedOutputRoot
import com.kerneldroid.karchiver.data.lowspace.parseMoltVolumeIdentity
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

/** This offers navigation, not permission to start Standard extraction. */
internal fun canReviewStandardAfterMoltFailure(
    failure: LowSpaceFailure,
    terminal: LowSpaceProgress?,
    status: LowSpacePendingStatus?
): Boolean {
    if (status != LowSpacePendingStatus.None || terminal?.phase != LowSpacePhase.FAILED ||
        terminal.filesDone != 0 || terminal.bytesDone != 0L || terminal.reclaimedBytes != 0L
    ) return false
    return when (failure) {
        LowSpaceFailure.UNSAFE_STAGING,
        LowSpaceFailure.UNSUPPORTED_METHOD,
        LowSpaceFailure.UNSUPPORTED_ENCRYPTION,
        LowSpaceFailure.NON_CONTIGUOUS,
        LowSpaceFailure.PUNCH_HOLE_UNSUPPORTED,
        LowSpaceFailure.SOLID_ARCHIVE_UNSUPPORTED -> true
        else -> false
    }
}


/** Once the previous cut has committed, Resume is continuation, never undo. */
internal fun canRollbackMoltRecovery(status: LowSpacePendingStatus?, recordedActorAvailable: Boolean): Boolean =
    status is LowSpacePendingStatus.Pending && !status.job.partialOutput &&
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
internal enum class MoltRecoveryIssue { SOURCE_UNAVAILABLE, DESTINATION_UNAVAILABLE, DIFFERENT_VOLUME }

internal data class MoltResumeRouteProof(
    val request: Any,
    val job: PendingLowSpaceJob,
    val issue: MoltRecoveryIssue?,
) {
    val available: Boolean get() = issue == null
}

internal fun MoltResumeRouteProof.matches(request: Any, job: PendingLowSpaceJob?): Boolean =
    this.request === request && job != null && this.job == job && job.journalGeneration != null

/** Existing recovery outputs must be checked in their recorded canonical folder.
 * Parent write access alone is only sufficient when planning a fresh job. */
internal fun recordedMoltDestinationReady(job: PendingLowSpaceJob): Boolean = runCatching {
    val destination = File(job.destDir)
    destination.isAbsolute && destination.canonicalFile == destination &&
        Files.isDirectory(destination.toPath(), LinkOption.NOFOLLOW_LINKS) && destination.canWrite()
}.getOrDefault(false)


/** Parse the recorded source device. Legacy records and all unmapped jobs
 * can recover only to this device; an explicit v7 mapping is checked separately. */
internal fun recordedMoltSourceDevice(identity: String?): Long? {
    if (identity == null) return null
    parseMoltVolumeIdentity(identity)?.let { return it.device }
    val fields = identity.split(':')
    if (fields.size < 2 || fields.takeLast(2).any { it.toLongOrNull()?.toString() != it }) return null
    val actor = fields.dropLast(2)
    if (actor.isNotEmpty() && actor !in setOf(
            listOf("saf", "com.android.externalstorage.documents"),
            listOf("shizuku", "0"), listOf("shizuku", "2000"),
            listOf("nightzuku", "0"), listOf("nightzuku", "2000")
        )) return null
    return fields[fields.size - 2].toLongOrNull()
}

/** Read-only destination admission: a path that has become a different
 * mounted volume is not a valid target for the already-committed recovery.
 * The worker repeats the volume, identity and output proofs before writing. */
internal fun recordedMoltDestinationIssue(job: PendingLowSpaceJob): MoltRecoveryIssue? {
    if (!recordedMoltDestinationReady(job)) return MoltRecoveryIssue.DESTINATION_UNAVAILABLE
    val destination = File(job.destDir)
    job.mappedOutputId?.let { id ->
        val binding = mappedOutputRoot(job.sourceIdentity, id) ?: return MoltRecoveryIssue.SOURCE_UNAVAILABLE
        return if (runCatching { MoltSplitArchiveAccess.directoryIdentity(destination) }.getOrNull() == binding) null
            else MoltRecoveryIssue.DIFFERENT_VOLUME
    }
    val expectedDevice = recordedMoltSourceDevice(job.sourceIdentity) ?: return MoltRecoveryIssue.SOURCE_UNAVAILABLE
    val actualDevice = runCatching {
        if (Build.VERSION.SDK_INT > 0) Os.lstat(destination.absolutePath).st_dev
        else (Files.getAttribute(destination.toPath(), "unix:dev", LinkOption.NOFOLLOW_LINKS) as Number).toLong()
    }.getOrNull() ?: return MoltRecoveryIssue.DESTINATION_UNAVAILABLE
    return if (actualDevice == expectedDevice) null else MoltRecoveryIssue.DIFFERENT_VOLUME
}
