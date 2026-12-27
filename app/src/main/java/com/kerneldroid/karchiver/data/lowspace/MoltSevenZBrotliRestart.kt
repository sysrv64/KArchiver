package com.kerneldroid.karchiver.data.lowspace

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32

/**
 * Project a narrow, independently decodable solid 7-Zip ZS Brotli profile.
 * The published zstdmt format has a 16-byte frame header; its size hint is
 * never evidence of decoded geometry. Each projected group must contain only complete
 * frames and complete members. Every member must pass its original length and CRC. No filters,
 * AES or shared decoder state may cross a projected boundary.
 * Other folders retain their original atomic semantics.
 */
internal object MoltSevenZBrotliRestart {
    // The journal reader shares this absolute scan cap. Larger archives only
    // qualify when the sum of possible retained-prefix lengths is bounded.
    const val MAX_PACKED = 256L * 1024 * 1024
    private const val MAX_PREFIX_WORK = 4L * 1024 * 1024 * 1024
    private const val MAX_PROOF_OUTPUT = 1024L * 1024 * 1024
    private const val MAX_MEMBERS = 4096
    private const val MAX_GROUPS = 64
    private const val MAX_FRAMES = 256
    private const val FRAME_HEADER = 16
    private const val FRAME_MAGIC = 0x184d2a50

    fun project(source: RandomAccessSource, archive: StoredArchive, limits: LowSpaceLimits,
                checkCancelled: () -> Unit): StoredArchive {
        // One original solid folder only. This keeps inspection/recovery
        // deterministic, and permits proving every possible retained index
        // will be strictly smaller instead of growing an unrelated archive.
        val members = archive.entries
        if (archive.archiveSize > MAX_PACKED || archive.sevenZHeaderKdf != null ||
            members.size !in 2..MAX_MEMBERS || members.sumOf { it.size } > MAX_PROOF_OUTPUT) return archive
        val folder = members.first().sevenZ ?: return archive
        if (folder.streamCodec != -23 || folder.sizes.size != members.size) return archive
        val projected = prove(source, members, folder, limits, checkCancelled) ?: return archive
        if (!permitsRewrites(projected, archive.archiveSize, checkCancelled)) return archive
        return StoredArchive(projected, archive.archiveSize,
            sevenZHeaderKdf = archive.sevenZHeaderKdf, sevenZIndexProof = archive.sevenZIndexProof)
    }

    internal fun permitsRewrites(projected: List<StoredMember>, originalSize: Long, checkCancelled: () -> Unit): Boolean {
        // The existing trailer writer emits these small indexes verbatim.
        // Prove every proper retained prefix shrinks, even if the original
        // index was encoded or its output metadata unusually large.
        var previousSize = originalSize
        var cutImageBytes = previousSize
        for (retained in projected.lastIndex downTo 1) {
            if (projected[retained].substream != 0) continue
            checkCancelled()
            val index = try { LowSpaceSevenZ.index(projected.subList(0, retained)) }
            catch (e: LowSpaceException) {
                if (e.failure != LowSpaceFailure.SOLID_ARCHIVE_UNSUPPORTED) throw e
                return false
            }
            val nextSize = projected[retained].dataOffset + index.size
            if (index.size >= 64 * 1024 || nextSize >= previousSize) return false
            cutImageBytes += nextSize
            if (cutImageBytes > MAX_PREFIX_WORK) return false
            previousSize = nextSize
        }
        return true
    }

    private fun prove(source: RandomAccessSource, members: List<StoredMember>, folder: SevenZFolder,
                      limits: LowSpaceLimits, checkCancelled: () -> Unit): List<StoredMember>? {
        val first = members.first()
        val end = first.memberEndOffset
        // The simple coder definition is mandatory, not inferred from a
        // convenient integer codec tag. Do not reinterpret filters or AES.
        val props = folder.codecProperties
        val simple = byteArrayOf(1, 0x24, 4, 0xf7.toByte(), 0x11, 2, 3) + props
        if (folder.direct || props.size != 3 || !folder.definition.contentEquals(simple) ||
            folder.streamAes != null || folder.streamFilters.isNotEmpty() || folder.streamFilter != 0 ||
            folder.packedParts.isNotEmpty() || folder.packedCrcs.size > 1 ||
            folder.bcj2Plan.isNotEmpty() || folder.bcj2Aes.isNotEmpty() ||
            members.withIndex().any { (i, m) -> m.isDirectory || m.encrypted || m.size <= 0L ||
                m.crc32 == null || m.sevenZ !== folder || m.substream != i ||
                m.dataOffset != first.dataOffset || m.memberEndOffset != end }) return null

        val groups = locate(source, members, first.dataOffset, end, limits, checkCancelled) ?: return null
        val result = ArrayList<StoredMember>(members.size)
        val decodedFolderCrc = CRC32()
        val expectedPacked = folder.packedCrcs.singleOrNull()
        val originalPacked = if (expectedPacked != null) CRC32() else null
        for (g in groups) {
            checkCancelled()
            val entries = members.subList(g.first, g.until)
            val sha = sha256Digest()
            val packedCrc = CRC32()
            var read = g.start
            // Bind the packed evidence to the successful decoder read. The
            // first header establishes framed (not raw Brotli) mode. Internal
            // frame headers are checked by the decoder; we never cut inside g.
            val witness = object : RandomAccessSource {
                override val length: Long get() = source.length
                override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
                    checkCancelled()
                    if (offset != read || count <= 0 || count.toLong() > g.end - offset) changed()
                    source.readFully(offset, buffer, dstOffset, count)
                    val headerBytes = minOf(count.toLong(), (g.start + FRAME_HEADER - offset).coerceAtLeast(0)).toInt()
                    for (j in 0 until headerBytes) {
                        if (buffer[dstOffset + j] != g.header[(offset - g.start).toInt() + j]) changed()
                    }
                    sha.update(buffer, dstOffset, count)
                    packedCrc.update(buffer, dstOffset, count)
                    originalPacked?.update(buffer, dstOffset, count)
                    read += count
                }
                override fun close() = Unit
            }
            val groupCrc = CRC32()
            val rawSize = entries.sumOf { it.size }
            var pos = 0
            var inMember = 0L
            val fileCrc = CRC32()
            try {
                MoltStream.decode(witness, g.start, g.end, rawSize, null, -23, checkCancelled, sevenZ = folder) { bytes, off, len ->
                    groupCrc.update(bytes, off, len)
                    decodedFolderCrc.update(bytes, off, len)
                    var at = off
                    while (at < off + len) {
                        val member = entries[pos]
                        val n = minOf((off + len - at).toLong(), member.size - inMember).toInt()
                        fileCrc.update(bytes, at, n)
                        inMember += n
                        at += n
                        if (inMember == member.size) {
                            if (fileCrc.value != member.crc32) throw LowSpaceException(
                                LowSpaceFailure.VERIFY_FAILED, "7z restart substream CRC mismatch")
                            inMember = 0L
                            fileCrc.reset()
                            pos++
                        }
                    }
                }
            } catch (e: LowSpaceException) {
                checkCancelled()
                if (e.failure == LowSpaceFailure.VERIFY_FAILED) return null
                throw e
            }
            if (read != g.end || pos != entries.size || inMember != 0L) changed()
            val projectedFolder = folder.copy(unpackSizes = LowSpaceSevenZ.encodedSize(rawSize),
                sizes = if (entries.size == 1) emptyList() else entries.map { it.size },
                blockCrc = groupCrc.value, compressedSize = g.end - g.start,
                packedCrcs = listOf(packedCrc.value), restartPackedSha = sha.digest().toHex())
            entries.forEachIndexed { i, member ->
                result += member.copy(memberStartOffset = g.start, dataOffset = g.start,
                    memberEndOffset = g.end, sevenZ = projectedFolder, substream = i)
            }
        }
        if (decodedFolderCrc.value != folder.blockCrc || originalPacked?.value != expectedPacked) return null
        return result
    }

    private data class Group(val first: Int, val until: Int, val start: Long, val end: Long, val header: ByteArray)

    /** Headers supply candidate intersections only. A frame may cover multiple
     * complete files; a file may span multiple frames. Accept a candidate only
     * after strict group decoding above. Ambiguity never warrants a guessed
     * cut. Bounds cap header probes, proof output, and retained-index rewrites. */
    private fun locate(source: RandomAccessSource, members: List<StoredMember>, start: Long, end: Long,
                       limits: LowSpaceLimits, checkCancelled: () -> Unit): List<Group>? {
        val ends = LongArray(members.size + 1)
        for (i in members.indices) ends[i + 1] = ends[i] + members[i].size
        data class Frame(val at: Long, val end: Long, val min: Long, val max: Long, val header: ByteArray)
        val frames = ArrayList<Frame>()
        var at = start
        while (at < end) {
            checkCancelled()
            if (frames.size == MAX_FRAMES || end - at < FRAME_HEADER) return null
            val header = LowSpaceZipFormat.readBytes(source, at, FRAME_HEADER)
            val fields = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
            if (fields.int != FRAME_MAGIC || fields.int != 8) return null
            val packed = fields.int.toLong() and 0xffffffffL
            if ((fields.short.toInt() and 0xffff) != 0x5242) return null
            val hint = fields.short.toInt() and 0xffff
            if (packed == 0L || packed > end - at - FRAME_HEADER || hint == 0) return null
            val next = at + FRAME_HEADER + packed
            frames += Frame(at, next, (hint - 1) * 65536L + 1, hint * 65536L, header)
            at = next
        }
        // Keep the former one-to-one candidate ordering for old cut journals,
        // including small files for which multiple sizes fit a 64 KiB hint.
        val singles = frames.size == members.size && members.size <= MAX_GROUPS &&
            frames.indices.all { members[it].size in frames[it].min..frames[it].max }
        val groups = ArrayList<Group>()
        var firstMember = 0
        var firstFrame = 0
        var lo = 0L
        var hi = 0L
        var bytesLeftMax = frames.sumOf { it.max }
        for ((f, frame) in frames.withIndex()) {
            // A rounded hint is only a locator. The total can further narrow
            // the range when even all remaining frame maxima barely fit.
            lo += frame.min
            hi += frame.max
            bytesLeftMax -= frame.max
            val low = maxOf(lo, ends.last() - bytesLeftMax)
            val k = ends.binarySearch(low, firstMember + 1, ends.size)
            val candidate = if (k >= 0) k else -k - 1
            val until = when {
                singles -> f + 1
                frame.end == end -> if (ends.last() in lo..hi) members.size else return null
                candidate < members.size && ends[candidate] <= hi && ends[candidate + 1] > hi -> candidate
                else -> continue
            }
            val groupStart = frames[firstFrame].at
            try {
                LowSpaceZipFormat.checkCompressionRatio(members[firstMember].relativePath,
                    frame.end - groupStart, ends[until] - ends[firstMember], limits)
            } catch (e: LowSpaceException) {
                if (e.failure == LowSpaceFailure.RATIO_LIMIT_EXCEEDED) return null
                throw e
            }
            if (groups.size >= MAX_GROUPS) return null
            groups += Group(firstMember, until, groupStart, frame.end, frames[firstFrame].header)
            firstMember = until
            firstFrame = f + 1
            lo = ends[until]
            hi = lo
        }
        return groups.takeIf { firstMember == members.size && it.size >= 2 }
    }

    /** Bind the full original source using the exact frame proof and index
     * commitments. The transaction's subsequent full-source pass must match
     * this digest before it can create a cut WAL. */
    fun bindSource(source: RandomAccessSource, archive: StoredArchive, checkCancelled: () -> Unit): String? {
        val frames = archive.entries.filter { it.substream == 0 && it.sevenZ?.restartPackedSha != null }
        if (frames.isEmpty()) return null
        val index = checkNotNull(archive.sevenZIndexProof)
        if (source.length != index.sourceSize || index.sourceSize > MAX_PACKED) changed()
        val all = sha256Digest()
        val buffer = ByteArray(65536)
        var at = 0L
        fun scan(end: Long, expected: String? = null) {
            if (at > end || end > index.sourceSize) changed()
            val part = if (expected != null) sha256Digest() else null
            while (at < end) {
                checkCancelled()
                val count = minOf(buffer.size.toLong(), end - at).toInt()
                source.readFully(at, buffer, 0, count)
                all.update(buffer, 0, count)
                part?.update(buffer, 0, count)
                at += count
            }
            if (part != null && part.digest().toHex() != expected) changed()
        }
        scan(LowSpaceSevenZ.PREFIX_SIZE.toLong(), sha256Hex(index.prefix))
        for (member in frames) {
            scan(member.dataOffset)
            scan(member.memberEndOffset, member.sevenZ?.restartPackedSha)
        }
        if (frames.last().sevenZ?.lzma2Restart == true) {
            if (at != index.metadataOffset-1) changed()
            scan(index.metadataOffset, sha256Hex(byteArrayOf(0)))
        } else scan(index.metadataOffset)
        scan(index.sourceSize, index.metadataSha)
        if (source.length != index.sourceSize) changed()
        return all.digest().toHex()
    }

    private fun changed(): Nothing = throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED,
        "7z Brotli restart evidence changed")
}
