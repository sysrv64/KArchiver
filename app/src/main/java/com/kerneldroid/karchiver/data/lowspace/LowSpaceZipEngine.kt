package com.kerneldroid.karchiver.data.lowspace

import android.system.Os
import java.io.File
import java.io.FileInputStream
import java.io.OutputStream
import java.nio.CharBuffer
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.util.concurrent.locks.ReentrantLock
import java.util.zip.CRC32
import java.util.zip.DataFormatException
import java.util.zip.Inflater

data class LowSpacePlan(
    val archive: File,
    val destDir: File,
    val eligible: Boolean,
    val failure: LowSpaceFailure? = null,
    val failureDetail: String? = null,
    val entryCount: Int = 0,
    val fileCount: Int = 0,
    val dirCount: Int = 0,
    val archiveSizeBytes: Long = 0L,
    val totalUncompressedBytes: Long = 0L,
    val largestFileBytes: Long = 0L,
    val normalRequiredBytes: Long = 0L,
    val lowSpaceRequiredBytes: Long = 0L,
    val availableBytes: Long = 0L,
    val usesZip64: Boolean = false,
    val formatKind: LowSpaceFormatKind = LowSpaceFormatKind.ZIP,
    val strategy: LowSpaceStrategy = LowSpaceStrategy.TAIL_TRUNCATE,
    val requiresPassword: Boolean = false,
    /** Additional storage estimate when atomic publication is unavailable and a copy is needed. */
    val copyFallbackRequiredBytes: Long = lowSpaceRequiredBytes
) {
    val fitsNormally: Boolean get() = eligible && availableBytes >= normalRequiredBytes
    val fitsLowSpace: Boolean get() = eligible && availableBytes >= lowSpaceRequiredBytes
    val savedPeakBytes: Long get() = (normalRequiredBytes - lowSpaceRequiredBytes).coerceAtLeast(0L)
}

enum class LowSpacePhase {
    SCANNING,
    RECOVERING,
    EXTRACTING,
    SHRINKING,
    CLEANING,
    COMPLETED,
    PAUSED,
    FAILED
}

data class LowSpaceProgress(
    val phase: LowSpacePhase,
    val currentEntry: String = "",
    val filesDone: Int = 0,
    val filesTotal: Int = 0,
    val bytesDone: Long = 0L,
    val bytesTotal: Long = 0L,
    val currentArchiveSize: Long = 0L,
    val reclaimedBytes: Long = 0L,
    val availableBytes: Long = 0L
) {
    val fraction: Float
        get() = when {
            bytesTotal > 0L -> (bytesDone.toDouble() / bytesTotal.toDouble()).toFloat().coerceIn(0f, 1f)
            filesTotal > 0 -> (filesDone.toDouble() / filesTotal.toDouble()).toFloat().coerceIn(0f, 1f)
            else -> 0f
        }
}

data class PendingLowSpaceJob(
    val archivePath: String,
    val destDir: String,
    val filesDone: Int,
    val filesTotal: Int,
    val remainingEntries: Int,
    val reclaimedBytes: Long,
    val deleteEmptyZip: Boolean,
    val formatKind: LowSpaceFormatKind = LowSpaceFormatKind.ZIP,
    val sourceIdentity: String? = null,
    val journalGeneration: String? = null
)

sealed interface LowSpacePendingStatus {
    data object None : LowSpacePendingStatus
    data object Busy : LowSpacePendingStatus
    data class Unreadable(val detail: String?) : LowSpacePendingStatus
    /** The definitive discard check (including the recorded tail hash) is made on action. */
    data class Pending(val job: PendingLowSpaceJob, val discardCandidate: Boolean) : LowSpacePendingStatus
}

sealed interface LowSpaceDiscardResult {
    data object Discarded : LowSpaceDiscardResult
    data class Refused(val failure: LowSpaceFailure, val detail: String?) : LowSpaceDiscardResult
}

data class QuarantinedLowSpaceJob(val id: String, val job: PendingLowSpaceJob)

sealed interface LowSpaceRecoveryResult {
    data class Activated(val job: PendingLowSpaceJob) : LowSpaceRecoveryResult
    data object RolledBack : LowSpaceRecoveryResult
    data class Refused(val failure: LowSpaceFailure, val detail: String?) : LowSpaceRecoveryResult
}

sealed interface LowSpaceRunResult {
    data class Completed(
        val filesExtracted: Int,
        val bytesExtracted: Long,
        val bytesReclaimed: Long,
        val deletedEmptyZip: Boolean
    ) : LowSpaceRunResult

    data class Paused(
        val filesDone: Int,
        val filesTotal: Int,
        val bytesReclaimed: Long
    ) : LowSpaceRunResult

    data class Failed(
        val failure: LowSpaceFailure,
        val detail: String? = null
    ) : LowSpaceRunResult
}

/**
 * Clean-room, hardened, multi-format low-space extraction engine for KArchiver.
 *
 * Supported in-place tail-truncating formats:
 * - ZIP / ZIP64 (STORE, DEFLATE, Deflate64, BZIP2, LZMA1, XZ, PPMd and Zstandard, unencrypted, ZipCrypto, and WinZip AE-1/AE-2 AES-128/192/256)
 * - Single-volume RAR 4/5/7 with independent streams, bounded RAR5/7 solid replay, and 7z with bounded folders
 * - POSIX/GNU TAR and verified compressed TAR or standalone compressed streams
 */
class LowSpaceZipEngine(
    private val journalDir: File,
    private val limits: LowSpaceLimits = LowSpaceLimits(),
    private val renameNoReplace: ((File, File) -> Int)? = null,
    private val archiveAccess: LowSpaceArchiveAccess? = null,
    private val expectedDirectIdentity: String? = null
) {
    private val journal = LowSpaceZipJournal(journalDir)

    fun loadPendingJob(): PendingLowSpaceJob? =
        (pendingJobStatus() as? LowSpacePendingStatus.Pending)?.job

    fun pendingJobStatus(): LowSpacePendingStatus {
        if (operationLock.isHeldByCurrentThread || !operationLock.tryLock()) return LowSpacePendingStatus.Busy
        return try {
            val record = journal.pendingRecord() ?: return LowSpacePendingStatus.None
            val job = record.job
            val archive = File(job.archivePath)
            val discardCandidate = record.hasOutputProof && runCatching {
                recordedSourceMatches(archive, checkNotNull(job.sourceIdentity)) &&
                    archiveSizeForProgress(archive) == record.oldSize
            }.getOrDefault(false)
            LowSpacePendingStatus.Pending(job, discardCandidate)
        } catch (e: Exception) {
            LowSpacePendingStatus.Unreadable(e.message)
        } finally {
            operationLock.unlock()
        }
    }

    /** Removes only an untouched cut intent, never rolls back or truncates the archive. */
    fun discardPendingJob(expectedArchive: File): LowSpaceDiscardResult = editPendingJob {
        val record = journal.pendingRecord() ?: throw LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT, "No pending job")
        val job = record.job
        val archive = File(job.archivePath)
        if (selectedArchive(expectedArchive) != archive) {
            throw LowSpaceException(LowSpaceFailure.JOB_PENDING, "Pending job belongs to another archive")
        }
        val sourceId = checkNotNull(job.sourceIdentity)
        if (!record.hasOutputProof || !recordedSourceMatches(archive, sourceId)) {
            throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Cannot prove the archive is unchanged")
        }
        openArchive(archive, writable = false).use { src ->
            requireUnchangedFile(archive, sourceId, src, record.oldSize)
            // Both private blobs were verified by the read-only journal reader. Compare
            // the exact original interval by digest, without loading either blob into RAM.
            if (!prefixMatches(src, record.oldPrefix) ||
                hashSourceRange(src, record.boundary, record.newSize) != record.oldPatchSha ||
                hashSourceRange(src, record.newSize, record.oldSize) != record.suffixSha
            ) {
                throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Archive was changed; recovery evidence is still required")
            }
            verifyReplayHistory(src, record.historySha, record.historyStart, record.boundary,
                record.historyHeaderBytes, job.remainingEntries, record.prefix)
            requireUnchangedFile(archive, sourceId, src, record.oldSize)
        }
        journal.clear()
    }

    /** Explicit opt-out when recovery is blocked; raw recovery evidence remains app-private. */
    fun quarantinePendingJob(): LowSpaceDiscardResult = editPendingJob {
        journal.quarantine()
    }

    fun listQuarantinedJobs(expectedArchive: File): List<QuarantinedLowSpaceJob> {
        if (operationLock.isHeldByCurrentThread || !operationLock.tryLock()) return emptyList()
        return try {
            journal.listQuarantinedJobs(selectedArchive(expectedArchive).path)
        } catch (_: java.io.IOException) {
            emptyList()
        } finally {
            operationLock.unlock()
        }
    }

    /** Verify the original paths, remainder and outputs without opening the archive for writing. */
    fun activateQuarantinedJob(
        id: String,
        expectedArchive: File,
        expectedDestination: File,
        password: CharArray? = null
    ): LowSpaceRecoveryResult = recoverExclusive {
        if (journal.hasPending()) {
            throw LowSpaceException(LowSpaceFailure.JOB_PENDING, "Resolve the active job before restoring a backup")
        }
        journal.openQuarantinedIntent(id).use { intent ->
            val (archive, destDir) = exactRecoveryPaths(intent, expectedArchive, expectedDestination)
            requireReclaimVolume(archive, destDir)
            openArchive(archive, writable = false).use { src ->
                withRecoveryPassword(password) { pw -> verifyRecoveryCut(archive, destDir, src, intent, password = pw) }
            }
            // Create a fresh active state only. A separate, explicit Resume is required to shrink.
            val generation = journal.saveIntent(intent)
            LowSpaceRecoveryResult.Activated(intent.copy(journalGeneration = generation).toPendingJob())
        }
    }

    /**
     * Restores the original header and trailer windows, before any truncation. On interruption the
     * same active record remains available. Published output is retained, even if now missing
     * or edited, because restoring the complete source does not rely on it.
     * Callers confirming a snapshot in a UI must pass its journalGeneration; a
     * programmatic caller without a confirmation snapshot acts on the current record.
     */
    fun rollbackPendingCut(
        expectedArchive: File,
        expectedDestination: File,
        expectedGeneration: String? = null,
        password: CharArray? = null
    ): LowSpaceRecoveryResult = recoverExclusive {
        val opened = journal.openIntent()
            ?: throw LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT, "No pending job")
        opened.use { intent ->
            if (expectedGeneration != null && intent.journalGeneration != expectedGeneration) {
                throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Pending recovery changed after confirmation")
            }
            val (archive, _) = exactRecoveryPaths(intent, expectedArchive, expectedDestination)
            if (intent.outputs == null || intent.suffixSha.isEmpty() || intent.before.isEmpty()) {
                throw LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT, "No complete before-cut evidence")
            }
            openArchive(archive, writable = true).use { src ->
                requireUnchangedFile(archive, intent.sourceId, src, intent.oldSize)
                val firstUndo = verifyOldTrailerAndSuffix(src, intent, undo = true)
                val original = TrailerView(src, intent.boundary, intent.before, intent.oldSize, intent.oldPrefix)
                withRecoveryPassword(password) { pw ->
                    parseRecoveredArchive(original, intent.formatKind, archive.name, restoringOriginal = true, password = pw)
                }
                requireUnchangedFile(archive, intent.sourceId, src, intent.oldSize)
                if (firstUndo < intent.before.size) {
                    writeCutWindow(src, intent.boundary, intent.before, firstUndo)
                }
                if (intent.oldPrefix.isNotEmpty()) src.writeFully(0, intent.oldPrefix, 0, intent.oldPrefix.size)
                src.sync()
                // Undo can spend time writing/syncing a large trailer. Do not clear the
                // recovery evidence if the original suffix changed in that interval.
                verifyCutSuffix(src, intent)
                if (!matchesWindow(src, intent.boundary, intent.before) || !prefixMatches(src, intent.oldPrefix)) {
                    throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "Original trailer could not be verified")
                }
                requireUnchangedFile(archive, intent.sourceId, src, intent.oldSize)
            }
            journal.clear()
            LowSpaceRecoveryResult.RolledBack
        }
    }

    private inline fun recoverExclusive(action: () -> LowSpaceRecoveryResult): LowSpaceRecoveryResult {
        if (operationLock.isHeldByCurrentThread || !operationLock.tryLock()) {
            return LowSpaceRecoveryResult.Refused(LowSpaceFailure.JOB_PENDING, "An archive operation is active")
        }
        return try {
            action()
        } catch (e: LowSpaceException) {
            LowSpaceRecoveryResult.Refused(e.failure, e.message)
        } catch (e: Exception) {
            LowSpaceRecoveryResult.Refused(LowSpaceFailure.IO_ERROR, e.message)
        } finally {
            operationLock.unlock()
        }
    }

    private fun exactRecoveryPaths(intent: CutIntent, expectedArchive: File, expectedDest: File): Pair<File, File> {
        val archive = File(intent.archivePath)
        val dest = File(intent.destDir)
        if (!archive.isAbsolute || !dest.isAbsolute || selectedArchive(expectedArchive) != archive ||
            expectedDest.canonicalFile != dest
        ) {
            throw LowSpaceException(LowSpaceFailure.JOB_PENDING, "Recovery belongs to another archive or destination")
        }
        journal.requirePayloadPath(dest)
        if (!recordedSourceMatches(archive, intent.sourceId) || dest.canonicalFile != dest) {
            throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Recorded recovery paths, actor or archive identity changed")
        }
        return archive to dest
    }

    private fun CutIntent.toPendingJob() = PendingLowSpaceJob(
        archivePath, destDir, filesDone, filesTotal, remainingEntries, reclaimedBytes, deleteEmptyZip, formatKind, sourceId, journalGeneration
    )

    private inline fun editPendingJob(action: () -> Unit): LowSpaceDiscardResult {
        if (operationLock.isHeldByCurrentThread || !operationLock.tryLock()) {
            return LowSpaceDiscardResult.Refused(LowSpaceFailure.JOB_PENDING, "An archive operation is active")
        }
        return try {
            action()
            LowSpaceDiscardResult.Discarded
        } catch (e: LowSpaceException) {
            LowSpaceDiscardResult.Refused(e.failure, e.message)
        } catch (e: Exception) {
            LowSpaceDiscardResult.Refused(LowSpaceFailure.IO_ERROR, e.message)
        } finally {
            operationLock.unlock()
        }
    }

    fun inspect(
        archive: File,
        destDir: File,
        availableBytesOverride: Long? = null,
        isCancelled: () -> Boolean = { false }
    ): LowSpacePlan = inspect(archive, destDir, availableBytesOverride, isCancelled, password = null)

    fun inspect(
        archive: File,
        destDir: File,
        availableBytesOverride: Long? = null,
        isCancelled: () -> Boolean = { false },
        password: CharArray?
    ): LowSpacePlan {
        val freeBytes = (availableBytesOverride ?: queryFreeBytes(destDir)).coerceAtLeast(0L)
        if (archiveAccess == null && (!archive.isFile || !archive.canRead())) {
            return LowSpacePlan(
                archive = archive,
                destDir = destDir,
                eligible = false,
                failure = LowSpaceFailure.BAD_FORMAT,
                failureDetail = "Archive unreadable",
                availableBytes = freeBytes,
                formatKind = LowSpaceFormatKind.UNKNOWN,
                strategy = LowSpaceStrategy.UNSUPPORTED
            )
        }
        var kind = LowSpaceFormatKind.UNKNOWN
        return try {
            checkCancellation(isCancelled)
            requireReclaimVolume(archive, destDir)
            openArchive(selectedArchive(archive), writable = false).use { pinned ->
                val src = cancellableReads(pinned, isCancelled)
                kind = LowSpaceFormatDetector.detect(archive.name, src)
                checkCancellation(isCancelled)
                when (kind) {
                    LowSpaceFormatKind.ZIP -> inspectZip(archive, destDir, src, freeBytes)
                    LowSpaceFormatKind.TAR, LowSpaceFormatKind.RAR, LowSpaceFormatKind.SEVEN_Z -> withRecoveryPassword(password) { pw ->
                        inspectStored(archive, destDir, src, freeBytes, kind, password = pw)
                    }
                    LowSpaceFormatKind.TAR_GZ,
                    LowSpaceFormatKind.TAR_BZ2,
                    LowSpaceFormatKind.TAR_XZ,
                    LowSpaceFormatKind.TAR_ZST,
                    LowSpaceFormatKind.GZIP, LowSpaceFormatKind.BZIP2, LowSpaceFormatKind.XZ,
                    LowSpaceFormatKind.ZSTD, LowSpaceFormatKind.LZ4,
                    LowSpaceFormatKind.TAR_LZ4 -> MoltFrame.open(
                        kind, src, limits, isCancelled = isCancelled
                    ).use { frame ->
                        checkCancellation(isCancelled)
                        inspectStored(archive, destDir, src, freeBytes, kind, frame)
                    }
                    LowSpaceFormatKind.UNKNOWN -> LowSpacePlan(
                        archive = archive,
                        destDir = destDir,
                        eligible = false,
                        failure = LowSpaceFailure.NOT_ZIP,
                        failureDetail = "Unrecognized archive format",
                        archiveSizeBytes = src.length,
                        availableBytes = freeBytes,
                        formatKind = kind,
                        strategy = LowSpaceStrategy.UNSUPPORTED
                    )
                }
            }
        } catch (e: LowSpaceException) {
            LowSpacePlan(
                archive = archive,
                destDir = destDir,
                eligible = false,
                failure = e.failure,
                failureDetail = e.message,
                requiresPassword = kind == LowSpaceFormatKind.SEVEN_Z &&
                    e.failure in setOf(LowSpaceFailure.PASSWORD_REQUIRED, LowSpaceFailure.WRONG_PASSWORD),
                archiveSizeBytes = archiveSizeForProgress(archive),
                availableBytes = freeBytes,
                formatKind = kind,
                strategy = LowSpaceStrategy.UNSUPPORTED
            )
        } catch (e: Exception) {
            LowSpacePlan(
                archive = archive,
                destDir = destDir,
                eligible = false,
                failure = LowSpaceFailure.IO_ERROR,
                failureDetail = e.message,
                archiveSizeBytes = archiveSizeForProgress(archive),
                availableBytes = freeBytes,
                formatKind = kind,
                strategy = LowSpaceStrategy.UNSUPPORTED
            )
        }
    }

    private fun inspectZip(archive: File, destDir: File, src: RandomAccessSource, freeBytes: Long): LowSpacePlan {
        val parsed = LowSpaceZipFormat.parseForExtraction(src, limits)
        var files = 0
        var dirs = 0
        var totalOut = 0L
        var largest = 0L
        val journalScope = destDir.canonicalFile.takeIf(journal::mayContainJournal)
        for (entry in parsed.physicalEntries) {
            if (journalScope != null) journal.requirePayloadPath(File(journalScope, entry.relativePath))
            if (entry.isDirectory) {
                dirs++
            } else {
                files++
                totalOut += entry.uncompressedSize
                if (entry.uncompressedSize > largest) largest = entry.uncompressedSize
            }
        }
        val reserve = computeReserveBytes(parsed.cdSize, parsed.archiveSize)
        val peak = ReversePeak()
        for (entry in parsed.physicalEntries.asReversed()) {
            peak.append(
                output = if (entry.isDirectory) 0L else entry.uncompressedSize,
                reclaimed = entry.endOffset - entry.localOffset + entry.centralRecordLength
            )
        }
        val normalNeed = safeAdd(peak.outputBytes, reserve)
        val lowNeed = safeAdd(peak.peakBytes, reserve)
        return LowSpacePlan(
            archive = archive,
            destDir = destDir,
            eligible = true,
            entryCount = parsed.physicalEntries.size,
            fileCount = files,
            dirCount = dirs,
            archiveSizeBytes = parsed.archiveSize,
            totalUncompressedBytes = totalOut,
            largestFileBytes = largest,
            normalRequiredBytes = normalNeed,
            lowSpaceRequiredBytes = lowNeed,
            availableBytes = freeBytes,
            usesZip64 = parsed.usesZip64,
            formatKind = LowSpaceFormatKind.ZIP,
            strategy = LowSpaceStrategy.TAIL_TRUNCATE,
            requiresPassword = parsed.hasEncryptedEntries,
            copyFallbackRequiredBytes = safeAdd(peak.copyPeakBytes, reserve)
        )
    }

    private fun storedLayout(
        src: RandomAccessSource, kind: LowSpaceFormatKind, frame: MoltFrame? = null, archiveName: String = "",
        password: ByteArray? = null
    ): StoredArchive {
        if (frame != null) {
            if (kind.standaloneFrame) {
                val name = archiveName.substringBeforeLast('.', "")
                if (LowSpaceZipFormat.sanitizeRelativePath(name, false) != name) {
                    throw LowSpaceException(LowSpaceFailure.UNSAFE_PATH, "Invalid compressed stream output name")
                }
                if (limits.maxEntries < 1 || frame.length > minOf(limits.maxEntryBytes, limits.maxTotalBytes)) {
                    throw LowSpaceException(LowSpaceFailure.RATIO_LIMIT_EXCEEDED, "Compressed stream output exceeds limits")
                }
                val file = StoredMember(name, false, 0, 0, frame.length, frame.length)
                return StoredArchive(listOf(file), src.length)
            }
            return StoredArchive(checkNotNull(frame.tarLayout).entries, src.length)
        }
        return when (kind) {
            LowSpaceFormatKind.TAR -> LowSpaceTarFormat.parse(src, limits)
            LowSpaceFormatKind.RAR -> LowSpaceRarFormat.parse(src, limits)
            LowSpaceFormatKind.SEVEN_Z -> LowSpaceSevenZ.parse(src, limits, password)
            else -> throw LowSpaceException(LowSpaceFailure.BAD_FORMAT, "Unsupported stored archive")
        }
    }

    private fun inspectStored(
        archive: File, destDir: File, src: RandomAccessSource, freeBytes: Long, kind: LowSpaceFormatKind,
        frame: MoltFrame? = null,
        password: ByteArray? = null
    ): LowSpacePlan {
        val parsed = storedLayout(src, kind, frame, archive.name, password)
        var files = 0
        var dirs = 0
        var totalOut = 0L
        var largest = 0L
        val journalScope = destDir.canonicalFile.takeIf(journal::mayContainJournal)
        for (entry in parsed.entries) {
            if (journalScope != null) journal.requirePayloadPath(File(journalScope, entry.relativePath))
            if (entry.isDirectory) {
                dirs++
            } else {
                files++
                totalOut += entry.size
                if (entry.size > largest) largest = entry.size
            }
        }
        val reserve = computeReserveBytes(0L, parsed.archiveSize)
        val peak = ReversePeak()
        if (parsed.rarRecovery != null) {
            for (group in parsed.rarRecovery.groups.asReversed()) {
                val costs = parsed.entries.subList(group.start, group.end)
                    .map { if (it.isDirectory) 0L else blockBytes(it.size) }
                peak.append(costs.sum(), group.reclaimed, costs.max())
            }
        } else {
            for (entry in parsed.entries.asReversed()) {
                peak.append(
                    output = if (entry.isDirectory) 0L else entry.size,
                    reclaimed = if (frame == null && entry.substream == 0) entry.memberEndOffset - entry.memberStartOffset else 0L,
                    copyBytes = when {
                        frame != null -> largest
                        entry.substream == 0 -> entry.sevenZ?.sizes?.maxOrNull() ?: entry.size
                        else -> entry.size
                    }
                )
            }
        }
        val normalNeed = safeAdd(peak.outputBytes, reserve)
        val lowNeed = safeAdd(peak.peakBytes, reserve)
        return LowSpacePlan(
            archive = archive,
            destDir = destDir,
            eligible = true,
            entryCount = parsed.entries.size,
            fileCount = files,
            dirCount = dirs,
            archiveSizeBytes = parsed.archiveSize,
            totalUncompressedBytes = totalOut,
            largestFileBytes = largest,
            normalRequiredBytes = normalNeed,
            lowSpaceRequiredBytes = lowNeed,
            availableBytes = freeBytes,
            usesZip64 = false,
            formatKind = kind,
            strategy = LowSpaceStrategy.TAIL_TRUNCATE,
            requiresPassword = parsed.sevenZHeaderKdf != null || parsed.entries.any { it.encrypted },
            copyFallbackRequiredBytes = safeAdd(peak.copyPeakBytes, reserve)
        )
    }

    fun resumePendingJob(
        onProgress: (LowSpaceProgress) -> Unit = {},
        isCancelled: () -> Boolean = { false },
        password: CharArray? = null,
        expectedArchive: File? = null,
        expectedDestination: File? = null,
        expectedGeneration: String? = null
    ): LowSpaceRunResult = runExclusive {
        resumePendingJobInternal(onProgress, isCancelled, password, expectedArchive, expectedDestination, expectedGeneration)
    }

    private fun resumePendingJobInternal(
        onProgress: (LowSpaceProgress) -> Unit,
        isCancelled: () -> Boolean,
        password: CharArray?,
        expectedArchive: File?,
        expectedDestination: File?,
        expectedGeneration: String?
    ): LowSpaceRunResult {
        val opened = try {
            journal.openIntent()
                ?: return LowSpaceRunResult.Failed(LowSpaceFailure.JOURNAL_CORRUPT, "No pending job")
        } catch (e: LowSpaceException) {
            return LowSpaceRunResult.Failed(e.failure, e.message)
        } catch (e: Exception) {
            return LowSpaceRunResult.Failed(LowSpaceFailure.JOURNAL_CORRUPT, e.message)
        }
        return opened.use { intent ->
            if (expectedGeneration != null && intent.journalGeneration != expectedGeneration) {
                return@use LowSpaceRunResult.Failed(LowSpaceFailure.SOURCE_CHANGED, "Pending recovery changed after confirmation")
            }
            resumeOpenedIntent(intent, onProgress, isCancelled, password, expectedArchive, expectedDestination)
        }
    }

    private fun resumeOpenedIntent(
        intent: CutIntent,
        onProgress: (LowSpaceProgress) -> Unit,
        isCancelled: () -> Boolean,
        password: CharArray?,
        expectedArchive: File?,
        expectedDestination: File?
    ): LowSpaceRunResult {
        val archive = File(intent.archivePath)
        val destDir = File(intent.destDir)
        val exactArchive = expectedArchive == null ||
            runCatching { selectedArchive(expectedArchive) == archive }.getOrDefault(false)
        val exactDestination = expectedDestination == null ||
            runCatching { expectedDestination.canonicalFile == destDir }.getOrDefault(false)
        if (!exactArchive || !exactDestination) {
            return LowSpaceRunResult.Failed(LowSpaceFailure.JOB_PENDING, "Pending job belongs to another archive or destination")
        }
        if (!runCatching { recordedSourceMatches(archive, intent.sourceId) }.getOrDefault(false)) {
            return LowSpaceRunResult.Failed(LowSpaceFailure.SOURCE_CHANGED, "Reopen the archive using its recorded actor")
        }
        onProgress(
            LowSpaceProgress(
                phase = LowSpacePhase.RECOVERING,
                filesDone = intent.filesDone,
                filesTotal = intent.filesTotal,
                currentArchiveSize = archiveSizeForProgress(archive),
                reclaimedBytes = intent.reclaimedBytes,
                availableBytes = queryFreeBytes(destDir)
            )
        )
        return try {
            requireReclaimVolume(archive, destDir)
            val recovered = withRecoveryPassword(password) { pw ->
                recoverIntent(archive, destDir, intent, isCancelled, pw)
            }
            // Release active sidecars before returning or starting the next cut.
            intent.close()
            if (recovered.pausedAfterCommit) {
                onProgress(LowSpaceProgress(
                    phase = LowSpacePhase.PAUSED, filesDone = intent.filesDone, filesTotal = intent.filesTotal,
                    bytesDone = intent.knownOutputBytes, currentArchiveSize = archiveSizeForProgress(archive),
                    reclaimedBytes = intent.reclaimedBytes
                ))
                LowSpaceRunResult.Paused(intent.filesDone, intent.filesTotal, intent.reclaimedBytes)
            } else if (intent.remainingEntries == 0) {
                finishEmptyArchive(
                    archive = archive,
                    expectedEmpty = recovered.emptyRemainder,
                    deleteEmptyZip = intent.deleteEmptyZip,
                    filesDone = intent.filesDone,
                    sourceId = intent.sourceId,
                    bytesDone = intent.knownOutputBytes,
                    reclaimed = intent.reclaimedBytes,
                    onProgress = onProgress
                )
            } else {
                runInternal(
                    archive = archive,
                    destDir = destDir,
                    deleteEmptyZip = intent.deleteEmptyZip,
                    password = password,
                    initialReclaimed = intent.reclaimedBytes,
                    initialFilesDone = intent.filesDone,
                    initialBytesDone = intent.knownOutputBytes,
                    initialFilesTotal = intent.filesTotal,
                    onProgress = onProgress,
                    isCancelled = isCancelled
                )
            }
        } catch (e: LowSpaceException) {
            if (e.failure == LowSpaceFailure.CANCELLED) {
                // Intent counters include this not-yet-confirmed batch. Preserve the
                // journal and report only earlier committed work, never an estimated cut.
                val priorFiles = intent.outputs?.let {
                    (intent.filesDone - it.count { output -> !output.isDirectory }).coerceAtLeast(0)
                } ?: 0
                val priorBytes = intent.knownOutputBytes - intent.outputs.orEmpty().sumOf { it.length }
                val priorReclaimed = (intent.reclaimedBytes - (intent.oldSize - intent.newSize)).coerceAtLeast(0L)
                onProgress(LowSpaceProgress(
                    phase = LowSpacePhase.PAUSED, filesDone = priorFiles, filesTotal = intent.filesTotal,
                    bytesDone = priorBytes, currentArchiveSize = archiveSizeForProgress(archive), reclaimedBytes = priorReclaimed
                ))
                LowSpaceRunResult.Paused(priorFiles, intent.filesTotal, priorReclaimed)
            } else LowSpaceRunResult.Failed(e.failure, e.message)
        } catch (e: Exception) {
            LowSpaceRunResult.Failed(LowSpaceFailure.IO_ERROR, e.message)
        }
    }

    fun run(
        archive: File,
        destDir: File,
        deleteEmptyZip: Boolean = true,
        onProgress: (LowSpaceProgress) -> Unit = {},
        isCancelled: () -> Boolean = { false },
        password: CharArray? = null
    ): LowSpaceRunResult = runExclusive {
        if (journal.hasPending()) {
            LowSpaceRunResult.Failed(LowSpaceFailure.JOB_PENDING, "Resume the pending archive explicitly")
        } else {
            runInternal(
                archive = archive,
                destDir = destDir,
                deleteEmptyZip = deleteEmptyZip,
                password = password,
                initialReclaimed = 0L,
                initialFilesDone = 0,
                initialBytesDone = 0L,
                initialFilesTotal = -1,
                onProgress = onProgress,
                isCancelled = isCancelled
            )
        }
    }

    private inline fun runExclusive(block: () -> LowSpaceRunResult): LowSpaceRunResult {
        if (operationLock.isHeldByCurrentThread || !operationLock.tryLock()) {
            return LowSpaceRunResult.Failed(LowSpaceFailure.JOB_PENDING, "An archive operation is already active")
        }
        return try {
            block()
        } finally {
            operationLock.unlock()
        }
    }

    // Staging and SHRINKING notifications can get ahead of durable work. Terminal errors and
    // pauses report only cuts that completed, never counters from the current staging loop.
    private class CutProgress(var done: Int, var total: Int, var reclaimed: Long, var bytesDone: Long) {
        var bytesTotal = 0L

        fun commit(files: Int, bytes: Long, reclaimedBytes: Long) {
            done = files
            bytesDone = bytes
            reclaimed = reclaimedBytes
        }
    }

    private fun runInternal(
        archive: File,
        destDir: File,
        deleteEmptyZip: Boolean,
        password: CharArray?,
        initialReclaimed: Long,
        initialFilesDone: Int,
        initialBytesDone: Long,
        initialFilesTotal: Int,
        onProgress: (LowSpaceProgress) -> Unit,
        isCancelled: () -> Boolean
    ): LowSpaceRunResult {
        val checkpoint = CutProgress(initialFilesDone, initialFilesTotal, initialReclaimed, initialBytesDone)
        fun report(phase: LowSpacePhase) = onProgress(
            LowSpaceProgress(
                phase = phase, filesDone = checkpoint.done, filesTotal = checkpoint.total.coerceAtLeast(0),
                bytesDone = checkpoint.bytesDone, bytesTotal = checkpoint.bytesTotal,
                currentArchiveSize = archiveSizeForProgress(archive), reclaimedBytes = checkpoint.reclaimed,
                availableBytes = queryFreeBytes(destDir)
            )
        )
        report(LowSpacePhase.SCANNING)
        val pwChars = password?.copyOf()
        val pwBytes = pwChars?.let { encodeUtf8Wiped(it) }

        return try {
            requireReclaimVolume(archive, destDir)
            val archiveCanonical = selectedArchive(archive)
            // The selected source and destination have already passed the private
            // namespace guard. Recover abandoned, never-published temporary WAL
            // space under the same operation lock as all journal mutations.
            journal.clearUnusedTemporaryFiles()
            // Check the write capability before creating any output path.
            openArchive(archiveCanonical, writable = true).use { src ->
                val destCanonical = destDir.canonicalFile
                val createdDirs = generateSequence(destCanonical) { it.parentFile }
                    .takeWhile { !it.exists() }.toList()
                if (!destCanonical.exists() && !destCanonical.mkdirs() && !destCanonical.isDirectory) {
                    throw LowSpaceException(LowSpaceFailure.IO_ERROR, "Cannot create destination folder")
                }
                if (!destCanonical.isDirectory) {
                    throw LowSpaceException(LowSpaceFailure.OVERWRITE_CONFLICT, "Destination is not a directory")
                }
                requireDirectOutputVolume(destCanonical, src.device)
                createdDirs.forEach { it.parentFile?.let(::fsyncDir) }
                val kind = LowSpaceFormatDetector.detect(archiveCanonical.name, src)
                when (kind) {
                    LowSpaceFormatKind.ZIP -> runZip(
                        archiveCanonical, destCanonical, src, deleteEmptyZip,
                        pwChars, pwBytes, checkpoint,
                        onProgress, isCancelled
                    )
                    LowSpaceFormatKind.TAR, LowSpaceFormatKind.RAR, LowSpaceFormatKind.SEVEN_Z -> runStored(
                        kind, pwBytes,
                        archiveCanonical, destCanonical, src, deleteEmptyZip,
                        checkpoint,
                        onProgress, isCancelled
                    )
                    LowSpaceFormatKind.TAR_GZ,
                    LowSpaceFormatKind.TAR_BZ2,
                    LowSpaceFormatKind.TAR_XZ,
                    LowSpaceFormatKind.TAR_ZST,
                    LowSpaceFormatKind.GZIP, LowSpaceFormatKind.BZIP2, LowSpaceFormatKind.XZ,
                    LowSpaceFormatKind.ZSTD, LowSpaceFormatKind.LZ4,
                    LowSpaceFormatKind.TAR_LZ4 -> {
                        val name = archiveCanonical.name.substringBeforeLast('.', "")
                        val reuse = kind.standaloneFrame &&
                            LowSpaceZipFormat.sanitizeRelativePath(name, false) == name &&
                            Files.exists(File(destCanonical, name).toPath(), LinkOption.NOFOLLOW_LINKS)
                        MoltFrame.open(
                            kind, src, limits,
                            scratchDir = destCanonical,
                            reserveBytes = computeReserveBytes(0L, src.length),
                            stagePlain = kind.standaloneFrame && !reuse,
                            isCancelled = isCancelled
                        ).use { frame ->
                            runStored(
                                kind, null, archiveCanonical, destCanonical, src, deleteEmptyZip,
                                checkpoint, onProgress, isCancelled, frame
                            )
                        }
                    }
                    LowSpaceFormatKind.UNKNOWN -> throw LowSpaceException(
                        LowSpaceFailure.NOT_ZIP,
                        "Unrecognized archive format"
                    )
                }
            }
        } catch (e: LowSpaceException) {
            if (e.failure == LowSpaceFailure.CANCELLED) {
                report(LowSpacePhase.PAUSED)
                LowSpaceRunResult.Paused(checkpoint.done, checkpoint.total.coerceAtLeast(0), checkpoint.reclaimed)
            } else {
                report(LowSpacePhase.FAILED)
                LowSpaceRunResult.Failed(e.failure, e.message)
            }
        } catch (e: Exception) {
            report(LowSpacePhase.FAILED)
            LowSpaceRunResult.Failed(LowSpaceFailure.IO_ERROR, e.message)
        } finally {
            pwChars?.fill('\u0000')
            pwBytes?.fill(0)
        }
    }

    private fun runZip(
        archiveCanonical: File,
        destCanonical: File,
        src: MutableSource,
        deleteEmptyZip: Boolean,
        passwordChars: CharArray?,
        passwordBytes: ByteArray?,
        checkpoint: CutProgress,
        onProgress: (LowSpaceProgress) -> Unit,
        isCancelled: () -> Boolean
    ): LowSpaceRunResult {
        var filesDone = checkpoint.done
        var bytesExtractedTotal = checkpoint.bytesDone
        var reclaimed = checkpoint.reclaimed
        val sourceId = src.identity()
        var parsed = LowSpaceZipFormat.parseForExtraction(cancellableReads(src, isCancelled), limits)
        val mayDeleteEmpty = deleteEmptyZip && parsed.leadingBytes == 0L && parsed.archiveComment.isEmpty()
        if (parsed.hasEncryptedEntries && (passwordChars == null || passwordChars.isEmpty())) {
            throw LowSpaceException(LowSpaceFailure.PASSWORD_REQUIRED, "Password required for encrypted ZIP")
        }
        val preflight = OutputPreflight(destCanonical, archiveCanonical, src.device, isCancelled)
        for (entry in parsed.physicalEntries) {
            preflight.check(entry.relativePath, entry.isDirectory, entry.uncompressedSize) {
                decodeZipEntry(src, entry, passwordChars, passwordBytes, isCancelled, sink = null)
            }
        }
        // Keep seek + read atomic on the pinned descriptor. Workers decode and
        // sync their own temporary files outside this short critical section.
        val reader = object : RandomAccessSource by src {
            @Synchronized
            override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) =
                src.readFully(offset, buffer, dstOffset, count)
        }
        if (parsed.hasEncryptedEntries) {
            // A plaintext suffix must survive a bad password anywhere in the archive.
            val protected = parsed.physicalEntries.filter { it.isEncrypted }
            MoltWorkers.forEach(protected, zipWorkers(protected)) {
                checkCancellation(isCancelled)
                decodeZipEntry(reader, it, passwordChars, passwordBytes, isCancelled, sink = null)
            }
        }
        val initialCount = parsed.physicalEntries.size
        val totalFiles = if (checkpoint.total >= 0) checkpoint.total else parsed.physicalEntries.count { !it.isDirectory }
        val totalUncompressed = Math.addExact(checkpoint.bytesDone, parsed.physicalEntries.sumOf { if (it.isDirectory) 0L else it.uncompressedSize })
        checkpoint.total = totalFiles
        checkpoint.bytesTotal = totalUncompressed

        var retained = initialCount
        while (retained > 0) {
            checkCancellation(isCancelled)
            val freeNow = queryFreeBytes(destCanonical)
            val oldSize = parsed.archiveSize
            requireUnchangedFile(archiveCanonical, sourceId, src, oldSize)
            val reserve = computeReserveBytes(parsed.cdSize, oldSize)
            val window = MoltBatchWindow(freeNow, reserve)
            val batch = ArrayList<ZipEntryRecord>()
            for (index in retained - 1 downTo 0) {
                val entry = parsed.physicalEntries[index]
                if (!window.include(if (entry.isDirectory) 0L else blockBytes(entry.uncompressedSize))) break
                batch += entry
            }

            // Expand batch until residual size is strictly smaller than current archive size (or retained hits 0).
            var newRetained = retained - batch.size
            var trailer = parsed.buildTrailerWindow(newRetained, src)
            var boundary = if (newRetained == 0) parsed.leadingBytes else parsed.physicalEntries[newRetained].localOffset
            var newSize = boundary + trailer.size
            while (newSize >= oldSize && newRetained > 0) {
                if (batch.size >= MoltBatchWindow.MAX_FILES) {
                    throw LowSpaceException(LowSpaceFailure.INSUFFICIENT_SPACE, "No bounded batch can shrink the ZIP")
                }
                newRetained--
                val extra = parsed.physicalEntries[newRetained]
                batch += extra
                trailer.close()
                trailer = parsed.buildTrailerWindow(newRetained, src)
                boundary = if (newRetained == 0) parsed.leadingBytes else parsed.physicalEntries[newRetained].localOffset
                newSize = boundary + trailer.size
            }

            if (newSize >= oldSize) {
                throw LowSpaceException(LowSpaceFailure.INSUFFICIENT_SPACE, "No bounded batch can shrink the ZIP")
            }
            val streamed = parsed.streamedCentralRecords || trailer !is HeapCutWindow
            if (!streamed) LowSpaceZipJournal.requireTrailerMemory(trailer.size, fresh = true)
            val snapshot = captureCutSource(src, boundary, newSize, oldSize, isCancelled)
            val replacementSha = trailer.digestHex(isCancelled)

            // Compare against the decoded source, not just a CRC field. This also allows a
            // matching AE-2 output (which has no plaintext CRC) to be reused after interruption.
            val evidence = LinkedHashMap<String, CutOutput>()
            val preVerifiedFiles = HashSet<String>()
            for (entry in batch) {
                if (entry.isDirectory) continue
                val target = resolveSafeChild(destCanonical, entry.relativePath)
                if (!target.exists()) continue
                if (!target.isFile || outputAliasesArchive(target, archiveCanonical) ||
                    target.length() != entry.uncompressedSize
                ) {
                    throw LowSpaceException(LowSpaceFailure.OVERWRITE_CONFLICT, "File already exists: ${entry.relativePath}")
                }
                val digest = decodeZipEntry(src, entry, passwordChars, passwordBytes, isCancelled, sink = null)
                if (digest != hashFile(target, entry.uncompressedSize, isCancelled)) {
                    throw LowSpaceException(LowSpaceFailure.OVERWRITE_CONFLICT, "File already exists: ${entry.relativePath}")
                }
                FileInputStream(target).use { it.fd.sync() }
                evidence[entry.relativePath] = CutOutput(entry.relativePath, false, entry.uncompressedSize, digest)
                preVerifiedFiles += entry.relativePath
            }

            val bytesToStage = batch.sumOf {
                if (it.isDirectory || it.relativePath in preVerifiedFiles) 0L else blockBytes(it.uncompressedSize)
            }
            if (newSize >= oldSize || bytesToStage > window.available) {
                throw LowSpaceException(LowSpaceFailure.INSUFFICIENT_SPACE, "Not enough space for a shrinking ZIP batch")
            }

            // Track unique parent dirs for batched fsync before archive truncation.
            val dirtyDirs = LinkedHashSet<File>()
            for (relativePath in preVerifiedFiles) {
                dirtyDirs.add(checkNotNull(resolveSafeChild(destCanonical, relativePath).parentFile))
            }
            val pendingMoves = ArrayList<StagedOutput>(batch.size)
            val staging = ArrayList<ZipEntryRecord>(batch.size)
            try {
                for (entry in batch) {
                    checkCancellation(isCancelled)
                    if (entry.isDirectory) {
                        if (entry.relativePath.isNotEmpty()) {
                            val dir = resolveSafeChild(destCanonical, entry.relativePath)
                            if (dir.exists() && !dir.isDirectory) {
                                throw LowSpaceException(
                                    LowSpaceFailure.OVERWRITE_CONFLICT,
                                    "Path conflicts with existing file: ${entry.relativePath}"
                                )
                            }
                            if (!dir.exists() && !dir.mkdirs()) {
                                throw LowSpaceException(
                                    LowSpaceFailure.IO_ERROR,
                                    "Cannot create directory: ${entry.relativePath}"
                                )
                            }
                            requireDirectOutputVolume(dir, src.device)
                            dir.parentFile?.let { dirtyDirs.add(it) }
                            evidence[entry.relativePath] = CutOutput(entry.relativePath, true, 0, "")
                        }
                        continue
                    }
                    val target = resolveSafeChild(destCanonical, entry.relativePath)
                    if (entry.relativePath !in preVerifiedFiles) {
                        val parent = target.parentFile
                            ?: throw LowSpaceException(LowSpaceFailure.UNSAFE_PATH, "Missing parent dir")
                        if (!parent.exists() && !parent.mkdirs()) {
                            throw LowSpaceException(LowSpaceFailure.IO_ERROR, "Cannot create parent dir")
                        }
                        requireDirectOutputVolume(parent, src.device)
                        staging += entry
                        dirtyDirs.add(parent)
                    }
                }

                val staged = arrayOfNulls<StagedOutput>(staging.size)
                val workers = if (bytesToStage >= 256 * 1024) zipWorkers(staging) else 1
                try {
                    MoltWorkers.forEach(staging.indices.toList(), workers) { index ->
                        checkCancellation(isCancelled)
                        val entry = staging[index]
                        if (queryFreeBytes(destCanonical) < safeAdd(reserve, blockBytes(entry.uncompressedSize))) {
                            throw LowSpaceException(LowSpaceFailure.INSUFFICIENT_SPACE, "Not enough ZIP staging space")
                        }
                        staged[index] = extractSingleZipEntry(
                            src = reader,
                            entry = entry,
                            target = resolveSafeChild(destCanonical, entry.relativePath),
                            destRoot = destCanonical,
                            passwordChars = passwordChars,
                            passwordBytes = passwordBytes,
                            isCancelled = isCancelled
                        ) { deltaBytes ->
                            // Multi-file batches report in physical order on the caller thread below.
                            if (staging.size == 1) onProgress(
                                LowSpaceProgress(
                                    phase = LowSpacePhase.EXTRACTING,
                                    currentEntry = entry.relativePath,
                                    filesDone = filesDone,
                                    filesTotal = totalFiles,
                                    bytesDone = bytesExtractedTotal + deltaBytes,
                                    bytesTotal = totalUncompressed,
                                    currentArchiveSize = src.length,
                                    reclaimedBytes = reclaimed,
                                    availableBytes = freeNow
                                )
                            )
                        }
                    }
                } finally {
                    // All workers have stopped. Include every completed temp in failure cleanup.
                    staged.filterNotNullTo(pendingMoves)
                }
                for (output in pendingMoves) evidence[output.evidence.relativePath] = output.evidence
                for (entry in batch) {
                    if (entry.isDirectory) continue
                    checkCancellation(isCancelled)
                    filesDone++
                    bytesExtractedTotal += entry.uncompressedSize
                    onProgress(
                        LowSpaceProgress(
                            phase = LowSpacePhase.EXTRACTING,
                            currentEntry = entry.relativePath,
                            filesDone = filesDone,
                            filesTotal = totalFiles,
                            bytesDone = bytesExtractedTotal,
                            bytesTotal = totalUncompressed,
                            currentArchiveSize = src.length,
                            reclaimedBytes = reclaimed,
                            availableBytes = freeNow
                        )
                    )
                }

                // Pause at a safe batch boundary. Once publishing begins, complete the current
                // verified cut rather than leaving an unrecorded subset because of a Pause tap.
                checkCancellation(isCancelled)
                for (staged in pendingMoves) publishWithoutReplacing(staged, destCanonical, reserve, src.device)
                pendingMoves.clear()
                syncOutputDirectories(destCanonical, dirtyDirs)
            } catch (e: Throwable) {
                cleanupTempFiles(pendingMoves)
                throw e
            }

            // Commit crash-safe shrink step for the whole verified batch.
            // Never adopt an unparsed append as part of the suffix we are about to discard.
            requireUnchangedFile(archiveCanonical, sourceId, src, oldSize)
            if (newSize < oldSize) {
                val oldPatch = if (streamed) SourceCutWindow(src, boundary, trailer.size)
                    else HeapCutWindow(captureVerifiedOldPatch(src, boundary, trailer.size, snapshot))
                val reclaimedNow = reclaimed + (oldSize - newSize)
                val intent = CutIntent(
                    archivePath = archiveCanonical.absolutePath,
                    destDir = destCanonical.absolutePath,
                    sourceId = sourceId,
                    deleteEmptyZip = mayDeleteEmpty && archiveAccess == null,
                    boundary = boundary,
                    oldSize = oldSize,
                    newSize = newSize,
                    oldFileSha = snapshot.oldPatchSha,
                    newFileSha = replacementSha,
                    suffixSha = snapshot.suffixSha,
                    remainingEntries = newRetained,
                    filesDone = filesDone,
                    filesTotal = totalFiles,
                    reclaimedBytes = reclaimedNow,
                    cumulativeOutputBytes = bytesExtractedTotal,
                    patch = byteArrayOf(),
                    oldPatch = byteArrayOf(),
                    windows = MoltJournalWindows(trailer, oldPatch),
                    formatKind = LowSpaceFormatKind.ZIP,
                    outputs = evidence.values.toList()
                )
                onProgress(
                    LowSpaceProgress(
                        phase = LowSpacePhase.SHRINKING,
                        currentEntry = batch.lastOrNull()?.relativePath.orEmpty(),
                        filesDone = filesDone,
                        filesTotal = totalFiles,
                        bytesDone = bytesExtractedTotal,
                        bytesTotal = totalUncompressed,
                        currentArchiveSize = oldSize,
                        reclaimedBytes = reclaimed,
                        availableBytes = freeNow
                    )
                )
                intent.use {
                    requireUnchangedFile(archiveCanonical, sourceId, src, oldSize)
                    if (parsed.leadingBytes == 0L && !streamed) {
                        verifyCutOutputs(destCanonical, intent)
                        verifyOriginalCut(src, intent)
                        verifyZipMetadataTransition(src, intent)
                    } else {
                        // A projected streamed directory or preserved PE stub
                        // must still describe the live retained local records.
                        verifyRecoveryCut(archiveCanonical, destCanonical, src, intent, fresh = true)
                    }
                    val generation = journal.saveIntent(intent)
                    if (streamed) {
                        // Source-backed windows become invalid as soon as the first
                        // archive byte is written. Reopen authenticated *durable*
                        // sidecars and apply only from those immutable snapshots.
                        val durable = journal.openIntent()
                            ?: throw LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT, "Missing durable ZIP cut")
                        durable.use {
                            if (durable.journalGeneration != generation) {
                                throw LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT, "Durable cut changed")
                            }
                            applyCut(src, durable, fresh = true)
                        }
                    } else applyCut(src, intent, fresh = true)
                }
                checkpoint.commit(filesDone, bytesExtractedTotal, reclaimedNow)
                clearCommittedCutOrPause(intent, isCancelled)
                reclaimed = reclaimedNow
            }

            retained = newRetained
            if (retained > 0) {
                parsed = parsed.retain(retained, newSize)
            }
        }

        return finishEmptyArchive(
            archive = archiveCanonical,
            expectedEmpty = if (mayDeleteEmpty) parsed.buildTrailer(0) else null,
            deleteEmptyZip = mayDeleteEmpty,
            filesDone = filesDone,
            sourceId = sourceId,
            bytesDone = bytesExtractedTotal,
            reclaimed = reclaimed,
            onProgress = onProgress
        )
    }

    private fun runStored(
        kind: LowSpaceFormatKind,
        password: ByteArray?,
        archiveCanonical: File,
        destCanonical: File,
        src: MutableSource,
        deleteEmptyZip: Boolean,
        checkpoint: CutProgress,
        onProgress: (LowSpaceProgress) -> Unit,
        isCancelled: () -> Boolean,
        frame: MoltFrame? = null
    ): LowSpaceRunResult = SevenZDecoder(password).use { decoder ->
        var filesDone = checkpoint.done
        var bytesExtractedTotal = checkpoint.bytesDone
        var reclaimed = checkpoint.reclaimed
        val sourceId = src.identity()
        var parsedSize = src.length
        val parsed = storedLayout(cancellableReads(src, isCancelled), kind, frame, archiveCanonical.name, password)
        requireUnchangedFile(archiveCanonical, sourceId, src, parsedSize)
        var sevenZProof = parsed.sevenZIndexProof
        var retainedHeaderKdf = parsed.sevenZHeaderKdf
        sevenZProof?.let { verifySevenZIndex(src, it, isCancelled) }
        var emptyRemainder: ByteArray? = null
        val payload = src
        val preflight = OutputPreflight(destCanonical, archiveCanonical, src.device, isCancelled)
        val streamedGroups = java.util.IdentityHashMap<SevenZFolder, List<StoredMember>>()
        val checkCancelled = { checkCancellation(isCancelled) }
        if (kind == LowSpaceFormatKind.SEVEN_Z) LowSpaceSevenZ.verifyPackedCrcs(payload, parsed.entries, checkCancelled)
        var preflightAt = 0
        while (preflightAt < parsed.entries.size) {
            checkCancelled()
            val entry = parsed.entries[preflightAt]
            val folder = entry.sevenZ
            if (folder?.streamCodec != null && folder.sizes.isNotEmpty()) {
                val members = parsed.entries.subList(preflightAt, preflightAt + folder.sizes.size)
                streamedGroups[folder] = members
                val hashes by lazy {
                    val result = HashMap<String, String>()
                    var digest = sha256Digest()
                    LowSpaceSevenZ.streamMembers(payload, members, decoder.keys, checkCancelled,
                        begin = { digest = sha256Digest() },
                        write = { _, bytes, off, len -> digest.update(bytes, off, len) },
                        finish = { result[it.relativePath] = digest.digest().toHex() })
                    result
                }
                // All encrypted folders must be verified before any plaintext tail is cut.
                if (entry.encrypted) check(hashes.size == members.size)
                for (member in members) {
                    preflight.check(member.relativePath, false, member.size) {
                        hashes.getValue(member.relativePath)
                    }
                }
                preflightAt += members.size
            } else {
                if (entry.encrypted) {
                    if (LowSpaceRarFormat.needsSeekableStream(entry)) {
                        LowSpaceRarFormat.streamSeekable(src, entry, password, checkCancelled) { _, _, _ -> }
                    } else if (folder?.streamCodec != null) {
                        LowSpaceSevenZ.streamMembers(payload, listOf(entry), decoder.keys, checkCancelled, {}, { _, _, _, _ -> }, {})
                    } else {
                        checkNotNull(decodeMember(src, entry, password, decoder)).fill(0)
                    }
                }
                preflight.check(entry.relativePath, entry.isDirectory, entry.size) {
                    frame?.memberDigest(entry) ?: hashMember(payload, entry, password, decoder, isCancelled)
                }
                preflightAt++
            }
        }
        // A solid folder decoded during global preflight predates the batch's source
        // snapshot. Wipe it so staging cannot reuse plaintext from an earlier source.
        decoder.clearDecodedBlock()
        val totalFiles = if (checkpoint.total >= 0) checkpoint.total else parsed.entries.count { !it.isDirectory }
        val totalUncompressed = Math.addExact(checkpoint.bytesDone, parsed.entries.sumOf { if (it.isDirectory) 0L else it.size })
        checkpoint.total = totalFiles
        checkpoint.bytesTotal = totalUncompressed
        var retained = parsed.entries.size
        parsed.rarQuickOpen?.let { quick ->
            checkCancelled()
            // First remove only verified cache data. There are no user outputs
            // or sacrificed file members in this transaction. A resumed source
            // already has the same-width zero locator and enters normal batches.
            val reserve = computeReserveBytes(0L, parsedSize)
            if (queryFreeBytes(destCanonical) < reserve) {
                throw LowSpaceException(LowSpaceFailure.INSUFFICIENT_SPACE, "Not enough space for recovery metadata")
            }
            val boundary = quick.offset
            val trailer = LowSpaceRar5.endHeader
            LowSpaceZipJournal.requireTrailerMemory(trailer.size, fresh = true)
            val newSize = boundary + trailer.size
            val projection = TrailerView(src, 0, byteArrayOf(), src.length, quick.cleared)
            val snapshot = captureCutSource(src, boundary, newSize, parsedSize, isCancelled)
            val oldPatch = captureVerifiedOldPatch(src, boundary, trailer.size, snapshot)
            val nextReclaimed = reclaimed + (parsedSize - newSize)
            val intent = CutIntent(
                archivePath = archiveCanonical.absolutePath, destDir = destCanonical.absolutePath, sourceId = sourceId,
                deleteEmptyZip = deleteEmptyZip && archiveAccess == null && !parsed.rarUserMetadata,
                boundary = boundary, oldSize = parsedSize, newSize = newSize,
                oldFileSha = snapshot.oldPatchSha, newFileSha = sha256Hex(trailer), suffixSha = snapshot.suffixSha,
                remainingEntries = retained, filesDone = filesDone, filesTotal = totalFiles, reclaimedBytes = nextReclaimed,
                cumulativeOutputBytes = bytesExtractedTotal,
                patch = trailer, oldPatch = oldPatch, formatKind = kind, outputs = emptyList(),
                prefix = quick.cleared, oldPrefix = quick.original,
                historySha = hashRarHistory(projection, boundary, boundary, LowSpaceRar5.PREFIX_SIZE.toInt(), retained, isCancelled),
                historyStart = boundary, historyHeaderBytes = LowSpaceRar5.PREFIX_SIZE.toInt()
            )
            onProgress(LowSpaceProgress(phase = LowSpacePhase.SHRINKING, filesDone = filesDone, filesTotal = totalFiles,
                bytesDone = bytesExtractedTotal, bytesTotal = totalUncompressed, currentArchiveSize = parsedSize,
                reclaimedBytes = reclaimed, availableBytes = queryFreeBytes(destCanonical)))
            checkCancelled()
            verifyRecoveryCut(archiveCanonical, destCanonical, src, intent, fresh = true)
            journal.saveIntent(intent)
            applyCut(src, intent, fresh = true)
            checkpoint.commit(filesDone, bytesExtractedTotal, nextReclaimed)
            clearCommittedCutOrPause(intent, isCancelled)
            reclaimed = nextReclaimed
            parsedSize = newSize
        }
        val inBuf = ByteArray(IO_BUFFER_SIZE)

        while (retained > 0) {
            checkCancellation(isCancelled)
            val freeNow = queryFreeBytes(destCanonical)
            val oldSize = parsedSize
            requireUnchangedFile(archiveCanonical, sourceId, src, oldSize)
            val reserve = computeReserveBytes(0L, oldSize)
            val window = MoltBatchWindow(freeNow, reserve)
            val batch = ArrayList<StoredMember>()
            var end = retained
            if (frame != null) {
                // A sequential wrapper is one transaction.
                // The wrapped TAR replay must consume data in physical order.
                batch.addAll(parsed.entries)
                end = 0
            }
            while (end > 0) {
                // Never reclaim a fraction of a solid folder, even at the batch size limit.
                val recoveryGroup = parsed.rarRecovery?.groups?.firstOrNull { it.end == end }
                val count = if (parsed.rarRecovery != null) {
                    val group = recoveryGroup ?: throw LowSpaceException(LowSpaceFailure.BAD_FORMAT, "Missing RAR recovery cut boundary")
                    group.end - group.start
                } else parsed.entries[end - 1].substream + 1
                if (count == 1) {
                    val entry = parsed.entries[end - 1]
                    if (!window.include(if (entry.isDirectory) 0L else blockBytes(entry.size))) break
                    batch += entry
                } else {
                    val group = parsed.entries.subList(end - count, end)
                    if (count > MoltBatchWindow.MAX_FILES) {
                        // A large streaming 7z folder consumes its own atomic
                        // batch. The journal has a separate record/path limit.
                        if (batch.isNotEmpty()) break
                        if (streamedGroups[group.first().sevenZ] == null) {
                            throw LowSpaceException(LowSpaceFailure.SOLID_ARCHIVE_UNSUPPORTED, "Unsupported large atomic folder")
                        }
                        LowSpaceZipJournal.requireAtomicOutputBudget(group.asSequence().map { it.relativePath })
                        batch.addAll(group.asReversed())
                        end -= count
                        break
                    }
                    val costs = group.map { blockBytes(it.size) }
                    if (!window.include(costs.sum(), count, costs.max())) break
                    batch.addAll(group.asReversed())
                }
                end -= count
            }
            val newRetained = retained - batch.size
            val rar = kind == LowSpaceFormatKind.RAR
            val sevenZ = kind == LowSpaceFormatKind.SEVEN_Z
            val boundary = when {
                sevenZ -> batch.last().memberStartOffset
                newRetained > 0 -> batch.last().memberStartOffset
                rar -> parsed.rarEmptyBoundary
                else -> 0L
            }
            val sevenZTrailer = if (sevenZ) LowSpaceSevenZ.trailer(
                parsed.entries.subList(0, newRetained), boundary, retainedHeaderKdf, password, checkCancelled,
                maxPlainBytes = oldSize - boundary - 1L
            ) else null
            val recoveryCut = parsed.rarRecovery?.let { recovery ->
                LowSpaceRar5.recoveryCut(cancellableReads(src, isCancelled), boundary, recovery.percent, checkCancelled)
            }
            val trailer = when {
                recoveryCut != null -> recoveryCut.trailer
                frame != null -> checkNotNull(MoltFrame.trailer(kind))
                sevenZTrailer != null -> sevenZTrailer.bytes
                parsed.rar5 -> LowSpaceRar5.endHeader
                rar -> LowSpaceRarFormat.endHeader
                else -> ByteArray(TAR_TRAILER_BYTES)
            }
            val newSize = boundary + trailer.size
            if (newSize >= oldSize) {
                throw LowSpaceException(LowSpaceFailure.BAD_FORMAT, "$kind tail has no complete member to reclaim")
            }
            val oldPrefix = recoveryCut?.original ?:
                if (sevenZ) LowSpaceZipFormat.readBytes(src, 0, LowSpaceSevenZ.PREFIX_SIZE) else byteArrayOf()
            if (recoveryCut != null && queryFreeBytes(journalDir) < 2L * trailer.size + MIN_RESERVE_BYTES) {
                throw LowSpaceException(LowSpaceFailure.INSUFFICIENT_SPACE, "Not enough space to journal the replacement recovery record")
            }
            val replayStart = batch.asSequence().filter { it.rarReplayIndex >= 0 }
                .map { it.rarReplayStart }.minOrNull()
            // Even for an independent member, bind the optional prefix metadata
            // before a final cut that will leave a metadata-only archive.
            val minimalRarPrefix = if (parsed.rar5) LowSpaceRar5.PREFIX_SIZE else LowSpaceRarFormat.PREFIX_SIZE
            val bindMetadata = rar && parsed.rarEmptyBoundary > minimalRarPrefix && newRetained == 0
            val historyHeaderBytes = if (recoveryCut != null || replayStart != null || bindMetadata) {
                (if (parsed.rar5) LowSpaceRar5.PREFIX_SIZE else LowSpaceRarFormat.PREFIX_SIZE).toInt()
            } else 0
            val historyStart = when {
                recoveryCut != null -> LowSpaceRar5.PREFIX_SIZE
                replayStart != null -> minOf(replayStart, boundary)
                bindMetadata -> boundary
                else -> 0L
            }
            LowSpaceZipJournal.requireTrailerMemory(trailer.size, fresh = true)
            // Bind 7z metadata before the destructive-source snapshot.
            sevenZProof?.let { verifySevenZIndex(src, it, isCancelled) }
            val snapshot = if (recoveryCut != null) {
                // RR parity protects the entire remaining prefix, including all
                // packed data and the relocated locator, not only the headers.
                val projectedPrefix = TrailerView(src, 0, byteArrayOf(), oldSize, recoveryCut.replacement)
                captureCutSource(src, boundary, newSize, oldSize, isCancelled).copy(
                    historySha = hashRarRecoveryPrefix(projectedPrefix, boundary, newRetained, isCancelled)
                )
            } else captureCutSource(src, boundary, newSize, oldSize, isCancelled,
                historyStart = historyStart, historyHeaderBytes = historyHeaderBytes, historyCount = newRetained)
            val dirtyDirs = LinkedHashSet<File>()
            val pendingMoves = ArrayList<StagedOutput>(batch.size)
            val evidence = LinkedHashMap<String, CutOutput>()

            // A streaming solid folder is one cut, but its output need not be
            // held in RAM, spooled twice, or re-decoded once per member.
            fun stageSevenZMembers(members: List<StoredMember>) {
                val targets = members.associateWith { member ->
                    val target = resolveSafeChild(destCanonical, member.relativePath)
                    if (target.exists() && (!target.isFile || target.length() != member.size ||
                            outputAliasesArchive(target, archiveCanonical))) {
                        throw LowSpaceException(LowSpaceFailure.OVERWRITE_CONFLICT, "File already exists: ${member.relativePath}")
                    }
                    target
                }
                val needed = targets.entries.filter { !it.value.exists() }
                    .fold(reserve) { sum, (member, _) -> safeAdd(sum, blockBytes(member.size)) }
                if (queryFreeBytes(destCanonical) < needed) {
                    throw LowSpaceException(LowSpaceFailure.INSUFFICIENT_SPACE, "Not enough space for complete 7z folder")
                }

                var digest = sha256Digest()
                var temporary: Pair<File, FileChannel>? = null
                var output: OutputStream? = null
                var offset = 0L
                var lastReport = 0L
                try {
                    LowSpaceSevenZ.streamMembers(payload, members, decoder.keys, checkCancelled,
                        begin = { member ->
                            val target = resolveSafeChild(destCanonical, member.relativePath)
                            digest = sha256Digest()
                            offset = 0
                            lastReport = 0
                            if (!target.exists()) {
                                val parent = checkNotNull(target.parentFile)
                                if (!parent.exists() && !parent.mkdirs()) {
                                    throw LowSpaceException(LowSpaceFailure.IO_ERROR, "Cannot create parent dir")
                                }
                                requireDirectOutputVolume(parent, src.device)
                                if (queryFreeBytes(destCanonical) < safeAdd(reserve, blockBytes(member.size))) {
                                    throw LowSpaceException(LowSpaceFailure.INSUFFICIENT_SPACE, "Not enough space for ${member.relativePath}")
                                }
                                val staged = createMoltStagingFile(parent)
                                temporary = staged
                                output = Channels.newOutputStream(staged.second)
                            }
                        },
                        write = { member, bytes, start, count ->
                            digest.update(bytes, start, count)
                            output?.write(bytes, start, count)
                            offset += count
                            if (offset - lastReport >= PROGRESS_INTERVAL_BYTES) {
                                lastReport = offset
                                onProgress(LowSpaceProgress(
                                    phase = LowSpacePhase.EXTRACTING, currentEntry = member.relativePath,
                                    filesDone = filesDone, filesTotal = totalFiles, bytesDone = bytesExtractedTotal + offset,
                                    bytesTotal = totalUncompressed, currentArchiveSize = oldSize,
                                    reclaimedBytes = reclaimed, availableBytes = freeNow
                                ))
                            }
                        },
                        finish = { member ->
                            val target = resolveSafeChild(destCanonical, member.relativePath)
                            val proof = CutOutput(member.relativePath, false, member.size, digest.digest().toHex())
                            val staged = temporary
                            if (staged != null) {
                                staged.second.use { channel ->
                                    checkNotNull(output).flush()
                                    channel.force(true)
                                }
                                output = null
                                pendingMoves += StagedOutput(staged.first, target, proof)
                                temporary = null
                            } else {
                                if (!target.isFile || outputAliasesArchive(target, archiveCanonical) ||
                                    target.length() != member.size || hashFile(target, member.size, isCancelled) != proof.digest) {
                                    throw LowSpaceException(LowSpaceFailure.OVERWRITE_CONFLICT, "File already exists: ${member.relativePath}")
                                }
                                FileInputStream(target).use { it.fd.sync() }
                            }
                            evidence[member.relativePath] = proof
                            dirtyDirs.add(checkNotNull(target.parentFile))
                            filesDone++
                            bytesExtractedTotal += member.size
                        })
                } finally {
                    temporary?.let { (file, channel) ->
                        runCatching { channel.close() }
                        runCatching { file.delete() }
                    }
                }
            }
            val stagedFolders = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<SevenZFolder, Boolean>())
            var replay: MoltTarInput? = null
            try {
                if (frame?.tarLayout != null) {
                    // First pass proved the complete TAR layout and member hashes.
                    // Second pass writes only actual output payloads, never a TAR copy.
                    replay = MoltTarInput.open(kind, src, limits, frame.length, isCancelled)
                }
                for (entry in batch) {
                    checkCancellation(isCancelled)
                    val group = streamedGroups[entry.sevenZ]
                    if (group != null) {
                        if (stagedFolders.add(checkNotNull(entry.sevenZ))) stageSevenZMembers(group)
                        continue
                    }
                    if (entry.isDirectory) {
                        if (entry.relativePath.isNotEmpty()) {
                            val dir = resolveSafeChild(destCanonical, entry.relativePath)
                            if (dir.exists() && !dir.isDirectory) {
                                throw LowSpaceException(LowSpaceFailure.OVERWRITE_CONFLICT, "Path conflicts with file: ${entry.relativePath}")
                            }
                            if (!dir.exists() && !dir.mkdirs()) {
                                throw LowSpaceException(LowSpaceFailure.IO_ERROR, "Cannot create directory: ${entry.relativePath}")
                            }
                            requireDirectOutputVolume(dir, src.device)
                            dir.parentFile?.let { dirtyDirs.add(it) }
                            evidence[entry.relativePath] = CutOutput(entry.relativePath, true, 0, "")
                        }
                        continue
                    }
                    val target = resolveSafeChild(destCanonical, entry.relativePath)
                    if (target.exists()) {
                        if (!target.isFile || outputAliasesArchive(target, archiveCanonical) ||
                            target.length() != entry.size
                        ) {
                            throw LowSpaceException(LowSpaceFailure.OVERWRITE_CONFLICT, "File already exists: ${entry.relativePath}")
                        }
                        val digest = frame?.memberDigest(entry) ?: hashMember(payload, entry, password, decoder, isCancelled)
                        if (hashFile(target, entry.size, isCancelled) != digest) {
                            throw LowSpaceException(LowSpaceFailure.OVERWRITE_CONFLICT, "File already exists: ${entry.relativePath}")
                        }
                        FileInputStream(target).use { it.fd.sync() }
                        evidence[entry.relativePath] = CutOutput(entry.relativePath, false, entry.size, digest)
                        filesDone++
                        bytesExtractedTotal += entry.size
                        dirtyDirs.add(checkNotNull(target.parentFile))
                        continue
                    }
                    val parent = target.parentFile
                        ?: throw LowSpaceException(LowSpaceFailure.UNSAFE_PATH, "Missing parent dir")
                    if (!parent.exists() && !parent.mkdirs()) {
                        throw LowSpaceException(LowSpaceFailure.IO_ERROR, "Cannot create parent dir")
                    }
                    requireDirectOutputVolume(parent, src.device)
                    // Plain streams were decoded and checksummed directly to the final
                    // staging directory. Reuse that file instead of writing a second copy.
                    val frameStage = frame?.stagingFile
                    if (kind.standaloneFrame) {
                        if (frameStage == null) {
                            throw LowSpaceException(LowSpaceFailure.OVERWRITE_CONFLICT, "Previously verified output disappeared")
                        }
                        if (frameStage.parentFile != parent) {
                            throw LowSpaceException(LowSpaceFailure.UNSAFE_PATH, "Frame staging directory changed")
                        }
                        val output = CutOutput(entry.relativePath, false, entry.size, checkNotNull(frame).decodedDigest)
                        pendingMoves += StagedOutput(frameStage, target, output)
                        evidence[entry.relativePath] = output
                        dirtyDirs.add(parent)
                        filesDone++
                        bytesExtractedTotal += entry.size
                        continue
                    }
                    if (queryFreeBytes(destCanonical) < safeAdd(reserve, blockBytes(entry.size))) {
                        throw LowSpaceException(LowSpaceFailure.INSUFFICIENT_SPACE, "Not enough space for ${entry.relativePath}")
                    }
                    val (tmpFile, stagedChannel) = createMoltStagingFile(parent)
                    try {
                        val timestamp = MoltFileTimes.capture(tmpFile, entry.modifiedMillis)
                        var offset = 0L
                        var lastReport = 0L
                        val digest = sha256Digest()
                        stagedChannel.use { channel ->
                            val out = Channels.newOutputStream(channel)
                            fun record(count: Int) {
                                offset += count
                                if (offset - lastReport >= PROGRESS_INTERVAL_BYTES) {
                                    lastReport = offset
                                    onProgress(
                                        LowSpaceProgress(
                                            phase = LowSpacePhase.EXTRACTING,
                                            currentEntry = entry.relativePath,
                                            filesDone = filesDone,
                                            filesTotal = totalFiles,
                                            bytesDone = bytesExtractedTotal + offset,
                                            bytesTotal = totalUncompressed,
                                            currentArchiveSize = oldSize,
                                            reclaimedBytes = reclaimed,
                                            availableBytes = freeNow
                                        )
                                    )
                                }
                            }
                            val writePayload = { bytes: ByteArray, start: Int, count: Int ->
                                digest.update(bytes, start, count)
                                out.write(bytes, start, count)
                                record(count)
                            }
                            if (entry.tarSparse != null) {
                                LowSpaceTarFormat.streamSparse(
                                    replay ?: payload, entry, inBuf, { checkCancellation(isCancelled) },
                                    consume = writePayload,
                                    hole = { length ->
                                        // Preserve holes on a supporting filesystem, but charge
                                        // full logical bytes in planning and live free-space
                                        // checks (FAT/FUSE may allocate these zero ranges).
                                        inBuf.fill(0)
                                        var left = length
                                        while (left > 0L) {
                                            checkCancellation(isCancelled)
                                            val count = minOf(inBuf.size.toLong(), left).toInt()
                                            digest.update(inBuf, 0, count)
                                            record(count)
                                            left -= count
                                        }
                                        channel.position(offset)
                                    }
                                )
                                // A seek alone does not extend a trailing hole.
                                if (entry.size > 0L && channel.size() < entry.size) {
                                    channel.position(entry.size - 1L)
                                    out.write(0)
                                }
                                if (channel.size() != entry.size) {
                                    throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "Sparse TAR staged length mismatch")
                                }
                            } else {
                                readMember(replay ?: payload, entry, password, decoder, inBuf, isCancelled, writePayload)
                            }
                            out.flush()
                            timestamp?.restore(tmpFile, entry.size)
                            channel.force(true)
                        }
                        val output = CutOutput(entry.relativePath, false, entry.size, digest.digest().toHex())
                        if (frame?.tarLayout != null && output.digest != frame.memberDigest(entry)) {
                            throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Compressed TAR member changed: ${entry.relativePath}")
                        }
                        pendingMoves += StagedOutput(tmpFile, target, output, entry.modifiedMillis)
                        evidence[entry.relativePath] = output
                        dirtyDirs.add(parent)
                    } catch (e: Throwable) {
                        runCatching { stagedChannel.close() }
                        runCatching { tmpFile.delete() }
                        throw e
                    }
                    filesDone++
                    bytesExtractedTotal += entry.size
                }

                // Drain even skipped/already-present members, and verify all frame
                // checksums and the first pass's compressed/decoded byte identity.
                replay?.finish()?.use { checkNotNull(frame).verifyReplay(it) }
                checkCancellation(isCancelled)
                for (staged in pendingMoves) publishWithoutReplacing(staged, destCanonical, reserve, src.device)
                pendingMoves.clear()
                syncOutputDirectories(destCanonical, dirtyDirs)
            } catch (e: Throwable) {
                cleanupTempFiles(pendingMoves)
                throw e
            } finally {
                replay?.close()
            }

            // Never adopt an unparsed append as part of the suffix we are about to discard.
            requireUnchangedFile(archiveCanonical, sourceId, src, oldSize)
            if (newSize < oldSize) {
                val oldPatch = captureVerifiedOldPatch(src, boundary, trailer.size, snapshot)
                val reclaimedNow = reclaimed + (oldSize - newSize)
                val intent = CutIntent(
                    archivePath = archiveCanonical.absolutePath,
                    destDir = destCanonical.absolutePath,
                    sourceId = sourceId,
                    // The retained prefix is the user's only copy of an archive comment or metadata.
                    deleteEmptyZip = deleteEmptyZip && archiveAccess == null && !parsed.rarUserMetadata,
                    boundary = boundary,
                    oldSize = oldSize,
                    newSize = newSize,
                    oldFileSha = snapshot.oldPatchSha,
                    newFileSha = sha256Hex(trailer),
                    suffixSha = snapshot.suffixSha,
                    remainingEntries = newRetained,
                    filesDone = filesDone,
                    filesTotal = totalFiles,
                    reclaimedBytes = reclaimedNow,
                    cumulativeOutputBytes = bytesExtractedTotal,
                    patch = trailer,
                    oldPatch = oldPatch,
                    formatKind = kind,
                    outputs = evidence.values.toList(),
                    prefix = recoveryCut?.replacement ?: sevenZTrailer?.prefix ?: byteArrayOf(),
                    oldPrefix = oldPrefix,
                    historySha = snapshot.historySha,
                    historyStart = historyStart,
                    historyHeaderBytes = historyHeaderBytes
                )
                onProgress(
                    LowSpaceProgress(
                        phase = LowSpacePhase.SHRINKING,
                        currentEntry = batch.lastOrNull()?.relativePath.orEmpty(),
                        filesDone = filesDone,
                        filesTotal = totalFiles,
                        bytesDone = bytesExtractedTotal,
                        bytesTotal = totalUncompressed,
                        currentArchiveSize = oldSize,
                        reclaimedBytes = reclaimed,
                        availableBytes = freeNow
                    )
                )
                requireUnchangedFile(archiveCanonical, sourceId, src, oldSize)
                if (frame != null && hashSourceRange(src, 0, oldSize) != frame.packedDigest) {
                    throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Compressed stream changed during extraction")
                }
                if (recoveryCut != null || sevenZ || frame != null || (rar && newRetained == 0)) {
                    verifyRecoveryCut(
                        archiveCanonical, destCanonical, src, intent, fresh = true,
                        password = password, sourceHeaderKdf = retainedHeaderKdf
                    )
                } else {
                    verifyCutOutputs(destCanonical, intent)
                    verifyOriginalCut(src, intent)
                }
                // Finish the published batch atomically; a pause must not
                // interrupt this final check. The normal suffix/prefix
                // snapshot checks remain in force throughout the write.
                sevenZProof?.let { verifySevenZIndex(src, it, { false }) }
                emptyRemainder = plannedEmptyRemainder(src, intent)
                journal.saveIntent(intent)
                applyCut(src, intent, fresh = true)
                if (sevenZTrailer != null) {
                    sevenZProof = sevenZTrailer.proof(boundary)
                    if (newRetained > 0) retainedHeaderKdf = retainedHeaderKdf?.coerceAtLeast(19)
                }
                checkpoint.commit(filesDone, bytesExtractedTotal, reclaimedNow)
                clearCommittedCutOrPause(intent, isCancelled)
                reclaimed = reclaimedNow
                parsedSize = newSize
            }
            retained = newRetained
        }

        return finishEmptyArchive(
            archive = archiveCanonical,
            expectedEmpty = emptyRemainder,
            deleteEmptyZip = deleteEmptyZip,
            filesDone = filesDone,
            sourceId = sourceId,
            bytesDone = bytesExtractedTotal,
            reclaimed = reclaimed,
            onProgress = onProgress
        )
    }

    /** Snapshot only a final, bounded projected trailer, including RAR/7z start headers.
     * Never infer eligibility for deletion from the length of whatever now occupies the path. */
    private fun plannedEmptyRemainder(src: MutableSource, intent: CutIntent): ByteArray? {
        if (!intent.deleteEmptyZip || intent.remainingEntries != 0 || intent.outputs == null ||
            intent.suffixSha.isEmpty() || intent.newSize !in 1L..TAR_TRAILER_BYTES.toLong()
        ) return null
        val view = TrailerView(src, intent.boundary, intent.replacement, intent.newSize, intent.prefix)
        return LowSpaceZipFormat.readBytes(view, 0, intent.newSize.toInt())
    }

    private fun finishEmptyArchive(
        archive: File,
        expectedEmpty: ByteArray?,
        deleteEmptyZip: Boolean,
        filesDone: Int,
        sourceId: String,
        bytesDone: Long,
        reclaimed: Long,
        onProgress: (LowSpaceProgress) -> Unit
    ): LowSpaceRunResult.Completed {
        onProgress(
            LowSpaceProgress(
                phase = LowSpacePhase.CLEANING,
                filesDone = filesDone,
                filesTotal = filesDone,
                bytesDone = bytesDone,
                bytesTotal = bytesDone,
                currentArchiveSize = archiveSizeForProgress(archive),
                reclaimedBytes = reclaimed
            )
        )
        var deleted = false
        var finalReclaimed = reclaimed
        if (archiveAccess == null && deleteEmptyZip && expectedEmpty != null) {
            openArchive(archive, writable = false).use { src ->
                val size = expectedEmpty.size.toLong()
                requireUnchangedFile(archive, sourceId, src, size)
                val actual = LowSpaceZipFormat.readBytes(src, 0, expectedEmpty.size)
                if (!actual.contentEquals(expectedEmpty)) {
                    throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Empty archive changed before removal")
                }
                requireUnchangedFile(archive, sourceId, src, size)
                deleted = archive.delete()
                if (deleted) {
                    finalReclaimed += size
                    archive.parentFile?.let(::fsyncDir)
                }
            }
        }
        journal.clear()
        onProgress(
            LowSpaceProgress(
                phase = LowSpacePhase.COMPLETED,
                filesDone = filesDone,
                filesTotal = filesDone,
                bytesDone = bytesDone,
                bytesTotal = bytesDone,
                currentArchiveSize = if (deleted) 0L else archiveSizeForProgress(archive),
                reclaimedBytes = finalReclaimed
            )
        )
        return LowSpaceRunResult.Completed(filesDone, bytesDone, finalReclaimed, deleted)
    }

    /**
     * An explicit pause observed at the just-committed boundary can retain the
     * existing WAL. Its new-size state is already supported by exact recovery;
     * no new metadata format or second destructive transaction is necessary.
     * A pause after this clearance (during the next batch) still cannot retain
     * a committed record. Never pretend that window has a durable checkpoint.
     */
    private fun clearCommittedCutOrPause(intent: CutIntent, isCancelled: () -> Boolean) {
        if (intent.remainingEntries > 0) checkCancellation(isCancelled)
        journal.clear()
    }

    private data class RecoveredCut(val emptyRemainder: ByteArray?, val pausedAfterCommit: Boolean)

    private fun recoverIntent(
        archive: File, destDir: File, intent: CutIntent, isCancelled: () -> Boolean,
        password: ByteArray? = null
    ): RecoveredCut {
        checkCancellation(isCancelled)
        if (!recordedSourceMatches(archive, intent.sourceId) || destDir.canonicalFile != destDir) {
            throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Recorded recovery paths, actor or archive identity changed")
        }

        val empty = openArchive(archive, writable = true).use { src ->
            val reader = cancellableReads(src, isCancelled)
            val proofSource = object : MutableSource by src {
                override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) =
                    reader.readFully(offset, buffer, dstOffset, count)
            }
            verifyRecoveryCut(archive, destDir, proofSource, intent, isCancelled = isCancelled, password = password)
            plannedEmptyRemainder(proofSource, intent).also {
                // The proof is read-only. Once the first write is authorized, finish the
                // transaction (or leave its journal on failure), never interrupt between writes.
                checkCancellation(isCancelled)
                applyCut(src, intent)
            }
        }
        // The cut has now been fully verified and committed. If Pause arrived
        // during the atomic transaction, preserve the already-truncated WAL
        // and report its committed counts rather than the pre-cut counters.
        val pauseAtCommit = intent.remainingEntries > 0 && isCancelled()
        if (!pauseAtCommit) journal.clear()
        return RecoveredCut(empty, pauseAtCommit)
    }

    private fun verifyRecoveryCut(
        archive: File,
        destDir: File,
        src: MutableSource,
        intent: CutIntent,
        fresh: Boolean = false,
        isCancelled: () -> Boolean = { false },
        password: ByteArray? = null,
        sourceHeaderKdf: Int? = null
    ) {
        if (intent.outputs == null || intent.suffixSha.isEmpty() || intent.replacement.isEmpty()) {
            throw LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT, "Cut lacks complete recovery evidence")
        }
        // Report reserved-private-path violations before deriving archive
        // topology, including older records produced before the namespace guard.
        for (output in intent.outputs) journal.requirePayloadPath(File(destDir, output.relativePath))
        val size = src.length
        requireUnchangedFile(archive, intent.sourceId, src, size)
        if (fresh && size != intent.oldSize) {
            throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Archive size changed before the cut")
        }
        when (size) {
            intent.oldSize -> {
                // A fresh cut checks the pristine bytes after verifying its projected
                // layout and outputs; only an interrupted cut may contain patched bytes.
                if (!fresh) verifyOldTrailerAndSuffix(src, intent)
            }
            intent.newSize -> {
                if (!matchesWindow(src, intent.boundary, intent.replacement) || !prefixMatches(src, intent.prefix)) {
                    throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Truncated archive trailer mismatch")
                }
            }
            else -> throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Archive size no longer matches the recorded cut")
        }
        if (!fresh && size == intent.oldSize && intent.formatKind == LowSpaceFormatKind.ZIP) {
            val original = TrailerView(src, intent.boundary, intent.before, size, intent.oldPrefix)
            LowSpaceZipFormat.verifyCutTopology(original, intent.boundary, intent.remainingEntries, intent.outputs, limits)
        }
        if (size == intent.oldSize) verifyZipMetadataTransition(src, intent)
        if (size == intent.oldSize && intent.formatKind == LowSpaceFormatKind.RAR && intent.prefix.isNotEmpty()) {
            // A power loss can leave either header partially written. Reconstruct the
            // original framing from the durable old bytes and validate the cache again.
            val original = TrailerView(src, intent.boundary, intent.before, size, intent.oldPrefix)
            val layout = LowSpaceRar5.parse(original, limits, LowSpaceRarFormat.MAX_REPLAY_BYTES)
            val oldRecovery = layout.rarRecovery
            if (oldRecovery != null) {
                val projected = TrailerView(src, intent.boundary, intent.replacement, intent.newSize, intent.prefix)
                val remaining = LowSpaceRar5.parse(projected, limits, LowSpaceRarFormat.MAX_REPLAY_BYTES, allowEmpty = true)
                val newRecovery = remaining.rarRecovery
                if (newRecovery == null || newRecovery.offset != intent.boundary || newRecovery.percent != oldRecovery.percent ||
                    remaining.entries.size != intent.remainingEntries ||
                    !LowSpaceRar5.validRecoveryTransition(intent.oldPrefix, intent.prefix, intent.boundary, intent.oldSize)
                ) throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "RAR recovery record does not protect the expected remainder")
                val removed = layout.entries.drop(intent.remainingEntries).associateBy { it.relativePath }
                val published = checkNotNull(intent.outputs)
                if (removed.size != published.size || published.any { proof ->
                    val member = removed[proof.relativePath]
                    member == null || member.isDirectory != proof.isDirectory || member.size != proof.length
                }) throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "RAR recovery cut does not match the published members")
            } else {
                val quick = layout.rarQuickOpen
                if (quick == null || quick.offset != intent.boundary || layout.entries.size != intent.remainingEntries ||
                    !quick.original.contentEquals(intent.oldPrefix) || !quick.cleared.contentEquals(intent.prefix)
                ) throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "RAR quick-open cache no longer matches its source")
            }
        }
        val projected = TrailerView(src, intent.boundary, intent.replacement, intent.newSize, intent.prefix)
        val expectedCount = intent.remainingEntries
        // Keep only the authenticated protection level, not a second complete layout.
        val checkedOriginalSevenZ = !fresh && size == intent.oldSize &&
            intent.formatKind == LowSpaceFormatKind.SEVEN_Z
        val priorProtection = if (checkedOriginalSevenZ) {
            val original = TrailerView(src, intent.boundary, intent.before, size, intent.oldPrefix)
            storedLayout(original, intent.formatKind, password = password).sevenZHeaderKdf
        } else sourceHeaderKdf
        val actualCount = if (expectedCount == 0) {
            val marker = intent.replacement.smallBytes(22 + 65_535)
                ?: throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "Oversized empty archive trailer")
            val exactlyEmpty = when (intent.formatKind) {
                LowSpaceFormatKind.RAR -> LowSpaceRarFormat.isEmptyRemainder(projected, intent.boundary, marker)
                LowSpaceFormatKind.SEVEN_Z -> intent.boundary == LowSpaceSevenZ.PREFIX_SIZE.toLong() &&
                    marker.contentEquals(LowSpaceSevenZ.emptyIndex) &&
                    intent.prefix.contentEquals(LowSpaceSevenZ.prefix(intent.boundary, marker))
                LowSpaceFormatKind.ZIP -> LowSpaceZipFormat.isEmptyRemainder(
                    projected, intent.boundary, marker, intent.deleteEmptyZip
                )
                LowSpaceFormatKind.TAR -> intent.boundary == 0L && marker.size == TAR_TRAILER_BYTES && marker.all { it == 0.toByte() }
                else -> intent.boundary == 0L && marker.contentEquals(MoltFrame.trailer(intent.formatKind))
            }
            if (!exactlyEmpty) {
                throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "Recorded empty archive trailer is invalid")
            }
            0
        } else if (intent.formatKind == LowSpaceFormatKind.SEVEN_Z) {
            val remaining = storedLayout(projected, intent.formatKind, password = password)
            if ((fresh || checkedOriginalSevenZ) &&
                ((priorProtection != null && (remaining.sevenZHeaderKdf ?: -1) < priorProtection) ||
                    (priorProtection == null && remaining.sevenZHeaderKdf != null))
            ) throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "7z filename protection changed")
            remaining.entries.size
        } else {
            parseRecoveredArchive(projected, intent.formatKind, archive.name, password = password)
        }
        if (actualCount != expectedCount) {
            throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "Remaining archive entries do not match the record")
        }
        verifyReplayHistory(src, intent)
        verifyCutOutputs(destDir, intent, isCancelled)
        if (fresh) verifyOriginalCut(src, intent)
        requireUnchangedFile(archive, intent.sourceId, src, size)
    }

    // Capture bytes that will be overwritten or removed before decoding.
    // Solid RAR replay also depends on the main header and its retained chain,
    // so bind exactly those bytes when a batch uses replay. The journal stores the original
    // trailer, verified against these bounded-memory SHA-256 scans.
    private data class CutSourceSnapshot(val oldPatchSha: String, val suffixSha: String, val historySha: String)

    private fun captureCutSource(
        src: MutableSource,
        boundary: Long,
        newSize: Long,
        oldSize: Long,
        isCancelled: () -> Boolean,
        historyStart: Long = 0,
        historyHeaderBytes: Int = 0,
        historyCount: Int = 0
    ): CutSourceSnapshot = CutSourceSnapshot(
        hashSourceRange(src, boundary, newSize, isCancelled = isCancelled),
        hashSourceRange(src, newSize, oldSize, isCancelled = isCancelled),
        if (historyHeaderBytes > 0) hashRarHistory(src, historyStart, boundary, historyHeaderBytes, historyCount, isCancelled) else ""
    )

    private fun captureVerifiedOldPatch(
        src: MutableSource,
        boundary: Long,
        size: Int,
        snapshot: CutSourceSnapshot
    ): ByteArray = LowSpaceZipFormat.readBytes(src, boundary, size).also {
        if (sha256Hex(it) != snapshot.oldPatchSha) {
            throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Archive trailer changed during extraction")
        }
    }

    private fun verifyOriginalCut(src: MutableSource, intent: CutIntent) {
        val archive = File(intent.archivePath)
        requireUnchangedFile(archive, intent.sourceId, src, intent.oldSize)
        verifyCutSuffix(src, intent)
        if (!prefixMatches(src, intent.oldPrefix) ||
            hashSourceRange(src, intent.boundary, intent.newSize) != intent.oldFileSha
        ) {
            throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Archive header or trailer changed during extraction")
        }
        requireUnchangedFile(archive, intent.sourceId, src, intent.oldSize)
    }

    private fun hashRarRecoveryPrefix(src: RandomAccessSource, boundary: Long, count: Int,
                                      isCancelled: () -> Boolean = { false }): String {
        if (boundary !in LowSpaceRar5.PREFIX_SIZE..LowSpaceRar5.MAX_RR_PREFIX || boundary > src.length) {
            throw LowSpaceException(LowSpaceFailure.BAD_FORMAT, "Invalid RAR recovery prefix range")
        }
        val digest = hashSourceRange(src, 0, boundary, isCancelled = isCancelled)
        return sha256Hex("RAR-recovery-v5:$boundary:$count:$digest".toByteArray(Charsets.US_ASCII))
    }

    private fun hashRarHistory(src: RandomAccessSource, start: Long, end: Long, headerBytes: Int, count: Int,
                               isCancelled: () -> Boolean = { false }): String {
        if (headerBytes !in listOf(LowSpaceRarFormat.PREFIX_SIZE.toInt(), LowSpaceRar5.PREFIX_SIZE.toInt()) ||
            start !in headerBytes.toLong()..end || end > src.length || end - start > LowSpaceRarFormat.MAX_REPLAY_BYTES
        ) throw LowSpaceException(LowSpaceFailure.BAD_FORMAT, "Invalid retained RAR history range")
        val header = hashSourceRange(src, 0, headerBytes.toLong(), isCancelled = isCancelled)
        val history = hashSourceRange(src, start, end, isCancelled = isCancelled)
        val trailer = if (headerBytes == LowSpaceRar5.PREFIX_SIZE.toInt()) LowSpaceRar5.endHeader else LowSpaceRarFormat.endHeader
        checkCancellation(isCancelled)
        val layout = if (count == 0 && end == headerBytes.toLong()) {
            sha256Hex(trailer)
        } else {
            // Unrelated payloads need not be hashed, but no earlier header may
            // redefine the retained layout or extend a record across the cut.
            val projected = TrailerView(src, end, trailer, end + trailer.size)
            val parsed = try {
                if (count == 0) {
                    LowSpaceRarFormat.parse(projected, limits.copy(maxEntries = 0), LowSpaceRarFormat.MAX_REPLAY_BYTES, allowEmpty = true)
                        .also {
                            if (it.rarEmptyBoundary != end) {
                                throw LowSpaceException(LowSpaceFailure.BAD_FORMAT, "Invalid RAR metadata boundary")
                            }
                        }
                } else LowSpaceRarFormat.parse(projected, limits, LowSpaceRarFormat.MAX_REPLAY_BYTES)
            } catch (e: LowSpaceException) {
                if (e.failure == LowSpaceFailure.CANCELLED) throw e
                throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Retained RAR layout changed", e)
            }
            if (parsed.entries.size != count || parsed.rar5 != (headerBytes == LowSpaceRar5.PREFIX_SIZE.toInt())) {
                throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Retained RAR layout changed")
            }
            checkNotNull(parsed.rarStructureSha)
        }
        checkCancellation(isCancelled)
        // Commit exact header geometry as well as both replay-dependent ranges.
        return sha256Hex("RAR-history-v5:$headerBytes:$start:$end:$header:$history:$layout".toByteArray(Charsets.US_ASCII))
    }

    private fun verifyReplayHistory(src: MutableSource, intent: CutIntent) = verifyReplayHistory(
        src, intent.historySha, intent.historyStart, intent.boundary, intent.historyHeaderBytes, intent.remainingEntries, intent.prefix
    )

    private fun verifyReplayHistory(
        src: MutableSource, historySha: String, historyStart: Long, boundary: Long,
        historyHeaderBytes: Int, remainingEntries: Int, normalizedPrefix: ByteArray = byteArrayOf()
    ) {
        if (historySha.isEmpty()) return
        val actual = if (historyHeaderBytes > 0) {
            val actualHeaderBytes = (if (LowSpaceRar5.matches(src)) LowSpaceRar5.PREFIX_SIZE else LowSpaceRarFormat.PREFIX_SIZE).toInt()
            if (actualHeaderBytes != historyHeaderBytes) {
                throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "RAR history header framing changed")
            }
            // A QO-only cut binds retained layout under its final locator.
            val proofSource = if (normalizedPrefix.isEmpty()) src else TrailerView(src, 0, byteArrayOf(), src.length, normalizedPrefix)
            if (LowSpaceRar5.recoveryOffset(normalizedPrefix) != null) {
                if (historyStart != LowSpaceRar5.PREFIX_SIZE || boundary > LowSpaceRar5.MAX_RR_PREFIX) {
                    throw LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT, "Invalid RAR recovery prefix geometry")
                }
                hashRarRecoveryPrefix(proofSource, boundary, remainingEntries)
            } else hashRarHistory(proofSource, historyStart, boundary, historyHeaderBytes, remainingEntries)
        } else hashSourceRange(src, 0, boundary) // Existing v4 journals.
        if (actual != historySha) {
            throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Retained solid RAR history changed before cut")
        }
    }

    private fun verifyCutSuffix(src: MutableSource, intent: CutIntent) {
        verifyReplayHistory(src, intent)
        if (intent.suffixSha.isNotEmpty() && hashSourceRange(src, intent.newSize, intent.oldSize) != intent.suffixSha) {
            throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Archive tail changed before the cut")
        }
    }

    private fun prefixMatches(src: MutableSource, expected: ByteArray): Boolean = expected.isEmpty() ||
        LowSpaceZipFormat.readBytes(src, 0, expected.size).contentEquals(expected)

    private fun verifyPrefixTransition(src: MutableSource, intent: CutIntent) {
        if (intent.prefix.isEmpty()) return
        val actual = LowSpaceZipFormat.readBytes(src, 0, intent.prefix.size)
        if (actual.indices.any { actual[it] != intent.prefix[it] && actual[it] != intent.oldPrefix[it] }) {
            throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Unexpected start header bytes")
        }
    }

    private fun matchesWindow(src: RandomAccessSource, offset: Long, expected: MoltCutWindow): Boolean =
        firstWindowDifference(src, offset, expected) == expected.size

    /** Find the first changed byte without allocating either trailer or another
     * trailer-sized comparison buffer. A torn write must match one of the two
     * authenticated windows at EVERY byte, including after the first mismatch. */
    private fun firstWindowDifference(
        src: RandomAccessSource, offset: Long, expected: MoltCutWindow, alternate: MoltCutWindow? = null
    ): Int {
        require(alternate == null || alternate.size == expected.size)
        val buffer = ByteArray(minOf(IO_BUFFER_SIZE, expected.size))
        val reference = ByteArray(buffer.size)
        val other = if (alternate != null) ByteArray(buffer.size) else null
        var at = 0
        var first = expected.size
        while (at < expected.size) {
            val count = minOf(buffer.size, expected.size - at)
            src.readFully(offset + at, buffer, 0, count)
            expected.readFully(at, reference, 0, count)
            if (other != null) checkNotNull(alternate).readFully(at, other, 0, count)
            for (i in 0 until count) {
                if (buffer[i] != reference[i]) {
                    val index = at + i
                    if (other == null) return index
                    if (buffer[i] != other[i]) {
                        throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Unexpected bytes in recorded trailer window")
                    }
                    if (first == expected.size) first = index
                }
            }
            at += count
        }
        return first
    }

    private fun writeCutWindow(src: MutableSource, boundary: Long, window: MoltCutWindow, start: Int) {
        require(start in 0..window.size)
        val buffer = ByteArray(minOf(IO_BUFFER_SIZE, window.size - start))
        var at = start
        while (at < window.size) {
            val count = minOf(buffer.size, window.size - at)
            window.readFully(at, buffer, 0, count)
            src.writeFully(boundary + at, buffer, 0, count)
            at += count
        }
    }

    private fun verifyOldTrailerAndSuffix(src: MutableSource, intent: CutIntent, undo: Boolean = false): Int {
        verifyCutSuffix(src, intent)
        verifyPrefixTransition(src, intent)
        return if (undo) firstWindowDifference(src, intent.boundary, intent.before, intent.replacement)
        else firstWindowDifference(src, intent.boundary, intent.replacement, intent.before)
    }

    private fun parseRecoveredArchive(
        src: RandomAccessSource, kind: LowSpaceFormatKind, archiveName: String, restoringOriginal: Boolean = false, password: ByteArray? = null
    ): Int = when (kind) {
        LowSpaceFormatKind.ZIP -> LowSpaceZipFormat.verifyLayout(src, limits,
            allowOpaqueZip64EndForRollback = restoringOriginal)
        LowSpaceFormatKind.TAR, LowSpaceFormatKind.RAR, LowSpaceFormatKind.SEVEN_Z -> storedLayout(src, kind, password = password).entries.size
        else -> {
            if (MoltFrame.trailer(kind) == null) {
                throw LowSpaceException(LowSpaceFailure.BAD_FORMAT, "Recovery format does not support a backward cut")
            }
            MoltFrame.open(kind, src, limits).use { frame -> storedLayout(src, kind, frame, archiveName).entries.size }
        }
    }

    /** An older on-disk WAL may have been built by a version that silently
     * dropped EOCD comments or extensible ZIP64 metadata. Refuse to continue
     * that cut while the original can still be recovered byte-for-byte. */
    private fun verifyZipMetadataTransition(src: MutableSource, intent: CutIntent) {
        if (intent.formatKind != LowSpaceFormatKind.ZIP) return
        val original = TrailerView(src, intent.boundary, intent.before, intent.oldSize, intent.oldPrefix)
        val retained = TrailerView(src, intent.boundary, intent.replacement, intent.newSize, intent.prefix)
        val comment = LowSpaceZipFormat.archiveCommentForCut(original)
        if (!comment.contentEquals(LowSpaceZipFormat.archiveCommentForCut(retained)) ||
            (comment.isNotEmpty() && intent.deleteEmptyZip)
        ) {
            throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "ZIP archive comment would be lost; restore the original cut")
        }
    }

    /** Read-only projection of the recorded trailer over the source, used to validate format layout. */
    private class TrailerView(
        private val original: RandomAccessSource,
        private val boundary: Long,
        private val trailer: MoltCutWindow,
        override val length: Long,
        private val startHeader: ByteArray = byteArrayOf()
    ) : RandomAccessSource {
        constructor(original: RandomAccessSource, boundary: Long, trailer: ByteArray,
                    length: Long, startHeader: ByteArray = byteArrayOf()) :
            this(original, boundary, HeapCutWindow(trailer), length, startHeader)

        override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
            if (offset < 0 || count < 0 || offset > length - count) throw java.io.EOFException("Outside trailer view")
            var at = offset
            var out = dstOffset
            var left = count
            val start = minOf((startHeader.size - at).coerceAtLeast(0), left.toLong()).toInt()
            if (start != 0) {
                startHeader.copyInto(buffer, out, at.toInt(), at.toInt() + start)
                at += start
                out += start
                left -= start
            }
            val prefix = minOf((boundary - at).coerceAtLeast(0), left.toLong()).toInt()
            if (prefix != 0) {
                original.readFully(at, buffer, out, prefix)
                at += prefix
                out += prefix
                left -= prefix
            }
            val middle = minOf((boundary + trailer.size - at).coerceAtLeast(0), left.toLong()).toInt()
            if (middle != 0) {
                val start = (at - boundary).toInt()
                trailer.readFully(start, buffer, out, middle)
                at += middle
                out += middle
                left -= middle
            }
            if (left != 0) original.readFully(at, buffer, out, left)
        }

        override fun close() = Unit // Source ownership belongs to the recovery caller.
    }

    private fun applyCut(src: MutableSource, intent: CutIntent, fresh: Boolean = false) {
        val currentLen = src.length
        val archive = File(intent.archivePath)
        requireUnchangedFile(archive, intent.sourceId, src, currentLen)
        if (fresh && currentLen != intent.oldSize) {
            throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Archive size changed after journaling")
        }
        when (currentLen) {
            intent.oldSize -> {
                // Recheck after durable journal publication and before the first source write.
                val firstDiff = if (fresh) {
                    verifyOriginalCut(src, intent)
                    // verifyOriginalCut proved pristine bytes. Recheck the live
                    // window against known states while finding the first write.
                    firstWindowDifference(src, intent.boundary, intent.replacement, intent.before)
                } else verifyOldTrailerAndSuffix(src, intent)
                verifyZipMetadataTransition(src, intent)
                if (intent.replacement.isNotEmpty()) {
                    if (firstDiff < intent.replacement.size) {
                        requireUnchangedFile(archive, intent.sourceId, src, intent.oldSize)
                        writeCutWindow(src, intent.boundary, intent.replacement, firstDiff)
                    }
                    src.sync()
                    if (!matchesWindow(src, intent.boundary, intent.replacement)) {
                        throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "Residual trailer verification failed")
                    }
                }
                requireUnchangedFile(archive, intent.sourceId, src, intent.oldSize)
                if (fresh) {
                    if (!prefixMatches(src, intent.oldPrefix)) {
                        throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Archive start header changed after journaling")
                    }
                } else {
                    verifyPrefixTransition(src, intent)
                }
                if (!prefixMatches(src, intent.prefix)) {
                    src.writeFully(0, intent.prefix, 0, intent.prefix.size)
                    src.sync()
                    if (!prefixMatches(src, intent.prefix)) {
                        throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "Start header verification failed")
                    }
                }
                // Outputs live in shared storage. They may have been replaced, edited or
                // removed while the journal and trailer were synced. Until truncate the
                // original can still be reconstructed using the journal's old trailer.
                val destination = File(intent.destDir)
                val published = verifyCutOutputs(destination, intent, captureStamps = true)
                // Writes/syncs can take time (notably for a brokered file). Refuse a
                // changed suffix even now; retain the journal for explicit recovery.
                verifyCutSuffix(src, intent)
                if (!prefixMatches(src, intent.prefix) ||
                    !matchesWindow(src, intent.boundary, intent.replacement)
                ) {
                    throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Archive header or trailer changed before truncation")
                }
                // The suffix proof can itself read a large batch. Recheck verified file
                // identities/times at the boundary rather than trusting old path bindings.
                // Best effort against concurrent writers; this is not a multi-file lock.
                for ((index, output) in intent.outputs.orEmpty().withIndex()) {
                    val file = resolveSafeChild(destination, output.relativePath)
                    if (MoltPublishedOutput.read(file, output.isDirectory) != published[index]) {
                        throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "Published output changed before truncation: ${output.relativePath}")
                    }
                }
                requireUnchangedFile(archive, intent.sourceId, src, intent.oldSize)
                src.truncate(intent.newSize)
                src.sync()
            }
            intent.newSize -> {
                verifyReplayHistory(src, intent)
                src.sync()
            }
            else -> throw LowSpaceException(
                LowSpaceFailure.SOURCE_CHANGED,
                "Archive size ($currentLen) matches neither old (${intent.oldSize}) nor target (${intent.newSize})"
            )
        }
        // A successful provider call does not prove its postcondition. Keep the journal
        // on a no-op/short truncate, changed binding or damaged remainder, including
        // when recovery entered with an already-truncated descriptor.
        requireUnchangedFile(archive, intent.sourceId, src, intent.newSize)
        if (!prefixMatches(src, intent.prefix) ||
            !matchesWindow(src, intent.boundary, intent.replacement)
        ) throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Truncated archive header or trailer mismatch")
        requireUnchangedFile(archive, intent.sourceId, src, intent.newSize)
    }

    private fun zipWorkers(entries: List<ZipEntryRecord>): Int {
        // Avoid multiplying decoder windows on memory-constrained Android devices.
        if (entries.any { MoltStream.zipCodec(it.actualMethod) != null }) return 1
        return limits.workerThreads
    }

    private fun extractSingleZipEntry(
        src: RandomAccessSource,
        entry: ZipEntryRecord,
        target: File,
        destRoot: File,
        passwordChars: CharArray?,
        passwordBytes: ByteArray?,
        isCancelled: () -> Boolean,
        onBytes: (Long) -> Unit
    ): StagedOutput {
        val parent = target.parentFile
            ?: throw LowSpaceException(LowSpaceFailure.UNSAFE_PATH, "Invalid parent folder")
        val (tmpFile, stagedChannel) = createMoltStagingFile(parent)
        try {
            val timestamp = MoltFileTimes.capture(tmpFile, entry.modifiedMillis)
            val digest = stagedChannel.use { channel ->
                val out = Channels.newOutputStream(channel)
                decodeZipEntry(src, entry, passwordChars, passwordBytes, isCancelled, out, onBytes).also {
                    out.flush()
                    timestamp?.restore(tmpFile, entry.uncompressedSize)
                    channel.force(true)
                }
            }
            if (tmpFile.length() != entry.uncompressedSize ||
                !tmpFile.canonicalPath.startsWith(destRoot.canonicalPath + File.separator)
            ) {
                throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "ZIP staging failed: ${entry.relativePath}")
            }
            return StagedOutput(
                tmpFile, target, CutOutput(entry.relativePath, false, entry.uncompressedSize, digest), entry.modifiedMillis
            )
        } catch (e: Throwable) {
            runCatching { stagedChannel.close() }
            runCatching { tmpFile.delete() }
            throw e
        }
    }

    /** Decode a member either to a staged file or to a digest for exact existing-file reuse. */
    private fun decodeZipEntry(
        src: RandomAccessSource,
        entry: ZipEntryRecord,
        passwordChars: CharArray?,
        passwordBytes: ByteArray?,
        isCancelled: () -> Boolean,
        sink: OutputStream?,
        onBytes: (Long) -> Unit = {}
    ): String {
        val crc = CRC32()
        val writtenDigest = sha256Digest()
        val inBuf = ByteArray(IO_BUFFER_SIZE)
        val outBuf = ByteArray(IO_BUFFER_SIZE)
        var written = 0L
        var lastReport = 0L
        var zipCrypto: ZipCryptoCipher? = null
        var aesKeys: WinZipAesCrypto.DerivedKeys? = null
        var aesCtr: WinZipAesCrypto.CtrDecryptor? = null

        try {
            var payloadOffset = entry.dataOffset
            var payloadLen = entry.packedSize
            var verifyCrc = true

            when (entry.encryption) {
                ZipEncryptionKind.NONE -> Unit
                ZipEncryptionKind.ZIP_CRYPTO -> {
                    val pw = passwordBytes
                        ?: throw LowSpaceException(LowSpaceFailure.PASSWORD_REQUIRED, "Password required for ${entry.relativePath}")
                    val cipher = ZipCryptoCipher(pw)
                    zipCrypto = cipher
                    val encHeader = LowSpaceZipFormat.readBytes(src, payloadOffset, 12)
                    if (!cipher.verifyHeader(encHeader, entry)) {
                        throw LowSpaceException(LowSpaceFailure.WRONG_PASSWORD, "Wrong password for ${entry.relativePath}")
                    }
                    // verifyHeader has consumed the twelve header bytes exactly once.
                    payloadOffset += 12L
                    payloadLen -= 12L
                }
                ZipEncryptionKind.WINZIP_AE1, ZipEncryptionKind.WINZIP_AE2 -> {
                    val pw = passwordChars
                        ?: throw LowSpaceException(LowSpaceFailure.PASSWORD_REQUIRED, "Password required for ${entry.relativePath}")
                    val meta = entry.aesMeta
                        ?: throw LowSpaceException(LowSpaceFailure.UNSUPPORTED_ENCRYPTION, "Missing WinZip AES metadata")
                    val salt = LowSpaceZipFormat.readBytes(src, payloadOffset, meta.saltBytes)
                    val storedPwv = LowSpaceZipFormat.readBytes(src, payloadOffset + meta.saltBytes, WinZipAesCrypto.PW_VERIFIER_BYTES)
                    val derived = WinZipAesCrypto.deriveKeys(pw, salt, meta)
                    aesKeys = derived
                    if (!WinZipAesCrypto.constantTimeEquals(derived.pwVerifier, storedPwv)) {
                        throw LowSpaceException(LowSpaceFailure.WRONG_PASSWORD, "Wrong password for ${entry.relativePath}")
                    }
                    val cipherOffset = payloadOffset + meta.saltBytes + WinZipAesCrypto.PW_VERIFIER_BYTES
                    val cipherLen = payloadLen - meta.saltBytes - WinZipAesCrypto.PW_VERIFIER_BYTES - WinZipAesCrypto.AUTH_CODE_BYTES
                    if (cipherLen < 0L) {
                        throw LowSpaceException(LowSpaceFailure.BAD_FORMAT, "Truncated WinZip AES ciphertext")
                    }
                    // Encrypt-then-MAC: verify HMAC-SHA1-80 in constant time before decrypting output.
                    val mac = WinZipAesCrypto.createHmac(derived.macKey)
                    var macFed = 0L
                    while (macFed < cipherLen) {
                        checkCancellation(isCancelled)
                        val toRead = minOf(inBuf.size.toLong(), cipherLen - macFed).toInt()
                        src.readFully(cipherOffset + macFed, inBuf, 0, toRead)
                        mac.update(inBuf, 0, toRead)
                        macFed += toRead
                    }
                    val fullMac = mac.doFinal()
                    val computedTag = fullMac.copyOf(WinZipAesCrypto.AUTH_CODE_BYTES)
                    val storedTag = LowSpaceZipFormat.readBytes(src, cipherOffset + cipherLen, WinZipAesCrypto.AUTH_CODE_BYTES)
                    fullMac.fill(0)
                    if (!WinZipAesCrypto.constantTimeEquals(computedTag, storedTag)) {
                        throw LowSpaceException(LowSpaceFailure.WRONG_PASSWORD, "AES authentication failed for ${entry.relativePath}")
                    }
                    aesCtr = WinZipAesCrypto.CtrDecryptor(derived.encKey)
                    payloadOffset = cipherOffset
                    payloadLen = cipherLen
                    verifyCrc = entry.encryption == ZipEncryptionKind.WINZIP_AE1
                }
                ZipEncryptionKind.UNSUPPORTED -> {
                    throw LowSpaceException(LowSpaceFailure.UNSUPPORTED_ENCRYPTION, "Unsupported encryption for ${entry.relativePath}")
                }
            }

            val codec = MoltStream.zipCodec(entry.actualMethod, entry.flags)
            if (codec != null) {
                MoltStream.decode(
                    src, payloadOffset, payloadOffset + payloadLen, entry.uncompressedSize,
                    null, codec, { checkCancellation(isCancelled) },
                    decrypt = { bytes, off, count ->
                        zipCrypto?.decryptInPlace(bytes, off, count)
                        aesCtr?.decryptInPlace(bytes, off, count)
                    }
                ) { bytes, off, count ->
                    if (verifyCrc) crc.update(bytes, off, count)
                    writtenDigest.update(bytes, off, count)
                    sink?.write(bytes, off, count)
                    written += count
                    if (written - lastReport >= PROGRESS_INTERVAL_BYTES) {
                        lastReport = written
                        onBytes(written)
                    }
                }
            } else if (entry.actualMethod == 0) {
                var offset = 0L
                while (offset < payloadLen) {
                    checkCancellation(isCancelled)
                    val toRead = minOf(inBuf.size.toLong(), payloadLen - offset).toInt()
                    src.readFully(payloadOffset + offset, inBuf, 0, toRead)
                    zipCrypto?.decryptInPlace(inBuf, 0, toRead)
                    aesCtr?.decryptInPlace(inBuf, 0, toRead)
                    if (written + toRead > entry.uncompressedSize || written + toRead > limits.maxEntryBytes) {
                        throw LowSpaceException(
                            LowSpaceFailure.RATIO_LIMIT_EXCEEDED,
                            "Extracted size exceeds limit for ${entry.relativePath}"
                        )
                    }
                    if (verifyCrc) crc.update(inBuf, 0, toRead)
                    writtenDigest.update(inBuf, 0, toRead)
                    sink?.write(inBuf, 0, toRead)
                    offset += toRead
                    written += toRead
                    if (written - lastReport >= PROGRESS_INTERVAL_BYTES) {
                        lastReport = written
                        onBytes(written)
                    }
                }
            } else {
                val inflater = Inflater(true)
                var fed = 0L
                try {
                    while (!inflater.finished()) {
                        checkCancellation(isCancelled)
                        if (inflater.needsInput() && fed < payloadLen) {
                            val toRead = minOf(inBuf.size.toLong(), payloadLen - fed).toInt()
                            src.readFully(payloadOffset + fed, inBuf, 0, toRead)
                            zipCrypto?.decryptInPlace(inBuf, 0, toRead)
                            aesCtr?.decryptInPlace(inBuf, 0, toRead)
                            inflater.setInput(inBuf, 0, toRead)
                            fed += toRead
                        }
                        val before = inflater.bytesRead
                        val n = inflater.inflate(outBuf)
                        if (n == 0 && !inflater.finished() && inflater.bytesRead == before) {
                            val fail = if (entry.encryption == ZipEncryptionKind.ZIP_CRYPTO) {
                                LowSpaceFailure.WRONG_PASSWORD
                            } else {
                                LowSpaceFailure.VERIFY_FAILED
                            }
                            throw LowSpaceException(fail, "Corrupt or stalled DEFLATE stream for ${entry.relativePath}")
                        }
                        if (n > 0) {
                            if (written + n > entry.uncompressedSize || written + n > limits.maxEntryBytes) {
                                throw LowSpaceException(
                                    LowSpaceFailure.RATIO_LIMIT_EXCEEDED,
                                    "Decompressed size exceeds declared/safe limit for ${entry.relativePath}"
                                )
                            }
                            if (verifyCrc) crc.update(outBuf, 0, n)
                            writtenDigest.update(outBuf, 0, n)
                            sink?.write(outBuf, 0, n)
                            written += n
                            if (written - lastReport >= PROGRESS_INTERVAL_BYTES) {
                                lastReport = written
                                onBytes(written)
                            }
                        }
                    }
                    // CRC and output length alone cannot detect an unconsumed packed suffix.
                    if (inflater.bytesRead != payloadLen) {
                        throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "Unexpected data after DEFLATE stream")
                    }
                } catch (e: DataFormatException) {
                    val fail = if (entry.encryption == ZipEncryptionKind.ZIP_CRYPTO) {
                        LowSpaceFailure.WRONG_PASSWORD
                    } else {
                        LowSpaceFailure.VERIFY_FAILED
                    }
                    throw LowSpaceException(fail, "Invalid DEFLATE data for ${entry.relativePath}", e)
                } finally {
                    inflater.end()
                }
            }
            sink?.flush()

            if (written != entry.uncompressedSize || (verifyCrc && crc.value != entry.crc32)) {
                val fail = if (entry.encryption == ZipEncryptionKind.ZIP_CRYPTO) {
                    LowSpaceFailure.WRONG_PASSWORD
                } else {
                    LowSpaceFailure.VERIFY_FAILED
                }
                throw LowSpaceException(fail, "CRC or size verification failed for ${entry.relativePath}")
            }
            return writtenDigest.digest().toHex()
        } finally {
            inBuf.fill(0)
            outBuf.fill(0)
            zipCrypto?.wipe()
            aesKeys?.close()
            aesCtr?.close()
        }
    }

    private data class StagedOutput(
        val file: File, val target: File, val evidence: CutOutput, val modifiedMillis: Long? = null
    )

    /**
     * Native no-replace rename first, then an exclusive hard link, then CREATE_NEW copy.
     * Runtime errors other than a positive unsupported result must not route to another write.
     */
    private fun publishWithoutReplacing(staged: StagedOutput, root: File, reserve: Long, sourceDevice: Long) {
        val (src, dst, evidence) = staged
        val relative = evidence.relativePath
        if (src.parentFile != dst.parentFile || resolveSafeChild(root, relative) != dst ||
            Files.isSymbolicLink(src.toPath()) || src.length() != evidence.length
        ) {
            throw LowSpaceException(LowSpaceFailure.UNSAFE_PATH, "Destination changed while extracting")
        }
        requireDirectOutputVolume(checkNotNull(dst.parentFile), sourceDevice)
        val path = dst.toPath()
        when (renameNoReplace?.invoke(src, dst) ?: RENAME_UNAVAILABLE) {
            RENAME_OK -> return
            RENAME_EXISTS -> throw LowSpaceException(LowSpaceFailure.OVERWRITE_CONFLICT, "File already exists: $relative")
            RENAME_UNAVAILABLE -> Unit
            else -> throw LowSpaceException(LowSpaceFailure.IO_ERROR, "Atomic publication was not confirmed: $relative")
        }
        try {
            Files.createLink(path, src.toPath())
            // Publication succeeded. A temp unlink error must not trigger another write.
            Files.delete(src.toPath())
            return
        } catch (e: FileAlreadyExistsException) {
            throw LowSpaceException(LowSpaceFailure.OVERWRITE_CONFLICT, "File already exists: $relative", e)
        } catch (_: UnsupportedOperationException) {
            // Some Android-backed shared volumes do not implement hard links.
        } catch (e: java.io.IOException) {
            if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                throw LowSpaceException(LowSpaceFailure.OVERWRITE_CONFLICT, "Destination is no longer empty: $relative", e)
            }
        }

        if (queryFreeBytes(checkNotNull(dst.parentFile)) < safeAdd(reserve, blockBytes(evidence.length))) {
            throw LowSpaceException(LowSpaceFailure.INSUFFICIENT_SPACE, "This storage needs room for a temporary copy of $relative")
        }
        var outputId: String? = null
        try {
            FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS).use { channel ->
                outputId = fileIdentity(dst)
                val timestamp = MoltFileTimes.capture(dst, staged.modifiedMillis)
                val output = Channels.newOutputStream(channel)
                Files.newInputStream(src.toPath(), LinkOption.NOFOLLOW_LINKS).use { input ->
                    val buffer = ByteArray(IO_BUFFER_SIZE)
                    var copied = 0L
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        copied += count
                        if (copied > evidence.length) {
                            throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "Staged file changed: $relative")
                        }
                        output.write(buffer, 0, count)
                    }
                    if (copied != evidence.length) {
                        throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "Incomplete staged file: $relative")
                    }
                }
                timestamp?.restore(dst, evidence.length)
                channel.force(true)
            }
            if (fileIdentity(dst) != outputId || dst.length() != evidence.length) {
                throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "Published file changed: $relative")
            }
            Files.delete(src.toPath())
        } catch (e: FileAlreadyExistsException) {
            throw LowSpaceException(LowSpaceFailure.OVERWRITE_CONFLICT, "File already exists: $relative", e)
        } catch (e: Exception) {
            if (outputId != null) {
                runCatching { if (fileIdentity(dst) == outputId) Files.deleteIfExists(path) }
            }
            throw e
        }
    }

    private fun verifyCutOutputs(
        root: File, intent: CutIntent, isCancelled: () -> Boolean = { false }, captureStamps: Boolean = false
    ): List<MoltPublishedOutput?> {
        val outputs = intent.outputs ?: return emptyList()
        val stamps = if (captureStamps) arrayOfNulls<MoltPublishedOutput>(outputs.size) else null
        val sourceDevice = archiveAccess?.device ?: directNamedIdentity(File(intent.archivePath)).device
        val threads = if (outputs.sumOf { it.length } >= 256 * 1024) limits.workerThreads else 1
        MoltWorkers.forEach(outputs.indices.toList(), threads) { index ->
            val recorded = outputs[index]
            checkCancellation(isCancelled)
            val target = resolveSafeChild(root, recorded.relativePath)
            if (!recorded.isDirectory && target.isFile && outputAliasesArchive(target, File(intent.archivePath))) {
                throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "Output aliases the source archive")
            }
            if (stamps != null) stamps[index] = MoltPublishedOutput.read(target, recorded.isDirectory)
            val actual = outputEvidence(root, recorded.relativePath, recorded.isDirectory, recorded.length, isCancelled)
            requireDirectOutputVolume(target, sourceDevice)
            if (actual != recorded) {
                throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "Output changed before shrinking: ${recorded.relativePath}")
            }
        }
        return stamps?.asList() ?: emptyList()
    }

    private fun outputEvidence(
        root: File, relative: String, directory: Boolean, size: Long, isCancelled: () -> Boolean
    ): CutOutput? {
        if (directory && relative.isEmpty()) return null
        val file = resolveSafeChild(root, relative)
        if (directory) {
            if (!file.isDirectory) throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "Missing output directory: $relative")
            return CutOutput(relative, true, 0L, "")
        }
        if (!file.isFile || file.length() != size) {
            throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "Missing or incomplete output: $relative")
        }
        return CutOutput(relative, false, size, hashFile(file, size, isCancelled))
    }

    private fun syncOutputDirectories(root: File, dirtyDirs: Set<File>) {
        val all = LinkedHashSet<File>()
        for (dir in dirtyDirs) {
            var current: File? = dir
            while (current != null) {
                all.add(current)
                if (current == root) break
                current = current.parentFile
            }
        }
        // runInternal syncs parents of destination directories it just created. Do not touch
        // the parent of an existing root: /storage/emulated, for example, can be inaccessible.
        all.sortedByDescending { it.toPath().nameCount }.forEach(::fsyncDir)
    }

    private fun requireUnchangedFile(archive: File, sourceId: String, src: MutableSource, size: Long) {
        if (src.length != size || src.identity() != sourceId || !recordedSourceMatches(archive, sourceId) ||
            archiveSizeForProgress(archive) != size
        ) {
            throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Archive actor, identity, name or size changed")
        }
    }

    // Directory/header verification can read hundreds of thousands of records. Bound
    // pause latency during planning without ever interrupting an in-flight source commit.
    private fun cancellableReads(source: RandomAccessSource, isCancelled: () -> Boolean): RandomAccessSource =
        object : RandomAccessSource by source {
            override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
                var done = 0
                do {
                    checkCancellation(isCancelled)
                    val take = minOf(IO_BUFFER_SIZE, count - done)
                    source.readFully(offset + done, buffer, dstOffset + done, take)
                    done += take
                } while (done < count)
            }
            override fun close() = Unit // A borrowed view; the caller owns the pinned descriptor.
        }

    private fun checkCancellation(isCancelled: () -> Boolean) {
        if (isCancelled()) throw LowSpaceException(LowSpaceFailure.CANCELLED, "Extraction paused before shrinking")
    }

    private fun decodeMember(source: RandomAccessSource, entry: StoredMember, password: ByteArray?, decoder: SevenZDecoder): ByteArray? = when {
        entry.sevenZ?.direct == false -> decoder.decode(source, entry, password)
        entry.rar5Encoded -> LowSpaceRarFormat.decodeBlock(source, entry, password, legacy = false)
        entry.encrypted -> LowSpaceRarFormat.decodeBlock(source, entry, password, legacy = true)
        entry.rar29Compressed -> LowSpaceRarFormat.decode(source, entry)
        else -> null
    }

    private fun readMember(
        source: RandomAccessSource,
        entry: StoredMember,
        password: ByteArray?,
        decoder: SevenZDecoder,
        buffer: ByteArray,
        isCancelled: () -> Boolean,
        consume: (ByteArray, Int, Int) -> Unit
    ) {
        if (entry.tarSparse != null) {
            LowSpaceTarFormat.streamSparse(source, entry, buffer, { checkCancellation(isCancelled) }, consume)
            return
        }
        if (LowSpaceRarFormat.needsSeekableStream(entry)) {
            LowSpaceRarFormat.streamSeekable(source, entry, password, { checkCancellation(isCancelled) }, consume)
            return
        }
        if (entry.sevenZ?.streamCodec != null) {
            LowSpaceSevenZ.streamMembers(source, listOf(entry), decoder.keys, { checkCancellation(isCancelled) },
                begin = {}, write = { _, bytes, start, count -> consume(bytes, start, count) }, finish = {})
            return
        }
        val decoded = decodeMember(source, entry, password, decoder)
        val crc = entry.crc32?.let { CRC32() }
        try {
            var offset = 0L
            while (offset < entry.size) {
                checkCancellation(isCancelled)
                val count = minOf(buffer.size.toLong(), entry.size - offset).toInt()
                if (decoded == null) source.readFully(entry.dataOffset + offset, buffer, 0, count)
                val bytes = decoded ?: buffer
                val start = if (decoded == null) 0 else offset.toInt()
                crc?.update(bytes, start, count)
                consume(bytes, start, count)
                offset += count
            }
            verifyStoredCrc(crc, entry.crc32)
        } finally {
            decoded?.fill(0)
        }
    }

    private fun hashMember(
        source: RandomAccessSource,
        entry: StoredMember,
        password: ByteArray?,
        decoder: SevenZDecoder,
        isCancelled: () -> Boolean
    ): String {
        val hash = sha256Digest()
        readMember(source, entry, password, decoder, ByteArray(IO_BUFFER_SIZE), isCancelled, hash::update)
        return hash.digest().toHex()
    }

    private fun verifyStoredCrc(crc: CRC32?, expected: Long?) {
        if (crc?.value != expected) throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "Member data CRC mismatch")
    }

    private fun verifySevenZIndex(src: RandomAccessSource, proof: SevenZIndexProof, isCancelled: () -> Boolean) {
        checkCancellation(isCancelled)
        if (src.length != proof.sourceSize ||
            !LowSpaceZipFormat.readBytes(src, 0, LowSpaceSevenZ.PREFIX_SIZE).contentEquals(proof.prefix) ||
            hashSourceRange(src, proof.metadataOffset, proof.sourceSize, isCancelled = isCancelled) != proof.metadataSha
        ) throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "7z metadata changed after layout inspection")
    }

    private fun hashSourceRange(
        source: RandomAccessSource, start: Long, end: Long, expectedCrc: Long? = null,
        isCancelled: () -> Boolean = { false }
    ): String {
        val crc = expectedCrc?.let { CRC32() }
        val hash = sha256Digest()
        val buffer = ByteArray(IO_BUFFER_SIZE)
        var at = start
        while (at < end) {
            checkCancellation(isCancelled)
            val count = minOf(buffer.size.toLong(), end - at).toInt()
            source.readFully(at, buffer, 0, count)
            hash.update(buffer, 0, count)
            crc?.update(buffer, 0, count)
            at += count
        }
        verifyStoredCrc(crc, expectedCrc)
        return hash.digest().toHex()
    }

    private fun hashFile(file: File, expectedSize: Long, isCancelled: () -> Boolean = { false }): String {
        val hash = sha256Digest()
        val buffer = ByteArray(IO_BUFFER_SIZE)
        Files.newInputStream(file.toPath(), LinkOption.NOFOLLOW_LINKS).use { input ->
            var remaining = expectedSize
            while (remaining > 0L) {
                checkCancellation(isCancelled)
                val count = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                if (count <= 0) throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "Output became shorter: ${file.name}")
                hash.update(buffer, 0, count)
                remaining -= count
            }
            // A concurrently growing output must not turn verification into an unbounded read.
            if (input.read() != -1) throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "Output grew: ${file.name}")
        }
        return hash.digest().toHex()
    }

    private fun cleanupTempFiles(pendingMoves: List<StagedOutput>) {
        for (output in pendingMoves) {
            runCatching { output.file.delete() }
        }
    }

    // A conflict near the start of an archive would otherwise surface only after
    // earlier cuts. Recheck at publication as the destination can change mid-job.
    private inner class OutputPreflight(
        private val root: File,
        private val archive: File,
        private val sourceDevice: Long,
        private val isCancelled: () -> Boolean
    ) {
        private val files = HashSet<String>()
        private val directories = HashSet<String>()
        private val empty = Files.newDirectoryStream(root.toPath()).use { !it.iterator().hasNext() }
        private val journalScope = journal.mayContainJournal(root)

        fun check(path: String, directory: Boolean, size: Long, sourceDigest: () -> String) {
            checkCancellation(isCancelled)
            if (path.isEmpty()) return
            val key = LowSpaceZipFormat.collisionKey(path)
            if (directory) {
                if (key in files) conflict(path)
                directories.add(key)
            } else if (key in directories || !files.add(key)) conflict(path)
            var parent = key.substringBeforeLast('/', "")
            while (parent.isNotEmpty() && directories.add(parent)) {
                if (parent in files) conflict(path)
                parent = parent.substringBeforeLast('/', "")
            }
            if (empty) {
                // Even an empty destination may become a parent of the first private WAL.
                if (journalScope) journal.requirePayloadPath(File(root, path))
                return
            }
            val target = resolveSafeChild(root, path)
            if (!target.exists()) {
                val ancestor = generateSequence(target.parentFile) { it.parentFile }.firstOrNull { it.exists() }
                if (ancestor?.isDirectory != true) conflict(path)
                requireDirectOutputVolume(ancestor, sourceDevice)
                return
            }
            requireDirectOutputVolume(target, sourceDevice)
            if (directory) {
                if (!target.isDirectory) conflict(path)
            } else if (!target.isFile || target.length() != size || outputAliasesArchive(target, archive) ||
                sourceDigest() != hashFile(target, size, isCancelled)
            ) conflict(path)
        }

        private fun conflict(path: String): Nothing = throw LowSpaceException(
            LowSpaceFailure.OVERWRITE_CONFLICT, "Conflicting destination: $path"
        )
    }

    private fun resolveSafeChild(destRoot: File, relativePath: String): File {
        val candidate = File(destRoot, relativePath)
        journal.requirePayloadPath(candidate)
        val rootPrefix = destRoot.path.trimEnd(File.separatorChar) + File.separator
        if (!candidate.path.startsWith(rootPrefix) || candidate.canonicalFile != candidate ||
            generateSequence(candidate) { it.parentFile }.takeWhile { it != destRoot }.any {
                Files.isSymbolicLink(it.toPath())
            }
        ) {
            throw LowSpaceException(LowSpaceFailure.UNSAFE_PATH, "Path escapes destination: $relativePath")
        }
        return candidate
    }

    private inline fun <T> withRecoveryPassword(password: CharArray?, action: (ByteArray?) -> T): T {
        val utf8 = password?.let(::encodeUtf8Wiped)
        return try {
            action(utf8)
        } finally {
            utf8?.fill(0)
        }
    }

    private fun encodeUtf8Wiped(chars: CharArray): ByteArray {
        val bb = StandardCharsets.UTF_8.encode(CharBuffer.wrap(chars))
        val bytes = ByteArray(bb.remaining())
        bb.get(bytes)
        if (bb.hasArray()) bb.array().fill(0)
        return bytes
    }

    private fun computeReserveBytes(cdSize: Long, archiveSize: Long): Long {
        val dynamic = (archiveSize / 100L).coerceAtMost(MAX_RESERVE_BYTES)
        return maxOf(MIN_RESERVE_BYTES, cdSize * 2L + dynamic)
    }

    private fun safeAdd(a: Long, b: Long): Long {
        val sum = a + b
        return if (sum < 0L) Long.MAX_VALUE else sum
    }

    private fun queryFreeBytes(dir: File): Long {
        var target: File? = dir
        while (target != null && !target.exists()) {
            target = target.parentFile
        }
        return runCatching { (target ?: dir).usableSpace }.getOrDefault(0L)
    }

    private fun requireReclaimVolume(archive: File, destDir: File) {
        val dest = destDir.canonicalFile
        journal.requirePayloadPath(dest)
        val parent = generateSequence(dest) { it.parentFile }.firstOrNull { it.exists() }
            ?: throw LowSpaceException(LowSpaceFailure.IO_ERROR, "Destination volume cannot be identified")
        if (!parent.isDirectory) {
            throw LowSpaceException(LowSpaceFailure.OVERWRITE_CONFLICT, "Destination is not a directory")
        }
        val sourceDevice = if (archiveAccess == null) directNamedIdentity(archive.canonicalFile).device else {
            selectedArchive(archive) // Do not stat the source path under the app UID.
            archiveAccess.device
        }
        if (sourceDevice != deviceNumber(parent)) {
            throw LowSpaceException(LowSpaceFailure.DIFFERENT_VOLUME, "Source and destination must share storage to reuse reclaimed space")
        }
    }

    private fun requireDirectOutputVolume(file: File, sourceDevice: Long) {
        if (deviceNumber(file) != sourceDevice) {
            throw LowSpaceException(LowSpaceFailure.DIFFERENT_VOLUME, "An output crosses the authorized source volume")
        }
    }

    private fun deviceNumber(file: File): Long = try {
        Os.stat(file.absolutePath).st_dev
    } catch (_: Exception) {
        (Files.getAttribute(file.toPath(), "unix:dev") as Number).toLong()
    }

    private fun fileIdentity(file: File): String = try {
        val stat = Os.stat(file.absolutePath)
        "${stat.st_dev}:${stat.st_ino}"
    } catch (_: Exception) {
        val dev = Files.getAttribute(file.toPath(), "unix:dev")
        val ino = Files.getAttribute(file.toPath(), "unix:ino")
        "$dev:$ino"
    }

    /**
     * Estimate sequential high-water use in physical tail order. Credit only whole blocks of
     * source data and charge whole blocks for output; live space remains authoritative.
     */
    private class ReversePeak {
        var outputBytes = 0L
            private set
        var peakBytes = 0L
            private set
        var copyPeakBytes = 0L
            private set
        private var reclaimedBytes = 0L

        fun append(output: Long, reclaimed: Long, copyBytes: Long = output) {
            val rounded = blockBytes(output)
            outputBytes += rounded
            peakBytes = maxOf(peakBytes, outputBytes - reclaimedBytes)
            copyPeakBytes = maxOf(copyPeakBytes, outputBytes - reclaimedBytes + blockBytes(copyBytes))
            reclaimedBytes += (reclaimed / STORAGE_BLOCK) * STORAGE_BLOCK
        }
    }

    private fun selectedArchive(file: File): File {
        val access = archiveAccess
        val selected = if (access == null) file.canonicalFile else {
            if (!access.archive.isAbsolute || file.absolutePath != access.archive.path) {
                throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Selection does not name the authorized archive")
            }
            access.archive
        }
        journal.requirePayloadPath(selected)
        return selected
    }

    private fun archiveSizeForProgress(archive: File): Long {
        val access = archiveAccess ?: return archive.length()
        return if (archive.absolutePath == access.archive.path) {
            runCatching { access.length }.getOrDefault(0L)
        } else 0L
    }

    private fun recordedSourceMatches(archive: File, expectedId: String): Boolean {
        val access = archiveAccess ?: return expectedId.count { it == ':' } == 1 &&
            runCatching { directNamedIdentity(archive).toString() == expectedId }.getOrDefault(false)
        return archive == access.archive && access.identity == expectedId && access.verifyNamedSource()
    }

    private fun outputAliasesArchive(output: File, archive: File): Boolean {
        val access = archiveAccess ?: return Files.isSameFile(output.toPath(), archive.toPath())
        return fileIdentity(output) == "${access.device}:${access.inode}"
    }

    private fun openArchive(file: File, writable: Boolean): MutableSource {
        selectedArchive(file)
        val access = archiveAccess
        if (access == null) {
            if (!file.isFile) throw LowSpaceException(LowSpaceFailure.BAD_FORMAT, "Archive file not found")
            return PinnedSource(
                openDirectLowSpaceArchive(file, writable, expectedDirectIdentity), writable, owned = true
            )
        }
        if (writable && !access.writable) {
            throw LowSpaceException(LowSpaceFailure.IO_ERROR, "An authorized writable archive descriptor is required")
        }
        if (!access.verifyNamedSource()) {
            throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Authorized archive name or identity changed")
        }
        return PinnedSource(access, writable)
    }

    private interface MutableSource : RandomAccessSource {
        val device: Long
        fun identity(): String
        fun writeFully(offset: Long, buffer: ByteArray, srcOffset: Int, count: Int)
        fun truncate(newLength: Long)
        fun sync()
    }

    private class PinnedSource(
        private val access: LowSpaceArchiveAccess,
        private val writable: Boolean,
        private val owned: Boolean = false
    ) : MutableSource {
        override val length: Long get() = access.length
        override val device: Long get() = access.device
        override fun identity(): String = access.identity
        override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) =
            access.readFully(offset, buffer, dstOffset, count)

        override fun writeFully(offset: Long, buffer: ByteArray, srcOffset: Int, count: Int) {
            check(writable)
            access.writeFully(offset, buffer, srcOffset, count)
        }

        override fun truncate(newLength: Long) {
            check(writable)
            access.truncate(newLength)
        }

        override fun sync() {
            check(writable)
            access.sync()
        }

        override fun close() {
            if (owned) access.close() // Broker/SAF sessions are borrowed from the UI.
        }
    }

    private companion object {
        val operationLock = ReentrantLock()
        const val RENAME_OK = 0
        const val RENAME_EXISTS = 1
        const val RENAME_UNAVAILABLE = 2
        const val STORAGE_BLOCK = 4096L
        const val TAR_TRAILER_BYTES = 1024
        fun blockBytes(bytes: Long): Long = ((bytes + STORAGE_BLOCK - 1) / STORAGE_BLOCK) * STORAGE_BLOCK
        const val IO_BUFFER_SIZE = 256 * 1024
        const val PROGRESS_INTERVAL_BYTES = 256L * 1024L
        const val MIN_RESERVE_BYTES = 16L * 1024L * 1024L
        const val MAX_RESERVE_BYTES = 64L * 1024L * 1024L
    }
}
