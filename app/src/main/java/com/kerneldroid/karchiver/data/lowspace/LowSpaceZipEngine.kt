package com.kerneldroid.karchiver.data.lowspace

import com.kerneldroid.karchiver.data.availableStorageBytes
import com.kerneldroid.karchiver.data.bestEffort
import android.system.Os
import java.io.File
import java.io.OutputStream
import java.nio.CharBuffer
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantReadWriteLock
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
    val copyFallbackRequiredBytes: Long = lowSpaceRequiredBytes,
    /** The final archive must retain user metadata or an opaque PE stub. */
    val retainsArchiveMetadata: Boolean = false,
    val hasExecutablePrefix: Boolean = false,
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
    val availableBytes: Long = 0L,
    /** Older WALs may prove only a lower bound on bytes across earlier cuts. */
    val bytesDoneExact: Boolean = true
) {
    val fraction: Float
        get() = when {
            bytesDoneExact && bytesTotal > 0L -> (bytesDone.toDouble() / bytesTotal.toDouble()).toFloat().coerceIn(0f, 1f)
            filesTotal > 0 -> (filesDone.toDouble() / filesTotal.toDouble()).toFloat().coerceIn(0f, 1f)
            else -> 0f
        }
}

enum class MoltRecoveryStage { CUT_INTENT, COMMITTED_REMAINDER }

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
    val journalGeneration: String? = null,
    val recoveryStage: MoltRecoveryStage = MoltRecoveryStage.CUT_INTENT,
    val bytesDone: Long = 0L,
    val bytesDoneExact: Boolean = false,
    val finalCleanupAuthorized: Boolean = false,
    val partialOutputPath: String? = null,
    val partialTargetPath: String? = null,
    val partialOutput: Boolean = false,
    val partialOutputIdentity: String? = null,
    val mappedOutputId: String? = null
)

sealed interface LowSpacePendingStatus {
    data object None : LowSpacePendingStatus
    data object Busy : LowSpacePendingStatus
    data class Unreadable(val detail: String?, val partialOutput: Boolean = false) : LowSpacePendingStatus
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
        val deletedEmptyZip: Boolean,
        /** False means bytesExtracted is a verified lower bound, not a total. */
        val bytesExtractedExact: Boolean = true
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
    private val expectedDirectIdentity: String? = null,
    explicitVolumePaths: List<File>? = null,
    expectedVolumeLengths: List<Long>? = null
) {
    private val explicitVolumePaths = explicitVolumePaths?.toList()
    private val expectedVolumeLengths = expectedVolumeLengths?.toList()
    private val journal = LowSpaceZipJournal(journalDir)
    private val stageLedger = MoltStageLedger(journalDir)
    private val partialJournal = MoltPartialJournal(journalDir)
    private fun partialPending(): PendingLowSpaceJob {
        val record = partialJournal.read()
        val identity = record.ticket?.let { stageLedger.partialTicket(it,record.scope,record.target).identity.toString() }
        return record.pending().copy(partialOutputIdentity=identity)
    }
    private fun partialEngine(progress: (LowSpaceProgress) -> Unit, cancel: () -> Boolean) =
        MoltPartialStream(partialJournal, stageLedger, journal, limits, ::queryFreeBytes, progress, cancel, committedOutputObserver)

    // A local observer may collect exact files after durable commit. It is
    // never a participant in the cut or recovery proof.
    internal var committedOutputObserver: ((List<File>) -> Unit)? = null
    // Physical crash tests may halt a child process here, after a real synced
    // volume truncation but before the next part or WAL finalization.
    internal var afterSplitPartSyncObserver: (() -> Unit)? = null
    // Tests can model a destination writeback error on the verified open descriptor.
    internal var syncMatchedOutput: (LowSpaceArchiveAccess) -> Unit = LowSpaceArchiveAccess::sync
    // Host tests may simulate a constrained destination, but never increase
    // the verified filesystem's actual available-space value.
    internal var availableSpaceCeiling: Long? = null

    private fun stagingScope(archive: File, destination: File, sourceId: String) =
        MoltStageLedger.Scope(archive, sourceId, destination, journal.committedRecord()?.job?.journalGeneration)

    fun loadPendingJob(): PendingLowSpaceJob? =
        (pendingJobStatus() as? LowSpacePendingStatus.Pending)?.job

    fun pendingJobStatus(): LowSpacePendingStatus = withStatusReadLock(
        { LowSpacePendingStatus.Busy },
        { LowSpacePendingStatus.Unreadable("Cannot verify Molt operation lock",
            runCatching { partialJournal.recognizes() }.getOrDefault(true)) }
    ) {
        try {
            if (partialJournal.recognizes()) return@withStatusReadLock LowSpacePendingStatus.Pending(partialPending(), false)
            val active = journal.pendingRecord()
            if (active != null) {
                val job = active.job
                val archive = File(job.archivePath)
                val discardCandidate = active.hasOutputProof && runCatching {
                    recordedSourceMatches(archive, checkNotNull(job.sourceIdentity)) &&
                        recordedArchiveSize(archive, job.sourceIdentity) == active.oldSize
                }.getOrDefault(false)
                LowSpacePendingStatus.Pending(job, discardCandidate)
            } else {
                val committed = journal.committedRecord() ?: return@withStatusReadLock LowSpacePendingStatus.None
                val job = committed.job
                val archive = File(job.archivePath)
                val discardCandidate = runCatching {
                    recordedSourceMatches(archive, checkNotNull(job.sourceIdentity)) &&
                        recordedArchiveSize(archive, job.sourceIdentity) == committed.newSize
                }.getOrDefault(false)
                LowSpacePendingStatus.Pending(job, discardCandidate)
            }
        } catch (e: Exception) {
            LowSpacePendingStatus.Unreadable(e.message, runCatching { partialJournal.recognizes() }.getOrDefault(true))
        }
    }

    /**
     * File-manager conflict admission only. Authenticate the recorded scope
     * without hashing potentially large patch sidecars for unrelated work.
     * No discard/rollback eligibility is inferred from this metadata.
     */
    internal fun pendingConflictStatus(): LowSpacePendingStatus = withStatusReadLock(
        { LowSpacePendingStatus.Busy },
        { LowSpacePendingStatus.Unreadable("Cannot verify Molt operation lock",
            runCatching { partialJournal.recognizes() }.getOrDefault(true)) }
    ) {
        try {
            if (partialJournal.recognizes()) return@withStatusReadLock LowSpacePendingStatus.Pending(partialPending(), false)
            journal.conflictJob()?.let { LowSpacePendingStatus.Pending(it, discardCandidate = false) }
                ?: LowSpacePendingStatus.None
        } catch (e: Exception) {
            LowSpacePendingStatus.Unreadable(e.message, runCatching { partialJournal.recognizes() }.getOrDefault(true))
        }
    }

    /** Removes only an untouched cut intent, or explicitly forgets a proven
     * committed remainder. Never modifies archive or output bytes. */
    fun discardPendingJob(expectedArchive: File, expectedGeneration: String? = null): LowSpaceDiscardResult = editPendingJob {
        if (partialJournal.recognizes()) {
            if (archiveAccess != null) refusePartialAbandon()
            partialEngine({}, {false}).discardInitial(partialJournal.read(),expectedArchive,expectedGeneration)
            return@editPendingJob
        }
        val active = journal.pendingRecord()
        if (active == null) {
            val committed = journal.committedRecord()
                ?: throw LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT, "No pending job")
            val job = committed.job
            requireGeneration(job, expectedGeneration)
            val (archive, dest) = exactRecoveryPaths(job, expectedArchive, File(job.destDir))
            openArchive(archive, writable = false, recordedIdentity = job.sourceIdentity,
                splitCapacity = committed.split?.capacity,
                classicRecovery = committed.classicRecovery()).use { src ->
                verifyCommittedRemainder(archive, dest, src, committed,
                    verifyLayout = false, verifyOutputs = false)
            }
            journal.finishCommittedJob(checkNotNull(job.journalGeneration))
            return@editPendingJob
        }
        val record = active
        val job = record.job
        requireGeneration(job, expectedGeneration)
        val archive = File(job.archivePath)
        if (selectedArchive(expectedArchive) != archive) {
            throw LowSpaceException(LowSpaceFailure.JOB_PENDING, "Pending job belongs to another archive")
        }
        val sourceId = checkNotNull(job.sourceIdentity)
        if (!record.hasOutputProof || !recordedSourceMatches(archive, sourceId)) {
            throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Cannot prove the archive is unchanged")
        }
        openArchive(archive, writable = false, recordedIdentity = sourceId,
            splitCapacity = record.split?.capacity,
            classicRecovery = record.classicRecovery()).use { src ->
            requireUnchangedFile(archive, sourceId, src, record.oldSize)
            if (record.split != null && src.splitAccess?.state(record.split, record.oldSize, record.newSize) !=
                MoltSplitArchiveAccess.State.BEFORE
            ) throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Some split volumes were already shortened")
            record.classic?.let {
                checkNotNull(src.classicAccess).verifyEvidence(it, record.boundary, record.oldSize, record.newSize,
                    requirePristine = true)
            }
            // Both private blobs were verified by the read-only journal reader. Compare
            // the exact original interval by digest, without loading either blob into RAM.
            if (!prefixMatches(src, record.oldPrefix) ||
                hashSourceRange(src, record.boundary, record.newSize) != record.oldPatchSha ||
                hashSourceRange(src, record.newSize, record.oldSize) != record.suffixSha
            ) {
                throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Archive was changed; recovery evidence is still required")
            }
            verifyReplayHistory(src, record.historySha, record.historyStart, record.boundary,
                record.historyHeaderBytes, job.remainingEntries, record.prefix, formatKind = job.formatKind)
            requireUnchangedFile(archive, sourceId, src, record.oldSize)
        }
        journal.abandonActiveCut(checkNotNull(job.journalGeneration))
    }

    /** Explicit opt-out when recovery is blocked; raw recovery evidence remains app-private.
     * Healthy resumable partial jobs still refuse abandonment, while an unreadable/corrupt
     * partial WAL can be quarantined so unrelated file operations are never permanently blocked. */
    fun quarantinePendingJob(): LowSpaceDiscardResult = editPendingJob {
        if (partialJournal.recognizes()) {
            val readable = runCatching { partialPending() }.isSuccess
            if (readable) refusePartialAbandon()
        }
        journal.quarantine()
    }

    fun listQuarantinedJobs(expectedArchive: File? = null): List<QuarantinedLowSpaceJob> =
        withStatusReadLock({ emptyList() }, { emptyList() }) {
            try {
                journal.listQuarantinedJobs(expectedArchive?.let { selectedArchive(it).path })
            } catch (_: java.io.IOException) {
                emptyList()
            }
        }

    /** Verify the original paths, remainder and outputs without opening the archive for writing. */
    fun activateQuarantinedJob(
        id: String,
        expectedArchive: File,
        expectedDestination: File,
        password: CharArray? = null,
        expectedGeneration: String? = null
    ): LowSpaceRecoveryResult = recoverExclusive {
        if (journal.hasPending()) {
            throw LowSpaceException(LowSpaceFailure.JOB_PENDING, "Resolve the active job before restoring a backup")
        }
        val record = journal.quarantinedRecord(id)
        requireGeneration(record.job, expectedGeneration)
        val generation = checkNotNull(record.job.journalGeneration)
        if (record.job.recoveryStage == MoltRecoveryStage.COMMITTED_REMAINDER) {
            val missingCleanup = missingAuthorizedCleanup(record)
            val (archive, destDir) = exactRecoveryPaths(record.job, expectedArchive, expectedDestination,
                allowMissingSource = missingCleanup)
            if (missingCleanup) verifyMissingCleanup(archive, destDir, record)
            else {
                requireReclaimVolume(archive, destDir, record.job.sourceIdentity, record.job.mappedOutputId)
                openArchive(archive, writable = false, recordedIdentity = record.job.sourceIdentity,
                    splitCapacity = record.split?.capacity,
                    classicRecovery = record.classicRecovery()).use { src ->
                    withRecoveryPassword(password) { pw ->
                        verifyCommittedRemainder(archive, destDir, src, record, password = pw)
                    }
                }
            }
            LowSpaceRecoveryResult.Activated(journal.activateCommitted(id, generation))
        } else journal.openQuarantinedIntent(id).use { intent ->
            val (archive, destDir) = exactRecoveryPaths(intent, expectedArchive, expectedDestination)
            requireReclaimVolume(archive, destDir, intent.sourceId, intent.mappedOutputId)
            val alreadyCommitted = openArchive(archive, writable = false, recordedIdentity = intent.sourceId,
                splitCapacity = intent.split?.capacity,
                classicRecovery = intent.classicRecovery()).use { src ->
                withRecoveryCredentials(password) { chars, pw ->
                    verifyRecoveryCut(archive, destDir, src, intent, password = pw, zipPassword = chars)
                }
                val committed = src.length == intent.newSize &&
                    (intent.split == null || splitState(src, intent) == MoltSplitArchiveAccess.State.AFTER) &&
                    (intent.classic == null || classicState(src, intent) == MoltClassicZipAccess.State.AFTER)
                // Promotion to a committed state loses the predecessor proof.
                // Reversible activation instead preserves the complete active
                // WAL, so missing previous output must not block access to undo.
                if (committed) predecessorOutputFence(archive, destDir, src, intent, quarantineId = id)()
                committed
            }
            if (alreadyCommitted) {
                LowSpaceRecoveryResult.Activated(journal.activateCommitted(id, generation))
            } else {
                val activeGeneration = journal.activateArchivedIntent(id, intent)
                LowSpaceRecoveryResult.Activated(intent.copy(journalGeneration = activeGeneration).toPendingJob())
            }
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
        if(partialJournal.recognizes()) {
            if (archiveAccess != null) refusePartialAbandon()
            return@recoverExclusive partialEngine({}, {false}).rollback(partialJournal.read(),expectedArchive,
                expectedDestination,expectedGeneration)
        }
        val opened = journal.openIntent() ?: throw LowSpaceException(
            if (journal.committedRecord() != null) LowSpaceFailure.SOURCE_CHANGED else LowSpaceFailure.JOURNAL_CORRUPT,
            "No reversible cut remains"
        )
        opened.use { intent ->
            if (expectedGeneration != null && intent.journalGeneration != expectedGeneration) {
                throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Pending recovery changed after confirmation")
            }
            val (archive, _) = exactRecoveryPaths(intent, expectedArchive, expectedDestination)
            if (intent.outputs == null || intent.suffixSha.isEmpty() || intent.before.isEmpty()) {
                throw LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT, "No complete before-cut evidence")
            }
            openArchive(archive, writable = true, recordedIdentity = intent.sourceId,
                splitCapacity = intent.split?.capacity,
                classicRecovery = intent.classicRecovery()).use { src ->
                requireUnchangedFile(archive, intent.sourceId, src, intent.oldSize)
                if (splitState(src, intent) == MoltSplitArchiveAccess.State.BETWEEN) {
                    throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Some split volumes were already shortened")
                }
                val firstUndo = verifyOldTrailerAndSuffix(src, intent, undo = true)
                val original = TrailerView(src, intent.boundary, intent.before, intent.oldSize, intent.oldPrefix)
                withRecoveryPassword(password) { pw ->
                    parseRecoveredArchive(original, intent.formatKind, archive.name, restoringOriginal = true, password = pw,
                        splitCapacity = intent.split?.capacity)
                }
                requireUnchangedFile(archive, intent.sourceId, src, intent.oldSize)
                if (intent.classic != null) {
                    checkNotNull(src.classicAccess).rollbackVerified(intent.classic, intent.boundary, intent.oldSize, intent.newSize)
                } else {
                    if (firstUndo < intent.before.size) {
                        writeCutWindow(src, intent.boundary, intent.before, firstUndo)
                    }
                    if (intent.oldPrefix.isNotEmpty()) src.writeFully(0, intent.oldPrefix, 0, intent.oldPrefix.size)
                    src.sync()
                }
                // Undo can spend time writing/syncing a large trailer. Do not clear the
                // recovery evidence if the original suffix changed in that interval.
                verifyCutSuffix(src, intent, restoringOriginal = true)
                if (!matchesWindow(src, intent.boundary, intent.before) || !prefixMatches(src, intent.oldPrefix)) {
                    throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "Original trailer could not be verified")
                }
                requireUnchangedFile(archive, intent.sourceId, src, intent.oldSize)
            }
            journal.abandonActiveCut(checkNotNull(intent.journalGeneration))
            LowSpaceRecoveryResult.RolledBack
        }
    }

    private fun refusePartialAbandon() {
        if (partialJournal.recognizes()) throw LowSpaceException(LowSpaceFailure.JOB_PENDING,
            "Partial output contains retired source bytes; resume the exact recovery instead")
    }

    private inline fun recoverExclusive(action: () -> LowSpaceRecoveryResult): LowSpaceRecoveryResult = withWriterLock(
        { LowSpaceRecoveryResult.Refused(LowSpaceFailure.JOB_PENDING, "An archive operation is active") },
        { LowSpaceRecoveryResult.Refused(LowSpaceFailure.IO_ERROR, "Cannot verify Molt operation lock") }
    ) {
        try {
            action()
        } catch (e: LowSpaceException) {
            LowSpaceRecoveryResult.Refused(e.failure, e.message)
        } catch (e: Exception) {
            LowSpaceRecoveryResult.Refused(LowSpaceFailure.IO_ERROR, e.message)
        }
    }

    private fun exactRecoveryPaths(intent: CutIntent, expectedArchive: File, expectedDest: File): Pair<File, File> =
        exactRecoveryPaths(intent.toPendingJob(), expectedArchive, expectedDest)

    private fun exactRecoveryPaths(
        job: PendingLowSpaceJob, expectedArchive: File, expectedDest: File, allowMissingSource: Boolean = false
    ): Pair<File, File> {
        val archive = File(job.archivePath)
        val dest = File(job.destDir)
        if (!archive.isAbsolute || !dest.isAbsolute || selectedArchive(expectedArchive) != archive ||
            expectedDest.canonicalFile != dest
        ) {
            throw LowSpaceException(LowSpaceFailure.JOB_PENDING, "Recovery belongs to another archive or destination")
        }
        journal.requirePayloadPath(dest)
        if ((!allowMissingSource && !recordedSourceMatches(archive, checkNotNull(job.sourceIdentity))) ||
            dest.canonicalFile != dest
        ) {
            throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Recorded recovery paths, actor or archive identity changed")
        }
        return archive to dest
    }

    private fun requireGeneration(job: PendingLowSpaceJob, expected: String?) {
        if (expected != null && job.journalGeneration != expected) {
            throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Pending recovery changed after confirmation")
        }
    }

    private fun CutIntent.toPendingJob() = PendingLowSpaceJob(
        archivePath, destDir, filesDone, filesTotal, remainingEntries, reclaimedBytes, deleteEmptyZip,
        formatKind, sourceId, journalGeneration, MoltRecoveryStage.CUT_INTENT, knownOutputBytes, knownOutputBytesExact,
        mappedOutputId = mappedOutputId
    )

    private inline fun editPendingJob(action: () -> Unit): LowSpaceDiscardResult = withWriterLock(
        { LowSpaceDiscardResult.Refused(LowSpaceFailure.JOB_PENDING, "An archive operation is active") },
        { LowSpaceDiscardResult.Refused(LowSpaceFailure.IO_ERROR, "Cannot verify Molt operation lock") }
    ) {
        try {
            action()
            LowSpaceDiscardResult.Discarded
        } catch (e: LowSpaceException) {
            LowSpaceDiscardResult.Refused(e.failure, e.message)
        } catch (e: Exception) {
            LowSpaceDiscardResult.Refused(LowSpaceFailure.IO_ERROR, e.message)
        }
    }

    /**
     * Read-only ordinary-extraction accounting. Do not call inspect(): its
     * same-device, writable-source and recoverable-cut constraints belong to
     * Molt, not to a normal extraction. The caller supplies the actual target
     * and (where applicable) cache budgets separately.
     */
    internal fun inspectNormalContents(
        archive: File, isCancelled: () -> Boolean = { false }, password: CharArray? = null
    ): NormalArchiveContents? {
        // The ordinary extractor has no explicit cross-directory part map
        // and doesn't use Molt's PE overlay or classic split ZIP adapter.
        if (explicitVolumePaths != null || isMoltSfxName(archive.name)) return null
        return try {
            val selected = selectedArchive(archive)
            if (archiveAccess == null && selected != archive.absoluteFile) return null
            val check = { checkCancellation(isCancelled) }
            check()
            openArchive(selected, writable = false).use { pinned ->
                if (pinned.classicAccess != null) return null
                val id = pinned.identity()
                val packed = pinned.length
                val modified = pinned.sourceModifiedMillis()
                val src = cancellableReads(pinned, isCancelled)
                val kind = LowSpaceFormatDetector.detect(archive.name, src)
                validateSplitProfile(pinned, kind)
                val single = pinned.splitAccess == null
                if (!single && kind != LowSpaceFormatKind.ZIP && kind != LowSpaceFormatKind.SEVEN_Z) return null
                fun stored(layout: StoredArchive, scratchUnknown: Boolean = false): NormalArchiveContents =
                    NormalArchiveContents.from(layout.entries, packed, single, scratchUnknown, check,
                        StoredMember::relativePath, StoredMember::isDirectory, StoredMember::size)
                val contents = when (kind) {
                    LowSpaceFormatKind.ZIP -> {
                        val layout = LowSpaceZipFormat.parseForExtraction(src, limits)
                        // An ordinary detector need not agree on prepended/polyglot data.
                        if (layout.leadingBytes != 0L) return null
                        NormalArchiveContents.from(layout.physicalEntries, packed, single, false, check,
                            ZipEntryRecord::relativePath, ZipEntryRecord::isDirectory, ZipEntryRecord::uncompressedSize)
                    }
                    LowSpaceFormatKind.TAR -> stored(LowSpaceTarFormat.parse(src, limits))
                    LowSpaceFormatKind.RAR, LowSpaceFormatKind.SEVEN_Z -> withRecoveryPassword(password) { bytes ->
                        val layout = storedLayout(src, kind, password = bytes)
                        // Normal RAR5 may spool decoder scratch on another filesystem;
                        // its bounds/placement are not part of this output-tree quote.
                        stored(layout, scratchUnknown = kind == LowSpaceFormatKind.RAR && layout.rar5 &&
                            (layout.rarUserMetadata || layout.rarRecovery != null || layout.rarHidden != null ||
                                layout.entries.any { it.rar5Encoded || it.rarCopySource != null }))
                    }
                    LowSpaceFormatKind.UNKNOWN -> null
                    else -> {
                        // Rust interprets a bare compressor magic as a single stream unless
                        // the suffix names a TAR. Don't report a TAR tree for a renamed stream.
                        if (LowSpaceFormatDetector.detectFrom(archive.name, byteArrayOf()) != kind) return null
                        if (kind.standaloneFrame) {
                            MoltFrame.decode(kind, src, limits, isCancelled).use { stream ->
                                stored(storedLayout(src, kind, stream, archive.name))
                            }
                        } else {
                            // One forward pass, no output files, WAL, hashes of individual
                            // files, restart projections, or second decompression.
                            MoltTarInput.open(kind, src, limits, limits.maxTotalBytes, isCancelled).use { input ->
                                val layout = LowSpaceTarFormat.parse(input, limits)
                                input.finish().use { proof -> require(layout.archiveSize == proof.length) }
                                stored(layout)
                            }
                        }
                    }
                }
                check()
                requireUnchangedFile(selected, id, pinned, packed)
                if (modified != pinned.sourceModifiedMillis()) null else contents
            }
        } catch (e: java.util.concurrent.CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } catch (_: LinkageError) {
            null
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
            val outputDevice = requireReclaimVolume(archive, destDir)
            openArchive(selectedArchive(archive), writable = false).use { pinned ->
                val src = cancellableReads(pinned, isCancelled)
                kind = LowSpaceFormatDetector.detect(archive.name, src)
                validateSplitProfile(pinned, kind)
                checkCancellation(isCancelled)
                val selectedSfx = if (isMoltSfxName(archive.name)) {
                    if (archiveAccess != null) throw LowSpaceException(
                        LowSpaceFailure.IO_ERROR, "PE ZIP payload requires direct storage"
                    )
                    requireMoltSfxLayout(archive.name, kind, src, limits)
                } else null
                when (kind) {
                    LowSpaceFormatKind.ZIP -> inspectZip(archive, destDir, src, freeBytes, selectedSfx, pinned.classicAccess,
                        creditReclaim = pinned.splitAccess?.spansDevices != true && pinned.classicAccess?.spansDevices != true,
                        anchorForecast = pinned.splitAccess?.destinationReclaimForecast(outputDevice) { checkCancellation(isCancelled) }
                            ?: pinned.classicAccess?.destinationReclaimForecast(outputDevice) { checkCancellation(isCancelled) })
                    LowSpaceFormatKind.TAR, LowSpaceFormatKind.RAR, LowSpaceFormatKind.SEVEN_Z -> withRecoveryPassword(password) { pw ->
                        inspectStored(archive, destDir, src, freeBytes, kind, password = pw,
                            splitCapacity = pinned.splitAccess?.segmentCapacity, creditReclaim = pinned.splitAccess?.spansDevices != true,
                            anchorForecast = if (kind == LowSpaceFormatKind.RAR || kind == LowSpaceFormatKind.SEVEN_Z)
                                pinned.splitAccess?.destinationReclaimForecast(outputDevice) { checkCancellation(isCancelled) } else null,
                            checkCancelled = { checkCancellation(isCancelled) })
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
                        val ordinary = inspectStored(archive, destDir, src, freeBytes, kind, frame)
                        if (kind.standaloneFrame && archiveAccess == null &&
                            MoltPartialStream.eligible(frame, src, kind) &&
                            MoltPartialStream.denseSource(archive.canonicalFile,pinned.identity(),src.length) &&
                            Files.notExists(File(destDir.canonicalFile, archive.name.substringBeforeLast('.')).toPath(), LinkOption.NOFOLLOW_LINKS)) {
                            val low = minOf(ordinary.lowSpaceRequiredBytes, MoltPartialStream.estimate(frame, src.length, destDir.canonicalFile))
                            ordinary.copy(lowSpaceRequiredBytes=low, copyFallbackRequiredBytes=ordinary.copyFallbackRequiredBytes)
                        } else ordinary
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
                requiresPassword = kind in setOf(LowSpaceFormatKind.SEVEN_Z, LowSpaceFormatKind.RAR) &&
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

    /**
     * The first cut must leave a complete directory on the last disk without
     * growing any part. Project sizes from already validated central records,
     * so even a tiny last disk needs only one pass and one actual trailer.
     * Ordinary cuts retain the shorter scheduling and cancellation window.
     */
    private fun minimumClassicBatch(
        parsed: ParsedZip64, classic: MoltClassicZipAccess?, destination: File,
        checkCancelled: () -> Unit = {}
    ): Int {
        if (classic == null) return 0
        classic.requireJournalBudget(destination)
        if (!classic.hasSpannedDirectory) return 0
        val entries = parsed.physicalEntries
        var directory = parsed.cdSize
        val budget = LowSpaceZipJournal.AtomicOutputBudget()
        for (removed in 1..minOf(entries.size, LowSpaceZipJournal.MAX_ATOMIC_OUTPUTS)) {
            checkCancelled()
            val keep = entries.size - removed
            val entry = entries[keep]
            budget.add(entry.relativePath)
            directory -= entry.centralRecordLength
            val boundary = if (keep == 0) parsed.leadingBytes else entry.localOffset
            val size = parsed.projectedTrailerSize(keep, boundary, directory)
            if (size < parsed.archiveSize - boundary && classic.canPlace(boundary, Math.toIntExact(size))) {
                return removed
            }
        }
        throw LowSpaceException(LowSpaceFailure.MULTI_VOLUME,
            "Distributed classic ZIP directory cannot fit the final volume within the journal limits")
    }

    private fun inspectZip(
        archive: File, destDir: File, src: RandomAccessSource, freeBytes: Long, selectedSfx: ParsedZip64? = null,
        classic: MoltClassicZipAccess? = null,
        creditReclaim: Boolean = true,
        anchorForecast: MoltAnchorReclaimForecast? = null
    ): LowSpacePlan {
        val parsed = selectedSfx ?: LowSpaceZipFormat.parseForExtraction(src, limits)
        val outputUnit = if (creditReclaim) STORAGE_BLOCK else MoltPartialAllocation.forDirectory(destDir)
        LowSpaceZipFormat.requireUnsignedSfxPrefix(src, parsed.leadingBytes)
        // A distributed original directory can only enter the existing
        // one-final-window transaction if a bounded first batch can place
        // its reduced directory in the last volume without growth.
        var firstCutOutput = 0L
        var firstCutLargest = 0L
        val mandatory = minimumClassicBatch(parsed, classic, destDir)
        if (mandatory > 0) {
            // Unlike an ordinary sequential estimate, no source bytes can be
            // reclaimed until this whole first batch is durably published.
            for (entry in parsed.physicalEntries.takeLast(mandatory)) {
                if (entry.isDirectory) continue
                val rounded = blockBytes(entry.uncompressedSize, outputUnit)
                firstCutOutput = safeAdd(firstCutOutput, rounded)
                firstCutLargest = maxOf(firstCutLargest, rounded)
            }
        }
        if (mandatory > MoltBatchWindow.MAX_FILES) {
            val tickets = MoltStageLedger.ticketAllowance(archive, checkNotNull(classic).identity, destDir,
                parsed.physicalEntries.takeLast(mandatory).asSequence().filterNot { it.isDirectory }.map { it.relativePath },
                MoltPartialAllocation.forDirectory(journalDir))
            firstCutOutput = safeAdd(firstCutOutput, tickets)
        }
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
        val peak = ReversePeak(outputUnit)
        var retainedDirectory = if (anchorForecast == null) 0L else parsed.physicalEntries.sumOf { it.centralRecordLength.toLong() }
        val anchorPeak = AnchorPeak(parsed.archiveSize)
        for (index in parsed.physicalEntries.indices.reversed()) {
            val entry = parsed.physicalEntries[index]
            val reclaimed = if (creditReclaim) {
                entry.endOffset - entry.localOffset + entry.centralRecordLength
            } else if (anchorForecast != null) {
                retainedDirectory -= entry.centralRecordLength.toLong()
                val boundary = if (index == 0) parsed.leadingBytes else entry.localOffset
                val trailerBytes = parsed.projectedTrailerSize(index, boundary, retainedDirectory)
                val nextSize = Math.addExact(boundary, trailerBytes)
                val cumulative = if (classic == null) anchorForecast.raw(nextSize)
                    else anchorForecast.classic(boundary, trailerBytes)
                anchorPeak.advance(nextSize, cumulative)
            } else 0L
            peak.append(
                output = if (entry.isDirectory) 0L else entry.uncompressedSize,
                reclaimed = reclaimed
            )
        }
        val markedReserve = safeAdd(reserve, markerAllowance(parsed.physicalEntries.asSequence()
            .filterNot { it.isDirectory }.map { it.uncompressedSize }, maxOf(mandatory, MoltBatchWindow.MAX_FILES), outputUnit))
        val normalNeed = safeAdd(peak.outputBytes, markedReserve)
        val lowNeed = safeAdd(maxOf(peak.peakBytes, firstCutOutput), markedReserve)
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
            copyFallbackRequiredBytes = safeAdd(maxOf(peak.copyPeakBytes, safeAdd(firstCutOutput, firstCutLargest)), markedReserve),
            retainsArchiveMetadata = parsed.leadingBytes != 0L || parsed.archiveComment.isNotEmpty(),
            hasExecutablePrefix = parsed.leadingBytes != 0L
        )
    }

    private fun storedLayout(
        src: RandomAccessSource, kind: LowSpaceFormatKind, frame: MoltFrame? = null, archiveName: String = "",
        password: ByteArray? = null, splitCapacity: Long? = null,
        standaloneModifiedMillis: Long? = null,
        sevenZRestarts: Boolean = false, checkCancelled: () -> Unit = {}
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
                val file = StoredMember(name, false, 0, 0, frame.length, frame.length, modifiedMillis = standaloneModifiedMillis)
                return StoredArchive(listOf(file), src.length)
            }
            val tar = checkNotNull(frame.tarLayout)
            return StoredArchive(tar.entries, src.length, tarLabelPrefix = tar.tarLabelPrefix)
        }
        return when (kind) {
            LowSpaceFormatKind.TAR -> LowSpaceTarFormat.parse(src, limits)
            LowSpaceFormatKind.RAR -> if (splitCapacity != null) MoltRar5Volumes.parse(src, splitCapacity, limits)
                else LowSpaceRarFormat.parse(src, limits, password = password)
            LowSpaceFormatKind.SEVEN_Z -> LowSpaceSevenZ.parse(src, limits, password).let {
                if (sevenZRestarts) MoltSevenZLzma2Restart.project(src,
                    MoltSevenZBrotliRestart.project(src, it, limits, checkCancelled), limits, checkCancelled) else it
            }
            else -> throw LowSpaceException(LowSpaceFailure.BAD_FORMAT, "Unsupported stored archive")
        }
    }

    private fun inspectStored(
        archive: File, destDir: File, src: RandomAccessSource, freeBytes: Long, kind: LowSpaceFormatKind,
        frame: MoltFrame? = null,
        password: ByteArray? = null, splitCapacity: Long? = null,
        creditReclaim: Boolean = true,
        anchorForecast: MoltAnchorReclaimForecast? = null,
        checkCancelled: () -> Unit = {}
    ): LowSpacePlan {
        val parsed = storedLayout(src, kind, frame, archive.name, password, splitCapacity,
            sevenZRestarts = splitCapacity == null, checkCancelled = checkCancelled)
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
        val outputUnit = if (creditReclaim) STORAGE_BLOCK else MoltPartialAllocation.forDirectory(destDir)
        val peak = ReversePeak(outputUnit)
        val recoveryGroups = parsed.rarRecovery?.groups ?: parsed.rarLegacyRecovery?.groups
        if (frame != null && frame.frameCut(parsed.entries.size, parsed.archiveSize) != null) {
            // Each accepted frame restart retires a real compressed suffix.
            // This is a logical allocation estimate; live free-space checks
            // still gate every staging batch on the actual destination volume.
            var retained = parsed.entries.size
            var packedSize = parsed.archiveSize
            val markerBytes = checkNotNull(MoltFrame.trailer(kind)).size
            while (retained > 0) {
                val cut = frame.frameCut(retained, packedSize)
                val start = cut?.retained ?: 0
                val after = (cut?.boundary ?: 0L) + (cut?.marker?.size ?: markerBytes)
                val costs = parsed.entries.subList(start, retained)
                    .map { if (it.isDirectory) 0L else blockBytes(it.size, outputUnit) }
                val wal = projectedTarWal(cut)
                peak.append(costs.sum(), (packedSize - after).coerceAtLeast(0), costs.max(), temporary = wal)
                packedSize = after
                retained = start
            }
        } else if (kind == LowSpaceFormatKind.SEVEN_Z && !creditReclaim && anchorForecast != null) {
            projectMixedSevenZPeak(parsed.entries, anchorForecast, peak, outputUnit, checkCancelled)
        } else if (recoveryGroups != null) {
            for (group in recoveryGroups.asReversed()) {
                val costs = parsed.entries.subList(group.start, group.end)
                    .map { if (it.isDirectory) 0L else blockBytes(it.size, outputUnit) }
                peak.append(costs.sum(), if (creditReclaim) group.reclaimed else 0L, costs.max())
            }
        } else {
            val anchorPeak = AnchorPeak(parsed.archiveSize)
            for (index in parsed.entries.indices.reversed()) {
                val entry = parsed.entries[index]
                val reclaimed = if (creditReclaim && frame == null && entry.substream == 0) {
                    // A bridged LZMA2 cut writes verified decoded bytes back
                    // as a raw chunk. They are not usable free-space credit.
                    (entry.memberEndOffset - entry.memberStartOffset -
                        (entry.sevenZ?.lzma2Replay?.creditDeduction ?: 0)).coerceAtLeast(0L)
                } else if (!creditReclaim && anchorForecast != null && parsed.rarVolumeSet && frame == null && entry.substream == 0) {
                    val boundary = if (index == 0) parsed.rarEmptyBoundary else entry.memberStartOffset
                    val nextSize = Math.addExact(boundary, MoltRar5Volumes.endHeader.size.toLong())
                    anchorPeak.advance(nextSize, anchorForecast.raw(nextSize))
                } else 0L
                peak.append(
                    output = if (entry.isDirectory) 0L else entry.size,
                    reclaimed = reclaimed,
                    copyBytes = when {
                        frame != null -> largest
                        entry.substream == 0 -> entry.sevenZ?.sizes?.maxOrNull() ?: entry.size
                        else -> entry.size
                    }
                )
            }
        }
        val sizes = parsed.entries.asSequence().filterNot { it.isDirectory }.map { it.size }
        val marks = if (kind == LowSpaceFormatKind.SEVEN_Z && !creditReclaim && anchorForecast != null) {
            val count = sizes.count {
                anchorForecast.outputAllocation(it + MoltStageLedger.MARKER_BYTES, outputUnit) > anchorForecast.outputAllocation(it, outputUnit)
            }.coerceAtMost(LowSpaceZipJournal.MAX_ATOMIC_OUTPUTS)
            count * anchorForecast.outputAllocation(1L, outputUnit)
        } else markerAllowance(sizes, LowSpaceZipJournal.MAX_ATOMIC_OUTPUTS, outputUnit)
        val markedReserve = safeAdd(reserve, marks)
        val normalNeed = safeAdd(peak.outputBytes, markedReserve)
        val lowNeed = safeAdd(peak.peakBytes, markedReserve)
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
            requiresPassword = parsed.sevenZHeaderKdf != null || parsed.rarHidden != null || parsed.entries.any { it.encrypted },
            copyFallbackRequiredBytes = safeAdd(peak.copyPeakBytes, markedReserve),
            retainsArchiveMetadata = parsed.rarUserMetadata || parsed.tarLabelPrefix.isNotEmpty()
        )
    }

    /** No credit from the current staging batch, even if that batch contains
     * multiple folders. The actual window uses live free space and may be
     * smaller than these hard byte/file ceilings. An oversized solid folder
     * consumes its own batch; its output is never treated as a series of cuts. */
    private fun projectMixedSevenZPeak(
        entries: List<StoredMember>, forecast: MoltAnchorReclaimForecast, peak: ReversePeak, outputUnit: Long, checkCancelled: () -> Unit
    ) {
        val budget = LowSpaceSevenZ.indexBudget().toLong()
        var credited = 0L
        var end = entries.size
        while (end > 0) {
            checkCancelled()
            val first = end - entries[end - 1].substream - 1
            val group = entries.subList(first, end)
            var staged = group.sumOf { if (it.isDirectory) 0L else stagingBytes(it.size, outputUnit) }
            val cost = group.sumOf { if (it.isDirectory) 0L else forecast.outputAllocation(it.size, outputUnit) }
            var largest = group.maxOf { if (it.isDirectory) 0L else forecast.outputAllocation(it.size, outputUnit) }
            var prior = end
            while (prior < entries.size && prior - first < MoltBatchWindow.MAX_FILES) {
                val entry = entries[prior]
                val extra = if (entry.isDirectory) 0L else stagingBytes(entry.size, outputUnit)
                if (extra > MoltBatchWindow.MAX_BYTES - staged) break
                staged += extra
                largest = maxOf(largest, if (entry.isDirectory) 0L else forecast.outputAllocation(entry.size, outputUnit))
                prior++
            }
            // This member cannot still be in the current batch. If the bound
            // lands inside a folder, memberStartOffset is the whole folder's
            // start: the executor never splits that atomic group across cuts.
            if (prior < entries.size) {
                val cumulative = forecast.rawSevenZ(entries[prior].memberStartOffset, budget)
                if (cumulative > credited) {
                    // rawSevenZ may leave a non-aligned rewrite allowance.
                    // Keep the running counter in the same units as ReversePeak.
                    val delta = (cumulative - credited) / STORAGE_BLOCK * STORAGE_BLOCK
                    peak.credit(delta)
                    credited += delta
                }
            }
            peak.append(cost, reclaimed = 0L, copyBytes = largest)
            end = first
        }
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
            if (partialJournal.recognizes()) {
                if (archiveAccess != null || explicitVolumePaths != null) throw LowSpaceException(
                    LowSpaceFailure.SOURCE_CHANGED, "Partial stream recovery requires the original direct path")
                return partialEngine(onProgress,isCancelled).resume(partialJournal.read(), expectedArchive,
                    expectedDestination, expectedGeneration, expectedDirectIdentity)
            }
            journal.committedRecord()?.let { committed ->
                requireGeneration(committed.job, expectedGeneration)
                return resumeCommittedRemainder(committed, onProgress, isCancelled, password, expectedArchive, expectedDestination)
            }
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

    private fun resumeCommittedRemainder(
        record: LowSpaceZipJournal.Metadata,
        onProgress: (LowSpaceProgress) -> Unit,
        isCancelled: () -> Boolean,
        password: CharArray?,
        expectedArchive: File?,
        expectedDestination: File?
    ): LowSpaceRunResult {
        val job = record.job
        val archive = File(job.archivePath)
        val destination = File(job.destDir)
        fun report(phase: LowSpacePhase, size: Long = recordedArchiveSize(archive, job.sourceIdentity), reclaimed: Long = job.reclaimedBytes) =
            onProgress(LowSpaceProgress(phase = phase, filesDone = job.filesDone, filesTotal = job.filesTotal,
                bytesDone = job.bytesDone, currentArchiveSize = size, reclaimedBytes = reclaimed,
                availableBytes = queryFreeBytes(destination), bytesDoneExact = job.bytesDoneExact))
        return try {
            val missingCleanup = missingAuthorizedCleanup(record)
            exactRecoveryPaths(job, expectedArchive ?: archive, expectedDestination ?: destination,
                allowMissingSource = missingCleanup)
            report(LowSpacePhase.RECOVERING)
            checkCancellation(isCancelled)
            if (missingCleanup) {
                verifyMissingCleanup(archive, destination, record, isCancelled)
                observeCommittedOutputs(destination, checkNotNull(record.outputs))
                // The exact authorized final path is already absent. Do not
                // open/create or delete any other name on this path.
                archive.parentFile?.let(::fsyncDir)
                journal.finishCommittedJob(checkNotNull(job.journalGeneration))
                val reclaimed = Math.addExact(job.reclaimedBytes, record.newSize)
                report(LowSpacePhase.COMPLETED, size = 0, reclaimed = reclaimed)
                LowSpaceRunResult.Completed(job.filesDone, job.bytesDone, reclaimed, true, job.bytesDoneExact)
            } else {
                requireReclaimVolume(archive, destination, job.sourceIdentity, job.mappedOutputId)
                if (job.remainingEntries == 0) {
                    val empty = openArchive(archive, writable = false, recordedIdentity = job.sourceIdentity,
                        splitCapacity = record.split?.capacity,
                        classicRecovery = record.classicRecovery()).use { src ->
                        withRecoveryPassword(password) { pw ->
                            verifyCommittedRemainder(archive, destination, src, record, isCancelled, pw)
                        }
                    }
                    observeCommittedOutputs(destination, checkNotNull(record.outputs))
                    journal.clearCommittedAuxiliaries()
                    finishEmptyArchive(archive, empty, job.deleteEmptyZip, job.filesDone,
                        checkNotNull(job.sourceIdentity), job.bytesDone, job.reclaimedBytes, onProgress)
                } else runInternal(
                    archive = archive,
                    destDir = destination,
                    deleteEmptyZip = job.deleteEmptyZip,
                    password = password,
                    initialReclaimed = job.reclaimedBytes,
                    initialFilesDone = job.filesDone,
                    initialBytesDone = job.bytesDone,
                    initialBytesExact = job.bytesDoneExact,
                    initialFilesTotal = job.filesTotal,
                    onProgress = onProgress,
                    isCancelled = isCancelled,
                    continuation = record
                )
            }
        } catch (e: LowSpaceException) {
            if (e.failure == LowSpaceFailure.CANCELLED) {
                report(LowSpacePhase.PAUSED)
                LowSpaceRunResult.Paused(job.filesDone, job.filesTotal, job.reclaimedBytes)
            } else {
                report(LowSpacePhase.FAILED)
                LowSpaceRunResult.Failed(e.failure, e.message)
            }
        } catch (e: Exception) {
            report(LowSpacePhase.FAILED)
            LowSpaceRunResult.Failed(LowSpaceFailure.IO_ERROR, e.message)
        }
    }

    /**
     * A compact checkpoint never reconstructs a before-cut archive or
     * authorizes another truncate. It validates the exact committed trailer
     * directly from the pinned named source, plus its prefix/history,
     * retained format layout and last batch output digests. Subsequent cuts
     * still decode and verify their own source members before publication.
     */
    private fun verifyCommittedRemainder(
        archive: File,
        destDir: File,
        src: MutableSource,
        record: LowSpaceZipJournal.Metadata,
        isCancelled: () -> Boolean = { false },
        password: ByteArray? = null,
        verifyLayout: Boolean = true,
        verifyOutputs: Boolean = true
    ): ByteArray? {
        val job = record.job
        val sourceId = checkNotNull(job.sourceIdentity)
        val outputs = record.outputs ?: throw LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT, "Incomplete committed output proof")
        for (output in outputs) journal.requirePayloadPath(File(destDir, output.relativePath))
        if (job.recoveryStage != MoltRecoveryStage.COMMITTED_REMAINDER) {
            throw LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT, "Expected a committed remainder")
        }
        requireUnchangedFile(archive, sourceId, src, record.newSize)
        if ((record.split == null) != (src.splitAccess == null) ||
            record.split?.let { src.splitAccess?.state(it, record.oldSize, record.newSize) !=
                MoltSplitArchiveAccess.State.AFTER } == true
        ) throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Committed split geometry changed")
        if ((record.classic == null) != (src.classicAccess == null) ||
            record.classic?.let {
                src.classicAccess?.verifyEvidence(it, record.boundary, record.oldSize, record.newSize) {
                    checkCancellation(isCancelled)
                } != MoltClassicZipAccess.State.AFTER
            } == true
        ) throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Committed classic ZIP geometry changed")
        val reader = cancellableReads(src, isCancelled)
        val proofSource = object : MutableSource by src {
            override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) =
                reader.readFully(offset, buffer, dstOffset, count)
        }
        if (!prefixMatches(proofSource, record.prefix) ||
            hashSourceRange(proofSource, record.boundary, record.newSize, isCancelled = isCancelled) != record.newSha
        ) throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Committed archive trailer or header changed")
        verifyReplayHistory(proofSource, record.historySha, record.historyStart, record.boundary,
            record.historyHeaderBytes, job.remainingEntries, record.prefix, formatKind = job.formatKind)
        var empty: ByteArray? = null
        if (verifyLayout) {
            val count = if (job.remainingEntries == 0) {
                if (record.patchLen > 22 + 65_535) {
                    throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "Oversized empty archive trailer")
                }
                val marker = LowSpaceZipFormat.readBytes(proofSource, record.boundary, record.patchLen)
                if (!emptyRemainderMatches(proofSource, job.formatKind, record.boundary, marker, record.prefix, job.deleteEmptyZip,
                        password, record.split?.capacity)) {
                    throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "Committed empty archive trailer is invalid")
                }
                if (job.deleteEmptyZip && record.newSize in 1L..TAR_TRAILER_BYTES.toLong()) {
                    empty = LowSpaceZipFormat.readBytes(proofSource, 0, record.newSize.toInt())
                }
                0
            } else parseRecoveredArchive(proofSource, job.formatKind, archive.name, password = password,
                splitCapacity = record.split?.capacity)
            if (count != job.remainingEntries) {
                throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "Remaining archive entries do not match the committed record")
            }
        }
        if (verifyOutputs) verifyRecordedOutputs(destDir, archive, outputs, checkedOutputDevice(destDir, record.job.mappedOutputId, src.device), isCancelled, sourceId = sourceId)
        requireUnchangedFile(archive, sourceId, src, record.newSize)
        return empty
    }

    private fun missingAuthorizedCleanup(record: LowSpaceZipJournal.Metadata): Boolean =
        record.split == null && record.classic == null && record.cleanupAuthorized && record.job.remainingEntries == 0 && record.job.deleteEmptyZip && archiveAccess == null &&
            Files.notExists(File(record.job.archivePath).toPath(), LinkOption.NOFOLLOW_LINKS)

    private fun verifyMissingCleanup(
        archive: File, destDir: File, record: LowSpaceZipJournal.Metadata,
        isCancelled: () -> Boolean = { false }
    ) {
        val identity = checkNotNull(record.job.sourceIdentity)
        val sourceDevice = identity.takeIf { it.count { c -> c == ':' } == 1 }
            ?.substringBefore(':')?.toLongOrNull()
        if (!missingAuthorizedCleanup(record) || sourceDevice == null || !archive.isAbsolute) {
            throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Cannot prove authorized final cleanup")
        }
        requireDirectOutputVolume(destDir, sourceDevice)
        verifyRecordedOutputs(destDir, archive, checkNotNull(record.outputs), sourceDevice,
            isCancelled, sourceAbsent = true, sourceId = identity)
        if (!Files.notExists(archive.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "An archive now occupies the completed path")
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
        val priorFiles = intent.outputs?.let {
            (intent.filesDone - it.count { output -> !output.isDirectory }).coerceAtLeast(0)
        } ?: 0
        val priorBytes = intent.knownOutputBytes - intent.outputs.orEmpty().sumOf { it.length }
        val priorReclaimed = (intent.reclaimedBytes - (intent.oldSize - intent.newSize)).coerceAtLeast(0L)
        var committedRecovery = false
        fun report(phase: LowSpacePhase) {
            // Active intent totals describe the projected cut; do not count
            // irreversible reclamation until a committed state is published.
            // A directory sync/auxiliary cleanup failure can occur after the
            // committed handoff; recognize only its exact matching record.
            val committed = committedRecovery || runCatching {
                journal.committedRecord()?.job?.let { job ->
                    job.archivePath == intent.archivePath && job.destDir == intent.destDir && job.sourceIdentity == intent.sourceId &&
                        job.filesDone == intent.filesDone && job.filesTotal == intent.filesTotal &&
                        job.bytesDone == intent.knownOutputBytes && job.reclaimedBytes == intent.reclaimedBytes
                } == true
            }.getOrDefault(false)
            onProgress(LowSpaceProgress(
                phase = phase, filesDone = if (committed) intent.filesDone else priorFiles,
                filesTotal = intent.filesTotal, bytesDone = if (committed) intent.knownOutputBytes else priorBytes,
                currentArchiveSize = recordedArchiveSize(archive, intent.sourceId),
                reclaimedBytes = if (committed) intent.reclaimedBytes else priorReclaimed,
                availableBytes = queryFreeBytes(destDir), bytesDoneExact = intent.knownOutputBytesExact
            ))
        }
        report(LowSpacePhase.RECOVERING)
        return try {
            requireReclaimVolume(archive, destDir, intent.sourceId, intent.mappedOutputId)
            val recovered = withRecoveryCredentials(password) { chars, pw ->
                recoverIntent(archive, destDir, intent, isCancelled, pw, chars)
            }
            committedRecovery = true
            // Release active sidecars before returning or starting the next cut.
            intent.close()
            if (recovered.pausedAfterCommit) {
                report(LowSpacePhase.PAUSED)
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
                    initialBytesExact = intent.knownOutputBytesExact,
                    initialFilesTotal = intent.filesTotal,
                    onProgress = onProgress,
                    isCancelled = isCancelled,
                    continuation = journal.committedRecord()
                        ?: throw LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT, "Missing recovered checkpoint")
                )
            }
        } catch (e: LowSpaceException) {
            if (e.failure == LowSpaceFailure.CANCELLED) {
                report(LowSpacePhase.PAUSED)
                LowSpaceRunResult.Paused(if (committedRecovery) intent.filesDone else priorFiles,
                    intent.filesTotal, if (committedRecovery) intent.reclaimedBytes else priorReclaimed)
            } else {
                report(LowSpacePhase.FAILED)
                LowSpaceRunResult.Failed(e.failure, e.message)
            }
        } catch (e: Exception) {
            report(LowSpacePhase.FAILED)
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
                initialBytesExact = true,
                initialFilesTotal = -1,
                onProgress = onProgress,
                isCancelled = isCancelled
            )
        }
    }

    private inline fun runExclusive(block: () -> LowSpaceRunResult): LowSpaceRunResult = withWriterLock(
        { LowSpaceRunResult.Failed(LowSpaceFailure.JOB_PENDING, "An archive operation is already active") },
        {
            // Inaccessible recovery storage cannot prove that there is no
            // pending job. Preserve the existing recovery-refusal contract.
            val failure = if (runCatching { journal.hasPending() }.getOrDefault(true)) {
                LowSpaceFailure.JOB_PENDING
            } else LowSpaceFailure.IO_ERROR
            LowSpaceRunResult.Failed(failure, "Cannot verify Molt operation lock")
        },
        block
    )

    private inline fun <T> withWriterLock(onBusy: () -> T, onUnavailable: () -> T, block: () -> T): T {
        if (!tryAcquireExclusive()) return onBusy()
        return try {
            val lease = try {
                MoltJournalLock.tryAcquire(journalDir, write = true)
            } catch (_: Exception) {
                return onUnavailable()
            } ?: return onBusy()
            lease.use { block() }
        } finally {
            releaseExclusive()
        }
    }

    private inline fun <T> withStatusReadLock(onBusy: () -> T, onUnavailable: () -> T, block: () -> T): T {
        if (operationLock.isWriteLockedByCurrentThread || exclusiveClaim.get() ||
            !operationLock.readLock().tryLock()
        ) return onBusy()
        return try {
            val lease = try {
                MoltJournalLock.tryAcquire(journalDir, write = false)
            } catch (_: Exception) {
                return onUnavailable()
            } ?: return onBusy()
            lease.use { block() }
        } finally {
            operationLock.readLock().unlock()
        }
    }

    // Staging and SHRINKING notifications can get ahead of durable work. Terminal errors and
    // pauses report only cuts that completed, never counters from the current staging loop.
    private class CutProgress(var done: Int, var total: Int, var reclaimed: Long, var bytesDone: Long,
                              val bytesExact: Boolean) {
        var bytesTotal = 0L
        var mappedRoot: DirectSourceIdentity? = null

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
        initialBytesExact: Boolean,
        initialFilesTotal: Int,
        onProgress: (LowSpaceProgress) -> Unit,
        isCancelled: () -> Boolean,
        continuation: LowSpaceZipJournal.Metadata? = null
    ): LowSpaceRunResult {
        val checkpoint = CutProgress(initialFilesDone, initialFilesTotal, initialReclaimed, initialBytesDone, initialBytesExact)
        val progressSink: (LowSpaceProgress) -> Unit = if (initialBytesExact) onProgress else { step ->
            onProgress(step.copy(bytesTotal = 0L, bytesDoneExact = false))
        }
        fun report(phase: LowSpacePhase) = progressSink(
            LowSpaceProgress(
                phase = phase, filesDone = checkpoint.done, filesTotal = checkpoint.total.coerceAtLeast(0),
                bytesDone = checkpoint.bytesDone, bytesTotal = checkpoint.bytesTotal,
                currentArchiveSize = if (continuation == null) archiveSizeForProgress(archive) else recordedArchiveSize(archive, continuation.job.sourceIdentity),
                reclaimedBytes = checkpoint.reclaimed,
                availableBytes = queryFreeBytes(destDir)
            )
        )
        report(LowSpacePhase.SCANNING)
        val pwChars = password?.copyOf()
        val pwBytes = pwChars?.let { encodeUtf8Wiped(it) }

        return try {
            val outputDevice = requireReclaimVolume(archive, destDir, continuation?.job?.sourceIdentity, continuation?.job?.mappedOutputId)
            val archiveCanonical = selectedArchive(archive)
            // The selected source and destination have already passed the private
            // namespace guard. Recover abandoned, never-published temporary WAL
            // space under the same operation lock as all journal mutations.
            journal.clearUnusedTemporaryFiles()
            // Check the write capability before creating any output path.
            openArchive(archiveCanonical, writable = true, recordedIdentity = continuation?.job?.sourceIdentity,
                splitCapacity = continuation?.split?.capacity,
                classicRecovery = continuation?.classicRecovery()).use { src ->
                val kind = LowSpaceFormatDetector.detect(archiveCanonical.name, src)
                validateSplitProfile(src, kind)
                val deleteSource = deleteEmptyZip && src.splitAccess == null && src.classicAccess == null
                // Refuse arbitrary executables before creating destination paths.
                val selectedSfx = if (isMoltSfxName(archive.name) || isMoltSfxName(archiveCanonical.name)) {
                    if (archiveAccess != null) throw LowSpaceException(
                        LowSpaceFailure.IO_ERROR, "PE ZIP payload requires direct storage"
                    )
                    requireMoltSfxLayout(archiveCanonical.name, kind, cancellableReads(src, isCancelled), limits)
                } else null
                val destCanonical = destDir.canonicalFile
                if (continuation != null) {
                    val current = journal.committedRecord()
                        ?: throw LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT, "Missing committed continuation")
                    if (current.job.journalGeneration != continuation.job.journalGeneration ||
                        current.job.archivePath != archiveCanonical.path || current.job.destDir != destCanonical.path
                    ) throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Committed continuation changed")
                    // Validate the very descriptor used for the following
                    // extraction, not an earlier read-only open susceptible to
                    // path/inode replacement in between. No outputs yet exist
                    // from the new batch under this descriptor.
                    verifyCommittedRemainder(archiveCanonical, destCanonical, src, current, isCancelled, pwBytes)
                    observeCommittedOutputs(destCanonical, checkNotNull(current.outputs))
                    journal.clearCommittedAuxiliaries()
                    checkCancellation(isCancelled)
                }
                val createdDirs = generateSequence(destCanonical) { it.parentFile }
                    .takeWhile { !it.exists() }.toList()
                if (!destCanonical.exists() && !destCanonical.mkdirs() && !destCanonical.isDirectory) {
                    throw LowSpaceException(LowSpaceFailure.IO_ERROR, "Cannot create destination folder")
                }
                if (!destCanonical.isDirectory) {
                    throw LowSpaceException(LowSpaceFailure.OVERWRITE_CONFLICT, "Destination is not a directory")
                }
                requireDirectOutputVolume(destCanonical, outputDevice)
                if (outputDevice != src.device) {
                    val root = MoltSplitArchiveAccess.directoryIdentity(destCanonical)
                    if (root.device != outputDevice || mappedOutputRoot(src.identity(), root.toString()) != root ||
                        (continuation != null && continuation.job.mappedOutputId != root.toString())) differentVolume()
                    checkpoint.mappedRoot = root
                }
                createdDirs.forEach { it.parentFile?.let(::fsyncDir) }
                stageLedger.reclaim(stagingScope(archiveCanonical, destCanonical, src.identity()))
                when (kind) {
                    LowSpaceFormatKind.ZIP -> runZip(
                        archiveCanonical, destCanonical, src, deleteSource,
                        pwChars, pwBytes, checkpoint,
                        progressSink, isCancelled, selectedSfx
                    )
                    LowSpaceFormatKind.TAR, LowSpaceFormatKind.RAR, LowSpaceFormatKind.SEVEN_Z -> runStored(
                        kind, pwBytes,
                        archiveCanonical, destCanonical, src, deleteSource,
                        checkpoint,
                        progressSink, isCancelled
                    )
                    LowSpaceFormatKind.TAR_GZ,
                    LowSpaceFormatKind.TAR_BZ2,
                    LowSpaceFormatKind.TAR_XZ,
                    LowSpaceFormatKind.TAR_ZST,
                    LowSpaceFormatKind.GZIP, LowSpaceFormatKind.BZIP2, LowSpaceFormatKind.XZ,
                    LowSpaceFormatKind.ZSTD, LowSpaceFormatKind.LZ4,
                    LowSpaceFormatKind.TAR_LZ4 -> {
                        MoltFrame.open(
                            kind, src, limits, isCancelled = isCancelled
                        ).use { frame ->
                            val direct = (src as? PinnedSource)?.directAccess()
                            if (kind.standaloneFrame && continuation == null && direct != null &&
                                archiveAccess == null && MoltPartialStream.eligible(frame, src, kind) &&
                                MoltPartialStream.denseSource(archiveCanonical,src.identity(),src.length) &&
                                Files.notExists(File(destCanonical, archiveCanonical.name.substringBeforeLast('.')).toPath(), LinkOption.NOFOLLOW_LINKS) &&
                                queryFreeBytes(destCanonical) < inspectStored(archiveCanonical,destCanonical,src,
                                    queryFreeBytes(destCanonical),kind,frame).normalRequiredBytes &&
                                queryFreeBytes(destCanonical) >= MoltPartialStream.estimate(frame,src.length,destCanonical)) {
                                partialEngine(progressSink,isCancelled).start(direct,destCanonical,frame,deleteSource,kind)
                            } else runStored(
                                kind, null, archiveCanonical, destCanonical, src, deleteSource,
                                checkpoint, progressSink, isCancelled, frame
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
        isCancelled: () -> Boolean,
        selectedSfx: ParsedZip64? = null,
    ): LowSpaceRunResult {
        var filesDone = checkpoint.done
        var bytesExtractedTotal = checkpoint.bytesDone
        var reclaimed = checkpoint.reclaimed
        val sourceId = src.identity()
        val outputDevice = checkpoint.mappedRoot?.device ?: src.device
        val outputUnit = if (src.splitAccess?.spansDevices == true || src.classicAccess?.spansDevices == true)
            MoltPartialAllocation.forDirectory(destCanonical) else STORAGE_BLOCK
        var parsed = selectedSfx ?: LowSpaceZipFormat.parseForExtraction(cancellableReads(src, isCancelled), limits)
        LowSpaceZipFormat.requireUnsignedSfxPrefix(cancellableReads(src, isCancelled), parsed.leadingBytes)
        val mayDeleteEmpty = deleteEmptyZip && src.splitAccess == null && src.classicAccess == null &&
            parsed.leadingBytes == 0L && parsed.archiveComment.isEmpty()
        if (parsed.hasEncryptedEntries && (passwordChars == null || passwordChars.isEmpty())) {
            throw LowSpaceException(LowSpaceFailure.PASSWORD_REQUIRED, "Password required for encrypted ZIP")
        }
        val preflight = OutputPreflight(destCanonical, archiveCanonical, outputDevice, sourceId, isCancelled)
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
                if (!window.include(if (entry.isDirectory) 0L else stagingBytes(entry.uncompressedSize, outputUnit))) break
                batch += entry
            }

            val mandatory = minimumClassicBatch(parsed, src.classicAccess, destCanonical) {
                checkCancellation(isCancelled)
            }
            while (batch.size < mandatory) batch += parsed.physicalEntries[retained - batch.size - 1]
            if (src.classicAccess != null) {
                LowSpaceZipJournal.requireAtomicOutputBudget(batch.asSequence().map { it.relativePath })
            }

            // Expand batch until residual size is strictly smaller than current archive size (or retained hits 0).
            var newRetained = retained - batch.size
            var trailer = parsed.buildTrailerWindow(newRetained, src)
            var boundary = if (newRetained == 0) parsed.leadingBytes else parsed.physicalEntries[newRetained].localOffset
            var newSize = boundary + trailer.size
            while ((newSize >= oldSize || src.classicAccess?.canPlace(boundary, trailer.size) == false) &&
                newRetained > 0
            ) {
                if (batch.size >= MoltBatchWindow.MAX_FILES) {
                    trailer.close()
                    throw LowSpaceException(LowSpaceFailure.INSUFFICIENT_SPACE, "No bounded batch can shrink the ZIP and fit its final volume")
                }
                newRetained--
                val extra = parsed.physicalEntries[newRetained]
                batch += extra
                trailer.close()
                checkCancellation(isCancelled)
                trailer = parsed.buildTrailerWindow(newRetained, src)
                boundary = if (newRetained == 0) parsed.leadingBytes else parsed.physicalEntries[newRetained].localOffset
                newSize = boundary + trailer.size
            }

            if (newSize >= oldSize || src.classicAccess?.canPlace(boundary, trailer.size) == false) {
                trailer.close()
                throw LowSpaceException(LowSpaceFailure.INSUFFICIENT_SPACE, "No bounded batch can shrink the ZIP and fit its final volume")
            }
            val streamed = parsed.streamedCentralRecords || trailer !is HeapCutWindow
            if (!streamed) LowSpaceZipJournal.requireTrailerMemory(trailer.size, fresh = true)
            val snapshot = captureCutSource(src, boundary, newSize, oldSize, isCancelled)
            val splitCut = snapshot.split
            val classicCut = src.classicAccess?.captureCut(boundary, oldSize, trailer) { checkCancellation(isCancelled) }
            val replacementSha = trailer.digestHex(isCancelled)

            // Compare against the decoded source, not just a CRC field. This also allows a
            // matching AE-2 output (which has no plaintext CRC) to be reused after interruption.
            val evidence = LinkedHashMap<String, CutOutput>()
            val preVerifiedFiles = HashSet<String>()
            for (entry in batch) {
                if (entry.isDirectory) continue
                val target = resolveSafeChild(destCanonical, entry.relativePath)
                if (!target.exists()) continue
                if (!target.isFile || outputAliasesArchive(target, archiveCanonical, sourceId) ||
                    target.length() != entry.uncompressedSize
                ) {
                    throw LowSpaceException(LowSpaceFailure.OVERWRITE_CONFLICT, "File already exists: ${entry.relativePath}")
                }
                val digest = decodeZipEntry(src, entry, passwordChars, passwordBytes, isCancelled, sink = null)
                if (digest != hashFile(target, entry.uncompressedSize, isCancelled, syncIfDigest = digest)) {
                    throw LowSpaceException(LowSpaceFailure.OVERWRITE_CONFLICT, "File already exists: ${entry.relativePath}")
                }
                evidence[entry.relativePath] = CutOutput(entry.relativePath, false, entry.uncompressedSize, digest)
                preVerifiedFiles += entry.relativePath
            }

            val bytesToStage = batch.sumOf {
                if (it.isDirectory || it.relativePath in preVerifiedFiles) 0L else stagingBytes(it.uncompressedSize, outputUnit)
            }
            if (mandatory > MoltBatchWindow.MAX_FILES) {
                val tickets = MoltStageLedger.ticketAllowance(archiveCanonical, sourceId, destCanonical,
                    batch.asSequence().filterNot { it.isDirectory || it.relativePath in preVerifiedFiles }.map { it.relativePath },
                    MoltPartialAllocation.forDirectory(journalDir))
                // The journal may share the destination filesystem. Never count
                // output bytes or the current source suffix as available twice.
                if (safeAdd(bytesToStage, tickets) > window.available ||
                    queryFreeBytes(journalDir) < safeAdd(tickets, reserve)) {
                    throw LowSpaceException(LowSpaceFailure.INSUFFICIENT_SPACE, "Not enough space for ZIP staging tickets")
                }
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
            val stageScope = stagingScope(archiveCanonical, destCanonical, sourceId)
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
                            requireDirectOutputVolume(dir, outputDevice)
                            dir.parentFile?.let { dirtyDirs.add(it) }
                            evidence[entry.relativePath] = CutOutput(entry.relativePath, true, 0, "")
                        }
                        continue
                    }
                    val target = resolveSafeChild(destCanonical, entry.relativePath)
                    if (entry.relativePath !in preVerifiedFiles) {
                        val parent = target.parentFile
                            ?: throw LowSpaceException(LowSpaceFailure.UNSAFE_DESTINATION, "Missing parent dir")
                        if (!parent.exists() && !parent.mkdirs()) {
                            throw LowSpaceException(LowSpaceFailure.IO_ERROR, "Cannot create parent dir")
                        }
                        requireDirectOutputVolume(parent, outputDevice)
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
                        if (queryFreeBytes(destCanonical) < safeAdd(reserve, stagingBytes(entry.uncompressedSize, outputUnit))) {
                            throw LowSpaceException(LowSpaceFailure.INSUFFICIENT_SPACE, "Not enough ZIP staging space")
                        }
                        staged[index] = extractSingleZipEntry(
                            src = reader,
                            entry = entry,
                            target = resolveSafeChild(destCanonical, entry.relativePath),
                            destRoot = destCanonical,
                            stageScope = stageScope,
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
                                    currentArchiveSize = oldSize,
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
                            currentArchiveSize = oldSize,
                            reclaimedBytes = reclaimed,
                            availableBytes = freeNow
                        )
                    )
                }

                // Pause at a safe batch boundary. Once publishing begins, complete the current
                // verified cut rather than leaving an unrecorded subset because of a Pause tap.
                checkCancellation(isCancelled)
                if (src.splitAccess != null || src.classicAccess != null)
                    requireUnchangedFile(archiveCanonical, sourceId, src, oldSize)
                for (staged in pendingMoves) publishWithoutReplacing(staged, destCanonical, reserve, outputDevice, outputUnit)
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
                    mappedOutputId = checkpoint.mappedRoot?.toString(),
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
                    cumulativeOutputBytesExact = checkpoint.bytesExact,
                    patch = byteArrayOf(),
                    oldPatch = byteArrayOf(),
                    windows = MoltJournalWindows(trailer, oldPatch),
                    split = splitCut,
                    classic = classicCut,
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
                val activeGeneration = intent.use {
                    requireUnchangedFile(archiveCanonical, sourceId, src, oldSize)
                    if (parsed.leadingBytes == 0L && !streamed && classicCut == null) {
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
                    generation
                }
                checkpoint.commit(filesDone, bytesExtractedTotal, reclaimedNow)
                checkpointCommittedCutOrPause(activeGeneration, intent, isCancelled)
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
        val outputDevice = checkpoint.mappedRoot?.device ?: src.device
        val outputUnit = if (src.splitAccess?.spansDevices == true || src.classicAccess?.spansDevices == true)
            MoltPartialAllocation.forDirectory(destCanonical) else STORAGE_BLOCK
        var parsedSize = src.length
        // Standalone formats do not expose a common internal timestamp. The
        // original source descriptor's filesystem time is optional metadata,
        // captured before publication or any destructive cut. Existing verified
        // outputs are reused and never retimestamped during redo.
        val sourceTime = if (kind.standaloneFrame) src.sourceModifiedMillis() else null
        val parsed = storedLayout(cancellableReads(src, isCancelled), kind, frame, archiveCanonical.name, password,
            src.splitAccess?.segmentCapacity, standaloneModifiedMillis = sourceTime,
            sevenZRestarts = src.splitAccess == null, checkCancelled = { checkCancellation(isCancelled) })
        requireUnchangedFile(archiveCanonical, sourceId, src, parsedSize)
        var sevenZProof = parsed.sevenZIndexProof
        var retainedHeaderKdf = parsed.sevenZHeaderKdf
        var expectedBrotliSha = if (kind == LowSpaceFormatKind.SEVEN_Z) {
            MoltSevenZBrotliRestart.bindSource(src, parsed) { checkCancellation(isCancelled) }
        } else null
        var hiddenRarProof = parsed.rarHidden?.proof
        sevenZProof?.let { verifySevenZIndex(src, it, isCancelled) }
        hiddenRarProof?.verify(src) { checkCancellation(isCancelled) }
        // Bind the ciphertext before global password/payload preflight. A
        // same-length writer must not have its changed retained data adopted
        // as the first cut's baseline after that authentication pass.
        var expectedHiddenRarSha = if (parsed.rarHidden != null) {
            hashSourceRange(src, 0, parsedSize, isCancelled = isCancelled)
        } else null
        var emptyRemainder: ByteArray? = null
        val payload = src
        val preflight = OutputPreflight(destCanonical, archiveCanonical, outputDevice, sourceId, isCancelled)
        val streamedGroups = java.util.IdentityHashMap<SevenZFolder, List<StoredMember>>()
        val checkCancelled = { checkCancellation(isCancelled) }
        if (kind == LowSpaceFormatKind.SEVEN_Z) LowSpaceSevenZ.verifyPackedCrcs(payload, parsed.entries, checkCancelled)
        val verifiedCopySources = HashSet<Long>()
        var preflightAt = 0
        while (preflightAt < parsed.entries.size) {
            checkCancelled()
            val entry = parsed.entries[preflightAt]
            val folder = entry.sevenZ
            entry.rarCopySource?.let { target ->
                if (entry.encrypted || verifiedCopySources.add(target.memberStartOffset)) {
                    readMember(src, entry, password, decoder, ByteArray(IO_BUFFER_SIZE), isCancelled) { _, _, _ -> }
                }
            }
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
                if (entry.encrypted && entry.rarCopySource == null) {
                    if (entry.rarStoredParts != null) {
                        readMember(src, entry, password, decoder, ByteArray(IO_BUFFER_SIZE), isCancelled) { _, _, _ -> }
                    } else if (LowSpaceRarFormat.needsSeekableStream(entry)) {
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
        parsed.rarQuickOpen?.takeIf { parsed.rarRecovery == null }?.let { quick ->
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
                mappedOutputId = checkpoint.mappedRoot?.toString(),
                archivePath = archiveCanonical.absolutePath, destDir = destCanonical.absolutePath, sourceId = sourceId,
                deleteEmptyZip = deleteEmptyZip && archiveAccess == null && !parsed.rarUserMetadata,
                boundary = boundary, oldSize = parsedSize, newSize = newSize,
                oldFileSha = snapshot.oldPatchSha, newFileSha = sha256Hex(trailer), suffixSha = snapshot.suffixSha,
                remainingEntries = retained, filesDone = filesDone, filesTotal = totalFiles, reclaimedBytes = nextReclaimed,
                cumulativeOutputBytes = bytesExtractedTotal,
                cumulativeOutputBytesExact = checkpoint.bytesExact,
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
            val activeGeneration = journal.saveIntent(intent)
            applyCut(src, intent, fresh = true)
            checkpoint.commit(filesDone, bytesExtractedTotal, nextReclaimed)
            checkpointCommittedCutOrPause(activeGeneration, intent, isCancelled)
            reclaimed = nextReclaimed
            parsedSize = newSize
        }
        val inBuf = ByteArray(IO_BUFFER_SIZE)
        val recoveryGroups = parsed.rarRecovery?.groups ?: parsed.rarLegacyRecovery?.groups
        var activeFrame = frame

        while (retained > 0) {
            val frame = activeFrame
            checkCancellation(isCancelled)
            val freeNow = queryFreeBytes(destCanonical)
            val oldSize = parsedSize
            requireUnchangedFile(archiveCanonical, sourceId, src, oldSize)
            val frameCut = frame?.frameCut(retained, oldSize)
            val wal = projectedTarWal(frameCut)
            val reserve = safeAdd(computeReserveBytes(0L, oldSize), wal)
            val window = MoltBatchWindow(freeNow, reserve)
            val batch = ArrayList<StoredMember>()
            var end = retained
            if (frame != null) {
                // Stateful frames remain indivisible. A proved independent
                // frame restart may retire only the complete TAR-record suffix.
                // Replay always consumes logical TAR bytes in physical order.
                batch.addAll(parsed.entries.subList(frameCut?.retained ?: 0, retained))
                end = 0
            }
            while (end > 0) {
                // Never reclaim a fraction of a solid folder, even at the batch size limit.
                val recoveryGroup = recoveryGroups?.firstOrNull { it.end == end }
                val count = if (recoveryGroups != null) {
                    val group = recoveryGroup ?: throw LowSpaceException(LowSpaceFailure.BAD_FORMAT, "Missing RAR recovery cut boundary")
                    group.end - group.start
                } else parsed.entries[end - 1].substream + 1
                if (count == 1) {
                    val entry = parsed.entries[end - 1]
                    if (!window.include(if (entry.isDirectory) 0L else stagingBytes(entry.size, outputUnit))) break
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
                    val costs = group.map { if (it.isDirectory) 0L else stagingBytes(it.size, outputUnit) }
                    if (!window.include(costs.sum(), count, costs.max())) break
                    batch.addAll(group.asReversed())
                }
                end -= count
            }
            val newRetained = retained - batch.size
            val rar = kind == LowSpaceFormatKind.RAR
            val sevenZ = kind == LowSpaceFormatKind.SEVEN_Z
            val boundary = when {
                frame != null -> frameCut?.boundary ?: 0L
                sevenZ -> batch.last().memberStartOffset
                newRetained > 0 -> batch.last().memberStartOffset
                rar -> parsed.rarEmptyBoundary
                kind == LowSpaceFormatKind.TAR -> parsed.tarLabelPrefix.size.toLong()
                else -> 0L
            }
            val sevenZTrailer = if (sevenZ) LowSpaceSevenZ.trailer(
                parsed.entries.subList(0, newRetained), boundary, retainedHeaderKdf, password, checkCancelled,
                maxPlainBytes = oldSize - boundary - 1L
            ) else null
            val recoveryCut = parsed.rarRecovery?.let { recovery ->
                LowSpaceRar5.recoveryCut(cancellableReads(src, isCancelled), boundary, recovery.percent, checkCancelled)
            }
            val protectedRarTrailer = parsed.rarHidden?.trailer(password, checkCancelled)
            val legacyRecoveryTrailer = parsed.rarLegacyRecovery?.let { recovery ->
                LowSpaceLegacyRarRecovery.trailer(cancellableReads(src,isCancelled),boundary,recovery,checkCancelled)
            }
            val hasRecoveryCut = recoveryCut != null || legacyRecoveryTrailer != null
            val trailer = when {
                protectedRarTrailer != null -> protectedRarTrailer
                recoveryCut != null -> recoveryCut.trailer
                legacyRecoveryTrailer != null -> legacyRecoveryTrailer
                frame != null -> frameCut?.marker ?: frame.replacementTrailer ?: checkNotNull(MoltFrame.trailer(kind))
                sevenZTrailer != null -> sevenZTrailer.bytes
                parsed.rarVolumeSet -> MoltRar5Volumes.endHeader
                parsed.rar5 -> LowSpaceRar5.endHeader
                rar -> LowSpaceRarFormat.endHeader
                else -> ByteArray(TAR_TRAILER_BYTES)
            }
            val newSize = boundary + trailer.size
            if (newSize >= oldSize) {
                throw LowSpaceException(LowSpaceFailure.BAD_FORMAT, "$kind tail has no complete member to reclaim")
            }
            val frameHeader = frameCut?.prefix ?: byteArrayOf()
            val oldPrefix = recoveryCut?.original ?:
                if (frameHeader.isNotEmpty()) LowSpaceZipFormat.readBytes(src, 0, frameHeader.size)
                else if (sevenZ) LowSpaceZipFormat.readBytes(src, 0, LowSpaceSevenZ.PREFIX_SIZE)
                else if (kind == LowSpaceFormatKind.TAR) parsed.tarLabelPrefix else byteArrayOf()
            if (kind == LowSpaceFormatKind.TAR && parsed.tarLabelPrefix.isNotEmpty() && !prefixMatches(src, parsed.tarLabelPrefix)) {
                throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "TAR volume label changed")
            }
            if ((hasRecoveryCut || wal > 0L) &&
                queryFreeBytes(journalDir) < maxOf(wal, 2L * trailer.size) + MIN_RESERVE_BYTES) {
                throw LowSpaceException(LowSpaceFailure.INSUFFICIENT_SPACE, "Not enough space to journal the replacement recovery record")
            }
            // A file-copy reference depends on the earlier original packed
            // bytes, not on a potentially mutable destination file. Commit
            // that retained range in the same durable history proof as
            // dictionary replay before publishing/truncating its dependent.
            val replayStart = batch.asSequence().mapNotNull {
                if (it.rarReplayIndex >= 0) it.rarReplayStart else it.rarCopySource?.memberStartOffset
            }.minOrNull()
            // Even for an independent member, bind the optional prefix metadata
            // before a final cut that will leave a metadata-only archive.
            val minimalRarPrefix = if (parsed.rar5) LowSpaceRar5.PREFIX_SIZE else LowSpaceRarFormat.PREFIX_SIZE
            val bindMetadata = rar && !parsed.rarVolumeSet && parsed.rarEmptyBoundary > minimalRarPrefix && newRetained == 0
            val historyHeaderBytes = if (parsed.rarHidden == null && (hasRecoveryCut || replayStart != null || bindMetadata)) {
                (if (parsed.rar5) LowSpaceRar5.PREFIX_SIZE else LowSpaceRarFormat.PREFIX_SIZE).toInt()
            } else 0
            val historyStart = when {
                parsed.rarHidden != null -> 0L
                recoveryCut != null -> LowSpaceRar5.PREFIX_SIZE
                legacyRecoveryTrailer != null -> LowSpaceRarFormat.PREFIX_SIZE
                replayStart != null -> minOf(replayStart, boundary)
                bindMetadata -> boundary
                else -> 0L
            }
            LowSpaceZipJournal.requireTrailerMemory(trailer.size, fresh = true)
            // Bind 7z metadata before the destructive-source snapshot.
            sevenZProof?.let { verifySevenZIndex(src, it, isCancelled) }
            hiddenRarProof?.verify(src, checkCancelled)
            val hiddenSnapshot = expectedHiddenRarSha?.let {
                captureHiddenCutSource(src, boundary, newSize, oldSize, trailer, it, isCancelled)
            }
            // The durable v4 full-prefix digest also binds every retained
            // compressed byte for independently framed TAR cuts. This scan
            // proves complete old-source equality against decoded preflight.
            val framedSnapshot = if (frameCut != null) captureHiddenCutSource(
                src, boundary, newSize, oldSize, trailer, checkNotNull(frame).packedDigest, isCancelled, frameHeader
            ) else null
            val brotliSnapshot = expectedBrotliSha?.let {
                captureSevenZRestartSource(src, boundary, newSize, oldSize, newRetained,
                    checkNotNull(sevenZTrailer), it, isCancelled)
            }
            val snapshot = if (brotliSnapshot != null) {
                brotliSnapshot.snapshot
            } else if (framedSnapshot != null) {
                framedSnapshot.snapshot
            } else if (hiddenSnapshot != null) {
                // Existing bounded WAL commits every retained ciphertext byte.
                // The whole-source equality comes from the exact same reads
                // that compute its durable prefix/old-window/suffix digests.
                hiddenSnapshot.snapshot
            } else if (hasRecoveryCut) {
                // RR parity protects the entire remaining prefix, including all
                // packed data and any relocated locator, not only the headers.
                val projectedPrefix = recoveryCut?.let {
                    TrailerView(src, 0, byteArrayOf(), oldSize, it.replacement)
                } ?: src
                captureCutSource(src, boundary, newSize, oldSize, isCancelled).copy(
                    historySha = hashRarRecoveryPrefix(projectedPrefix, boundary, newRetained, isCancelled,
                        legacy = legacyRecoveryTrailer != null)
                )
            } else captureCutSource(src, boundary, newSize, oldSize, isCancelled,
                historyStart = historyStart, historyHeaderBytes = historyHeaderBytes, historyCount = newRetained)
            val splitCut = snapshot.split
            val dirtyDirs = LinkedHashSet<File>()
            val pendingMoves = ArrayList<StagedOutput>(batch.size)
            val stageScope = stagingScope(archiveCanonical, destCanonical, sourceId)
            val stageNeeded = batch.fold(0L) { total, entry ->
                if (entry.isDirectory || resolveSafeChild(destCanonical, entry.relativePath).exists()) total
                else safeAdd(total, stagingBytes(entry.size, outputUnit))
            }
            if (stageNeeded > window.available) throw LowSpaceException(
                LowSpaceFailure.INSUFFICIENT_SPACE, "Not enough space for the complete marked staging batch"
            )
            val evidence = LinkedHashMap<String, CutOutput>()

            // A streaming solid folder is one cut, but its output need not be
            // held in RAM, spooled twice, or re-decoded once per member.
            fun stageSevenZMembers(members: List<StoredMember>) {
                val targets = members.associateWith { member ->
                    val target = resolveSafeChild(destCanonical, member.relativePath)
                    if (target.exists() && (!target.isFile || target.length() != member.size ||
                            outputAliasesArchive(target, archiveCanonical, sourceId))) {
                        throw LowSpaceException(LowSpaceFailure.OVERWRITE_CONFLICT, "File already exists: ${member.relativePath}")
                    }
                    target
                }
                val needed = targets.entries.filter { !it.value.exists() }
                    .fold(reserve) { sum, (member, _) -> safeAdd(sum, stagingBytes(member.size, outputUnit)) }
                if (queryFreeBytes(destCanonical) < needed) {
                    throw LowSpaceException(LowSpaceFailure.INSUFFICIENT_SPACE, "Not enough space for complete 7z folder")
                }

                var digest = sha256Digest()
                var temporary: MoltStageLedger.Created? = null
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
                                requireDirectOutputVolume(parent, outputDevice)
                                if (queryFreeBytes(destCanonical) < safeAdd(reserve, stagingBytes(member.size, outputUnit))) {
                                    throw LowSpaceException(LowSpaceFailure.INSUFFICIENT_SPACE, "Not enough space for ${member.relativePath}")
                                }
                                val staged = stageLedger.create(stageScope, target, member.size)
                                temporary = staged
                                output = Channels.newOutputStream(staged.channel)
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
                                staged.channel.use { channel ->
                                    checkNotNull(output).flush()
                                    if (offset != member.size || channel.position() != member.size) throw LowSpaceException(
                                        LowSpaceFailure.VERIFY_FAILED, "7z staged payload length changed"
                                    )
                                    channel.force(true)
                                }
                                output = null
                                pendingMoves += StagedOutput(staged.file, target, proof, member.modifiedMillis, staged.ticket)
                                temporary = null
                            } else {
                                if (!target.isFile || outputAliasesArchive(target, archiveCanonical, sourceId) ||
                                    target.length() != member.size ||
                                    hashFile(target, member.size, isCancelled, syncIfDigest = proof.digest) != proof.digest
                                ) {
                                    throw LowSpaceException(LowSpaceFailure.OVERWRITE_CONFLICT, "File already exists: ${member.relativePath}")
                                }
                            }
                            evidence[member.relativePath] = proof
                            dirtyDirs.add(checkNotNull(target.parentFile))
                            filesDone++
                            bytesExtractedTotal += member.size
                        })
                } finally {
                    temporary?.let { staged ->
                        bestEffort { staged.channel.close() }
                        bestEffort { stageLedger.abort(staged.ticket) }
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
                            requireDirectOutputVolume(dir, outputDevice)
                            dir.parentFile?.let { dirtyDirs.add(it) }
                            evidence[entry.relativePath] = CutOutput(entry.relativePath, true, 0, "")
                        }
                        continue
                    }
                    val target = resolveSafeChild(destCanonical, entry.relativePath)
                    if (target.exists()) {
                        if (!target.isFile || outputAliasesArchive(target, archiveCanonical, sourceId) ||
                            target.length() != entry.size
                        ) {
                            throw LowSpaceException(LowSpaceFailure.OVERWRITE_CONFLICT, "File already exists: ${entry.relativePath}")
                        }
                        val digest = frame?.memberDigest(entry) ?: hashMember(payload, entry, password, decoder, isCancelled)
                        if (hashFile(target, entry.size, isCancelled, syncIfDigest = digest) != digest) {
                            throw LowSpaceException(LowSpaceFailure.OVERWRITE_CONFLICT, "File already exists: ${entry.relativePath}")
                        }
                        evidence[entry.relativePath] = CutOutput(entry.relativePath, false, entry.size, digest)
                        filesDone++
                        bytesExtractedTotal += entry.size
                        dirtyDirs.add(checkNotNull(target.parentFile))
                        continue
                    }
                    val parent = target.parentFile
                        ?: throw LowSpaceException(LowSpaceFailure.UNSAFE_DESTINATION, "Missing parent dir")
                    if (!parent.exists() && !parent.mkdirs()) {
                        throw LowSpaceException(LowSpaceFailure.IO_ERROR, "Cannot create parent dir")
                    }
                    requireDirectOutputVolume(parent, outputDevice)
                    if (queryFreeBytes(destCanonical) < safeAdd(reserve, stagingBytes(entry.size, outputUnit))) {
                        throw LowSpaceException(LowSpaceFailure.INSUFFICIENT_SPACE, "Not enough space for ${entry.relativePath}")
                    }
                    val created = stageLedger.create(stageScope, target, entry.size)
                    val tmpFile = created.file
                    val stagedChannel = created.channel
                    try {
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
                            if (kind.standaloneFrame) {
                                // The first pass established exact logical length. A changed
                                // stream must never write through the durable EOF marker.
                                MoltFrame.decode(kind, src, limits, isCancelled = isCancelled,
                                    consume = { bytes, start, count ->
                                        if (count.toLong() > entry.size - offset) throw LowSpaceException(
                                            LowSpaceFailure.SOURCE_CHANGED, "Compressed stream length changed during replay"
                                        )
                                        writePayload(bytes, start, count)
                                    }).use { checkNotNull(frame).verifyReplay(it) }
                            } else if (entry.tarSparse != null) {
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
                                // The ownership marker already extends the sparse
                                // file beyond payload EOF. Logical bytes/position
                                // verify a trailing hole without touching the marker.
                                if (offset != entry.size || channel.position() != entry.size) {
                                    throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "Sparse TAR staged length mismatch")
                                }
                            } else {
                                readMember(replay ?: payload, entry, password, decoder, inBuf, isCancelled, writePayload)
                            }
                            out.flush()
                            if (offset != entry.size || channel.position() != entry.size) throw LowSpaceException(
                                LowSpaceFailure.VERIFY_FAILED, "Stored staged payload length mismatch"
                            )
                            channel.force(true)
                        }
                        val output = CutOutput(entry.relativePath, false, entry.size, digest.digest().toHex())
                        if (frame != null && output.digest != frame.memberDigest(entry)) {
                            throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Compressed stream member changed: ${entry.relativePath}")
                        }
                        pendingMoves += StagedOutput(tmpFile, target, output, entry.modifiedMillis, created.ticket)
                        evidence[entry.relativePath] = output
                        dirtyDirs.add(parent)
                    } catch (e: Throwable) {
                        bestEffort { stagedChannel.close() }
                        bestEffort { stageLedger.abort(created.ticket) }
                        throw e
                    }
                    filesDone++
                    bytesExtractedTotal += entry.size
                }

                // Drain even skipped/already-present members, and verify all frame
                // checksums and the first pass's compressed/decoded byte identity.
                replay?.finish()?.use { checkNotNull(frame).verifyReplay(it) }
                checkCancellation(isCancelled)
                for (staged in pendingMoves) publishWithoutReplacing(staged, destCanonical, reserve, outputDevice, outputUnit)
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
                    mappedOutputId = checkpoint.mappedRoot?.toString(),
                    archivePath = archiveCanonical.absolutePath,
                    destDir = destCanonical.absolutePath,
                    sourceId = sourceId,
                    // The retained prefix is the user's only copy of an archive comment or metadata.
                    deleteEmptyZip = deleteEmptyZip && archiveAccess == null && src.splitAccess == null &&
                        !parsed.rarUserMetadata && parsed.tarLabelPrefix.isEmpty(),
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
                    cumulativeOutputBytesExact = checkpoint.bytesExact,
                    patch = trailer,
                    oldPatch = oldPatch,
                    formatKind = kind,
                    outputs = evidence.values.toList(),
                    prefix = recoveryCut?.replacement ?: sevenZTrailer?.prefix ?:
                        if (kind == LowSpaceFormatKind.TAR) parsed.tarLabelPrefix else frameHeader,
                    oldPrefix = oldPrefix,
                    historySha = snapshot.historySha,
                    historyStart = historyStart,
                    historyHeaderBytes = historyHeaderBytes,
                    split = splitCut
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
                if (parsed.rarVolumeSet || parsed.rarHidden != null || hasRecoveryCut || sevenZ || frame != null ||
                    parsed.tarLabelPrefix.isNotEmpty() || (rar && newRetained == 0)) {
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
                hiddenRarProof?.verify(src) {}
                emptyRemainder = plannedEmptyRemainder(src, intent)
                val activeGeneration = journal.saveIntent(intent)
                applyCut(src, intent, fresh = true)
                if (sevenZTrailer != null) {
                    sevenZProof = sevenZTrailer.proof(boundary)
                    if (brotliSnapshot != null) expectedBrotliSha = brotliSnapshot.nextSha
                    if (newRetained > 0) retainedHeaderKdf = retainedHeaderKdf?.coerceAtLeast(19)
                }
                if (protectedRarTrailer != null) {
                    hiddenRarProof = hiddenRarProof?.afterCut(boundary, protectedRarTrailer)
                    expectedHiddenRarSha = checkNotNull(hiddenSnapshot).nextSha
                }
                checkpoint.commit(filesDone, bytesExtractedTotal, reclaimedNow)
                checkpointCommittedCutOrPause(activeGeneration, intent, isCancelled)
                reclaimed = reclaimedNow
                parsedSize = newSize
                if (frameCut != null) {
                    // The next batch is based only on the authenticated valid
                    // compressed remainder, never on stale source offsets.
                    val next = MoltFrame.open(kind, src, limits, isCancelled)
                    if (next.packedDigest != checkNotNull(framedSnapshot).nextSha ||
                        next.tarLayout?.entries?.size != newRetained) {
                        throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Compressed TAR remainder changed")
                    }
                    activeFrame = next
                }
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
    private fun emptyRemainderMatches(
        source: RandomAccessSource, kind: LowSpaceFormatKind, boundary: Long,
        marker: ByteArray, prefix: ByteArray, deleteEmptyZip: Boolean, password: ByteArray? = null,
        splitCapacity: Long? = null
    ): Boolean = when (kind) {
        LowSpaceFormatKind.RAR -> if (splitCapacity != null) {
            val empty = MoltRar5Volumes.parse(source, splitCapacity, limits.copy(maxEntries = 0), allowEmpty = true)
            empty.entries.isEmpty() && empty.rarEmptyBoundary == boundary && marker.contentEquals(MoltRar5Volumes.endHeader)
        } else LowSpaceRarFormat.isEmptyRemainder(source, boundary, marker, password)
        LowSpaceFormatKind.SEVEN_Z -> boundary == LowSpaceSevenZ.PREFIX_SIZE.toLong() &&
            marker.contentEquals(LowSpaceSevenZ.emptyIndex) &&
            prefix.contentEquals(LowSpaceSevenZ.prefix(boundary, marker))
        LowSpaceFormatKind.ZIP -> LowSpaceZipFormat.isEmptyRemainder(source, boundary, marker, deleteEmptyZip)
        LowSpaceFormatKind.TAR -> marker.size == TAR_TRAILER_BYTES && marker.all { it == 0.toByte() } &&
            if (boundary == 0L) prefix.isEmpty() else {
                !deleteEmptyZip && boundary == prefix.size.toLong() &&
                    source.length == boundary + TAR_TRAILER_BYTES &&
                    LowSpaceTarFormat.parse(source, limits.copy(maxEntries = 0), allowEmptyLabel = true).let {
                        it.entries.isEmpty() && it.tarLabelPrefix.contentEquals(prefix)
                    }
            }
        else -> boundary == 0L && prefix.isEmpty() &&
            MoltFrame.verifiedRemainderLabel(kind, marker, deleteEmptyZip, limits).let { true }
    }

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
        val committed = journal.committedRecord()
            ?: throw LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT, "Missing final committed remainder")
        val job = committed.job
        if (job.archivePath != archive.path || job.sourceIdentity != sourceId || job.remainingEntries != 0 ||
            job.filesDone != filesDone || job.bytesDone != bytesDone || job.reclaimedBytes != reclaimed
        ) throw LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT, "Final committed counters or source changed")
        onProgress(
            LowSpaceProgress(
                phase = LowSpacePhase.CLEANING,
                filesDone = filesDone,
                filesTotal = filesDone,
                bytesDone = bytesDone,
                bytesTotal = if (job.bytesDoneExact) bytesDone else 0L,
                bytesDoneExact = job.bytesDoneExact,
                currentArchiveSize = recordedArchiveSize(archive, sourceId),
                reclaimedBytes = reclaimed
            )
        )
        var generation = checkNotNull(job.journalGeneration)
        var deleted = false
        var finalReclaimed = reclaimed
        if (archiveAccess == null && committed.split == null && committed.classic == null && deleteEmptyZip && expectedEmpty != null) {
            openArchive(archive, writable = false, recordedIdentity = sourceId,
                splitCapacity = committed.split?.capacity,
                classicRecovery = committed.classicRecovery()).use { src ->
                val size = expectedEmpty.size.toLong()
                requireUnchangedFile(archive, sourceId, src, size)
                if (!LowSpaceZipFormat.readBytes(src, 0, expectedEmpty.size).contentEquals(expectedEmpty)) {
                    throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Empty archive changed before removal")
                }
                // Record authorization while the exact empty source still exists.
                // After a kill following unlink, Resume can finalize an absent
                // name, but may never delete a replacement or an ambiguous path.
                generation = checkNotNull(journal.markFinalCleanup(generation).journalGeneration)
                if (!LowSpaceZipFormat.readBytes(src, 0, expectedEmpty.size).contentEquals(expectedEmpty)) {
                    throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Empty archive changed during cleanup authorization")
                }
                requireUnchangedFile(archive, sourceId, src, size)
                if (!archive.delete()) {
                    throw LowSpaceException(LowSpaceFailure.IO_ERROR, "Could not remove verified empty archive; recovery retained")
                }
                deleted = true
                finalReclaimed = Math.addExact(finalReclaimed, size)
                archive.parentFile?.let(::fsyncDir)
            }
        }
        // A removable mapped output can disappear after its last physical
        // cut. Keep the final WAL until the recorded directory is back.
        job.mappedOutputId?.let { requireMappedRoot(File(job.destDir), it) }
        journal.finishCommittedJob(generation)
        onProgress(
            LowSpaceProgress(
                phase = LowSpacePhase.COMPLETED,
                filesDone = filesDone,
                filesTotal = filesDone,
                bytesDone = bytesDone,
                bytesTotal = if (job.bytesDoneExact) bytesDone else 0L,
                bytesDoneExact = job.bytesDoneExact,
                currentArchiveSize = if (deleted) 0L else archiveSizeForProgress(archive),
                reclaimedBytes = finalReclaimed
            )
        )
        return LowSpaceRunResult.Completed(filesDone, bytesDone, finalReclaimed, deleted, job.bytesDoneExact)
    }

    /** Persist the committed remainder before any cancellable next-batch work.
     * A failed handoff leaves the already-truncated active WAL recoverable. */
    private fun checkpointCommittedCutOrPause(generation: String, intent: CutIntent, isCancelled: () -> Boolean) {
        journal.commitProgress(generation)
        observeCommittedOutputs(intent)
        if (intent.remainingEntries > 0) checkCancellation(isCancelled)
    }

    /** Observation is optional and outside the source mutation. A broken
     * observer must not turn a durable cut into a reported failure. */
    private fun observeCommittedOutputs(intent: CutIntent) =
        observeCommittedOutputs(File(intent.destDir), intent.outputs.orEmpty())

    private fun observeCommittedOutputs(root: File, outputs: List<CutOutput>) {
        val observer = committedOutputObserver ?: return
        bestEffort {
            val files = outputs.asSequence().filterNot { it.isDirectory }.mapNotNull { output ->
                runCatching { resolveSafeChild(root, output.relativePath) }.getOrNull()
            }.toList()
            if (files.isNotEmpty()) observer(files)
        }
    }

    private data class RecoveredCut(val emptyRemainder: ByteArray?, val pausedAfterCommit: Boolean)

    /** During explicit active recovery, the previous batch's durable proof
     * still exists. Its source bytes were already retired. Check those exact
     * published outputs as well, before dropping the predecessor or further
     * shortening the source. This is deliberately not an all-history claim.
     * Byte-only rollback never requires published output to exist. */
    private fun predecessorOutputFence(
        archive: File, destDir: File, src: MutableSource, intent: CutIntent,
        isCancelled: () -> Boolean = { false }, quarantineId: String? = null
    ): () -> Unit {
        val previous = journal.activePredecessor(checkNotNull(intent.journalGeneration), quarantineId)
            ?: return {}
        val outputs = previous.outputs ?: throw LowSpaceException(
            LowSpaceFailure.JOURNAL_CORRUPT, "Missing previous committed output proof"
        )
        for (output in outputs) journal.requirePayloadPath(File(destDir, output.relativePath))
        val published = verifyRecordedOutputs(destDir, archive, outputs, checkedOutputDevice(destDir, intent.mappedOutputId, src.device), isCancelled,
            captureStamps = true, sourceId = intent.sourceId)
        return {
            checkedOutputDevice(destDir, intent.mappedOutputId, src.device)
            verifyPublishedStamps(destDir, outputs, published)
        }
    }

    private fun recoverIntent(
        archive: File, destDir: File, intent: CutIntent, isCancelled: () -> Boolean,
        password: ByteArray? = null,
        zipPassword: CharArray? = null
    ): RecoveredCut {
        checkCancellation(isCancelled)
        if (!recordedSourceMatches(archive, intent.sourceId) || destDir.canonicalFile != destDir) {
            throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Recorded recovery paths, actor or archive identity changed")
        }

        val empty = openArchive(archive, writable = true, recordedIdentity = intent.sourceId,
            splitCapacity = intent.split?.capacity,
            classicRecovery = intent.classicRecovery()).use { src ->
            val reader = cancellableReads(src, isCancelled)
            val proofSource = object : MutableSource by src {
                override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) =
                    reader.readFully(offset, buffer, dstOffset, count)
            }
            verifyRecoveryCut(archive, destDir, proofSource, intent, isCancelled = isCancelled,
                password = password, zipPassword = zipPassword)
            val verifyPrevious = predecessorOutputFence(archive, destDir, src, intent, isCancelled)
            plannedEmptyRemainder(proofSource, intent).also {
                // The proof is read-only. Once the first write is authorized, finish the
                // transaction (or leave its journal on failure), never interrupt between writes.
                checkCancellation(isCancelled)
                verifyPrevious()
                applyCut(src, intent, verifyPrevious = verifyPrevious)
                // If the previous output changed during this operation, retain
                // both proofs even if the active cut has already shortened.
                verifyPrevious()
            }
        }
        // The cut has now been fully verified and committed. Publish the
        // compact committed stage even when Pause arrives during the atomic cut.
        journal.commitProgress(checkNotNull(intent.journalGeneration))
        observeCommittedOutputs(intent)
        val pauseAtCommit = intent.remainingEntries > 0 && isCancelled()
        return RecoveredCut(empty, pauseAtCommit)
    }

    /** An interrupted cut can already have published authenticated plaintext.
     * Still require the current credential before resuming any source mutation,
     * including when no encrypted member would survive this cut. Rollback is
     * byte-exact restoration and deliberately does not use this credential. */
    private fun verifyRarRecoveryPassword(
        original: RandomAccessSource, entries: List<StoredMember>, password: ByteArray?,
        isCancelled: () -> Boolean
    ) {
        val checkCancelled = { checkCancellation(isCancelled) }
        for (entry in entries) {
            checkCancelled()
            if (!entry.encrypted) continue
            if (entry.rarCopySource != null) {
                verifyEncryptedRarCopy(original, entry, password, checkCancelled) { _, _, _ -> }
            } else if (LowSpaceRarFormat.needsSeekableStream(entry)) {
                LowSpaceRarFormat.streamSeekable(original, entry, password, checkCancelled) { _, _, _ -> }
            } else {
                LowSpaceRarFormat.decodeBlock(original, entry, password, legacy = !entry.rar5Encoded).fill(0)
            }
        }
    }

    /** A reversible RAR cut must cover exactly the omitted physical suffix
     * and prove the logical bytes of all removed regular members against the
     * journal's outputs. Geometry or checking an output against its own WAL
     * digest alone would permit omission/substitution of a source member. */
    private fun verifyRarCutOutputProofs(
        original: RandomAccessSource, layout: StoredArchive, intent: CutIntent, password: ByteArray?,
        isCancelled: () -> Boolean, cacheOnly: Boolean = false
    ) {
        val remaining = intent.remainingEntries
        val members = layout.entries
        val outputs = checkNotNull(intent.outputs)
        if (cacheOnly) {
            if (remaining != members.size || outputs.isNotEmpty() || layout.rarRecovery != null ||
                layout.rarQuickOpen?.offset != intent.boundary
            ) throw LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT, "RAR cache-only cut must omit no member")
        } else {
            if (remaining !in 0 until members.size ||
                intent.boundary != (if (remaining == 0) layout.rarEmptyBoundary else members[remaining].memberStartOffset)
            ) throw LowSpaceException(
                LowSpaceFailure.JOURNAL_CORRUPT, "RAR recovery cut does not start at the exact omitted member boundary"
            )
            val removed = members.subList(remaining, members.size)
            val firstRetainedCopySource = removed.asSequence().mapNotNull { it.rarCopySource?.memberStartOffset }
                .filter { it < intent.boundary }.minOrNull()
            if (firstRetainedCopySource != null && (intent.historySha.isEmpty() ||
                    intent.historyHeaderBytes != LowSpaceRar5.PREFIX_SIZE.toInt() ||
                    intent.historyStart !in LowSpaceRar5.PREFIX_SIZE..firstRetainedCopySource)
            ) throw LowSpaceException(
                LowSpaceFailure.JOURNAL_CORRUPT, "RAR5 file-copy recovery lacks retained source proof"
            )
            val buffer = ByteArray(IO_BUFFER_SIZE)
            try {
                SevenZDecoder(password).use { decoder ->
                    verifyStoredOutputProofs(removed, outputs, "RAR", isCancelled) { member ->
                        val digest = sha256Digest()
                        // Native solid replay, protected headers and ordinary
                        // stored/compressed records use the exact same bounded
                        // logical reader as extraction. Never hash ciphertext
                        // in place of a plaintext output proof.
                        readMember(original, member, password, decoder, buffer, isCancelled, digest::update)
                        digest.digest().toHex()
                    }
                }
            } finally {
                buffer.fill(0)
            }
            // Directory evidence has no logical bytes, but a writer may
            // still have supplied an encrypted verifier in its record.
            verifyRarRecoveryPassword(original, removed.filter { it.isDirectory }, password, isCancelled)
        }
        // Removed regular entries already authenticated during source digest
        // verification. Preserve current-password verification for retained
        // visible encrypted data too (including a QO-only cut). A hidden
        // archive's retained header verifier was already authenticated by
        // its layout reader.
        if (layout.rarHidden == null) verifyRarRecoveryPassword(
            original, members.subList(0, remaining), password, isCancelled
        )
    }

    private fun validateSplitProfile(src: MutableSource, kind: LowSpaceFormatKind) {
        if (src.classicAccess != null && kind != LowSpaceFormatKind.ZIP) {
            throw LowSpaceException(LowSpaceFailure.MULTI_VOLUME, "Classic volumes do not form the declared ZIP profile")
        }
        val split = src.splitAccess ?: return
        if (MoltSplitArchiveAccess.profile(split.archive.name) != kind) {
            throw LowSpaceException(LowSpaceFailure.MULTI_VOLUME, "Split volume set is not the declared raw archive format")
        }
    }

    private fun splitState(src: MutableSource, intent: CutIntent): MoltSplitArchiveAccess.State? {
        val cut = intent.split
        val access = src.splitAccess
        if ((cut == null) != (access == null)) {
            throw LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT, "Missing or unexpected split source proof")
        }
        return if (cut == null) null else checkNotNull(access).state(cut, intent.oldSize, intent.newSize)
    }

    private fun classicState(src: MutableSource, intent: CutIntent): MoltClassicZipAccess.State? {
        val cut = intent.classic
        val access = src.classicAccess
        if ((cut == null) != (access == null))
            throw LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT, "Missing or unexpected classic ZIP source proof")
        return if (cut == null) null else checkNotNull(access).state(cut, intent.boundary, intent.oldSize, intent.newSize)
    }

    /** A reversible TAR cut must prove exactly the original physical suffix
     * and every logical payload, including sparse holes. A matching checksum
     * on a legacy WAL alone cannot authorize deleting an omitted member or
     * replacing retained bytes with a trailer at an arbitrary offset. */
    private fun verifyTarRecoveryMembers(
        original: RandomAccessSource, intent: CutIntent, isCancelled: () -> Boolean
    ) {
        val layout = LowSpaceTarFormat.parse(original, limits)
        val members = layout.entries
        val retained = intent.remainingEntries
        if (retained !in 0 until members.size ||
            intent.boundary != (if (retained == 0) layout.tarLabelPrefix.size.toLong() else members[retained].memberStartOffset) ||
            !intent.prefix.contentEquals(layout.tarLabelPrefix) || !intent.oldPrefix.contentEquals(layout.tarLabelPrefix) ||
            (layout.tarLabelPrefix.isNotEmpty() && intent.deleteEmptyZip)
        ) throw LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT, "TAR cut boundary or remaining member count")
        val buffer = ByteArray(IO_BUFFER_SIZE)
        try {
            verifyStoredOutputProofs(members.subList(retained, members.size), checkNotNull(intent.outputs),
                "TAR", isCancelled) { member ->
                if (member.tarSparse == null) {
                    hashSourceRange(original, member.dataOffset, Math.addExact(member.dataOffset, member.size),
                        isCancelled = isCancelled)
                } else {
                    val hash = sha256Digest()
                    LowSpaceTarFormat.streamSparse(original, member, buffer, { checkCancellation(isCancelled) }, hash::update)
                    hash.digest().toHex()
                }
            }
        } finally {
            buffer.fill(0)
        }
    }

    /** Decode the reconstructed *original* without a spool. An independent
     * frame restart must coincide with the exact first removed TAR record;
     * all removed logical member hashes (including sparse zeros) must match.
     * Already-shortened sources cannot re-prove removed bytes retrospectively. */
    private fun compressedMarkerLimit(kind: LowSpaceFormatKind): Int = when (kind) {
        LowSpaceFormatKind.TAR_GZ -> maxOf(MoltFrame.maxLabelTrailer, MoltGzipProjection.markerLimit)
        LowSpaceFormatKind.TAR_XZ -> MoltXzProjection.markerLimit
        LowSpaceFormatKind.TAR_ZST -> MoltZstdProjection.markerLimit
        LowSpaceFormatKind.TAR_BZ2 -> MoltBzipProjection.MARKER_LIMIT
        else -> checkNotNull(MoltFrame.trailer(kind)).size
    }

    private fun verifyFrameRecoveryMembers(
        original: RandomAccessSource, intent: CutIntent, archiveName: String, expectedLabel: ByteArray,
        isCancelled: () -> Boolean
    ) {
        MoltFrame.open(intent.formatKind, original, limits, isCancelled = isCancelled).use { frame ->
            val layout = storedLayout(original, intent.formatKind, frame, archiveName)
            if (!layout.tarLabelPrefix.contentEquals(expectedLabel)) throw LowSpaceException(
                LowSpaceFailure.VERIFY_FAILED, "Compressed TAR label would change; restore the original cut")
            val retained = intent.remainingEntries
            if (retained !in 0 until layout.entries.size ||
                (retained > 0 && !frame.provesFrameCut(retained, intent.boundary,
                    checkNotNull(intent.replacement.smallBytes(compressedMarkerLimit(intent.formatKind))), intent.prefix))) {
                throw LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT, "Compressed frame cut boundary or remaining member count")
            }
            verifyStoredOutputProofs(layout.entries.drop(retained), checkNotNull(intent.outputs), "Compressed frame",
                isCancelled, frame::memberDigest)
        }
    }

    private fun verifyStoredOutputProofs(
        removed: List<StoredMember>, outputs: List<CutOutput>, label: String,
        isCancelled: () -> Boolean, digestOf: (StoredMember) -> String
    ) {
        val expected = LinkedHashMap<String, StoredMember>()
        for (member in removed) {
            checkCancellation(isCancelled)
            if (member.isDirectory && member.relativePath.isEmpty()) continue
            val former = expected.put(member.relativePath, member)
            // Duplicate explicit directory headers share one output proof.
            if (former != null && (!former.isDirectory || !member.isDirectory)) {
                throw LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT, "$label cut contains conflicting output paths")
            }
            if (expected.size > LowSpaceZipJournal.MAX_ATOMIC_OUTPUTS) throw LowSpaceException(
                LowSpaceFailure.JOURNAL_CORRUPT, "$label cut exceeds output proof limit"
            )
        }
        val recorded = outputs.associateBy { it.relativePath }
        if (recorded.size != outputs.size || recorded.keys != expected.keys || expected.any { (name, member) ->
                val proof = recorded.getValue(name)
                proof.isDirectory != member.isDirectory || proof.length != (if (member.isDirectory) 0L else member.size)
            }
        ) throw LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT, "$label output proofs do not cover the removed members")
        for ((name, member) in expected) {
            checkCancellation(isCancelled)
            if (member.isDirectory) continue
            if (digestOf(member) != recorded.getValue(name).digest) throw LowSpaceException(
                LowSpaceFailure.VERIFY_FAILED, "$label removed payload does not match its published proof"
            )
        }
    }

    private fun verifyRecoveryCut(
        archive: File,
        destDir: File,
        src: MutableSource,
        intent: CutIntent,
        fresh: Boolean = false,
        isCancelled: () -> Boolean = { false },
        password: ByteArray? = null,
        sourceHeaderKdf: Int? = null,
        zipPassword: CharArray? = null
    ) {
        if (intent.outputs == null || intent.suffixSha.isEmpty() || intent.replacement.isEmpty()) {
            throw LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT, "Cut lacks complete recovery evidence")
        }
        // Report reserved-private-path violations before deriving archive
        // topology, including older records produced before the namespace guard.
        for (output in intent.outputs) journal.requirePayloadPath(File(destDir, output.relativePath))
        if (intent.formatKind == LowSpaceFormatKind.TAR) {
            val end = intent.replacement.smallBytes(TAR_TRAILER_BYTES)
            if (end == null || end.size != TAR_TRAILER_BYTES || end.any { it != 0.toByte() }) {
                throw LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT, "TAR recovery requires the canonical two-block trailer")
            }
        }
        val frameTrailer = MoltFrame.trailer(intent.formatKind)
        val frameLabel = if (frameTrailer != null) {
            val partialTar = MoltFrame.hasTarRestarts(intent.formatKind) &&
                intent.remainingEntries > 0 && intent.boundary > 0 &&
                intent.historySha.isNotEmpty() && intent.historyStart == 0L && intent.historyHeaderBytes == 0
            if ((!partialTar && (intent.remainingEntries != 0 || intent.boundary != 0L)) ||
                ((intent.prefix.isNotEmpty() || intent.oldPrefix.isNotEmpty()) &&
                    !(partialTar && intent.formatKind == LowSpaceFormatKind.TAR_ZST &&
                        MoltZstdProjection.validTransition(intent.oldPrefix, intent.prefix))))
                throw LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT, "Invalid compressed frame restart evidence")
            val marker = intent.replacement.smallBytes(compressedMarkerLimit(intent.formatKind)) ?: throw LowSpaceException(
                LowSpaceFailure.JOURNAL_CORRUPT, "Oversized compressed frame remainder")
            if (partialTar) {
                if (!marker.contentEquals(frameTrailer) &&
                    !(intent.formatKind == LowSpaceFormatKind.TAR_GZ && MoltGzipProjection.validMarker(marker)) &&
                    !(intent.formatKind == LowSpaceFormatKind.TAR_BZ2 && MoltBzipProjection.validMarker(marker)) &&
                    !(intent.formatKind == LowSpaceFormatKind.TAR_XZ && MoltXzProjection.validMarker(marker, intent.boundary)) &&
                    !(intent.formatKind == LowSpaceFormatKind.TAR_ZST && MoltZstdProjection.validMarker(marker)))
                    throw LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT, "Invalid compressed TAR projection marker")
                byteArrayOf()
            } else MoltFrame.verifiedRemainderLabel(intent.formatKind, marker, intent.deleteEmptyZip, limits, isCancelled)
        } else null
        val size = src.length
        val splitTransition = splitState(src, intent)
        val classicTransition = classicState(src, intent)
        intent.classic?.let { cut ->
            val access = checkNotNull(src.classicAccess)
            access.verifyProjection(cut, intent.boundary, intent.oldSize, intent.newSize, intent.replacement)
            access.verifyEvidence(cut, intent.boundary, intent.oldSize, intent.newSize, requirePristine = fresh) {
                checkCancellation(isCancelled)
            }
            val expected = if (classicTransition == MoltClassicZipAccess.State.BEFORE) intent.oldSize else intent.newSize
            if (size != expected) refuseSource()
        }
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
            else -> {
                if (splitTransition != MoltSplitArchiveAccess.State.BETWEEN ||
                    !matchesWindow(src, intent.boundary, intent.replacement) || !prefixMatches(src, intent.prefix)
                ) throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Archive size no longer matches the recorded cut")
                checkNotNull(src.splitAccess).verifySurvivingSuffix(
                    checkNotNull(intent.split), intent.oldSize, intent.newSize
                ) { checkCancellation(isCancelled) }
            }
        }
        if (!fresh && size == intent.oldSize && intent.formatKind == LowSpaceFormatKind.ZIP) {
            val original = TrailerView(src, intent.boundary, intent.before, size, intent.oldPrefix)
            LowSpaceZipFormat.verifyCutTopology(original, intent.boundary, intent.remainingEntries, intent.outputs, limits,
                intent.replacement, checkCancelled = { checkCancellation(isCancelled) }) { entry, proof ->
                checkCancellation(isCancelled)
                if (entry.isEncrypted && (zipPassword == null || zipPassword.isEmpty())) {
                    throw LowSpaceException(LowSpaceFailure.PASSWORD_REQUIRED, "Password required for reversible ZIP recovery")
                }
                // A checksum-valid WAL and an output of the right name and
                // length do not prove that its bytes came from the original.
                // While the original is reconstructable, authenticate every
                // removed regular member against its recorded plaintext SHA.
                // Retained encrypted entries still authenticate the password;
                // removed encrypted entries do both checks in one decode.
                if (entry.isEncrypted || (proof != null && !entry.isDirectory)) {
                    val digest = decodeZipEntry(original, entry, zipPassword, password, isCancelled, sink = null)
                    if (proof != null && !entry.isDirectory && digest != proof.digest) {
                        throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED,
                            "Published ZIP output proof does not match the original member: ${entry.relativePath}")
                    }
                }
            }
        }
        if (size == intent.oldSize && intent.formatKind == LowSpaceFormatKind.RAR && intent.split != null) {
            val original = TrailerView(cancellableReads(src, isCancelled), intent.boundary, intent.before, size, intent.oldPrefix)
            MoltRar5Volumes.verifyCutTopology(original, intent.split.capacity, intent.boundary,
                intent.remainingEntries, intent.outputs, limits, verifyPayloads = !fresh, password = password) {
                checkCancellation(isCancelled)
            }
        }
        if (size == intent.oldSize) {
            if (!fresh && intent.formatKind == LowSpaceFormatKind.TAR) {
                val original = TrailerView(src, intent.boundary, intent.before, size, intent.oldPrefix)
                verifyTarRecoveryMembers(original, intent, isCancelled)
            } else if (frameTrailer != null && (!fresh || intent.boundary > 0)) {
                val original = TrailerView(src, intent.boundary, intent.before, size, intent.oldPrefix)
                verifyFrameRecoveryMembers(original, intent, archive.name, checkNotNull(frameLabel), isCancelled)
            }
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
                if (newRecovery == null || remaining.rarQuickOpen != null ||
                    newRecovery.offset != intent.boundary || newRecovery.percent != oldRecovery.percent ||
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
            if (!fresh) verifyRarCutOutputProofs(original, layout, intent, password, isCancelled,
                cacheOnly = oldRecovery == null)
        }
        val legacyRecovery = intent.formatKind == LowSpaceFormatKind.RAR && intent.split == null && intent.prefix.isEmpty() &&
            LowSpaceLegacyRarRecovery.hasMainFlag(src)
        if (legacyRecovery && (intent.historySha.isEmpty() ||
                intent.historyHeaderBytes != LowSpaceRarFormat.PREFIX_SIZE.toInt() ||
                intent.historyStart != LowSpaceRarFormat.PREFIX_SIZE ||
                intent.boundary > LowSpaceLegacyRarRecovery.MAX_PREFIX
        )) throw LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT, "Legacy RAR recovery lacks full-prefix evidence")
        if (size == intent.oldSize && intent.formatKind == LowSpaceFormatKind.RAR && intent.split == null &&
            intent.prefix.isEmpty() && (!fresh || legacyRecovery)) {
            val original = TrailerView(src, intent.boundary, intent.before, size, intent.oldPrefix)
            // Hidden-header credentials are validated by their layout reader;
            // visible headers additionally require current payload authentication.
            val layout = LowSpaceRarFormat.parse(original, limits, password = password)
            if (!fresh) verifyRarCutOutputProofs(original, layout, intent, password, isCancelled)
            if (layout.rarHidden == null) {
                if (legacyRecovery) {
                    val old = layout.rarLegacyRecovery ?: throw LowSpaceException(
                        LowSpaceFailure.SOURCE_CHANGED,"Missing original legacy RAR recovery record")
                    val projected = TrailerView(src,intent.boundary,intent.replacement,intent.newSize)
                    val remainder = LowSpaceRarFormat.parse(projected,limits,allowEmpty=true)
                    val retained = remainder.rarLegacyRecovery
                    val expectedRows = LowSpaceLegacyRarRecovery.retainedRows(old,intent.boundary)
                    if (retained == null || retained.offset != intent.boundary || retained.rows != expectedRows ||
                        !LowSpaceLegacyRarRecovery.sameServiceMetadata(old,retained) ||
                        remainder.entries.size != intent.remainingEntries
                    ) throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED,"Legacy RAR protection geometry changed")
                    val removed = layout.entries.drop(intent.remainingEntries).associateBy { it.relativePath }
                    val published = checkNotNull(intent.outputs)
                    if (removed.size != published.size || published.any { proof ->
                            val member = removed[proof.relativePath]
                            member == null || member.isDirectory != proof.isDirectory || member.size != proof.length
                        }) throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED,"Legacy RAR cut does not match published members")
                }
            }
        }
        val projected = TrailerView(src, intent.boundary, intent.replacement, intent.newSize, intent.prefix)
        val expectedCount = intent.remainingEntries
        // While original ciphertext still exists, independently prove the
        // exact logical suffix and retained index. Do not retain two complete
        // parsed layouts (especially encrypted plaintext names) at once.
        val checkedOriginalSevenZ = !fresh && size == intent.oldSize &&
            intent.formatKind == LowSpaceFormatKind.SEVEN_Z
        val originalSevenZ = if (checkedOriginalSevenZ) {
            val original = TrailerView(src, intent.boundary, intent.before, size, intent.oldPrefix)
            val layout = storedLayout(original, intent.formatKind, password = password,
                sevenZRestarts = intent.historySha.isNotEmpty() && intent.historyHeaderBytes == 0,
                checkCancelled = { checkCancellation(isCancelled) })
            verifySevenZRecoveryMembers(original, layout, intent, password, isCancelled)
            if (expectedCount > 0 && layout.entries.first().sevenZ?.lzma2Restart == true) {
                // Metadata equality alone cannot prove synthesized packed
                // data. Recreate the complete marker/carry and index from the
                // still-intact original source before a reversible cut.
                val expected = LowSpaceSevenZ.trailer(layout.entries.take(expectedCount),
                    intent.boundary, null, null, { checkCancellation(isCancelled) })
                if (!intent.replacement.contentEquals(expected.bytes) ||
                    !expected.prefix.contentEquals(intent.prefix))
                    throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "7z retained LZMA2 bytes differ from the original proof")
            }
            SevenZRecoveryEvidence(layout.sevenZHeaderKdf, sevenZIndexDigest(layout.entries.take(expectedCount)))
        } else null
        val priorProtection = if (originalSevenZ != null) originalSevenZ.headerKdf else sourceHeaderKdf
        val actualCount = if (expectedCount == 0) {
            val maxMarker = if (intent.formatKind == LowSpaceFormatKind.RAR)
                maxOf(LowSpaceRar5.MAX_RR_TRAILER,LowSpaceLegacyRarRecovery.MAX_TRAILER) else 22 + 65_535
            val marker = intent.replacement.smallBytes(maxMarker)
                ?: throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "Oversized empty archive trailer")
            val exactlyEmpty = emptyRemainderMatches(projected, intent.formatKind, intent.boundary,
                marker, intent.prefix, intent.deleteEmptyZip, password, intent.split?.capacity)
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
            if (originalSevenZ != null && sevenZIndexDigest(remaining.entries) != originalSevenZ.retainedIndexSha) {
                throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "7z retained index does not describe the original members")
            }
            remaining.entries.size
        } else if (!fresh && size != intent.oldSize && intent.formatKind == LowSpaceFormatKind.RAR && intent.split != null) {
            MoltRar5Volumes.authenticateRetained(projected, intent.split.capacity, limits, password) {
                checkCancellation(isCancelled)
            }
        } else {
            parseRecoveredArchive(projected, intent.formatKind, archive.name, password = password, splitCapacity = intent.split?.capacity)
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
    private data class CutSourceSnapshot(
        val oldPatchSha: String, val suffixSha: String, val historySha: String, val split: MoltSplitCut? = null
    )

    private fun captureCutSource(
        src: MutableSource,
        boundary: Long,
        newSize: Long,
        oldSize: Long,
        isCancelled: () -> Boolean,
        historyStart: Long = 0,
        historyHeaderBytes: Int = 0,
        historyCount: Int = 0
    ): CutSourceSnapshot {
        val oldPatchSha = hashSourceRange(src, boundary, newSize, isCancelled = isCancelled)
        val splitEvidence = src.splitAccess?.captureEvidence(oldSize, newSize) { checkCancellation(isCancelled) }
        val suffixSha = splitEvidence?.suffixSha ?: hashSourceRange(src, newSize, oldSize, isCancelled = isCancelled)
        val historySha = if (historyHeaderBytes > 0) {
            hashRarHistory(src, historyStart, boundary, historyHeaderBytes, historyCount, isCancelled)
        } else ""
        return CutSourceSnapshot(oldPatchSha, suffixSha, historySha, splitEvidence?.cut)
    }

    private data class HiddenCutSnapshot(val snapshot: CutSourceSnapshot, val nextSha: String)

    /** One read pass for source equality, durable cut evidence and the next
     * expected ciphertext image. No extra pass over a large removed member,
     * and no plaintext names/keys in the commitment or its journal fields. */
    private fun captureHiddenCutSource(src: MutableSource, boundary: Long, newSize: Long, oldSize: Long,
                                       trailer: ByteArray, expectedSha: String, isCancelled: () -> Boolean,
                                       frameHeader: ByteArray = byteArrayOf()): HiddenCutSnapshot {
        require(boundary >= 0L && boundary < newSize && newSize < oldSize && newSize - boundary == trailer.size.toLong())
        val whole = sha256Digest()
        val prefix = sha256Digest()
        val oldPatch = sha256Digest()
        val suffix = sha256Digest()
        val next = sha256Digest()
        val buffer = ByteArray(IO_BUFFER_SIZE)
        fun scan(start: Long, end: Long, digest: java.security.MessageDigest, retained: Boolean = false) {
            var at = start
            while (at < end) {
                checkCancellation(isCancelled)
                val n = minOf(buffer.size.toLong(), end - at).toInt()
                src.readFully(at, buffer, 0, n)
                whole.update(buffer, 0, n)
                digest.update(buffer, 0, n)
                if (retained) next.update(buffer, 0, n)
                at += n
            }
        }
        if (frameHeader.isNotEmpty()) {
            // Bind the exact original header to the verified source. History
            // always hashes the final canonical header, including after a torn
            // prefix write; the WAL verifies the before/after bytes separately.
            require(frameHeader.size <= boundary)
            whole.update(LowSpaceZipFormat.readBytes(src, 0L, frameHeader.size))
            prefix.update(frameHeader)
            next.update(frameHeader)
        }
        scan(frameHeader.size.toLong(), boundary, prefix, retained = true)
        scan(boundary, newSize, oldPatch)
        // Raw split sources must retain independently authenticated physical
        // part tails as well as the logical suffix. Feed the same ascending
        // part reads into `whole` rather than rereading the discarded suffix.
        val splitEvidence = src.splitAccess?.captureEvidence(oldSize, newSize, whole) { checkCancellation(isCancelled) }
        val suffixSha = splitEvidence?.suffixSha ?: run {
            scan(newSize, oldSize, suffix)
            suffix.digest().toHex()
        }
        if (src.length != oldSize || whole.digest().toHex() != expectedSha) {
            throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Verified archive bytes changed after preflight")
        }
        next.update(trailer)
        return HiddenCutSnapshot(CutSourceSnapshot(oldPatch.digest().toHex(), suffixSha, prefix.digest().toHex(), splitEvidence?.cut),
            next.digest().toHex())
    }

    /** Capture the same complete source bytes that produced a restart proof,
     * and commit the retained payload independently of the mutable 7z header. */
    private fun captureSevenZRestartSource(src: MutableSource, boundary: Long, newSize: Long, oldSize: Long,
        retained: Int, trailer: LowSpaceSevenZ.Trailer, expectedSha: String,
        isCancelled: () -> Boolean): HiddenCutSnapshot {
        val start = LowSpaceSevenZ.PREFIX_SIZE.toLong()
        if (oldSize > MoltSevenZBrotliRestart.MAX_PACKED || boundary !in start..newSize ||
            newSize >= oldSize || src.splitAccess != null || trailer.prefix.size != start.toInt()) {
            throw LowSpaceException(LowSpaceFailure.BAD_FORMAT, "Invalid 7z restart snapshot geometry")
        }
        val whole = sha256Digest()
        val next = sha256Digest().apply { update(trailer.prefix) }
        val history = sha256Digest()
        val oldPatch = sha256Digest()
        val suffix = sha256Digest()
        val buffer = ByteArray(IO_BUFFER_SIZE)
        var at = 0L
        fun scan(end: Long, digest: java.security.MessageDigest? = null, retainedBytes: Boolean = false) {
            while (at < end) {
                checkCancellation(isCancelled)
                val n = minOf(buffer.size.toLong(), end - at).toInt()
                src.readFully(at, buffer, 0, n)
                whole.update(buffer, 0, n)
                digest?.update(buffer, 0, n)
                if (retainedBytes) next.update(buffer, 0, n)
                at += n
            }
        }
        scan(start)
        scan(boundary, history, retainedBytes = true)
        scan(newSize, oldPatch)
        scan(oldSize, suffix)
        if (src.length != oldSize || whole.digest().toHex() != expectedSha) {
            throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "7z restart bytes changed after decode proof")
        }
        next.update(trailer.bytes)
        return HiddenCutSnapshot(CutSourceSnapshot(oldPatch.digest().toHex(), suffix.digest().toHex(),
            if (retained > 0) history.digest().toHex() else ""), next.digest().toHex())
    }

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
                                      isCancelled: () -> Boolean = { false }, legacy: Boolean = false): String {
        val min = if (legacy) LowSpaceRarFormat.PREFIX_SIZE else LowSpaceRar5.PREFIX_SIZE
        val max = if (legacy) LowSpaceLegacyRarRecovery.MAX_PREFIX else LowSpaceRar5.MAX_RR_PREFIX
        if (boundary !in min..max || boundary > src.length) {
            throw LowSpaceException(LowSpaceFailure.BAD_FORMAT, "Invalid RAR recovery prefix range")
        }
        val digest = hashSourceRange(src, 0, boundary, isCancelled = isCancelled)
        val domain = if (legacy) "RAR4-recovery-v5" else "RAR-recovery-v5"
        return sha256Hex("$domain:$boundary:$count:$digest".toByteArray(Charsets.US_ASCII))
    }

    private fun hashRarHistory(src: RandomAccessSource, start: Long, end: Long, headerBytes: Int, count: Int,
                               isCancelled: () -> Boolean = { false }, restoringOriginal: Boolean = false): String {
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
                val layoutLimits = if (count == 0) limits.copy(maxEntries = 0) else limits
                val parsedLayout = if (restoringOriginal) {
                    LowSpaceRarFormat.parseForRollback(projected, layoutLimits, password = null,
                        structureLimit = LowSpaceRarFormat.MAX_REPLAY_BYTES, allowEmpty = count == 0)
                } else {
                    LowSpaceRarFormat.parse(projected, layoutLimits, LowSpaceRarFormat.MAX_REPLAY_BYTES,
                        allowEmpty = count == 0)
                }
                if (count == 0 && parsedLayout.rarEmptyBoundary != end) {
                    throw LowSpaceException(LowSpaceFailure.BAD_FORMAT, "Invalid RAR metadata boundary")
                }
                parsedLayout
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

    private fun verifyReplayHistory(src: MutableSource, intent: CutIntent, restoringOriginal: Boolean = false) =
        verifyReplayHistory(src, intent.historySha, intent.historyStart, intent.boundary,
            intent.historyHeaderBytes, intent.remainingEntries, intent.prefix, restoringOriginal, intent.formatKind)

    private fun verifyReplayHistory(
        src: MutableSource, historySha: String, historyStart: Long, boundary: Long,
        historyHeaderBytes: Int, remainingEntries: Int, normalizedPrefix: ByteArray = byteArrayOf(),
        restoringOriginal: Boolean = false, formatKind: LowSpaceFormatKind
    ) {
        if (historySha.isEmpty()) return
        val actual = if (historyHeaderBytes > 0) {
            val actualHeaderBytes = (if (LowSpaceRar5.matches(src)) LowSpaceRar5.PREFIX_SIZE else LowSpaceRarFormat.PREFIX_SIZE).toInt()
            if (actualHeaderBytes != historyHeaderBytes) {
                throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "RAR history header framing changed")
            }
            // A QO-only cut binds retained layout under its final locator.
            val proofSource = if (normalizedPrefix.isEmpty()) src else TrailerView(src, 0, byteArrayOf(), src.length, normalizedPrefix)
            if (actualHeaderBytes == LowSpaceRarFormat.PREFIX_SIZE.toInt() &&
                LowSpaceLegacyRarRecovery.hasMainFlag(proofSource)) {
                if (historyStart != LowSpaceRarFormat.PREFIX_SIZE || boundary > LowSpaceLegacyRarRecovery.MAX_PREFIX) {
                    throw LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT,"Invalid legacy RAR recovery prefix geometry")
                }
                hashRarRecoveryPrefix(proofSource,boundary,remainingEntries,legacy=true)
            } else if (LowSpaceRar5.recoveryOffset(normalizedPrefix) != null) {
                if (historyStart != LowSpaceRar5.PREFIX_SIZE || boundary > LowSpaceRar5.MAX_RR_PREFIX) {
                    throw LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT, "Invalid RAR recovery prefix geometry")
                }
                hashRarRecoveryPrefix(proofSource, boundary, remainingEntries)
            } else hashRarHistory(proofSource, historyStart, boundary, historyHeaderBytes, remainingEntries,
                restoringOriginal = restoringOriginal)
        } else if (formatKind == LowSpaceFormatKind.SEVEN_Z) {
            // The 32-byte start header is rewritten by the WAL and verified
            // separately; bind every unchanged retained packed byte.
            if (boundary !in LowSpaceSevenZ.PREFIX_SIZE.toLong()..MoltSevenZBrotliRestart.MAX_PACKED ||
                historyStart != 0L || historyHeaderBytes != 0 || remainingEntries <= 0) {
                throw LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT, "Invalid 7z restart history geometry")
            }
            hashSourceRange(src, LowSpaceSevenZ.PREFIX_SIZE.toLong(), boundary)
        } else if (formatKind == LowSpaceFormatKind.TAR_ZST && normalizedPrefix.isNotEmpty()) {
            hashSourceRange(TrailerView(src, 0, byteArrayOf(), src.length, normalizedPrefix), 0, boundary)
        } else hashSourceRange(src, 0, boundary) // v4 full retained-prefix commitment.
        if (actual != historySha) {
            throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Retained archive history changed before cut")
        }
    }

    private fun verifyCutSuffix(src: MutableSource, intent: CutIntent, restoringOriginal: Boolean = false) {
        verifyReplayHistory(src, intent, restoringOriginal)
        if (intent.suffixSha.isEmpty()) return
        val actual = if (intent.split != null) {
            checkNotNull(src.splitAccess).verifySurvivingSuffix(intent.split, intent.oldSize, intent.newSize)
        } else {
            intent.classic?.let {
                if (checkNotNull(src.classicAccess).verifyEvidence(it, intent.boundary, intent.oldSize, intent.newSize)
                    != MoltClassicZipAccess.State.BEFORE) refuseSource()
            }
            hashSourceRange(src, intent.newSize, intent.oldSize)
        }
        if (actual != intent.suffixSha) {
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
        verifyCutSuffix(src, intent, restoringOriginal = undo)
        verifyPrefixTransition(src, intent)
        return if (undo) firstWindowDifference(src, intent.boundary, intent.before, intent.replacement)
        else firstWindowDifference(src, intent.boundary, intent.replacement, intent.before)
    }

    private fun parseRecoveredArchive(
        src: RandomAccessSource, kind: LowSpaceFormatKind, archiveName: String, restoringOriginal: Boolean = false,
        password: ByteArray? = null, splitCapacity: Long? = null
    ): Int = when (kind) {
        LowSpaceFormatKind.ZIP -> LowSpaceZipFormat.verifyLayout(src, limits,
            allowOpaqueZip64EndForRollback = restoringOriginal)
        LowSpaceFormatKind.RAR -> {
            if (restoringOriginal && splitCapacity == null) {
                // New password-proof/work admission rules must not block
                // byte-exact restoration of an older visible-header cut.
                // No payload key derivation, extraction or destructive
                // truncate is authorized by this layout-only validation.
                // Header-encrypted archives still follow their authenticated
                // parser and its usual KDF bounds.
                LowSpaceRarFormat.parseForRollback(src, limits, password).entries.size
            } else storedLayout(src, kind, password = password, splitCapacity = splitCapacity).entries.size
        }
        LowSpaceFormatKind.TAR, LowSpaceFormatKind.SEVEN_Z ->
            storedLayout(src, kind, password = password, splitCapacity = splitCapacity).entries.size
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
    internal class TrailerView(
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

    private fun applyCut(src: MutableSource, intent: CutIntent, fresh: Boolean = false,
                         verifyPrevious: () -> Unit = {}) {
        intent.mappedOutputId?.let { requireMappedRoot(File(intent.destDir), it) }
        if (intent.classic != null || src.classicAccess != null) {
            applyClassicCut(src, intent, fresh, verifyPrevious)
            return
        }
        val currentLen = src.length
        val archive = File(intent.archivePath)
        val splitTransition = splitState(src, intent)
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
                verifyPrevious()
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
                val published = verifyCutOutputs(destination, intent, beforeTruncate = true)
                // Writes/syncs can take time (notably for a brokered file). Refuse a
                // changed suffix even now; retain the journal for explicit recovery.
                verifyCutSuffix(src, intent)
                if (!prefixMatches(src, intent.prefix) ||
                    !matchesWindow(src, intent.boundary, intent.replacement)
                ) {
                    throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Archive header or trailer changed before truncation")
                }
                verifyPublishedStamps(destination, intent, published)
                verifyPrevious()
                requireUnchangedFile(archive, intent.sourceId, src, intent.oldSize)
                if (intent.split != null) {
                    finishSplitTruncate(src, intent, published, verifyPrevious)
                } else {
                    src.truncate(intent.newSize)
                    src.sync()
                }
            }
            intent.newSize -> {
                verifyReplayHistory(src, intent)
                src.sync()
            }
            else -> {
                if (splitTransition != MoltSplitArchiveAccess.State.BETWEEN) throw LowSpaceException(
                    LowSpaceFailure.SOURCE_CHANGED,
                    "Archive size ($currentLen) matches neither old (${intent.oldSize}) nor target (${intent.newSize})"
                )
                // A durable replacement already exists across the kept
                // prefix. At least one old tail part is gone, so rollback
                // is impossible; re-verify published outputs and finish only
                // the authenticated surviving discard ranges.
                val destination = File(intent.destDir)
                val published = verifyCutOutputs(destination, intent, beforeTruncate = true)
                if (!prefixMatches(src, intent.prefix) ||
                    !matchesWindow(src, intent.boundary, intent.replacement)
                ) throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Split remainder changed before recovery")
                finishSplitTruncate(src, intent, published, verifyPrevious)
            }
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

    private fun applyClassicCut(src: MutableSource, intent: CutIntent, fresh: Boolean,
                                verifyPrevious: () -> Unit) {
        val access = checkNotNull(src.classicAccess)
        val cut = checkNotNull(intent.classic)
        val archive = File(intent.archivePath)
        val destination = File(intent.destDir)
        val transition = checkNotNull(classicState(src, intent))
        requireUnchangedFile(archive, intent.sourceId, src,
            if (transition == MoltClassicZipAccess.State.BEFORE) intent.oldSize else intent.newSize)
        access.verifyProjection(cut, intent.boundary, intent.oldSize, intent.newSize, intent.replacement)
        access.verifyEvidence(cut, intent.boundary, intent.oldSize, intent.newSize, requirePristine = fresh)
        if (transition == MoltClassicZipAccess.State.BEFORE) {
            if (fresh) verifyOriginalCut(src, intent) else verifyOldTrailerAndSuffix(src, intent)
            verifyZipMetadataTransition(src, intent)
        } else if (fresh || !matchesWindow(src, intent.boundary, intent.replacement)) refuseSource()
        val published = verifyCutOutputs(destination, intent, beforeTruncate = true)
        verifyPrevious()
        access.applyVerified(cut, intent.boundary, intent.oldSize, intent.newSize) {
            verifyPublishedStamps(destination, intent, published)
            verifyPrevious()
        }
        if (classicState(src, intent) != MoltClassicZipAccess.State.AFTER ||
            !matchesWindow(src, intent.boundary, intent.replacement)) refuseSource()
        requireUnchangedFile(archive, intent.sourceId, src, intent.newSize)
    }

    private fun verifyPublishedStamps(destination: File, intent: CutIntent, published: List<MoltPublishedOutput?>) {
        intent.mappedOutputId?.let { requireMappedRoot(destination, it) }
        verifyPublishedStamps(destination, intent.outputs.orEmpty(), published)
    }

    private fun verifyPublishedStamps(destination: File, outputs: List<CutOutput>, published: List<MoltPublishedOutput?>) {
        // Recheck verified output identity/time after potentially long
        // source and sidecar reads. This is best-effort against uncooperative
        // external writers, not an exclusive multi-file filesystem lock.
        for ((index, output) in outputs.withIndex()) {
            val file = resolveSafeChild(destination, output.relativePath)
            if (MoltPublishedOutput.read(file, output.isDirectory) != published[index]) {
                throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "Published output changed before truncation: ${output.relativePath}")
            }
        }
    }

    private fun finishSplitTruncate(src: MutableSource, intent: CutIntent, published: List<MoltPublishedOutput?>,
                                    verifyPrevious: () -> Unit) {
        val access = checkNotNull(src.splitAccess)
        val cut = checkNotNull(intent.split)
        val archive = File(intent.archivePath)
        val destination = File(intent.destDir)
        access.truncateVerified(cut, intent.oldSize, intent.newSize, beforePart = {
            val liveSize = src.length
            requireUnchangedFile(archive, intent.sourceId, src, liveSize)
            if (!prefixMatches(src, intent.prefix) ||
                !matchesWindow(src, intent.boundary, intent.replacement)
            ) throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Split remainder changed before volume truncation")
            verifyPublishedStamps(destination, intent, published)
            verifyPrevious()
        }, afterPart = { afterSplitPartSyncObserver?.invoke() })
        src.sync()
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
        stageScope: MoltStageLedger.Scope,
        passwordChars: CharArray?,
        passwordBytes: ByteArray?,
        isCancelled: () -> Boolean,
        onBytes: (Long) -> Unit
    ): StagedOutput {
        if (target.parentFile == null) throw LowSpaceException(LowSpaceFailure.UNSAFE_DESTINATION, "Invalid parent folder")
        val created = stageLedger.create(stageScope, target, entry.uncompressedSize)
        val tmpFile = created.file
        val stagedChannel = created.channel
        try {
            val digest = stagedChannel.use { channel ->
                val out = Channels.newOutputStream(channel)
                decodeZipEntry(src, entry, passwordChars, passwordBytes, isCancelled, out, onBytes).also {
                    out.flush()
                    if (channel.position() != entry.uncompressedSize) throw LowSpaceException(
                        LowSpaceFailure.VERIFY_FAILED, "ZIP staged payload length mismatch"
                    )
                    channel.force(true)
                }
            }
            if (tmpFile.length() != entry.uncompressedSize + MoltStageLedger.MARKER_BYTES ||
                !tmpFile.canonicalFile.toPath().startsWith(destRoot.toPath())
            ) {
                throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "ZIP staging failed: ${entry.relativePath}")
            }
            return StagedOutput(
                tmpFile, target, CutOutput(entry.relativePath, false, entry.uncompressedSize, digest), entry.modifiedMillis, created.ticket
            )
        } catch (e: Throwable) {
            bestEffort { stagedChannel.close() }
            bestEffort { stageLedger.abort(created.ticket) }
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
        val file: File, val target: File, val evidence: CutOutput, val modifiedMillis: Long?,
        val ticket: MoltStageLedger.Ticket
    )

    /**
     * Native no-replace rename first, then an exclusive hard link, then CREATE_NEW copy.
     * Runtime errors other than a positive unsupported result must not route to another write.
     */
    private fun publishWithoutReplacing(staged: StagedOutput, root: File, reserve: Long, outputDevice: Long, outputUnit: Long) {
        val (src, dst, evidence) = staged
        val relative = evidence.relativePath
        if (src.parentFile != dst.parentFile || resolveSafeChild(root, relative) != dst ||
            Files.isSymbolicLink(src.toPath())
        ) {
            throw LowSpaceException(LowSpaceFailure.UNSAFE_DESTINATION, "Destination changed while extracting")
        }
        requireDirectOutputVolume(checkNotNull(dst.parentFile), outputDevice)
        if (!Files.notExists(dst.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            throw LowSpaceException(LowSpaceFailure.OVERWRITE_CONFLICT, "Destination is no longer empty: $relative")
        }
        val ticket = staged.ticket
        val sourceIdentity = ticket.identity
        if (ticket.file != src || ticket.target != dst || ticket.length != evidence.length) {
            throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "Molt staging ticket does not match publication")
        }
        stageLedger.preparePublish(ticket, evidence.digest, staged.modifiedMillis)
        if (src.length() != evidence.length || directNamedIdentity(src) != sourceIdentity) {
            throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "Molt staged source changed before publication")
        }
        fun published() {
            // A provider may assign a different synthetic inode after rename.
            // The independent output digest proof remains mandatory before
            // any source cut, while temp unlink uses its original identity.
            bestEffort { stageLedger.forgetPublished(ticket) }
        }
        fun checkedTempUnlink() {
            if (Files.isSymbolicLink(src.toPath()) || src.canonicalFile != src ||
                    fileIdentity(src) != sourceIdentity.toString()) {
                throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Molt staged name changed during publication")
            }
            Files.delete(src.toPath())
            published()
        }
        val path = dst.toPath()
        when (renameNoReplace?.invoke(src, dst) ?: RENAME_UNAVAILABLE) {
            RENAME_OK -> { published(); return }
            RENAME_EXISTS -> throw LowSpaceException(LowSpaceFailure.OVERWRITE_CONFLICT, "File already exists: $relative")
            RENAME_UNAVAILABLE -> Unit
            else -> throw LowSpaceException(LowSpaceFailure.IO_ERROR, "Atomic publication was not confirmed: $relative")
        }
        try {
            Files.createLink(path, src.toPath())
            // Publication succeeded. A temp unlink error must not trigger another write.
            checkedTempUnlink()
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

        if (queryFreeBytes(checkNotNull(dst.parentFile)) < safeAdd(reserve, blockBytes(evidence.length, outputUnit))) {
            throw LowSpaceException(LowSpaceFailure.INSUFFICIENT_SPACE, "This storage needs room for a temporary copy of $relative")
        }
        try {
            MoltExclusiveOutput.create(dst).use { created ->
                var completed = false
                try {
                    // Read the exact stage from a pinned descriptor. A path
                    // substitution cannot feed another file to CREATE_NEW.
                    val digest = sha256Digest()
                    val buffer = ByteArray(IO_BUFFER_SIZE)
                    try {
                        openDirectLowSpaceArchive(src, writable = false, expectedIdentity = sourceIdentity.toString()).use { input ->
                            if (input.length != evidence.length || !input.verifyNamedSource()) {
                                throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "Staged file changed: $relative")
                            }
                            var copied = 0L
                            while (copied < evidence.length) {
                                val count = minOf(buffer.size.toLong(), evidence.length - copied).toInt()
                                input.readFully(copied, buffer, 0, count)
                                digest.update(buffer, 0, count)
                                created.stream.write(buffer, 0, count)
                                copied += count
                            }
                            if (input.length != evidence.length || !input.verifyNamedSource() ||
                                digest.digest().toHex() != evidence.digest
                            ) throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "Staged payload changed while copying: $relative")
                        }
                    } finally {
                        buffer.fill(0)
                    }
                    created.stream.flush()
                    created.restoreModifiedTime(staged.modifiedMillis, evidence.length)
                    created.sync()
                    if (!created.verifyNamed(evidence.length)) throw LowSpaceException(
                        LowSpaceFailure.VERIFY_FAILED, "Copied output changed: $relative"
                    )
                    completed = true
                } finally {
                    // The actual Android O_EXCL descriptor pins ownership.
                    // Never delete an uncertain partial or a completed copy;
                    // JVM host cannot prove descriptor identity for deletion.
                    if (!completed) bestEffort { created.removeIncompleteIfOwned() }
                }
            }
            checkedTempUnlink()
        } catch (e: FileAlreadyExistsException) {
            throw LowSpaceException(LowSpaceFailure.OVERWRITE_CONFLICT, "File already exists: $relative", e)
        }
    }

    private fun verifyCutOutputs(
        root: File, intent: CutIntent, isCancelled: () -> Boolean = { false }, beforeTruncate: Boolean = false
    ): List<MoltPublishedOutput?> {
        val outputs = intent.outputs ?: return emptyList()
        val archive = File(intent.archivePath)
        val sourceDevice = archiveAccess?.device ?: directNamedIdentity(archive).device
        val stamps = verifyRecordedOutputs(root, archive, outputs, checkedOutputDevice(root, intent.mappedOutputId, sourceDevice), isCancelled,
            captureStamps = beforeTruncate, syncOutputs = beforeTruncate, sourceId = intent.sourceId)
        if (beforeTruncate) {
            // Recovery accepts a byte-identical restored output. Its directory entry
            // need not be the one that was synced before the WAL was written.
            syncOutputDirectories(root, outputs.mapTo(linkedSetOf()) {
                checkNotNull(resolveSafeChild(root, it.relativePath).parentFile)
            })
        }
        return stamps
    }

    private fun verifyRecordedOutputs(
        root: File, archive: File, outputs: List<CutOutput>, outputDevice: Long,
        isCancelled: () -> Boolean = { false }, captureStamps: Boolean = false, sourceAbsent: Boolean = false,
        syncOutputs: Boolean = false,
        sourceId: String? = null
    ): List<MoltPublishedOutput?> {
        val stamps = if (captureStamps) arrayOfNulls<MoltPublishedOutput>(outputs.size) else null
        val threads = if (outputs.sumOf { it.length } >= 256 * 1024) limits.workerThreads else 1
        MoltWorkers.forEach(outputs.indices.toList(), threads) { index ->
            val recorded = outputs[index]
            checkCancellation(isCancelled)
            val target = resolveSafeChild(root, recorded.relativePath)
            if (sourceAbsent && !Files.notExists(archive.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "An archive now occupies the completed path")
            }
            if (!sourceAbsent &&
                ((MoltSplitArchiveAccess.isFirst(archive.name) &&
                    reservesSplitPath(archive, target, sourceId)) ||
                    (sourceId?.let(MoltClassicZipAccess::isClassicIdentity) == true &&
                        reservesClassicPath(archive, target, sourceId)))
            ) throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "Output occupies a reserved volume name")
            if (!sourceAbsent && !recorded.isDirectory && target.isFile && outputAliasesArchive(target, archive, sourceId)) {
                throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "Output aliases the source archive")
            }
            if (stamps != null) stamps[index] = MoltPublishedOutput.beforeHash(target, recorded.isDirectory)
            val actual = outputEvidence(root, recorded.relativePath, recorded.isDirectory, recorded.length, isCancelled,
                stamp = stamps?.get(index), syncIfDigest = if (syncOutputs) recorded.digest else null)
            requireDirectOutputVolume(target, outputDevice)
            if (actual != recorded) {
                throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "Output changed before shrinking: ${recorded.relativePath}")
            }
        }
        return stamps?.asList() ?: emptyList()
    }

    private fun outputEvidence(
        root: File, relative: String, directory: Boolean, size: Long, isCancelled: () -> Boolean,
        stamp: MoltPublishedOutput? = null, syncIfDigest: String? = null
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
        return CutOutput(relative, false, size, hashFile(file, size, isCancelled, stamp, syncIfDigest))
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
        val split = src.splitAccess
        val classic = src.classicAccess
        val namedMatches = if (split != null) split.archive == archive && split.verifyNamedSource()
            else if (classic != null) classic.archive == archive && classic.verifyNamedSource()
            else recordedSourceMatches(archive, sourceId) && archiveSizeForProgress(archive) == size
        if (src.length != size || src.identity() != sourceId || !namedMatches) {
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

    private data class SevenZRecoveryEvidence(val headerKdf: Int?, val retainedIndexSha: String)

    private fun sevenZIndexDigest(entries: List<StoredMember>): String {
        val canonical = LowSpaceSevenZ.index(entries)
        return try { sha256Hex(canonical) } finally { canonical.fill(0) }
    }

    /** A reversible 7z WAL may not authorize truncation based solely on a
     * self-consistent digest of an arbitrary output file. Prove the exact
     * removed physical suffix and its decoded logical members (including
     * directories/empty files), using one bounded stream per solid folder.
     * Also authenticate retained encrypted folders for a visible-name redo.
     * Once old ciphertext has durably retired only the prior verified cut
     * may be completed; byte-only rollback remains a separate operation. */
    private fun verifySevenZRecoveryMembers(
        source: RandomAccessSource, layout: StoredArchive, intent: CutIntent, password: ByteArray?, isCancelled: () -> Boolean
    ) {
        val members = layout.entries
        val retained = intent.remainingEntries
        if (retained !in 0 until members.size || members[retained].substream != 0 ||
            members[retained].memberStartOffset != intent.boundary) {
            throw LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT, "7z cut does not remove an exact original folder boundary")
        }
        val removed = members.subList(retained, members.size).filterNot { it.isDirectory && it.relativePath.isEmpty() }
        val expected = removed.associateBy { it.relativePath }
        val outputs = checkNotNull(intent.outputs)
        val recorded = outputs.associateBy { it.relativePath }
        if (expected.size != removed.size || recorded.size != outputs.size || recorded.keys != expected.keys ||
            expected.any { (path, member) ->
                val proof = recorded.getValue(path)
                proof.isDirectory != member.isDirectory || proof.length != (if (member.isDirectory) 0L else member.size)
            }) throw LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT, "7z output proofs do not cover the removed original members")
        if (members.any { it.encrypted } && (password == null || password.isEmpty())) {
            throw LowSpaceException(LowSpaceFailure.PASSWORD_REQUIRED, "7z recovery requires the original password")
        }
        val cancelled = { checkCancellation(isCancelled) }
        LowSpaceSevenZ.verifyPackedCrcs(source, members, cancelled)
        fun verify(member: StoredMember, digest: String) {
            if (member.isDirectory) return
            val proof = recorded.getValue(member.relativePath)
            if (proof.digest != digest) throw LowSpaceException(
                LowSpaceFailure.VERIFY_FAILED, "7z removed payload does not match its published proof"
            )
        }
        SevenZDecoder(password).use { decoder ->
            var i = 0
            while (i < members.size) {
                cancelled()
                val entry = members[i]
                val folder = entry.sevenZ
                val count = folder?.sizes?.size?.coerceAtLeast(1) ?: 1
                if (count > members.size - i || (i < retained && retained < i + count)) {
                    throw LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT, "7z WAL splits an original solid folder")
                }
                val group = members.subList(i, i + count)
                val removedGroup = i >= retained
                if (removedGroup || entry.encrypted) {
                    if (folder?.streamCodec != null) {
                        var digest = sha256Digest()
                        LowSpaceSevenZ.streamMembers(source, group, decoder.keys, cancelled,
                            begin = { digest = sha256Digest() },
                            write = { _, bytes, off, len -> if (removedGroup) digest.update(bytes, off, len) },
                            finish = { if (removedGroup) verify(it, digest.digest().toHex()) })
                    } else {
                        for (member in group) {
                            cancelled()
                            if (!member.isDirectory) {
                                // Includes direct Copy and empty files; the
                                // same bounded reader/CRC as fresh staging.
                                val digest = hashMember(source, member, password, decoder, isCancelled)
                                if (removedGroup) verify(member, digest)
                            }
                        }
                    }
                }
                i += count
            }
        }
        cancelled()
    }

    private fun decodeMember(source: RandomAccessSource, entry: StoredMember, password: ByteArray?, decoder: SevenZDecoder): ByteArray? = when {
        entry.sevenZ?.direct == false -> decoder.decode(source, entry, password)
        entry.rar5Encoded -> LowSpaceRarFormat.decodeBlock(source, entry, password, legacy = false)
        entry.encrypted -> LowSpaceRarFormat.decodeBlock(source, entry, password, legacy = true)
        entry.rar29Compressed -> LowSpaceRarFormat.decode(source, entry)
        else -> null
    }

    private fun verifyEncryptedRarCopy(
        source: RandomAccessSource, entry: StoredMember, password: ByteArray?,
        checkCancelled: () -> Unit, consume: (ByteArray, Int, Int) -> Unit
    ) {
        val target = checkNotNull(entry.rarCopySource)
        val proof = checkNotNull(target.verifier)
        checkCancelled()
        if (password == null || password.isEmpty()) throw LowSpaceException(
            LowSpaceFailure.PASSWORD_REQUIRED, "RAR file-copy reference requires a password"
        )
        if (!entry.encrypted || !target.encoded ||
            com.kerneldroid.karchiver.data.RustBridge.lowspaceDecodeRar5(proof, 0, password)?.isEmpty() != true
        ) throw LowSpaceException(LowSpaceFailure.WRONG_PASSWORD, "RAR5 file-copy credential or keyed checksum failed")
        checkCancelled()
        val sourceMember = StoredMember(entry.relativePath, false, target.memberStartOffset,
            target.dataOffset, target.size, target.memberEndOffset, rar5Encoded = true, encrypted = true)
        LowSpaceRarFormat.streamSeekable(source, sourceMember, password, checkCancelled, consume)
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
        entry.rarCopySource?.let { target ->
            // Never follow a filesystem path; the validated earlier archive
            // member supplies every byte of a normal independent output file.
            if (target.size != entry.size || target.dataOffset < target.memberStartOffset ||
                target.memberEndOffset > entry.memberStartOffset || target.dataOffset > target.memberEndOffset ||
                (!target.encoded && target.memberEndOffset - target.dataOffset != target.size)) {
                throw LowSpaceException(LowSpaceFailure.BAD_FORMAT, "Invalid RAR5 file-copy source extent")
            }
            if (target.verifier != null) {
                verifyEncryptedRarCopy(source, entry, password, { checkCancellation(isCancelled) }, consume)
                return
            }
            if (target.encoded) {
                // Decode the original independent member in a virtual archive.
                // Never substitute the materialized destination or a redirect
                // record for the CRC-bound packed source.
                val sourceMember = StoredMember(
                    entry.relativePath, false, target.memberStartOffset,
                    target.dataOffset, target.size, target.memberEndOffset,
                    crc32 = target.crc32, rar5Encoded = true
                )
                LowSpaceRarFormat.streamSeekable(
                    source, sourceMember, null, { checkCancellation(isCancelled) }, consume
                )
                return
            }
            val crc = CRC32()
            var at = 0L
            while (at < target.size) {
                checkCancellation(isCancelled)
                val n = minOf(buffer.size.toLong(), target.size - at).toInt()
                source.readFully(target.dataOffset + at, buffer, 0, n)
                crc.update(buffer, 0, n)
                consume(buffer, 0, n)
                at += n
            }
            verifyStoredCrc(crc, target.crc32)
            return
        }
        if (entry.rarStoredParts != null) {
            MoltRar5Volumes.stream(source, entry, buffer, { checkCancellation(isCancelled) }, consume, password)
            return
        }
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

    private fun hashFile(file: File, expectedSize: Long, isCancelled: () -> Boolean = { false },
                         stamp: MoltPublishedOutput? = null, syncIfDigest: String? = null): String =
        MoltPublishedOutput.hashPinned(file, expectedSize, { checkCancellation(isCancelled) }, stamp,
            syncIfDigest = syncIfDigest, sync = syncMatchedOutput)


    private fun cleanupTempFiles(pendingMoves: List<StagedOutput>) {
        for (output in pendingMoves) {
            bestEffort { stageLedger.abort(output.ticket) }
        }
    }

    // A conflict near the start of an archive would otherwise surface only after
    // earlier cuts. Recheck at publication as the destination can change mid-job.
    private inner class OutputPreflight(
        private val root: File,
        private val archive: File,
        private val outputDevice: Long,
        private val sourceId: String,
        private val isCancelled: () -> Boolean
    ) {
        private val files = HashSet<String>()
        private val directories = HashSet<String>()
        private val empty = Files.newDirectoryStream(root.toPath()).use { !it.iterator().hasNext() }
        private val journalScope = journal.mayContainJournal(root)
        private val classicSource = MoltClassicZipAccess.parseIdentity(sourceId) != null

        fun check(path: String, directory: Boolean, size: Long, sourceDigest: () -> String) {
            checkCancellation(isCancelled)
            if (path.isEmpty()) return
            val reserved = File(root, path)
            // Reserve existing and prospective numbered source paths,
            // including an implicit ancestor of an output member.
            if ((MoltSplitArchiveAccess.isFirst(archive.name) &&
                    reservesSplitPath(archive, reserved, sourceId)) ||
                (classicSource && reservesClassicPath(archive, reserved, sourceId))
            ) conflict(path)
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
                requireDirectOutputVolume(ancestor, outputDevice)
                return
            }
            requireDirectOutputVolume(target, outputDevice)
            if (directory) {
                if (!target.isDirectory) conflict(path)
            } else if (!target.isFile || target.length() != size || outputAliasesArchive(target, archive, sourceId) ||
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
            throw LowSpaceException(LowSpaceFailure.UNSAFE_DESTINATION, "Path escapes destination: $relativePath")
        }
        return candidate
    }

    private inline fun <T> withRecoveryCredentials(password: CharArray?, action: (CharArray?, ByteArray?) -> T): T {
        val chars = password?.copyOf()
        val utf8 = chars?.let(::encodeUtf8Wiped)
        return try {
            action(chars, utf8)
        } finally {
            chars?.fill('\u0000')
            utf8?.fill(0)
        }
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

    // Larger projected TAR markers need both durable WAL patches (the new
    // bytes and the overwritten original window) before any cut. Do not
    // change the established reserve for historic small markers.
    private fun projectedTarWal(cut: MoltFrame.FrameCut?): Long {
        val bytes = cut?.marker?.size ?: return 0L
        return if (bytes > MoltFrame.maxLabelTrailer)
            2L * blockBytes(bytes.toLong(), MoltPartialAllocation.forDirectory(journalDir)) else 0L
    }

    private fun computeReserveBytes(cdSize: Long, archiveSize: Long): Long {
        val dynamic = (archiveSize / 100L).coerceAtMost(MAX_RESERVE_BYTES)
        return maxOf(MIN_RESERVE_BYTES, cdSize * 2L + dynamic)
    }

    private fun stagingBytes(payload: Long, unit: Long = STORAGE_BLOCK): Long =
        blockBytes(safeAdd(payload, MoltStageLedger.MARKER_BYTES.toLong()), unit)

    private fun markerAllowance(sizes: Sequence<Long>, maximum: Int, unit: Long = STORAGE_BLOCK): Long =
        sizes.count { stagingBytes(it, unit) > blockBytes(it, unit) }.coerceAtMost(maximum).toLong() * unit

    private fun safeAdd(a: Long, b: Long): Long {
        val sum = a + b
        return if (sum < 0L) Long.MAX_VALUE else sum
    }

    private fun queryFreeBytes(dir: File): Long {
        var target: File? = dir
        while (target != null && !target.exists()) {
            target = target.parentFile
        }
        val actual = runCatching { availableStorageBytes(target ?: dir) }.getOrDefault(0L)
        return availableSpaceCeiling?.let { minOf(actual, it.coerceAtLeast(0L)) } ?: actual
    }

    private fun reservesSplitPath(archive: File, output: File, sourceId: String? = null): Boolean {
        val vector = (sourceId ?: expectedDirectIdentity)?.let(MoltSplitArchiveAccess::parseIdentity)
            ?: explicitVolumePaths?.let { MoltSplitArchiveAccess.explicitIdentity(archive, it) }
        return vector?.reserves(archive, output) ?: MoltSplitArchiveAccess.reservesNumberedPath(archive, output)
    }

    private fun reservesClassicPath(archive: File, output: File, sourceId: String? = null): Boolean {
        val vector = (sourceId ?: expectedDirectIdentity)?.let(MoltClassicZipAccess::parseIdentity)
            ?: explicitVolumePaths?.let { MoltClassicZipAccess.explicitIdentity(archive, it) }
        return vector?.reserves(archive, output) ?: MoltClassicZipAccess.containsPotentialVolumeName(archive, output)
    }

    private fun requireMappedRoot(destination: File, expected: String): DirectSourceIdentity {
        val current = runCatching { MoltSplitArchiveAccess.directoryIdentity(destination) }.getOrNull()
        if (current == null || current.toString() != expected) differentVolume()
        return current
    }

    private fun checkedOutputDevice(destination: File, mappedId: String?, anchorDevice: Long): Long =
        mappedId?.let { requireMappedRoot(destination, it).device } ?: anchorDevice

    private fun differentVolume(): Nothing = throw LowSpaceException(LowSpaceFailure.DIFFERENT_VOLUME,
        "Destination must remain on its authorized source volume")

    private fun requireReclaimVolume(archive: File, destDir: File, sourceId: String? = null,
                                     mappedId: String? = null): Long {
        val dest = destDir.canonicalFile
        journal.requirePayloadPath(dest)
        if (archiveAccess == null && (
                (MoltSplitArchiveAccess.isFirst(archive.name) && reservesSplitPath(archive.canonicalFile, dest, sourceId)) ||
                (MoltClassicZipAccess.isFinal(archive.name) &&
                    ((sourceId ?: expectedDirectIdentity)?.let(MoltClassicZipAccess::isClassicIdentity) == true ||
                        explicitVolumePaths != null) && reservesClassicPath(archive.canonicalFile, dest, sourceId))
            )
        ) throw LowSpaceException(LowSpaceFailure.OVERWRITE_CONFLICT, "Destination would be a numbered source volume")
        val parent = generateSequence(dest) { it.parentFile }.firstOrNull { it.exists() }
            ?: throw LowSpaceException(LowSpaceFailure.IO_ERROR, "Destination volume cannot be identified")
        if (!parent.isDirectory) {
            throw LowSpaceException(LowSpaceFailure.OVERWRITE_CONFLICT, "Destination is not a directory")
        }
        val sourceDevice = if (archiveAccess == null) directNamedIdentity(archive.canonicalFile).device else {
            selectedArchive(archive) // Do not stat the source path under the app UID.
            archiveAccess.device
        }
        val actual = deviceNumber(parent)
        if (sourceId != null) {
            // A v1-v6 WAL never authorized a different output device. A v7
            // WAL must still name the exact original directory on a selected part.
            if (mappedId == null) {
                if (actual != sourceDevice) differentVolume()
            } else if (archiveAccess != null || mappedOutputRoot(sourceId, mappedId) == null ||
                requireMappedRoot(dest, mappedId).device != actual) differentVolume()
        } else if (actual != sourceDevice) {
            if (archiveAccess != null) differentVolume()
            val id = expectedDirectIdentity ?: explicitVolumePaths?.let {
                directMoltNamedIdentity(archive.canonicalFile, null, it)
            }
            if (id?.let(::parseMoltVolumeIdentity)?.explicitBindings?.any { it.fileId.device == actual } != true)
                differentVolume()
        }
        return actual
    }

    private fun requireDirectOutputVolume(file: File, outputDevice: Long) {
        if (deviceNumber(file) != outputDevice) {
            throw LowSpaceException(LowSpaceFailure.DIFFERENT_VOLUME, "An output crosses the authorized destination volume")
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

    /** Track cumulative allocation evidence across a decreasing sequence of
     * feasible physical EOF projections. No cut, no credit; each retired
     * anchor block can be counted at most once. */
    private class AnchorPeak(initialSize: Long) {
        private var previousSize = initialSize
        private var credited = 0L

        fun advance(nextSize: Long, cumulative: Long?): Long {
            if (cumulative == null || nextSize >= previousSize || cumulative < credited) return 0L
            val delta = cumulative - credited
            previousSize = nextSize
            credited = cumulative
            return delta
        }
    }

    /**
     * Estimate sequential high-water use in physical tail order. Credit only whole blocks of
     * source data and charge whole blocks for output; live space remains authoritative.
     */
    private class ReversePeak(private val outputUnit: Long = STORAGE_BLOCK) {
        var outputBytes = 0L
            private set
        var peakBytes = 0L
            private set
        var copyPeakBytes = 0L
            private set
        private var reclaimedBytes = 0L

        fun append(output: Long, reclaimed: Long, copyBytes: Long = output, temporary: Long = 0) {
            val rounded = blockBytes(output, outputUnit)
            outputBytes += rounded
            peakBytes = maxOf(peakBytes, outputBytes - reclaimedBytes + temporary)
            copyPeakBytes = maxOf(copyPeakBytes, outputBytes - reclaimedBytes + temporary + blockBytes(copyBytes, outputUnit))
            credit(reclaimed)
        }

        fun credit(reclaimed: Long) {
            reclaimedBytes += (reclaimed / STORAGE_BLOCK) * STORAGE_BLOCK
        }
    }

    private fun selectedArchive(file: File): File {
        val access = archiveAccess
        if (explicitVolumePaths != null && (access != null ||
            !(MoltSplitArchiveAccess.isFirst(file.name) || MoltClassicZipAccess.isFinal(file.name)))) {
            throw LowSpaceException(LowSpaceFailure.MULTI_VOLUME, "Explicit volume map requires direct access and a first raw or final classic ZIP source")
        }
        if (MoltSplitArchiveAccess.isDottedPart(file.name) && !MoltSplitArchiveAccess.isFirst(file.name)) {
            throw LowSpaceException(LowSpaceFailure.MULTI_VOLUME, "Select the first numbered archive volume")
        }
        if (MoltSplitArchiveAccess.isFirst(file.name) && Files.isSymbolicLink(file.toPath())) refuseSource()
        if (MoltClassicZipAccess.isDataPart(file.name)) {
            throw LowSpaceException(LowSpaceFailure.MULTI_VOLUME, "Select the final classic ZIP volume (.zip)")
        }
        if (MoltClassicZipAccess.isFinal(file.name) && Files.isSymbolicLink(file.toPath()) &&
            (explicitVolumePaths != null || expectedDirectIdentity?.let(MoltClassicZipAccess::isClassicIdentity) == true ||
                MoltClassicZipAccess.candidate(file.canonicalFile) || MoltClassicZipAccess.hasDataSibling(file.canonicalFile))) refuseSource()
        val selected = if (access == null) file.canonicalFile else {
            if (!access.archive.isAbsolute || file.absolutePath != access.archive.path) {
                throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Selection does not name the authorized archive")
            }
            access.archive
        }
        journal.requirePayloadPath(selected)
        return selected
    }

    private fun recordedArchiveSize(archive: File, sourceId: String?): Long =
        if (sourceId?.let(MoltClassicZipAccess::isClassicIdentity) == true)
            runCatching { MoltClassicZipAccess.namedSize(archive, sourceId) - 4 }.getOrDefault(0L)
        else if (sourceId?.let(MoltSplitArchiveAccess::isSplitIdentity) == true)
            runCatching { MoltSplitArchiveAccess.namedSize(archive, sourceId) }.getOrDefault(0L)
        else archiveSizeForProgress(archive)

    private fun archiveSizeForProgress(archive: File): Long {
        val access = archiveAccess ?: return if (MoltSplitArchiveAccess.isFirst(archive.name)) {
            runCatching { MoltSplitArchiveAccess.namedSize(archive.canonicalFile, expectedDirectIdentity, explicitVolumePaths) }.getOrDefault(0L)
        } else if (expectedDirectIdentity?.let(MoltClassicZipAccess::isClassicIdentity) == true ||
            (explicitVolumePaths != null && MoltClassicZipAccess.isFinal(archive.name)) ||
            MoltClassicZipAccess.candidate(archive.canonicalFile)) {
            runCatching { MoltClassicZipAccess.namedSize(archive.canonicalFile, expectedDirectIdentity, explicitVolumePaths) - 4 }.getOrDefault(0L)
        } else archive.length()
        return if (archive.absolutePath == access.archive.path) {
            runCatching { access.length }.getOrDefault(0L)
        } else 0L
    }

    private fun recordedSourceMatches(archive: File, expectedId: String): Boolean {
        val access = archiveAccess ?: return if (MoltSplitArchiveAccess.isSplitIdentity(expectedId)) {
            runCatching {
                MoltSplitArchiveAccess.boundIdentity(archive, expectedId, explicitVolumePaths).toString() == expectedId
            }.getOrDefault(false)
        } else if (MoltClassicZipAccess.isClassicIdentity(expectedId)) {
            runCatching { MoltClassicZipAccess.boundIdentity(archive, expectedId, explicitVolumePaths).toString() == expectedId }.getOrDefault(false)
        } else !MoltSplitArchiveAccess.isDottedPart(archive.name) && !MoltClassicZipAccess.isDataPart(archive.name) && expectedId.count { it == ':' } == 1 &&
            runCatching { directNamedIdentity(archive).toString() == expectedId }.getOrDefault(false)
        return archive == access.archive && access.identity == expectedId && access.verifyNamedSource()
    }

    private fun outputAliasesArchive(output: File, archive: File, sourceId: String? = null): Boolean {
        val access = archiveAccess ?: return if (MoltSplitArchiveAccess.isFirst(archive.name)) {
            // The pinned selection identity is immutable throughout the cut.
            // Source mutation separately checks the complete live sibling
            // census; no expensive directory scan is needed for each output.
            val vector = (sourceId ?: expectedDirectIdentity)?.let(MoltSplitArchiveAccess::parseIdentity)
                ?: MoltSplitArchiveAccess.boundIdentity(archive, null, explicitVolumePaths)
            // Reserve all recorded source paths even if a name was replaced
            // with another inode. Also reject aliases to any pinned part
            // that an outside writer moved to some other path.
            vector.reserves(archive, output) ||
                fileIdentity(output).let { outputId -> vector.inodes.indices.any { outputId == vector.partIdentity(it) } }
        } else if ((sourceId ?: expectedDirectIdentity)?.let(MoltClassicZipAccess::isClassicIdentity) == true ||
            (sourceId == null && expectedDirectIdentity == null &&
                ((explicitVolumePaths != null && MoltClassicZipAccess.isFinal(archive.name)) || MoltClassicZipAccess.candidate(archive)))) {
            val vector = (sourceId ?: expectedDirectIdentity)?.let(MoltClassicZipAccess::parseIdentity)
                ?: MoltClassicZipAccess.boundIdentity(archive, null, explicitVolumePaths)
            vector.reserves(archive, output) ||
                fileIdentity(output).let { outputId -> vector.inodes.indices.any { outputId == vector.partIdentity(it) } }
        } else Files.isSameFile(output.toPath(), archive.toPath())
        return fileIdentity(output) == "${access.device}:${access.inode}"
    }

    private fun CutIntent.classicRecovery() =
        classic?.let { MoltClassicZipAccess.Recovery(it, boundary, oldSize, newSize) }
    private fun LowSpaceZipJournal.Metadata.classicRecovery() =
        classic?.let { MoltClassicZipAccess.Recovery(it, boundary, oldSize, newSize) }
    private fun LowSpaceZipJournal.PendingRecord.classicRecovery() =
        classic?.let { MoltClassicZipAccess.Recovery(it, boundary, oldSize, newSize) }

    private fun openArchive(
        file: File, writable: Boolean, recordedIdentity: String? = null, splitCapacity: Long? = null,
        classicRecovery: MoltClassicZipAccess.Recovery? = null
    ): MutableSource {
        selectedArchive(file)
        val access = archiveAccess
        if (access == null) {
            if (!file.isFile) throw LowSpaceException(LowSpaceFailure.BAD_FORMAT, "Archive file not found")
            if (recordedIdentity != null && expectedDirectIdentity != null && recordedIdentity != expectedDirectIdentity) {
                refuseSource()
            }
            val boundIdentity = recordedIdentity ?: expectedDirectIdentity
            val initialLengths = if (recordedIdentity == null) expectedVolumeLengths else null
            if (initialLengths != null && (initialLengths.size !in 2..MoltSplitArchiveAccess.MAX_PARTS ||
                    initialLengths.any { it < 0L } ||
                    (explicitVolumePaths == null && boundIdentity?.let(::parseMoltVolumeIdentity) == null))) refuseSource()
            if (classicRecovery != null || boundIdentity?.let(MoltClassicZipAccess::isClassicIdentity) == true ||
                (explicitVolumePaths != null && MoltClassicZipAccess.isFinal(file.name)) || MoltClassicZipAccess.candidate(file)) {
                if (splitCapacity != null || (boundIdentity != null && !MoltClassicZipAccess.isClassicIdentity(boundIdentity)))
                    refuseSource()
                return PinnedSource(MoltClassicZipAccess.openMapped(file, writable, boundIdentity,
                    classicRecovery?.cut, classicRecovery?.boundary ?: 0, classicRecovery?.oldSize ?: 0,
                    classicRecovery?.newSize ?: 0, explicitVolumePaths, initialLengths, journal::requirePayloadPath), writable, owned = true)
            }
            if (MoltClassicZipAccess.hasDataSibling(file)) {
                throw LowSpaceException(LowSpaceFailure.MULTI_VOLUME, "Ambiguous classic ZIP set; final directory is not the admitted profile")
            }
            if (MoltSplitArchiveAccess.isFirst(file.name)) {
                if (recordedIdentity != null && !MoltSplitArchiveAccess.isSplitIdentity(recordedIdentity)) refuseSource()
                return PinnedSource(MoltSplitArchiveAccess.openMapped(file, writable,
                    recordedIdentity ?: expectedDirectIdentity, splitCapacity, explicitVolumePaths, initialLengths, journal::requirePayloadPath),
                    writable, owned = true)
            }
            if (initialLengths != null || splitCapacity != null || (recordedIdentity != null && MoltSplitArchiveAccess.isSplitIdentity(recordedIdentity))) {
                refuseSource()
            }
            val single = openDirectLowSpaceArchive(file, writable, recordedIdentity ?: expectedDirectIdentity)
            if (writable && single.tryExclusiveLock() == LowSpaceAdvisoryLock.BUSY) {
                single.close()
                throw LowSpaceException(LowSpaceFailure.JOB_PENDING, "Archive is exclusively locked by another operation")
            }
            return PinnedSource(single, writable, owned = true)
        }
        if (expectedVolumeLengths != null || MoltSplitArchiveAccess.isDottedPart(file.name) || splitCapacity != null || classicRecovery != null ||
            (recordedIdentity != null && (MoltSplitArchiveAccess.isSplitIdentity(recordedIdentity) ||
                MoltClassicZipAccess.isClassicIdentity(recordedIdentity)))
        ) throw LowSpaceException(LowSpaceFailure.MULTI_VOLUME, "Split archive requires direct access to every volume")
        if (writable && !access.writable) {
            throw LowSpaceException(LowSpaceFailure.IO_ERROR, "An authorized writable archive descriptor is required")
        }
        if (!access.verifyNamedSource()) {
            throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Authorized archive name or identity changed")
        }
        if (writable && access.tryExclusiveLock() == LowSpaceAdvisoryLock.BUSY) {
            throw LowSpaceException(LowSpaceFailure.JOB_PENDING, "Archive is exclusively locked by another operation")
        }
        return PinnedSource(access, writable)
    }

    private interface MutableSource : RandomAccessSource {
        val splitAccess: MoltSplitArchiveAccess? get() = null
        val classicAccess: MoltClassicZipAccess? get() = null
        val device: Long
        fun identity(): String
        fun sourceModifiedMillis(): Long? = null
        fun writeFully(offset: Long, buffer: ByteArray, srcOffset: Int, count: Int)
        fun truncate(newLength: Long)
        fun sync()
    }

    private class PinnedSource(
        private val access: LowSpaceArchiveAccess,
        private val writable: Boolean,
        private val owned: Boolean = false
    ) : MutableSource {
        fun directAccess(): LowSpaceArchiveAccess? =
            access.takeIf { owned && it !is MoltSplitArchiveAccess && it !is MoltClassicZipAccess }
        override val length: Long get() = access.length
        override val splitAccess: MoltSplitArchiveAccess? get() = access as? MoltSplitArchiveAccess
        override val classicAccess: MoltClassicZipAccess? get() = access as? MoltClassicZipAccess
        override val device: Long get() = access.device
        override fun identity(): String = access.identity
        override fun sourceModifiedMillis(): Long? = access.sourceModifiedMillis()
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

    internal companion object {
        private val operationLock = ReentrantReadWriteLock()
        private val exclusiveClaim = AtomicBoolean(false)

        private fun tryAcquireExclusive(): Boolean {
            if (operationLock.isWriteLockedByCurrentThread || operationLock.readHoldCount > 0) return false
            if (!exclusiveClaim.compareAndSet(false, true)) return false
            return try {
                operationLock.writeLock().lock()
                true
            } catch (t: Throwable) {
                exclusiveClaim.set(false)
                throw t
            }
        }

        private fun releaseExclusive() {
            try {
                operationLock.writeLock().unlock()
            } finally {
                exclusiveClaim.set(false)
            }
        }



        private const val RENAME_OK = 0
        private const val RENAME_EXISTS = 1
        private const val RENAME_UNAVAILABLE = 2
        private const val STORAGE_BLOCK = 4096L
        private const val TAR_TRAILER_BYTES = 1024
        internal fun blockBytes(bytes: Long, unit: Long = STORAGE_BLOCK): Long {
            require(unit > 0L)
            if (bytes <= 0L) return 0L
            if (bytes > Long.MAX_VALUE - (unit - 1L)) return Long.MAX_VALUE
            return ((bytes + unit - 1L) / unit) * unit
        }
        private const val IO_BUFFER_SIZE = 256 * 1024
        private const val PROGRESS_INTERVAL_BYTES = 256L * 1024L
        private const val MIN_RESERVE_BYTES = 16L * 1024L * 1024L
        private const val MAX_RESERVE_BYTES = 64L * 1024L * 1024L
    }
}
