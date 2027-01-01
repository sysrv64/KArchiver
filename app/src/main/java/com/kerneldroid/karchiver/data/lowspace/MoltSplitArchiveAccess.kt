package com.kerneldroid.karchiver.data.lowspace

import com.kerneldroid.karchiver.data.bestEffort
import android.os.Build
import android.system.Os
import android.system.OsConstants
import java.io.EOFException
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.Base64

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
            !identity.validFor(selected) ||
            !MoltSplitArchiveAccess.isFirst(selected.name) || capacity <= 0L ||
            parts.size !in 2..MoltSplitArchiveAccess.MAX_PARTS || identity.inodes.size != parts.size ||
            capacity > Long.MAX_VALUE / parts.size || oldSize <= newSize || newSize <= 0L ||
            oldSize > capacity * parts.size
        ) invalidSplit("Invalid split cut geometry")
        val expectedPaths = identity.files(selected)
        for ((i, proof) in parts.withIndex()) {
            val expectedPath = expectedPaths[i]
            val start = i * capacity
            val expectedOld = partLength(oldSize, start, capacity)
            val expectedNew = partLength(newSize, start, capacity)
            if (proof.path != expectedPath.path ||
                proof.identity != identity.partIdentity(i) ||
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
    val spansDevices: Boolean get() = identityVector.devices.size > 1

    fun destinationReclaimForecast(destinationDevice: Long, checkCancelled: () -> Unit): MoltAnchorReclaimForecast? {
        if (!spansDevices) return null
        assertBindings()
        val forecast = MoltAnchorReclaimForecast.capture(parts, destinationDevice, capacity, checkCancelled)
        assertBindings()
        return forecast
    }

    internal data class SplitIdentity(
        val device: Long,
        val inodes: List<Long>,
        val explicit: List<VolumeBinding>? = null
    ) {
        val devices: Set<Long> get() = explicit?.mapTo(linkedSetOf()) { it.fileId.device } ?: setOf(device)

        fun files(first: File): List<File> =
            explicit?.map { it.path } ?: inodes.indices.map { partName(first, it + 1) }

        fun partIdentity(index: Int): String =
            explicit?.get(index)?.fileId?.toString() ?: "$device:${inodes[index]}"

        fun validFor(first: File): Boolean = explicit == null || validateExplicitPaths(first, explicit.map { it.path })

        fun matchesNames(first: File): Boolean = explicit?.let { bindings ->
            validFor(first) && bindings.all { it.verify() }
        } ?: (discover(first) == files(first))

        fun reserves(first: File, output: File): Boolean =
            explicit?.map { it.path.parentFile }?.distinct()?.any { parent ->
                reservesNumberedPath(File(parent, first.name), output)
            } ?: reservesNumberedPath(first, output)

        override fun toString(): String = explicit?.joinToString(";", prefix = "split-v2:") { it.encode() }
            ?: "split-v1:$device:${inodes.joinToString(",")}"
    }

    /** The WAL authenticates exact paths and both file and immediate directory identities.
     * Parse never consults the filesystem; every open/physical mutation separately verifies
     * the name under its original directory and the pinned file descriptor. */
    internal data class VolumeBinding(
        val path: File, val fileId: DirectSourceIdentity, val parentId: DirectSourceIdentity
    ) {
        fun verify(): Boolean = runCatching {
            path.canonicalFile == path && directNamedIdentity(path) == fileId &&
                directoryIdentity(checkNotNull(path.parentFile)) == parentId
        }.getOrDefault(false)

        fun encode(): String {
            val name = Base64.getUrlEncoder().withoutPadding().encodeToString(path.path.toByteArray(Charsets.UTF_8))
            return "${fileId.device},${fileId.inode},${parentId.device},${parentId.inode},$name"
        }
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
        identityVector.files(archive) == parts.map { it.archive } &&
            identityVector.matchesNames(archive) && parts.all { it.verifyNamedSource() } && lengths().isNotEmpty()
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
    fun truncateVerified(cut: MoltSplitCut, oldSize: Long, newSize: Long, beforePart: () -> Unit) =
        truncateVerified(cut, oldSize, newSize, afterPart = {}, beforePart = beforePart)

    fun truncateVerified(
        cut: MoltSplitCut,
        oldSize: Long,
        newSize: Long,
        afterPart: () -> Unit,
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
            afterPart()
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
        const val MAX_PARTS = 192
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
        fun isSplitIdentity(identity: String): Boolean = identity.startsWith("split-v1:") || identity.startsWith("split-v2:")

        // The full vector is also present in each bounded staging ticket. Keep
        // ample headroom under its 64 KiB limit for paths and other metadata.
        private const val MAX_EXPLICIT_IDENTITY = 24 * 1024
        private const val MAX_PATH_CHARS = 4095

        private fun validateExplicitPaths(first: File, files: List<File>): Boolean {
            if (files.size !in 2..MAX_PARTS || files.first() != first || !isFirst(first.name) ||
                files.toSet().size != files.size) return false
            return files.withIndex().all { (index, file) ->
                file.isAbsolute && file.path.length in 1..MAX_PATH_CHARS &&
                    file.toPath().normalize().toFile() == file && file.parentFile != null &&
                    file.name == partName(first, index + 1).name
            }
        }

        internal fun directoryIdentity(parent: File): DirectSourceIdentity {
            if (!parent.isAbsolute || parent.canonicalFile != parent ||
                !Files.isDirectory(parent.toPath(), LinkOption.NOFOLLOW_LINKS)) refuseSource()
            return if (Build.VERSION.SDK_INT > 0) {
                val stat = Os.lstat(parent.path)
                if (!OsConstants.S_ISDIR(stat.st_mode)) refuseSource()
                DirectSourceIdentity(stat.st_dev, stat.st_ino)
            } else {
                val stat = Files.readAttributes(parent.toPath(), "unix:dev,ino,isDirectory", LinkOption.NOFOLLOW_LINKS)
                if (stat["isDirectory"] != true) refuseSource()
                DirectSourceIdentity((stat["dev"] as Number).toLong(), (stat["ino"] as Number).toLong())
            }
        }

        fun parseBindings(sourceId: String, prefix: String): List<VolumeBinding>? = runCatching {
            if (!sourceId.startsWith(prefix) || sourceId.length > MAX_EXPLICIT_IDENTITY) return null
            val encodedParts = sourceId.removePrefix(prefix).split(';')
            if (encodedParts.size !in 2..MAX_PARTS) return null
            val bindings = encodedParts.map { encoded ->
                val values = encoded.split(',')
                if (values.size != 5) return null
                val ids = values.take(4).map { it.toLongOrNull() ?: return null }
                if (ids[0] != ids[2]) return null
                val bytes = Base64.getUrlDecoder().decode(values[4])
                val name = bytes.toString(Charsets.UTF_8)
                if (!name.toByteArray(Charsets.UTF_8).contentEquals(bytes) || '\u0000' in name) return null
                VolumeBinding(File(name), DirectSourceIdentity(ids[0], ids[1]), DirectSourceIdentity(ids[2], ids[3]))
            }
            if (bindings.map { it.fileId }.toSet().size != bindings.size) return null
            bindings.takeIf { it.joinToString(";", prefix = prefix) { binding -> binding.encode() } == sourceId }
        }.getOrNull()

        private fun parseExplicit(sourceId: String): SplitIdentity? {
            val bindings = parseBindings(sourceId, "split-v2:") ?: return null
            val files = bindings.map { it.path }
            if (!validateExplicitPaths(files.first(), files)) return null
            return SplitIdentity(bindings.first().fileId.device, bindings.map { it.fileId.inode }, bindings)
        }

        fun bindFiles(files: List<File>): List<VolumeBinding> = files.map { file ->
            if (file.canonicalFile != file) refuseSource()
            val fileId = directNamedIdentity(file)
            val parentId = directoryIdentity(checkNotNull(file.parentFile))
            if (fileId.device != parentId.device) refuseSource()
            VolumeBinding(file, fileId, parentId)
        }

        fun explicitIdentity(first: File, files: List<File>): SplitIdentity {
            if (!validateExplicitPaths(first, files)) throw LowSpaceException(
                LowSpaceFailure.MULTI_VOLUME, "Select exact contiguous volume names in logical order")
            val bindings = bindFiles(files)
            val vector = SplitIdentity(bindings.first().fileId.device, bindings.map { it.fileId.inode }, bindings)
            if (parseExplicit(vector.toString()) != vector || !vector.matchesNames(first)) refuseSource()
            return vector
        }

        fun boundIdentity(first: File, expectedIdentity: String?, explicitFiles: List<File>? = null): SplitIdentity {
            val expected = expectedIdentity?.let { parseIdentity(it) ?: refuseSource() }
            val vector = when {
                explicitFiles != null -> explicitIdentity(first, explicitFiles)
                expected?.explicit != null -> expected.also { if (!it.matchesNames(first)) refuseSource() }
                else -> namedIdentity(first)
            }
            if (expected != null && vector != expected) refuseSource()
            return vector
        }

        fun parseIdentity(sourceId: String): SplitIdentity? {
            if (sourceId.startsWith("split-v2:")) return parseExplicit(sourceId)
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

        fun namedSize(first: File): Long = namedSize(first, null, null)

        fun namedSize(first: File, expectedIdentity: String?, explicitFiles: List<File>? = null): Long {
            val vector = boundIdentity(first, expectedIdentity, explicitFiles)
            return vector.files(first).fold(0L) { total, file ->
                val attributes = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                if (!attributes.isRegularFile) refuseSource()
                Math.addExact(total, attributes.size())
            }
        }

        fun open(
            first: File, writable: Boolean, expectedIdentity: String? = null,
            capacityOverride: Long? = null, checkPath: (File) -> Unit = {}
        ): MoltSplitArchiveAccess = openMapped(first, writable, expectedIdentity, capacityOverride, null, null, checkPath)

        fun openMapped(
            first: File, writable: Boolean, expectedIdentity: String?,
            capacityOverride: Long?, explicitFiles: List<File>?, expectedLengths: List<Long>?,
            checkPath: (File) -> Unit
        ): MoltSplitArchiveAccess {
            val vector = boundIdentity(first, expectedIdentity, explicitFiles)
            val files = vector.files(first)
            val opened = ArrayList<LowSpaceArchiveAccess>(files.size)
            try {
                for ((i, file) in files.withIndex()) {
                    checkPath(file)
                    opened.add(openDirectLowSpaceArchive(file, writable, vector.partIdentity(i)))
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
                    val live = it.lengths() // verify contiguous physical geometry
                    if (expectedLengths != null && live != expectedLengths) refuseSource()
                }
            } catch (e: Throwable) {
                for (part in opened.asReversed()) bestEffort { part.close() }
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
