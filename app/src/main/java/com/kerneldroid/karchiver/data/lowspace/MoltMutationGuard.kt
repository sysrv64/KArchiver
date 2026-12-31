package com.kerneldroid.karchiver.data.lowspace

import android.os.Build
import android.system.Os
import android.system.OsConstants
import com.kerneldroid.karchiver.data.archive.CooperativeForeground
import java.io.File
import java.io.IOException
import java.nio.file.Path
import java.nio.file.Files
import java.nio.file.LinkOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class MoltMutationDenied(val recoveryPending: Boolean) : IOException(
    if (recoveryPending) "File operation overlaps saved Molt recovery"
    else "Molt cut or recovery is active"
)

private fun pathContains(ancestor: Path, target: Path): Boolean {
    if (target.startsWith(ancestor)) return true
    // Android storage can be case insensitive. Do not trust spelling alone
    // for the selected source, sibling or ancestor.
    if (ancestor.root != target.root || ancestor.nameCount > target.nameCount) return false
    return (0 until ancestor.nameCount).all {
        ancestor.getName(it).toString().equals(target.getName(it).toString(), ignoreCase = true)
    }
}

/** The marker is permanent infrastructure, including when no recovery is pending. */
internal fun moltLockNamespaceOverlaps(targets: List<File>, journalDir: File): Boolean =
    runCatching {
        val marker = File(journalDir.canonicalFile, MoltJournalLock.NAME).toPath()
        targets.any { target ->
            val aliases = listOf(target.absoluteFile.toPath().normalize(), target.canonicalFile.toPath())
            aliases.any { path -> pathContains(path, marker) || pathContains(marker, path) }
        }
    }.getOrDefault(true)

private fun protectedSourceNames(job: PendingLowSpaceJob): List<File> {
    val first = File(job.archivePath)
    return job.sourceIdentity?.let(::parseMoltVolumeIdentity)?.paths(first) ?: listOf(first)
}

/** A new numeric sibling can invalidate the authenticated volume census even
 * without overwriting any existing part. Reserve only the source set's exact
 * numbering namespace, not arbitrary neighboring files. */
private fun reservesRecordedVolumePath(job: PendingLowSpaceJob, target: File): Boolean =
    job.sourceIdentity?.let(::parseMoltVolumeIdentity)?.reservesPath(File(job.archivePath), target) ?: false

/**
 * For conflict detection we must recognize even a newly added hard-link alias.
 * This metadata-only read grants no source access and never relaxes the
 * engine's single-link admission requirement.
 */
private fun conflictIdentity(target: File): DirectSourceIdentity? = runCatching {
    if (Build.VERSION.SDK_INT > 0) {
        val stat = Os.lstat(target.absolutePath)
        if (OsConstants.S_ISREG(stat.st_mode)) DirectSourceIdentity(stat.st_dev, stat.st_ino) else null
    } else {
        val attrs = Files.readAttributes(
            target.toPath(), "unix:dev,ino,isRegularFile", LinkOption.NOFOLLOW_LINKS
        )
        if (attrs["isRegularFile"] == true) DirectSourceIdentity(
            (attrs["dev"] as Number).toLong(), (attrs["ino"] as Number).toLong()
        ) else null
    }
}.getOrNull()

/** Also catch a direct mount/name alias of the recorded single-link source. */
private fun matchesRecordedIdentity(job: PendingLowSpaceJob, target: File): Boolean {
    val actual = conflictIdentity(target) ?: return false
    if (job.partialOutputIdentity == actual.toString()) return true
    val saved = job.sourceIdentity ?: return false
    val vector = parseMoltVolumeIdentity(saved)
    if (vector != null) return vector.inodes.indices.any { vector.partIdentity(it) == actual.toString() }
    val pair = saved.substringAfterLast(':', "").toLongOrNull() ?: return false
    val device = saved.substringBeforeLast(':').substringAfterLast(':').toLongOrNull() ?: return false
    return device == actual.device && pair == actual.inode
}

/**
 * A rename, overwrite or recursive deletion of a source name/ancestor or the
 * recorded destination/ancestor invalidates recovery. Protect only those
 * paths, not arbitrary files elsewhere or inside the recorded output folder.
 * The original actor remains enforced by the engine on explicit Resume.
 */
internal fun moltMutationMayTouch(
    status: LowSpacePendingStatus?,
    targets: List<File>,
    journalDir: File,
): Boolean {
    if (targets.isEmpty()) return true
    if (moltLockNamespaceOverlaps(targets, journalDir)) return false
    if (status == LowSpacePendingStatus.None) return true
    val job = (status as? LowSpacePendingStatus.Pending)?.job ?: return false
    return runCatching {
        val recorded = protectedSourceNames(job) + File(job.destDir) +
            listOfNotNull(job.partialOutputPath?.let(::File),job.partialTargetPath?.let(::File))
        if (recorded.any { !it.isAbsolute }) return false
        val protected = recorded.map { it.toPath().normalize() }
        val privateRoot = journalDir.canonicalFile.toPath()
        val journal = LowSpaceZipJournal(journalDir)
        targets.none { selected ->
            val canonical = selected.canonicalFile
            val aliases = listOf(selected.absoluteFile.toPath().normalize(), canonical.toPath())
            val namespace = aliases.any { path ->
                // Keep the active WAL and its sidecars out of normal recursive operations.
                pathContains(path, privateRoot) ||
                    runCatching { journal.requirePayloadPath(path.toFile()) }.isFailure
            }
            namespace || aliases.any { path ->
                protected.any { pathContains(path, it) } || moltJobContainsArchive(job, path.toString())
            } || reservesRecordedVolumePath(job, canonical) || matchesRecordedIdentity(job, canonical)
        }
    }.getOrDefault(false)
}

/** Hold admission from the status check through the last file write/unlink.
 * A not-yet-initialized application context cannot prove there is no saved job. */
internal suspend fun <T> withMoltFileMutation(
    journalDir: File?,
    targets: List<File>,
    action: suspend () -> Result<T>,
): Result<T> = CooperativeForeground.withDirectMutation {
    val allowed = journalDir != null && withContext(Dispatchers.IO) {
        moltMutationMayTouch(LowSpaceZipEngine(journalDir).pendingConflictStatus(), targets, journalDir)
    }
    if (allowed) action() else Result.failure(MoltMutationDenied(recoveryPending = true))
} ?: Result.failure(MoltMutationDenied(recoveryPending = false))

/**
 * For a service worker already holding a regular-worker lease. A destination
 * below the selected source is impossible. A destination that contains the
 * source or the recorded output root could overwrite protected files via an
 * archive member; without a pinned output plan we cannot authorize that
 * operation. Unrelated destinations remain open.
 */
internal fun moltOrdinaryExtractionDestinationAllowed(
    status: LowSpacePendingStatus?,
    destination: File,
    journalDir: File? = null,
): Boolean {
    if (journalDir != null && moltLockNamespaceOverlaps(listOf(destination), journalDir)) return false
    return when (status) {
        LowSpacePendingStatus.None -> true
        is LowSpacePendingStatus.Pending -> runCatching {
            val target = destination.canonicalFile.toPath()
            !reservesRecordedVolumePath(status.job, target.toFile()) &&
                (protectedSourceNames(status.job) + File(status.job.destDir) +
                    listOfNotNull(status.job.partialOutputPath?.let(::File),status.job.partialTargetPath?.let(::File))).none { protected ->
                    pathContains(target, protected.toPath().normalize())
                }
        }.getOrDefault(false)
        else -> false
    }
}

/** Preview extraction is not a service worker but can still publish outputs. */
internal suspend fun <T> withMoltOrdinaryExtraction(
    journalDir: File?,
    archive: File,
    destination: File,
    action: suspend () -> Result<T>,
): Result<T> = CooperativeForeground.withDirectMutation {
    val allowed = journalDir != null && withContext(Dispatchers.IO) {
        val status = LowSpaceZipEngine(journalDir).pendingConflictStatus()
        ordinaryArchiveMayExtract(archive, status) && moltOrdinaryExtractionDestinationAllowed(status, destination, journalDir)
    }
    if (allowed) action() else Result.failure(MoltMutationDenied(recoveryPending = true))
} ?: Result.failure(MoltMutationDenied(recoveryPending = false))

/** A granted opaque URI may be writable but has no verified local target. */
internal suspend fun <T> withMoltOpaqueFileMutation(
    journalDir: File?,
    action: suspend () -> Result<T>,
): Result<T> = CooperativeForeground.withDirectMutation {
    val allowed = journalDir != null && withContext(Dispatchers.IO) {
        LowSpaceZipEngine(journalDir).pendingConflictStatus() == LowSpacePendingStatus.None
    }
    if (allowed) action() else Result.failure(MoltMutationDenied(recoveryPending = true))
} ?: Result.failure(MoltMutationDenied(recoveryPending = false))
