package com.kerneldroid.karchiver.data.lowspace

import com.kerneldroid.karchiver.data.RustBridge
import org.json.JSONObject
import java.io.File
import java.nio.CharBuffer
import java.nio.charset.StandardCharsets

/**
 * Typed Kotlin facade over the hardened Rust low-space engine exposed via [RustBridge].
 *
 * Native experimental entry points. Inspection may return `null`. Extraction returns
 * `null` only before native invocation is attempted; an ambiguous reply is a failure.
 * The Android extraction dialog deliberately uses [LowSpaceZipEngine] and its own journal.
 */
object LowSpaceRustBridge {

    data class RestoreOutcome(
        val entriesRestored: Long,
        val restoredSizeBytes: Long,
        val outputPath: String,
    )

    fun isAvailable(): Boolean = RustBridge.isLoaded()

    fun inspect(archive: File, destDir: File, availableBytes: Long): LowSpacePlan? {
        if (!RustBridge.isLoaded()) return null
        val raw = runCatching { RustBridge.lowspaceInspectJson(archive.absolutePath) }.getOrNull()
            ?.takeIf { it.isNotBlank() && it != "{}" }
            ?: return null
        return runCatching {
            val json = JSONObject(raw)
            val fmt = parseFormat(json.optString("format"))
            val strategy = parseStrategy(json.optString("strategy"))
            val failure = json.optString("failure", "").takeIf { it.isNotBlank() }?.let(::parseFailure)
            LowSpacePlan(
                archive = archive,
                destDir = destDir,
                eligible = json.optBoolean("eligible", false),
                failure = failure,
                failureDetail = json.optString("failure_detail", "").takeIf { it.isNotBlank() },
                entryCount = json.optLong("entry_count", 0L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                fileCount = json.optLong("file_count", 0L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                dirCount = json.optLong("dir_count", 0L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                archiveSizeBytes = json.optLong("archive_size_bytes", archive.length()),
                totalUncompressedBytes = json.optLong("total_uncompressed_bytes", 0L),
                largestFileBytes = json.optLong("largest_file_bytes", 0L),
                normalRequiredBytes = json.optLong("normal_required_bytes", 0L),
                lowSpaceRequiredBytes = json.optLong("low_space_required_bytes", 0L),
                availableBytes = availableBytes,
                formatKind = fmt,
                strategy = strategy,
                requiresPassword = json.optBoolean("requires_password", false),
            )
        }.getOrNull()
    }

    fun extract(
        archive: File,
        destDir: File,
        journalDir: File,
        password: CharArray? = null,
        deleteAfter: Boolean = true,
        requirePunchHole: Boolean = true,
    ): LowSpaceRunResult? {
        if (!RustBridge.isLoaded()) return null
        val pwBytes = password?.let {
            val buffer = StandardCharsets.UTF_8.encode(CharBuffer.wrap(it))
            ByteArray(buffer.remaining()).also { bytes ->
                buffer.get(bytes)
                if (buffer.hasArray()) buffer.array().fill(0)
            }
        } ?: ByteArray(0)
        return try {
            val raw = RustBridge.lowspaceExtractJson(
                archivePath = archive.absolutePath,
                destDir = destDir.absolutePath,
                journalDir = journalDir.absolutePath,
                password = pwBytes,
                deleteAfter = deleteAfter,
                requirePunchHole = requirePunchHole,
            )
            if (raw.isBlank()) {
                return LowSpaceRunResult.Failed(
                    LowSpaceFailure.IO_ERROR,
                    "Native response is missing; inspect the existing recovery state before retrying"
                )
            }
            val json = JSONObject(raw)
            if (json.optBoolean("ok", false)) {
                val s = json.getJSONObject("summary")
                LowSpaceRunResult.Completed(
                    filesExtracted = s.optLong("files_extracted", 0L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                    bytesExtracted = s.optLong("bytes_extracted", 0L),
                    bytesReclaimed = s.optLong("bytes_reclaimed", 0L),
                    deletedEmptyZip = s.optBoolean("deleted_empty_archive", false),
                )
            } else {
                val fail = parseFailure(json.optString("failure"))
                LowSpaceRunResult.Failed(
                    failure = fail,
                    detail = json.optString("message", fail.name),
                )
            }
        } catch (t: Throwable) {
            LowSpaceRunResult.Failed(
                failure = LowSpaceFailure.IO_ERROR,
                detail = t.message ?: "native low-space extraction failed",
            )
        } finally {
            pwBytes.fill(0)
        }
    }

    fun restoreZip(
        truncatedArchive: File,
        tailBackup: File,
        outputZip: File,
        expectedTailSha256: String? = null,
    ): Result<RestoreOutcome> {
        if (!RustBridge.isLoaded()) {
            return Result.failure(IllegalStateException("Rust bridge is not loaded"))
        }
        return runCatching {
            val raw = RustBridge.lowspaceRestoreZipJson(
                truncatedPath = truncatedArchive.absolutePath,
                tailPath = tailBackup.absolutePath,
                outputPath = outputZip.absolutePath,
                expectedTailSha256 = expectedTailSha256.orEmpty(),
            )
            val json = JSONObject(raw)
            if (!json.optBoolean("ok", false)) {
                error(json.optString("message", "restore failed"))
            }
            val s = json.getJSONObject("summary")
            RestoreOutcome(
                entriesRestored = s.optLong("entries_restored", 0L),
                restoredSizeBytes = s.optLong("restored_size_bytes", 0L),
                outputPath = s.optString("output_path", outputZip.absolutePath),
            )
        }
    }

    fun supportsPunchHole(dir: File): Boolean {
        if (!RustBridge.isLoaded()) return false
        return runCatching { RustBridge.lowspaceSupportsPunchHole(dir.absolutePath) }.getOrDefault(false)
    }

    /**
     * Releases aligned allocated blocks in `[start, end)` on an open seekable RW descriptor via
     * `fallocate(FALLOC_FL_PUNCH_HOLE | FALLOC_FL_KEEP_SIZE)`. Returns punched bytes (>= 0), or -1.
     */
    fun punchHoleFd(fd: Int, start: Long, end: Long, blockSize: Long = 4096L): Long {
        if (!RustBridge.isLoaded() || fd < 0 || start < 0L || end <= start) return -1L
        return runCatching { RustBridge.lowspacePunchHoleFd(fd, start, end, blockSize) }.getOrDefault(-1L)
    }

    private fun validDenseUnit(unit: Long): Long? =
        unit.takeIf { it in 4096L..1024L * 1024L && it and (it - 1L) == 0L }

    fun denseAllocationFd(fd: Int, dev: Long, ino: Long, length: Long): Long? {
        if (!RustBridge.isLoaded() || fd < 0 || length <= 0L) return null
        return runCatching { validDenseUnit(RustBridge.lowspaceDenseAllocationFd(fd, dev, ino, length)) }.getOrNull()
    }

    fun denseAllocationPath(path: File, dev: Long, ino: Long, length: Long): Long? {
        if (!RustBridge.isLoaded() || length <= 0L) return null
        return runCatching {
            validDenseUnit(RustBridge.lowspaceDenseAllocationPath(path.path, dev, ino, length))
        }.getOrNull()
    }

    fun tryExclusiveLockFd(fd: Int): LowSpaceAdvisoryLock {
        if (!RustBridge.isLoaded() || fd < 0) return LowSpaceAdvisoryLock.UNAVAILABLE
        return when (runCatching { RustBridge.lowspaceTryLockFd(fd) }.getOrDefault(2)) {
            0 -> LowSpaceAdvisoryLock.ACQUIRED
            1 -> LowSpaceAdvisoryLock.BUSY
            else -> LowSpaceAdvisoryLock.UNAVAILABLE
        }
    }

    /** Read F_GETFL on an already-owned FD. Never creates, opens or writes a source. */
    fun descriptorStatusFlagsFd(fd: Int): Int? {
        if (!RustBridge.isLoaded() || fd < 0) return null
        return runCatching { RustBridge.lowspaceDescriptorStatusFlags(fd).takeIf { it >= 0 } }.getOrNull()
    }

    private fun parseFormat(value: String): LowSpaceFormatKind = when (value) {
        "ZIP" -> LowSpaceFormatKind.ZIP
        "TAR" -> LowSpaceFormatKind.TAR
        "TAR_GZ" -> LowSpaceFormatKind.TAR_GZ
        "TAR_BZ2" -> LowSpaceFormatKind.TAR_BZ2
        "TAR_XZ" -> LowSpaceFormatKind.TAR_XZ
        "TAR_ZST" -> LowSpaceFormatKind.TAR_ZST
        "TAR_LZ4" -> LowSpaceFormatKind.TAR_LZ4
        "SEVEN_Z" -> LowSpaceFormatKind.SEVEN_Z
        "RAR" -> LowSpaceFormatKind.RAR
        else -> LowSpaceFormatKind.UNKNOWN
    }

    private fun parseStrategy(value: String): LowSpaceStrategy = when (value) {
        "TAIL_TRUNCATE" -> LowSpaceStrategy.TAIL_TRUNCATE
        "FRONT_PUNCH_HOLE" -> LowSpaceStrategy.FRONT_PUNCH_HOLE
        else -> LowSpaceStrategy.UNSUPPORTED
    }

    private fun parseFailure(value: String): LowSpaceFailure =
        runCatching { LowSpaceFailure.valueOf(value) }.getOrDefault(LowSpaceFailure.IO_ERROR)
}
