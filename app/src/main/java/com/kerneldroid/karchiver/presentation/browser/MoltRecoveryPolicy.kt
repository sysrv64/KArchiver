package com.kerneldroid.karchiver.presentation.browser

import com.kerneldroid.karchiver.data.lowspace.LowSpacePendingStatus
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
): MoltRecoveryControls {
    val current = (status as? LowSpacePendingStatus.Pending)?.job
    val matchingPending = pendingForThis && current != null
    return MoltRecoveryControls(
        canRecover = supportsArchive,
        canStartFresh = supportsArchive && optedIn && status == LowSpacePendingStatus.None,
        canResume = supportsArchive && matchingPending && selectedPathKnown && current.journalGeneration != null,
        canExtractNormally = !supportsArchive ||
            moltJournalAllowsOrdinaryExtract(status, matchingPending, selectedPathKnown),
        canDeleteOriginal = !supportsArchive ||
            moltJournalAllowsOriginalDeletion(status, matchingPending, selectedPathKnown),
    )
}
