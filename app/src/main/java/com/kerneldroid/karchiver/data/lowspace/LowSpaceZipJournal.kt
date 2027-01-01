package com.kerneldroid.karchiver.data.lowspace

import android.os.Build
import android.system.Os
import android.system.OsConstants
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.Base64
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
    /** Per-volume immutable identity and discarded-range evidence for a raw split archive. */
    val split: MoltSplitCut? = null,
    val classic: MoltClassicZipCut? = null,
    // The old array constructor remains available for fresh in-process cuts/test fixtures;
    // loaded recovery uses pinned windows instead of allocating both payloads.
    private val windows: MoltJournalWindows? = null,
    val cumulativeOutputBytesExact: Boolean = cumulativeOutputBytes != null,
    val parentProgressGeneration: String? = null,
    val mappedOutputId: String? = null
) : Closeable {
    val replacement: MoltCutWindow get() = windows?.replacement ?: HeapCutWindow(patch)
    val before: MoltCutWindow get() = windows?.before ?: HeapCutWindow(oldPatch)
    override fun close() { windows?.close() }

    val knownOutputBytes: Long get() = cumulativeOutputBytes ?: outputs.orEmpty().sumOf { it.length }
    val knownOutputBytesExact: Boolean get() = cumulativeOutputBytes != null && cumulativeOutputBytesExact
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
    // Only a predecessor while a following cut is active. The authoritative
    // state name never disappears between committed batches.
    private val progressFile = File(dir, "low-space-zip.progress")
    private val tmpProgressFile = File(dir, "low-space-zip.progress.tmp")

    private val privateRoot by lazy { dir.canonicalFile.toPath() }
    private val reservedNames = setOf(
        stateFile.name, tmpStateFile.name, patchFile.name, oldPatchFile.name,
        progressFile.name, tmpProgressFile.name, MoltStageLedger.DIRECTORY, MoltPartialJournal.PRESENCE, "${MoltPartialJournal.PRESENCE}.tmp", "${patchFile.name}.tmp", "${oldPatchFile.name}.tmp"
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
        if (first.equals(MoltJournalLock.NAME, ignoreCase = true) || first in reservedNames || first.startsWith(QUARANTINE_PREFIX) || first.startsWith(BACKUP_STAGING_PREFIX)) {
            throw LowSpaceException(LowSpaceFailure.RECOVERY_PATH_CONFLICT, "Archive payload overlaps Molt recovery storage")
        }
    }

    fun hasPending(): Boolean = !Files.notExists(stateFile.toPath(), LinkOption.NOFOLLOW_LINKS) ||
        !Files.notExists(progressFile.toPath(), LinkOption.NOFOLLOW_LINKS) ||
        !Files.notExists(File(dir,MoltPartialJournal.PRESENCE).toPath(),LinkOption.NOFOLLOW_LINKS)

    fun saveIntent(intent: CutIntent): String {
        if (intent.mappedOutputId != null && mappedOutputRoot(intent.sourceId, intent.mappedOutputId) == null)
            throw corrupt("mapped output binding")
        val previous = authoritativeMetadata(dir)
        if (previous != null && previous.job.recoveryStage != MoltRecoveryStage.COMMITTED_REMAINDER) {
            throw LowSpaceException(LowSpaceFailure.JOB_PENDING, "An active or unreadable cut already exists")
        }
        if (intent.replacement.size != intent.before.size || intent.replacement.size > MAX_PATCH_BYTES ||
            !intent.newFileSha.isSha256() || !intent.oldFileSha.isSha256()
        ) throw corrupt("patch geometry or digest")
        intent.outputs?.let { requireAtomicOutputBudget(it.asSequence().map(CutOutput::relativePath)) }
        if (MoltFrame.hasTarRestarts(intent.formatKind) &&
            (intent.boundary != 0L || intent.remainingEntries != 0) &&
            (intent.boundary <= 0L || intent.remainingEntries <= 0 || intent.outputs == null ||
                !intent.historySha.isSha256() || intent.historyHeaderBytes != 0 || intent.historyStart != 0L))
            throw corrupt("compressed TAR retained-prefix evidence")
        if (intent.formatKind == LowSpaceFormatKind.SEVEN_Z && intent.historySha.isNotEmpty() &&
            (!intent.historySha.isSha256() || intent.historyHeaderBytes != 0 || intent.historyStart != 0L ||
                intent.outputs == null || intent.boundary < LowSpaceSevenZ.PREFIX_SIZE || intent.remainingEntries <= 0 ||
                intent.oldSize > MoltSevenZBrotliRestart.MAX_PACKED || intent.prefix.size != LowSpaceSevenZ.PREFIX_SIZE ||
                intent.oldPrefix.size != LowSpaceSevenZ.PREFIX_SIZE)) throw corrupt("7z restart history proof")
        val split = intent.split
        if (split != null) {
            if (intent.formatKind != MoltSplitArchiveAccess.profile(File(intent.archivePath).name) ||
                intent.deleteEmptyZip || intent.outputs == null || !intent.suffixSha.isSha256() ||
                intent.historySha.isNotEmpty()
            ) throw corrupt("split cut proof")
            split.validate(intent.archivePath, intent.sourceId, intent.oldSize, intent.newSize)
        } else if (MoltSplitArchiveAccess.isSplitIdentity(intent.sourceId)) throw corrupt("missing split cut proof")
        val classic = intent.classic
        if (classic != null) {
            if (split != null || intent.formatKind != LowSpaceFormatKind.ZIP || intent.deleteEmptyZip ||
                intent.outputs == null || !intent.suffixSha.isSha256() || intent.historySha.isNotEmpty() ||
                !MoltClassicZipAccess.isClassicIdentity(intent.sourceId)
            ) throw corrupt("classic ZIP cut proof")
            classic.validate(intent.archivePath, intent.sourceId, intent.boundary, intent.oldSize, intent.newSize)
            val normalized = MoltClassicZipAccess.normalizeTrailer(
                classic.replacement, classic.parts.map { it.newLength }, classic.finalOffset
            )
            if (sha256Hex(normalized) != intent.newFileSha) throw corrupt("classic ZIP replacement")
        } else if (MoltClassicZipAccess.isClassicIdentity(intent.sourceId)) throw corrupt("missing classic ZIP cut proof")
        if (previous != null) {
            requireFollower(previous, intent)
            // Never overwrite a sidecar before the authoritative committed state
            // is durable. Preserve the exact predecessor generation under a
            // second bounded private name while the next cut is active.
            fsyncDir(dir)
            val committed = readState(stateFile) ?: throw corrupt("missing committed state")
            if (committed.generation != previous.job.journalGeneration) throw corrupt("committed state changed")
            writeStateBytes(progressFile, tmpProgressFile, committed.payload)
        }
        return publishActiveIntent(intent, previous?.job?.journalGeneration)
    }

    private fun publishActiveIntent(intent: CutIntent, parentGeneration: String?): String {
        val split = intent.split
        val props = Properties().apply {
            setProperty("version", if (intent.mappedOutputId == null) "6" else "7")
            intent.mappedOutputId?.let { setProperty("mappedOutput", it) }
            setProperty("cutVersion", when {
                intent.historySha.isNotEmpty() && intent.historyHeaderBytes > 0 -> "5"
                intent.historySha.isNotEmpty() -> "4"
                intent.outputs == null -> "2"
                else -> "3"
            })
            parentGeneration?.let { setProperty("checkpointParent", it) }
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
            split?.let {
                setProperty("split.capacity", it.capacity.toString())
                setProperty("split.count", it.parts.size.toString())
                it.parts.forEachIndexed { index, part ->
                    setProperty("split.path.$index", part.path)
                    setProperty("split.id.$index", part.identity)
                    setProperty("split.old.$index", part.oldLength.toString())
                    setProperty("split.new.$index", part.newLength.toString())
                    setProperty("split.sha.$index", part.discardSha)
                }
            }
            intent.classic?.let {
                setProperty("classic.count", it.parts.size.toString())
                setProperty("classic.offset", it.finalOffset.toString())
                setProperty("classic.before", Base64.getEncoder().encodeToString(it.before))
                setProperty("classic.replacement", Base64.getEncoder().encodeToString(it.replacement))
                it.parts.forEachIndexed { index, part ->
                    setProperty("classic.path.$index", part.path)
                    setProperty("classic.id.$index", part.identity)
                    setProperty("classic.old.$index", part.oldLength.toString())
                    setProperty("classic.new.$index", part.newLength.toString())
                    setProperty("classic.sha.$index", part.discardSha)
                }
            }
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
            intent.cumulativeOutputBytes?.let {
                setProperty("outputBytes", it.toString())
                setProperty("outputBytesExact", intent.cumulativeOutputBytesExact.toString())
            }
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
        val payload = encodeState(props)
        // A newly created journal directory is itself an entry in its parent.
        // Persist that chain before relying on a state file inside it for the first cut.
        ensureJournalDirectory()
        writeAtomic(patchFile, intent.replacement, intent.newFileSha)
        writeAtomic(oldPatchFile, intent.before, intent.oldFileSha)
        // Make both dependencies durable before replacing the authoritative state.
        // While they are written, the old committed state still blocks downgrade
        // and may safely resume the unchanged source.
        fsyncDir(dir)
        writeStateBytes(stateFile, tmpStateFile, payload.bytes)
        return payload.generation
    }

    private data class EncodedState(val bytes: ByteArray, val generation: String)

    private fun requireStateSize(props: Properties, bytes: Int) {
        val classic = props.containsKey("classic.count") && props.getProperty("format") == LowSpaceFormatKind.ZIP.name
        val limit = if (classic) MAX_STATE_BYTES else 2 * 1024 * 1024
        if (bytes > limit) throw corrupt("oversized state")
    }

    private fun encodeState(props: Properties): EncodedState {
        val body = ByteArrayOutputStream().apply { props.store(this, "KArchiver low-space archive") }.toByteArray()
        val generation = sha256Hex(body)
        val payload = ByteArrayOutputStream(body.size + 65).apply {
            write(generation.toByteArray(StandardCharsets.US_ASCII))
            write('\n'.code)
            write(body)
        }.toByteArray()
        requireStateSize(props, payload.size)
        return EncodedState(payload, generation)
    }

    private fun ensureJournalDirectory() {
        val missing = generateSequence(dir.absoluteFile) { it.parentFile }.takeWhile { !it.exists() }.toList()
        Files.createDirectories(dir.toPath())
        for (created in missing) created.parentFile?.let(::fsyncDir)
    }

    private fun writeStateBytes(target: File, temp: File, payload: ByteArray) {
        if (payload.size > MAX_STATE_BYTES) throw corrupt("oversized state")
        Files.deleteIfExists(temp.toPath())
        FileChannel.open(temp.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE,
            LinkOption.NOFOLLOW_LINKS).use { channel ->
            val out = Channels.newOutputStream(channel)
            out.write(payload)
            out.flush()
            channel.force(true)
        }
        moveAtomic(temp, target)
        fsyncDir(dir)
    }

    // Array-backed compatibility reader for small test fixtures.
    fun loadIntent(): CutIntent? = loadIntent(dir, streaming = false)

    /** Production readers own the pinned sidecars until the recovery step completes. */
    fun openIntent(): CutIntent? = loadIntent(dir, streaming = true)

    fun openQuarantinedIntent(id: String): CutIntent =
        loadIntent(quarantineDirectory(id), streaming = true) ?: throw corrupt("missing archived cut")

    fun stage(): MoltRecoveryStage? = authoritativeMetadata(dir)?.job?.recoveryStage

    fun committedRecord(): Metadata? =
        authoritativeMetadata(dir)?.takeIf { it.job.recoveryStage == MoltRecoveryStage.COMMITTED_REMAINDER }

    fun quarantinedRecord(id: String): Metadata =
        authoritativeMetadata(quarantineDirectory(id)) ?: throw corrupt("missing archived state")

    /** The previous committed batch is still authenticated while its follower
     * is active. Expose only that generation-bound proof; old journals
     * without a predecessor continue to return null. */
    fun activePredecessor(expectedGeneration: String, quarantineId: String? = null): Metadata? {
        val location = if (quarantineId == null) dir else quarantineDirectory(quarantineId)
        val active = authoritativeMetadata(location) ?: throw corrupt("missing active cut")
        if (active.job.recoveryStage != MoltRecoveryStage.CUT_INTENT ||
            active.job.journalGeneration != expectedGeneration
        ) throw corrupt("active predecessor generation")
        return predecessor(location, active)
    }

    /** This preview only reads bounded private state metadata, never archive or patch contents. */
    fun listQuarantinedJobs(archivePath: String? = null): List<QuarantinedLowSpaceJob> {
        if (!dir.isDirectory) return emptyList()
        val matches = Files.newDirectoryStream(dir.toPath(), "$QUARANTINE_PREFIX*").use { stream ->
            stream.asSequence().take(MAX_QUARANTINES_SCANNED).mapNotNull { candidate ->
                val id = candidate.fileName.toString()
                runCatching {
                    val folder = quarantineDirectory(id)
                    val record = authoritativeMetadata(folder) ?: return@runCatching null
                    if ((archivePath != null && record.job.archivePath != archivePath) || record.outputs == null ||
                        !record.suffixSha.isSha256()
                    ) return@runCatching null
                    val summary = record.job
                    if (!File(summary.archivePath).isAbsolute || !File(summary.destDir).isAbsolute) return@runCatching null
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

    private data class VerifiedState(
        val properties: Properties, val generation: String, val cutVersion: String,
        val stage: MoltRecoveryStage, val payload: ByteArray
    )

    private fun readState(file: File): VerifiedState? {
        val path = file.toPath()
        if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) return null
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
        requireStateSize(props, bytes.size)
        val wireVersion = props.getProperty("version")
        val checkpoint = wireVersion == "6" || wireVersion == "7"
        if ((wireVersion == "7") != props.containsKey("mappedOutput")) throw corrupt("mapped output version")
        if (checkpoint && props.getProperty("intentNonce")?.let {
                runCatching { UUID.fromString(it).toString() == it }.getOrDefault(false)
            } != true
        ) throw corrupt("missing or invalid state nonce")
        val cutVersion = if (checkpoint) props.getProperty("cutVersion") else wireVersion
        if (cutVersion !in setOf("1", "2", "3", "4", "5")) throw corrupt("journal version")
        val stage = when (props.getProperty("phase")) {
            "CUT_INTENT" -> MoltRecoveryStage.CUT_INTENT
            "COMMITTED_REMAINDER" -> if (checkpoint) MoltRecoveryStage.COMMITTED_REMAINDER
                else throw corrupt("legacy committed phase")
            "ACTIVATION_STAGING" -> throw LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT,
                "Archived cut activation was interrupted; quarantine staging and reactivate the original backup")
            else -> throw corrupt("journal phase")
        }
        if (!checkpoint && (props.containsKey("checkpointParent") || props.containsKey("cleanupAuthorized"))) {
            throw corrupt("legacy checkpoint fields")
        }
        return VerifiedState(props, expectedHash, checkNotNull(cutVersion), stage, bytes)
    }

    private fun readFormat(props: Properties, cutVersion: String): LowSpaceFormatKind =
        if (cutVersion == "1") LowSpaceFormatKind.ZIP else {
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

    private fun readJob(props: Properties, kind: LowSpaceFormatKind, generation: String,
                        stage: MoltRecoveryStage): PendingLowSpaceJob {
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
            journalGeneration = generation,
            recoveryStage = stage,
            mappedOutputId = props.getProperty("mappedOutput")?.also {
                if (mappedOutputRoot(props.getProperty("sourceId"), it) == null) throw corrupt("mapped output binding")
            }
        )
    }

    /** A status poll validates both sidecars but never needs their payloads in the Android heap. */
    data class PendingRecord(
        val job: PendingLowSpaceJob, val oldSize: Long, val hasOutputProof: Boolean,
        val boundary: Long, val newSize: Long, val oldPatchSha: String, val suffixSha: String,
        val oldPrefix: ByteArray, val prefix: ByteArray, val historySha: String, val historyStart: Long, val historyHeaderBytes: Int,
        val split: MoltSplitCut? = null,
        val classic: MoltClassicZipCut? = null
    )

    /**
     * A checksum-validated, bounded header and predecessor are enough to
     * identify protected paths. This does not prove any trailer, output, or
     * permission and is never used to authorize recovery, discard or a cut.
     */
    fun conflictJob(): PendingLowSpaceJob? {
        val metadata = authoritativeMetadata(dir) ?: return null
        val job = metadata.job
        for (name in listOf(job.archivePath, job.destDir)) {
            val path = File(name).toPath()
            if (!path.isAbsolute || path.normalize() != path) throw corrupt("conflict path")
        }
        val identity = job.sourceIdentity ?: throw corrupt("conflict source identity")
        val split = MoltSplitArchiveAccess.parseIdentity(identity)
        val classic = MoltClassicZipAccess.parseIdentity(identity)
        if (split != null) {
            if (metadata.split == null || metadata.classic != null ||
                MoltSplitArchiveAccess.profile(File(job.archivePath).name) != job.formatKind) {
                throw corrupt("conflict split profile")
            }
        } else if (classic != null) {
            if (metadata.classic == null || metadata.split != null || job.formatKind != LowSpaceFormatKind.ZIP ||
                !MoltClassicZipAccess.isFinal(File(job.archivePath).name)
            ) throw corrupt("conflict classic ZIP profile")
        } else {
            if (metadata.split != null || metadata.classic != null || MoltSplitArchiveAccess.isSplitIdentity(identity) ||
                MoltClassicZipAccess.isClassicIdentity(identity)) throw corrupt("conflict split identity")
            val components = identity.split(':')
            val actor = components.dropLast(2)
            val validActor = actor.isEmpty() ||
                actor == listOf("saf", "com.android.externalstorage.documents") ||
                actor == listOf("shizuku", "0") || actor == listOf("shizuku", "2000") ||
                actor == listOf("nightzuku", "0") || actor == listOf("nightzuku", "2000")
            if (components.size < 2 || !validActor ||
                components.takeLast(2).any { it.toLongOrNull()?.toString() != it }
            ) throw corrupt("conflict source actor")
        }
        return job
    }

    fun pendingRecord(): PendingRecord? {
        val m = authoritativeMetadata(dir)?.takeIf { it.job.recoveryStage == MoltRecoveryStage.CUT_INTENT }
            ?: return null
        checkPatch(patchFile, m.patchLen, m.newSha, capture = false)
        checkPatch(oldPatchFile, m.patchLen, m.oldSha, capture = false)
        return PendingRecord(
            m.job, m.oldSize, m.outputs != null && m.suffixSha.isNotEmpty(),
            m.boundary, m.newSize, m.oldSha, m.suffixSha, m.oldPrefix, m.prefix, m.historySha, m.historyStart, m.historyHeaderBytes,
            m.split, m.classic
        )
    }

    data class Metadata(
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
        val cumulativeOutputBytes: Long?,
        val split: MoltSplitCut? = null,
        val classic: MoltClassicZipCut? = null,
        val cumulativeOutputBytesExact: Boolean,
        val parentProgressGeneration: String?,
        val cleanupAuthorized: Boolean
    )

    private fun readMetadata(location: File, predecessor: Boolean = false): Metadata? {
        val state = readState(File(location, if (predecessor) progressFile.name else stateFile.name)) ?: return null
        if (predecessor && state.stage != MoltRecoveryStage.COMMITTED_REMAINDER) throw corrupt("predecessor phase")
        val props = state.properties
        val version = state.cutVersion
        val formatKind = readFormat(props, version)
        val job = readJob(props, formatKind, state.generation, state.stage)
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
        if (formatKind == LowSpaceFormatKind.TAR && (prefix.isNotEmpty() || oldPrefix.isNotEmpty()) &&
            (version != "3" || !prefix.contentEquals(oldPrefix) || job.deleteEmptyZip ||
                (job.remainingEntries == 0 && boundary != prefix.size.toLong()))
        ) throw corrupt("TAR label prefix must remain unchanged")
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
                outputs != null && it.isSha256() &&
                    ((formatKind == LowSpaceFormatKind.RAR &&
                        (version == "5" || boundary in 1L..LowSpaceRarFormat.MAX_REPLAY_BYTES)) ||
                        (MoltFrame.hasTarRestarts(formatKind) && version == "4" &&
                            boundary > 0L && job.remainingEntries > 0) ||
                        (formatKind == LowSpaceFormatKind.SEVEN_Z && version == "4" &&
                            boundary >= LowSpaceSevenZ.PREFIX_SIZE && oldSize <= MoltSevenZBrotliRestart.MAX_PACKED &&
                            job.remainingEntries > 0 && prefix.size == LowSpaceSevenZ.PREFIX_SIZE &&
                            oldPrefix.size == LowSpaceSevenZ.PREFIX_SIZE))
            } ?: throw corrupt("historySha")
        } else {
            if (props.containsKey("historySha")) throw corrupt("Unexpected historySha")
            ""
        }
        if (MoltFrame.hasTarRestarts(formatKind) &&
            (boundary != 0L || job.remainingEntries != 0) &&
            (version != "4" || boundary <= 0L || job.remainingEntries <= 0 || outputs == null ||
                historySha.isEmpty() || ((prefix.isNotEmpty() || oldPrefix.isNotEmpty()) &&
                    !(formatKind == LowSpaceFormatKind.TAR_ZST && MoltZstdProjection.validTransition(oldPrefix, prefix))) ||
                (!(formatKind == LowSpaceFormatKind.TAR_GZ && patchLen in MoltGzipProjection.markerSize..MoltGzipProjection.markerLimit) &&
                    !(formatKind == LowSpaceFormatKind.TAR_BZ2 && patchLen in 21..MoltBzipProjection.MARKER_LIMIT) &&
                    !(formatKind == LowSpaceFormatKind.TAR_XZ && patchLen in MoltXzProjection.minMarker..MoltXzProjection.markerLimit) &&
                    !(formatKind == LowSpaceFormatKind.TAR_ZST &&
                        (patchLen in 8..MoltZstdProjection.markerLimit ||
                            patchLen == MoltZstdProjection.endBlock.size && newPatchSha == sha256Hex(MoltZstdProjection.endBlock))) &&
                    (patchLen != checkNotNull(MoltFrame.trailer(formatKind)).size ||
                        newPatchSha != sha256Hex(checkNotNull(MoltFrame.trailer(formatKind)))))))
            throw corrupt("compressed TAR retained-prefix evidence")
        if (formatKind == LowSpaceFormatKind.TAR_ZST && (oldPrefix.isNotEmpty() || prefix.isNotEmpty()) &&
            (job.remainingEntries <= 0 || boundary <= 0 || !MoltZstdProjection.validTransition(oldPrefix, prefix)))
            throw corrupt("Zstandard header transition")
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
        val split = if (MoltSplitArchiveAccess.isSplitIdentity(checkNotNull(job.sourceIdentity)) ||
            props.stringPropertyNames().any { it.startsWith("split.") }) {
            if (version != "3" || formatKind != MoltSplitArchiveAccess.profile(File(job.archivePath).name) ||
                job.deleteEmptyZip || outputs == null || !suffixSha.isSha256() || historySha.isNotEmpty()
            ) throw corrupt("split cut proof")
            val capacity = props.getProperty("split.capacity")?.toLongOrNull() ?: throw corrupt("split capacity")
            val count = props.getProperty("split.count")?.toIntOrNull()?.takeIf { it in 2..MoltSplitArchiveAccess.MAX_PARTS }
                ?: throw corrupt("split count")
            val keys = hashSetOf("split.capacity", "split.count")
            val parts = List(count) { index ->
                fun field(name: String): String {
                    val key = "split.$name.$index"
                    keys.add(key)
                    return props.getProperty(key) ?: throw corrupt("split $name")
                }
                MoltSplitPartProof(field("path"), field("id"),
                    field("old").toLongOrNull() ?: throw corrupt("split old length"),
                    field("new").toLongOrNull() ?: throw corrupt("split new length"), field("sha"))
            }
            if (props.stringPropertyNames().any { it.startsWith("split.") && it !in keys }) {
                throw corrupt("unexpected split proof field")
            }
            MoltSplitCut(capacity, parts).also {
                it.validate(job.archivePath, checkNotNull(job.sourceIdentity), oldSize, newSize)
            }
        } else null
        val classic = if (MoltClassicZipAccess.isClassicIdentity(checkNotNull(job.sourceIdentity)) ||
            props.stringPropertyNames().any { it.startsWith("classic.") }) {
            if (props.getProperty("version") !in setOf("6", "7") || version != "3" || formatKind != LowSpaceFormatKind.ZIP ||
                split != null || job.deleteEmptyZip || outputs == null || !suffixSha.isSha256() ||
                historySha.isNotEmpty() || patchLen !in 22..MoltClassicZipAccess.MAX_TRAILER
            ) throw corrupt("classic ZIP cut proof")
            val count = props.getProperty("classic.count")?.toIntOrNull()?.takeIf { it in 2..MoltClassicZipAccess.MAX_PARTS }
                ?: throw corrupt("classic ZIP part count")
            val offset = props.getProperty("classic.offset")?.toLongOrNull() ?: throw corrupt("classic ZIP final offset")
            val keys = hashSetOf("classic.count", "classic.offset", "classic.before", "classic.replacement")
            fun window(name: String): ByteArray {
                val encoded = props.getProperty("classic.$name") ?: throw corrupt("classic ZIP window")
                if (encoded.length != ((patchLen + 2) / 3) * 4) throw corrupt("classic ZIP window size")
                val bytes = try { Base64.getDecoder().decode(encoded) } catch (_: IllegalArgumentException) {
                    throw corrupt("classic ZIP window encoding")
                }
                if (bytes.size != patchLen || Base64.getEncoder().encodeToString(bytes) != encoded)
                    throw corrupt("classic ZIP window encoding")
                return bytes
            }
            val parts = List(count) { index ->
                fun field(name: String): String {
                    val key = "classic.$name.$index"
                    keys.add(key)
                    return props.getProperty(key) ?: throw corrupt("classic ZIP $name")
                }
                MoltSplitPartProof(field("path"), field("id"),
                    field("old").toLongOrNull() ?: throw corrupt("classic ZIP old length"),
                    field("new").toLongOrNull() ?: throw corrupt("classic ZIP new length"), field("sha"))
            }
            if (props.stringPropertyNames().any { it.startsWith("classic.") && it !in keys })
                throw corrupt("unexpected classic ZIP proof field")
            MoltClassicZipCut(parts, offset, window("before"), window("replacement")).also {
                it.validate(job.archivePath, checkNotNull(job.sourceIdentity), boundary, oldSize, newSize)
                val normalized = MoltClassicZipAccess.normalizeTrailer(it.replacement, parts.map { part -> part.newLength }, offset)
                if (sha256Hex(normalized) != newPatchSha) throw corrupt("classic ZIP replacement")
            }
        } else null
        val exactBytes = props.getProperty("outputBytesExact")?.let {
            it.toBooleanStrictOrNull()?.takeIf { cumulativeOutputBytes != null } ?: throw corrupt("outputBytesExact")
        } ?: (cumulativeOutputBytes != null)
        val parent = props.getProperty("checkpointParent")?.takeIf { it.isSha256() }
        if (props.containsKey("checkpointParent") && parent == null) throw corrupt("checkpointParent")
        val cleanup = props.getProperty("cleanupAuthorized")?.let {
            it.toBooleanStrictOrNull() ?: throw corrupt("cleanupAuthorized")
        } ?: false
        if (state.stage == MoltRecoveryStage.COMMITTED_REMAINDER &&
            (outputs == null || suffixSha.isEmpty() || patchLen == 0 ||
                job.filesTotal - job.filesDone > job.remainingEntries)
        ) throw corrupt("incomplete committed evidence")
        if (cleanup && (state.stage != MoltRecoveryStage.COMMITTED_REMAINDER || job.remainingEntries != 0 ||
                split != null || classic != null || !job.deleteEmptyZip || newSize !in 1L..1024L)
        ) throw corrupt("invalid final cleanup authorization")
        return Metadata(
            job = job.copy(bytesDone = cumulativeOutputBytes ?: batchBytes, bytesDoneExact = exactBytes,
                finalCleanupAuthorized = cleanup),
            patchLen = patchLen, boundary = boundary, oldSize = oldSize, newSize = newSize,
            newSha = newPatchSha, oldSha = oldPatchSha, suffixSha = suffixSha, outputs = outputs,
            prefix = prefix, oldPrefix = oldPrefix, historySha = historySha, historyStart = historyStart,
            historyHeaderBytes = historyHeaderBytes, cumulativeOutputBytes = cumulativeOutputBytes,
            split = split, classic = classic,
            cumulativeOutputBytesExact = exactBytes, parentProgressGeneration = parent, cleanupAuthorized = cleanup
        )
    }

    private fun loadIntent(location: File, streaming: Boolean): CutIntent? {
        val m = authoritativeMetadata(location)?.takeIf { it.job.recoveryStage == MoltRecoveryStage.CUT_INTENT }
            ?: return null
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
            split = m.split, classic = m.classic, mappedOutputId = m.job.mappedOutputId,
            windows = windows,
            cumulativeOutputBytesExact = m.cumulativeOutputBytesExact,
            parentProgressGeneration = m.parentProgressGeneration
        )
    }

    /**
     * A v6 authoritative record always names the current state. The predecessor
     * is only required by an active cut that names its exact generation. A
     * committed state wins over stale sidecars/predecessor from its interrupted
     * cleanup or from a not-yet-published following cut.
     */
    private fun authoritativeMetadata(location: File): Metadata? {
        val record = readMetadata(location)
        if (record == null) {
            if (!Files.notExists(File(location, progressFile.name).toPath(), LinkOption.NOFOLLOW_LINKS)) {
                throw corrupt("orphan committed predecessor")
            }
            return null
        }
        if (record.job.recoveryStage == MoltRecoveryStage.CUT_INTENT) predecessor(location, record)
        return record
    }

    private fun predecessor(location: File, active: Metadata): Metadata? {
        val prior = readMetadata(location, predecessor = true)
        if (active.parentProgressGeneration == null) {
            if (prior != null) throw corrupt("unbound committed predecessor")
            return null
        }
        if (prior == null || prior.job.journalGeneration != active.parentProgressGeneration) {
            throw corrupt("committed predecessor generation")
        }
        requireFollower(prior, active)
        return prior
    }

    private fun requireFollower(prior: Metadata, active: Metadata) {
        if (prior.job.mappedOutputId != active.job.mappedOutputId) throw corrupt("mapped output changed between cuts")
        if (active.job.formatKind == LowSpaceFormatKind.TAR && !prior.prefix.contentEquals(active.oldPrefix))
            throw corrupt("TAR volume label changed between cuts")
        requireFollower(
            prior, active.job.archivePath, active.job.destDir, checkNotNull(active.job.sourceIdentity),
            active.job.formatKind, active.job.deleteEmptyZip, active.oldSize, active.newSize,
            active.job.remainingEntries, active.job.filesDone, active.job.filesTotal, active.job.reclaimedBytes,
            active.job.bytesDone, active.job.bytesDoneExact, active.outputs, active.split, active.classic
        )
    }

    private fun requireFollower(prior: Metadata, intent: CutIntent) {
        if (prior.job.mappedOutputId != intent.mappedOutputId) throw corrupt("mapped output changed between cuts")
        if (intent.formatKind == LowSpaceFormatKind.TAR && !prior.prefix.contentEquals(intent.oldPrefix))
            throw corrupt("TAR volume label changed between cuts")
        requireFollower(
            prior, intent.archivePath, intent.destDir, intent.sourceId, intent.formatKind, intent.deleteEmptyZip,
            intent.oldSize, intent.newSize, intent.remainingEntries, intent.filesDone, intent.filesTotal,
            intent.reclaimedBytes, intent.knownOutputBytes, intent.knownOutputBytesExact, intent.outputs, intent.split, intent.classic
        )
    }

    private fun requireFollower(
        prior: Metadata, archive: String, dest: String, sourceId: String,
        format: LowSpaceFormatKind, deleteEmpty: Boolean, oldSize: Long, newSize: Long,
        remaining: Int, done: Int, total: Int, reclaimed: Long,
        bytesDone: Long, bytesExact: Boolean, outputs: List<CutOutput>?, split: MoltSplitCut?, classic: MoltClassicZipCut?
    ) {
        val job = prior.job
        val previousSplit = prior.split
        if ((previousSplit == null) != (split == null) ||
            (previousSplit != null && split != null && (
                previousSplit.capacity != split.capacity || previousSplit.parts.size != split.parts.size ||
                previousSplit.parts.zip(split.parts).any { (a, b) ->
                    a.path != b.path || a.identity != b.identity || a.newLength != b.oldLength
                }))
        ) throw corrupt("split cut does not follow committed geometry")
        val previousClassic = prior.classic
        if ((previousClassic == null) != (classic == null) ||
            (previousClassic != null && classic != null && (
                previousClassic.parts.size != classic.parts.size ||
                previousClassic.parts.zip(classic.parts).any { (a, b) ->
                    a.path != b.path || a.identity != b.identity || a.newLength != b.oldLength
                }))
        ) throw corrupt("classic ZIP cut does not follow committed geometry")
        if (job.recoveryStage != MoltRecoveryStage.COMMITTED_REMAINDER || prior.cleanupAuthorized ||
            job.remainingEntries == 0 || job.archivePath != archive || job.destDir != dest ||
            job.sourceIdentity != sourceId || job.formatKind != format || job.deleteEmptyZip != deleteEmpty ||
            prior.newSize != oldSize || oldSize <= newSize || newSize < 0 ||
            remaining !in 0..job.remainingEntries || total != job.filesTotal || outputs == null ||
            done.toLong() != job.filesDone.toLong() + outputs.count { !it.isDirectory } ||
            reclaimed != Math.addExact(job.reclaimedBytes, oldSize - newSize) ||
            bytesDone != outputs.fold(job.bytesDone) { sum, output -> Math.addExact(sum, output.length) } ||
            bytesExact != job.bytesDoneExact
        ) throw corrupt("cut does not follow committed remainder")
    }

    private fun committedProperties(state: VerifiedState): Properties =
        Properties().apply {
            putAll(state.properties)
            setProperty("version", if (containsKey("mappedOutput")) "7" else "6")
            setProperty("cutVersion", state.cutVersion)
            setProperty("phase", "COMMITTED_REMAINDER")
            setProperty("intentNonce", UUID.randomUUID().toString())
            remove("cleanupAuthorized")
            // A committed state has no predecessor dependency.
            remove("checkpointParent")
        }

    private fun publishState(props: Properties): String {
        ensureJournalDirectory()
        val encoded = encodeState(props)
        writeStateBytes(stateFile, tmpStateFile, encoded.bytes)
        return encoded.generation
    }

    /** Caller has completed applyCut and checked the actual synced new size,
     * trailer and output proof. Old readers see the authoritative v6 state and
     * refuse it rather than starting an unrelated destructive job. */
    fun commitProgress(expectedGeneration: String) {
        val active = authoritativeMetadata(dir) ?: throw corrupt("no active cut to commit")
        if (active.job.recoveryStage != MoltRecoveryStage.CUT_INTENT ||
            active.job.journalGeneration != expectedGeneration || active.outputs == null ||
            active.suffixSha.isEmpty() || active.patchLen == 0 ||
            active.job.filesTotal - active.job.filesDone > active.job.remainingEntries
        ) throw corrupt("active cut changed before checkpoint handoff")
        val state = readState(stateFile) ?: throw corrupt("active state disappeared")
        if (state.generation != expectedGeneration) throw corrupt("active generation changed")
        // Atomic replacement retains the previous active WAL on failure; no
        // sidecar is removed until the committed state is durable.
        publishState(committedProperties(state))
        clearCommittedAuxiliaries()
    }

    /** A verified committed remainder no longer references any trailer blobs.
     * Also covers process death after committing or before publishing a later cut. */
    fun clearCommittedAuxiliaries() {
        val record = authoritativeMetadata(dir) ?: throw corrupt("missing committed state")
        if (record.job.recoveryStage != MoltRecoveryStage.COMMITTED_REMAINDER) throw corrupt("active cut still exists")
        fsyncDir(dir)
        deleteAuxiliaryFiles()
    }

    /** Explicitly abandoning an untouched active cut or restoring its original
     * bytes must bring back the earlier committed job, if one exists. */
    fun abandonActiveCut(expectedGeneration: String) {
        val active = authoritativeMetadata(dir) ?: throw corrupt("missing active cut")
        if (active.job.recoveryStage != MoltRecoveryStage.CUT_INTENT || active.job.journalGeneration != expectedGeneration) {
            throw corrupt("active cut changed")
        }
        val prior = predecessor(dir, active)
        if (prior == null) {
            Files.delete(stateFile.toPath())
            fsyncDir(dir)
            deleteAuxiliaryFiles()
        } else {
            val saved = readState(progressFile) ?: throw corrupt("committed predecessor disappeared")
            if (saved.generation != prior.job.journalGeneration) throw corrupt("committed predecessor changed")
            publishState(committedProperties(saved))
            clearCommittedAuxiliaries()
        }
    }

    /** Resuming an archived committed record does not restore old cut blobs. */
    fun activateCommitted(id: String, expectedGeneration: String): PendingLowSpaceJob {
        if (hasPending()) throw LowSpaceException(LowSpaceFailure.JOB_PENDING, "Resolve pending recovery first")
        val folder = quarantineDirectory(id)
        val archived = authoritativeMetadata(folder) ?: throw corrupt("missing archived state")
        if (archived.job.journalGeneration != expectedGeneration || archived.outputs == null ||
            archived.suffixSha.isEmpty() || archived.patchLen == 0
        ) throw corrupt("archived committed evidence")
        val raw = readState(File(folder, stateFile.name)) ?: throw corrupt("archived state disappeared")
        if (raw.generation != expectedGeneration) throw corrupt("archived state changed")
        // Caller has validated source at the recorded committed size read-only.
        val props = committedProperties(raw).apply {
            if (archived.cleanupAuthorized) setProperty("cleanupAuthorized", "true")
        }
        publishState(props)
        return checkNotNull(committedRecord()).job
    }

    /**
     * Activation itself must not briefly present the predecessor as a live
     * committed remainder: the selected source may already be torn. Publish
     * a downgrade-blocking staging record, then the predecessor and both
     * authenticated blobs, and replace staging with the complete active cut
     * only after all dependencies are durable. The original backup is never
     * modified. A process death leaves an explicit staging blocker that can
     * be quarantined before reactivating the preserved original backup.
     */
    fun activateArchivedIntent(id: String, intent: CutIntent): String {
        if (hasPending()) throw LowSpaceException(LowSpaceFailure.JOB_PENDING, "Resolve pending recovery first")
        val folder = quarantineDirectory(id)
        val active = authoritativeMetadata(folder) ?: throw corrupt("missing archived cut")
        if (active.job.recoveryStage != MoltRecoveryStage.CUT_INTENT ||
            active.job.journalGeneration != intent.journalGeneration
        ) throw corrupt("archived cut changed")
        val parent = predecessor(folder, active)
        val marker = encodeState(Properties().apply {
            setProperty("version", "6")
            setProperty("cutVersion", "3")
            setProperty("phase", "ACTIVATION_STAGING")
            setProperty("intentNonce", UUID.randomUUID().toString())
            setProperty("backup", id)
            setProperty("archivedGeneration", checkNotNull(intent.journalGeneration))
        })
        ensureJournalDirectory()
        writeStateBytes(stateFile, tmpStateFile, marker.bytes)
        try {
            if (parent != null) {
                val saved = readState(File(folder, progressFile.name)) ?: throw corrupt("missing archived predecessor")
                if (saved.generation != parent.job.journalGeneration) throw corrupt("archived predecessor changed")
                writeStateBytes(progressFile, tmpProgressFile, saved.payload)
            }
            return publishActiveIntent(intent, parent?.job?.journalGeneration)
        } catch (failure: Exception) {
            // If active publication might have succeeded (e.g. a directory
            // sync failed), leave it intact. Only an unchanged staging marker
            // is safe to abandon synchronously.
            runCatching {
                if (isExactStateBytes(marker.bytes)) clear()
            }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
    }

    private fun isExactStateBytes(expected: ByteArray): Boolean {
        val path = stateFile.toPath()
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || stateFile.length() != expected.size.toLong()) return false
        return Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { input ->
            val bytes = ByteArray(expected.size)
            java.io.DataInputStream(input).readFully(bytes)
            input.read() < 0 && bytes.contentEquals(expected)
        }
    }

    fun markFinalCleanup(expectedGeneration: String): PendingLowSpaceJob {
        val record = committedRecord() ?: throw corrupt("missing final committed state")
        if (record.job.journalGeneration != expectedGeneration || record.job.remainingEntries != 0 ||
            record.split != null || record.classic != null || !record.job.deleteEmptyZip || record.newSize !in 1L..1024L
        ) throw corrupt("invalid final cleanup state")
        if (!record.cleanupAuthorized) {
            val state = readState(stateFile) ?: throw corrupt("final committed state disappeared")
            if (state.generation != expectedGeneration) throw corrupt("final state changed")
            val props = committedProperties(state).apply { setProperty("cleanupAuthorized", "true") }
            publishState(props)
        }
        return checkNotNull(committedRecord()).job
    }

    fun finishCommittedJob(expectedGeneration: String) {
        val record = committedRecord() ?: throw corrupt("missing committed state")
        if (record.job.journalGeneration != expectedGeneration) throw corrupt("committed state changed")
        clear()
    }

    private fun readPrefix(props: Properties, key: String, kind: LowSpaceFormatKind): ByteArray {
        val value = props.getProperty(key)
        if (value == null && kind != LowSpaceFormatKind.SEVEN_Z) return byteArrayOf()
        val size = value?.length ?: throw corrupt("missing prefix field")
        val permitted = when (kind) {
            LowSpaceFormatKind.TAR_ZST -> size in 12..2 * MoltZstdProjection.MAX_HEADER && size % 2 == 0
            LowSpaceFormatKind.SEVEN_Z -> size == LowSpaceSevenZ.PREFIX_SIZE * 2
            LowSpaceFormatKind.RAR -> size in 32..(LowSpaceRar5.MAX_QO_PREFIX * 2) && size % 2 == 0
            LowSpaceFormatKind.TAR -> size in 1024..(LowSpaceTarFormat.MAX_LABEL_PREFIX.toInt() * 2) && size % 1024 == 0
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
        val partialPresence = File(dir, MoltPartialJournal.PRESENCE)
        val tmpPartialPresence = File(dir, "${MoltPartialJournal.PRESENCE}.tmp")
        val candidates = listOf(
            stateFile to MAX_STATE_BYTES.toLong(),
            patchFile to MAX_PATCH_BYTES.toLong(),
            oldPatchFile to MAX_PATCH_BYTES.toLong(),
            progressFile to MAX_STATE_BYTES.toLong(),
            tmpStateFile to MAX_STATE_BYTES.toLong(),
            tmpProgressFile to MAX_STATE_BYTES.toLong(),
            partialPresence to MAX_STATE_BYTES.toLong(),
            tmpPartialPresence to MAX_STATE_BYTES.toLong()
        )
        val present = candidates.filter { (file, _) -> !Files.notExists(file.toPath(), LinkOption.NOFOLLOW_LINKS) }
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
                if (file != tmpStateFile && file != tmpProgressFile) {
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
        val temps = listOf(tmpStateFile, tmpProgressFile, File(dir, "${patchFile.name}.tmp"),
            File(dir, "${oldPatchFile.name}.tmp"), File(dir, "${MoltPartialJournal.PRESENCE}.tmp"))
        var changed = false
        for (temp in temps) {
            if (Files.isRegularFile(temp.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                changed = Files.deleteIfExists(temp.toPath()) || changed
            }
        }
        if (changed) fsyncDir(dir)
    }

    /** Only after the authoritative state is durable/absent and no active
     * cut depends on these names. Never delete a recovery backup directory. */
    private fun deleteAuxiliaryFiles() {
        for (file in listOf(patchFile, oldPatchFile, progressFile, tmpStateFile, tmpProgressFile,
            File(dir, "${patchFile.name}.tmp"), File(dir, "${oldPatchFile.name}.tmp"),
            File(dir, MoltPartialJournal.PRESENCE), File(dir, "${MoltPartialJournal.PRESENCE}.tmp"))) {
            Files.deleteIfExists(file.toPath())
        }
        fsyncDir(dir)
    }

    /** All pending evidence is being explicitly abandoned after backup or
     * successful final completion. Remove the predecessor first so there
     * cannot be a stale resumable predecessor after deleting authority. */
    fun clear() {
        if (!Files.isDirectory(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            if (hasPending()) throw corrupt("unreadable journal directory")
            return
        }
        Files.deleteIfExists(progressFile.toPath())
        fsyncDir(dir)
        Files.deleteIfExists(stateFile.toPath())
        fsyncDir(dir)
        Files.deleteIfExists(File(dir, MoltPartialJournal.PRESENCE).toPath())
        fsyncDir(dir)
        deleteAuxiliaryFiles()
    }

    companion object {
        // Two 512 KiB physical ZIP windows expand to ~1.34 MiB in Base64.
        // The logical before/after windows stay in separate checksummed files.
        private const val MAX_STATE_BYTES = 4 * 1024 * 1024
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
         * sizes and SHA-256 values. Reserve the rest for the physical volume proofs.
         * Call at format planning time for an atomic group, before creating outputs.
         */
        fun requireAtomicOutputBudget(paths: Sequence<String>) {
            val budget = AtomicOutputBudget()
            paths.forEach(budget::add)
        }

        /** Reject before staging. Paths can expand to six bytes per UTF-16 code
         * unit in Properties.store. Allow for the two Base64 windows, per-volume
         * identifiers, lengths, digests and keys, plus the job and generation.
         * The independent output budget also bounds the retained proof map.
         */
        fun requireClassicBudget(parts: List<File>, identity: String, destination: File, trailer: Int) {
            val windows = 8L * ((trailer + 2) / 3) + 4
            val paths = parts.sumOf { 6L * it.path.length + 384L }
            val job = 64L * 1024 + 6L * (parts.last().path.length + destination.absolutePath.length + identity.length)
            if (windows + paths + job + ATOMIC_OUTPUT_BUDGET > MAX_STATE_BYTES) {
                throw LowSpaceException(LowSpaceFailure.RATIO_LIMIT_EXCEEDED, "Classic ZIP exceeds journal metadata budget")
            }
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

internal fun fsyncDir(dir: File) =
    fsyncDir(dir, Build.VERSION.SDK_INT > 0, ::syncAndroidDirectory)

internal fun fsyncDir(dir: File, onAndroid: Boolean, androidSync: (File) -> Unit) {
    // Decide the platform before issuing I/O. A failed writeback must not be
    // retried on a newly opened descriptor: it may no longer report the error.
    try {
        if (onAndroid) androidSync(dir) else {
            val path = dir.toPath()
            if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) throw IOException("Not a directory")
            FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { it.force(true) }
        }
    } catch (e: Exception) {
        throw LowSpaceException(LowSpaceFailure.IO_ERROR, "Cannot sync directory: ${dir.name}", e)
    }
}

private fun syncAndroidDirectory(dir: File) {
    val fd = Os.open(dir.absolutePath, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK, 0)
    try {
        val opened = Os.fstat(fd)
        if (!OsConstants.S_ISDIR(opened.st_mode)) throw IOException("Not a directory")
        Os.fsync(fd)
        val named = Os.lstat(dir.absolutePath)
        if (opened.st_dev != named.st_dev || opened.st_ino != named.st_ino ||
            !OsConstants.S_ISDIR(named.st_mode)
        ) throw IOException("Directory changed during sync")
    } finally {
        Os.close(fd)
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
