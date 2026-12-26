package com.kerneldroid.karchiver.data.lowspace

import com.kerneldroid.karchiver.data.RustBridge

import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream

/** A compressed stream is one indivisible cut. The first pass proves its
 * exact decoded length and digests without writing a spool. Extraction can
 * replay into ordinary length-bounded, crash-reclaimable file staging. */
internal class MoltFrame private constructor(
    val length: Long,
    val packedDigest: String,
    val decodedDigest: String,
    val tarLayout: StoredArchive? = null,
    private val memberDigests: Map<String, String> = emptyMap()
) : Closeable {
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
                        return MoltFrame(
                            proof.length, proof.packedDigest, proof.decodedDigest, layout, hashes
                        )
                    }
                }
            } finally {
                buffer.fill(0)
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
            val input = object : InputStream() {
                override fun read(): Int {
                    val one = ByteArray(1)
                    return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 255
                }
                override fun read(buffer: ByteArray, offset: Int, count: Int): Int {
                    checkCancelled()
                    if (count == 0) return 0
                    if (position == packedSize) return -1
                    val size = minOf(count.toLong(), packedSize - position).toInt()
                    source.readFully(position, buffer, offset, size)
                    packedHash.update(buffer, offset, size)
                    position += size
                    return size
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
            val valid = RustBridge.lowspaceStreamFrame(input, output, codec)
            checkCancelled()
            if (source.length != packedSize) {
                throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Compressed stream length changed")
            }
            if (!valid || position != packedSize) {
                throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "Invalid or incomplete compressed stream")
            }
            return MoltFrame(length, packedHash.digest().toHex(), decodedHash.digest().toHex())
        }
    }
}
