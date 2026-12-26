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
    val tarSparse: TarSparseLayout? = null,
    val modifiedMillis: Long? = null,
    val rarHidden: RarHiddenHeader? = null,
    val rarStoredParts: List<RarStoredFragment>? = null,
    /** Normalized virtual file header for a verified non-solid compressed volume member. */
    val rarVolumeCompressedHeader: ByteArray? = null,
    /** Exact earlier independent RAR5 member, never an output pathname/link. */
    val rarCopySource: RarCopySource? = null
)

internal data class RarCopySource(
    val memberStartOffset: Long,
    val dataOffset: Long,
    val size: Long,
    val crc32: Long?,
    val memberEndOffset: Long,
    val encoded: Boolean,
    /** Original reference's independently authenticated empty-data MAC and password record. */
    val verifier: ByteArray? = null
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
    /** Exclusive end of the RAR main header and any leading archive comment. */
    val rarEmptyBoundary: Long = if (rar5) LowSpaceRar5.PREFIX_SIZE else LowSpaceRarFormat.PREFIX_SIZE,
    val rarUserMetadata: Boolean = false,
    val rarQuickOpen: LowSpaceRar5.QuickOpen? = null,
    // Non-null when retained filenames must remain password protected.
    val sevenZHeaderKdf: Int? = null,
    val rarRecovery: LowSpaceRar5.Recovery? = null,
    val sevenZIndexProof: SevenZIndexProof? = null,
    val rarHidden: RarHiddenHeader? = null,
    val rarLegacyRecovery: LowSpaceLegacyRarRecovery.Profile? = null,
    val rarVolumeSet: Boolean = false,
    /** Exact immutable leading GNU/PAX volume label, never an output path. */
    val tarLabelPrefix: ByteArray = byteArrayOf()
)

private const val TAR_BLOCK = 512L
private const val TAR_BLOCK_INT = 512

/**
 * Clean-room uncompressed POSIX/GNU TAR parser for backward tail-truncating extraction.
 *
 * Groups GNU LongName and supported POSIX PAX headers with their following member so
 * truncation never orphans layout metadata. GNU PAX 0.0, 0.1, 1.0 and old
 * GNU sparse maps are validated before extraction; other sparse dialects, links and multi-volume
 * layouts remain unsupported.
 */
internal object LowSpaceTarFormat {

    fun parse(
        source: RandomAccessSource,
        limits: LowSpaceLimits = LowSpaceLimits(),
        maxHeapBytes: Long = Runtime.getRuntime().maxMemory(),
        allowEmptyLabel: Boolean = false,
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
        var labelPrefix = byteArrayOf()
        // Keep room for extraction, journaling, verification and the app.
        // Charge retained entries, names/collision indexes and sparse maps,
        // not just the archive's on-disk byte length.
        var indexRemaining = minOf(MAX_TAR_INDEX_BYTES, maxHeapBytes / 4L)
        fun chargeIndex(bytes: Long) {
            if (bytes > indexRemaining) {
                throw LowSpaceException(LowSpaceFailure.RATIO_LIMIT_EXCEEDED, "TAR index exceeds available memory budget")
            }
            indexRemaining -= bytes
        }

        var pendingStartOffset: Long? = null
        var pendingGnuLongName: String? = null
        var pendingPaxLocal = HashMap<String, String>()
        val paxGlobal = HashMap<String, String>()
        var pendingPax00 = Pax00Map()
        var pendingLocalHeaders = 0
        var pendingMetadataHeaders = 0
        var pendingMetadataBytes = 0L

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
                'V' -> {
                    // GNU tar's single leading volume label is archive
                    // metadata, not a file or a path. Preserve its exact
                    // checksummed header, even after extracting every member.
                    // Only the verified gzip profile can retain its decoded prefix.
                    if ((forward != null && !forward.permitsVolumeLabel) || offset != 0L || headerSize != 0L ||
                        header[0] == 0.toByte() || (157 until 257).any { header[it] != 0.toByte() } ||
                        (257 until 265).any { header[it] != 0.toByte() }
                    ) throw LowSpaceException(LowSpaceFailure.UNSUPPORTED_METHOD, "Unsupported TAR volume label layout")
                    labelPrefix = header.copyOf()
                    offset = dataOffset
                    continue
                }
                'L', 'x', 'g' -> {
                    if (pendingStartOffset == null) pendingStartOffset = offset
                    val maxMetadata = if (typeFlag == 'L') 64L * 1024 else 1024L * 1024
                    if (headerSize > maxMetadata ||
                        ++pendingMetadataHeaders > MAX_MEMBER_METADATA_HEADERS ||
                        headerSize > MAX_MEMBER_METADATA_BYTES - pendingMetadataBytes
                    ) {
                        throw LowSpaceException(LowSpaceFailure.UNSUPPORTED_METHOD, "TAR metadata exceeds safe bounds")
                    }
                    pendingMetadataBytes += headerSize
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
                        if (typeFlag == 'x') pendingLocalHeaders++
                        val global = typeFlag == 'g'
                        val label = parsePaxRecords(data, global = global, out = if (global) paxGlobal else pendingPaxLocal,
                            sparse00 = pendingPax00, allowLeadingLabel = (forward == null || forward.permitsVolumeLabel) &&
                                offset == 0L && nextOffset <= MAX_LABEL_PREFIX)
                        if (label) {
                            // The actual GNU PAX writer emits this one global
                            // record on its own. Do not group it with a member.
                            // Also works with the forward-only gzip view:
                            // preserve header, exact record bytes and any
                            // physical padding without rewinding the decoder.
                            labelPrefix = ByteArray(nextOffset.toInt())
                            header.copyInto(labelPrefix)
                            data.copyInto(labelPrefix, TAR_BLOCK_INT)
                            val padding = labelPrefix.size - TAR_BLOCK_INT - data.size
                            if (padding != 0) source.readFully(dataOffset + data.size, labelPrefix,
                                TAR_BLOCK_INT + data.size, padding)
                            pendingStartOffset = null
                            pendingMetadataHeaders = 0
                            pendingMetadataBytes = 0L
                        }
                    }
                    offset = nextOffset
                    continue
                }
                'K', '1', '2' -> {
                    throw LowSpaceException(LowSpaceFailure.SYMLINK, "Links inside TAR are not supported in low-space mode")
                }
                '0', '\u0000', '5', '7', 'S' -> Unit // POSIX contiguous files and GNU sparse members
                else -> {
                    throw LowSpaceException(LowSpaceFailure.UNSUPPORTED_METHOD, "Unsupported TAR entry type")
                }
            }

            val effectiveSize = pendingPaxLocal["size"]?.let { value ->
                value.takeIf { it.isNotEmpty() && it.all { c -> c in '0'..'9' } }?.toLongOrNull()
                    ?: throw LowSpaceException(LowSpaceFailure.BAD_FORMAT, "Invalid PAX size value")
            } ?: headerSize
            if (entries.size >= limits.maxEntries) {
                throw LowSpaceException(LowSpaceFailure.RATIO_LIMIT_EXCEEDED, "TAR archive exceeds max entry count")
            }
            val sparseFieldCount = pendingPaxLocal.keys.count { it.startsWith("GNU.sparse.") }
            val rawName = pendingPaxLocal["GNU.sparse.name"]
                ?: pendingPaxLocal["path"]
                ?: pendingGnuLongName
                ?: extractUstarName(header)
            // The destination is a directly writable Android filesystem path.
            // Reject a path that cannot fit PATH_MAX even before allocating
            // the segment list, normalization strings or collision map.
            if (rawName.length > MAX_TAR_PATH_BYTES ||
                rawName.toByteArray(StandardCharsets.UTF_8).size > MAX_TAR_PATH_BYTES
            ) throw LowSpaceException(LowSpaceFailure.UNSAFE_PATH, "TAR path exceeds practical filesystem length")
            chargeIndex(TAR_INDEX_ENTRY_ESTIMATE + rawName.length * 8L)
            val remainingExtents = minOf(
                MAX_SPARSE_EXTENTS_TOTAL - totalSparseExtents,
                (indexRemaining / (2L * Long.SIZE_BYTES)).toInt()
            )
            val sparse = if (typeFlag == 'S') {
                // Old GNU extension blocks belong to this member and precede
                // its stored data. Never interpret one as a new TAR header.
                if (pendingLocalHeaders != 0 || pendingPaxLocal.isNotEmpty() || pendingPax00.present) {
                    throw invalidSparse("Conflicting PAX metadata on old GNU sparse member")
                }
                parseOldGnuSparse(
                    source, header, dataOffset, effectiveSize, fileSize, remainingExtents,
                    maxLogical = minOf(limits.maxEntryBytes, limits.maxTotalBytes - totalUncompressed)
                )
            } else if (sparseFieldCount != 0 || pendingPax00.present) {
                val sparseName = pendingPaxLocal["GNU.sparse.name"]
                val repeatedMap = sparseFieldCount == SPARSE_PAX_00_KEYS.size &&
                    SPARSE_PAX_00_KEYS.all { it in pendingPaxLocal }
                val mapInHeader = sparseFieldCount == SPARSE_PAX_01_KEYS.size &&
                    SPARSE_PAX_01_KEYS.all { it in pendingPaxLocal }
                val mapInPayload = sparseFieldCount == SPARSE_PAX_10_KEYS.size &&
                    SPARSE_PAX_10_KEYS.all { it in pendingPaxLocal } &&
                    pendingPaxLocal["GNU.sparse.major"] == "1" && pendingPaxLocal["GNU.sparse.minor"] == "0"
                val paxPath = pendingPaxLocal["path"]
                val validFallback = if (repeatedMap) {
                    // GNU PAX 0.0 uses the ordinary name/path, not an alias.
                    // Disallow competing GNU longname and sparse extensions.
                    sparseName == null
                } else paxPath == null || sparseName != null &&
                    (mapInHeader && gnuSparseAlias(paxPath, sparseName) ||
                        mapInPayload && gnuSparseTruncatedAlias(paxPath, sparseName, header))
                if ((!repeatedMap && (sparseName.isNullOrEmpty() || pendingPax00.present)) ||
                    (!repeatedMap && !mapInHeader && !mapInPayload) ||
                    pendingLocalHeaders != 1 || pendingGnuLongName != null || (typeFlag != '0' && typeFlag != '\u0000') ||
                    !validFallback
                ) throw LowSpaceException(LowSpaceFailure.UNSUPPORTED_METHOD, "Unsupported GNU sparse TAR layout")
                val logicalSize = decimal(pendingPaxLocal[if (repeatedMap || mapInHeader) "GNU.sparse.size" else "GNU.sparse.realsize"])
                checkSparseLogicalSize(logicalSize, minOf(limits.maxEntryBytes, limits.maxTotalBytes - totalUncompressed))
                when {
                    repeatedMap -> pendingPax00.layout(
                        dataOffset, effectiveSize, logicalSize, remainingExtents,
                        decimal(pendingPaxLocal["GNU.sparse.numblocks"])
                    )
                    mapInHeader -> parseSparseHeaderMap(
                        dataOffset, effectiveSize, logicalSize, remainingExtents,
                        decimal(pendingPaxLocal["GNU.sparse.numblocks"]), pendingPaxLocal.getValue("GNU.sparse.map")
                    )
                    else -> {
                        // Reading map blocks must remain within the declared
                        // physical payload, even on a forward-only decoder.
                        checkMemberEnd(dataOffset, effectiveSize, fileSize, offset)
                        parseSparseMap(source, dataOffset, effectiveSize, logicalSize, remainingExtents)
                    }
                }
            } else null
            // The old GNU format stores map extension blocks *outside* the
            // size field. PAX 1.0 instead includes its map in the payload size.
            val dataStart = if (typeFlag == 'S') checkNotNull(sparse).dataOffset else dataOffset
            val memberEnd = checkMemberEnd(dataStart, effectiveSize, fileSize, offset)
            if (sparse != null) {
                chargeIndex(sparse.extents.size.toLong() * Long.SIZE_BYTES)
                totalSparseExtents += sparse.extents.size / 2
                // Holes can encode enormous zero ranges in very few bytes.
                // Keep the existing logical expansion limit before hashing/staging.
                LowSpaceZipFormat.checkCompressionRatio(rawName, effectiveSize, sparse.logicalSize, limits)
            }
            val logicalSize = sparse?.logicalSize ?: effectiveSize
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

            val memberStart = pendingStartOffset ?: offset
            val paxMtime = if ("mtime" in pendingPaxLocal) pendingPaxLocal["mtime"]?.takeIf { it.isNotEmpty() }
            else paxGlobal["mtime"]
            entries += StoredMember(
                relativePath = normalized,
                isDirectory = isDir,
                memberStartOffset = memberStart,
                dataOffset = sparse?.dataOffset ?: dataOffset,
                size = logicalSize,
                memberEndOffset = memberEnd,
                tarSparse = sparse,
                modifiedMillis = if (isDir) null else if (paxMtime != null) MoltFileTimes.paxMillis(paxMtime)
                else MoltFileTimes.tarHeaderMillis(header)
            )
            onMember?.invoke(entries.last())
            pendingStartOffset = null
            pendingGnuLongName = null
            pendingPaxLocal = HashMap()
            pendingPax00 = Pax00Map()
            pendingLocalHeaders = 0
            pendingMetadataHeaders = 0
            pendingMetadataBytes = 0
            offset = memberEnd
        }

        if (!terminated) throw LowSpaceException(LowSpaceFailure.BAD_FORMAT, "Missing TAR end blocks")
        if (entries.isEmpty() && (!allowEmptyLabel || labelPrefix.isEmpty())) {
            throw LowSpaceException(LowSpaceFailure.EMPTY, "TAR archive is empty")
        }
        LowSpaceZipFormat.requireConsistentOutputPaths(entries.asSequence().map { it.relativePath to it.isDirectory })
        return StoredArchive(entries = entries, archiveSize = actualSize, tarLabelPrefix = labelPrefix)
    }

    private fun decimal(value: String?): Long =
        value?.takeIf { it.isNotEmpty() && it.all { c -> c in '0'..'9' } }?.toLongOrNull()
            ?: throw invalidSparse("Invalid decimal sparse value")

    private fun invalidSparse(detail: String) =
        LowSpaceException(LowSpaceFailure.BAD_FORMAT, detail)

    private fun checkMemberEnd(dataOffset: Long, size: Long, fileSize: Long, headerOffset: Long): Long {
        val end = dataOffset + alignUp512(size)
        if (size < 0L || end < dataOffset || end > fileSize) {
            throw LowSpaceException(LowSpaceFailure.BAD_FORMAT, "Truncated TAR member payload at offset $headerOffset")
        }
        return end
    }

    private fun checkSparseLogicalSize(logical: Long, maximum: Long) {
        if (logical < 0L) throw invalidSparse("Negative sparse logical size")
        if (logical > maximum) {
            throw LowSpaceException(LowSpaceFailure.RATIO_LIMIT_EXCEEDED, "Sparse TAR logical size exceeds limits")
        }
    }

    /**
     * GNU PAX 0.0 (GNU tar 1.14/1.15) repeats offset and length keys.
     * Unlike general POSIX records, these two fields are ordered data, not
     * last-value-wins attributes. Keep only the explicitly bounded numbers.
     */
    private class Pax00Map {
        private var numbers: LongArray? = null
        private var used = 0
        val present: Boolean get() = numbers != null

        fun append(key: String, value: String, attributes: Map<String, String>) {
            val map = numbers ?: run {
                // In the GNU representation size and count precede every pair.
                decimal(attributes["GNU.sparse.size"])
                val count = decimal(attributes["GNU.sparse.numblocks"])
                checkExtentCount(count, MAX_SPARSE_EXTENTS_PER_MEMBER)
                LongArray(count.toInt() * 2).also { numbers = it }
            }
            val expected = if (used % 2 == 0) "GNU.sparse.offset" else "GNU.sparse.numbytes"
            if (key != expected || used == map.size) throw invalidSparse("Unpaired or excess sparse PAX field")
            map[used++] = decimal(value)
        }

        fun layout(offset: Long, packed: Long, logical: Long, remainingExtents: Int, count: Long): TarSparseLayout {
            checkExtentCount(count, remainingExtents)
            if (used != count.toInt() * 2) throw invalidSparse("Sparse PAX map count mismatch")
            var index = 0
            val (extents, stored) = sparseExtents(count, packed, logical, remainingExtents) {
                checkNotNull(numbers)[index++]
            }
            if (stored != packed) throw invalidSparse("Sparse PAX map packed payload size mismatch")
            return TarSparseLayout(offset, logical, extents)
        }
    }

    /**
     * GNU tar manual Appendix E: the S header contains four descriptors,
     * followed, if flagged, by 512-byte blocks containing 21 descriptors each.
     * The ordinary size field excludes those extension blocks.
     */
    private fun parseOldGnuSparse(
        source: RandomAccessSource,
        header: ByteArray,
        dataOffset: Long,
        packed: Long,
        fileSize: Long,
        remainingExtents: Int,
        maxLogical: Long
    ): TarSparseLayout {
        val magic = "ustar  \u0000".toByteArray(StandardCharsets.US_ASCII)
        val singleVolume = (369 until 381).all { header[it] == 0.toByte() || header[it] == ' '.code.toByte() } ||
            sparseNumber(header, 369) == 0L
        if (magic.indices.any { header[257 + it] != magic[it] } ||
            !singleVolume ||
            (381 until 386).any { header[it] != 0.toByte() } ||
            (157 until 257).any { header[it] != 0.toByte() } ||
            (495 until TAR_BLOCK_INT).any { header[it] != 0.toByte() }
        ) throw invalidSparse("Invalid or multivolume old GNU sparse header")
        val logical = sparseNumber(header, 483)
        checkSparseLogicalSize(logical, maxLogical)
        // Validate the packed extent too: a malformed size cannot cause
        // reads past the archive or allow extension blocks to consume data.
        if (sparseNumber(header, 124) != packed) throw invalidSparse("Invalid old GNU packed size")
        checkMemberEnd(dataOffset, packed, fileSize, dataOffset - TAR_BLOCK)
        val maxCount = minOf(MAX_SPARSE_EXTENTS_PER_MEMBER, remainingExtents)
        var numbers = LongArray(minOf(16, maxCount * 2))
        var used = 0
        fun readDescriptors(block: ByteArray, start: Int, slots: Int, continued: Boolean) {
            var absent = false
            repeat(slots) { slot ->
                val pos = start + slot * 24
                val empty = (pos until pos + 24).all { block[it] == 0.toByte() }
                if (empty) {
                    absent = true
                } else {
                    if (absent) throw invalidSparse("Sparse entries after an empty descriptor")
                    if (used / 2 >= maxCount) {
                        throw LowSpaceException(LowSpaceFailure.RATIO_LIMIT_EXCEEDED, "Sparse TAR extent count exceeds limits")
                    }
                    if (used == numbers.size) numbers = numbers.copyOf(minOf(maxCount * 2, numbers.size * 2))
                    numbers[used++] = sparseNumber(block, pos)
                    numbers[used++] = sparseNumber(block, pos + 12)
                }
            }
            if (continued && absent) throw invalidSparse("Incomplete continued sparse map")
        }
        fun extended(value: Byte): Boolean = when (value.toInt()) {
            0 -> false
            1 -> true
            else -> throw invalidSparse("Invalid sparse extension flag")
        }
        var continued = extended(header[482])
        readDescriptors(header, 386, 4, continued)
        var physical = dataOffset
        val extension = ByteArray(TAR_BLOCK_INT)
        while (continued) {
            // Reserve bytes for the payload plus the extension block.
            if (physical > fileSize - packed || fileSize - packed - physical < TAR_BLOCK) {
                throw invalidSparse("Truncated old GNU sparse extension")
            }
            source.readFully(physical, extension, 0, extension.size)
            physical += TAR_BLOCK
            continued = extended(extension[504])
            if ((505 until TAR_BLOCK_INT).any { extension[it] != 0.toByte() }) {
                throw invalidSparse("Nonzero old GNU sparse extension padding")
            }
            val before = used
            readDescriptors(extension, 0, 21, continued)
            if (used == before) throw invalidSparse("Empty old GNU sparse extension")
        }
        var index = 0
        val (extents, stored) = sparseExtents((used / 2).toLong(), packed, logical, remainingExtents) {
            numbers[index++]
        }
        if (stored != packed) throw invalidSparse("Old GNU sparse map packed payload size mismatch")
        return TarSparseLayout(physical, logical, extents)
    }

    /** Require a complete positive GNU numeric field, not just a prefix. */
    private fun sparseNumber(bytes: ByteArray, offset: Int): Long {
        val first = bytes[offset].toInt() and 255
        if (first and 0x80 != 0) {
            if (first and 0x40 != 0) throw invalidSparse("Negative GNU sparse number")
        } else {
            var cursor = offset
            val end = offset + 12
            while (cursor < end && bytes[cursor] == ' '.code.toByte()) cursor++
            val begin = cursor
            while (cursor < end && bytes[cursor] in '0'.code.toByte()..'7'.code.toByte()) cursor++
            if (cursor == begin || (cursor until end).any { bytes[it] != 0.toByte() && bytes[it] != ' '.code.toByte() }) {
                throw invalidSparse("Invalid old GNU sparse number")
            }
        }
        return parseOctalOrBase256(bytes, offset, 12).takeIf { it >= 0L }
            ?: throw invalidSparse("Overflowing GNU sparse number")
    }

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
        checkExtentCount(count, remainingExtents)
        val extents = LongArray(count.toInt() * 2)
        var previousEnd = 0L
        var stored = 0L
        for (i in 0 until count.toInt()) {
            val start = number()
            val size = number()
            if (start < previousEnd || start > logical || size < 0L || size > logical - start ||
                (size == 0L && (i != count.toInt() - 1 || start != logical)) ||
                size > packed - stored
            ) throw invalidSparse("Out-of-order, overlapping or invalid sparse extent")
            extents[i * 2] = start
            extents[i * 2 + 1] = size
            previousEnd = start + size
            stored += size
        }
        // GNU tar does not extend a trailing hole merely from the declared
        // logical size. Its sparse writer emits an explicit zero-length EOF
        // descriptor when the final data extent ends earlier. Without that
        // marker GNU readers can silently create a shorter file. Do not
        // destroy the source after inventing additional logical zero bytes.
        if (previousEnd != logical) throw invalidSparse("Missing sparse logical end descriptor")
        return extents to stored
    }

    private fun checkExtentCount(count: Long, remainingExtents: Int) {
        if (count < 0L || count > minOf(MAX_SPARSE_EXTENTS_PER_MEMBER, remainingExtents).toLong()) {
            throw LowSpaceException(LowSpaceFailure.RATIO_LIMIT_EXCEEDED, "Sparse TAR extent count exceeds limits")
        }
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

    /** Nonnegative TAR length/checksum, including GNU positive base-256.
     * POSIX octal permits leading spaces and trailing NUL/space padding, not
     * digits or other bytes after a terminator. Accept an entirely blank
     * field as zero for older conventional TAR writers. */
    private fun parseOctalOrBase256(buf: ByteArray, start: Int, len: Int): Long {
        val first = buf[start].toInt() and 0xFF
        if (first and 0x80 != 0) {
            if (first and 0x40 != 0) return -1L
            var value = (first and 0x3F).toLong()
            for (i in 1 until len) {
                if (value > (Long.MAX_VALUE ushr 8)) return -1L
                value = (value shl 8) or (buf[start + i].toLong() and 0xFFL)
            }
            return value
        }
        var value = 0L
        var seenDigit = false
        var terminated = false
        for (i in start until start + len) {
            val b = buf[i].toInt() and 0xFF
            if (b == 0 || b == ' '.code) {
                if (seenDigit || b == 0) terminated = true
                continue
            }
            if (terminated || b < '0'.code || b > '7'.code || value > (Long.MAX_VALUE ushr 3)) return -1L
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
    private fun parsePaxRecords(
        data: ByteArray,
        global: Boolean,
        out: MutableMap<String, String>,
        sparse00: Pax00Map,
        allowLeadingLabel: Boolean = false
    ): Boolean {
        var pos = 0
        var label = false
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
            if (key.any { it <= ' ' }) throw invalidPax()
            // GNU tar and libarchive both emit SCHILY extended-attribute
            // values as raw binary bytes, including NUL, LF and non-UTF8.
            // The length-delimited framing was already validated. Attributes
            // are intentionally not restored; only this established opaque
            // namespace may bypass strict UTF-8 value decoding. Never skip
            // layout, path, size, sparse or charset records this way.
            if (key.startsWith("SCHILY.xattr.") && key.length > "SCHILY.xattr.".length) {
                pos += recLen
                continue
            }
            val value = decodeUtf8(data, sep + 1, end - sep - 1)
            when {
                key == "GNU.volume.label" && global && allowLeadingLabel && pos == 0 &&
                    recLen == data.size && value.isNotEmpty() && '\u0000' !in value -> {
                    label = true
                }
                key == "GNU.sparse.offset" || key == "GNU.sparse.numbytes" -> {
                    if (global || value.isEmpty()) throw invalidSparse("Global or empty sparse PAX field")
                    sparse00.append(key, value, out)
                }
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
                key == "mtime" -> {
                    // Empty local value overrides (removes) a global keyword for
                    // this member; an empty global value ends global inheritance.
                    if (global && value.isEmpty()) out.remove(key)
                    else out[key] = if (value.length <= 64) value else "!" // Bounded invalid marker.
                }
            }
            pos += recLen
        }
        return label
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

    private val SPARSE_PAX_00_KEYS = setOf("GNU.sparse.size", "GNU.sparse.numblocks")
    private val SPARSE_PAX_10_KEYS = setOf("GNU.sparse.major", "GNU.sparse.minor", "GNU.sparse.name", "GNU.sparse.realsize")
    private val SPARSE_PAX_01_KEYS = setOf("GNU.sparse.size", "GNU.sparse.numblocks", "GNU.sparse.name", "GNU.sparse.map")
    private val SPARSE_PAX_KEYS = SPARSE_PAX_10_KEYS + SPARSE_PAX_01_KEYS
    private const val MAX_SPARSE_EXTENTS_PER_MEMBER = 8192
    private const val MAX_SPARSE_EXTENTS_TOTAL = 65536
    private const val MAX_SPARSE_MAP_BYTES = 512L * 1024
    private const val MAX_END_PADDING = 16L * 1024 * 1024
    internal const val MAX_LABEL_PREFIX = 4096L
    private const val MAX_TAR_PATH_BYTES = 4095
    private const val MAX_TAR_INDEX_BYTES = 128L * 1024 * 1024
    private const val TAR_INDEX_ENTRY_ESTIMATE = 416L
    private const val MAX_MEMBER_METADATA_HEADERS = 64
    private const val MAX_MEMBER_METADATA_BYTES = 4L * 1024 * 1024
}
