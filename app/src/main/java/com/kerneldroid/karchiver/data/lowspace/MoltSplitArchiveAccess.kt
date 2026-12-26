package com.kerneldroid.karchiver.data.lowspace

import java.io.EOFException
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest

/** Authenticated by the existing private WAL. Paths are an ordered, exact
 * dotted-volume set, not arbitrary inputs to a filesystem mutation. */
internal data class MoltSplitPartProof(
    val path: String,
    val identity: String,
    val oldLength: Long,
    val newLength: Long,
    val discardSha: String
)

internal data class MoltSplitCut(val capacity: Long, val parts: List<MoltSplitPartProof>) {
    fun validate(archivePath: String, sourceId: String, oldSize: Long, newSize: Long) {
        val selected = File(archivePath)
        val identity = MoltSplitArchiveAccess.parseIdentity(sourceId) ?: invalidSplit("Invalid split identity")
        if (!selected.isAbsolute || selected.toPath().normalize().toFile() != selected ||
            !MoltSplitArchiveAccess.isFirst(selected.name) || capacity <= 0L ||
            parts.size !in 2..MoltSplitArchiveAccess.MAX_PARTS || identity.inodes.size != parts.size ||
            capacity > Long.MAX_VALUE / parts.size || oldSize <= newSize || newSize <= 0L ||
            oldSize > capacity * parts.size
        ) invalidSplit("Invalid split cut geometry")
        for ((i, proof) in parts.withIndex()) {
            val expectedPath = MoltSplitArchiveAccess.partName(selected, i + 1)
            val start = i * capacity
            val expectedOld = partLength(oldSize, start, capacity)
            val expectedNew = partLength(newSize, start, capacity)
            if (proof.path != expectedPath.path ||
                proof.identity != "${identity.device}:${identity.inodes[i]}" ||
                proof.oldLength != expectedOld || proof.newLength != expectedNew ||
                proof.discardSha.length != 64 || proof.discardSha.any { it !in '0'..'9' && it !in 'a'..'f' } ||
                (expectedOld == expectedNew && proof.discardSha != EMPTY_SHA)
            ) invalidSplit("Invalid split cut part ${i + 1}")
        }
    }

    companion object {
        private val EMPTY_SHA = sha256Digest().digest().toHex()
        fun partLength(total: Long, start: Long, capacity: Long): Long =
            (total - start).coerceIn(0L, capacity)
    }
}

private fun invalidSplit(detail: String): Nothing =
    throw LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT, detail)

/**
 * Raw dotted volumes used by 7-Zip's -v option: one ZIP or 7z byte stream,
 * not PKZIP disk-relative .z01 files. All non-final live segments have the same
 * capacity. Safe cuts retain zero-length tail files and their identities.
 * No path deletion, creation, renaming, or concatenation to a scratch file.
 */
internal class MoltSplitArchiveAccess private constructor(
    override val archive: File,
    private val identityVector: SplitIdentity,
    private val parts: List<LowSpaceArchiveAccess>,
    private val capacity: Long,
    override val writable: Boolean
) : LowSpaceArchiveAccess {
    override val identity: String = identityVector.toString()
    override val device: Long = identityVector.device
    override val inode: Long get() = identityVector.inodes.first()
    val segmentCapacity: Long get() = capacity

    internal data class SplitIdentity(val device: Long, val inodes: List<Long>) {
        override fun toString(): String = "split-v1:$device:${inodes.joinToString(",")}"
    }

    /** A cut is either still pristine-sized, fully shortened, or consists
     * of exact new-size suffix parts and exact old-size earlier parts.
     * No arbitrary intermediate sizes authorize destructive recovery. */
    internal enum class State { BEFORE, BETWEEN, AFTER }

    override val length: Long
        get() = lengths().sum()

    // Positioned decoder reads use the original admitted logical length.
    // Do not fstat every volume for every compressed chunk. Exact live sizes
    // are rechecked at planning/transaction boundaries and each physical cut.
    @Volatile private var readableSize = length

    private fun lengths(): List<Long> {
        val sizes = parts.map { it.length }
        var endSeen = false
        for (size in sizes) {
            if (size !in 0L..capacity || (endSeen && size != 0L)) throw LowSpaceException(
                LowSpaceFailure.SOURCE_CHANGED, "Split volume lengths are no longer a contiguous prefix"
            )
            if (size != capacity) endSeen = true
        }
        if (sizes.first() == 0L) throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "First split volume is empty")
        return sizes
    }

    override fun verifyNamedSource(): Boolean = runCatching {
        discover(archive) == parts.map { it.archive } &&
            parts.all { it.verifyNamedSource() } && lengths().isNotEmpty()
    }.getOrDefault(false)

    private fun assertBindings() {
        if (!verifyNamedSource()) throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Split volume names or identities changed")
    }

    override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
        if (offset < 0L || count < 0 || dstOffset < 0 || dstOffset > buffer.size - count) {
            throw EOFException("Invalid split archive read")
        }
        if (offset > readableSize - count) throw EOFException("Read outside split archive")
        var position = offset
        var dest = dstOffset
        var remaining = count
        while (remaining > 0) {
            val index = (position / capacity).toInt()
            val within = position % capacity
            val take = minOf(remaining.toLong(), capacity - within).toInt()
            parts[index].readFully(within, buffer, dest, take)
            position += take
            dest += take
            remaining -= take
        }
    }

    override fun writeFully(offset: Long, buffer: ByteArray, srcOffset: Int, count: Int) {
        check(writable)
        if (offset < 0L || count < 0 || srcOffset < 0 || srcOffset > buffer.size - count) {
            throw EOFException("Invalid split archive write")
        }
        if (offset > readableSize - count) throw EOFException("Write would extend split archive")
        var position = offset
        var input = srcOffset
        var remaining = count
        while (remaining > 0) {
            val index = (position / capacity).toInt()
            val within = position % capacity
            val take = minOf(remaining.toLong(), capacity - within).toInt()
            val part = parts[index]
            if (!part.verifyNamedSource() || within > part.length - take) {
                throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Split write path or size changed")
            }
            part.writeFully(within, buffer, input, take)
            position += take
            input += take
            remaining -= take
        }
    }

    /** Logical truncate cannot be atomic across multiple descriptors.
     * Only the verified, journal-bound tail-to-head operation is permitted. */
    override fun truncate(newLength: Long): Nothing =
        throw LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT, "Split truncate requires a durable vector proof")

    override fun sync() {
        check(writable)
        assertBindings()
        for (part in parts) part.sync()
    }

    data class Evidence(val cut: MoltSplitCut, val suffixSha: String)

    fun captureCut(oldSize: Long, newSize: Long, checkCancelled: () -> Unit): MoltSplitCut =
        captureEvidence(oldSize, newSize, checkCancelled).cut

    /** Hash the logical discarded suffix exactly once, updating both the
     * original aggregate SHA-256 and each physical part's independent SHA.
     * Parts are visited in ascending logical order; empty intervals add
     * no bytes to the aggregate. This retains both prior proof domains. */
    fun captureEvidence(oldSize: Long, newSize: Long, checkCancelled: () -> Unit): Evidence =
        captureEvidence(oldSize, newSize, null, checkCancelled)

    /** Optional running whole-source commitment, continued by these exact
     * logical suffix bytes in ascending order without a second suffix read. */
    fun captureEvidence(oldSize: Long, newSize: Long, whole: MessageDigest?, checkCancelled: () -> Unit): Evidence {
        assertBindings()
        if (length != oldSize || newSize !in 1L until oldSize) refuseSource()
        val aggregate = sha256Digest()
        val buffer = ByteArray(IO_CHUNK)
        val proof = MoltSplitCut(capacity, parts.mapIndexed { i, part ->
            val start = capacity * i
            val old = MoltSplitCut.partLength(oldSize, start, capacity)
            val new = MoltSplitCut.partLength(newSize, start, capacity)
            if (part.length != old) refuseSource()
            MoltSplitPartProof(part.archive.path, part.identity, old, new,
                digestPart(part, new, old, checkCancelled, buffer, aggregate, whole))
        })
        proof.validate(archive.path, identity, oldSize, newSize)
        if (state(proof, oldSize, newSize) != State.BEFORE) refuseSource()
        return Evidence(proof, aggregate.digest().toHex())
    }

    fun state(cut: MoltSplitCut, oldSize: Long, newSize: Long): State {
        cut.validate(archive.path, identity, oldSize, newSize)
        // Reopened final-volume-only remainders use the original capacity
        // when evaluating the recorded transaction, not their shortened size.
        if (capacity != cut.capacity || cut.parts.size != parts.size) refuseSource()
        assertBindings()
        var sawOld = false
        var sawNew = false
        for ((i, proof) in cut.parts.withIndex()) {
            val part = parts[i]
            if (part.archive.path != proof.path || part.identity != proof.identity) refuseSource()
            val live = part.length
            if (proof.oldLength == proof.newLength) {
                if (live != proof.oldLength) refuseSource()
            } else if (live == proof.oldLength) {
                if (sawNew) refuseSource() // no removed earlier part followed by an old later part
                sawOld = true
            } else if (live == proof.newLength) {
                sawNew = true
            } else refuseSource()
        }
        return when {
            !sawNew -> State.BEFORE
            !sawOld -> State.AFTER
            else -> State.BETWEEN
        }
    }

    /** Check all surviving discarded ranges against their original digest.
     * Already-shortened parts cannot be reconstructed or rolled back. */
    fun verifySurvivingSuffix(
        cut: MoltSplitCut, oldSize: Long, newSize: Long, checkCancelled: () -> Unit = {}
    ): String? {
        val initial = state(cut, oldSize, newSize)
        // A complete original suffix remains only in BEFORE. Do not return
        // a digest of a partial suffix as if it were the complete one.
        val aggregate = if (initial == State.BEFORE) sha256Digest() else null
        val buffer = ByteArray(IO_CHUNK)
        for ((i, proof) in cut.parts.withIndex()) {
            val part = parts[i]
            if (proof.oldLength > proof.newLength && part.length == proof.oldLength &&
                digestPart(part, proof.newLength, proof.oldLength, checkCancelled, buffer, aggregate) != proof.discardSha
            ) throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Split discarded bytes changed in volume ${i + 1}")
        }
        if (state(cut, oldSize, newSize) != initial) refuseSource()
        return aggregate?.digest()?.toHex()
    }

    /**
     * Call only after the replacement trailer, prefix, published outputs
     * and the exact cut vector have been verified in the durable WAL.
     * A crash after a single part is shortened is recoverable by checking
     * the surviving ranges and continuing the same ordered transition.
     */
    fun truncateVerified(
        cut: MoltSplitCut,
        oldSize: Long,
        newSize: Long,
        beforePart: () -> Unit
    ) {
        check(writable)
        verifySurvivingSuffix(cut, oldSize, newSize)
        val buffer = ByteArray(IO_CHUNK)
        for (i in parts.indices.reversed()) {
            val proof = cut.parts[i]
            val part = parts[i]
            if (proof.oldLength == proof.newLength || part.length == proof.newLength) continue
            state(cut, oldSize, newSize)
            val sourceStamp = MoltPublishedOutput.read(part.archive, false)
            if (part.length != proof.oldLength ||
                digestPart(part, proof.newLength, proof.oldLength, buffer = buffer) != proof.discardSha ||
                MoltPublishedOutput.read(part.archive, false) != sourceStamp
            ) refuseSource()
            beforePart()
            assertBindings()
            if (part.length != proof.oldLength || !part.verifyNamedSource() ||
                MoltPublishedOutput.read(part.archive, false) != sourceStamp
            ) refuseSource()
            part.truncate(proof.newLength)
            part.sync()
            if (part.length != proof.newLength || !part.verifyNamedSource()) refuseSource()
            readableSize = length
        }
        if (state(cut, oldSize, newSize) != State.AFTER || length != newSize) refuseSource()
    }

    override fun close() {
        var failure: Throwable? = null
        for (part in parts.asReversed()) {
            try { part.close() } catch (e: Throwable) {
                if (failure == null) failure = e else failure.addSuppressed(e)
            }
        }
        failure?.let { throw it }
    }

    companion object {
        const val MAX_PARTS = 128
        private const val MAX_DIRECTORY_ENTRIES = 250_000
        private val rawPattern = Regex("(?i)^(.+\\.(zip|7z)\\.)([0-9]+)$")
        private val rarPattern = Regex("(?i)^(.+\\.part)([0-9]+)(\\.rar)$")
        private const val IO_CHUNK = 256 * 1024

        private data class NameSpec(val prefix: String, val suffix: String, val width: Int, val kind: LowSpaceFormatKind) {
            fun part(number: Int) = prefix + number.toString().padStart(width, '0') + suffix
            fun digits(name: String): String? {
                if (!name.startsWith(prefix, ignoreCase = true) || !name.endsWith(suffix, ignoreCase = true) ||
                    name.length < prefix.length + suffix.length
                ) return null
                return name.substring(prefix.length, name.length - suffix.length)
                    .takeIf { it.isNotEmpty() && it.all { ch -> ch in '0'..'9' } }
            }
        }

        private fun firstSpec(name: String): NameSpec? {
            rawPattern.matchEntire(name)?.let { match ->
                if (match.groupValues[3] != "001") return null
                return NameSpec(match.groupValues[1], "", 3, if (match.groupValues[2].equals("zip", true))
                    LowSpaceFormatKind.ZIP else LowSpaceFormatKind.SEVEN_Z)
            }
            rarPattern.matchEntire(name)?.let { match ->
                val digits = match.groupValues[2]
                if (digits.length !in 1..3 || digits.toIntOrNull() != 1) return null
                return NameSpec(match.groupValues[1], match.groupValues[3], digits.length, LowSpaceFormatKind.RAR)
            }
            return null
        }

        fun profile(name: String): LowSpaceFormatKind? = firstSpec(name)?.kind
        fun isFirst(name: String): Boolean = profile(name) != null
        fun isDottedPart(name: String): Boolean = rawPattern.matches(name) || rarPattern.matches(name)
        fun isSplitIdentity(identity: String): Boolean = identity.startsWith("split-v1:")

        fun parseIdentity(sourceId: String): SplitIdentity? {
            if (sourceId.length > 40 + MAX_PARTS * 22) return null
            val fields = sourceId.split(':')
            if (fields.size != 3 || fields[0] != "split-v1") return null
            val device = fields[1].toLongOrNull() ?: return null
            val values = fields[2].split(',')
            if (values.size !in 2..MAX_PARTS) return null
            val inodes = values.map { it.toLongOrNull() ?: return null }
            if (inodes.toSet().size != inodes.size) return null
            val parsed = SplitIdentity(device, inodes)
            return parsed.takeIf { it.toString() == sourceId }
        }

        fun partName(first: File, number: Int): File = File(
            checkNotNull(first.parentFile), checkNotNull(firstSpec(first.name)).part(number)
        )

        /** Scan only matching numeric siblings, with a strict contiguous set.
         * Do not follow case variants, symlink aliases, arbitrary suffixes,
         * or a gap that a reader might silently interpret as end of archive. */
        fun discover(first: File, maxDirectoryEntries: Int = MAX_DIRECTORY_ENTRIES): List<File> {
            require(maxDirectoryEntries in 1..MAX_DIRECTORY_ENTRIES)
            if (!isFirst(first.name) || first.canonicalFile != first) refuseSource()
            val parent = checkNotNull(first.parentFile)
            val spec = checkNotNull(firstSpec(first.name))
            val numbered = sortedMapOf<Int, File>()
            var scanned = 0
            Files.newDirectoryStream(parent.toPath()).use { children ->
                for (child in children) {
                    if (++scanned > maxDirectoryEntries) throw LowSpaceException(
                        LowSpaceFailure.RATIO_LIMIT_EXCEEDED,
                        "Too many directory entries to verify split volumes; move the set to its own folder"
                    )
                    val name = child.fileName.toString()
                    val digits = spec.digits(name) ?: continue
                    val number = digits.toIntOrNull()
                    if (number == null || number !in 1..MAX_PARTS ||
                        name != partName(first, number).name ||
                        numbered.put(number, child.toFile()) != null
                    ) throw LowSpaceException(LowSpaceFailure.MULTI_VOLUME, "Ambiguous or excessive split archive volume set")
                }
            }
            if (numbered.size !in 2..MAX_PARTS || numbered.keys.toList() != (1..numbered.size).toList()) {
                throw LowSpaceException(LowSpaceFailure.MULTI_VOLUME, "Missing or noncontiguous split archive volumes")
            }
            return numbered.values.toList()
        }

        fun containsRecordedName(first: File, output: File, count: Int): Boolean {
            val canonical = output.canonicalFile
            if (canonical.parentFile != first.parentFile) return false
            val spec = firstSpec(first.name) ?: return false
            val number = spec.digits(canonical.name)?.toIntOrNull() ?: return false
            return number in 1..count && spec.part(number).equals(canonical.name, ignoreCase = true)
        }

        /** An output or newly created ancestor must not introduce a numeric
         * sibling that changes the source volume census. This includes names
         * outside the recorded count or with noncanonical numeric widths. */
        fun reservesNumberedPath(first: File, output: File): Boolean {
            val spec = firstSpec(first.name) ?: return false
            val parent = first.parentFile?.toPath() ?: return false
            val path = output.canonicalFile.toPath()
            if (!path.startsWith(parent) || path == parent) return false
            val child = parent.relativize(path).getName(0).toString()
            return spec.digits(child) != null
        }

        fun namedIdentity(first: File): SplitIdentity {
            val files = discover(first)
            val identities = files.map(::directNamedIdentity)
            val device = identities.first().device
            if (identities.any { it.device != device } || identities.toSet().size != identities.size) refuseSource()
            return SplitIdentity(device, identities.map { it.inode })
        }

        fun namedSize(first: File): Long = discover(first).fold(0L) { total, file ->
            val attributes = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            if (!attributes.isRegularFile) refuseSource()
            Math.addExact(total, attributes.size())
        }

        fun open(
            first: File, writable: Boolean, expectedIdentity: String? = null,
            capacityOverride: Long? = null, checkPath: (File) -> Unit = {}
        ): MoltSplitArchiveAccess {
            val files = discover(first)
            val vector = namedIdentity(first)
            if (expectedIdentity != null && expectedIdentity != vector.toString()) refuseSource()
            val opened = ArrayList<LowSpaceArchiveAccess>(files.size)
            try {
                for ((i, file) in files.withIndex()) {
                    checkPath(file)
                    opened.add(openDirectLowSpaceArchive(file, writable, "${vector.device}:${vector.inodes[i]}"))
                }
                // Deterministic lock order, no blocking. Any refusal releases
                // the entire owned descriptor set in the failure path below.
                if (writable) for (part in opened) {
                    when (part.tryExclusiveLock()) {
                        LowSpaceAdvisoryLock.ACQUIRED -> Unit
                        LowSpaceAdvisoryLock.BUSY -> throw LowSpaceException(
                            LowSpaceFailure.JOB_PENDING, "Split volume is locked: ${part.archive.name}"
                        )
                        LowSpaceAdvisoryLock.UNAVAILABLE -> throw LowSpaceException(
                            LowSpaceFailure.UNSUPPORTED_METHOD, "Cannot lock split volume: ${part.archive.name}"
                        )
                    }
                }
                val capacity = capacityOverride ?: opened.first().length
                if (capacity <= 0L || capacity > Long.MAX_VALUE / opened.size) refuseSource()
                return MoltSplitArchiveAccess(first, vector, opened, capacity, writable).also {
                    it.assertBindings()
                    it.length // verify contiguous physical geometry
                }
            } catch (e: Throwable) {
                for (part in opened.asReversed()) runCatching { part.close() }
                throw e
            }
        }

        private fun digestPart(
            part: LowSpaceArchiveAccess, start: Long, end: Long, checkCancelled: () -> Unit = {},
            buffer: ByteArray = ByteArray(IO_CHUNK), aggregate: MessageDigest? = null,
            whole: MessageDigest? = null
        ): String {
            val digest = sha256Digest()
            var offset = start
            while (offset < end) {
                checkCancelled()
                val count = minOf(buffer.size.toLong(), end - offset).toInt()
                part.readFully(offset, buffer, 0, count)
                digest.update(buffer, 0, count)
                aggregate?.update(buffer, 0, count)
                whole?.update(buffer, 0, count)
                offset += count
            }
            return digest.digest().toHex()
        }
    }
}
