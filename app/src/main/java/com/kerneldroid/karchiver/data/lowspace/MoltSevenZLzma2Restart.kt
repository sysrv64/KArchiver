package com.kerneldroid.karchiver.data.lowspace

import java.util.zip.CRC32

/**
 * Reclaim a prefix-preserving solid folder at complete file boundaries. An
 * ordinary chunk boundary is preferred; a bounded verified raw tail may
 * seal a plain stream. A group can contain many files and chunks. A group that
 * depends on earlier bytes replays the authenticated, still-present prefix;
 * there is no persisted native decoder object and no inferred dictionary.
 */
internal object MoltSevenZLzma2Restart {
    private const val MAX_PACKED = MoltSevenZBrotliRestart.MAX_PACKED
    private const val MAX_OUTPUT = 1024L * 1024 * 1024
    private const val MAX_REPLAY = 2L * 1024 * 1024 * 1024
    private const val MAX_CUT_IMAGES = 4L * 1024 * 1024 * 1024
    private const val MAX_MEMBERS = 4096
    private const val MAX_GROUPS = 64
    private const val MAX_CHUNKS = 65536
    // Keep legacy recovery geometry deterministic. A wider carry is a
    // separate fallback used only when no exact or legacy-sized candidate exists.
    private const val LEGACY_MAX_CARRY = 4096
    private const val MAX_CARRY = 32 * 1024
    private val eos = byteArrayOf(0)

    private data class Point(val file: Int, val plain: Long, val packed: Long, val reset: Boolean, val carry: Int = 0)
    data class Span(val start: Long, val end: Long, val sha: String, val crc: Long)
    data class Replay(val spans: List<Span>, val skip: Long, val tail: ByteArray, val creditDeduction: Int)

    fun project(source: RandomAccessSource, archive: StoredArchive, limits: LowSpaceLimits,
                checkCancelled: () -> Unit): StoredArchive {
        val members = archive.entries
        val output = members.sumOf { it.size }
        if (archive.archiveSize > MAX_PACKED || archive.sevenZHeaderKdf != null ||
            members.size !in 2..MAX_MEMBERS || output !in 1..MAX_OUTPUT) return archive
        val folder = members.first().sevenZ ?: return archive
        val codec = folder.streamCodec ?: return archive
        // The native layout reader admits one linear graph with the packed
        // input entering the LZMA2 coder; positive codec values are its exact
        // dictionary size. Filters here are length-preserving, never BCJ2.
        if (codec !in 4096..33554432 || folder.direct || folder.streamAes != null ||
            folder.streamFilters.size > 1 || folder.codecProperties.isNotEmpty() ||
            folder.packedParts.isNotEmpty() || folder.packedCrcs.size > 1 ||
            folder.bcj2Plan.isNotEmpty() || folder.bcj2Aes.isNotEmpty() ||
            folder.sizes != members.map { it.size } ||
            !folder.unpackSizes.contentEquals(unpackSizes(folder, output))) return archive
        val start = members.first().dataOffset
        val end = members.first().memberEndOffset
        val proof = archive.sevenZIndexProof ?: return archive
        if (start != LowSpaceSevenZ.PREFIX_SIZE.toLong() || end != proof.metadataOffset ||
            end <= start || members.withIndex().any { (i, m) -> m.isDirectory || m.encrypted || m.crc32 == null ||
                m.size <= 0L || m.sevenZ !== folder || m.substream != i ||
                m.dataOffset != start || m.memberStartOffset != start || m.memberEndOffset != end }) return archive
        val filtered = folder.streamFilters.isNotEmpty()
        val points = boundaries(source, start, end, members.map { it.size }, !filtered, checkCancelled) ?: return archive
        val cuts = bounded(points, filtered) ?: return archive
        val count = cuts.lastIndex

        // Use one ordinary full decode as the oracle. The SHA and CRC for
        // each physical interval come from those very decoder input reads.
        val spans = ArrayList<Span>(count)
        val ranges = (0 until count).map { Span(cuts[it].packed, cuts[it + 1].packed, "", 0) }
        val original = PackedView(source, ranges, spans, folder.packedCrcs.singleOrNull())
        val memberSha = ArrayList<String>(members.size)
        val groupCrc = LongArray(count)
        // A cut just inside a chunk cannot preserve that chunk verbatim. Only
        // for plain LZMA2, cache the first few verified decoded bytes as one
        // raw LZMA2 chunk. Its total retained storage is bounded by
        // 64 * 32 KiB (plus four framing bytes per tail).
        val tails = cuts.map { cut ->
            if (cut.carry == 0) eos else ByteArray(cut.carry + 4).also {
                it[0] = 1 // uncompressed chunk, reset dictionary
                it[1] = ((cut.carry - 1) ushr 8).toByte()
                it[2] = (cut.carry - 1).toByte()
                // Last byte is the real stream end marker.
            }
        }
        var group = 0
        var logical = 0L
        val crc = CRC32()
        val digest = sha256Digest()
        try {
            SevenZKeys(null).use { keys ->
                LowSpaceSevenZ.streamMembers(original, members, keys, checkCancelled, {}, { _, bytes, off, len ->
                    val cut = cuts[group + 1]
                    if (cut.carry > 0) {
                        val begin = cut.plain - cut.carry
                        val from = maxOf(logical, begin)
                        val to = minOf(logical + len, cut.plain)
                        if (from < to) {
                            val at = off + (from - logical).toInt()
                            bytes.copyInto(tails[group + 1], 3 + (from - begin).toInt(), at, at + (to - from).toInt())
                        }
                    }
                    logical += len
                    digest.update(bytes, off, len)
                    crc.update(bytes, off, len)
                }, {
                    memberSha += digest.digest().toHex()
                    if (memberSha.size == cuts[group + 1].file) {
                        groupCrc[group++] = crc.value
                        crc.reset()
                    }
                })
            }
        } catch (e: LowSpaceException) {
            checkCancelled()
            if (e.failure == LowSpaceFailure.VERIFY_FAILED) return archive
            throw e
        }
        if (spans.size != count || group != count || !original.finished) changed()

        val projected = ArrayList<StoredMember>(members.size)
        var restart = 0
        for (i in 0 until count) {
            checkCancelled()
            val p = cuts[i]
            val q = cuts[i + 1]
            // Filter state and instruction addresses refer to the original
            // stream; replay from its beginning, even across dictionary resets.
            if (!filtered && p.reset && p.carry == 0) restart = i
            val from = cuts[restart]
            val replay = Replay(spans.subList(restart, i + 1), p.plain - from.plain, tails[i + 1], tails[i].size - 1)
            val entries = members.subList(p.file, q.file)
            val size = q.plain - p.plain
            try {
                LowSpaceZipFormat.checkCompressionRatio(entries.first().relativePath, q.packed - p.packed, size, limits)
                // Check *all* bytes a truncated decode would emit, including
                // the retained prefix: BCJ can buffer a branch across a cut.
                // CRC equality alone isn't sufficient to accept that boundary.
                var file = from.file
                var done = 0L
                val view = PackedView(source, replay.spans, tail = replay.tail)
                MoltStream.decode(view, from.packed, view.length, q.plain - from.plain, null, codec,
                    checkCancelled, sevenZ = folder) { bytes, off, len ->
                    var pos = off
                    while (pos < off + len) {
                        if (file >= q.file) invalid()
                        val take = minOf((off + len - pos).toLong(), members[file].size - done).toInt()
                        digest.update(bytes, pos, take)
                        pos += take
                        done += take
                        if (done == members[file].size) {
                            if (digest.digest().toHex() != memberSha[file++]) invalid()
                            done = 0
                        }
                    }
                }
                if (!view.finished || file != q.file || done != 0L) invalid()
            } catch (e: LowSpaceException) {
                checkCancelled()
                if (e.failure == LowSpaceFailure.RATIO_LIMIT_EXCEEDED || e.failure == LowSpaceFailure.VERIFY_FAILED)
                    return archive
                throw e
            }
            val projectedFolder = folder.copy(unpackSizes = unpackSizes(folder, size),
                sizes = if (entries.size == 1) emptyList() else entries.map { it.size },
                blockCrc = groupCrc[i], compressedSize = q.packed - p.packed,
                packedCrcs = listOf(spans[i].crc), restartPackedSha = spans[i].sha,
                lzma2Restart = true, lzma2Replay = replay)
            entries.forEachIndexed { j, entry ->
                projected += entry.copy(memberStartOffset = p.packed, dataOffset = p.packed,
                    memberEndOffset = q.packed, sevenZ = projectedFolder, substream = j)
            }
        }
        var previousSize = archive.archiveSize
        var previousBoundary = end - 1
        var cutImages = previousSize
        for (i in count - 1 downTo 1) {
            checkCancelled()
            val p = cuts[i]
            val idx = try { LowSpaceSevenZ.index(projected.subList(0, p.file)) }
            catch (e: LowSpaceException) {
                if (e.failure != LowSpaceFailure.SOLID_ARCHIVE_UNSUPPORTED) throw e
                return archive
            }
            val nextSize = p.packed + tails[i].size + idx.size
            cutImages += nextSize
            if (idx.size >= 65536 || nextSize >= previousSize || cutImages > MAX_CUT_IMAGES ||
                previousSize - nextSize < (previousBoundary - p.packed - (tails[i].size - 1)).coerceAtLeast(0)) return archive
            previousSize = nextSize
            previousBoundary = p.packed
        }
        return StoredArchive(projected, archive.archiveSize,
            sevenZHeaderKdf = archive.sevenZHeaderKdf, sevenZIndexProof = proof)
    }

    /** Coalesce whole groups rather than admit quadratic dictionary replay
     * or journal verification work for archives containing many tiny files. */
    private fun bounded(points: List<Point>, filtered: Boolean): List<Point>? {
        var selected = points
        while (selected.size >= 3) {
            if (selected.lastIndex <= MAX_GROUPS) {
                var replay = 0L
                var from = selected.first()
                var images = 0L
                for (i in 0 until selected.lastIndex) {
                    if (!filtered && selected[i].reset && selected[i].carry == 0) from = selected[i]
                    replay += selected[i + 1].plain - from.plain
                    images += selected[i + 1].packed
                }
                if (replay <= MAX_REPLAY && images <= MAX_CUT_IMAGES) return selected
            }
            selected = selected.filterIndexed { i, _ -> i % 2 == 0 || i == selected.lastIndex }
        }
        return null
    }

    private fun boundaries(source: RandomAccessSource, start: Long, end: Long,
                           sizes: List<Long>, allowCarry: Boolean, checkCancelled: () -> Unit): List<Point>? {
        val offsets = LongArray(sizes.size + 1)
        for (i in sizes.indices) offsets[i + 1] = offsets[i] + sizes[i]
        val points = ArrayList<Point>()
        val bridges = ArrayList<Point>()
        val widerBridges = ArrayList<Point>()
        var cursor = start
        var decoded = 0L
        var chunks = 0
        val buf = ByteArray(6)
        fun be16(i: Int) = ((buf[i].toInt() and 255) shl 8) or (buf[i + 1].toInt() and 255)
        while (cursor < end && chunks++ < MAX_CHUNKS) {
            checkCancelled()
            source.readFully(cursor, buf, 0, 1)
            val c = buf[0].toInt() and 255
            if (c == 0) {
                if (cursor != end - 1 || decoded != offsets.last()) return null
                // Preserve all existing exact profiles, including their WAL
                // geometry. Bridging is only a fallback for an otherwise
                // indivisible folder, never extra I/O for an exact profile.
                val selected = if (points.size >= 2) points else {
                    // Existing exact and legacy-bridge geometries must not
                    // change: a pending reversible cut re-derives its entire
                    // carry and index from the reconstructed original.
                    val candidates = bridges.ifEmpty { widerBridges }
                    if (candidates.isEmpty()) return null
                    ArrayList<Point>().apply { add(points.first()); addAll(candidates) }
                }
                selected += Point(sizes.size, decoded, cursor, false)
                return selected
            }
            val reset = c == 1 || c >= 224
            if (cursor == start && !reset) return null
            val file = offsets.binarySearch(decoded)
            if (file >= 0) points += Point(file, decoded, cursor, reset)
            val head: Int
            val packed: Long
            val plain: Long
            if (c == 1 || c == 2) {
                head = 3
                if (head > end - cursor) return null
                source.readFully(cursor + 1, buf, 1, head - 1)
                plain = be16(1) + 1L
                packed = plain
            } else if (c >= 128) {
                head = if (c >= 192) 6 else 5
                if (head > end - cursor) return null
                source.readFully(cursor + 1, buf, 1, head - 1)
                plain = ((c and 31).toLong() shl 16) + be16(1) + 1
                packed = be16(3) + 1L
            } else return null
            if (packed > end - cursor - head || plain > offsets.last() - decoded) return null
            if (allowCarry && cursor != start && file < 0) {
                val next = -file - 1
                if (next < sizes.size) {
                    val carry = offsets[next] - decoded
                    if (carry in 1L..MAX_CARRY.toLong() && carry < plain) {
                        val candidate = Point(next, offsets[next], cursor, false, carry.toInt())
                        if (carry <= LEGACY_MAX_CARRY) bridges += candidate
                        else widerBridges += candidate
                    }
                }
            }
            cursor += head + packed
            decoded += plain
        }
        return null
    }

    /** Capture or verify disjoint SHA-256 spans on the decoder's actual reads.
     * Only the closing tail is virtual on replay. Original preflight checks the
     * real EOS, plus the original PackInfo CRC including that byte if present. */
    private class PackedView(private val source: RandomAccessSource, private val spans: List<Span>,
                             private val capture: MutableList<Span>? = null,
                             expectedCrc: Long? = null, private val tail: ByteArray = eos) : RandomAccessSource {
        private val whole = expectedCrc?.let { CRC32() }
        private val expected = expectedCrc
        private val hash = sha256Digest()
        private val crc = CRC32()
        private var index = 0
        private var at = spans.first().start
        private val end = spans.last().end
        override val length get() = end + tail.size
        val finished get() = at == length

        override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
            if (offset != at || count <= 0 || count.toLong() > length - at) changed()
            val physical = minOf(count.toLong(), (end - at).coerceAtLeast(0)).toInt()
            if (physical > 0) source.readFully(at, buffer, dstOffset, physical)
            var pos = dstOffset
            while (pos < dstOffset + physical) {
                val span = spans[index]
                val n = minOf((dstOffset + physical - pos).toLong(), span.end - at).toInt()
                if (n <= 0) changed()
                hash.update(buffer, pos, n)
                if (capture != null) crc.update(buffer, pos, n)
                whole?.update(buffer, pos, n)
                pos += n
                at += n
                if (at == span.end) {
                    val actual = hash.digest().toHex()
                    if (capture != null) {
                        capture += span.copy(sha = actual, crc = crc.value)
                        crc.reset()
                    } else if (actual != span.sha) changed()
                    index++
                }
            }
            if (count != physical) {
                if (at < end || index != spans.size) changed()
                if (capture != null) {
                    if (at != end || count - physical != 1) changed()
                    source.readFully(end, buffer, pos, 1)
                    if (buffer[pos] != 0.toByte()) changed()
                    whole?.update(0)
                    if (whole != null && whole.value != expected) invalid()
                } else {
                    val off = (at - end).toInt()
                    tail.copyInto(buffer, pos, off, off + count - physical)
                }
                at += count - physical
            }
        }
        override fun close() = Unit
    }

    fun decodeGroup(source: RandomAccessSource, folder: SevenZFolder, size: Long,
                    expectedCrc: Long?, checkCancelled: () -> Unit,
                    consume: (ByteArray, Int, Int) -> Unit) {
        val replay = checkNotNull(folder.lzma2Replay)
        val view = PackedView(source, replay.spans, tail = replay.tail)
        var skip = replay.skip
        val crc = CRC32()
        MoltStream.decode(view, replay.spans.first().start, view.length, replay.skip + size,
            null, checkNotNull(folder.streamCodec), checkCancelled, sevenZ = folder) { bytes, off, len ->
            val ignore = minOf(skip, len.toLong()).toInt()
            skip -= ignore
            if (ignore != len) {
                crc.update(bytes, off + ignore, len - ignore)
                consume(bytes, off + ignore, len - ignore)
            }
        }
        if (!view.finished || skip != 0L || crc.value != expectedCrc) invalid()
    }

    private fun invalid(): Nothing = throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED,
        "LZMA2 prefix does not reproduce the original solid members")
    private fun changed(): Nothing = throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED,
        "LZMA2 source evidence changed")

    private fun unpackSizes(folder: SevenZFolder, size: Long): ByteArray {
        val n = LowSpaceSevenZ.encodedSize(size)
        return if (folder.streamFilters.isEmpty()) n else n + n
    }

    /** The retained physical prefix remains ONE real packed stream, including
     * the original filter chain. Only the last retained group has a physical tail. */
    fun retainedEntries(entries: List<StoredMember>): List<StoredMember> {
        if (entries.firstOrNull()?.sevenZ?.lzma2Restart != true) return entries
        val first = entries.first()
        val last = entries.last()
        val folder = checkNotNull(first.sevenZ)
        val tail = checkNotNull(last.sevenZ?.lzma2Replay).tail
        val retained = folder.copy(unpackSizes = unpackSizes(folder, entries.sumOf { it.size }),
            sizes = entries.map { it.size }, compressedSize = last.memberEndOffset - first.dataOffset + tail.size,
            packedCrcs = emptyList(), restartPackedSha = null, lzma2Restart = false, lzma2Replay = null)
        return entries.mapIndexed { i, member ->
            member.copy(memberStartOffset = first.dataOffset, dataOffset = first.dataOffset,
                memberEndOffset = last.memberEndOffset + tail.size, sevenZ = retained, substream = i)
        }
    }
}
