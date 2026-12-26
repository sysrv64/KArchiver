package com.kerneldroid.karchiver.data.lowspace

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32

/**
 * Project a narrow, independently decodable solid 7-Zip ZS Brotli profile.
 * The published zstdmt format has a 16-byte frame header; its size hint is
 * never evidence of decoded geometry. Every member must be exactly one
 * complete frame and pass its original declared length and CRC. No filters,
 * AES, outer packed CRC or shared decoder can cross a projected boundary.
 * Other folders retain their original atomic semantics.
 */
internal object MoltSevenZBrotliRestart {
    const val MAX_PACKED = 64L * 1024 * 1024
    private const val MAX_PROOF_OUTPUT = 256L * 1024 * 1024
    private const val MAX_MEMBERS = 64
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
        // The existing trailer writer emits these small indexes verbatim.
        // Prove every proper retained prefix shrinks, even if the original
        // index was encoded or its output metadata unusually large.
        var previousSize = archive.archiveSize
        for (retained in projected.lastIndex downTo 1) {
            checkCancelled()
            val index = try { LowSpaceSevenZ.index(projected.subList(0, retained)) }
            catch (e: LowSpaceException) {
                if (e.failure != LowSpaceFailure.SOLID_ARCHIVE_UNSUPPORTED) throw e
                return archive
            }
            val nextSize = projected[retained].dataOffset + index.size
            if (index.size >= 64 * 1024 || nextSize >= previousSize) return archive
            previousSize = nextSize
        }
        return StoredArchive(projected, archive.archiveSize,
            sevenZHeaderKdf = archive.sevenZHeaderKdf, sevenZIndexProof = archive.sevenZIndexProof)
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
            folder.packedParts.isNotEmpty() || folder.packedCrcs.any { it != null } ||
            folder.bcj2Plan.isNotEmpty() || folder.bcj2Aes.isNotEmpty() ||
            members.withIndex().any { (i, m) -> m.isDirectory || m.encrypted || m.size <= 0L ||
                m.crc32 == null || m.sevenZ !== folder || m.substream != i ||
                m.dataOffset != first.dataOffset || m.memberEndOffset != end }) return null

        // First check all geometry with cheap fixed-size reads. No member's
        // length is accepted solely on the frame header's allocation hint.
        data class Frame(val member: StoredMember, val at: Long, val end: Long, val header: ByteArray)
        val frames = ArrayList<Frame>(members.size)
        var at = first.dataOffset
        for (member in members) {
            checkCancelled()
            if (end - at < FRAME_HEADER) return null
            val header = LowSpaceZipFormat.readBytes(source, at, FRAME_HEADER)
            val fields = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
            if (fields.int != FRAME_MAGIC || fields.int != 8) return null
            val packed = fields.int.toLong() and 0xffffffffL
            if ((fields.short.toInt() and 0xffff) != 0x5242) return null
            val hint = fields.short.toInt() and 0xffff
            if (packed <= 0 || packed > end - at - FRAME_HEADER || hint <= 0 ||
                member.size > hint * 65536L || member.size <= (hint - 1) * 65536L) return null
            val frameEnd = at + FRAME_HEADER + packed
            try { LowSpaceZipFormat.checkCompressionRatio(member.relativePath, frameEnd - at, member.size, limits) }
            catch (e: LowSpaceException) {
                if (e.failure != LowSpaceFailure.RATIO_LIMIT_EXCEEDED) throw e
                return null // A projected member must remain admissible when reopened.
            }
            frames += Frame(member, at, frameEnd, header)
            at = frameEnd
        }
        if (at != end) return null

        val result = ArrayList<StoredMember>(members.size)
        for (frame in frames) {
            checkCancelled()
            val m = frame.member
            val sha = sha256Digest()
            val packedCrc = CRC32()
            var read = frame.at
            // Bind exactly the bytes consumed by the successful decoder, not
            // a later reread. Check the probed header on that same read path.
            val witness = object : RandomAccessSource {
                override val length: Long get() = source.length
                override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
                    checkCancelled()
                    if (offset != read || count <= 0 || count.toLong() > frame.end - offset) changed()
                    source.readFully(offset, buffer, dstOffset, count)
                    val headerBytes = minOf(count.toLong(), (frame.at + FRAME_HEADER - offset).coerceAtLeast(0)).toInt()
                    for (j in 0 until headerBytes) {
                        if (buffer[dstOffset+j] != frame.header[(offset-frame.at).toInt()+j]) changed()
                    }
                    sha.update(buffer, dstOffset, count)
                    packedCrc.update(buffer, dstOffset, count)
                    read += count
                }
                override fun close() = Unit
            }
            try {
                MoltStream.decode(witness, frame.at, frame.end, m.size, m.crc32, -23,
                    checkCancelled, sevenZ = folder) { _, _, _ -> }
            } catch (e: LowSpaceException) {
                checkCancelled()
                // Nonaligned streams keep their original full-folder path.
                if (e.failure == LowSpaceFailure.VERIFY_FAILED) return null
                throw e
            }
            if (read != frame.end) changed()
            val single = folder.copy(unpackSizes = LowSpaceSevenZ.encodedSize(m.size), sizes = emptyList(),
                blockCrc = checkNotNull(m.crc32), compressedSize = frame.end - frame.at,
                packedCrcs = listOf(packedCrc.value), restartPackedSha = sha.digest().toHex())
            result += m.copy(memberStartOffset = frame.at, dataOffset = frame.at,
                memberEndOffset = frame.end, sevenZ = single, substream = 0)
        }
        return result
    }

    /** Bind the full original source using the exact frame proof and index
     * commitments. The transaction's subsequent full-source pass must match
     * this digest before it can create a cut WAL. */
    fun bindSource(source: RandomAccessSource, archive: StoredArchive, checkCancelled: () -> Unit): String? {
        val frames = archive.entries.filter { it.sevenZ?.restartPackedSha != null }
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
        scan(index.metadataOffset)
        scan(index.sourceSize, index.metadataSha)
        if (source.length != index.sourceSize) changed()
        return all.digest().toHex()
    }

    private fun changed(): Nothing = throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED,
        "7z Brotli restart evidence changed")
}
