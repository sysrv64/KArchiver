package com.kerneldroid.karchiver.data.lowspace

import com.kerneldroid.karchiver.data.RustBridge
import java.util.TreeMap

/**
 * Keep complete BZIP2 blocks of a single TAR stream, including the high
 * bits of a shared boundary byte. Append one small block for the remaining
 * TAR record bytes and EOF; write the combined CRC and canonical zero padding.
 * A wire marker is only a candidate. The decoder verifies the candidate
 * prefix, and MoltFrame compares every decoded byte with the original TAR.
 */
internal object MoltBzipProjection {
    private const val BLOCK = 0x314159265359L
    private const val END = 0x177245385090L
    private const val MASK48 = 0xffffffffffffL
    private const val MAX_SOURCE = 128L * 1024 * 1024
    private const val MAX_WORK = 512L * 1024 * 1024
    private const val MAX_BLOCKS = 4096
    // Reserve space for RLE1's worst expansion (a run of 4 -> 5),
    // the EOF records and the compressor's end-of-block margin.
    private const val MAX_CARRY = 9 * 80_000 - 2048
    private const val MAX_CARRIES = 4 * 1024 * 1024
    const val MARKER_LIMIT = 768 * 1024

    private data class Point(val bit: Long, val crcBefore: Int, val first: Int)
    private val shifts = IntArray(256) { -1 }.also { table ->
        for (shift in 0..7) table[((BLOCK shl shift ushr 8) and 255).toInt()] = shift
    }

    private fun bits(data: ByteArray, from: Int, count: Int): Long {
        var pos = from
        val end = from + count
        var value = 0L
        while (pos < end) {
            val n = minOf(end - pos, 8 - (pos and 7))
            val byte = data[pos ushr 3].toInt() and 255
            value = (value shl n) or ((byte ushr (8 - (pos and 7) - n)) and ((1 shl n) - 1)).toLong()
            pos += n
        }
        return value
    }

    /** An end marker must end in the last byte with at most seven zero pad bits. */
    private fun endBit(data: ByteArray): Int? {
        for (pad in 0..7) {
            val at = data.size * 8 - 80 - pad
            if (at < 0) break
            if (bits(data, at, 48) == END && bits(data, at + 80, pad) == 0L) return at
        }
        return null
    }

    private fun startBit(marker: ByteArray): Int? = (0..7).firstOrNull { bits(marker, it, 48) == BLOCK }

    fun validMarker(marker: ByteArray): Boolean {
        if (marker.size !in 21..MARKER_LIMIT) return false
        val start = startBit(marker) ?: return false
        val end = endBit(marker) ?: return false
        return end > start + 80
    }

    /** Splice only the block body of the independent one-block encoder output.
     * The bounded payload fits the original stream's block size. */
    private fun marker(first: Int, keptBits: Int, before: Int, frame: ByteArray): ByteArray? {
        if (frame.size !in 24..MARKER_LIMIT || bits(frame, 32, 48) != BLOCK) return null
        val eos = endBit(frame) ?: return null
        val blockCrc = bits(frame, 80, 32).toInt()
        if (eos <= 112 || bits(frame, eos + 48, 32).toInt() != blockCrc) return null
        val length = keptBits + eos - 32 + 80
        val out = ByteArray((length + 7) / 8)
        if (out.size > MARKER_LIMIT) return null
        var pos = 0
        fun put(value: Long, nBits: Int) {
            var left = nBits
            while (left > 0) {
                val n = minOf(left, 8 - (pos and 7))
                left -= n
                val part = ((value ushr left).toInt() and ((1 shl n) - 1)) shl (8 - (pos and 7) - n)
                val i = pos ushr 3
                out[i] = (out[i].toInt() or part).toByte()
                pos += n
            }
        }
        put((first ushr (8 - keptBits)).toLong(), keptBits)
        var at = 32
        while (at < eos) {
            val n = minOf(8, eos - at)
            put(bits(frame, at, n), n)
            at += n
        }
        put(END, 48)
        put((Integer.rotateLeft(before, 1) xor blockCrc).toLong(), 32)
        return out
    }

    fun carriedMarker(initial: ByteArray, carry: ByteArray): ByteArray? {
        if (carry.size !in 1..MAX_CARRY || !validMarker(initial)) return null
        val start = startBit(initial) ?: return null
        val eos = endBit(initial) ?: return null
        val before = Integer.rotateRight(bits(initial, eos + 48, 32).toInt() xor
            bits(initial, start + 48, 32).toInt(), 1)
        val encoded = try { RustBridge.lowspaceBzipCarry(carry) }
            catch (_: UnsatisfiedLinkError) { null } ?: return null
        return marker(initial[0].toInt() and 255, start, before, encoded)
    }

    private fun points(source: RandomAccessSource, cancelled: () -> Boolean): List<Point> {
        val size = source.length
        val header = LowSpaceZipFormat.readBytes(source, 0, 4)
        if (bits(header, 0, 24) != 0x425a68L || header[3].toInt() !in 49..57) return emptyList()
        val tail = LowSpaceZipFormat.readBytes(source, size - 11, 11)
        val terminal = endBit(tail) ?: return emptyList()
        val last = (size - 11) * 8 + terminal
        val crc = bits(tail, terminal + 48, 32).toInt()
        val points = ArrayList<Point>()
        val buf = ByteArray(64 * 1024)
        var word = 0L
        var offset = 0L
        var combined = 0
        while (offset < size) {
            if (cancelled()) throw LowSpaceException(LowSpaceFailure.CANCELLED, "Bzip2 projection paused")
            val n = minOf(buf.size.toLong(), size - offset).toInt()
            source.readFully(offset, buf, 0, n)
            for (i in 0 until n) {
                word = (word shl 8) or (buf[i].toLong() and 255)
                val shift = shifts[(word ushr 8).toInt() and 255]
                if (shift < 0 || ((word ushr shift) and MASK48) != BLOCK) continue
                val bit = (offset + i + 1) * 8 - shift - 48
                if (bit < 32 || bit + 80 >= last) continue
                if (points.size == MAX_BLOCKS || (points.isEmpty() && bit != 32L)) return emptyList()
                val start = bit / 8
                val skip = (bit % 8).toInt()
                val bytes = LowSpaceZipFormat.readBytes(source, start, (skip + 80 + 7) / 8)
                points += Point(bit, combined, bytes[0].toInt() and 255)
                combined = Integer.rotateLeft(combined, 1) xor bits(bytes, skip + 48, 32).toInt()
            }
            offset += n
        }
        return if (points.size >= 2 && combined == crc) points.drop(1) else emptyList()
    }

    fun probe(source: RandomAccessSource, layout: StoredArchive, decodedLength: Long,
              limits: LowSpaceLimits, cancelled: () -> Boolean): List<MoltFrame.Projection> {
        val size = source.length
        if (size !in 32L..MAX_SOURCE || decodedLength !in 1024L..MAX_WORK ||
            layout.tarLabelPrefix.isNotEmpty() || layout.entries.size < 2) return emptyList()
        val level = LowSpaceZipFormat.readBytes(source, 3, 1)[0].toInt() - 48
        if (level !in 1..9) return emptyList()
        val maxCarry = level * 80_000 - 2048
        // Charge a full decode, original prefix hash and carried-marker
        // verification per probe, and bound all simultaneous carry buffers.
        val slots = minOf(24L, MAX_WORK / (3 * (size + decodedLength)),
            (MAX_CARRIES / maxCarry).toLong()).toInt()
        if (slots == 0) return emptyList()
        val found = points(source, cancelled)
        if (found.isEmpty()) return emptyList()
        // A resumed operation re-opens the successively shorter source.
        // Replacing its suffix by one block never increases the block count;
        // every commit also removes a member. Across the entire run this
        // bounds the optional projection work to 128 * MAX_WORK (64 GiB).
        if (minOf(found.size, layout.entries.size - 1) > 128) return emptyList()
        // Sample by original block ordinal with a power-of-two stride.
        // After a cut the old prefix's ordinals stay put, there are fewer
        // blocks and more work slots. An earlier point used by the estimate
        // is therefore still sampled when the engine re-opens the remainder.
        var stride = 1
        while (found.size / stride > slots) stride *= 2
        val positions = TreeMap<Long, Int>()
        layout.entries.forEachIndexed { i, m ->
            if (positions.put(m.memberStartOffset, i) != null) return emptyList()
        }
        val empty = checkNotNull(MoltFrame.trailer(LowSpaceFormatKind.TAR_BZ2))
        val projections = ArrayList<MoltFrame.Projection>()
        for (ordinal in stride..found.size step stride) {
            val p = found[ordinal - 1]
            val boundary = p.bit / 8
            val marker = marker(p.first, (p.bit % 8).toInt(), p.crcBefore, empty) ?: continue
            val projected = boundary + marker.size
            if (projected >= size || projected <= empty.size) continue
            val view = LowSpaceZipEngine.TrailerView(source, boundary, marker, projected)
            try {
                MoltFrame.decode(LowSpaceFormatKind.TAR_BZ2, view,
                    limits.copy(maxTotalBytes = minOf(limits.maxTotalBytes, decodedLength + 1024)), cancelled).use {
                    val decoded = it.length - 1024
                    val next = positions.ceilingEntry(decoded)
                    if (decoded < 0 || next == null || next.value == 0) return@use
                    val extra = next.key - decoded
                    if (extra in 0L..maxCarry.toLong()) {
                        projections += MoltFrame.Projection(next.value, boundary, decoded,
                            it.decodedDigest, marker, extra.toInt())
                    }
                }
            } catch (e: LowSpaceException) {
                if (e.failure != LowSpaceFailure.VERIFY_FAILED &&
                    e.failure != LowSpaceFailure.RATIO_LIMIT_EXCEEDED) throw e
            }
        }
        return projections
    }
}
