package com.kerneldroid.karchiver.data.lowspace

import java.io.File

/** No ordinary write may supersede the selected archive's active recovery. */
internal fun moltJournalAllowsOrdinaryExtract(
    status: LowSpacePendingStatus?,
    pendingForThis: Boolean,
    selectedPathKnown: Boolean,
): Boolean = when (status) {
    null, LowSpacePendingStatus.Busy, is LowSpacePendingStatus.Unreadable -> false
    LowSpacePendingStatus.None -> true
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
 * The journal binds the complete ordered source vector, not only the first
 * dotted volume. Never depend on a new directory listing to identify the
 * old set: even a now-missing/replaced sibling must remain protected.
 */
internal fun moltJobContainsArchive(job: PendingLowSpaceJob, selectedCanonicalPath: String): Boolean {
    if (job.archivePath == selectedCanonicalPath ||
        job.partialOutputPath?.equals(selectedCanonicalPath,ignoreCase=true)==true ||
        job.partialTargetPath?.equals(selectedCanonicalPath,ignoreCase=true)==true) return true
    val anchor = File(job.archivePath)
    if (!anchor.isAbsolute) return false
    val identity = job.sourceIdentity?.let(::parseMoltVolumeIdentity)
    if (identity != null) {
        return identity.paths(anchor).any { it.path.equals(selectedCanonicalPath, ignoreCase = true) }
    }
    // A malformed vector must not authorize deletion of ambiguous sibling names.
    val selected = File(selectedCanonicalPath)
    if (selected.parentFile != anchor.parentFile) return false
    return when {
        MoltSplitArchiveAccess.isFirst(anchor.name) -> MoltSplitArchiveAccess.isDottedPart(selected.name) &&
            selected.name.startsWith(anchor.name.dropLast(3), ignoreCase = true)
        job.sourceIdentity?.let(MoltClassicZipAccess::isClassicIdentity) == true &&
            MoltClassicZipAccess.isFinal(anchor.name) -> MoltClassicZipAccess.isDataPart(selected.name) &&
            selected.name.startsWith(anchor.name.dropLast(3) + "z", ignoreCase = true)
        else -> false
    }
}

/**
 * Recheck immediately before ordinary extraction is submitted and again when a
 * queued worker is actually admitted, because Molt may have run in between.
 */
private fun moltReadCandidate(archive: File): Boolean =
    LowSpaceFormatDetector.supportsName(archive.name) || isMoltSfxName(archive.name) ||
        MoltSplitArchiveAccess.isDottedPart(archive.name) || MoltClassicZipAccess.isDataPart(archive.name)

internal fun ordinaryArchiveMayExtract(archive: File, journalDir: File): Boolean =
    ordinaryArchiveMayExtract(archive, LowSpaceZipEngine(journalDir).pendingConflictStatus())

internal fun ordinaryArchiveMayExtract(archive: File, status: LowSpacePendingStatus?): Boolean {
    if (!moltReadCandidate(archive) && (status as? LowSpacePendingStatus.Pending)?.job?.partialOutput != true) return true
    val selected = runCatching { archive.canonicalPath }.getOrNull()
    return moltJournalAllowsOrdinaryExtract(
        status,
        selected != null && (status as? LowSpacePendingStatus.Pending)?.job?.let {
            moltJobContainsArchive(it, selected)
        } == true,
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
        (status as? LowSpacePendingStatus.Pending)?.job?.let { job ->
            canonical.any { moltJobContainsArchive(job, it) }
        } == true,
        selectedPathKnown = true,
    )
}
