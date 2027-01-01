package com.kerneldroid.karchiver.data

import com.kerneldroid.karchiver.data.log.KLog

object RustBridge {
    const val CODE_OK: Int = 0
    const val CODE_CANCELLED: Int = 2

    @Volatile
    private var loaded: Boolean? = null

    @Volatile
    var loadError: Throwable? = null
        private set

    // Logging must never turn a load failure into a different crash (android.util.Log is unavailable in JVM unit tests).
    private fun logLoadFailure(msg: String, e: Throwable) {
        try { KLog.e("RustBridge", msg, e) } catch (_: RuntimeException) { }
    }

    fun isLoaded(): Boolean {
        loaded?.let { return it }
        return synchronized(this) {
            loaded?.let { return@synchronized it }
            val result = try {
                System.loadLibrary("karchiver_rs")
                loadError = null
                true
            } catch (e: UnsatisfiedLinkError) {
                loadError = e
                logLoadFailure("Failed to load native library karchiver_rs", e)
                false
            } catch (e: SecurityException) {
                loadError = e
                logLoadFailure("Security error loading native library karchiver_rs", e)
                false
            }
            loaded = result
            result
        }
    }

    @JvmStatic external fun setLogFile(path: String)
    @JvmStatic external fun compress(taskId: Long, srcPaths: Array<String>, destPath: String, level: Int): Int
    @JvmStatic external fun compressWithPasswordOptions(taskId: Long, srcPaths: Array<String>, destPath: String, level: Int, password: ByteArray, encryptHeader: Boolean): Int
    @JvmStatic external fun compressWithFullOptions(taskId: Long, srcPaths: Array<String>, destPath: String, level: Int, password: ByteArray, encryptHeader: Boolean, splitSizeBytes: Long): Int
    @JvmStatic external fun extract(taskId: Long, archivePath: String, destDir: String): Int
    @JvmStatic external fun extractWithPassword(taskId: Long, archivePath: String, destDir: String, password: ByteArray): Int
    @JvmStatic external fun extractWithLimits(archivePath: String, destDir: String, password: ByteArray, taskId: Long, relaxLimits: Boolean): Int
    @JvmStatic external fun extractFiltered(taskId: Long, archivePath: String, destDir: String, names: Array<String>): Int
    @JvmStatic external fun extractFilteredWithPassword(taskId: Long, archivePath: String, destDir: String, names: Array<String>, password: ByteArray): Int
    @JvmStatic external fun extractFilteredWithLimits(taskId: Long, archivePath: String, destDir: String, names: Array<String>, password: ByteArray, relaxLimits: Boolean): Int
    @JvmStatic external fun listArchiveDetailed(archivePath: String): String
    @JvmStatic external fun listArchiveDetailedWithPassword(archivePath: String, password: ByteArray): String
    @JvmStatic external fun testArchive(taskId: Long, archivePath: String): String
    @JvmStatic external fun testArchiveWithPassword(taskId: Long, archivePath: String, password: ByteArray): String
    @JvmStatic external fun extractFd(taskId: Long, fd: Int, destDir: String, nameHint: String): Int
    @JvmStatic external fun extractWithPasswordFd(taskId: Long, fd: Int, destDir: String, password: ByteArray, nameHint: String): Int
    @JvmStatic external fun listArchiveDetailedFd(fd: Int, nameHint: String): String
    @JvmStatic external fun runArchiveWorker(
        descriptors: IntArray, hint: String, password: ByteArray, operation: Int,
        argument: String, limit: Long, scratch: Int, output: java.nio.ByteBuffer
    ): Int
    @JvmStatic external fun publishIsolatedExtraction(
        taskId: Long, scratch: Int, destination: String, sources: Array<String>,
        names: Array<String>, fields: LongArray, selected: Array<String>,
        replace: Array<String>, relaxed: Boolean
    ): Int
    /** Writes a bounded binary metadata frame into a direct buffer; negative return is a typed failure. */
    @JvmStatic external fun inspectArchiveFd(fd: Int, nameHint: String, password: ByteArray, output: java.nio.ByteBuffer): Int
    /** Reads one member or verification report into a direct buffer; zero is valid member length. */
    @JvmStatic external fun inspectArchiveOperationFd(
        fd: Int,
        nameHint: String,
        password: ByteArray,
        operation: Int,
        entryName: String,
        maxBytes: Long,
        output: java.nio.ByteBuffer
    ): Int
    @JvmStatic external fun listArchiveDetailedWithPasswordFd(fd: Int, password: ByteArray, nameHint: String): String
    @JvmStatic external fun testArchiveFd(taskId: Long, fd: Int, nameHint: String): String
    @JvmStatic external fun testArchiveWithPasswordFd(taskId: Long, fd: Int, password: ByteArray, nameHint: String): String
    @JvmStatic external fun searchArchiveContent(archivePath: String, needle: String, caseSensitive: Boolean, maxBytes: Long, password: ByteArray): String
    @JvmStatic external fun searchArchiveContentFd(fd: Int, needle: String, caseSensitive: Boolean, maxBytes: Long, password: ByteArray, nameHint: String): String
    @JvmStatic external fun deleteArchiveEntries(archivePath: String, names: Array<String>)
    @JvmStatic external fun deleteArchiveEntriesWithPassword(archivePath: String, names: Array<String>, password: ByteArray)
    @JvmStatic external fun deleteArchiveEntriesWithTask(taskId: Long, archivePath: String, names: Array<String>, password: ByteArray)
    @JvmStatic external fun renameArchiveEntry(archivePath: String, from: String, to: String)
    @JvmStatic external fun renameArchiveEntryWithPassword(archivePath: String, from: String, to: String, password: ByteArray)
    @JvmStatic external fun renameArchiveEntryWithTask(taskId: Long, archivePath: String, from: String, to: String, password: ByteArray)
    @JvmStatic external fun addFilesToArchive(archivePath: String, srcPaths: Array<String>, destDir: String)
    @JvmStatic external fun addFilesToArchiveWithPassword(archivePath: String, srcPaths: Array<String>, destDir: String, password: ByteArray)
    @JvmStatic external fun addFilesToArchiveWithTask(taskId: Long, archivePath: String, srcPaths: Array<String>, destDir: String, password: ByteArray)
    @JvmStatic external fun setArchiveEntryMeta(archivePath: String, name: String, modifiedMillis: Long, mode: Int, password: ByteArray)
    @JvmStatic external fun setArchiveEntryMetaWithTask(taskId: Long, archivePath: String, name: String, modifiedMillis: Long, mode: Int, password: ByteArray)
    @JvmStatic external fun readArchiveEntryBytes(taskId: Long, archivePath: String, entryName: String, password: ByteArray, maxBytes: Long): ByteArray
    @JvmStatic external fun readArchiveEntryBytesFd(taskId: Long, fd: Int, entryName: String, password: ByteArray, maxBytes: Long, nameHint: String): ByteArray
    @JvmStatic external fun updateArchiveEntryBytes(taskId: Long, archivePath: String, entryName: String, content: ByteArray, password: ByteArray)
    @JvmStatic external fun takeLastArchiveEditNotice(): String?
    @JvmStatic external fun takeArchiveEditNoticeForTask(taskId: Long): String?
    /** 0 moved, 1 conflict, 2 unavailable with no change, 3 I/O failure. */
    @JvmStatic external fun lowspaceSevenZLayout(start: ByteArray, tail: ByteArray, offset: Long): String?
    @JvmStatic external fun lowspaceSevenZLayoutBudgeted(
        start: ByteArray, tail: ByteArray, offset: Long, headerBudget: Int, entryBudget: Int
    ): String?
    @JvmStatic external fun lowspaceSevenZLayoutPassword(
        start: ByteArray, tail: ByteArray, offset: Long, headerBudget: Int, entryBudget: Int, password: ByteArray
    ): String?
    @JvmStatic external fun lowspaceStreamLzma2(
        source: java.io.InputStream, sink: java.io.OutputStream, dictionary: Int, size: Long
    ): Boolean
    @JvmStatic external fun lowspaceStreamCodec(
        source: java.io.InputStream, sink: java.io.OutputStream, codec: Int, size: Long
    ): Boolean
    @JvmStatic external fun lowspaceStreamFilteredCodec(
        source: java.io.InputStream, sink: java.io.OutputStream, codec: Int, filter: Int, size: Long
    ): Boolean
    @JvmStatic external fun lowspaceStreamSevenZCodec(
        source: java.io.InputStream, sink: java.io.OutputStream, codec: Int,
        properties: ByteArray, filters: LongArray, size: Long
    ): Boolean
    @JvmStatic external fun lowspaceStreamSevenZBcj2(
        source: Any, sink: java.io.OutputStream, plan: LongArray, packedLength: Long, size: Long
    ): Boolean
    @JvmStatic external fun lowspaceSevenZAesDescriptor(properties: ByteArray): ByteArray?
    @JvmStatic external fun lowspaceSevenZAesKey(properties: ByteArray, password: ByteArray): ByteArray?
    @JvmStatic external fun lowspaceDecodeSevenZ(frame: ByteArray, size: Int, password: ByteArray): ByteArray?
    @JvmStatic external fun lowspaceStreamRarSource(source: java.io.InputStream, legacy: Boolean, frameLength: Long, headerOffset: Long, memberIndex: Int, replayBytes: Long, size: Long, password: ByteArray, sink: java.io.OutputStream): Boolean
    @JvmStatic external fun lowspaceStreamRarProtectedSource(source: java.io.InputStream, legacy: Boolean, frameLength: Long, headerOffset: Long, memberIndex: Int, replayBytes: Long, size: Long, password: ByteArray, sink: java.io.OutputStream): Boolean
    @JvmStatic external fun lowspaceStreamRar(block: ByteArray, size: Long, legacy: Boolean, sink: java.io.OutputStream): Boolean
    @JvmStatic external fun lowspaceRar5RecoverySize(length: Long, percent: Int): Int
    @JvmStatic external fun lowspaceBuildRar5Recovery(prefix: ByteArray, percent: Int): ByteArray?
    @JvmStatic external fun lowspaceVerifyRar5Recovery(prefix: ByteArray, payload: ByteArray, percent: Int): Boolean
    @JvmStatic external fun lowspaceScanRar4Headers(source: java.io.InputStream, length: Long, metadataBudget: Int, password: ByteArray): ByteArray?
    @JvmStatic external fun lowspaceRar4PlainHeader(window: ByteArray, password: ByteArray): ByteArray?
    @JvmStatic external fun lowspaceRar4EncryptedEnd(salt: ByteArray, password: ByteArray): ByteArray?
    @JvmStatic external fun lowspaceRar5HeaderKey(
        salt: ByteArray, check: ByteArray, cycles: Int, password: ByteArray
    ): ByteArray?
    @JvmStatic external fun lowspaceDecodeRar5(block: ByteArray, size: Int, password: ByteArray): ByteArray?
    @JvmStatic external fun lowspaceStreamFrame(source: java.io.InputStream, sink: java.io.OutputStream, codec: Int): Boolean
    @JvmStatic external fun lowspaceZstdBlocks(source: java.io.InputStream, packed: Long, decoded: Long, targets: LongArray, results: LongArray): Boolean
    @JvmStatic external fun lowspaceStreamFrameRestarts(source: java.io.InputStream, sink: java.io.OutputStream, codec: Int, restarts: LongArray): Boolean
    @JvmStatic external fun lowspaceBzipCarry(carry: ByteArray): ByteArray?
    @JvmStatic external fun lowspaceDecodeTar(block: ByteArray, codec: Int): ByteArray?
    @JvmStatic external fun lowspaceDecodeRar4(block: ByteArray, size: Int, password: ByteArray): ByteArray?
    @JvmStatic external fun lowspaceDecodeRar29(packed: ByteArray, size: Int, crc: Long): ByteArray?
    @JvmStatic external fun lowspaceRenameNoReplace(sourcePath: String, outputPath: String): Int
    @JvmStatic external fun lowspaceSetNewFileMtime(path: String, device: Long, inode: Long, size: Long, modifiedMillis: Long): Boolean
    /** Bounded XZ binary metadata; no source or journal mutation. */
    @JvmStatic external fun lowspaceXzIndexSize(footer: ByteArray): Int
    @JvmStatic external fun lowspaceXzReadIndex(index: ByteArray, footer: ByteArray): LongArray?
    @JvmStatic external fun lowspaceXzEncodeIndex(records: LongArray, check: Int): ByteArray?
    /** Read-only exact-source allocation evidence; -1/false/0 indicates unproven. */
    @JvmStatic external fun lowspacePartialAllocatedBytes(path: String, dev: Long, ino: Long): Long
    @JvmStatic external fun lowspacePartialDenseSource(path: String, dev: Long, ino: Long, length: Long): Boolean
    @JvmStatic external fun lowspacePartialDirectoryUnit(path: String): Long
    /** Returns punched logical byte count (>= 0), or -1 if unsupported or failed. */
    @JvmStatic external fun lowspacePunchHoleFd(fd: Int, start: Long, end: Long, blksize: Long): Long
    /** Nonblocking flock on an existing pinned fd: 0 acquired, 1 busy, 2 unavailable. */
    @JvmStatic external fun lowspaceTryLockFd(fd: Int): Int
    @JvmStatic external fun lowspaceDescriptorStatusFlags(fd: Int): Int
    /** Read-only dense allocation evidence; zero means unsupported or unproven. */
    @JvmStatic external fun lowspaceDenseAllocationFd(fd: Int, dev: Long, ino: Long, length: Long): Long
    @JvmStatic external fun lowspaceDenseAllocationPath(path: String, dev: Long, ino: Long, length: Long): Long
    @JvmStatic external fun getTaskProgress(taskId: Long): LongArray
    @JvmStatic external fun cancelTask(taskId: Long)

    private val isolatedNotices = LinkedHashMap<Long, String>()

    internal fun recordIsolatedEditNotice(taskId: Long, notice: String) = synchronized(isolatedNotices) {
        isolatedNotices.remove(taskId)
        if (notice.isNotEmpty()) {
            if (isolatedNotices.size >= 64) isolatedNotices.remove(isolatedNotices.keys.first())
            isolatedNotices[taskId] = notice
        }
    }

    fun consumeLastArchiveEditNotice(): String? {
        synchronized(isolatedNotices) { isolatedNotices.remove(0L) }?.let { return it }
        if (!isLoaded()) return null
        return try {
            takeLastArchiveEditNotice()?.takeIf { it.isNotBlank() }
        } catch (_: Throwable) {
            null
        }
    }

    fun consumeArchiveEditNotice(taskId: Long): String? {
        synchronized(isolatedNotices) { isolatedNotices.remove(taskId) }?.let { return it }
        if (!isLoaded()) return null
        return try {
            val notice = if (taskId != 0L) takeArchiveEditNoticeForTask(taskId) else takeLastArchiveEditNotice()
            notice?.takeIf { it.isNotBlank() }
        } catch (_: Throwable) {
            null
        }
    }
}

enum class ArchiveKdfNoticeKind { UPGRADED, PRESERVED, CAPPED, WEAK_DETECTED }

data class ArchiveKdfNotice(
    val kind: ArchiveKdfNoticeKind,
    val effectivePower: Int,
    val sourcePower: Int? = null
)

internal fun parseArchiveEditSecurityNotice(raw: String?): ArchiveKdfNotice? {
    val value = raw?.trim().orEmpty()
    if (value.isEmpty()) return null
    val parts = value.split(':')
    return when (parts.firstOrNull()) {
        "7z_kdf_upgraded" -> {
            val from = parts.getOrNull(1)?.toIntOrNull()
            val to = parts.getOrNull(2)?.toIntOrNull() ?: return null
            ArchiveKdfNotice(ArchiveKdfNoticeKind.UPGRADED, effectivePower = to, sourcePower = from)
        }
        "7z_kdf_preserved" -> {
            val power = parts.getOrNull(1)?.toIntOrNull() ?: return null
            ArchiveKdfNotice(ArchiveKdfNoticeKind.PRESERVED, effectivePower = power)
        }
        "7z_kdf_capped" -> {
            val from = parts.getOrNull(1)?.toIntOrNull()
            val to = parts.getOrNull(2)?.toIntOrNull() ?: return null
            ArchiveKdfNotice(ArchiveKdfNoticeKind.CAPPED, effectivePower = to, sourcePower = from)
        }
        "7z_kdf_weak" -> {
            val from = parts.getOrNull(1)?.toIntOrNull() ?: return null
            val to = parts.getOrNull(2)?.toIntOrNull() ?: 19
            ArchiveKdfNotice(ArchiveKdfNoticeKind.WEAK_DETECTED, effectivePower = to, sourcePower = from)
        }
        else -> null
    }
}

internal fun formatArchiveEditSecurityNotice(context: android.content.Context, raw: String?): String? {
    val parsed = parseArchiveEditSecurityNotice(raw) ?: return null
    return when (parsed.kind) {
        ArchiveKdfNoticeKind.UPGRADED ->
            context.getString(com.kerneldroid.karchiver.R.string.archive_kdf_upgraded, parsed.effectivePower)
        ArchiveKdfNoticeKind.PRESERVED ->
            context.getString(com.kerneldroid.karchiver.R.string.archive_kdf_preserved, parsed.effectivePower)
        ArchiveKdfNoticeKind.CAPPED ->
            context.getString(com.kerneldroid.karchiver.R.string.archive_kdf_capped, parsed.effectivePower)
        ArchiveKdfNoticeKind.WEAK_DETECTED ->
            context.getString(
                com.kerneldroid.karchiver.R.string.archive_kdf_weak_detected,
                parsed.sourcePower ?: 0,
                parsed.effectivePower
            )
    }
}
