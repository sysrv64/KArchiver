package com.kerneldroid.karchiver.data.lowspace

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.StandardCharsets

internal data class StoredMember(
    val relativePath: String,
    val isDirectory: Boolean,
    /** Offset of the earliest attached prefix header (GNU L/K or POSIX x), or the ustar header itself. */
    val memberStartOffset: Long,
    /** Offset of the member's raw data payload. */
    val dataOffset: Long,
    val size: Long,
    /** Exclusive offset after the payload and any format padding. */
    val memberEndOffset: Long,
    val crc32: Long? = null,
    val rar29Compressed: Boolean = false,
    val rar5Encoded: Boolean = false,
    val encrypted: Boolean = false,
    val sevenZ: SevenZFolder? = null,
    val substream: Int = 0,
    val sevenZMetadata: SevenZMetadata? = null,
    /** RAR solid replay index within the most recent independently started
     * dictionary chain. Earlier chain records remain on the pinned source. */
    val rarReplayIndex: Int = -1,
    val rarReplayBytes: Long = 0,
    val rarReplayStart: Long = -1,
    /** GNU PAX sparse extents, in logical offset/length pairs. */
    val tarSparse: TarSparseLayout? = null
)

internal class TarSparseLayout(
    val dataOffset: Long,
    val logicalSize: Long,
    val extents: LongArray
)

internal class StoredArchive(
    val entries: List<StoredMember>,
    val archiveSize: Long,
    val rar5: Boolean = false,
    /** Exact validated RAR block-header/geometry commitment. No file payloads. */
    val rarStructureSha: String? = null,
    /** Exclusive end of the RAR5 main header and any leading archive comment. */
    val rar5EmptyBoundary: Long = LowSpaceRar5.PREFIX_SIZE,
    val rarUserMetadata: Boolean = false,
    val rarQuickOpen: LowSpaceRar5.QuickOpen? = null
)

private const val TAR_BLOCK = 512L
private const val TAR_BLOCK_INT = 512

/**
 * Clean-room uncompressed POSIX/GNU TAR parser for backward tail-truncating extraction.
 *
 * Groups GNU LongName and supported POSIX PAX headers with their following member so
 * truncation never orphans layout metadata. GNU PAX 0.1 and 1.0 sparse maps
 * are validated before extraction; other sparse dialects, links and multi-volume
 * layouts remain unsupported.
 */
internal object LowSpaceTarFormat {

    fun parse(
        source: RandomAccessSource,
        limits: LowSpaceLimits = LowSpaceLimits(),
        onMember: ((StoredMember) -> Unit)? = null
    ): StoredArchive {
        val forward = source as? MoltTarInput
        val fileSize = source.length
        var actualSize = fileSize
        if (fileSize < TAR_BLOCK * 2) {
            throw LowSpaceException(LowSpaceFailure.BAD_FORMAT, "File is too small to be a TAR archive")
        }
        val header = ByteArray(TAR_BLOCK_INT)
        val entries = ArrayList<StoredMember>()
        val seenFiles = HashSet<String>()
        var offset = 0L
        var terminated = false
        var totalUncompressed = 0L
        var totalSparseExtents = 0

        var pendingStartOffset: Long? = null
        var pendingGnuLongName: String? = null
        var pendingPaxLocal = HashMap<String, String>()

        while (offset + TAR_BLOCK <= fileSize) {
            source.readFully(offset, header, 0, TAR_BLOCK_INT)
            if (isAllZero(header)) {
                if (pendingStartOffset != null) {
                    throw LowSpaceException(LowSpaceFailure.BAD_FORMAT, "Incomplete TAR terminator")
                }
                if (forward != null) {
                    actualSize = forward.verifyTail(offset, MAX_END_PADDING)
                } else {
                    if (fileSize - offset < TAR_BLOCK * 2 || fileSize % TAR_BLOCK != 0L) {
                        throw LowSpaceException(LowSpaceFailure.BAD_FORMAT, "Incomplete TAR terminator")
                    }
                    if (fileSize - offset > MAX_END_PADDING) {
                        throw LowSpaceException(LowSpaceFailure.UNSUPPORTED_METHOD, "Excessive TAR end padding")
                    }
                    val padding = ByteArray(8192)
                    var pos = offset
                    while (pos < fileSize) {
                        val count = minOf(padding.size.toLong(), fileSize - pos).toInt()
                        source.readFully(pos, padding, 0, count)
                        if ((0 until count).any { padding[it] != 0.toByte() }) {
                            throw LowSpaceException(LowSpaceFailure.BAD_FORMAT, "Non-padding data follows the TAR terminator")
                        }
                        pos += count
                    }
                }
                terminated = true
                break
            }
            verifyChecksum(header, offset)
            val typeFlag = header[156].toInt().toChar()
            val headerSize = parseOctalOrBase256(header, 124, 12)
            if (headerSize < 0L) {
                throw LowSpaceException(LowSpaceFailure.BAD_FORMAT, "Invalid TAR entry size at offset $offset")
            }
            val dataOffset = offset + TAR_BLOCK
            when (typeFlag) {
                'L', 'x', 'g' -> {
                    if (pendingStartOffset == null) pendingStartOffset = offset
                    val maxMetadata = if (typeFlag == 'L') 64L * 1024 else 1024L * 1024
                    if (headerSize > maxMetadata) {
                        throw LowSpaceException(LowSpaceFailure.UNSUPPORTED_METHOD, "TAR metadata block exceeds safe size")
                    }
                    val nextOffset = dataOffset + alignUp512(headerSize)
                    if (nextOffset < dataOffset || nextOffset > fileSize) {
                        throw LowSpaceException(LowSpaceFailure.BAD_FORMAT, "Truncated TAR metadata block")
                    }
                    val data = LowSpaceZipFormat.readBytes(source, dataOffset, headerSize.toInt())
                    if (typeFlag == 'L') {
                        pendingGnuLongName = decodeUtf8(data, 0, data.size).trimEnd('\u0000')
                        if (pendingGnuLongName.isNullOrEmpty()) {
                            throw LowSpaceException(LowSpaceFailure.BAD_FORMAT, "Empty GNU LongName")
                        }
                    } else {
                        parsePaxRecords(data, global = typeFlag == 'g', out = pendingPaxLocal)
                    }
                    offset = nextOffset
                    continue
                }
                'K', '1', '2' -> {
                    throw LowSpaceException(LowSpaceFailure.SYMLINK, "Links inside TAR are not supported in low-space mode")
                }
                '0', '\u0000', '5', '7' -> Unit // POSIX contiguous files have regular inline data
                else -> {
                    throw LowSpaceException(LowSpaceFailure.UNSUPPORTED_METHOD, "Unsupported TAR entry type")
                }
            }

            val effectiveSize = pendingPaxLocal["size"]?.let { value ->
                value.takeIf { it.isNotEmpty() && it.all { c -> c in '0'..'9' } }?.toLongOrNull()
                    ?: throw LowSpaceException(LowSpaceFailure.BAD_FORMAT, "Invalid PAX size value")
            } ?: headerSize
            val effectivePadded = alignUp512(effectiveSize)
            val memberEnd = dataOffset + effectivePadded
            if (effectiveSize < 0L || memberEnd < dataOffset || memberEnd > fileSize) {
                throw LowSpaceException(LowSpaceFailure.BAD_FORMAT, "Truncated TAR member payload at offset $offset")
            }

            val sparseFieldCount = pendingPaxLocal.keys.count { it.startsWith("GNU.sparse.") }
            val sparse = if (sparseFieldCount != 0) {
                val sparseName = pendingPaxLocal["GNU.sparse.name"]
                val mapInHeader = sparseFieldCount == SPARSE_PAX_01_KEYS.size &&
                    SPARSE_PAX_01_KEYS.all { it in pendingPaxLocal }
                val mapInPayload = sparseFieldCount == SPARSE_PAX_10_KEYS.size &&
                    SPARSE_PAX_10_KEYS.all { it in pendingPaxLocal } &&
                    pendingPaxLocal["GNU.sparse.major"] == "1" && pendingPaxLocal["GNU.sparse.minor"] == "0"
                val paxPath = pendingPaxLocal["path"]
                val validFallback = paxPath == null || sparseName != null &&
                    (mapInHeader && gnuSparseAlias(paxPath, sparseName) ||
                        mapInPayload && gnuSparseTruncatedAlias(paxPath, sparseName, header))
                if (sparseName.isNullOrEmpty() || (!mapInHeader && !mapInPayload) ||
                    pendingGnuLongName != null || (typeFlag != '0' && typeFlag != '\u0000') ||
                    !validFallback
                ) throw LowSpaceException(LowSpaceFailure.UNSUPPORTED_METHOD, "Unsupported GNU sparse TAR layout")
                val logicalSize = decimal(pendingPaxLocal[if (mapInHeader) "GNU.sparse.size" else "GNU.sparse.realsize"])
                if (logicalSize > limits.maxEntryBytes || logicalSize > limits.maxTotalBytes - totalUncompressed) {
                    throw LowSpaceException(LowSpaceFailure.RATIO_LIMIT_EXCEEDED, "Sparse TAR logical size exceeds limits")
                }
                val remainingExtents = MAX_SPARSE_EXTENTS_TOTAL - totalSparseExtents
                val layout = if (mapInHeader) {
                    parseSparseHeaderMap(
                        dataOffset, effectiveSize, logicalSize, remainingExtents,
                        decimal(pendingPaxLocal["GNU.sparse.numblocks"]), pendingPaxLocal.getValue("GNU.sparse.map")
                    )
                } else parseSparseMap(source, dataOffset, effectiveSize, logicalSize, remainingExtents)
                layout.also {
                    totalSparseExtents += it.extents.size / 2
                    // Holes can encode enormous zero ranges in very few bytes.
                    // Keep the existing logical expansion limit before hashing/staging.
                    LowSpaceZipFormat.checkCompressionRatio(
                        sparseName, effectiveSize, logicalSize, limits
                    )
                }
            } else null
            val logicalSize = sparse?.logicalSize ?: effectiveSize
            val rawName = pendingPaxLocal["GNU.sparse.name"]
                ?: pendingPaxLocal["path"]
                ?: pendingGnuLongName
                ?: extractUstarName(header)
            val isDir = typeFlag == '5' || rawName.endsWith('/')
            if (sparse != null && isDir) throw invalidSparse("Sparse directory")
            if (isDir && effectiveSize != 0L) {
                throw LowSpaceException(LowSpaceFailure.BAD_FORMAT, "TAR directory has a data payload")
            }
            // GNU/bsdtar archiving "." stores a root directory and "./" before each child.
            // Strip just that POSIX spelling, then run the same path and collision checks.
            val normalized = if (typeFlag == '5' && (rawName == "." || rawName == "./")) {
                "" // The destination already represents this directory.
            } else {
                LowSpaceZipFormat.sanitizeRelativePath(rawName.removePrefix("./"), isDir)
                    ?: throw LowSpaceException(LowSpaceFailure.UNSAFE_PATH, "Unsafe TAR entry path: $rawName")
            }

            if (!isDir && normalized.isNotEmpty()) {
                val key = LowSpaceZipFormat.collisionKey(normalized)
                if (!seenFiles.add(key)) {
                    throw LowSpaceException(LowSpaceFailure.DUPLICATE_PATH, "Duplicate or NFC-colliding TAR path: $normalized")
                }
                if (logicalSize > limits.maxEntryBytes) {
                    throw LowSpaceException(LowSpaceFailure.RATIO_LIMIT_EXCEEDED, "TAR entry exceeds max size: $normalized")
                }
                totalUncompressed += logicalSize
                if (totalUncompressed < 0L || totalUncompressed > limits.maxTotalBytes) {
                    throw LowSpaceException(LowSpaceFailure.RATIO_LIMIT_EXCEEDED, "TAR archive exceeds max total size")
                }
            }

            if (entries.size >= limits.maxEntries) {
                throw LowSpaceException(LowSpaceFailure.RATIO_LIMIT_EXCEEDED, "TAR archive exceeds max entry count")
            }

            val memberStart = pendingStartOffset ?: offset
            entries += StoredMember(
                relativePath = normalized,
                isDirectory = isDir,
                memberStartOffset = memberStart,
                dataOffset = sparse?.dataOffset ?: dataOffset,
                size = logicalSize,
                memberEndOffset = memberEnd,
                tarSparse = sparse
            )
            onMember?.invoke(entries.last())
            pendingStartOffset = null
            pendingGnuLongName = null
            pendingPaxLocal = HashMap()
            offset = memberEnd
        }

        if (!terminated) throw LowSpaceException(LowSpaceFailure.BAD_FORMAT, "Missing TAR end blocks")
        if (entries.isEmpty()) {
            throw LowSpaceException(LowSpaceFailure.EMPTY, "TAR archive is empty")
        }
        LowSpaceZipFormat.requireConsistentOutputPaths(entries.asSequence().map { it.relativePath to it.isDirectory })
        return StoredArchive(entries = entries, archiveSize = actualSize)
    }

    private fun decimal(value: String?): Long =
        value?.takeIf { it.isNotEmpty() && it.all { c -> c in '0'..'9' } }?.toLongOrNull()
            ?: throw invalidSparse("Invalid decimal sparse value")

    private fun invalidSparse(detail: String) =
        LowSpaceException(LowSpaceFailure.BAD_FORMAT, detail)

    /**
     * GNU PAX 0.1 sets a fallback path for non-sparse-aware tar readers,
     * including a PAX path when the fallback does not fit ustar. Never
     * treat that fallback as an output path. Require the exact GNU spelling
     * if both path sources are present, not an unrelated competing name.
     */
    private fun gnuSparseAlias(alias: String, name: String): Boolean {
        val components = alias.removePrefix("./").split('/')
        if (components.size < 2) return false
        val directory = components[components.lastIndex - 1]
        if (!directory.startsWith("GNUSparseFile.")) return false
        val pid = directory.removePrefix("GNUSparseFile.")
        if (pid.isEmpty() || !pid.all { it in '0'..'9' }) return false
        return (components.dropLast(2) + components.last()).joinToString("/") == name.removePrefix("./")
    }

    /** GNU tar's PAX 1.0 fallback can be the 100-byte ustar name field
     * containing only the start of a very long directory. GNU-aware readers
     * use the sparse name; a competing path unrelated to it remains invalid. */
    private fun gnuSparseTruncatedAlias(alias: String, name: String, header: ByteArray): Boolean {
        val nameFieldBytes = 100
        val aliasBytes = alias.toByteArray(StandardCharsets.UTF_8)
        val parentEnd = name.lastIndexOf('/') + 1
        return aliasBytes.size == nameFieldBytes && alias.length <= parentEnd && name.startsWith(alias) &&
            header[262] == 0.toByte() &&
            "ustar".indices.all { header[257 + it] == "ustar"[it].code.toByte() } &&
            header[345] == 0.toByte() && (0 until nameFieldBytes).all { header[it] == aliasBytes[it] }
    }

    /** GNU PAX 0.1 stores the comma-separated extent map in the PAX header,
     * so the stored file's payload contains only the extent bytes. */
    private fun parseSparseHeaderMap(
        offset: Long,
        packed: Long,
        logical: Long,
        remainingExtents: Int,
        count: Long,
        map: String
    ): TarSparseLayout {
        if (map.length.toLong() > MAX_SPARSE_MAP_BYTES || map.lastOrNull() == ',') {
            throw invalidSparse("Truncated or oversized sparse header map")
        }
        var cursor = 0
        val (extents, stored) = sparseExtents(count, packed, logical, remainingExtents) {
            val start = cursor
            var value = 0L
            while (cursor < map.length && map[cursor] != ',') {
                val digit = map[cursor++] - '0'
                if (digit !in 0..9 || cursor - start > 19 || value > (Long.MAX_VALUE - digit) / 10L) {
                    throw invalidSparse("Invalid or overflowing sparse extent number")
                }
                value = value * 10L + digit
            }
            if (cursor == start) throw invalidSparse("Empty sparse extent number")
            if (cursor < map.length) cursor++
            value
        }
        if (cursor != map.length || stored != packed) {
            throw invalidSparse("Sparse header map count or packed payload size mismatch")
        }
        return TarSparseLayout(offset, logical, extents)
    }

    /** GNU PAX 1.0 stores a decimal map at the start of the file's packed
     * payload. Read it strictly forwards, including zero padding to 512 bytes,
     * and require the extents to account for every remaining packed byte. */
    private fun parseSparseMap(
        source: RandomAccessSource,
        offset: Long,
        packed: Long,
        logical: Long,
        remainingExtents: Int
    ): TarSparseLayout {
        val block = ByteArray(TAR_BLOCK_INT)
        var cursor = block.size
        var readBytes = 0L
        fun nextByte(): Int {
            if (cursor == block.size) {
                if (packed - readBytes < block.size || readBytes >= MAX_SPARSE_MAP_BYTES) {
                    throw invalidSparse("Truncated or oversized sparse map")
                }
                source.readFully(offset + readBytes, block, 0, block.size)
                readBytes += block.size
                cursor = 0
            }
            return block[cursor++].toInt() and 255
        }
        fun number(): Long {
            var value = 0L
            var digits = 0
            while (true) {
                val b = nextByte()
                if (b == '\n'.code && digits != 0) return value
                val digit = b - '0'.code
                if (digit !in 0..9 || ++digits > 19 || value > (Long.MAX_VALUE - digit) / 10L) {
                    throw invalidSparse("Invalid or overflowing sparse extent number")
                }
                value = value * 10L + digit
            }
        }
        val (extents, stored) = sparseExtents(number(), packed, logical, remainingExtents) { number() }
        if ((cursor until block.size).any { block[it] != 0.toByte() } || stored != packed - readBytes) {
            throw invalidSparse("Sparse map padding or packed payload size mismatch")
        }
        return TarSparseLayout(offset + readBytes, logical, extents)
    }

    private inline fun sparseExtents(
        count: Long,
        packed: Long,
        logical: Long,
        remainingExtents: Int,
        number: () -> Long
    ): Pair<LongArray, Long> {
        if (count > minOf(MAX_SPARSE_EXTENTS_PER_MEMBER, remainingExtents).toLong()) {
            throw LowSpaceException(LowSpaceFailure.RATIO_LIMIT_EXCEEDED, "Sparse TAR extent count exceeds limits")
        }
        val extents = LongArray(count.toInt() * 2)
        var previousEnd = 0L
        var stored = 0L
        for (i in 0 until count.toInt()) {
            val start = number()
            val size = number()
            if (start < previousEnd || start > logical || size > logical - start ||
                (size == 0L && (i != count.toInt() - 1 || start != logical)) ||
                size > packed - stored
            ) throw invalidSparse("Out-of-order, overlapping or invalid sparse extent")
            extents[i * 2] = start
            extents[i * 2 + 1] = size
            previousEnd = start + size
            stored += size
        }
        return extents to stored
    }

    /** Emit the original logical byte sequence; a staging writer may handle
     * holes with a seek while still hashing every logical zero byte. */
    fun streamSparse(
        source: RandomAccessSource,
        entry: StoredMember,
        buffer: ByteArray,
        checkCancelled: () -> Unit,
        consume: (ByteArray, Int, Int) -> Unit,
        hole: ((Long) -> Unit)? = null
    ) {
        val sparse = checkNotNull(entry.tarSparse)
        var physical = sparse.dataOffset
        var logical = 0L
        fun emitHole(length: Long) {
            if (length == 0L) return
            checkCancelled()
            if (hole != null) {
                hole(length)
            } else {
                buffer.fill(0)
                var left = length
                while (left > 0L) {
                    checkCancelled()
                    val count = minOf(buffer.size.toLong(), left).toInt()
                    consume(buffer, 0, count)
                    left -= count
                }
            }
            logical += length
        }
        for (i in sparse.extents.indices step 2) {
            emitHole(sparse.extents[i] - logical)
            var left = sparse.extents[i + 1]
            while (left > 0L) {
                checkCancelled()
                val count = minOf(buffer.size.toLong(), left).toInt()
                source.readFully(physical, buffer, 0, count)
                consume(buffer, 0, count)
                physical += count
                logical += count
                left -= count
            }
        }
        emitHole(entry.size - logical)
    }

    private fun isAllZero(block: ByteArray): Boolean {
        for (b in block) {
            if (b != 0.toByte()) return false
        }
        return true
    }

    private fun verifyChecksum(header: ByteArray, offset: Long) {
        val stored = parseOctalOrBase256(header, 148, 8)
        if (stored < 0L) {
            throw LowSpaceException(LowSpaceFailure.BAD_FORMAT, "Invalid TAR header checksum at offset $offset")
        }
        var unsignedSum = 0L
        var signedSum = 0L
        for (i in 0 until TAR_BLOCK_INT) {
            val b = if (i in 148..155) ' '.code else header[i].toInt()
            unsignedSum += (b and 0xFF).toLong()
            signedSum += b.toByte().toLong()
        }
        if (stored != unsignedSum && stored != signedSum) {
            throw LowSpaceException(LowSpaceFailure.BAD_FORMAT, "TAR header checksum mismatch at offset $offset")
        }
    }

    private fun parseOctalOrBase256(buf: ByteArray, start: Int, len: Int): Long {
        val first = buf[start].toInt() and 0xFF
        if ((first and 0x80) != 0) {
            var value = (first and 0x7F).toLong()
            for (i in 1 until len) {
                if (value > (Long.MAX_VALUE ushr 8)) return -1L
                value = (value shl 8) or (buf[start + i].toLong() and 0xFFL)
            }
            return value
        }
        var value = 0L
        var seenDigit = false
        for (i in start until start + len) {
            val b = buf[i].toInt() and 0xFF
            if (b == 0 || b == ' '.code) {
                if (seenDigit) break
                continue
            }
            if (b < '0'.code || b > '7'.code) return -1L
            seenDigit = true
            value = (value shl 3) or (b - '0'.code).toLong()
        }
        return value
    }

    private fun extractUstarName(header: ByteArray): String {
        val name = cString(header, 0, 100)
        val isUstar = header[257] == 'u'.code.toByte() && header[258] == 's'.code.toByte() &&
            header[259] == 't'.code.toByte() && header[260] == 'a'.code.toByte() && header[261] == 'r'.code.toByte()
        // Old GNU uses "ustar  " and stores atime/ctime at the POSIX prefix offset.
        if (isUstar && header[262] == 0.toByte()) {
            val prefix = cString(header, 345, 155)
            if (prefix.isNotEmpty()) return "$prefix/$name"
        }
        return name
    }

    private fun cString(buf: ByteArray, start: Int, len: Int): String {
        var end = start
        val limit = start + len
        while (end < limit && buf[end] != 0.toByte()) end++
        return decodeUtf8(buf, start, end - start)
    }

    /**
     * Parses POSIX.1-2001 pax extended header records: "<decimal length> <key>=<value>\n".
     */
    private fun parsePaxRecords(data: ByteArray, global: Boolean, out: MutableMap<String, String>) {
        var pos = 0
        while (pos < data.size) {
            var sp = pos
            while (sp < data.size && sp - pos < 8 && data[sp] in '0'.code.toByte()..'9'.code.toByte()) sp++
            if (sp == pos || sp >= data.size || data[sp] != ' '.code.toByte()) throw invalidPax()
            val recLen = String(data, pos, sp - pos, StandardCharsets.US_ASCII).toIntOrNull() ?: throw invalidPax()
            if (recLen <= sp - pos + 3 || recLen > data.size - pos) throw invalidPax()
            val end = pos + recLen - 1
            if (data[end] != '\n'.code.toByte()) throw invalidPax()
            var sep = sp + 1
            while (sep < end && data[sep] != '='.code.toByte()) sep++
            if (sep == sp + 1 || sep >= end) throw invalidPax()
            val key = decodeUtf8(data, sp + 1, sep - sp - 1)
            val value = decodeUtf8(data, sep + 1, end - sep - 1)
            if (key.any { it <= ' ' }) throw invalidPax()
            when {
                key in SPARSE_PAX_KEYS -> {
                    if (global || value.isEmpty() || out.putIfAbsent(key, value) != null) throw invalidSparse(
                        "Unsupported global, empty or duplicate sparse PAX field"
                    )
                }
                key.startsWith("GNU.sparse.") || key == "SCHILY.realsize" ||
                    key == "SCHILY.filetype" || key.startsWith("GNU.volume.") ||
                    key == "hdrcharset" && value == "BINARY" -> {
                    throw LowSpaceException(LowSpaceFailure.UNSUPPORTED_METHOD, "Unsupported PAX layout: $key")
                }
                key == "path" || key == "size" -> {
                    if (global) {
                        throw LowSpaceException(LowSpaceFailure.UNSUPPORTED_METHOD, "Unsupported global PAX field: $key")
                    }
                    if (value.isEmpty()) out.remove(key) else out[key] = value
                }
            }
            pos += recLen
        }
    }

    private fun decodeUtf8(data: ByteArray, offset: Int, count: Int): String = try {
        StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(data, offset, count)).toString()
    } catch (e: CharacterCodingException) {
        throw LowSpaceException(LowSpaceFailure.BAD_FORMAT, "Invalid UTF-8 in TAR metadata", e)
    }

    private fun invalidPax() = LowSpaceException(LowSpaceFailure.BAD_FORMAT, "Invalid PAX record")

    private fun alignUp512(size: Long): Long {
        val rem = size % TAR_BLOCK
        if (rem == 0L) return size
        if (size > Long.MAX_VALUE - (TAR_BLOCK - rem)) {
            throw LowSpaceException(LowSpaceFailure.BAD_FORMAT, "TAR size overflow")
        }
        return size + (TAR_BLOCK - rem)
    }

    private val SPARSE_PAX_10_KEYS = setOf("GNU.sparse.major", "GNU.sparse.minor", "GNU.sparse.name", "GNU.sparse.realsize")
    private val SPARSE_PAX_01_KEYS = setOf("GNU.sparse.size", "GNU.sparse.numblocks", "GNU.sparse.name", "GNU.sparse.map")
    private val SPARSE_PAX_KEYS = SPARSE_PAX_10_KEYS + SPARSE_PAX_01_KEYS
    private const val MAX_SPARSE_EXTENTS_PER_MEMBER = 8192
    private const val MAX_SPARSE_EXTENTS_TOTAL = 65536
    private const val MAX_SPARSE_MAP_BYTES = 512L * 1024
    private const val MAX_END_PADDING = 16L * 1024 * 1024
}
