package com.kerneldroid.karchiver.data.lowspace

import com.kerneldroid.karchiver.data.RustBridge

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.CRC32
import java.util.zip.GZIPOutputStream

/** A compressed TAR may retire a complete suffix only at a proved frame boundary
 * or a byte-equivalent block projection. No decoder-state snapshot or full decoded
 * spool is required; replay stages only actual file payload. */
internal class MoltFrame private constructor(
    val length: Long,
    val packedDigest: String,
    val decodedDigest: String,
    val tarLayout: StoredArchive? = null,
    private val memberDigests: Map<String, String> = emptyMap(),
    val replacementTrailer: ByteArray? = null,
    internal val frameRestarts: List<FrameRestart> = emptyList(),
    private val projections: List<Projection> = emptyList(),
    private val restartTrailer: ByteArray? = null
) : Closeable {
    data class FrameRestart(val packedOffset: Long, val decodedOffset: Long)
    data class Projection(val index: Int, val packed: Long, val decoded: Long, val digest: String, val marker: ByteArray, val carry: Int = 0,
                          val prefix: ByteArray = byteArrayOf(), val zstdChecksum: Long? = null)
    data class FrameCut(val retained: Int, val boundary: Long, val marker: ByteArray, val prefix: ByteArray = byteArrayOf())

    // The original TAR parser includes GNU/PAX prefix records in memberStartOffset.
    // Independent frames alone may cut only at a complete logical TAR record.
    private val frameCuts: List<FrameCut> = run {
        val layout = tarLayout ?: return@run emptyList()
        val marker = restartTrailer ?: return@run emptyList()
        if (frameRestarts.size < 2 || layout.tarLabelPrefix.isNotEmpty()) return@run emptyList()
        val starts = HashMap<Long, Int>()
        layout.entries.forEachIndexed { index, member ->
            if (starts.put(member.memberStartOffset, index) != null) return@run emptyList()
        }
        if (frameRestarts.zipWithNext().any { (a, b) -> a.decodedOffset >= b.decodedOffset })
            return@run emptyList()
        frameRestarts.mapNotNull { restart ->
            val index = starts[restart.decodedOffset]
            if (restart.packedOffset > 0 && index != null && index in 1 until layout.entries.size)
                FrameCut(index, restart.packedOffset, marker) else null
        }
    }

    fun frameCut(retained: Int, currentPackedSize: Long): FrameCut? {
        val projected = projections.map { FrameCut(it.index, it.packed, it.marker, it.prefix) }
        return (frameCuts + projected).filter { it.retained < retained && it.boundary < currentPackedSize - it.marker.size }
            .maxWithOrNull(compareBy<FrameCut> { it.retained }.thenByDescending { it.boundary + it.marker.size })
    }

    fun provesFrameCut(retained: Int, boundary: Long, marker: ByteArray, prefix: ByteArray = byteArrayOf()): Boolean =
        frameCuts.any { it.retained == retained && it.boundary == boundary && it.marker.contentEquals(marker) && it.prefix.contentEquals(prefix) } ||
            projections.any { it.index == retained && it.packed == boundary && it.marker.contentEquals(marker) && it.prefix.contentEquals(prefix) }

    fun memberDigest(entry: StoredMember): String =
        if (tarLayout == null) decodedDigest else memberDigests.getValue(entry.relativePath)

    fun verifyReplay(proof: MoltFrame) {
        if (proof.packedDigest != packedDigest || proof.decodedDigest != decodedDigest ||
            proof.length != length
        ) throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Compressed stream changed during staging")
    }

    override fun close() = Unit

    companion object {

        // Stable journal patches, two zero TAR blocks, or a valid frame encoding zero payload bytes.
        private val empty = mapOf(
            LowSpaceFormatKind.TAR_GZ to "1f8b080000000000000363601805a360148c5400002eafb5ef00040000",
            LowSpaceFormatKind.TAR_BZ2 to "425a683931415926535974f5adf70000044000c0000008200030802a6945ac38bb9229c28483a7ad6fb8",
            LowSpaceFormatKind.TAR_XZ to "fd377a585a000004e6d6b44604c0138008210116000000000000000098c64977e003ff000b5d00006ffdffffa3b77f46320000000c276920976378c300012f800800000043fbfd41b1c467fb020000000004595a",
            LowSpaceFormatKind.GZIP to "1f8b080000000000020303000000000000000000",
            LowSpaceFormatKind.BZIP2 to "425a683917724538509000000000",
            LowSpaceFormatKind.XZ to "fd377a585a000004e6d6b446000000001cdf44211fb6f37d010000000004595a",
            LowSpaceFormatKind.LZ4 to "04224d1860408200000000",
            LowSpaceFormatKind.ZSTD to "28b52ffd2000010000",
            LowSpaceFormatKind.TAR_ZST to "28b52ffd04584d00001000000100fb2b8005cdac85f0",
            LowSpaceFormatKind.TAR_LZ4 to "04224d186440a70e0000001f000100ffffffea50000000000000000000e8cca6d2"
        )

        fun trailer(kind: LowSpaceFormatKind): ByteArray? =
            empty[kind]?.chunked(2)?.map { it.toInt(16).toByte() }?.toByteArray()

        fun hasTarRestarts(kind: LowSpaceFormatKind): Boolean = when (kind) {
            LowSpaceFormatKind.TAR_GZ, LowSpaceFormatKind.TAR_BZ2,
            LowSpaceFormatKind.TAR_XZ, LowSpaceFormatKind.TAR_ZST, LowSpaceFormatKind.TAR_LZ4 -> true
            else -> false
        }

        internal const val MAX_PROJECTION_CARRY = 4096
        private const val TAR_END_BYTES = 1024
        // A bounded label plus two zero blocks and gzip framing. No large
        // replacement allocation or decoding of arbitrary journal payloads.
        internal val maxLabelTrailer = LowSpaceTarFormat.MAX_LABEL_PREFIX.toInt() + TAR_END_BYTES + 128

        private fun labeledGzipTrailer(label: ByteArray): ByteArray = ByteArrayOutputStream().apply {
            GZIPOutputStream(this).use { gzip -> gzip.write(label); gzip.write(ByteArray(TAR_END_BYTES)) }
        }.toByteArray()

        /** Older journals require the exact static empty marker. A new
         * gzip/TAR marker may instead carry one bounded original label and
         * exactly two zero blocks. The native decoder verifies frame extent
         * and checksums; the normal TAR parser proves no remaining members.
         * Never accept other decoded metadata or a deletion request. */
        fun verifiedRemainderLabel(kind: LowSpaceFormatKind, marker: ByteArray,
                                   deleteEmpty: Boolean, limits: LowSpaceLimits,
                                   isCancelled: () -> Boolean = { false }): ByteArray {
            val plain = trailer(kind)
            if (plain != null && marker.contentEquals(plain)) return byteArrayOf()
            fun reject(): Nothing = throw LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT,
                "Invalid compressed TAR metadata-only remainder")
            if (kind != LowSpaceFormatKind.TAR_GZ || deleteEmpty || marker.size > maxLabelTrailer) reject()
            val decoded = ByteArrayOutputStream()
            val source = object : RandomAccessSource {
                override val length = marker.size.toLong()
                override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
                    marker.copyInto(buffer, dstOffset, offset.toInt(), offset.toInt() + count)
                }
                override fun close() = Unit
            }
            decode(kind, source, limits, isCancelled) { bytes, at, count ->
                if (count > LowSpaceTarFormat.MAX_LABEL_PREFIX + TAR_END_BYTES - decoded.size()) reject()
                decoded.write(bytes, at, count)
            }.close()
            val bytes = decoded.toByteArray()
            val unpacked = object : RandomAccessSource {
                override val length = bytes.size.toLong()
                override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
                    bytes.copyInto(buffer, dstOffset, offset.toInt(), offset.toInt() + count)
                }
                override fun close() = Unit
            }
            val layout = LowSpaceTarFormat.parse(unpacked, limits.copy(maxEntries = 0), allowEmptyLabel = true)
            val label = layout.tarLabelPrefix
            if (label.isEmpty() || layout.entries.isNotEmpty() || bytes.size != label.size + TAR_END_BYTES) reject()
            return label
        }

        fun open(
            kind: LowSpaceFormatKind,
            source: RandomAccessSource,
            limits: LowSpaceLimits,
            isCancelled: () -> Boolean = { false }
        ): MoltFrame {
            if (kind.standaloneFrame) {
                return decode(kind, source, limits, isCancelled)
            }
            // Use the same exact TAR header/path parser as uncompressed TAR.
            // Digests are taken directly from the bounded forward-only stream.
            val bounded = limits.copy(maxEntries = minOf(limits.maxEntries, LowSpaceZipJournal.MAX_ATOMIC_OUTPUTS.toLong()))
            val hashes = HashMap<String, String>()
            val journalBudget = LowSpaceZipJournal.AtomicOutputBudget()
            val buffer = ByteArray(64 * 1024)
            try {
                MoltTarInput.open(kind, source, limits, limits.maxTotalBytes, isCancelled).use { input ->
                    val layout = LowSpaceTarFormat.parse(input, bounded) { member ->
                        journalBudget.add(member.relativePath)
                        if (!member.isDirectory) {
                            val digest = sha256Digest()
                            if (member.tarSparse != null) {
                                LowSpaceTarFormat.streamSparse(input, member, buffer, {
                                    if (isCancelled()) throw LowSpaceException(LowSpaceFailure.CANCELLED, "Sparse TAR scan paused")
                                }, digest::update)
                            } else {
                                var offset = 0L
                                while (offset < member.size) {
                                    val count = minOf(buffer.size.toLong(), member.size - offset).toInt()
                                    input.readFully(member.dataOffset + offset, buffer, 0, count)
                                    digest.update(buffer, 0, count)
                                    offset += count
                                }
                            }
                            hashes[member.relativePath] = digest.digest().toHex()
                        }
                    }
                    input.finish().use { proof ->
                        if (layout.archiveSize != proof.length) throw LowSpaceException(
                            LowSpaceFailure.VERIFY_FAILED, "Decoded TAR size mismatch"
                        )
                        val label = layout.tarLabelPrefix
                        val remainder = if (label.isNotEmpty()) {
                            if (kind != LowSpaceFormatKind.TAR_GZ) throw LowSpaceException(
                                LowSpaceFailure.UNSUPPORTED_METHOD, "Compressed TAR volume label profile")
                            labeledGzipTrailer(label).also {
                                if (it.size >= source.length) throw LowSpaceException(
                                    LowSpaceFailure.INSUFFICIENT_SPACE, "Compressed label-only remainder cannot shrink")
                                if (!verifiedRemainderLabel(kind, it, false, limits, isCancelled).contentEquals(label))
                                    throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "Compressed TAR label changed")
                            }
                        } else null
                        // Single compressed streams may have a usable block
                        // boundary. Accept only independently decoded,
                        // byte-exact projected TAR prefixes; never marker scans alone.
                        val candidates = when {
                            proof.frameRestarts.size != 1 -> emptyList()
                            kind == LowSpaceFormatKind.TAR_GZ -> MoltGzipProjection.probe(source, layout, proof.length, isCancelled)
                            kind == LowSpaceFormatKind.TAR_BZ2 -> MoltBzipProjection.probe(source, layout, proof.length, limits, isCancelled)
                            kind == LowSpaceFormatKind.TAR_XZ -> MoltXzProjection.probe(source, layout, proof, limits, isCancelled)
                            kind == LowSpaceFormatKind.TAR_ZST -> MoltZstdProjection.probe(source, layout, proof.length, limits, isCancelled)
                            else -> emptyList()
                        }
                        val projections = verifyProjections(kind, source, limits, isCancelled, proof, candidates)
                        // A suffix cut replays the retained frame on each subsequent
                        // transaction. Bound the additional profiles cumulatively.
                        val admit = kind == LowSpaceFormatKind.TAR_GZ ||
                            MoltPartialJournal.withinWork(source.length, proof.length, proof.frameRestarts.size)
                        return MoltFrame(
                            proof.length, proof.packedDigest, proof.decodedDigest, layout, hashes, remainder,
                            if (admit) proof.frameRestarts else emptyList(), projections, trailer(kind)
                        )
                    }
                }
            } finally {
                buffer.fill(0)
            }
        }

        /** Prove the *actual* final projection against the original TAR prefix
         * including padding and metadata. A packed block header by itself
         * neither determines a decoded offset nor authorizes retirement. */
        private fun verifyProjections(kind: LowSpaceFormatKind, source: RandomAccessSource,
            limits: LowSpaceLimits, isCancelled: () -> Boolean, proof: MoltFrame,
            candidates: List<Projection>): List<Projection> {
            if (candidates.isEmpty()) return emptyList()
            val digest = candidates.map { sha256Digest() }
            val crc = candidates.map { if (it.carry > 0 && kind == LowSpaceFormatKind.TAR_GZ) CRC32() else null }
            val carry = candidates.map { ByteArray(it.carry) }
            var offset = 0L
            decode(kind, source, limits, isCancelled) { bytes, at, count ->
                candidates.forEachIndexed { i, c ->
                    val stop = c.decoded + c.carry
                    val n = (stop - offset).coerceIn(0L, count.toLong()).toInt()
                    if (n > 0) {
                        digest[i].update(bytes, at, n)
                        crc[i]?.update(bytes, at, n)
                    }
                    val lo = maxOf(offset, c.decoded)
                    val hi = minOf(offset + count, stop)
                    if (hi > lo) bytes.copyInto(carry[i], (lo - c.decoded).toInt(),
                        at + (lo - offset).toInt(), at + (hi - offset).toInt())
                }
                offset += count
            }.use(proof::verifyReplay)
            val eof = ByteArray(TAR_END_BYTES)
            return candidates.mapIndexedNotNull { i, c ->
                if (offset < c.decoded + c.carry) return@mapIndexedNotNull null
                val expected = digest[i].apply { update(eof) }.digest().toHex()
                if (c.carry == 0 && c.digest.isNotEmpty()) return@mapIndexedNotNull c.takeIf { it.digest == expected }
                val targetLength = c.decoded + c.carry + TAR_END_BYTES
                val marker = when (kind) {
                    LowSpaceFormatKind.TAR_GZ -> MoltGzipProjection.carriedMarker(c.marker, carry[i],
                        checkNotNull(crc[i]).apply { update(eof) }.value, targetLength)
                    LowSpaceFormatKind.TAR_ZST -> MoltZstdProjection.marker(carry[i], c.zstdChecksum)
                    LowSpaceFormatKind.TAR_BZ2 -> MoltBzipProjection.carriedMarker(c.marker, carry[i]) ?: return@mapIndexedNotNull null
                    else -> error("Unexpected carried projection")
                }
                val view = LowSpaceZipEngine.TrailerView(source, c.packed, marker, c.packed + marker.size, c.prefix)
                try {
                    decode(kind, view, limits.copy(maxTotalBytes = minOf(limits.maxTotalBytes, targetLength)), isCancelled).use {
                        if (it.length == targetLength && it.decodedDigest == expected)
                            c.copy(decoded = c.decoded + c.carry, digest = expected, marker = marker, carry = 0)
                        else null
                    }
                } catch (e: LowSpaceException) {
                    // A flush-like byte sequence found in DEFLATE data can
                    // yield a divergent history and CRC. Refuse this optional
                    // cut, not the separately verified original archive.
                    if (e.failure == LowSpaceFailure.RATIO_LIMIT_EXCEEDED ||
                        e.failure == LowSpaceFailure.VERIFY_FAILED) null else throw e
                }
            }
        }

        /** Full native validation, with optional provisional streaming consumer. */
        fun decode(
            kind: LowSpaceFormatKind,
            source: RandomAccessSource,
            limits: LowSpaceLimits,
            isCancelled: () -> Boolean = { false },
            consume: ((ByteArray, Int, Int) -> Unit)? = null
        ): MoltFrame {
            val codec = when (kind) {
                LowSpaceFormatKind.TAR_GZ, LowSpaceFormatKind.GZIP -> 1
                LowSpaceFormatKind.TAR_BZ2, LowSpaceFormatKind.BZIP2 -> 2
                LowSpaceFormatKind.TAR_XZ, LowSpaceFormatKind.XZ -> 3
                LowSpaceFormatKind.TAR_ZST, LowSpaceFormatKind.ZSTD -> 4
                LowSpaceFormatKind.TAR_LZ4, LowSpaceFormatKind.LZ4 -> 5
                else -> error("Expected compressed stream")
            }
            val packedSize = source.length
            if (!RustBridge.isLoaded() || packedSize <= 0L) {
                throw LowSpaceException(LowSpaceFailure.UNSUPPORTED_METHOD, "Compressed stream decoder unavailable")
            }
            val emptyFrame = checkNotNull(trailer(kind))
            if (packedSize == emptyFrame.size.toLong() &&
                LowSpaceZipFormat.readBytes(source, 0L, emptyFrame.size).contentEquals(emptyFrame)
            ) throw LowSpaceException(LowSpaceFailure.EMPTY, "Empty stream")
            if (packedSize <= emptyFrame.size) {
                throw LowSpaceException(LowSpaceFailure.BAD_FORMAT, "Compressed stream cannot shrink")
            }

            val maxDecoded = if (kind.standaloneFrame) minOf(limits.maxEntryBytes, limits.maxTotalBytes)
                else limits.maxTotalBytes
            var length = 0L
            var position = 0L
            val packedHash = sha256Digest()
            val decodedHash = sha256Digest()
            fun checkCancelled() {
                if (isCancelled()) throw LowSpaceException(LowSpaceFailure.CANCELLED, "Compressed stream paused")
            }
            val readError = java.util.concurrent.atomic.AtomicReference<Throwable?>()
            val input = object : InputStream() {
                override fun read(): Int {
                    val one = ByteArray(1)
                    return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 255
                }
                override fun read(buffer: ByteArray, offset: Int, count: Int): Int {
                    return try {
                        checkCancelled()
                        if (count == 0) return 0
                        if (position == packedSize) return -1
                        val size = minOf(count.toLong(), packedSize - position).toInt()
                        source.readFully(position, buffer, offset, size)
                        packedHash.update(buffer, offset, size)
                        position += size
                        size
                    } catch (t: Throwable) {
                        readError.compareAndSet(null, t)
                        -1
                    }
                }
            }
            val output = object : OutputStream() {
                override fun write(value: Int) = write(byteArrayOf(value.toByte()), 0, 1)
                override fun write(buffer: ByteArray, offset: Int, count: Int) {
                    checkCancelled()
                    if (count > maxDecoded - length) {
                        throw LowSpaceException(LowSpaceFailure.RATIO_LIMIT_EXCEEDED, "Compressed stream exceeds decoded size limit")
                    }
                    val newLength = length + count
                    LowSpaceZipFormat.checkCompressionRatio(kind.name, packedSize, newLength, limits)
                    decodedHash.update(buffer, offset, count)
                    consume?.invoke(buffer, offset, count)
                    length = newLength
                }
            }
            // The native frame decoder verifies each codec and exact
            // consumed byte boundaries. Only return restart evidence after the
            // complete stream and the bounded index have been verified.
            val restartIndex = if (hasTarRestarts(kind) || kind.standaloneFrame) LongArray(1 + 4096 * 2) else null
            val valid = if (restartIndex == null) RustBridge.lowspaceStreamFrame(input, output, codec)
                else RustBridge.lowspaceStreamFrameRestarts(input, output, codec, restartIndex)
            readError.get()?.let { throw it }
            checkCancelled()
            if (source.length != packedSize) {
                throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Compressed stream length changed")
            }
            if (!valid || position != packedSize) {
                throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "Invalid or incomplete compressed stream")
            }
            val count = restartIndex?.get(0) ?: 0L
            if (count !in 0L..4096L) throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "Invalid frame restart index")
            val restarts = (0 until count.toInt()).map { i ->
                val index = checkNotNull(restartIndex)
                FrameRestart(index[1 + i * 2], index[2 + i * 2])
            }
            if (restarts.isNotEmpty() &&
                (restarts.first() != FrameRestart(0, 0) ||
                    restarts.any { it.packedOffset !in 0 until packedSize || it.decodedOffset !in 0..length } ||
                    restarts.zipWithNext().any { (a, b) -> a.packedOffset >= b.packedOffset || a.decodedOffset > b.decodedOffset }))
                throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "Invalid frame restart geometry")
            return MoltFrame(length, packedHash.digest().toHex(), decodedHash.digest().toHex(), frameRestarts = restarts)
        }
    }
}
