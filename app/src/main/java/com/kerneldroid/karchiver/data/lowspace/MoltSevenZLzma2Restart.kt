package com.kerneldroid.karchiver.data.lowspace

import java.util.zip.CRC32

/**
 * One unencrypted, unfiltered LZMA2 solid folder. Each file must line up with
 * a full dictionary reset (not merely a range-coder/properties reset).
 * Raw chunks have no end marker between files. A virtual 0x00 is supplied
 * only to the bounded decoder, and a real marker is written before the
 * retained single-folder index in the cut transaction.
 */
internal object MoltSevenZLzma2Restart {
    private const val MAX_PACKED = 64L * 1024 * 1024
    private const val MAX_OUTPUT = 256L * 1024 * 1024
    private const val MAX_MEMBERS = 64
    private const val MAX_CHUNKS = 65536

    fun project(source: RandomAccessSource, archive: StoredArchive, limits: LowSpaceLimits,
                checkCancelled: () -> Unit): StoredArchive {
        val members = archive.entries
        if (archive.archiveSize > MAX_PACKED || archive.sevenZHeaderKdf != null ||
            members.size !in 2..MAX_MEMBERS || members.sumOf { it.size } > MAX_OUTPUT) return archive
        val folder = members.first().sevenZ ?: return archive
        val codec = folder.streamCodec ?: return archive
        val definition = folder.definition
        if (codec !in 4096..33554432 || definition.size != 5 ||
            !definition.copyOfRange(0, 4).contentEquals(byteArrayOf(1, 0x21, 0x21, 1))) return archive
        val property = definition[4].toInt() and 255
        if (property > 26 || ((2 or (property and 1)) shl (property / 2 + 11)) != codec ||
            folder.direct || folder.streamAes != null || folder.streamFilters.isNotEmpty() ||
            folder.streamFilter != 0 || folder.codecProperties.isNotEmpty() ||
            folder.packedParts.isNotEmpty() || folder.packedCrcs.any { it != null } ||
            folder.bcj2Plan.isNotEmpty() || folder.bcj2Aes.isNotEmpty() ||
            folder.sizes != members.map { it.size }) return archive
        val start = members.first().dataOffset
        val end = members.first().memberEndOffset
        val proof = archive.sevenZIndexProof ?: return archive
        if (start != LowSpaceSevenZ.PREFIX_SIZE.toLong() || end != proof.metadataOffset ||
            end <= start || members.withIndex().any { (i, m) -> m.isDirectory || m.encrypted || m.crc32 == null ||
                m.size <= 0L || m.sevenZ !== folder || m.substream != i ||
                m.dataOffset != start || m.memberStartOffset != start || m.memberEndOffset != end }) return archive
        val cuts = boundaries(source, start, end, members.map { it.size }, checkCancelled) ?: return archive
        val projected = ArrayList<StoredMember>(members.size)
        for ((i, member) in members.withIndex()) {
            checkCancelled()
            val at = cuts[i]
            val stop = cuts[i+1]
            try {
                LowSpaceZipFormat.checkCompressionRatio(member.relativePath, stop - at, member.size, limits)
            } catch (e: LowSpaceException) {
                if (e.failure != LowSpaceFailure.RATIO_LIMIT_EXCEEDED) throw e
                return archive
            }
            val virtual = TerminalSource(source, at, stop)
            try {
                MoltStream.decode(virtual, at, stop+1, member.size, member.crc32, codec,
                    checkCancelled, sevenZ = folder) { _, _, _ -> }
            } catch (e: LowSpaceException) {
                checkCancelled()
                if (e.failure == LowSpaceFailure.VERIFY_FAILED) return archive
                throw e
            }
            val single = folder.copy(unpackSizes = LowSpaceSevenZ.encodedSize(member.size),
                sizes = emptyList(), blockCrc = checkNotNull(member.crc32), compressedSize = stop-at,
                packedCrcs = listOf(virtual.packedCrc), restartPackedSha = virtual.packedSha,
                lzma2Restart = true)
            projected += member.copy(memberStartOffset = at, dataOffset = at, memberEndOffset = stop,
                sevenZ = single, substream = 0)
        }
        // Credit only physical bytes actually retired, not the virtual EOS.
        // Require every possible projected prefix to keep its tail no larger
        // than the preceding index + marker; the old physical extents then
        // conservatively fund each succeeding cut.
        var previousSize = archive.archiveSize
        var previousBoundary = end-1
        for (n in projected.lastIndex downTo 1) {
            checkCancelled()
            val idx = try { LowSpaceSevenZ.index(projected.take(n)) }
            catch (e: LowSpaceException) {
                if (e.failure != LowSpaceFailure.SOLID_ARCHIVE_UNSUPPORTED) throw e
                return archive
            }
            val boundary = cuts[n]
            val nextSize = boundary + 1 + idx.size
            if (idx.size >= 65536 || nextSize >= previousSize ||
                previousSize-nextSize < previousBoundary-boundary) return archive
            previousSize = nextSize
            previousBoundary = boundary
        }
        return StoredArchive(projected, archive.archiveSize,
            sevenZHeaderKdf = archive.sevenZHeaderKdf, sevenZIndexProof = archive.sevenZIndexProof)
    }

    private fun boundaries(source: RandomAccessSource, start: Long, end: Long,
                           sizes: List<Long>, checkCancelled: () -> Unit): LongArray? {
        val cuts = LongArray(sizes.size+1) { -1L }
        val offsets = LongArray(sizes.size+1)
        for (i in sizes.indices) offsets[i+1] = offsets[i] + sizes[i]
        var cursor = start
        var decoded = 0L
        var target = 0
        var chunks = 0
        val buf = ByteArray(6)
        fun u8(i: Int) = buf[i].toInt() and 255
        fun be16(i: Int) = (u8(i) shl 8) or u8(i+1)
        while (cursor < end && chunks++ < MAX_CHUNKS) {
            checkCancelled()
            source.readFully(cursor, buf, 0, 1)
            val c = u8(0)
            if (c == 0) {
                if (cursor != end-1 || decoded != offsets.last() || target != sizes.size) return null
                cuts[target] = cursor
                return cuts
            }
            // target may equal sizes.size while the last member still has
            // more chunks. Only extra data after its exact end is invalid.
            if (decoded == offsets.last()) return null
            if (target < sizes.size && decoded == offsets[target]) {
                if (c != 1 && c < 224) return null
                cuts[target++] = cursor
            }
            val head: Int
            val packed: Long
            val plain: Long
            if (c == 1 || c == 2) {
                head = 3
                if (head > end-cursor) return null
                source.readFully(cursor+1, buf, 1, head-1)
                plain = be16(1)+1L
                packed = plain
            } else if (c >= 128) {
                head = if (c >= 192) 6 else 5
                if (head > end-cursor) return null
                source.readFully(cursor+1, buf, 1, head-1)
                plain = ((c and 31).toLong() shl 16) + be16(1) + 1
                packed = be16(3)+1L
            } else return null
            if (packed > end-cursor-head || plain > offsets[target]-decoded) return null
            cursor += head+packed
            decoded += plain
        }
        return null
    }

    /** Only the final virtual byte can lie outside the physical member extent.
     * Check actual bytes on the decoder's own sequential read path, including
     * the reset control and optional prior proof, before permitting its EOS. */
    class TerminalSource(private val source: RandomAccessSource, private val start: Long,
                         private val end: Long, private val expected: String? = null) : RandomAccessSource {
        private val hash = sha256Digest()
        private val crc = CRC32()
        private var at = start
        private var sha: String? = null
        val packedSha: String get() = checkNotNull(sha)
        val packedCrc: Long get() = crc.value
        override val length: Long get() = end+1
        override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
            if (offset != at || count <= 0 || count.toLong() > length-at) changed()
            val n = minOf(count.toLong(), end-at).toInt()
            if (n > 0) {
                source.readFully(at, buffer, dstOffset, n)
                if (at == start) {
                    val c = buffer[dstOffset].toInt() and 255
                    if (c != 1 && c < 224) changed()
                }
                hash.update(buffer, dstOffset, n)
                crc.update(buffer, dstOffset, n)
                at += n
            }
            if (count > n) {
                if (at != end || count-n != 1) changed()
                val actual = hash.digest().toHex()
                if (expected != null && expected != actual) changed()
                sha = actual
                buffer[dstOffset+n] = 0
                at++
            }
        }
        override fun close() = Unit
        private fun changed(): Nothing = throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED,
            "LZMA2 restart evidence changed")
    }

    /** Regroup the unchanged physical prefix as ONE real packed stream.
     * Intermediate virtual terminators never enter the new archive. */
    fun retainedEntries(entries: List<StoredMember>): List<StoredMember> {
        if (entries.firstOrNull()?.sevenZ?.lzma2Restart != true) return entries
        val first = entries.first()
        val last = entries.last()
        val folder = checkNotNull(first.sevenZ)
        val retained = folder.copy(unpackSizes = LowSpaceSevenZ.encodedSize(entries.sumOf { it.size }),
            sizes = entries.map { it.size }, compressedSize = last.memberEndOffset-first.dataOffset+1,
            packedCrcs = emptyList(), restartPackedSha = null, lzma2Restart = false)
        return entries.mapIndexed { i, member ->
            member.copy(memberStartOffset = first.dataOffset, dataOffset = first.dataOffset,
                memberEndOffset = last.memberEndOffset+1, sevenZ = retained, substream = i)
        }
    }
}
