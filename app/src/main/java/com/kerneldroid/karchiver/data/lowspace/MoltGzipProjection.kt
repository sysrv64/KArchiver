package com.kerneldroid.karchiver.data.lowspace

import java.util.zip.CRC32
import java.util.zip.DataFormatException
import java.util.zip.Inflater

/**
 * A flush signature only suggests a candidate; it never authorizes a cut.
 * Prove a complete raw DEFLATE projection with exact input consumption, then
 * compare its decoded SHA against the original TAR prefix plus two zero blocks.
 * This permits byte-aligned single-member stream cuts without serializing
 * decoder state, trusting a magic pattern, or changing the retained prefix.
 */
internal object MoltGzipProjection {
    private const val CHUNK = 64 * 1024
    private const val MAX_SOURCE = 128L * 1024 * 1024
    private const val MAX_WORK = 256L * 1024 * 1024
    private const val MAX_CANDIDATES = 16
    private const val MAX_BLOCK_SOURCE = 512L * 1024 * 1024
    private const val MAX_BLOCK_OUTPUT = 1024L * 1024 * 1024
    private const val MAX_BLOCK_PROOF = 1024L * 1024 * 1024
    private const val MAX_BLOCK_REPLAY = 64L * 1024 * 1024 * 1024
    private val eof = ByteArray(1024)
    // RFC 1951 final stored block (aligned), LEN=1024, NLEN=~1024.
    private val finalBlock = byteArrayOf(1, 0, 4, -1, -5) + eof
    val markerSize = finalBlock.size + 8

    private const val MAX_BLOCK_CARRY = 32 * 1024
    val markerLimit get() = markerSize + MAX_BLOCK_CARRY + 1

    private fun markerHeaderSize(bytes: ByteArray): Int {
        for (head in 1..2) {
            val n = bytes.size - head - 12
            if (n !in eof.size..eof.size + MAX_BLOCK_CARRY) continue
            val first = bytes[0].toInt() and 255
            // The highest set bit is BFINAL. Bits below it belong to the
            // original block; BTYPE=00 and alignment padding are zero.
            if (first == 0 || (head == 1 && first >= 64) ||
                (head == 2 && (first < 64 || bytes[1] != 0.toByte()))) continue
            if (bytes[head] == n.toByte() && bytes[head+1] == (n ushr 8).toByte() &&
                bytes[head+2] == n.inv().toByte() && bytes[head+3] == (n.inv() ushr 8).toByte() &&
                (bytes.size - 8 - eof.size until bytes.size - 8).all { bytes[it] == 0.toByte() })
                return head
        }
        return 0
    }

    fun validMarker(bytes: ByteArray): Boolean =
        bytes.size in markerSize..markerLimit && markerHeaderSize(bytes) != 0

    fun carriedMarker(original: ByteArray, carry: ByteArray, crc: Long, length: Long): ByteArray {
        require(carry.size in 1..MAX_BLOCK_CARRY)
        val head = markerHeaderSize(original)
        require(head != 0)
        val n = carry.size + eof.size
        val block = original.copyOf(head) + byteArrayOf(n.toByte(), (n ushr 8).toByte(),
            n.inv().toByte(), (n.inv() ushr 8).toByte())
        return block + carry + eof + ByteArray(8) {
            if (it < 4) (crc ushr (8 * it)).toByte() else (length ushr (8 * (it - 4))).toByte()
        }
    }

    // RFC 1952 §2.3.1. Header metadata stays byte-for-byte in the retained
    // prefix. Limit optional-field scanning; admission still requires the
    // complete native member proof, not merely a syntactically valid header.
    private fun deflateStart(source: RandomAccessSource): Long? {
        val header = LowSpaceZipFormat.readBytes(source, 0, 10)
        val flags = header[3].toInt() and 255
        if (header[0] != 0x1f.toByte() || header[1] != 0x8b.toByte() ||
            header[2] != 8.toByte() || flags and 0xe0 != 0) return null
        if (flags and 0x1e == 0) return 10L
        val extra = LowSpaceZipFormat.readBytes(source, 10L,
            minOf(128L * 1024, source.length - 18L).toInt())
        var pos = 0
        if (flags and 4 != 0) {
            if (extra.size < 2) return null
            pos = 2 + (extra[0].toInt() and 255) + ((extra[1].toInt() and 255) shl 8)
            if (pos > extra.size) return null
        }
        for (flag in intArrayOf(8, 16)) {
            if (flags and flag == 0) continue
            while (pos < extra.size && extra[pos] != 0.toByte()) pos++
            if (pos == extra.size) return null
            pos++
        }
        if (flags and 2 != 0) {
            if (pos + 2 > extra.size) return null
            val crc = CRC32().apply { update(header); update(extra, 0, pos) }.value.toInt()
            if (extra[pos] != crc.toByte() || extra[pos + 1] != (crc ushr 8).toByte()) return null
            pos += 2
        }
        return 10L + pos
    }

    fun probe(source: RandomAccessSource, layout: StoredArchive, decodedLength: Long,
              isCancelled: () -> Boolean): List<MoltFrame.Projection> {
        val historic = flushProbe(source, layout, decodedLength, isCancelled)
        // The historic candidates are retained identically for an old active
        // WAL. Only add new profile cuts for other member boundaries.
        if (source.length !in 20L..MAX_BLOCK_SOURCE || decodedLength > MAX_BLOCK_OUTPUT ||
            layout.tarLabelPrefix.isNotEmpty() || layout.entries.size < 2 ||
            historic.map { it.index }.distinct().size == layout.entries.size - 1) return historic
        val start = deflateStart(source) ?: return historic
        return historic + blockProbe(source, layout, decodedLength, start,
            historic.map { it.index }.toSet(), isCancelled)
    }

    private fun flushProbe(source: RandomAccessSource, layout: StoredArchive, decodedLength: Long,
              isCancelled: () -> Boolean): List<MoltFrame.Projection> {
        val packedSize = source.length
        if (packedSize !in 20L..MAX_SOURCE || decodedLength > MAX_WORK ||
            layout.tarLabelPrefix.isNotEmpty() || layout.entries.size < 2) return emptyList()
        val payloadStart = deflateStart(source) ?: return emptyList()
        fun check() {
            if (isCancelled()) throw LowSpaceException(LowSpaceFailure.CANCELLED, "Gzip projection paused")
        }
        val starts = java.util.TreeMap<Long, Int>()
        layout.entries.forEachIndexed { index, member ->
            if (starts.put(member.memberStartOffset, index) != null) return emptyList()
        }
        val candidates = ArrayList<Long>()
        val input = ByteArray(CHUNK)
        var packed = payloadStart
        var word = 0
        var packedBudget = MAX_WORK
        while (packed < packedSize - 8) {
            check()
            val n = minOf(input.size.toLong(), packedSize - 8 - packed).toInt()
            source.readFully(packed, input, 0, n)
            for (i in 0 until n) {
                word = (word shl 8) or (input[i].toInt() and 255)
                if (word == 0x0000ffff && packed + i + 1 >= payloadStart + 4 &&
                    packed + i + 1 < packedSize - markerSize) {
                    val boundary = packed + i + 1
                    packedBudget -= boundary - payloadStart
                    if (candidates.size == MAX_CANDIDATES || packedBudget < 0) return emptyList()
                    candidates += boundary
                }
            }
            packed += n
        }
        val output = ByteArray(CHUNK)
        var decodedBudget = MAX_WORK
        val results = ArrayList<MoltFrame.Projection>()
        try {
            for (boundary in candidates) {
                check()
                val inflater = Inflater(true)
                val crc = CRC32()
                val digest = sha256Digest()
                var position = payloadStart
                var length = 0L
                var appended = false
                var valid = true
                try {
                    while (!inflater.finished()) {
                        check()
                        if (inflater.needsInput()) {
                            if (position < boundary) {
                                val n = minOf(input.size.toLong(), boundary - position).toInt()
                                source.readFully(position, input, 0, n)
                                inflater.setInput(input, 0, n)
                                position += n
                            } else if (!appended) {
                                inflater.setInput(finalBlock)
                                appended = true
                            } else { valid = false; break }
                        }
                        val prior = inflater.remaining
                        val n = inflater.inflate(output)
                        decodedBudget -= n
                        if (decodedBudget < 0) return emptyList()
                        if (n > decodedLength - length) { valid = false; break }
                        if (n > 0) {
                            crc.update(output, 0, n)
                            digest.update(output, 0, n)
                            length += n
                        }
                        if (!inflater.finished() && (inflater.needsDictionary() ||
                                (n == 0 && prior == inflater.remaining && !inflater.needsInput()))) {
                            valid = false; break
                        }
                    }
                    if (!valid || !appended || !inflater.finished() || inflater.remaining != 0 ||
                        position != boundary || length < eof.size) continue
                    val prefixLength = length - eof.size
                    val next = starts.ceilingEntry(prefixLength) ?: continue
                    val carry = next.key - prefixLength
                    if (next.value == 0 || carry > MoltFrame.MAX_PROJECTION_CARRY ||
                        boundary + markerSize + carry >= packedSize) continue
                    val marker = finalBlock + ByteArray(8).apply {
                        for (i in 0..3) {
                            this[i] = (crc.value ushr (8 * i)).toByte()
                            this[4 + i] = (length ushr (8 * i)).toByte()
                        }
                    }
                    results += MoltFrame.Projection(next.value, boundary, prefixLength, digest.digest().toHex(), marker, carry.toInt())
                } catch (_: DataFormatException) {
                    // False positive in compressed data; never an authorization.
                } finally {
                    inflater.end()
                }
            }
            if (source.length != packedSize) throw LowSpaceException(
                LowSpaceFailure.SOURCE_CHANGED, "Compressed source length changed during projection")
            // Spend only the budget left after every historic aligned probe.
            // Adding carry must not evict previously valid pending WAL cuts.
            return results.filter { candidate ->
                if (candidate.carry == 0) true else {
                    val extraPacked = candidate.packed + markerSize + candidate.carry
                    val extraDecoded = candidate.decoded + candidate.carry + eof.size
                    if (extraPacked > packedBudget || extraDecoded > decodedBudget) false else {
                        packedBudget -= extraPacked
                        decodedBudget -= extraDecoded
                        true
                    }
                }
            }
        } finally {
            input.fill(0); output.fill(0)
        }
    }

    /** Natural DEFLATE blocks need not end on a byte boundary or a sync flush.
     * Keep the entire prior packed history; replace only its last partial
     * byte and suffix. Each candidate must independently inflate exactly. */
    private fun blockProbe(source: RandomAccessSource, layout: StoredArchive, decodedLength: Long,
                           start: Long, historic: Set<Int>, cancelled: () -> Boolean): List<MoltFrame.Projection> {
        val size = source.length
        // Charge additional full scans and candidate proof against a worst-case
        // count of member cuts; do not enable an unbounded quadratic profile.
        val perCut = MAX_BLOCK_REPLAY / (layout.entries.size - 1)
        val proofBudget = minOf(MAX_BLOCK_PROOF, (perCut - 2 * (size + decodedLength)) / 2)
        if (proofBudget <= 0) return emptyList()
        fun check() {
            if (cancelled()) throw LowSpaceException(LowSpaceFailure.CANCELLED, "Gzip block projection paused")
        }
        val starts = java.util.TreeMap<Long, Int>()
        layout.entries.forEachIndexed { i, m -> if (starts.put(m.memberStartOffset, i) != null) return emptyList() }
        val points = MoltDeflateBoundaries.scan(source, start, size - 8, decodedLength, ::check)
        val choices = LinkedHashMap<Int,MoltDeflateBoundaries.Point>()
        for (point in points) {
            val next = starts.ceilingEntry(point.decoded) ?: continue
            val carry = next.key - point.decoded
            if (next.value == 0 || next.value in historic || carry > MAX_BLOCK_CARRY ||
                point.bit / 8 + markerSize + carry + 1 >= size) continue
            // Prefer the last point before each TAR record (smallest carry).
            choices[next.value] = point
        }
        val input = ByteArray(CHUNK)
        val output = ByteArray(CHUNK)
        val result = ArrayList<MoltFrame.Projection>()
        var packedBudget = proofBudget
        var decodedBudget = proofBudget
        try {
            for ((index, point) in choices.entries.reversed()) {
                check()
                val boundary = point.bit / 8
                val bit = (point.bit % 8).toInt()
                val carry = layout.entries[index].memberStartOffset - point.decoded
                val prefix = if (bit == 0) 0 else LowSpaceZipFormat.readBytes(source,boundary,1)[0].toInt() and ((1 shl bit)-1)
                val header = if (bit <= 5) byteArrayOf((prefix or (1 shl bit)).toByte())
                    else byteArrayOf((prefix or (1 shl bit)).toByte(),0)
                val end = header + finalBlock.copyOfRange(1, finalBlock.size)
                // Charge both trial and any subsequent carried verification.
                val packedCost = 2 * (boundary - start + end.size + carry + 8)
                val decodedCost = 2 * (point.decoded + eof.size + carry)
                if (result.size == MAX_CANDIDATES || packedCost > packedBudget || decodedCost > decodedBudget) continue
                packedBudget -= packedCost
                decodedBudget -= decodedCost
                val inflater = Inflater(true)
                val crc = CRC32()
                val digest = sha256Digest()
                var position = start
                var length = 0L
                var appended = false
                try {
                    while (!inflater.finished()) {
                        check()
                        if (inflater.needsInput()) {
                            if (position < boundary) {
                                val n = minOf(input.size.toLong(), boundary-position).toInt()
                                source.readFully(position,input,0,n)
                                inflater.setInput(input,0,n)
                                position += n
                            } else if (!appended) {
                                inflater.setInput(end)
                                appended = true
                            } else break
                        }
                        val prior = inflater.remaining
                        val n = inflater.inflate(output)
                        if (n > point.decoded + eof.size - length) break
                        crc.update(output,0,n); digest.update(output,0,n); length += n
                        if (!inflater.finished() && (inflater.needsDictionary() ||
                            (n == 0 && prior == inflater.remaining && !inflater.needsInput()))) break
                    }
                    if (!appended || !inflater.finished() || inflater.remaining != 0 ||
                        length != point.decoded + eof.size || position != boundary) continue
                    val marker = end + ByteArray(8) { i ->
                        if (i < 4) (crc.value ushr (i*8)).toByte() else (length ushr ((i-4)*8)).toByte()
                    }
                    if (validMarker(marker)) result += MoltFrame.Projection(index,boundary,point.decoded,
                        digest.digest().toHex(),marker,carry.toInt())
                } catch (_: DataFormatException) {
                    // A topology parser is never an authorization.
                } finally { inflater.end() }
            }
            return result
        } finally { input.fill(0); output.fill(0) }
    }

}
