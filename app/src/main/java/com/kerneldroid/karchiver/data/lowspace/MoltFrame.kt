package com.kerneldroid.karchiver.data.lowspace

import com.kerneldroid.karchiver.data.RustBridge

/** A single compressed stream has no safe intermediate cut. Keep one bounded decoded
 * frame until all its outputs have been published and verified. */
internal class MoltFrame private constructor(
    private val bytes: ByteArray,
    val packedDigest: String
) : RandomAccessSource {
    override val length = bytes.size.toLong()

    override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
        if (offset < 0 || offset > length - count || count < 0) throw java.io.EOFException()
        bytes.copyInto(buffer, dstOffset, offset.toInt(), offset.toInt() + count)
    }

    override fun close() = bytes.fill(0)

    companion object {
        private const val MAX_BYTES = 8L * 1024 * 1024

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

        fun open(kind: LowSpaceFormatKind, source: RandomAccessSource, limits: LowSpaceLimits): MoltFrame {
            val codec = when (kind) {
                LowSpaceFormatKind.TAR_GZ, LowSpaceFormatKind.GZIP -> 1
                LowSpaceFormatKind.TAR_BZ2, LowSpaceFormatKind.BZIP2 -> 2
                LowSpaceFormatKind.TAR_XZ, LowSpaceFormatKind.XZ -> 3
                LowSpaceFormatKind.TAR_ZST, LowSpaceFormatKind.ZSTD -> 4
                LowSpaceFormatKind.TAR_LZ4, LowSpaceFormatKind.LZ4 -> 5
                else -> error("Expected compressed stream")
            }
            val packedSize = source.length
            if (!RustBridge.isLoaded() || packedSize !in 1L..MAX_BYTES) {
                throw LowSpaceException(LowSpaceFailure.UNSUPPORTED_METHOD, "Unsupported compressed stream frame")
            }
            val packed = LowSpaceZipFormat.readBytes(source, 0L, packedSize.toInt())
            if (source.length != packedSize) {
                throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Compressed stream length changed")
            }
            val emptyFrame = checkNotNull(trailer(kind))
            if (packed.contentEquals(emptyFrame)) throw LowSpaceException(LowSpaceFailure.EMPTY, "Empty stream")
            if (packed.size <= emptyFrame.size) {
                throw LowSpaceException(LowSpaceFailure.BAD_FORMAT, "Compressed stream cannot shrink")
            }
            val bytes = RustBridge.lowspaceDecodeTar(packed, codec)
                ?: throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "Invalid or oversized compressed stream")
            return try {
                LowSpaceZipFormat.checkCompressionRatio(kind.name, packed.size.toLong(), bytes.size.toLong(), limits)
                MoltFrame(bytes, sha256Hex(packed))
            } catch (e: Throwable) {
                bytes.fill(0)
                throw e
            }
        }
    }
}
