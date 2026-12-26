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
    private val eof = ByteArray(1024)
    // RFC 1951 final stored block (aligned), LEN=1024, NLEN=~1024.
    private val finalBlock = byteArrayOf(1, 0, 4, -1, -5) + eof
    val markerSize = finalBlock.size + 8

    val markerLimit get() = markerSize + MoltFrame.MAX_PROJECTION_CARRY
    fun validMarker(bytes: ByteArray): Boolean {
        val n = bytes.size - 13 // raw stored block header and gzip trailer
        return bytes.size in markerSize..markerLimit && bytes[0] == 1.toByte() &&
            bytes[1] == n.toByte() && bytes[2] == (n ushr 8).toByte() &&
            bytes[3] == n.inv().toByte() && bytes[4] == (n.inv() ushr 8).toByte() &&
            (bytes.size - 8 - eof.size until bytes.size - 8).all { bytes[it] == 0.toByte() }
    }

    fun carriedMarker(carry: ByteArray, crc: Long, length: Long): ByteArray {
        require(carry.size in 1..MoltFrame.MAX_PROJECTION_CARRY)
        val n = carry.size + eof.size
        val block = byteArrayOf(1, n.toByte(), (n ushr 8).toByte(),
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

}
