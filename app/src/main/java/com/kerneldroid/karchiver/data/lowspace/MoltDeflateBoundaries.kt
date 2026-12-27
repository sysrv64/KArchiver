package com.kerneldroid.karchiver.data.lowspace

/**
 * Bounded RFC 1951 block topology, not a decoder or a source proof.
 * The actual bytes are still independently inflated and compared to
 * the verified original TAR. No dictionary state is serialized.
 */
internal object MoltDeflateBoundaries {
    data class Point(val bit: Long, val decoded: Long)
    private class Invalid : RuntimeException()
    private fun requireValid(value: Boolean) { if (!value) throw Invalid() }

    private class Bits(private val source: RandomAccessSource, private val start: Long,
                       private val end: Long, private val check: () -> Unit) {
        private val buffer = ByteArray(64 * 1024)
        private var from = -1L
        private var cachedEnd = -1L
        var pos = 0L
            private set
        private val size = (end - start) * 8
        private fun byte(at: Long): Int {
            if (at >= end) return 0 // Huffman lookup may peek at padding; drop checks the extent.
            if (at !in from until cachedEnd) {
                check()
                from = at
                cachedEnd = at + minOf(buffer.size.toLong(), end - at)
                source.readFully(at, buffer, 0, (cachedEnd - from).toInt())
            }
            return buffer[(at - from).toInt()].toInt() and 255
        }
        fun peek(n: Int): Int {
            val at = start + pos / 8
            val shift = (pos % 8).toInt()
            var word = byte(at)
            if (shift + n > 8) word = word or (byte(at + 1) shl 8)
            if (shift + n > 16) word = word or (byte(at + 2) shl 16)
            return (word ushr shift) and ((1 shl n) - 1)
        }
        fun drop(n: Long) {
            requireValid(n >= 0 && n <= size - pos)
            pos += n
        }
        fun read(n: Int): Int = peek(n).also { drop(n.toLong()) }
        fun atEnd() = (pos + 7) / 8 == end - start
    }

    private class Huffman(lengths: IntArray, charge: (Int) -> Unit = {}) {
        private val width = lengths.maxOrNull() ?: 0
        private val table = IntArray((1 shl width).also(charge))
        init {
            requireValid(width <= 15)
            val count = IntArray(16)
            lengths.forEach { if (it != 0) count[it]++ }
            val next = IntArray(16)
            var code = 0
            for (n in 1..width) {
                code = (code + count[n-1]) shl 1
                requireValid(code + count[n] <= (1 shl n))
                next[n] = code
            }
            lengths.forEachIndexed { symbol, n ->
                if (n != 0) {
                    val reversed = Integer.reverse(next[n]++) ushr (32 - n)
                    var at = reversed
                    while (at < table.size) {
                        table[at] = (symbol shl 5) or n
                        at += 1 shl n
                    }
                }
            }
        }
        fun read(bits: Bits): Int {
            val item = table[bits.peek(width)]
            val n = item and 31
            requireValid(n != 0)
            bits.drop(n.toLong())
            return item ushr 5
        }
    }

    private val fixedLiteral = Huffman(IntArray(288) {
        when (it) { in 0..143 -> 8; in 144..255 -> 9; in 256..279 -> 7; else -> 8 }
    })
    private val fixedDistance = Huffman(IntArray(32) { 5 })
    private val codeOrder = intArrayOf(16,17,18,0,8,7,9,6,10,5,11,4,12,3,13,2,14,1,15)
    private val lengthBase = intArrayOf(3,4,5,6,7,8,9,10,11,13,15,17,19,23,27,31,35,43,51,59,67,83,99,115,131,163,195,227,258)
    private val distanceBase = intArrayOf(1,2,3,4,5,7,9,13,17,25,33,49,65,97,129,193,257,385,513,769,1025,1537,2049,3073,4097,6145,8193,12289,16385,24577)

    private fun dynamic(bits: Bits, charge: (Int) -> Unit): Pair<Huffman,Huffman> {
        val nl = bits.read(5) + 257
        val nd = bits.read(5) + 1
        val nc = bits.read(4) + 4
        requireValid(nl <= 286)
        val code = IntArray(19)
        for (i in 0 until nc) code[codeOrder[i]] = bits.read(3)
        val decoder = Huffman(code, charge)
        val lengths = IntArray(nl + nd)
        var at = 0
        while (at < lengths.size) {
            val n = decoder.read(bits)
            if (n < 16) lengths[at++] = n else {
                val repeat = when (n) {
                    16 -> { requireValid(at > 0); bits.read(2) + 3 }
                    17 -> bits.read(3) + 3
                    18 -> bits.read(7) + 11
                    else -> throw Invalid()
                }
                requireValid(repeat <= lengths.size - at)
                val value = if (n == 16) lengths[at-1] else 0
                lengths.fill(value, at, at + repeat)
                at += repeat
            }
        }
        requireValid(lengths[256] != 0)
        return Huffman(lengths.copyOfRange(0, nl), charge) to Huffman(lengths.copyOfRange(nl, lengths.size), charge)
    }

    fun scan(source: RandomAccessSource, start: Long, end: Long, expected: Long,
             check: () -> Unit): List<Point> {
        if (end <= start) return emptyList()
        val bits = Bits(source, start, end, check)
        val points = ArrayList<Point>()
        var decoded = 0L
        // Optional probe: bound worst-case Huffman decoding and header allocations.
        var symbols = 32 * 1024 * 1024
        var tableBudget = 8 * 1024 * 1024
        val charge: (Int) -> Unit = { n ->
            tableBudget -= n
            requireValid(tableBudget >= 0)
        }
        var blocks = 0
        try {
            do {
                check()
                requireValid(++blocks <= 32768)
                val last = bits.read(1) != 0
                when (val type = bits.read(2)) {
                    0 -> {
                        bits.drop((8 - bits.pos % 8) % 8)
                        val n = bits.read(16)
                        requireValid(bits.read(16) == (n xor 65535))
                        bits.drop(n.toLong() * 8)
                        decoded += n
                    }
                    1,2 -> {
                        val (lit, dist) = if (type == 1) fixedLiteral to fixedDistance else dynamic(bits, charge)
                        while (true) {
                            requireValid(--symbols >= 0)
                            if (symbols and 65535 == 0) check()
                            val symbol = lit.read(bits)
                            when {
                                symbol < 256 -> decoded++
                                symbol == 256 -> break
                                symbol in 257..285 -> {
                                    val i = symbol - 257
                                    val extra = if (i < 8 || i == 28) 0 else i / 4 - 1
                                    val length = lengthBase[i] + bits.read(extra)
                                    val d = dist.read(bits)
                                    requireValid(d < distanceBase.size)
                                    val distance = distanceBase[d] + bits.read(if (d < 4) 0 else d / 2 - 1)
                                    requireValid(distance.toLong() <= decoded)
                                    decoded += length
                                }
                                else -> throw Invalid()
                            }
                            requireValid(decoded <= expected)
                        }
                    }
                    else -> throw Invalid()
                }
                requireValid(decoded <= expected)
                if (!last) points.add(Point(start * 8 + bits.pos, decoded))
            } while (!last)
            requireValid(decoded == expected && bits.atEnd())
            return points
        } catch (_: Invalid) {
            return emptyList()
        }
    }
}
