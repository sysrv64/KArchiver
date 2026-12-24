package com.kerneldroid.karchiver.data.lowspace

import com.kerneldroid.karchiver.data.RustBridge
import java.util.zip.CRC32

/** RAR 4.x with independent Store or RAR 2.9 members. Only accept layouts whose ENDARC
 * can move without invalidating a volume checksum or an auxiliary block. */
internal object LowSpaceRarFormat {
    private const val MAX_CODEC_BYTES = 8L * 1024 * 1024
    private val marker = byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1a, 7, 0)
    val endHeader get() = byteArrayOf(0xc4.toByte(), 0x3d, 0x7b, 0, 0x40, 7, 0)
    const val PREFIX_SIZE = 20L

    private fun ByteArray.u8(at: Int) = this[at].toInt() and 255
    private fun ByteArray.u16(at: Int) = u8(at) or (u8(at + 1) shl 8)
    private fun ByteArray.u32(at: Int) = u16(at).toLong() or (u16(at + 2).toLong() shl 16)

    private fun invalid(detail: String): Nothing = throw LowSpaceException(LowSpaceFailure.BAD_FORMAT, detail)
    private fun unsupported(): Nothing = throw LowSpaceException(
        LowSpaceFailure.UNSUPPORTED_METHOD, "Molt requires a single RAR 4 archive with supported independent regular files"
    )

    private fun header(source: RandomAccessSource, offset: Long): ByteArray {
        val remaining = source.length - offset
        if (remaining < 7) invalid("Missing RAR header")
        val size = LowSpaceZipFormat.readBytes(source, offset, 7).u16(5)
        if (size < 7 || size > remaining) invalid("Invalid RAR header length")
        val bytes = LowSpaceZipFormat.readBytes(source, offset, size)
        val crc = CRC32().apply { update(bytes, 2, size - 2) }.value
        if (bytes.u16(5) != size || bytes.u16(0) != (crc.toInt() and 0xffff)) invalid("RAR header CRC mismatch")
        return bytes
    }

    fun decode(source: RandomAccessSource, entry: StoredMember): ByteArray {
        val count = (entry.memberEndOffset - entry.dataOffset).toInt()
        val packed = LowSpaceZipFormat.readBytes(source, entry.dataOffset, count)
        return RustBridge.lowspaceDecodeRar29(packed, entry.size.toInt(), checkNotNull(entry.crc32))
            ?.takeIf { it.size.toLong() == entry.size }
            ?: throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "RAR decode failed: ${entry.relativePath}")
    }

    fun parse(source: RandomAccessSource, limits: LowSpaceLimits): StoredArchive {
        if (LowSpaceRar5.matches(source)) return LowSpaceRar5.parse(source, limits)
        val length = source.length
        if (length < PREFIX_SIZE || !LowSpaceZipFormat.readBytes(source, 0, 7).contentEquals(marker)) unsupported()
        val main = header(source, 7)
        if (main.size != 13 || main.u8(2) != 0x73 || main.u16(3) != 0) unsupported()
        val entries = ArrayList<StoredMember>()
        val names = HashSet<String>()
        var offset = PREFIX_SIZE
        var total = 0L
        while (true) {
            val block = header(source, offset)
            val data = offset + block.size
            if (block.contentEquals(endHeader)) {
                if (data != length) invalid("Trailing RAR data")
                break
            }
            if (block.u8(2) != 0x74 || block.size < 33) unsupported()
            val flags = block.u16(3)
            // LONG_BLOCK and dictionary bits only. Directory, split, solid, encrypted,
            // large and extended-name headers require different decoding or recovery.
            if ((flags and 0xff1f) != 0x8000 || (flags and 0xe0) == 0xe0) unsupported()
            val attrs = block.u32(28).toInt()
            when (block.u8(15)) {
                0, 1, 2 -> if ((attrs and 0x418) != 0) unsupported()
                3 -> if ((attrs and 0xf000) != 0x8000) unsupported()
                else -> unsupported()
            }
            val packed = block.u32(7)
            val size = block.u32(11)
            if (packed > length - data) invalid("Truncated RAR payload")
            val compressed = when (block.u8(25)) {
                0x30 -> {
                    if (packed != size) invalid("Invalid stored RAR size")
                    false
                }
                in 0x31..0x35 -> {
                    if (block.u8(24) != 29 || packed !in 1L..MAX_CODEC_BYTES ||
                        size !in 1L..MAX_CODEC_BYTES || !RustBridge.isLoaded()
                    ) unsupported()
                    true
                }
                else -> unsupported()
            }
            if (entries.size >= limits.maxEntries || size > limits.maxEntryBytes || size > limits.maxTotalBytes - total) {
                throw LowSpaceException(LowSpaceFailure.RATIO_LIMIT_EXCEEDED, "RAR exceeds extraction limits")
            }
            if (block.u16(26) != block.size - 32 || (32 until block.size).any { block.u8(it) !in 32..126 }) unsupported()
            val name = String(block, 32, block.size - 32, Charsets.US_ASCII)
            val relative = LowSpaceZipFormat.sanitizeRelativePath(name, false)
                ?: throw LowSpaceException(LowSpaceFailure.UNSAFE_PATH, "Unsafe RAR member")
            if (!names.add(LowSpaceZipFormat.collisionKey(relative))) {
                throw LowSpaceException(LowSpaceFailure.DUPLICATE_PATH, "Duplicate RAR member")
            }
            if (compressed) LowSpaceZipFormat.checkCompressionRatio(relative, packed, size, limits)
            entries += StoredMember(relative, false, offset, data, size, data + packed, block.u32(16), compressed)
            total += size
            offset = data + packed
        }
        if (entries.isEmpty()) throw LowSpaceException(LowSpaceFailure.EMPTY, "Empty RAR")
        return StoredArchive(entries, length)
    }
}
