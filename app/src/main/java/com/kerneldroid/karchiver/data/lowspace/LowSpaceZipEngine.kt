package com.kerneldroid.karchiver.data.lowspace

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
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
    val usesZip64: Boolean = false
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
    val deleteEmptyZip: Boolean
)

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
 * Original 64-bit, subfolder-aware, batch-shrinking low-space ZIP engine for KArchiver.
 *
 * Extracts contiguous ZIP/ZIP64 archives (STORE & DEFLATE) from the physical end backwards,
 * verifies CRC-32 and byte length of every extracted file before shrinking, commits a compact
 * O(1) binary crash-recovery journal before rewriting the residual central directory, and
 * truncates the archive in place so freed blocks can be reused for subsequent files.
 */
class LowSpaceZipEngine(private val journalDir: File) {

    private val journal = LowSpaceZipJournal(journalDir)

    fun loadPendingJob(): PendingLowSpaceJob? {
        val intent = runCatching { journal.loadIntent() }.getOrNull() ?: return null
        return PendingLowSpaceJob(
            archivePath = intent.archivePath,
            destDir = intent.destDir,
            filesDone = intent.filesDone,
            filesTotal = intent.filesTotal,
            remainingEntries = intent.remainingEntries,
            reclaimedBytes = intent.reclaimedBytes,
            deleteEmptyZip = intent.deleteEmptyZip
        )
    }

    fun discardPendingJob() {
        journal.clear()
    }

    fun inspect(
        archive: File,
        destDir: File,
        availableBytesOverride: Long? = null
    ): LowSpacePlan {
        val freeBytes = availableBytesOverride ?: queryFreeBytes(destDir)
        if (!archive.isFile || !archive.canRead()) {
            return LowSpacePlan(archive, destDir, false, LowSpaceFailure.NOT_ZIP, "Archive unreadable", availableBytes = freeBytes)
        }
        return try {
            RafSource(archive, writable = false).use { src ->
                val parsed = LowSpaceZipFormat.parse(src, verifyLocalHeaders = true)
                var files = 0
                var dirs = 0
                var totalOut = 0L
                var largest = 0L
                for (entry in parsed.physicalEntries) {
                    if (entry.isDirectory) {
                        dirs++
                    } else {
                        files++
                        totalOut += entry.uncompressedSize
                        if (entry.uncompressedSize > largest) largest = entry.uncompressedSize
                    }
                }
                val reserve = computeReserveBytes(parsed.cdSize, parsed.archiveSize)
                val normalNeed = safeAdd(totalOut, reserve)
                val lowNeed = safeAdd(safeAdd(largest, parsed.cdSize), reserve)
                LowSpacePlan(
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
                    usesZip64 = parsed.usesZip64
                )
            }
        } catch (e: LowSpaceException) {
            LowSpacePlan(
                archive = archive,
                destDir = destDir,
                eligible = false,
                failure = e.failure,
                failureDetail = e.message,
                archiveSizeBytes = archive.length(),
                availableBytes = freeBytes
            )
        } catch (e: Exception) {
            LowSpacePlan(
                archive = archive,
                destDir = destDir,
                eligible = false,
                failure = LowSpaceFailure.IO_ERROR,
                failureDetail = e.message,
                archiveSizeBytes = archive.length(),
                availableBytes = freeBytes
            )
        }
    }

    fun resumePendingJob(
        onProgress: (LowSpaceProgress) -> Unit = {},
        isCancelled: () -> Boolean = { false }
    ): LowSpaceRunResult {
        val intent = try {
            journal.loadIntent()
                ?: return LowSpaceRunResult.Failed(LowSpaceFailure.JOURNAL_CORRUPT, "No pending job")
        } catch (e: LowSpaceException) {
            return LowSpaceRunResult.Failed(e.failure, e.message)
        }
        val archive = File(intent.archivePath)
        val destDir = File(intent.destDir)
        onProgress(
            LowSpaceProgress(
                phase = LowSpacePhase.RECOVERING,
                filesDone = intent.filesDone,
                filesTotal = intent.filesTotal,
                currentArchiveSize = archive.length(),
                reclaimedBytes = intent.reclaimedBytes,
                availableBytes = queryFreeBytes(destDir)
            )
        )
        return try {
            recoverIntent(archive, intent)
            if (intent.remainingEntries == 0) {
                finishEmptyArchive(archive, intent.deleteEmptyZip, intent.filesDone, 0L, intent.reclaimedBytes, onProgress)
            } else {
                run(
                    archive = archive,
                    destDir = destDir,
                    deleteEmptyZip = intent.deleteEmptyZip,
                    initialReclaimed = intent.reclaimedBytes,
                    initialFilesDone = intent.filesDone,
                    initialFilesTotal = intent.filesTotal,
                    onProgress = onProgress,
                    isCancelled = isCancelled
                )
            }
        } catch (e: LowSpaceException) {
            LowSpaceRunResult.Failed(e.failure, e.message)
        } catch (e: Exception) {
            LowSpaceRunResult.Failed(LowSpaceFailure.IO_ERROR, e.message)
        }
    }

    fun run(
        archive: File,
        destDir: File,
        deleteEmptyZip: Boolean = true,
        onProgress: (LowSpaceProgress) -> Unit = {},
        isCancelled: () -> Boolean = { false }
    ): LowSpaceRunResult = run(
        archive = archive,
        destDir = destDir,
        deleteEmptyZip = deleteEmptyZip,
        initialReclaimed = 0L,
        initialFilesDone = 0,
        initialFilesTotal = -1,
        onProgress = onProgress,
        isCancelled = isCancelled
    )

    private fun run(
        archive: File,
        destDir: File,
        deleteEmptyZip: Boolean,
        initialReclaimed: Long,
        initialFilesDone: Int,
        initialFilesTotal: Int,
        onProgress: (LowSpaceProgress) -> Unit,
        isCancelled: () -> Boolean
    ): LowSpaceRunResult {
        if (journal.hasPending()) {
            return resumePendingJob(onProgress, isCancelled)
        }
        onProgress(
            LowSpaceProgress(
                phase = LowSpacePhase.SCANNING,
                currentArchiveSize = archive.length(),
                reclaimedBytes = initialReclaimed,
                availableBytes = queryFreeBytes(destDir)
            )
        )
        var filesDone = initialFilesDone
        var bytesExtractedTotal = 0L
        var reclaimed = initialReclaimed
        var totalFiles = initialFilesTotal
        var totalUncompressed = 0L

        return try {
            if (!destDir.exists() && !destDir.mkdirs()) {
                throw LowSpaceException(LowSpaceFailure.IO_ERROR, "Cannot create destination folder")
            }
            if (!destDir.isDirectory) {
                throw LowSpaceException(LowSpaceFailure.IO_ERROR, "Destination is not a directory")
            }
            val destCanonical = destDir.canonicalFile
            val archiveCanonical = archive.canonicalFile
            if (!archiveCanonical.isFile) {
                throw LowSpaceException(LowSpaceFailure.NOT_ZIP, "Archive file not found")
            }

            RafSource(archiveCanonical, writable = true).use { src ->
                val sourceId = fileIdentity(archiveCanonical)
                var parsed = LowSpaceZipFormat.parse(src, verifyLocalHeaders = true)
                val initialCount = parsed.physicalEntries.size
                if (totalFiles < 0) {
                    totalFiles = parsed.physicalEntries.count { !it.isDirectory }
                }
                totalUncompressed = parsed.physicalEntries.sumOf { if (it.isDirectory) 0L else it.uncompressedSize }

                var retained = initialCount
                while (retained > 0) {
                    if (isCancelled()) {
                        onProgress(
                            LowSpaceProgress(
                                phase = LowSpacePhase.PAUSED,
                                filesDone = filesDone,
                                filesTotal = totalFiles,
                                bytesDone = bytesExtractedTotal,
                                bytesTotal = totalUncompressed,
                                currentArchiveSize = src.length,
                                reclaimedBytes = reclaimed,
                                availableBytes = queryFreeBytes(destCanonical)
                            )
                        )
                        return LowSpaceRunResult.Paused(filesDone, totalFiles, reclaimed)
                    }

                    val freeNow = queryFreeBytes(destCanonical)
                    val batchBudget = computeBatchBudget(freeNow)
                    val batch = ArrayList<ZipEntryRecord>()
                    var batchBytes = 0L
                    var idx = retained - 1
                    while (idx >= 0) {
                        val entry = parsed.physicalEntries[idx]
                        if (batch.isNotEmpty()) {
                            if (batch.size >= MAX_BATCH_FILES) break
                            if (!entry.isDirectory && batchBytes + entry.uncompressedSize > batchBudget) break
                        }
                        batch += entry
                        if (!entry.isDirectory) batchBytes += entry.uncompressedSize
                        idx--
                    }

                    // Expand batch until residual size is strictly smaller than current archive size (or retained hits 0).
                    var newRetained = retained - batch.size
                    var trailer = parsed.buildTrailer(newRetained)
                    var boundary = if (newRetained == 0) 0L else parsed.physicalEntries[newRetained].localOffset
                    var newSize = boundary + trailer.size
                    while (newSize >= src.length && newRetained > 0) {
                        newRetained--
                        val extra = parsed.physicalEntries[newRetained]
                        batch += extra
                        if (!extra.isDirectory) batchBytes += extra.uncompressedSize
                        trailer = parsed.buildTrailer(newRetained)
                        boundary = if (newRetained == 0) 0L else parsed.physicalEntries[newRetained].localOffset
                        newSize = boundary + trailer.size
                    }

                    // Check collision upfront for all regular files in this batch before writing any bytes.
                    val preVerifiedFiles = HashSet<String>()
                    for (entry in batch) {
                        if (entry.isDirectory) continue
                        val target = resolveSafeChild(destCanonical, entry.relativePath)
                        if (target.exists()) {
                            if (target.isFile && target.length() == entry.uncompressedSize &&
                                computeFileCrc32(target) == entry.crc32
                            ) {
                                preVerifiedFiles += entry.relativePath
                            } else {
                                throw LowSpaceException(
                                    LowSpaceFailure.OVERWRITE_CONFLICT,
                                    "File already exists: ${entry.relativePath}"
                                )
                            }
                        }
                    }

                    // Extract every entry in this batch and verify CRC-32 + byte length.
                    for (entry in batch) {
                        if (isCancelled()) {
                            return LowSpaceRunResult.Paused(filesDone, totalFiles, reclaimed)
                        }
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
                            val needForFile = entry.uncompressedSize
                            val currentFree = queryFreeBytes(destCanonical)
                            if (currentFree in 1 until needForFile) {
                                throw LowSpaceException(
                                    LowSpaceFailure.INSUFFICIENT_SPACE,
                                    "Not enough space for ${entry.relativePath}"
                                )
                            }
                            extractSingleEntry(src, entry, target, destCanonical) { deltaBytes ->
                                onProgress(
                                    LowSpaceProgress(
                                        phase = LowSpacePhase.EXTRACTING,
                                        currentEntry = entry.relativePath,
                                        filesDone = filesDone,
                                        filesTotal = totalFiles,
                                        bytesDone = bytesExtractedTotal + deltaBytes,
                                        bytesTotal = totalUncompressed,
                                        currentArchiveSize = src.length,
                                        reclaimedBytes = reclaimed,
                                        availableBytes = currentFree
                                    )
                                )
                            }
                        }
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
                                availableBytes = queryFreeBytes(destCanonical)
                            )
                        )
                    }

                    // Commit crash-safe shrink step for the whole verified batch.
                    val oldSize = src.length
                    if (newSize < oldSize) {
                        val oldPatch = LowSpaceZipFormat.readBytes(src, boundary, trailer.size)
                        val reclaimedNow = reclaimed + (oldSize - newSize)
                        val intent = CutIntent(
                            archivePath = archiveCanonical.absolutePath,
                            destDir = destCanonical.absolutePath,
                            sourceId = sourceId,
                            deleteEmptyZip = deleteEmptyZip,
                            boundary = boundary,
                            oldSize = oldSize,
                            newSize = newSize,
                            oldFileSha = sha256Hex(oldPatch),
                            newFileSha = sha256Hex(trailer),
                            suffixSha = "",
                            remainingEntries = newRetained,
                            filesDone = filesDone,
                            filesTotal = totalFiles,
                            reclaimedBytes = reclaimedNow,
                            patch = trailer,
                            oldPatch = oldPatch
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
                                availableBytes = queryFreeBytes(destCanonical)
                            )
                        )
                        journal.saveIntent(intent)
                        applyCut(src, intent)
                        journal.clear()
                        reclaimed = reclaimedNow
                    }

                    retained = newRetained
                    if (retained > 0) {
                        parsed = parsed.retain(retained, src.length)
                    }
                }
            }

            finishEmptyArchive(archiveCanonical, deleteEmptyZip, filesDone, bytesExtractedTotal, reclaimed, onProgress)
        } catch (e: LowSpaceException) {
            onProgress(
                LowSpaceProgress(
                    phase = if (e.failure == LowSpaceFailure.CANCELLED) LowSpacePhase.PAUSED else LowSpacePhase.FAILED,
                    filesDone = filesDone,
                    filesTotal = totalFiles,
                    bytesDone = bytesExtractedTotal,
                    bytesTotal = totalUncompressed,
                    currentArchiveSize = archive.length(),
                    reclaimedBytes = reclaimed,
                    availableBytes = queryFreeBytes(destDir)
                )
            )
            if (e.failure == LowSpaceFailure.CANCELLED) {
                LowSpaceRunResult.Paused(filesDone, totalFiles, reclaimed)
            } else {
                LowSpaceRunResult.Failed(e.failure, e.message)
            }
        } catch (e: Exception) {
            LowSpaceRunResult.Failed(LowSpaceFailure.IO_ERROR, e.message)
        }
    }

    private fun finishEmptyArchive(
        archive: File,
        deleteEmptyZip: Boolean,
        filesDone: Int,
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
                currentArchiveSize = archive.length(),
                reclaimedBytes = reclaimed
            )
        )
        var deleted = false
        var finalReclaimed = reclaimed
        if (deleteEmptyZip && archive.exists() && archive.length() == 22L) {
            finalReclaimed += 22L
            deleted = archive.delete()
            archive.parentFile?.let { fsyncDir(it) }
        }
        journal.clear()
        onProgress(
            LowSpaceProgress(
                phase = LowSpacePhase.COMPLETED,
                filesDone = filesDone,
                filesTotal = filesDone,
                bytesDone = bytesDone,
                bytesTotal = bytesDone,
                currentArchiveSize = if (deleted) 0L else archive.length(),
                reclaimedBytes = finalReclaimed
            )
        )
        return LowSpaceRunResult.Completed(filesDone, bytesDone, finalReclaimed, deleted)
    }

    private fun recoverIntent(archive: File, intent: CutIntent) {
        if (!archive.isFile) {
            throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Archive missing during recovery")
        }
        val currentId = fileIdentity(archive)
        if (currentId != intent.sourceId) {
            throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Archive file identity changed")
        }
        RafSource(archive, writable = true).use { src ->
            applyCut(src, intent)
        }
        journal.clear()
    }

    private fun applyCut(src: RafSource, intent: CutIntent) {
        val currentLen = src.length
        when (currentLen) {
            intent.oldSize -> {
                val now = LowSpaceZipFormat.readBytes(src, intent.boundary, intent.patch.size)
                var firstDiff = 0
                while (firstDiff < now.size && now[firstDiff] == intent.patch[firstDiff]) firstDiff++
                for (i in firstDiff until now.size) {
                    if (now[i] != intent.oldPatch[i] && now[i] != intent.patch[i]) {
                        throw LowSpaceException(
                            LowSpaceFailure.SOURCE_CHANGED,
                            "Unexpected bytes in archive trailer during recovery"
                        )
                    }
                }
                if (firstDiff < intent.patch.size) {
                    src.writeFully(intent.boundary + firstDiff, intent.patch, firstDiff, intent.patch.size - firstDiff)
                }
                src.sync()
                val written = LowSpaceZipFormat.readBytes(src, intent.boundary, intent.patch.size)
                if (sha256Hex(written) != intent.newFileSha) {
                    throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "Residual trailer verification failed")
                }
                src.truncate(intent.newSize)
                src.sync()
            }
            intent.newSize -> {
                val tail = LowSpaceZipFormat.readBytes(src, intent.boundary, intent.patch.size)
                if (sha256Hex(tail) != intent.newFileSha) {
                    throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Truncated archive trailer mismatch")
                }
                // Guarantee durability even if prior process died between ftruncate and fsync.
                src.sync()
            }
            else -> throw LowSpaceException(
                LowSpaceFailure.SOURCE_CHANGED,
                "Archive size ($currentLen) matches neither old (${intent.oldSize}) nor target (${intent.newSize})"
            )
        }
    }

    private fun extractSingleEntry(
        src: RafSource,
        entry: ZipEntryRecord,
        target: File,
        destRoot: File,
        onBytes: (Long) -> Unit
    ) {
        val parent = target.parentFile
            ?: throw LowSpaceException(LowSpaceFailure.UNSAFE_PATH, "Invalid parent folder")
        val tmpFile = File(parent, ".${target.name}.${System.nanoTime()}.kpart")
        val crc = CRC32()
        val inBuf = ByteArray(IO_BUFFER_SIZE)
        val outBuf = ByteArray(IO_BUFFER_SIZE)
        var written = 0L
        var lastReport = 0L
        try {
            FileOutputStream(tmpFile).use { out ->
                if (entry.method == 0) {
                    var offset = 0L
                    while (offset < entry.uncompressedSize) {
                        val toRead = minOf(inBuf.size.toLong(), entry.uncompressedSize - offset).toInt()
                        src.readFully(entry.dataOffset + offset, inBuf, 0, toRead)
                        crc.update(inBuf, 0, toRead)
                        out.write(inBuf, 0, toRead)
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
                            if (inflater.needsInput() && fed < entry.packedSize) {
                                val toRead = minOf(inBuf.size.toLong(), entry.packedSize - fed).toInt()
                                src.readFully(entry.dataOffset + fed, inBuf, 0, toRead)
                                inflater.setInput(inBuf, 0, toRead)
                                fed += toRead
                            }
                            val before = inflater.bytesRead
                            val n = inflater.inflate(outBuf)
                            if (n == 0 && !inflater.finished() && inflater.bytesRead == before) {
                                throw LowSpaceException(
                                    LowSpaceFailure.VERIFY_FAILED,
                                    "Corrupt or stalled DEFLATE stream for ${entry.relativePath}"
                                )
                            }
                            if (n > 0) {
                                if (written + n > entry.uncompressedSize) {
                                    throw LowSpaceException(
                                        LowSpaceFailure.VERIFY_FAILED,
                                        "Decompressed size exceeds declared size for ${entry.relativePath}"
                                    )
                                }
                                crc.update(outBuf, 0, n)
                                out.write(outBuf, 0, n)
                                written += n
                                if (written - lastReport >= PROGRESS_INTERVAL_BYTES) {
                                    lastReport = written
                                    onBytes(written)
                                }
                            }
                        }
                    } catch (e: DataFormatException) {
                        throw LowSpaceException(
                            LowSpaceFailure.VERIFY_FAILED,
                            "Invalid DEFLATE data for ${entry.relativePath}",
                            e
                        )
                    } finally {
                        inflater.end()
                    }
                }
                out.flush()
                out.fd.sync()
            }
            if (written != entry.uncompressedSize || crc.value != entry.crc32) {
                throw LowSpaceException(
                    LowSpaceFailure.VERIFY_FAILED,
                    "CRC or size verification failed for ${entry.relativePath}"
                )
            }
            if (target.exists()) {
                throw LowSpaceException(
                    LowSpaceFailure.OVERWRITE_CONFLICT,
                    "Target appeared during extraction: ${entry.relativePath}"
                )
            }
            try {
                Files.move(tmpFile.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
            } catch (_: Exception) {
                if (!tmpFile.renameTo(target)) {
                    throw LowSpaceException(LowSpaceFailure.IO_ERROR, "Failed to finalize ${entry.relativePath}")
                }
            }
            fsyncDir(parent)
            if (!target.canonicalPath.startsWith(destRoot.canonicalPath + File.separator)) {
                throw LowSpaceException(LowSpaceFailure.UNSAFE_PATH, "Resolved path escaped destination")
            }
        } catch (e: Throwable) {
            runCatching { tmpFile.delete() }
            throw e
        }
    }

    private fun resolveSafeChild(destRoot: File, relativePath: String): File {
        val candidate = File(destRoot, relativePath).canonicalFile
        val rootPrefix = destRoot.canonicalPath.trimEnd(File.separatorChar) + File.separator
        if (!candidate.path.startsWith(rootPrefix)) {
            throw LowSpaceException(LowSpaceFailure.UNSAFE_PATH, "Path escapes destination: $relativePath")
        }
        return candidate
    }

    private fun computeFileCrc32(file: File): Long {
        val crc = CRC32()
        val buf = ByteArray(IO_BUFFER_SIZE)
        FileInputStream(file).use { input ->
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                crc.update(buf, 0, n)
            }
        }
        return crc.value
    }

    private fun computeBatchBudget(availableBytes: Long): Long {
        if (availableBytes <= 0L) return MIN_BATCH_BYTES
        return (availableBytes / 8L).coerceIn(MIN_BATCH_BYTES, MAX_BATCH_BYTES)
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

    private fun fileIdentity(file: File): String {
        return try {
            val dev = Files.getAttribute(file.toPath(), "unix:dev")
            val ino = Files.getAttribute(file.toPath(), "unix:ino")
            "$dev:$ino"
        } catch (_: Throwable) {
            "${file.canonicalPath}:${file.length()}"
        }
    }

    private class RafSource(file: File, writable: Boolean) : RandomAccessSource {
        private val raf = RandomAccessFile(file, if (writable) "rw" else "r")

        override val length: Long get() = raf.length()

        override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
            raf.seek(offset)
            raf.readFully(buffer, dstOffset, count)
        }

        fun writeFully(offset: Long, buffer: ByteArray, srcOffset: Int, count: Int) {
            raf.seek(offset)
            raf.write(buffer, srcOffset, count)
        }

        fun truncate(newLength: Long) {
            raf.setLength(newLength)
        }

        fun sync() {
            raf.fd.sync()
        }

        override fun close() {
            raf.close()
        }
    }

    private companion object {
        const val IO_BUFFER_SIZE = 128 * 1024
        const val PROGRESS_INTERVAL_BYTES = 256L * 1024L
        const val MAX_BATCH_FILES = 32
        const val MIN_BATCH_BYTES = 64L * 1024L
        const val MAX_BATCH_BYTES = 4L * 1024L * 1024L
        const val MIN_RESERVE_BYTES = 16L * 1024L * 1024L
        const val MAX_RESERVE_BYTES = 64L * 1024L * 1024L
    }
}
