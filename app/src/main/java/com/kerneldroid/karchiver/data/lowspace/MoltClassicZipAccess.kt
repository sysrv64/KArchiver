package com.kerneldroid.karchiver.data.lowspace

import com.kerneldroid.karchiver.data.bestEffort
import java.io.EOFException
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.Locale

/**
 * Conventional PKZIP/Info-ZIP .z01 .. .zip profile. Unlike raw dotted streams,
 * the final physical .zip retains the central directory and EOCD, and central
 * local-header offsets remain disk-relative. Only unambiguous bounded
 * directories are admitted, including fixed ZIP64 footers and original
 * directories spanning data volumes. The first replacement must
 * fit entirely in the existing final volume without growth. Central
 * records that straddle a physical volume or require width expansion
 * are deliberately not admitted.
 */
internal data class MoltClassicZipCut(
    val parts: List<MoltSplitPartProof>,
    val finalOffset: Long,
    val before: ByteArray,
    val replacement: ByteArray
) {
    fun validate(archive: String, identity: String, boundary: Long, oldSize: Long, newSize: Long) {
        val selected = File(archive)
        val vector = MoltClassicZipAccess.parseIdentity(identity) ?: corruptClassic("Invalid classic identity")
        if (!selected.isAbsolute || selected.toPath().normalize().toFile() != selected ||
            !MoltClassicZipAccess.isFinal(selected.name) || !vector.validFor(selected) || vector.inodes.size != parts.size ||
            parts.size !in 2..MoltClassicZipAccess.MAX_PARTS ||
            oldSize !in 23L..MoltClassicZipAccess.MAX_LOGICAL_SIZE ||
            newSize !in 22L until oldSize || boundary !in 0L until newSize ||
            replacement.size !in 22..MoltClassicZipAccess.MAX_TRAILER || before.size != replacement.size ||
            replacement.size.toLong() != newSize - boundary
        ) corruptClassic("Invalid classic ZIP cut geometry")
        var kept = boundary + 4
        val expectedPaths = vector.files(selected)
        for ((i, proof) in parts.withIndex()) {
            val expected = expectedPaths[i]
            if (proof.path != expected.path || proof.identity != vector.partIdentity(i) ||
                proof.oldLength !in 0L..MoltClassicZipAccess.MAX_LOGICAL_SIZE ||
                proof.newLength !in 0L..proof.oldLength ||
                proof.discardSha.length != 64 || proof.discardSha.any { it !in '0'..'9' && it !in 'a'..'f' } ||
                (proof.oldLength == proof.newLength && proof.discardSha != EMPTY_SHA)
            ) corruptClassic("Invalid classic ZIP part proof")
            if (i == parts.lastIndex) {
                if (finalOffset != kept || finalOffset + replacement.size != proof.newLength)
                    corruptClassic("Invalid final ZIP placement")
            } else {
                val target = minOf(kept, proof.oldLength)
                if (proof.newLength != target) corruptClassic("Invalid kept classic volume prefix")
                kept -= target
            }
        }
        if (parts.first().newLength < 4 || parts.sumOf { it.oldLength } != oldSize + 4 ||
            parts.sumOf { it.newLength } != newSize + 4
        ) corruptClassic("Inconsistent classic ZIP lengths")
        MoltClassicZipAccess.validateLengths(parts.map { it.oldLength })
        MoltClassicZipAccess.normalizeTrailer(replacement, parts.map { it.newLength }, finalOffset)
    }

    companion object {
        private val EMPTY_SHA = sha256Digest().digest().toHex()
    }
}

private fun corruptClassic(detail: String): Nothing =
    throw LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT, detail)

private fun refuseClassic(detail: String): Nothing =
    throw LowSpaceException(LowSpaceFailure.MULTI_VOLUME, detail)

internal class MoltClassicZipAccess private constructor(
    override val archive: File,
    private val vector: ClassicIdentity,
    private val parts: List<LowSpaceArchiveAccess>,
    override val writable: Boolean
) : LowSpaceArchiveAccess {
    internal data class ClassicIdentity(
        val device: Long,
        val inodes: List<Long>,
        val explicit: List<MoltSplitArchiveAccess.VolumeBinding>? = null
    ) {
        val devices: Set<Long> get() = explicit?.mapTo(linkedSetOf()) { it.fileId.device } ?: setOf(device)

        fun files(final: File): List<File> =
            explicit?.map { it.path } ?: inodes.indices.map { partName(final, it, inodes.size) }

        fun partIdentity(index: Int): String =
            explicit?.get(index)?.fileId?.toString() ?: "$device:${inodes[index]}"

        fun validFor(final: File): Boolean = explicit == null || validateExplicitPaths(final, explicit.map { it.path })

        fun matchesNames(final: File): Boolean = explicit?.let { bindings ->
            validFor(final) && bindings.all { it.verify() }
        } ?: (discover(final) == files(final))

        fun reserves(final: File, output: File): Boolean =
            explicit?.map { it.path.parentFile }?.distinct()?.any { parent ->
                containsPotentialVolumeName(File(parent, final.name), output)
            } ?: containsPotentialVolumeName(final, output)

        override fun toString(): String = explicit?.joinToString(";", prefix = "classic-v2:") { it.encode() }
            ?: "classic-v1:$device:${inodes.joinToString(",")}"
    }
    internal enum class State { BEFORE, BETWEEN, AFTER }
    internal data class Recovery(val cut: MoltClassicZipCut, val boundary: Long, val oldSize: Long, val newSize: Long)

    override val identity: String = vector.toString()
    override val device: Long = vector.device
    override val inode: Long = vector.inodes.last()
    val spansDevices: Boolean get() = vector.devices.size > 1
    override val length: Long get() = view.length
    fun destinationReclaimForecast(destinationDevice: Long, checkCancelled: () -> Unit): MoltAnchorReclaimForecast? {
        if (!spansDevices) return null
        assertNamed()
        val forecast = MoltAnchorReclaimForecast.capture(parts, destinationDevice, null, checkCancelled)
        assertNamed()
        return forecast
    }



    /**
     * Old view reads the real payload (with optional authenticated old-window
     * overlay for interrupted writes), omits the mandatory split marker, and
     * substitutes only normalized central metadata. New view may be projected
     * before all old physical tails have actually been reclaimed.
     */
    private data class View(
        val lengths: List<Long>,
        val directoryDisk: Int,
        val directoryOffset: Long,
        val physicalTrailer: ByteArray,
        val trailer: ByteArray,
        val overlayOffset: Long = -1,
        val overlay: ByteArray = byteArrayOf()
    ) {
        val dataLengths = lengths.mapIndexed { i, length ->
            when {
                i < directoryDisk -> length
                i == directoryDisk -> directoryOffset
                else -> 0L
            }
        }
        val starts = LongArray(lengths.size + 1).also { offsets ->
            for (i in dataLengths.indices) offsets[i + 1] = Math.addExact(offsets[i], dataLengths[i])
        }
        val boundary = starts.last() - 4
        val length = Math.addExact(boundary, trailer.size.toLong())
    }

    @Volatile private lateinit var view: View
    @Volatile private var active: MoltClassicZipCut? = null

    private fun liveLengths() = parts.map { it.length }

    private fun verifyBindings() {
        if (vector.files(archive) != parts.map { it.archive } || !vector.matchesNames(archive) ||
            parts.any { !it.verifyNamedSource() }) refuseSource()
        if (parts.first().length < 4 || !readPart(0, 0, 4).contentEquals(MARKER)) refuseSource()
    }

    override fun verifyNamedSource(): Boolean = runCatching {
        verifyBindings()
        val cut = active
        if (cut == null) {
            if (liveLengths() != view.lengths || !finalTrailerMatches(view)) refuseSource()
        } else {
            val state = rawState(cut)
            verifyPhysicalWindow(cut, requireAfter = state != State.BEFORE || view.overlay.isEmpty())
            if (!finalTrailerMatches(view)) refuseSource()
        }
        true
    }.getOrDefault(false)

    private fun assertNamed() {
        if (!verifyNamedSource()) refuseSource()
    }

    private fun readPart(index: Int, offset: Long, count: Int): ByteArray =
        ByteArray(count).also { parts[index].readFully(offset, it, 0, count) }

    private fun finalTrailerMatches(current: View): Boolean =
        readTrailer(current.lengths, current.directoryDisk, current.directoryOffset,
            current.overlayOffset, current.overlay).contentEquals(current.physicalTrailer)

    /** The original central stream can begin in a data volume. Rebuild only
     * its bounded metadata across the existing pinned descriptors. The only
     * possibly overwritten physical window is still in the final volume. */
    private fun readTrailer(lengths: List<Long>, disk: Int, offset: Long,
                            overlayOffset: Long, overlay: ByteArray): ByteArray {
        val size = lengths.drop(disk).sum() - offset
        if (size !in 22L..MAX_TRAILER.toLong()) refuseClassic("Classic ZIP directory exceeds the bounded profile")
        val result = ByteArray(size.toInt())
        var dest = 0
        for (index in disk until parts.size) {
            val start = if (index == disk) offset else 0L
            val count = (lengths[index] - start).toInt()
            if (count == 0) continue
            parts[index].readFully(start, result, dest, count)
            if (index == parts.lastIndex && overlay.isNotEmpty()) {
                val first = maxOf(start, overlayOffset)
                val end = minOf(lengths[index], overlayOffset + overlay.size)
                if (first < end) overlay.copyInto(result, dest + (first - start).toInt(),
                    (first - overlayOffset).toInt(), (end - overlayOffset).toInt())
            }
            dest += count
        }
        if (dest != result.size) refuseSource()
        return result
    }

    val hasSpannedDirectory: Boolean get() = view.directoryDisk != parts.lastIndex

    fun requireJournalBudget(destination: File) {
        LowSpaceZipJournal.requireClassicBudget(vector.files(archive), identity, destination, view.trailer.size)
    }

    /** The kept logical prefix cannot include old central bytes. A new
     * directory must fit the final physical volume, even if old metadata
     * occupied more than one part. No volume creation or growth. */
    fun canPlace(boundary: Long, replacementBytes: Int): Boolean {
        val current = view
        if (boundary !in 0L..current.boundary || replacementBytes !in 22..MAX_TRAILER) return false
        val offset = (boundary + 4 - current.lengths.dropLast(1).sum()).coerceAtLeast(0)
        return offset + replacementBytes <= current.lengths.last()
    }

    private fun readPhysical(current: View, index: Int, offset: Long, buffer: ByteArray, dst: Int, count: Int) {
        parts[index].readFully(offset, buffer, dst, count)
        if (index != parts.lastIndex || current.overlay.isEmpty()) return
        val first = maxOf(offset, current.overlayOffset)
        val end = minOf(offset + count, current.overlayOffset + current.overlay.size)
        if (first < end) current.overlay.copyInto(buffer, dst + (first - offset).toInt(),
            (first - current.overlayOffset).toInt(), (end - current.overlayOffset).toInt())
    }

    override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
        val current = view
        if (offset < 0 || count < 0 || dstOffset < 0 || dstOffset > buffer.size - count ||
            offset > current.length - count
        ) throw EOFException("Invalid classic ZIP read")
        var at = offset
        var dst = dstOffset
        var remaining = count
        while (remaining > 0) {
            if (at >= current.boundary) {
                current.trailer.copyInto(buffer, dst, (at - current.boundary).toInt(),
                    (at - current.boundary).toInt() + remaining)
                return
            }
            val physical = at + 4
            val index = current.dataLengths.indices.firstOrNull {
                current.starts[it] <= physical && physical < current.starts[it + 1]
            } ?: throw EOFException("Invalid classic ZIP logical offset")
            val take = minOf(remaining.toLong(), current.starts[index + 1] - physical).toInt()
            readPhysical(current, index, physical - current.starts[index], buffer, dst, take)
            at += take
            dst += take
            remaining -= take
        }
    }

    override fun writeFully(offset: Long, buffer: ByteArray, srcOffset: Int, count: Int): Nothing =
        corruptClassic("Classic ZIP writes require a durable physical-vector proof")

    override fun truncate(newLength: Long): Nothing =
        corruptClassic("Classic ZIP truncation requires a durable physical-vector proof")

    override fun sync() {
        check(writable)
        verifyBindings()
        parts.forEach(LowSpaceArchiveAccess::sync)
    }

    private fun makeView(lengths: List<Long>, overlayOffset: Long = -1, overlay: ByteArray = byteArrayOf()): View {
        validateLengths(lengths)
        val tailLength = minOf(lengths.last(), 22L + 65_535 + ZIP64_FIXED_TAIL).toInt()
        val tailStart = lengths.last() - tailLength
        val tail = readPart(parts.lastIndex, tailStart, tailLength)
        if (overlay.isNotEmpty()) {
            val first = maxOf(tailStart, overlayOffset)
            val end = minOf(lengths.last(), overlayOffset + overlay.size)
            if (first < end) overlay.copyInto(tail, (first - tailStart).toInt(),
                (first - overlayOffset).toInt(), (end - overlayOffset).toInt())
        }
        val footer = readFooter(tail)
        val last = lengths.lastIndex
        if (footer.disk != last.toLong() || footer.cdDisk !in 0L..last.toLong())
            refuseClassic("Invalid classic ZIP directory disk")
        val cdDisk = footer.cdDisk.toInt()
        val cdOffset = footer.cdOffset
        if (cdOffset !in 0L..lengths[cdDisk] ||
            (cdDisk != last && (cdOffset == lengths[cdDisk] || lengths.subList(cdDisk, last).any { it == 0L })))
            refuseClassic("Invalid classic ZIP directory start")
        val cdStart = lengths.take(cdDisk).sum() + cdOffset
        val cdEnd = lengths.dropLast(1).sum() + tailStart + footer.cdEnd
        if (cdStart > cdEnd || footer.cdSize != cdEnd - cdStart || lengths.sum() - cdStart > MAX_TRAILER)
            refuseClassic("Classic ZIP directory is not a complete bounded stream")
        val raw = readTrailer(lengths, cdDisk, cdOffset, overlayOffset, overlay)
        val normalized = editTrailer(raw, lengths, cdOffset, normalize = true, directoryDisk = cdDisk)
        if (lengths.sum() - 4 != cdStart - 4 + normalized.size)
            refuseClassic("Invalid classic ZIP logical geometry")
        return View(lengths, cdDisk, cdOffset, raw, normalized, overlayOffset, overlay)
    }

    /** Capture exact physical old/new windows and every separately discarded
     * range before decoding or publishing a batch. Logical cut hashes remain
     * independently checked by the normal ZIP transaction code. */
    fun captureCut(boundary: Long, oldSize: Long, replacement: MoltCutWindow, checkCancelled: () -> Unit): MoltClassicZipCut {
        assertNamed()
        if (active != null || view.length != oldSize || boundary > view.boundary) refuseSource()
        val normalized = replacement.smallBytes(MAX_TRAILER)
            ?: refuseClassic("Classic ZIP replacement directory exceeds the bounded profile")
        val lengths = liveLengths()
        var kept = boundary + 4
        val shortened = lengths.dropLast(1).map {
            val take = minOf(kept, it)
            kept -= take
            take
        }
        val finalOffset = kept
        val newLengths = shortened + (finalOffset + normalized.size)
        val physical = denormalizeTrailer(normalized, newLengths, finalOffset)
        if (newLengths.last() > lengths.last()) refuseClassic("Classic ZIP cut would extend final volume")
        val before = readPart(parts.lastIndex, finalOffset, physical.size)
        val buffer = ByteArray(IO_CHUNK)
        val cut = MoltClassicZipCut(parts.mapIndexed { i, part ->
            MoltSplitPartProof(part.archive.path, part.identity, lengths[i], newLengths[i],
                digestPart(i, newLengths[i], lengths[i], buffer, checkCancelled))
        }, finalOffset, before, physical)
        cut.validate(archive.path, identity, boundary, oldSize, boundary + normalized.size)
        if (rawState(cut) != State.BEFORE) refuseSource()
        verifyPhysicalWindow(cut, requireBefore = true)
        return cut
    }

    private fun rawState(cut: MoltClassicZipCut): State {
        verifyBindings()
        if (cut.parts.size != parts.size) refuseSource()
        var oldSeen = false
        var newSeen = false
        for ((i, proof) in cut.parts.withIndex()) {
            val part = parts[i]
            if (part.archive.path != proof.path || part.identity != proof.identity) refuseSource()
            when (val live = part.length) {
                proof.oldLength -> if (proof.oldLength != proof.newLength) {
                    if (newSeen) refuseSource()
                    oldSeen = true
                }
                proof.newLength -> newSeen = true
                else -> throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Unexpected classic ZIP volume size: $live")
            }
        }
        return when {
            !newSeen -> State.BEFORE
            !oldSeen -> State.AFTER
            else -> State.BETWEEN
        }
    }

    fun state(cut: MoltClassicZipCut, boundary: Long, oldSize: Long, newSize: Long): State {
        cut.validate(archive.path, identity, boundary, oldSize, newSize)
        return rawState(cut)
    }

    private fun verifyPhysicalWindow(
        cut: MoltClassicZipCut,
        requireBefore: Boolean = false,
        requireAfter: Boolean = false
    ) {
        val actual = readPart(parts.lastIndex, cut.finalOffset, cut.before.size)
        if (actual.indices.any { i ->
            when {
                requireBefore -> actual[i] != cut.before[i]
                requireAfter -> actual[i] != cut.replacement[i]
                else -> actual[i] != cut.before[i] && actual[i] != cut.replacement[i]
            }
        }) refuseSource()
    }

    fun verifyEvidence(cut: MoltClassicZipCut, boundary: Long, oldSize: Long, newSize: Long,
                       requirePristine: Boolean = false, checkCancelled: () -> Unit = {}): State {
        val initial = state(cut, boundary, oldSize, newSize)
        if (requirePristine && initial != State.BEFORE) refuseSource()
        verifyPhysicalWindow(cut, requireBefore = requirePristine, requireAfter = initial != State.BEFORE)
        val buffer = ByteArray(IO_CHUNK)
        for ((i, proof) in cut.parts.withIndex()) {
            if (proof.oldLength != proof.newLength && parts[i].length == proof.oldLength &&
                digestPart(i, proof.newLength, proof.oldLength, buffer, checkCancelled) != proof.discardSha
            ) refuseSource()
        }
        if (rawState(cut) != initial) refuseSource()
        return initial
    }

    fun verifyProjection(cut: MoltClassicZipCut, boundary: Long, oldSize: Long, newSize: Long, logical: MoltCutWindow) {
        cut.validate(archive.path, identity, boundary, oldSize, newSize)
        val normalized = normalizeTrailer(cut.replacement, cut.parts.map { it.newLength }, cut.finalOffset)
        if (!normalized.contentEquals(logical.smallBytes(MAX_TRAILER))) corruptClassic("Classic ZIP projection differs from logical WAL")
    }

    private fun selectRecoveryView(cut: MoltClassicZipCut, boundary: Long, oldSize: Long, newSize: Long) {
        val stage = verifyEvidence(cut, boundary, oldSize, newSize)
        active = cut.takeUnless { stage == State.AFTER }
        view = if (stage == State.BEFORE) makeView(cut.parts.map { it.oldLength }, cut.finalOffset, cut.before)
            else makeView(cut.parts.map { it.newLength })
        if (view.length != (if (stage == State.BEFORE) oldSize else newSize)) refuseSource()
        assertNamed()
    }

    /**
     * Called only after durable journal, logical topology, published data,
     * exact physical vector, and projected normalized directory have been
     * verified. The replacement lives in the final .zip before any truncate.
     * Each physical transition is independently irreversible; the exact
     * monotone vector and discarded SHA permit only forward recovery.
     */
    fun applyVerified(cut: MoltClassicZipCut, boundary: Long, oldSize: Long, newSize: Long,
                      beforePart: () -> Unit) {
        check(writable)
        val stage = verifyEvidence(cut, boundary, oldSize, newSize)
        beforePart()
        if (rawState(cut) != stage) refuseSource()
        if (stage == State.BEFORE) {
            val last = parts.last()
            val stamp = MoltPublishedOutput.read(last.archive, false)
            verifyPhysicalWindow(cut)
            if (!last.verifyNamedSource() || MoltPublishedOutput.read(last.archive, false) != stamp) refuseSource()
            last.writeFully(cut.finalOffset, cut.replacement, 0, cut.replacement.size)
            last.sync()
        }
        verifyPhysicalWindow(cut, requireAfter = true)
        active = cut
        view = makeView(cut.parts.map { it.newLength })
        if (view.length != newSize) refuseSource()
        val buffer = ByteArray(IO_CHUNK)
        for (i in parts.indices.reversed()) {
            val proof = cut.parts[i]
            val part = parts[i]
            if (proof.oldLength == proof.newLength || part.length == proof.newLength) continue
            rawState(cut)
            val stamp = MoltPublishedOutput.read(part.archive, false)
            if (part.length != proof.oldLength ||
                digestPart(i, proof.newLength, proof.oldLength, buffer) != proof.discardSha ||
                MoltPublishedOutput.read(part.archive, false) != stamp
            ) refuseSource()
            beforePart()
            assertNamed()
            if (part.length != proof.oldLength || MoltPublishedOutput.read(part.archive, false) != stamp) refuseSource()
            part.truncate(proof.newLength)
            part.sync()
            if (part.length != proof.newLength || !part.verifyNamedSource()) refuseSource()
        }
        if (rawState(cut) != State.AFTER) refuseSource()
        sync()
        active = null
        view = makeView(liveLengths())
        assertNamed()
    }

    fun rollbackVerified(cut: MoltClassicZipCut, boundary: Long, oldSize: Long, newSize: Long) {
        check(writable)
        if (verifyEvidence(cut, boundary, oldSize, newSize) != State.BEFORE) refuseSource()
        val last = parts.last()
        val stamp = MoltPublishedOutput.read(last.archive, false)
        if (rawState(cut) != State.BEFORE) refuseSource()
        verifyPhysicalWindow(cut)
        if (!last.verifyNamedSource() || MoltPublishedOutput.read(last.archive, false) != stamp) refuseSource()
        last.writeFully(cut.finalOffset, cut.before, 0, cut.before.size)
        last.sync()
        verifyEvidence(cut, boundary, oldSize, newSize, requirePristine = true)
        active = null
        view = makeView(liveLengths())
        assertNamed()
    }

    private fun digestPart(index: Int, start: Long, end: Long, buffer: ByteArray, checkCancelled: () -> Unit = {}): String {
        val digest = sha256Digest()
        var at = start
        while (at < end) {
            checkCancelled()
            val count = minOf(end - at, buffer.size.toLong()).toInt()
            parts[index].readFully(at, buffer, 0, count)
            digest.update(buffer, 0, count)
            at += count
        }
        return digest.digest().toHex()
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
        const val MAX_PARTS = MoltSplitArchiveAccess.MAX_PARTS
        const val MAX_TRAILER = 512 * 1024
        // Bound every arithmetic domain even for sparse, very large sources.
        // The unchanged-width central record requirement below remains stricter
        // for legacy local offsets that would exceed their 32-bit field.
        const val MAX_LOGICAL_SIZE = 1_099_511_627_776L
        private const val U32_SENTINEL = 0xffff_ffffL
        private const val U16_SENTINEL = 0xffff
        private const val ZIP64_FIXED_TAIL = 76
        private const val IO_CHUNK = 256 * 1024
        private val MARKER = byteArrayOf(0x50, 0x4b, 0x07, 0x08)
        private val finalPattern = Regex("(?i)^.+\\.zip$")
        private val dataPattern = Regex("(?i)^.+\\.z[0-9]+$")

        fun isFinal(name: String) = finalPattern.matches(name)
        fun isDataPart(name: String) = dataPattern.matches(name)
        fun isClassicIdentity(id: String) = id.startsWith("classic-v1:") || id.startsWith("classic-v2:")

        fun parseIdentity(id: String): ClassicIdentity? {
            if (id.startsWith("classic-v2:")) {
                val bindings = MoltSplitArchiveAccess.parseBindings(id, "classic-v2:") ?: return null
                val files = bindings.map { it.path }
                if (!validateExplicitPaths(files.last(), files)) return null
                return ClassicIdentity(bindings.last().fileId.device, bindings.map { it.fileId.inode }, bindings)
            }
            if (id.length > 40 + MAX_PARTS * 22) return null
            val fields = id.split(':')
            if (fields.size != 3 || fields[0] != "classic-v1") return null
            val device = fields[1].toLongOrNull() ?: return null
            val inodes = fields[2].split(',').map { it.toLongOrNull() ?: return null }
            if (inodes.size !in 2..MAX_PARTS || inodes.toSet().size != inodes.size) return null
            return ClassicIdentity(device, inodes).takeIf { it.toString() == id }
        }

        private fun dataName(final: File, index: Int): File = File(checkNotNull(final.parentFile),
            final.name.dropLast(3) + "z" + String.format(Locale.ROOT, "%02d", index + 1))
        fun partName(final: File, index: Int, count: Int): File =
            if (index == count - 1) final else dataName(final, index)

        private fun validateExplicitPaths(final: File, files: List<File>): Boolean {
            if (files.size !in 2..MAX_PARTS || files.last() != final || !isFinal(final.name) ||
                files.toSet().size != files.size) return false
            return files.withIndex().all { (index, file) ->
                file.isAbsolute && file.path.length in 1..4095 && file.parentFile != null &&
                    file.toPath().normalize().toFile() == file && file.name == partName(final, index, files.size).name
            }
        }

        fun explicitIdentity(final: File, files: List<File>): ClassicIdentity {
            if (!validateExplicitPaths(final, files)) refuseClassic("Select exact numbered ZIP data volumes, then the final ZIP")
            val bindings = MoltSplitArchiveAccess.bindFiles(files)
            val vector = ClassicIdentity(bindings.last().fileId.device, bindings.map { it.fileId.inode }, bindings)
            if (parseIdentity(vector.toString()) != vector || !vector.matchesNames(final)) refuseSource()
            return vector
        }

        fun boundIdentity(final: File, expected: String?, explicitFiles: List<File>? = null): ClassicIdentity {
            val previous = expected?.let { parseIdentity(it) ?: refuseSource() }
            val vector = when {
                explicitFiles != null -> explicitIdentity(final, explicitFiles)
                previous?.explicit != null -> previous.also { if (!it.matchesNames(final)) refuseSource() }
                else -> namedIdentity(final)
            }
            if (previous != null && vector != previous) refuseSource()
            return vector
        }

        fun discover(final: File): List<File> {
            if (!isFinal(final.name) || final.canonicalFile != final || Files.isSymbolicLink(final.toPath())) refuseSource()
            val prefix = final.name.dropLast(3) + "z"
            val numbered = sortedMapOf<Int, File>()
            var scanned = 0
            Files.newDirectoryStream(checkNotNull(final.parentFile).toPath()).use { children ->
                for (child in children) {
                    if (++scanned > 250_000) refuseClassic("Too many directory entries to verify classic ZIP volumes")
                    val name = child.fileName.toString()
                    if (name.equals(final.name, ignoreCase = true) && name != final.name)
                        refuseClassic("Conflicting classic ZIP final volume")
                    if (!name.startsWith(prefix, ignoreCase = true)) continue
                    val suffix = name.substring(prefix.length)
                    if (suffix.isEmpty() || suffix.any { it !in '0'..'9' }) continue
                    val number = suffix.toIntOrNull()
                    if (number == null || number !in 1 until MAX_PARTS || name != dataName(final, number - 1).name ||
                        numbered.put(number, child.toFile()) != null
                    ) refuseClassic("Ambiguous classic ZIP data volume")
                }
            }
            if (numbered.isEmpty() || numbered.keys.toList() != (1..numbered.size).toList())
                refuseClassic("Missing or noncontiguous classic ZIP data volumes")
            return numbered.values.toList() + final
        }

        /** Never infer a volume set from siblings alone. A conventional final
         * EOCD explicitly names a nonzero disk; unknown geometries remain refused. */
        fun candidate(final: File): Boolean = declaredDataParts(final) != null

        /** The final disk ordinal is also the number of preceding .zNN files. */
        fun declaredDataParts(final: File): Int? {
            if (!isFinal(final.name) || Files.isSymbolicLink(final.toPath())) return null
            return runCatching {
                openDirectLowSpaceArchive(final, writable = false).use { file ->
                    val size = minOf(file.length, 22L + 65_535 + ZIP64_FIXED_TAIL).toInt()
                    val tail = ByteArray(size)
                    file.readFully(file.length - size, tail, 0, size)
                    readFooter(tail).disk.takeIf { it in 1L until MAX_PARTS.toLong() }?.toInt()
                }
            }.getOrNull()
        }

        /**
         * A single-disk EOCD cannot authorize mutation of a conventional
         * final member when matching numeric volume names remain. Refuse an
         * ambiguous set rather than silently reinterpret a damaged final
         * EOCD as an ordinary standalone archive.
         */
        fun hasDataSibling(final: File): Boolean {
            if (!isFinal(final.name)) return false
            val prefix = final.name.dropLast(3) + "z"
            var scanned = 0
            Files.newDirectoryStream(checkNotNull(final.parentFile).toPath()).use { children ->
                for (child in children) {
                    if (++scanned > 250_000) refuseClassic("Too many directory entries to verify ZIP volume names")
                    val name = child.fileName.toString()
                    if (!name.startsWith(prefix, ignoreCase = true)) continue
                    val suffix = name.substring(prefix.length)
                    if (suffix.isNotEmpty() && suffix.all { it in '0'..'9' }) return true
                }
            }
            return false
        }

        fun namedIdentity(final: File): ClassicIdentity {
            val ids = discover(final).map(::directNamedIdentity)
            if (ids.any { it.device != ids.first().device } || ids.toSet().size != ids.size) refuseSource()
            return ClassicIdentity(ids.first().device, ids.map { it.inode })
        }

        fun namedSize(final: File): Long = namedSize(final, null, null)

        fun namedSize(final: File, expected: String?, explicitFiles: List<File>? = null): Long =
            boundIdentity(final, expected, explicitFiles).files(final).fold(0L) { total, part ->
                val attrs = Files.readAttributes(part.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                if (!attrs.isRegularFile) refuseSource()
                Math.addExact(total, attrs.size())
            }

        fun containsRecordedName(final: File, output: File, count: Int): Boolean {
            val canonical = output.canonicalFile
            if (canonical.parentFile != final.parentFile) return false
            return (0 until count).any { canonical.name.equals(partName(final, it, count).name, ignoreCase = true) }
        }

        /** A new numbered file or directory would change the exact source
         * census just like replacing a real volume. Reserve its first path
         * component beneath the source parent, even if only a descendant
         * member (and no explicit directory record) is present. */
        fun containsPotentialVolumeName(final: File, output: File): Boolean {
            val parent = checkNotNull(final.parentFile).toPath()
            val path = output.canonicalFile.toPath()
            if (path == parent || !path.startsWith(parent)) return false
            val name = parent.relativize(path).getName(0).toString()
            if (name.equals(final.name, ignoreCase = true)) return true
            val prefix = final.name.dropLast(3) + "z"
            if (!name.startsWith(prefix, ignoreCase = true)) return false
            val suffix = name.substring(prefix.length)
            return suffix.isNotEmpty() && suffix.all { it in '0'..'9' }
        }

        fun open(final: File, writable: Boolean, expected: String? = null, cut: MoltClassicZipCut? = null,
                 boundary: Long = 0, oldSize: Long = 0, newSize: Long = 0, checkPath: (File) -> Unit = {}): MoltClassicZipAccess =
            openMapped(final, writable, expected, cut, boundary, oldSize, newSize, null, null, checkPath)

        fun openMapped(final: File, writable: Boolean, expected: String?, cut: MoltClassicZipCut?,
                       boundary: Long, oldSize: Long, newSize: Long, explicitFiles: List<File>?,
                       expectedLengths: List<Long>?, checkPath: (File) -> Unit): MoltClassicZipAccess {
            val vector = boundIdentity(final, expected, explicitFiles)
            val files = vector.files(final)
            val opened = ArrayList<LowSpaceArchiveAccess>(files.size)
            try {
                for ((i, part) in files.withIndex()) {
                    checkPath(part)
                    opened += openDirectLowSpaceArchive(part, writable, vector.partIdentity(i))
                }
                if (writable) for (part in opened) {
                    when (part.tryExclusiveLock()) {
                        LowSpaceAdvisoryLock.ACQUIRED -> Unit
                        LowSpaceAdvisoryLock.BUSY -> throw LowSpaceException(LowSpaceFailure.JOB_PENDING,
                            "Classic ZIP volume is locked: ${part.archive.name}")
                        LowSpaceAdvisoryLock.UNAVAILABLE -> refuseClassic("Cannot lock classic ZIP volume: ${part.archive.name}")
                    }
                }
                return MoltClassicZipAccess(final, vector, opened, writable).also {
                    it.verifyBindings()
                    if (cut == null) it.view = it.makeView(opened.map { p -> p.length })
                    else it.selectRecoveryView(cut, boundary, oldSize, newSize)
                    it.assertNamed()
                    if (expectedLengths != null && it.liveLengths() != expectedLengths) refuseSource()
                }
            } catch (e: Throwable) {
                for (part in opened.asReversed()) bestEffort { part.close() }
                throw e
            }
        }

        fun validateLengths(lengths: List<Long>) {
            if (lengths.size !in 2..MAX_PARTS || lengths.first() < 4 || lengths.last() < 22 ||
                lengths.any { it !in 0L..MAX_LOGICAL_SIZE } || lengths.sum() - 4 > MAX_LOGICAL_SIZE)
                refuseClassic("Classic ZIP volume geometry exceeds the bounded profile")
            var zeroSeen = false
            for (length in lengths.dropLast(1)) {
                if (length == 0L) zeroSeen = true
                else if (zeroSeen) refuseClassic("Nonempty classic ZIP data volume after an empty part")
            }
        }

        private fun findEocd(bytes: ByteArray): Int {
            var found = -1
            for (at in bytes.size - 22 downTo 0) {
                if (u32(bytes, at) == 0x06054b50L && at + 22 + u16(bytes, at + 20) == bytes.size) {
                    if (found != -1) refuseClassic("Ambiguous final classic ZIP end record")
                    found = at
                }
            }
            if (found == -1) refuseClassic("Classic ZIP has no bounded end record")
            return found
        }

        private data class EndGeometry(
            val eocd: Int,
            val cdEnd: Int,
            val zip64: Boolean,
            val disk: Long,
            val cdDisk: Long,
            val diskCount: Long,
            val totalCount: Long,
            val cdSize: Long,
            val cdOffset: Long
        )

        /** Only a standard fixed 56-byte EOCD64 immediately followed by its
         * 20-byte locator is rewritten. Opaque extensible sectors remain
         * unsupported, just as on Molt's ordinary ZIP path. */
        private fun readFooter(bytes: ByteArray): EndGeometry {
            val eocd = findEocd(bytes)
            if (eocd >= 20 && u32(bytes, eocd - 20) == 0x07064b50L) {
                val record = eocd - ZIP64_FIXED_TAIL
                if (record < 0 || u32(bytes, record) != 0x06064b50L || u64(bytes, record + 4) != 44L)
                    refuseClassic("Unsupported classic ZIP64 end-record geometry")
                return EndGeometry(eocd, record, true, u32(bytes, record + 16), u32(bytes, record + 20),
                    u64(bytes, record + 24), u64(bytes, record + 32), u64(bytes, record + 40),
                    u64(bytes, record + 48))
            }
            return EndGeometry(eocd, eocd, false, u16(bytes, eocd+4).toLong(), u16(bytes, eocd+6).toLong(),
                u16(bytes, eocd+8).toLong(), u16(bytes, eocd+10).toLong(),
                u32(bytes, eocd+12), u32(bytes, eocd+16))
        }

        private fun editTrailer(bytes: ByteArray, lengths: List<Long>, directoryOffset: Long, normalize: Boolean,
                                directoryDisk: Int = lengths.lastIndex): ByteArray {
            validateLengths(lengths)
            if (directoryDisk !in lengths.indices || (!normalize && directoryDisk != lengths.lastIndex) ||
                bytes.size !in 22..MAX_TRAILER || directoryOffset !in 0L..lengths[directoryDisk] ||
                lengths.drop(directoryDisk).sum() - directoryOffset != bytes.size.toLong())
                refuseClassic("Invalid classic ZIP central geometry")
            if (directoryDisk == lengths.lastIndex && lengths.dropLast(1).any { it == 0L } && directoryOffset != 0L)
                refuseClassic("Classic ZIP has final-volume payload beyond an empty data part")
            val footer = readFooter(bytes)
            val eocd = footer.eocd
            val end = footer.cdEnd
            val count = footer.totalCount
            val last = lengths.lastIndex
            val starts = LongArray(lengths.size + 1).also { offsets ->
                for (i in lengths.indices) offsets[i+1] = offsets[i] + when {
                    i < directoryDisk -> lengths[i]
                    i == directoryDisk -> directoryOffset
                    else -> 0L
                }
            }
            val physicalStarts = LongArray(lengths.size + 1).also { offsets ->
                for (i in lengths.indices) offsets[i+1] = offsets[i] + lengths[i]
            }
            val logicalOffset = starts.last() - 4
            val sourceDisk = if (normalize) last.toLong() else 0L
            val sourceCdDisk = if (normalize) directoryDisk.toLong() else 0L
            val sourceOffset = if (normalize) directoryOffset else logicalOffset
            val targetDisk = if (normalize) 0 else last
            val targetOffset = if (normalize) logicalOffset else directoryOffset
            val sourceLocatorOffset = if (normalize) starts.last() + end - physicalStarts[last] else logicalOffset + end
            if (count !in 0L..(MAX_TRAILER / 46).toLong() || footer.cdSize != end.toLong() ||
                footer.diskCount !in 0L..count || (!normalize && footer.diskCount != count) ||
                footer.disk != sourceDisk || footer.cdDisk != sourceCdDisk || footer.cdOffset != sourceOffset ||
                (normalize && sourceLocatorOffset < 0)
            ) refuseClassic("Inconsistent classic ZIP directory")
            if (footer.zip64) {
                val locator = eocd - 20
                if (u32(bytes, locator + 4) != sourceDisk ||
                    u64(bytes, locator + 8) != sourceLocatorOffset ||
                    u32(bytes, locator + 16) != sourceDisk + 1 ||
                    !matches16(u16(bytes, eocd + 4), sourceDisk) ||
                    !matches16(u16(bytes, eocd + 6), sourceCdDisk) ||
                    !matches16(u16(bytes, eocd + 8), footer.diskCount) ||
                    !matches16(u16(bytes, eocd + 10), count) ||
                    !matches32(u32(bytes, eocd + 12), end.toLong()) ||
                    !matches32(u32(bytes, eocd + 16), sourceOffset)
                ) refuseClassic("Classic ZIP64 end records disagree")
            } else if (targetOffset >= U32_SENTINEL || sourceOffset >= U32_SENTINEL) {
                refuseClassic("Normalized classic directory requires an existing ZIP64 footer")
            }
            val result = bytes.copyOf()
            var at = 0
            var finalDiskRecords = 0L
            var unixInfoZip30 = true
            repeat(count.toInt()) {
                if (at > end - 46 || u32(bytes, at) != 0x02014b50L)
                    refuseClassic("Invalid classic ZIP central record")
                val record = centralAddress(bytes, at, end)
                if (u16(bytes, at + 4) != 0x031e) unixInfoZip30 = false
                val disk = record.disk
                val localOffset = record.offset
                if (normalize) {
                    val physicalAt = starts.last() + at
                    val containing = lengths.indices.firstOrNull {
                        physicalStarts[it] <= physicalAt && physicalAt < physicalStarts[it + 1]
                    } ?: refuseClassic("Classic central record does not map to a volume")
                    if (record.length > physicalStarts[containing + 1] - physicalAt)
                        refuseClassic("Classic central record straddles a physical volume")
                    if (containing == last) finalDiskRecords++
                    if (disk !in 0L..last.toLong() ||
                        localOffset >= starts[disk.toInt()+1] - starts[disk.toInt()])
                        refuseClassic("Invalid classic ZIP disk-relative local offset")
                    val logical = starts[disk.toInt()] + localOffset - 4
                    if (logical !in 0L until logicalOffset) refuseClassic("Classic ZIP local offset overlaps split marker")
                    writeAddress(result, at, record, 0, logical)
                } else {
                    val physical = localOffset + 4
                    if (disk != 0L || localOffset !in 0L until logicalOffset) refuseClassic("Invalid normalized ZIP member offset")
                    val target = lengths.indices.firstOrNull { starts[it] <= physical && physical < starts[it+1] }
                        ?: refuseClassic("Normalized ZIP member does not map to a kept volume")
                    writeAddress(result, at, record, target, physical - starts[target])
                }
                at += record.length
            }
            if (at != end) refuseClassic("Trailing classic ZIP central metadata outside the bounded profile")
            if (normalize && finalDiskRecords != footer.diskCount) {
                // Stock Unix Info-ZIP 3.0 writes the final-disk count one
                // short when starting its central directory on an earlier
                // disk. Its own split merger accepts those archives. Admit
                // only that exact observed convention after reading every
                // complete central record and checking the exact total;
                // write canonical counts in the wholly-final replacement.
                val infoZipQuirk = directoryDisk != last && unixInfoZip30 &&
                    (!footer.zip64 || u16(bytes, end + 12) == 0x031e) &&
                    finalDiskRecords > 0 && footer.diskCount == finalDiskRecords - 1
                if (!infoZipQuirk)
                    refuseClassic("Classic ZIP final-volume entry count does not match its directory")
            }
            if (footer.zip64) {
                put32(result, end + 16, targetDisk.toLong())
                put32(result, end + 20, targetDisk.toLong())
                put64(result, end + 24, count)
                put64(result, end + 48, targetOffset)
                val locator = eocd - 20
                put32(result, locator + 4, targetDisk.toLong())
                put64(result, locator + 8, targetOffset + end)
                put32(result, locator + 16, targetDisk.toLong() + 1)
            }
            put16(result, eocd + 4, targetDisk)
            put16(result, eocd + 6, targetDisk)
            put16(result, eocd + 8, count.toInt())
            put16(result, eocd + 10, count.toInt())
            put32(result, eocd + 12, end.toLong())
            put32(result, eocd + 16, minOf(targetOffset, U32_SENTINEL))
            return result
        }

        private fun matches16(field: Int, actual: Long) = field == U16_SENTINEL || field.toLong() == actual
        private fun matches32(field: Long, actual: Long) = field == U32_SENTINEL || field == actual

        private data class CentralAddress(
            val length: Int,
            val disk: Long,
            val offset: Long,
            val diskSlot: Int?,
            val offsetSlot: Int?
        )

        /** Parse the exact APPNOTE ZIP64 extra-field order dictated by the
         * 32-bit/16-bit sentinels. Preserve all size fields and all unrelated
         * extras verbatim, and never invent a larger central-record layout.
         * A global ZIP64 offset must fit a pre-existing ZIP64 offset slot. */
        private fun centralAddress(bytes: ByteArray, at: Int, end: Int): CentralAddress {
            val nameLength = u16(bytes, at + 28)
            val extraLength = u16(bytes, at + 30)
            val length = 46 + nameLength + extraLength + u16(bytes, at + 32)
            if (length > end - at) refuseClassic("Truncated classic ZIP central record")
            val raw64 = u32(bytes, at + 24) == U32_SENTINEL
            val packed64 = u32(bytes, at + 20) == U32_SENTINEL
            val offset64 = u32(bytes, at + 42) == U32_SENTINEL
            val disk64 = u16(bytes, at + 34) == U16_SENTINEL
            val expectedExtra = (if (raw64) 8 else 0) + (if (packed64) 8 else 0) +
                (if (offset64) 8 else 0) + (if (disk64) 4 else 0)
            var disk = u16(bytes, at + 34).toLong()
            var offset = u32(bytes, at + 42)
            var offsetSlot: Int? = null
            var diskSlot: Int? = null
            var found = false
            var extra = at + 46 + nameLength
            val extraEnd = extra + extraLength
            while (extra < extraEnd) {
                if (extraEnd - extra < 4) refuseClassic("Truncated classic ZIP central extra")
                val tag = u16(bytes, extra)
                val size = u16(bytes, extra + 2)
                if (size > extraEnd - extra - 4) refuseClassic("Truncated classic ZIP central extra")
                if (tag == 1) {
                    if (found || expectedExtra == 0 || size != expectedExtra)
                        refuseClassic("Ambiguous classic ZIP64 central extra")
                    found = true
                    var q = extra + 4
                    if (raw64) { u64(bytes, q); q += 8 }
                    if (packed64) { u64(bytes, q); q += 8 }
                    if (offset64) { offsetSlot = q; offset = u64(bytes, q); q += 8 }
                    if (disk64) { diskSlot = q; disk = u32(bytes, q) }
                }
                extra += 4 + size
            }
            if (expectedExtra != 0 && !found) refuseClassic("Missing classic ZIP64 central extra")
            return CentralAddress(length, disk, offset, diskSlot, offsetSlot)
        }

        private fun writeAddress(bytes: ByteArray, at: Int, record: CentralAddress, disk: Int, offset: Long) {
            if (record.diskSlot == null) put16(bytes, at+34, disk)
            else put32(bytes, record.diskSlot, disk.toLong())
            if (record.offsetSlot != null) put64(bytes, record.offsetSlot, offset)
            else {
                if (offset >= U32_SENTINEL)
                    refuseClassic("Normalized ZIP64 archive needs a wider central local-offset field")
                put32(bytes, at+42, offset)
            }
        }

        fun normalizeTrailer(bytes: ByteArray, lengths: List<Long>, finalOffset: Long): ByteArray =
            editTrailer(bytes, lengths, finalOffset, true)
        private fun denormalizeTrailer(bytes: ByteArray, lengths: List<Long>, finalOffset: Long): ByteArray =
            editTrailer(bytes, lengths, finalOffset, false)

        private fun u16(b: ByteArray, i: Int): Int = (b[i].toInt() and 255) or ((b[i+1].toInt() and 255) shl 8)
        private fun u32(b: ByteArray, i: Int): Long = u16(b, i).toLong() or (u16(b, i+2).toLong() shl 16)
        private fun u64(b: ByteArray, i: Int): Long {
            val high = u32(b, i + 4)
            if (high > 0x7fff_ffffL) refuseClassic("Classic ZIP64 field exceeds signed range")
            return u32(b, i) or (high shl 32)
        }
        private fun put16(b: ByteArray, i: Int, value: Int) {
            b[i] = value.toByte(); b[i+1] = (value ushr 8).toByte()
        }
        private fun put32(b: ByteArray, i: Int, value: Long) {
            require(value in 0..U32_SENTINEL)
            put16(b, i, (value and 65535).toInt()); put16(b, i+2, (value ushr 16).toInt())
        }
        private fun put64(b: ByteArray, i: Int, value: Long) {
            require(value >= 0)
            put32(b, i, value and U32_SENTINEL)
            put32(b, i+4, value ushr 32)
        }
    }
}
