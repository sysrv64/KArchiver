package com.kerneldroid.karchiver.data.lowspace

/**
 * A block need not be independently decompressible: its complete history
 * remains in the immutable prefix. For a single streaming RFC 8878 frame
 * with no size, dictionary or content checksum, append one final RLE block
 * encoding the TAR EOF. Never infer a decoded boundary from a packed size.
 */
internal object MoltZstdProjection {
    // Last_Block=1, Block_Type=RLE, Block_Size=1024, repeated byte=0.
    val endBlock get() = byteArrayOf(3, 32, 0, 0)
    private const val MAX_CARRY = MoltFrame.MAX_PROJECTION_CARRY
    val markerLimit get() = MAX_CARRY + 7
    fun validMarker(bytes: ByteArray): Boolean {
        if (bytes.contentEquals(endBlock)) return true
        val n = bytes.size - 7
        if (n !in 1..MAX_CARRY || bytes[0] != (n shl 3).toByte() ||
            bytes[1] != (n ushr 5).toByte() || bytes[2] != 0.toByte()) return false
        return endBlock.indices.all { bytes[3 + n + it] == endBlock[it] }
    }
    fun marker(carry: ByteArray): ByteArray {
        require(carry.size in 1..MAX_CARRY)
        // A non-final raw block holding only the last retained TAR bytes,
        // followed by the canonical final RLE block.
        return byteArrayOf((carry.size shl 3).toByte(), (carry.size ushr 5).toByte(), 0) + carry + endBlock
    }
    private const val MAX_BLOCKS = 32
    private const val MAX_WORK = 256L * 1024 * 1024

    fun probe(source: RandomAccessSource, layout: StoredArchive, decodedLength: Long,
              limits: LowSpaceLimits, cancelled: () -> Boolean): List<MoltFrame.Projection> {
        val size = source.length
        if (layout.tarLabelPrefix.isNotEmpty() || layout.entries.size < 2 ||
            size !in 10L..MAX_WORK || decodedLength !in 1024L..MAX_WORK) return emptyList()
        val header = LowSpaceZipFormat.readBytes(source, 0, 5)
        if (!header.contentEquals(byteArrayOf(0x28, 0xb5.toByte(), 0x2f, 0xfd.toByte(), 0))) return emptyList()
        val ends = ArrayList<Long>()
        var start = 6L // Fixed magic, descriptor and one window byte.
        var work = 0L
        while (true) {
            if (cancelled()) throw LowSpaceException(LowSpaceFailure.CANCELLED, "Zstandard projection paused")
            if (start > size - 3) return emptyList()
            val bytes = LowSpaceZipFormat.readBytes(source, start, 3)
            val block = (bytes[0].toInt() and 255) or ((bytes[1].toInt() and 255) shl 8) or
                ((bytes[2].toInt() and 255) shl 16)
            val type = (block ushr 1) and 3
            val length = block ushr 3
            if (type == 3 || length > 128 * 1024) return emptyList()
            start += 3 + if (type == 1) 1 else length
            if (start > size) return emptyList()
            if (block and 1 != 0) {
                if (start != size) return emptyList()
                break
            }
            // The complete native decoder first proved the source frame. Cap
            // subsequent projection reads and worst-case decoded work together.
            work += 2 * (start + decodedLength + MAX_CARRY + 1024)
            if (ends.size == MAX_BLOCKS || work > MAX_WORK) return emptyList()
            if (start + endBlock.size < size) ends.add(start)
        }
        val starts = java.util.TreeMap<Long, Int>()
        layout.entries.forEachIndexed { i, e -> starts[e.memberStartOffset] = i }
        if (starts.size != layout.entries.size) return emptyList()
        val marker = endBlock
        return ends.mapNotNull { boundary ->
            val view = LowSpaceZipEngine.TrailerView(source, boundary, marker, boundary + marker.size)
            if (view.length <= checkNotNull(MoltFrame.trailer(LowSpaceFormatKind.TAR_ZST)).size) return@mapNotNull null
            try {
                MoltFrame.decode(LowSpaceFormatKind.TAR_ZST, view,
                    limits.copy(maxTotalBytes = minOf(limits.maxTotalBytes, decodedLength + 1024)), cancelled).use { decoded ->
                    val n = decoded.length - 1024
                    if (n < 0) return@mapNotNull null
                    val next = starts.ceilingEntry(n) ?: return@mapNotNull null
                    val carry = next.key - n
                    if (next.value == 0 || carry !in 0L..MAX_CARRY.toLong() ||
                        (carry > 0 && boundary + 7 + carry >= size)) null
                    else MoltFrame.Projection(next.value, boundary, n, decoded.decodedDigest, marker, carry.toInt())
                }
            } catch (e: LowSpaceException) {
                // A candidate is optional. A valid original can still exceed a
                // ratio limit after replacement. Never suppress cancellation.
                if (e.failure == LowSpaceFailure.RATIO_LIMIT_EXCEEDED) null else throw e
            }
        }
    }
}
