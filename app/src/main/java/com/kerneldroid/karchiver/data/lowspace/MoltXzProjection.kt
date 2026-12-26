package com.kerneldroid.karchiver.data.lowspace

import java.io.ByteArrayOutputStream
import java.util.TreeMap
import java.util.zip.CRC32

/**
 * Rebuild an ordinary XZ Index/Footer at the end of an unchanged prefix
 * (XZ file format 1.2.1, sections 2–4). At a block boundary the original
 * filter chain is irrelevant. Inside an unsized LZMA2 block, retain all
 * complete chunks and close that block. Write the bounded TAR suffix and EOF
 * in a fresh block. A filter that flushes differently at this point cannot
 * pass the native decode and byte-exact original-prefix comparison.
 * The retained chunks still have their entire history: no decoder snapshot,
 * seekable input spool or assumption about dictionary resets is necessary.
 */
internal object MoltXzProjection {
    private const val MAX_BLOCKS = 256
    private const val MAX_CHUNKS = 65536
    private const val MAX_CUTS = 16
    private const val MAX_CARRY = 60 * 1024
    private const val END = 1024
    private const val MAX_INDEX = 8 * 1024
    const val markerLimit = MAX_CARRY + END + MAX_INDEX + 128
    private const val MAX_SOURCE = 256L shl 20
    private const val MAX_OUTPUT = 1L shl 30
    // Bound candidate work per open; charge member count as well because
    // opening the shorter remainder repeats the verification.
    private const val PASS_WORK = 1L shl 30
    private const val SESSION_WORK = 24L shl 30
    private val eof = ByteArray(END)
    // xz --format=raw --lzma2=dict=4KiB, applied to two zero TAR records.
    // The chunk starts with a full dictionary reset and ends with real EOS.
    private val compressedEof = "e003ff000b5d00006ffdffffa3b77f46320000".chunked(2)
        .map { it.toInt(16).toByte() }.toByteArray()
    const val minMarker = 48
    // A single LZMA2 filter with a 4 KiB dictionary and no declared sizes.
    private val rawHeader = byteArrayOf(2, 0, 0x21, 1, 0, 0, 0, 0).let { it + le(crc32(it), 4) }

    private fun u(b: Byte) = b.toInt() and 255
    private fun le(v: Long, size: Int) = ByteArray(size) { (v ushr (8 * it)).toByte() }
    private fun u32(b: ByteArray, at: Int) =
        (0..3).fold(0L) { n, i -> n or (u(b[at + i]).toLong() shl (8 * i)) }
    private fun crc32(b: ByteArray, n: Int = b.size) = CRC32().apply { update(b, 0, n) }.value
    private fun padded(n: Long) = (n + 3L) and -4L
    private fun checkSize(id: Int) = when (id) { 1 -> 4; 4 -> 8; 10 -> 32; else -> 0 }

    private data class Record(val size: Long, val out: Long)
    private data class Index(val records: List<Record>, val id: Int)
    private fun encodeIndex(records: List<Record>, id: Int): ByteArray {
        val stream = ByteArrayOutputStream()
        fun vli(value: Long) {
            var n = value
            while (n >= 128L) { stream.write((n.toInt() and 127) or 128); n = n ushr 7 }
            stream.write(n.toInt())
        }
        stream.write(0); vli(records.size.toLong())
        for (r in records) { vli(r.size); vli(r.out) }
        while ((stream.size() and 3) != 0) stream.write(0)
        stream.write(le(crc32(stream.toByteArray()), 4))
        val back = le(stream.size().toLong() / 4 - 1, 4) + byteArrayOf(0, id.toByte())
        stream.write(le(crc32(back), 4)); stream.write(back); stream.write(0x59); stream.write(0x5a)
        return stream.toByteArray()
    }

    private fun indexSize(footer: ByteArray): Int? {
        if (footer.size != 12 || footer[10] != 0x59.toByte() || footer[11] != 0x5a.toByte() ||
            footer[8] != 0.toByte() || checkSize(u(footer[9])) == 0 ||
            u32(footer, 0) != crc32(footer.copyOfRange(4, 10))) return null
        val n = (1L + u32(footer, 4)) * 4
        return n.takeIf { it in 8L..MAX_INDEX.toLong() }?.toInt()
    }

    private fun readIndex(index: ByteArray, footer: ByteArray): Index? {
        if (indexSize(footer) != index.size || index[0] != 0.toByte() ||
            u32(index, index.size - 4) != crc32(index, index.size - 4)) return null
        var pos = 1
        fun vli(): Long? {
            var value = 0L
            for (i in 0..8) {
                if (pos >= index.size - 4) return null
                val byte = u(index[pos++])
                value = value or ((byte and 127).toLong() shl (i * 7))
                if (byte < 128) return value.takeUnless { i != 0 && byte == 0 }
            }
            return null
        }
        val count = vli() ?: return null
        if (count !in 1L..MAX_BLOCKS.toLong()) return null
        val records = ArrayList<Record>(count.toInt())
        repeat(count.toInt()) {
            val size = vli() ?: return null
            val out = vli() ?: return null
            if (size !in 5L..MAX_SOURCE || out !in 1L..MAX_OUTPUT) return null
            records.add(Record(size, out))
        }
        if (index.size - 4 - pos !in 0..3 || (pos until index.size - 4).any { index[it] != 0.toByte() }) return null
        return Index(records, u(footer[9]))
    }

    private val crc64Table = LongArray(256) { i ->
        var n = i.toLong()
        repeat(8) { n = (n ushr 1) xor if (n and 1L != 0L) 0xc96c5795d7870f42UL.toLong() else 0 }
        n
    }
    private class Check(private val id: Int) {
        private val crc = if (id == 1) CRC32() else null
        private val sha = if (id == 10) sha256Digest() else null
        private var value = -1L
        fun add(b: ByteArray, at: Int, n: Int) {
            when (id) {
                1 -> crc!!.update(b, at, n)
                4 -> for (i in at until at + n)
                    value = (value ushr 8) xor crc64Table[(value.toInt() xor b[i].toInt()) and 255]
                else -> sha!!.update(b, at, n)
            }
        }
        fun finish(): ByteArray = when (id) {
            1 -> le(crc!!.value, 4)
            4 -> le(value.inv(), 8)
            else -> sha!!.digest()
        }
    }

    private data class Cut(val entry: Int, val at: Long, val decoded: Long, val target: Long,
                           val block: Int, val blockStart: Long, val blockOut: Long, val whole: Boolean)
    private fun marker(c: Cut, idx: Index, data: ByteArray, check: ByteArray): ByteArray {
        val b = ByteArrayOutputStream()
        val retained = idx.records.take(c.block).toMutableList()
        fun padBody(body: Long) { repeat((padded(body) - body).toInt()) { b.write(0) } }
        if (!c.whole) {
            b.write(0) // EOS after a complete LZMA2 chunk, no need for a reset there.
            val body = c.at - c.blockStart + 1
            padBody(body); b.write(check)
            retained.add(Record(body + check.size, c.decoded - c.blockOut))
        }
        b.write(rawHeader)
        if (data.isNotEmpty()) {
            b.write(1); b.write((data.size - 1) ushr 8); b.write(data.size - 1); b.write(data)
        }
        b.write(compressedEof)
        val body = (rawHeader.size + compressedEof.size + if (data.isEmpty()) 0 else 3 + data.size).toLong()
        padBody(body)
        val endCheck = Check(idx.id).apply { add(data, 0, data.size); add(eof, 0, END) }.finish()
        b.write(endCheck)
        retained.add(Record(body + endCheck.size, data.size + END.toLong()))
        b.write(encodeIndex(retained, idx.id))
        return b.toByteArray()
    }

    /** A shortened source cannot re-prove retired bytes; only allow one
     * optional EOS closing the retained block, then our exact literal/EOF
     * block, matching check, and an index describing these physical bytes.
     * Recovery separately decodes the projected TAR, checks retained history
     * and outputs, and re-proves the original projection if still reversible. */
    fun validMarker(b: ByteArray, boundary: Long): Boolean {
        if (b.size !in minMarker..markerLimit || boundary !in 12L..MAX_SOURCE) return false
        val footer = b.copyOfRange(b.size - 12, b.size)
        val indexLen = indexSize(footer) ?: return false
        val indexAt = b.size - 12 - indexLen
        if (indexAt < rawHeader.size + compressedEof.size) return false
        val idx = readIndex(b.copyOfRange(indexAt, b.size - 12), footer) ?: return false
        val checkN = checkSize(idx.id)
        val prior = idx.records.dropLast(1)
        val endStart = 12L + prior.sumOf { padded(it.size) }
        var at = 0
        if (endStart != boundary) {
            val prev = prior.lastOrNull() ?: return false
            val prevStart = endStart - padded(prev.size)
            val body = boundary - prevStart + 1
            if (body <= 12 || prev.size != body + checkN ||
                endStart - boundary !in (1 + checkN)..(4 + checkN)) return false
            val pad = (padded(body) - body).toInt()
            if ((0..pad).any { b[it] != 0.toByte() }) return false
            at = 1 + pad + checkN // retained block Check is verified again by the decoder
        }
        val begin = at
        if (at + rawHeader.size + compressedEof.size > indexAt ||
            !rawHeader.indices.all { b[at + it] == rawHeader[it] }) return false
        at += rawHeader.size
        var carry = 0
        if (b[at] == 1.toByte()) {
            carry = ((u(b[at + 1]) shl 8) or u(b[at + 2])) + 1
            if (carry > MAX_CARRY) return false
            at += 3
        }
        val dataAt = at
        at += carry
        if (at + compressedEof.size > indexAt ||
            !compressedEof.indices.all { b[at + it] == compressedEof[it] }) return false
        at += compressedEof.size
        val body = (at - begin).toLong()
        val pad = (padded(body) - body).toInt()
        if (idx.records.last() != Record(body + checkN, carry + END.toLong()) ||
            at + pad + checkN != indexAt || (at until at + pad).any { b[it] != 0.toByte() }) return false
        val expected = Check(idx.id).apply { add(b, dataAt, carry); add(eof, 0, END) }.finish()
        return expected.indices.all { b[at + pad + it] == expected[it] }
    }

    // Every standard nonterminal XZ filter is size-preserving. The decoder
    // + digest proof (not this grammar) decides whether its end flush at a
    // candidate chunk produced exactly the original bytes.
    private fun chunkHeadersVisible(h: ByteArray): Boolean {
        if (h.size < 12 || u(h[1]) !in 0..3 || u32(h, h.size - 4) != crc32(h, h.size - 4)) return false
        val last = u(h[1]); var pos = 2
        for (i in 0..last) {
            if (pos + 2 > h.size - 4) return false
            val id = u(h[pos++]); val len = u(h[pos++])
            if (pos + len > h.size - 4) return false
            if (i == last) {
                if (id != 0x21 || len != 1 || u(h[pos]) > 40) return false
            } else if (!((id == 3 && len == 1) || (id in 4..11 && (len == 0 || len == 4)))) return false
            pos += len
        }
        return (pos until h.size - 4).all { h[it] == 0.toByte() }
    }

    fun probe(src: RandomAccessSource, layout: StoredArchive, proof: MoltFrame,
              limits: LowSpaceLimits, cancelled: () -> Boolean): List<MoltFrame.Projection> {
        val bytes = src.length
        val length = proof.length
        if (bytes !in 36L..MAX_SOURCE || length !in 1024L..MAX_OUTPUT || bytes % 4 != 0L ||
            layout.entries.size !in 2..2048 || layout.tarLabelPrefix.isNotEmpty()) return emptyList()
        val unit = bytes + length + markerLimit
        val maxCuts = minOf(MAX_CUTS.toLong(), PASS_WORK / unit,
            SESSION_WORK / unit / layout.entries.size).toInt()
        if (maxCuts == 0) return emptyList()
        fun read(at: Long, n: Int) = LowSpaceZipFormat.readBytes(src, at, n)
        // The optional XZ stream padding is a multiple of four zero bytes.
        // Bound the tail probe and never strip nonzero data.
        val tail = read(bytes - minOf(bytes, 4108L), minOf(bytes, 4108L).toInt())
        var stop = tail.size
        while (stop >= 16 && (stop - 4 until stop).all { tail[it] == 0.toByte() }) stop -= 4
        val footer = tail.copyOfRange(stop - 12, stop)
        val n = indexSize(footer) ?: return emptyList()
        val indexAt = bytes - (tail.size - stop) - 12 - n
        if (indexAt <= 12) return emptyList()
        val idx = readIndex(read(indexAt, n), footer) ?: return emptyList()
        val header = read(0, 12)
        if (!header.copyOfRange(0, 8).contentEquals(byteArrayOf(0xfd.toByte(), 55, 122, 88, 90, 0, 0, idx.id.toByte())) ||
            u32(header, 8) != crc32(header.copyOfRange(6, 8)) ||
            12L + idx.records.sumOf { padded(it.size) } != indexAt ||
            idx.records.sumOf { it.out } != length) return emptyList()

        val starts = TreeMap<Long, Int>()
        layout.entries.forEachIndexed { i, e -> if (starts.put(e.memberStartOffset, i) != null) return emptyList() }
        val cuts = sortedMapOf<Int, Cut>()
        var chunks = 0
        fun offer(at: Long, off: Long, block: Int, blockStart: Long, blockOut: Long, whole: Boolean) {
            val next = starts.ceilingEntry(off) ?: return
            val carry = next.key - off
            // A projected stream may add both the literal carry chunk and the
            // compressed EOF chunk. Its scanner must still fit on reopen.
            if (chunks > MAX_CHUNKS - 2 || next.value == 0 || carry > MAX_CARRY ||
                block + (if (whole) 1 else 2) > MAX_BLOCKS) return
            // Last boundary at or before this TAR record minimizes the literal carry.
            cuts[next.value] = Cut(next.value, at, off, next.key, block, blockStart, blockOut, whole)
        }

        var pos = 12L
        var out = 0L
        for ((block, rec) in idx.records.withIndex()) {
            if (cancelled()) throw LowSpaceException(LowSpaceFailure.CANCELLED, "XZ block projection paused")
            if (block > 0) offer(pos, out, block, pos, out, true)
            val hsize = (u(read(pos, 1)[0]) + 1) * 4
            val end = pos + rec.size - checkSize(idx.id) // original block EOS is at end - 1
            if (hsize in 8..1024 && pos + hsize < end) {
                val h = read(pos, hsize)
                // A kept header cannot promise the original block length.
                if (chunkHeadersVisible(h)) {
                    var p = pos + hsize
                    var raw = out
                    val head = ByteArray(6)
                    while (p < end - 1) {
                        if (++chunks > MAX_CHUNKS) return emptyList()
                        if (cancelled()) throw LowSpaceException(LowSpaceFailure.CANCELLED, "XZ chunk projection paused")
                        val take = minOf(6L, end - p).toInt()
                        src.readFully(p, head, 0, take)
                        val c = u(head[0])
                        if (take < 3 || c !in 1..2 && c < 128) return emptyList()
                        val unpack = ((u(head[1]) shl 8) or u(head[2])) + 1
                        if (c < 128) {
                            p += 3L + unpack; raw += unpack
                        } else {
                            if (take < 6) return emptyList()
                            val pack = ((u(head[3]) shl 8) or u(head[4])) + 1
                            raw += ((c and 31) shl 16) + unpack
                            p += (if (c >= 192) 6L else 5L) + pack
                        }
                        if (p > end - 1 || raw > out + rec.out) return emptyList()
                        if (p < end - 1) offer(p, raw, block, pos, out, false)
                    }
                    if (p != end - 1 || raw != out + rec.out || read(p, 1)[0] != 0.toByte()) return emptyList()
                }
            }
            pos += padded(rec.size); out += rec.out
        }
        if (cuts.isEmpty()) return emptyList()
        val all = cuts.values.toList()
        // A reopened prefix has the same natural cuts before its last TAR
        // member. Number them before testing size/checks, which depend on the
        // current remainder. As packed size, decoded size, member count and
        // candidate count shrink, this power-of-two stride can only divide
        // its predecessor: every earlier planned cut remains discoverable.
        var stride = 1
        while (all.size / stride > maxCuts) stride *= 2
        val selected = all.filterIndexed { i, _ -> (i + 1) % stride == 0 }
        val data = selected.map { ByteArray((it.target - it.decoded).toInt()) }
        val checks = selected.map { Check(idx.id) }
        var offset = 0L
        MoltFrame.decode(LowSpaceFormatKind.TAR_XZ, src, limits, cancelled) { b, base, count ->
            val end = offset + count
            for ((i, cut) in selected.withIndex()) {
                val lo = maxOf(offset, cut.blockOut)
                val finish = minOf(end, cut.decoded)
                if (!cut.whole && lo < finish) checks[i].add(b, base + (lo-offset).toInt(), (finish-lo).toInt())
                val start = maxOf(offset, cut.decoded)
                val hi = minOf(end, cut.target)
                if (start < hi) b.copyInto(data[i], (start-cut.decoded).toInt(),
                    base + (start-offset).toInt(), base + (hi-offset).toInt())
            }
            offset = end
        }.use(proof::verifyReplay)
        return selected.mapIndexedNotNull { i, c ->
            val marker = marker(c, idx, data[i], checks[i].finish())
            if (c.at + marker.size >= bytes || !validMarker(marker, c.at)) return@mapIndexedNotNull null
            val view = LowSpaceZipEngine.TrailerView(src, c.at, marker, c.at + marker.size)
            try {
                // The caller independently compares this digest with the same
                // length of the *original* TAR plus exactly two zero records.
                val bounded = limits.copy(maxTotalBytes = minOf(limits.maxTotalBytes, c.target + END))
                MoltFrame.decode(LowSpaceFormatKind.TAR_XZ, view, bounded, cancelled).use {
                    if (it.length == c.target + END)
                        MoltFrame.Projection(c.entry, c.at, c.target, it.decodedDigest, marker) else null
                }
            } catch (e: LowSpaceException) {
                // This optional view can be shorter than the codec's minimum
                // shrinkable frame, or fail its filter-end/checksum proof. Do
                // not mask cancellation, storage I/O or live source changes.
                when (e.failure) {
                    LowSpaceFailure.BAD_FORMAT, LowSpaceFailure.EMPTY, LowSpaceFailure.VERIFY_FAILED,
                    LowSpaceFailure.RATIO_LIMIT_EXCEEDED -> null
                    else -> throw e
                }
            }
        }
    }
}
