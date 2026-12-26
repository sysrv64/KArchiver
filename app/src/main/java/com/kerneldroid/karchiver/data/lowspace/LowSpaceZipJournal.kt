package com.kerneldroid.karchiver.data.lowspace

import android.system.Os
import android.system.OsConstants
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.Properties
import java.util.UUID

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
    val historyHeaderBytes: Int = 0,
    /** Optional progress only. Old journals can prove bytes for the last recorded batch. */
    val cumulativeOutputBytes: Long? = null,
    /** Validated checksum of the loaded serialized journal, including its save nonce. */
    val journalGeneration: String? = null,
    // The old array constructor remains available for fresh in-process cuts/test fixtures;
    // loaded recovery uses pinned windows instead of allocating both payloads.
    private val windows: MoltJournalWindows? = null
) : Closeable {
    val replacement: MoltCutWindow get() = windows?.replacement ?: HeapCutWindow(patch)
    val before: MoltCutWindow get() = windows?.before ?: HeapCutWindow(oldPatch)
    override fun close() { windows?.close() }

    val knownOutputBytes: Long get() = cumulativeOutputBytes ?: outputs.orEmpty().sumOf { it.length }
}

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

    private val privateRoot by lazy { dir.canonicalFile.toPath() }
    private val reservedNames = setOf(
        stateFile.name, tmpStateFile.name, patchFile.name, oldPatchFile.name,
        "${patchFile.name}.tmp", "${oldPatchFile.name}.tmp"
    )

    fun mayContainJournal(destination: File): Boolean = privateRoot.startsWith(destination.toPath())

    /** The app's no-backup directory can also be reachable by a direct file browser.
     * Reserve only our own final/temporary names and backup namespaces in that directory.
     * Callers pass a canonical direct path or the broker's already-authorized absolute name.
     */
    fun requirePayloadPath(file: File) {
        val path = file.toPath().normalize()
        val root = privateRoot
        if (path == root || !path.startsWith(root)) return
        val first = path.getName(root.nameCount).toString()
        if (first in reservedNames || first.startsWith(QUARANTINE_PREFIX) || first.startsWith(BACKUP_STAGING_PREFIX)) {
            throw LowSpaceException(LowSpaceFailure.UNSAFE_PATH, "Archive payload overlaps Molt recovery storage")
        }
    }

    fun hasPending(): Boolean = Files.exists(stateFile.toPath(), LinkOption.NOFOLLOW_LINKS)

    fun saveIntent(intent: CutIntent): String {
        if (!Files.notExists(stateFile.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            throw LowSpaceException(LowSpaceFailure.JOB_PENDING, "An active or unreadable cut already exists")
        }
        if (intent.replacement.size != intent.before.size || intent.replacement.size > MAX_PATCH_BYTES ||
            !intent.newFileSha.isSha256() || !intent.oldFileSha.isSha256()
        ) throw corrupt("patch geometry or digest")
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
            // Distinguish reactivation of identical evidence from the previous active cut.
            // Older journal readers ignore this optional property.
            setProperty("intentNonce", UUID.randomUUID().toString())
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
            intent.cumulativeOutputBytes?.let { setProperty("outputBytes", it.toString()) }
            setProperty("patchLen", intent.replacement.size.toString())
            setProperty("patchSha", intent.newFileSha)
            setProperty("oldPatchSha", intent.oldFileSha)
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
        val generation = sha256Hex(body)
        val payload = ByteArrayOutputStream(body.size + 65).apply {
            write(generation.toByteArray(StandardCharsets.US_ASCII))
            write('\n'.code)
            write(body)
        }.toByteArray()
        if (payload.size > MAX_STATE_BYTES) throw corrupt("oversized state")
        // A newly created journal directory is itself an entry in its parent.
        // Persist that chain before relying on a state file inside it for the first cut.
        val missing = generateSequence(dir.absoluteFile) { it.parentFile }
            .takeWhile { !it.exists() }.toList()
        Files.createDirectories(dir.toPath())
        for (created in missing) created.parentFile?.let(::fsyncDir)
        writeAtomic(patchFile, intent.replacement, intent.newFileSha)
        writeAtomic(oldPatchFile, intent.before, intent.oldFileSha)
        // Make both dependencies durable before publishing a state that references them.
        fsyncDir(dir)
        Files.deleteIfExists(tmpStateFile.toPath())
        FileChannel.open(tmpStateFile.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE,
            LinkOption.NOFOLLOW_LINKS).use { channel ->
            val out = Channels.newOutputStream(channel)
            out.write(payload)
            out.flush()
            channel.force(true)
        }
        moveAtomic(tmpStateFile, stateFile)
        fsyncDir(dir)
        return generation
    }

    // Array-backed compatibility reader for small test fixtures.
    fun loadIntent(): CutIntent? = loadIntent(dir, streaming = false)

    /** Production readers own the pinned sidecars until the recovery step completes. */
    fun openIntent(): CutIntent? = loadIntent(dir, streaming = true)

    fun openQuarantinedIntent(id: String): CutIntent =
        loadIntent(quarantineDirectory(id), streaming = true) ?: throw corrupt("missing archived state")

    /** This preview only reads bounded private state metadata, never archive or patch contents. */
    fun listQuarantinedJobs(archivePath: String): List<QuarantinedLowSpaceJob> {
        if (!dir.isDirectory) return emptyList()
        val matches = Files.newDirectoryStream(dir.toPath(), "$QUARANTINE_PREFIX*").use { stream ->
            stream.asSequence().take(MAX_QUARANTINES_SCANNED).mapNotNull { candidate ->
                val id = candidate.fileName.toString()
                runCatching {
                    val folder = quarantineDirectory(id)
                    val state = readState(File(folder, stateFile.name)) ?: return@runCatching null
                    val props = state.properties
                    if (props.getProperty("version") !in setOf("3", "4", "5") || props.getProperty("archive") != archivePath ||
                        props.getProperty("suffixSha")?.isSha256() != true
                    ) return@runCatching null
                    val kind = readFormat(props)
                    val summary = readJob(props, kind, state.generation)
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

    private data class VerifiedState(val properties: Properties, val generation: String)

    private fun readState(file: File): VerifiedState? {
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
        return VerifiedState(props, expectedHash)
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

    private fun readJob(props: Properties, kind: LowSpaceFormatKind, generation: String): PendingLowSpaceJob {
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
            sourceIdentity = props.getProperty("sourceId"),
            journalGeneration = generation
        )
    }

    /** A status poll validates both sidecars but never needs their payloads in the Android heap. */
    data class PendingRecord(
        val job: PendingLowSpaceJob, val oldSize: Long, val hasOutputProof: Boolean,
        val boundary: Long, val newSize: Long, val oldPatchSha: String, val suffixSha: String,
        val oldPrefix: ByteArray, val prefix: ByteArray, val historySha: String, val historyStart: Long, val historyHeaderBytes: Int
    )

    fun pendingRecord(): PendingRecord? {
        val m = readMetadata(dir) ?: return null
        checkPatch(patchFile, m.patchLen, m.newSha, capture = false)
        checkPatch(oldPatchFile, m.patchLen, m.oldSha, capture = false)
        return PendingRecord(
            m.job, m.oldSize, m.outputs != null && m.suffixSha.isNotEmpty(),
            m.boundary, m.newSize, m.oldSha, m.suffixSha, m.oldPrefix, m.prefix, m.historySha, m.historyStart, m.historyHeaderBytes
        )
    }

    private data class Metadata(
        val job: PendingLowSpaceJob,
        val patchLen: Int,
        val boundary: Long,
        val oldSize: Long,
        val newSize: Long,
        val newSha: String,
        val oldSha: String,
        val suffixSha: String,
        val outputs: List<CutOutput>?,
        val prefix: ByteArray,
        val oldPrefix: ByteArray,
        val historySha: String,
        val historyStart: Long,
        val historyHeaderBytes: Int,
        val cumulativeOutputBytes: Long?
    )

    private fun readMetadata(location: File): Metadata? {
        val state = readState(File(location, stateFile.name)) ?: return null
        val props = state.properties
        val version = props.getProperty("version")
        val formatKind = readFormat(props)
        val job = readJob(props, formatKind, state.generation)
        if (job.sourceIdentity == null) throw corrupt("sourceId")
        val patchLen = props.getProperty("patchLen")?.toIntOrNull()
            ?.takeIf { it in 0..MAX_PATCH_BYTES } ?: throw corrupt("patch length")
        val newPatchSha = props.getProperty("patchSha")?.takeIf { it.isSha256() && it == props.getProperty("newSha") }
            ?: throw corrupt("patch checksum")
        val oldPatchSha = props.getProperty("oldPatchSha")?.takeIf { it.isSha256() && it == props.getProperty("oldSha") }
            ?: throw corrupt("patch checksum")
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
        if (outputs != null && (outputs.map(CutOutput::relativePath).toSet().size != outputs.size ||
                job.filesDone < outputs.count { !it.isDirectory } || job.reclaimedBytes < oldSize - newSize)
        ) throw corrupt("output evidence counters or duplicate records")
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
        if (formatKind == LowSpaceFormatKind.RAR && (oldPrefix.isNotEmpty() || prefix.isNotEmpty())) {
            if (version != "5" || outputs == null || historyHeaderBytes != LowSpaceRar5.PREFIX_SIZE.toInt() ||
                props.getProperty("suffixSha")?.isSha256() != true) throw corrupt("RAR prefix transition proof")
            if (LowSpaceRar5.validQuickTransition(oldPrefix, prefix, boundary)) {
                if (outputs.isNotEmpty() || job.remainingEntries <= 0 || historyStart != boundary ||
                    patchLen != LowSpaceRar5.endHeader.size || newPatchSha != sha256Hex(LowSpaceRar5.endHeader)
                ) throw corrupt("RAR quick-open transition")
            } else if (LowSpaceRar5.validRecoveryTransition(oldPrefix, prefix, boundary, oldSize)) {
                if (outputs.isEmpty() || historyStart != LowSpaceRar5.PREFIX_SIZE ||
                    patchLen !in 32..LowSpaceRar5.MAX_RR_TRAILER ||
                    oldSize > LowSpaceRar5.MAX_RR_PREFIX + LowSpaceRar5.MAX_RR_TRAILER
                ) throw corrupt("RAR recovery-record transition")
            } else throw corrupt("Unknown RAR prefix transition")
        }
        val batchBytes = outputs.orEmpty().fold(0L) { total, output ->
            if (output.length > Long.MAX_VALUE - total) throw corrupt("output lengths")
            total + output.length
        }
        val cumulativeOutputBytes = props.getProperty("outputBytes")?.let {
            it.toLongOrNull()?.takeIf { n -> outputs != null && n >= batchBytes } ?: throw corrupt("outputBytes")
        }
        val suffixSha = props.getProperty("suffixSha")?.takeIf { it.isEmpty() || it.isSha256() }
            ?: throw corrupt("suffixSha")
        return Metadata(
            job = job, patchLen = patchLen, boundary = boundary, oldSize = oldSize, newSize = newSize,
            newSha = newPatchSha, oldSha = oldPatchSha, suffixSha = suffixSha, outputs = outputs,
            prefix = prefix, oldPrefix = oldPrefix, historySha = historySha, historyStart = historyStart,
            historyHeaderBytes = historyHeaderBytes, cumulativeOutputBytes = cumulativeOutputBytes
        )
    }

    private fun loadIntent(location: File, streaming: Boolean): CutIntent? {
        val m = readMetadata(location) ?: return null
        val patchPath = File(location, patchFile.name)
        val oldPatchPath = File(location, oldPatchFile.name)
        val windows: MoltJournalWindows?
        val patch: ByteArray
        val oldPatch: ByteArray
        if (streaming) {
            val replacement = VerifiedCutWindow.open(patchPath, m.patchLen, m.newSha)
            val before = try {
                VerifiedCutWindow.open(oldPatchPath, m.patchLen, m.oldSha)
            } catch (failure: Throwable) {
                runCatching { replacement.close() }.exceptionOrNull()?.let(failure::addSuppressed)
                throw failure
            }
            windows = MoltJournalWindows(replacement, before)
            patch = byteArrayOf()
            oldPatch = byteArrayOf()
        } else {
            requireTrailerMemory(m.patchLen, fresh = false)
            patch = checkNotNull(checkPatch(patchPath, m.patchLen, m.newSha, capture = true))
            oldPatch = checkNotNull(checkPatch(oldPatchPath, m.patchLen, m.oldSha, capture = true))
            windows = null
        }
        return CutIntent(
            archivePath = m.job.archivePath,
            destDir = m.job.destDir,
            sourceId = checkNotNull(m.job.sourceIdentity),
            deleteEmptyZip = m.job.deleteEmptyZip,
            boundary = m.boundary,
            oldSize = m.oldSize,
            newSize = m.newSize,
            oldFileSha = m.oldSha,
            newFileSha = m.newSha,
            suffixSha = m.suffixSha,
            remainingEntries = m.job.remainingEntries,
            filesDone = m.job.filesDone,
            filesTotal = m.job.filesTotal,
            reclaimedBytes = m.job.reclaimedBytes,
            patch = patch,
            oldPatch = oldPatch,
            formatKind = m.job.formatKind,
            outputs = m.outputs,
            prefix = m.prefix,
            oldPrefix = m.oldPrefix,
            historySha = m.historySha,
            historyStart = m.historyStart,
            historyHeaderBytes = m.historyHeaderBytes,
            cumulativeOutputBytes = m.cumulativeOutputBytes,
            journalGeneration = m.job.journalGeneration,
            windows = windows
        )
    }

    private fun readPrefix(props: Properties, key: String, kind: LowSpaceFormatKind): ByteArray {
        val value = props.getProperty(key)
        if (value == null && kind != LowSpaceFormatKind.SEVEN_Z) return byteArrayOf()
        val size = value?.length ?: throw corrupt("missing prefix field")
        val permitted = when (kind) {
            LowSpaceFormatKind.SEVEN_Z -> size == LowSpaceSevenZ.PREFIX_SIZE * 2
            LowSpaceFormatKind.RAR -> size in 32..(LowSpaceRar5.MAX_QO_PREFIX * 2) && size % 2 == 0
            else -> false
        }
        if (!permitted) throw corrupt("prefix field")
        return ByteArray(size / 2) { i ->
            val hi = value[2 * i].digitToIntOrNull(16) ?: throw corrupt("prefix byte")
            val lo = value[2 * i + 1].digitToIntOrNull(16) ?: throw corrupt("prefix byte")
            ((hi shl 4) or lo).toByte()
        }
    }

    private fun checkPatch(file: File, length: Int, expectedSha: String, capture: Boolean): ByteArray? {
        val path = file.toPath()
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || file.length() != length.toLong()) {
            throw corrupt("patch files")
        }
        // Capture only for an actual recovery operation. Validate exactly the declared
        // length on the handle, including EOF, also when streaming a status-only hash.
        val bytes = if (capture) ByteArray(length) else null
        val buffer = bytes ?: ByteArray(minOf(64 * 1024, length))
        val digest = sha256Digest()
        Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { input ->
            var at = 0
            while (at < length) {
                val offset = if (capture) at else 0
                val count = input.read(buffer, offset, minOf(length - at, 64 * 1024))
                if (count <= 0) throw corrupt("short patch")
                digest.update(buffer, offset, count)
                at += count
            }
            if (input.read() >= 0) throw corrupt("patch changed")
        }
        if (digest.digest().toHex() != expectedSha) throw corrupt("patch checksum")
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
        // In the app-private directory published blobs are immutable: future saves
        // write new files and rename them. Link these blobs when supported so that
        // unblocking a low-space job need not duplicate up to 256 MiB of private data.
        // A transient state.tmp is not immutable, so always copy that file.
        val staging = Files.createTempDirectory(dir.toPath(), BACKUP_STAGING_PREFIX)
        val backup = dir.toPath().resolve(QUARANTINE_PREFIX + staging.fileName.toString().removePrefix(BACKUP_STAGING_PREFIX))
        try {
            for ((file, limit) in present) {
                val target = staging.resolve(file.name)
                if (file != tmpStateFile) {
                    val linked = try {
                        Files.createLink(target, file.toPath())
                        true
                    } catch (_: UnsupportedOperationException) {
                        false
                    } catch (_: java.io.IOException) {
                        false
                    }
                    if (linked) {
                        if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) || !Files.isSameFile(target, file.toPath()) ||
                            Files.size(target) > limit
                        ) {
                            throw corrupt("journal changed during backup")
                        }
                        FileChannel.open(target, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { it.force(true) }
                        continue
                    }
                }
                val expected = file.length()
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
            fsyncDir(staging.toFile())
            // Private siblings on the same filesystem. An incomplete backup is never
            // eligible for activation: its final name appears only after all files sync.
            Files.move(staging, backup)
            fsyncDir(dir)
        } catch (e: Exception) {
            // If the rename already succeeded, retain the backup and the active state.
            runCatching {
                present.forEach { (file, _) -> Files.deleteIfExists(staging.resolve(file.name)) }
                Files.deleteIfExists(staging)
            }.exceptionOrNull()?.let(e::addSuppressed)
            throw e
        }
        clear()
    }

    /**
     * Reserved .tmp files are never referenced by a published WAL. A process
     * killed during saveIntent can leave a trailer-sized one and make the next
     * low-space job fail before it gets far enough to replace the temp.
     *
     * Only an explicitly absent active state, a canonical private directory
     * and known regular temp names are eligible. Keep all final sidecars and
     * backup staging evidence when their provenance is uncertain.
     * Caller holds the engine operation lock and has checked source/dest paths.
     */
    fun clearUnusedTemporaryFiles() {
        val root = dir.absoluteFile
        if (root.canonicalFile != root || !Files.isDirectory(root.toPath(), LinkOption.NOFOLLOW_LINKS) ||
            !Files.notExists(stateFile.toPath(), LinkOption.NOFOLLOW_LINKS)
        ) return
        val temps = listOf(tmpStateFile, File(dir, "${patchFile.name}.tmp"), File(dir, "${oldPatchFile.name}.tmp"))
        var changed = false
        for (temp in temps) {
            if (Files.isRegularFile(temp.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                changed = Files.deleteIfExists(temp.toPath()) || changed
            }
        }
        if (changed) fsyncDir(dir)
    }

    fun clear() {
        if (!dir.isDirectory) return
        Files.deleteIfExists(stateFile.toPath())
        // Never remove the trailer files until removal of their state reference is durable.
        fsyncDir(dir)
        Files.deleteIfExists(patchFile.toPath())
        Files.deleteIfExists(oldPatchFile.toPath())
        clearUnusedTemporaryFiles()
    }

    companion object {
        private const val MAX_STATE_BYTES = 2 * 1024 * 1024
        // Maximum ZIP central directory plus opaque 16-bit archive comment,
        // classic/ZIP64 end records and a small framing allowance.
        private const val MAX_PATCH_BYTES = 128 * 1024 * 1024 + 65535 + 1024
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

        private const val BACKUP_STAGING_PREFIX = ".molt-backup-"
        private const val QUARANTINE_PREFIX = "low-space-quarantine-"
        private val QUARANTINE_ID = Regex("low-space-quarantine-[a-zA-Z0-9_-]{1,80}")
        private const val MAX_QUARANTINES_SCANNED = 128
        private const val MAX_QUARANTINES_SHOWN = 20

        /** Fresh work currently holds the replacement trailer and captures the old
         * source window into an array. Keep heap headroom for that pair and the
         * index, decoding and app/UI allocations. Only the array-based fixture
         * reader, not actual restart recovery, loads two arrays at once.
         */
        fun requireTrailerMemory(length: Int, fresh: Boolean) {
            // Normal end markers are tiny; skip runtime accounting for them.
            if (length <= 256 * 1024) return
            val runtime = Runtime.getRuntime()
            if (!trailerFitsHeap(length, fresh, runtime.maxMemory(), runtime.totalMemory() - runtime.freeMemory())) {
                throw LowSpaceException(LowSpaceFailure.IO_ERROR, "Molt trailer exceeds available process memory")
            }
        }

        internal fun trailerFitsHeap(length: Int, fresh: Boolean, max: Long, live: Long): Boolean {
            val reserve = (max / 4L).coerceIn(8L * 1024 * 1024, 64L * 1024 * 1024)
            return 2L * length <= max - reserve && length.toLong() * (if (fresh) 1 else 2) <= max - live - reserve
        }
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

    private fun writeAtomic(target: File, data: MoltCutWindow, expectedSha: String) {
        val tmp = File(dir, "${target.name}.tmp")
        // A stale unpublished temp has no active reference. Never follow or
        // truncate a name that could have been substituted for it.
        Files.deleteIfExists(tmp.toPath())
        FileChannel.open(tmp.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE,
            LinkOption.NOFOLLOW_LINKS).use { channel ->
            val out = Channels.newOutputStream(channel)
            val digest = sha256Digest()
            val buffer = ByteArray(minOf(data.size, CUT_WINDOW_BLOCK_BYTES))
            var at = 0
            while (at < data.size) {
                val count = minOf(buffer.size, data.size - at)
                data.readFully(at, buffer, 0, count)
                digest.update(buffer, 0, count)
                out.write(buffer, 0, count)
                at += count
            }
            if (digest.digest().toHex() != expectedSha) throw corrupt("patch checksum while saving")
            out.flush()
            channel.force(true)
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
