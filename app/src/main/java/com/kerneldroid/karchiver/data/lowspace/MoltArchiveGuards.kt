package com.kerneldroid.karchiver.data.lowspace

import java.io.File

/** No ordinary write may supersede the selected archive's active recovery. */
internal fun moltJournalAllowsOrdinaryExtract(
    status: LowSpacePendingStatus?,
    pendingForThis: Boolean,
    selectedPathKnown: Boolean,
): Boolean = when (status) {
    null, LowSpacePendingStatus.Busy -> false
    LowSpacePendingStatus.None, is LowSpacePendingStatus.Unreadable -> true
    is LowSpacePendingStatus.Pending -> selectedPathKnown && !pendingForThis
}

/** An unreadable/unknown journal offers no proof that automatic deletion is safe. */
internal fun moltJournalAllowsOriginalDeletion(
    status: LowSpacePendingStatus?,
    pendingForThis: Boolean,
    selectedPathKnown: Boolean,
): Boolean = when (status) {
    LowSpacePendingStatus.None -> true
    is LowSpacePendingStatus.Pending -> selectedPathKnown && !pendingForThis
    else -> false
}

/**
 * Recheck immediately before ordinary extraction is submitted and again when a
 * queued worker is actually admitted, because Molt may have run in between.
 */
internal fun ordinaryArchiveMayExtract(archive: File, journalDir: File): Boolean {
    if (!LowSpaceFormatDetector.supportsName(archive.name)) return true
    val status = LowSpaceZipEngine(journalDir).pendingJobStatus()
    val selected = runCatching { archive.canonicalPath }.getOrNull()
    return moltJournalAllowsOrdinaryExtract(
        status,
        (status as? LowSpacePendingStatus.Pending)?.job?.archivePath == selected && selected != null,
        selected != null,
    )
}

/** Call while holding the exclusive maintenance lease, including through deletion. */
internal fun extractedOriginalsMayBeDeleted(files: List<File>, journalDir: File): Boolean {
    if (files.isEmpty()) return false
    val canonical = runCatching { files.map { it.canonicalPath }.toSet() }.getOrNull() ?: return false
    val status = LowSpaceZipEngine(journalDir).pendingJobStatus()
    return moltJournalAllowsOriginalDeletion(
        status,
        (status as? LowSpacePendingStatus.Pending)?.job?.archivePath?.let { it in canonical } == true,
        selectedPathKnown = true,
    )
}
