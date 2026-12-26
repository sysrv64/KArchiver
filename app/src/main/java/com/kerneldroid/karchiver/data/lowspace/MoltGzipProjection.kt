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

    data class Candidate(val index: Int, val packed: Long, val decoded: Long,
                         val digest: String, val marker: ByteArray)

    fun validMarker(bytes: ByteArray): Boolean = bytes.size == markerSize &&
        finalBlock.indices.all { bytes[it] == finalBlock[it] }

    fun probe(source: RandomAccessSource, layout: StoredArchive, decodedLength: Long,
              isCancelled: () -> Boolean): List<Candidate> {
        val packedSize = source.length
        if (packedSize !in 20L..MAX_SOURCE || decodedLength > MAX_WORK ||
            layout.tarLabelPrefix.isNotEmpty() || layout.entries.size < 2) return emptyList()
        val header = LowSpaceZipFormat.readBytes(source, 0, 10)
        // Only the fixed RFC 1952 header, with no optional fields.
        if (header[0] != 0x1f.toByte() || header[1] != 0x8b.toByte() ||
            header[2] != 8.toByte() || header[3] != 0.toByte()) return emptyList()
        fun check() {
            if (isCancelled()) throw LowSpaceException(LowSpaceFailure.CANCELLED, "Gzip projection paused")
        }
        val starts = HashMap<Long, Int>()
        layout.entries.forEachIndexed { index, member ->
            if (starts.put(member.memberStartOffset, index) != null) return emptyList()
        }
        val candidates = ArrayList<Long>()
        val input = ByteArray(CHUNK)
        var packed = 10L
        var word = 0
        var packedBudget = MAX_WORK
        while (packed < packedSize - 8) {
            check()
            val n = minOf(input.size.toLong(), packedSize - 8 - packed).toInt()
            source.readFully(packed, input, 0, n)
            for (i in 0 until n) {
                word = (word shl 8) or (input[i].toInt() and 255)
                if (word == 0x0000ffff && packed + i + 1 >= 14 &&
                    packed + i + 1 < packedSize - markerSize) {
                    val boundary = packed + i + 1
                    packedBudget -= boundary - 10
                    if (candidates.size == MAX_CANDIDATES || packedBudget < 0) return emptyList()
                    candidates += boundary
                }
            }
            packed += n
        }
        val output = ByteArray(CHUNK)
        var decodedBudget = MAX_WORK
        val results = ArrayList<Candidate>()
        try {
            for (boundary in candidates) {
                check()
                val inflater = Inflater(true)
                val crc = CRC32()
                val digest = sha256Digest()
                var position = 10L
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
                    val index = starts[prefixLength] ?: continue
                    if (index !in 1 until layout.entries.size) continue
                    val marker = finalBlock + ByteArray(8).apply {
                        for (i in 0..3) {
                            this[i] = (crc.value ushr (8 * i)).toByte()
                            this[4 + i] = (length ushr (8 * i)).toByte()
                        }
                    }
                    results += Candidate(index, boundary, prefixLength, digest.digest().toHex(), marker)
                } catch (_: DataFormatException) {
                    // False positive in compressed data; never an authorization.
                } finally {
                    inflater.end()
                }
            }
            if (source.length != packedSize) throw LowSpaceException(
                LowSpaceFailure.SOURCE_CHANGED, "Compressed source length changed during projection")
            return results.sortedBy { it.packed }
        } finally {
            input.fill(0); output.fill(0)
        }
    }

    /** Obtain prefix equality from the original fully verified native decode.
     * Each candidate projection must match exact retained raw TAR bytes,
     * including PAX/GNU metadata, padding and sparse representation. */
    fun verify(candidates: List<Candidate>, decode: ((ByteArray, Int, Int) -> Unit) -> Unit): List<Candidate> {
        if (candidates.isEmpty()) return emptyList()
        val hashes = candidates.map { sha256Digest() }
        var decoded = 0L
        decode { bytes, at, count ->
            candidates.forEachIndexed { i, candidate ->
                val n = minOf(count.toLong(), (candidate.decoded - decoded).coerceAtLeast(0)).toInt()
                if (n > 0) hashes[i].update(bytes, at, n)
            }
            decoded += count
        }
        return candidates.filterIndexed { i, candidate ->
            hashes[i].update(eof)
            decoded >= candidate.decoded && hashes[i].digest().toHex() == candidate.digest
        }
    }
}
