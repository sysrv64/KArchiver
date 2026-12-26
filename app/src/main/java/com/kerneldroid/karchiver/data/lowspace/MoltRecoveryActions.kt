package com.kerneldroid.karchiver.data.lowspace

import com.kerneldroid.karchiver.data.archive.CooperativeForeground
import java.io.File

/** Compare the actual private record the user confirmed, not just its selected file name. */
internal fun sameMoltQuarantineSnapshot(
    expected: LowSpacePendingStatus,
    current: LowSpacePendingStatus,
): Boolean = when (expected) {
    is LowSpacePendingStatus.Pending -> current is LowSpacePendingStatus.Pending &&
        expected.job.journalGeneration != null && current.job == expected.job
    // An unreadable record has no trusted generation. Quarantine still preserves
    // all its evidence, but must not touch one that has since become readable.
    is LowSpacePendingStatus.Unreadable -> current is LowSpacePendingStatus.Unreadable
    else -> false
}

/** Call on IO: admission prevents another operation from installing a new record mid-confirmation. */
internal suspend fun quarantineConfirmedMoltRecovery(
    engine: LowSpaceZipEngine,
    snapshot: LowSpacePendingStatus,
): LowSpaceDiscardResult = CooperativeForeground.withMaintenance {
    val current = engine.pendingJobStatus()
    when {
        current == LowSpacePendingStatus.Busy ->
            LowSpaceDiscardResult.Refused(LowSpaceFailure.ARCHIVE_SERVICE_BUSY, null)
        !sameMoltQuarantineSnapshot(snapshot, current) ->
            LowSpaceDiscardResult.Refused(LowSpaceFailure.SOURCE_CHANGED, "Recovery record changed after confirmation")
        else -> engine.quarantinePendingJob()
    }
} ?: LowSpaceDiscardResult.Refused(LowSpaceFailure.ARCHIVE_SERVICE_BUSY, null)


/** Read-only descriptor proof plus the OS write-capability check of every
 * recorded volume (including retired empty parts). Do not open for writing or
 * require an intact index before recovery; the worker repeats all proofs. */
internal fun recordedDirectSourceReadable(archive: File, expectedIdentity: String): Boolean =
    recordedDirectSourceReadable(archive, expectedIdentity, File::canWrite)

internal fun recordedDirectSourceReadable(
    archive: File, expectedIdentity: String, canWrite: (File) -> Boolean
): Boolean =
    try {
        val canonical = archive.canonicalFile
        val vector = parseMoltVolumeIdentity(expectedIdentity)
        if (vector != null) {
            val names = vector.discover(canonical)
            names == vector.paths(canonical) && directMoltNamedIdentity(canonical, expectedIdentity) == expectedIdentity &&
                names.indices.all { index ->
                    val expectedPart = "${vector.device}:${vector.inodes[index]}"
                    canWrite(names[index]) && openDirectLowSpaceArchive(names[index], writable = false, expectedIdentity = expectedPart).use {
                        it.identity == expectedPart && it.verifyNamedSource()
                    }
                } && directMoltNamedIdentity(canonical, expectedIdentity) == expectedIdentity
        } else if (MoltSplitArchiveAccess.isFirst(canonical.name) ||
            (MoltClassicZipAccess.isFinal(canonical.name) && MoltClassicZipAccess.candidate(canonical))
        ) false else {
            canWrite(canonical) && openDirectLowSpaceArchive(canonical, writable = false, expectedIdentity = expectedIdentity).use {
                it.identity == expectedIdentity && it.verifyNamedSource()
            }
        }
    } catch (_: Exception) {
        false
    } catch (_: LinkageError) {
        false
    }
