package com.kerneldroid.karchiver.data.lowspace

import android.system.Os
import android.system.OsConstants
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.Properties

internal data class CutOutput(val relativePath: String, val isDirectory: Boolean, val length: Long, val digest: String)

internal data class CutIntent(
    val archivePath: String,
    val destDir: String,
    val sourceId: String,
    val deleteEmptyZip: Boolean,
    val boundary: Long,
    val oldSize: Long,
    val newSize: Long,
    val oldFileSha: String,
    val newFileSha: String,
    val suffixSha: String,
    val remainingEntries: Int,
    val filesDone: Int,
    val filesTotal: Int,
    val reclaimedBytes: Long,
    val patch: ByteArray,
    val oldPatch: ByteArray,
    val formatKind: LowSpaceFormatKind = LowSpaceFormatKind.ZIP,
    val outputs: List<CutOutput>? = null,
    val prefix: ByteArray = byteArrayOf(),
    val oldPrefix: ByteArray = byteArrayOf(),
    /** Digest of the retained history read while replaying a solid RAR member. */
    val historySha: String = "",
    // v5 binds the original main header and only the retained range read by
    // replay. v4 used [0,boundary) and leaves these two fields zero.
    val historyStart: Long = 0,
    val historyHeaderBytes: Int = 0
)

/**
 * Atomic, O(1)-size crash-recovery journal for in-place archive shrinking (ZIP/ZIP64 and TAR).
 * Stores binary trailer patches in sibling files rather than base64 properties so large
 * central directories never hit a 2 MiB ceiling. Old v1/v2 journals can be read, but a pending
 * destructive step requires the output evidence captured by v3.
 */
internal class LowSpaceZipJournal(private val dir: File) {
    private val stateFile = File(dir, "low-space-zip.state")
    private val patchFile = File(dir, "low-space-zip.patch")
    private val oldPatchFile = File(dir, "low-space-zip.oldpatch")
    private val tmpStateFile = File(dir, "low-space-zip.state.tmp")

    fun hasPending(): Boolean = Files.exists(stateFile.toPath(), LinkOption.NOFOLLOW_LINKS)

    fun saveIntent(intent: CutIntent) {
        if (hasPending()) throw LowSpaceException(LowSpaceFailure.JOB_PENDING, "An active cut already exists")
        intent.outputs?.let { requireAtomicOutputBudget(it.asSequence().map(CutOutput::relativePath)) }
        val props = Properties().apply {
            setProperty("version", when {
                intent.historySha.isNotEmpty() && intent.historyHeaderBytes > 0 -> "5"
                intent.historySha.isNotEmpty() -> "4"
                intent.outputs == null -> "2"
                else -> "3"
            })
            setProperty("format", intent.formatKind.name)
            if (intent.prefix.isNotEmpty()) {
                setProperty("prefix", intent.prefix.toHex())
                setProperty("oldPrefix", intent.oldPrefix.toHex())
            }
            setProperty("phase", "CUT_INTENT")
            setProperty("archive", intent.archivePath)
            setProperty("dest", intent.destDir)
            setProperty("sourceId", intent.sourceId)
            setProperty("deleteEmpty", intent.deleteEmptyZip.toString())
            setProperty("boundary", intent.boundary.toString())
            setProperty("oldSize", intent.oldSize.toString())
            setProperty("newSize", intent.newSize.toString())
            setProperty("oldSha", intent.oldFileSha)
            setProperty("newSha", intent.newFileSha)
            setProperty("suffixSha", intent.suffixSha)
            if (intent.historySha.isNotEmpty()) {
                setProperty("historySha", intent.historySha)
                if (intent.historyHeaderBytes > 0) {
                    setProperty("historyStart", intent.historyStart.toString())
                    setProperty("historyHeaderBytes", intent.historyHeaderBytes.toString())
                }
            }
            setProperty("remaining", intent.remainingEntries.toString())
            setProperty("filesDone", intent.filesDone.toString())
            setProperty("filesTotal", intent.filesTotal.toString())
            setProperty("reclaimed", intent.reclaimedBytes.toString())
            setProperty("patchLen", intent.patch.size.toString())
            setProperty("patchSha", sha256Hex(intent.patch))
            setProperty("oldPatchSha", sha256Hex(intent.oldPatch))
            intent.outputs?.let { outputs ->
                setProperty("outputs", outputs.size.toString())
                outputs.forEachIndexed { index, output ->
                    setProperty("path.$index", output.relativePath)
                    setProperty("dir.$index", output.isDirectory.toString())
                    setProperty("len.$index", output.length.toString())
                    setProperty("sha.$index", output.digest)
                }
            }
        }
        val body = ByteArrayOutputStream().apply { props.store(this, "KArchiver low-space archive") }.toByteArray()
        val payload = ByteArrayOutputStream(body.size + 65).apply {
            write(sha256Hex(body).toByteArray(StandardCharsets.US_ASCII))
            write('\n'.code)
            write(body)
        }.toByteArray()
        if (payload.size > MAX_STATE_BYTES) throw corrupt("oversized state")
        dir.mkdirs()
        writeAtomic(patchFile, intent.patch)
        writeAtomic(oldPatchFile, intent.oldPatch)
        // Make both dependencies durable before publishing a state that references them.
        fsyncDir(dir)
        FileOutputStream(tmpStateFile).use { out ->
            out.write(payload)
            out.flush()
            out.fd.sync()
        }
        moveAtomic(tmpStateFile, stateFile)
        fsyncDir(dir)
    }

    fun loadIntent(): CutIntent? = loadIntent(dir)

    fun loadQuarantinedIntent(id: String): CutIntent =
        loadIntent(quarantineDirectory(id)) ?: throw corrupt("missing archived state")

    /** This preview only reads bounded private state metadata, never archive or patch contents. */
    fun listQuarantinedJobs(archivePath: String): List<QuarantinedLowSpaceJob> {
        if (!dir.isDirectory) return emptyList()
        val matches = Files.newDirectoryStream(dir.toPath(), "$QUARANTINE_PREFIX*").use { stream ->
            stream.asSequence().take(MAX_QUARANTINES_SCANNED).mapNotNull { candidate ->
                val id = candidate.fileName.toString()
                runCatching {
                    val folder = quarantineDirectory(id)
                    val props = readState(File(folder, stateFile.name)) ?: return@runCatching null
                    if (props.getProperty("version") !in setOf("3", "4", "5") || props.getProperty("archive") != archivePath ||
                        props.getProperty("suffixSha")?.isSha256() != true
                    ) return@runCatching null
                    val kind = readFormat(props)
                    val summary = readJob(props, kind)
                    if (!File(summary.destDir).isAbsolute) return@runCatching null
                    folder.lastModified() to QuarantinedLowSpaceJob(id, summary)
                }.getOrNull()
            }.toList()
        }
        return matches.sortedByDescending { it.first }.take(MAX_QUARANTINES_SHOWN).map { it.second }
    }

    private fun quarantineDirectory(id: String): File {
        if (!QUARANTINE_ID.matches(id)) throw corrupt("archived journal ID")
        val folder = File(dir, id)
        if (!Files.isDirectory(folder.toPath(), LinkOption.NOFOLLOW_LINKS) ||
            folder.canonicalFile.parentFile != dir.canonicalFile
        ) throw corrupt("archived journal folder")
        return folder
    }

    private fun readState(file: File): Properties? {
        val path = file.toPath()
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return null
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) ||
            file.length() !in 66L..MAX_STATE_BYTES.toLong()
        ) throw corrupt("state length or type")
        val bytes = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { input ->
            val body = ByteArray(file.length().toInt().also { size ->
                if (size !in 66..MAX_STATE_BYTES) throw corrupt("state changed")
            })
            java.io.DataInputStream(input).readFully(body)
            if (input.read() >= 0) throw corrupt("state changed")
            body
        }
        if (bytes.size <= 65 || bytes[64] != '\n'.code.toByte()) throw corrupt("state header")
        val expectedHash = String(bytes, 0, 64, StandardCharsets.US_ASCII)
        val body = bytes.copyOfRange(65, bytes.size)
        if (sha256Hex(body) != expectedHash) throw corrupt("journal checksum")
        val props = Properties().apply { load(ByteArrayInputStream(body)) }
        if (props.getProperty("version") !in setOf("1", "2", "3", "4", "5") ||
            props.getProperty("phase") != "CUT_INTENT"
        ) throw corrupt("journal version or phase")
        return props
    }

    private fun readFormat(props: Properties): LowSpaceFormatKind =
        if (props.getProperty("version") == "1") LowSpaceFormatKind.ZIP else {
            when (props.getProperty("format")) {
                "ZIP" -> LowSpaceFormatKind.ZIP
                "TAR" -> LowSpaceFormatKind.TAR
                "TAR_GZ" -> LowSpaceFormatKind.TAR_GZ
                "TAR_BZ2" -> LowSpaceFormatKind.TAR_BZ2
                "TAR_XZ" -> LowSpaceFormatKind.TAR_XZ
                "GZIP" -> LowSpaceFormatKind.GZIP
                "BZIP2" -> LowSpaceFormatKind.BZIP2
                "XZ" -> LowSpaceFormatKind.XZ
                "LZ4" -> LowSpaceFormatKind.LZ4
                "ZSTD" -> LowSpaceFormatKind.ZSTD
                "TAR_ZST" -> LowSpaceFormatKind.TAR_ZST
                "TAR_LZ4" -> LowSpaceFormatKind.TAR_LZ4
                "RAR" -> LowSpaceFormatKind.RAR
                "SEVEN_Z" -> LowSpaceFormatKind.SEVEN_Z
                else -> throw corrupt("format")
            }
        }

    private fun readJob(props: Properties, kind: LowSpaceFormatKind): PendingLowSpaceJob {
        val total = props.getProperty("filesTotal")?.toIntOrNull()?.takeIf { it >= 0 } ?: throw corrupt("filesTotal")
        return PendingLowSpaceJob(
            archivePath = props.getProperty("archive") ?: throw corrupt("archive"),
            destDir = props.getProperty("dest") ?: throw corrupt("dest"),
            filesDone = props.getProperty("filesDone")?.toIntOrNull()?.takeIf { it in 0..total } ?: throw corrupt("filesDone"),
            filesTotal = total,
            remainingEntries = props.getProperty("remaining")?.toIntOrNull()?.takeIf { it >= 0 } ?: throw corrupt("remaining"),
            reclaimedBytes = props.getProperty("reclaimed")?.toLongOrNull()?.takeIf { it >= 0L } ?: throw corrupt("reclaimed"),
            deleteEmptyZip = props.getProperty("deleteEmpty")?.toBooleanStrictOrNull() ?: false,
            formatKind = kind,
            sourceIdentity = props.getProperty("sourceId")
        )
    }

    private fun loadIntent(location: File): CutIntent? {
        val props = readState(File(location, stateFile.name)) ?: return null
        val version = props.getProperty("version")
        val newPatchFile = File(location, patchFile.name)
        val previousPatchFile = File(location, oldPatchFile.name)
        val formatKind = readFormat(props)
        val job = readJob(props, formatKind)
        val patchLen = props.getProperty("patchLen")?.toIntOrNull()
            ?.takeIf { it in 0..MAX_PATCH_BYTES } ?: throw corrupt("patch length")
        // Explicit restore is bounded even on a process with a small Android heap.
        if (location != dir &&
            patchLen.toLong() * 2L > minOf(MAX_QUARANTINE_PAYLOAD_BYTES, Runtime.getRuntime().maxMemory() / 8L)
        ) throw corrupt("archived patches exceed the restore memory budget")
        val patch = readPatch(newPatchFile, patchLen)
        val oldPatch = readPatch(previousPatchFile, patchLen)
        val newPatchSha = sha256Hex(patch)
        val oldPatchSha = sha256Hex(oldPatch)
        if (newPatchSha != props.getProperty("patchSha") || newPatchSha != props.getProperty("newSha") ||
            oldPatchSha != props.getProperty("oldPatchSha") || oldPatchSha != props.getProperty("oldSha")
        ) throw corrupt("patch checksum")
        val boundary = props.getProperty("boundary")?.toLongOrNull() ?: throw corrupt("boundary")
        val oldSize = props.getProperty("oldSize")?.toLongOrNull() ?: throw corrupt("oldSize")
        val newSize = props.getProperty("newSize")?.toLongOrNull() ?: throw corrupt("newSize")
        if (boundary < 0 || newSize < boundary || newSize - boundary != patchLen.toLong() ||
            oldSize <= newSize
        ) throw corrupt("cut dimensions")
        val outputs = if (version in setOf("3", "4", "5")) {
            val count = props.getProperty("outputs")?.toIntOrNull()
                ?.takeIf { it in 0..MAX_ATOMIC_OUTPUTS } ?: throw corrupt("outputs")
            List(count) { index ->
                val directory = props.getProperty("dir.$index")?.toBooleanStrictOrNull()
                    ?: throw corrupt("output kind")
                val path = props.getProperty("path.$index")?.takeIf {
                    it.isNotEmpty() && LowSpaceZipFormat.sanitizeRelativePath(it, directory) == it
                } ?: throw corrupt("output path")
                val length = props.getProperty("len.$index")?.toLongOrNull()
                    ?.takeIf { it >= 0 } ?: throw corrupt("output length")
                val digest = props.getProperty("sha.$index")?.takeIf {
                    if (directory) it.isEmpty() && length == 0L
                    else it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' }
                } ?: throw corrupt("output digest")
                CutOutput(path, directory, length, digest)
            }
        } else null
        val prefix = readPrefix(props, "prefix", formatKind)
        val oldPrefix = readPrefix(props, "oldPrefix", formatKind)
        if (prefix.isNotEmpty() && (boundary < prefix.size || outputs == null)) throw corrupt("prefix dimensions")
        // Older journals did not admit solid RAR replay; absent evidence is
        // therefore valid for them. New histories are bounded by the RAR parser.
        val historyHeaderBytes = if (version == "5") {
            props.getProperty("historyHeaderBytes")?.toIntOrNull()?.takeIf {
                it == LowSpaceRar5.PREFIX_SIZE.toInt() || it == LowSpaceRarFormat.PREFIX_SIZE.toInt()
            } ?: throw corrupt("historyHeaderBytes")
        } else {
            if (props.containsKey("historyStart") || props.containsKey("historyHeaderBytes")) throw corrupt("Unexpected history geometry")
            0
        }
        val historyStart = if (version == "5") {
            props.getProperty("historyStart")?.toLongOrNull()?.takeIf {
                it in historyHeaderBytes.toLong()..boundary && boundary - it <= LowSpaceRarFormat.MAX_REPLAY_BYTES
            } ?: throw corrupt("historyStart")
        } else 0L
        val historySha = if (version in setOf("4", "5")) {
            props.getProperty("historySha")?.takeIf {
                formatKind == LowSpaceFormatKind.RAR && outputs != null && it.isSha256() &&
                    (version == "5" || boundary in 1L..LowSpaceRarFormat.MAX_REPLAY_BYTES)
            } ?: throw corrupt("historySha")
        } else {
            if (props.containsKey("historySha")) throw corrupt("Unexpected historySha")
            ""
        }
        return CutIntent(
            archivePath = job.archivePath,
            destDir = job.destDir,
            sourceId = props.getProperty("sourceId") ?: throw corrupt("sourceId"),
            deleteEmptyZip = job.deleteEmptyZip,
            boundary = boundary,
            oldSize = oldSize,
            newSize = newSize,
            oldFileSha = oldPatchSha,
            newFileSha = newPatchSha,
            suffixSha = props.getProperty("suffixSha")?.takeIf { it.isEmpty() || it.isSha256() } ?: throw corrupt("suffixSha"),
            remainingEntries = job.remainingEntries,
            filesDone = job.filesDone,
            filesTotal = job.filesTotal,
            reclaimedBytes = job.reclaimedBytes,
            patch = patch,
            oldPatch = oldPatch,
            formatKind = formatKind,
            outputs = outputs,
            prefix = prefix,
            oldPrefix = oldPrefix,
            historySha = historySha,
            historyStart = historyStart,
            historyHeaderBytes = historyHeaderBytes
        )
    }

    private fun readPrefix(props: Properties, key: String, kind: LowSpaceFormatKind): ByteArray {
        val value = props.getProperty(key)
        if (kind != LowSpaceFormatKind.SEVEN_Z && value == null) return byteArrayOf()
        if (kind != LowSpaceFormatKind.SEVEN_Z || value?.length != LowSpaceSevenZ.PREFIX_SIZE * 2) {
            throw corrupt("prefix field")
        }
        return ByteArray(LowSpaceSevenZ.PREFIX_SIZE) { i ->
            value.substring(i * 2, i * 2 + 2).toIntOrNull(16)?.toByte() ?: throw corrupt("prefix byte")
        }
    }

    private fun readPatch(file: File, length: Int): ByteArray {
        val path = file.toPath()
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || file.length() != length.toLong()) {
            throw corrupt("patch files")
        }
        val bytes = ByteArray(length)
        Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { input ->
            java.io.DataInputStream(input).readFully(bytes)
            if (input.read() >= 0) throw corrupt("patch changed")
        }
        return bytes
    }

    /**
     * Preserve even an unreadable active state before unblocking future work. Backup is bounded,
     * no archive is opened, and active state is retained on every failure to durably save it.
     */
    fun quarantine() {
        if (!hasPending()) throw corrupt("no active journal")
        val candidates = listOf(
            stateFile to MAX_STATE_BYTES.toLong(),
            patchFile to MAX_PATCH_BYTES.toLong(),
            oldPatchFile to MAX_PATCH_BYTES.toLong(),
            tmpStateFile to MAX_STATE_BYTES.toLong()
        )
        val present = candidates.filter { (file, _) -> Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS) }
        for ((file, limit) in present) {
            if (!Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS) || file.length() > limit) {
                throw corrupt("cannot safely preserve ${file.name}")
            }
        }
        val backup = Files.createTempDirectory(dir.toPath(), QUARANTINE_PREFIX).toFile()
        for ((file, limit) in present) {
            val expected = file.length()
            val target = File(backup, file.name).toPath()
            Files.newInputStream(file.toPath(), LinkOption.NOFOLLOW_LINKS).use { input ->
                FileChannel.open(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { out ->
                    val stream = Channels.newOutputStream(out)
                    val buffer = ByteArray(64 * 1024)
                    var copied = 0L
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        copied += n
                        if (copied > limit || copied > expected) throw corrupt("journal changed during backup")
                        stream.write(buffer, 0, n)
                    }
                    if (copied != expected) throw corrupt("short journal backup")
                    out.force(true)
                }
            }
        }
        fsyncDir(backup)
        fsyncDir(dir)
        clear()
    }

    fun clear() {
        if (!dir.isDirectory) return
        Files.deleteIfExists(stateFile.toPath())
        // Never remove the trailer files until removal of their state reference is durable.
        fsyncDir(dir)
        Files.deleteIfExists(patchFile.toPath())
        Files.deleteIfExists(oldPatchFile.toPath())
        Files.deleteIfExists(tmpStateFile.toPath())
    }

    companion object {
        private const val MAX_STATE_BYTES = 2 * 1024 * 1024
        private const val MAX_PATCH_BYTES = 128 * 1024 * 1024 + 1024
        // Sequential wrappers may require one indivisible transaction. Ordinary
        // ZIP/TAR/RAR batches retain their independent 64-item scheduling window.
        // Short names use more records; long or heavily escaped names hit the
        // conservative metadata-byte budget earlier.
        const val MAX_ATOMIC_OUTPUTS = 4096
        private const val ATOMIC_OUTPUT_BUDGET = 1536 * 1024L

        /** Upper bound on Properties.store() escaped path bytes, plus record keys,
         * sizes and SHA-256 values. Leaves 512 KiB for other journal metadata.
         * Call at format planning time for an atomic group, before creating outputs.
         */
        fun requireAtomicOutputBudget(paths: Sequence<String>) {
            val budget = AtomicOutputBudget()
            paths.forEach(budget::add)
        }

        private const val QUARANTINE_PREFIX = "low-space-quarantine-"
        private val QUARANTINE_ID = Regex("low-space-quarantine-[a-zA-Z0-9_-]{1,80}")
        private const val MAX_QUARANTINES_SCANNED = 128
        private const val MAX_QUARANTINES_SHOWN = 20
        private const val MAX_QUARANTINE_PAYLOAD_BYTES = 32L * 1024L * 1024L
    }

    /** Incremental equivalent of [requireAtomicOutputBudget] for forward-only
     * parsers: reject oversized escaped paths before accumulating a full list.
     * A fresh budget belongs to one atomic transaction.
     */
    class AtomicOutputBudget {
        private var count = 0
        private var estimated = 0L

        fun add(path: String) {
            if (++count > MAX_ATOMIC_OUTPUTS) {
                throw LowSpaceException(LowSpaceFailure.RATIO_LIMIT_EXCEEDED, "Atomic batch exceeds journal entry limit")
            }
            estimated += 256
            for (c in path) {
                estimated += when {
                    c.code !in 0x20..0x7e -> 6L
                    c in " \\=:#!" -> 2L
                    else -> 1L
                }
                if (estimated > ATOMIC_OUTPUT_BUDGET) {
                    throw LowSpaceException(LowSpaceFailure.RATIO_LIMIT_EXCEEDED, "Atomic batch exceeds journal metadata budget")
                }
            }
        }
    }

    private fun String.isSha256(): Boolean = length == 64 && all { it in '0'..'9' || it in 'a'..'f' }

    private fun corrupt(field: String) =
        LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT, "Missing journal field: $field")

    private fun writeAtomic(target: File, data: ByteArray) {
        val tmp = File(dir, "${target.name}.tmp")
        FileOutputStream(tmp).use { out ->
            out.write(data)
            out.flush()
            out.fd.sync()
        }
        moveAtomic(tmp, target)
    }

    private fun moveAtomic(src: File, dst: File) {
        try {
            Files.move(src.toPath(), dst.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: Exception) {
            if (!src.renameTo(dst)) {
                throw LowSpaceException(LowSpaceFailure.IO_ERROR, "Failed to replace ${dst.name}")
            }
        }
    }
}

internal fun fsyncDir(dir: File) {
    try {
        val fd = Os.open(dir.absolutePath, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW, 0)
        try {
            Os.fsync(fd)
        } finally {
            Os.close(fd)
        }
    } catch (androidFailure: Exception) {
        // Host tests do not have a real android.system.Os. If neither route can sync,
        // the caller must leave the checked source untouched rather than assuming durability.
        try {
            FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { it.force(true) }
        } catch (hostFailure: Exception) {
            throw LowSpaceException(LowSpaceFailure.IO_ERROR, "Cannot sync directory: ${dir.name}", androidFailure)
                .apply { addSuppressed(hostFailure) }
        }
    }
}

internal fun sha256Digest(): MessageDigest = MessageDigest.getInstance("SHA-256")

internal fun sha256Hex(bytes: ByteArray): String = sha256Digest().digest(bytes).toHex()

internal fun ByteArray.toHex(): String {
    val chars = CharArray(size * 2)
    val hex = "0123456789abcdef"
    for (i in indices) {
        val v = this[i].toInt() and 0xFF
        chars[i * 2] = hex[v ushr 4]
        chars[i * 2 + 1] = hex[v and 0x0F]
    }
    return String(chars)
}
