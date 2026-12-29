package com.kerneldroid.karchiver.data.lowspace

import com.kerneldroid.karchiver.data.RustBridge
import java.time.ZoneId
import java.util.zip.CRC32

/** RAR 4-family framing with independent stored, RAR 2.0/2.6 or RAR 2.9 members.
 * Only admit relocatable ENDARC and verified auxiliary services that can be
 * preserved or regenerated without weakening recovery protection. */
internal object LowSpaceRarFormat {
    const val MAX_CODEC_BYTES = 8L * 1024 * 1024
    const val MAX_REPLAY_MEMBERS = 64
    const val MAX_REPLAY_BYTES = 256L * 1024 * 1024
    /** Capture structural bytes from the parser's own CRC-validated reads.
     * Physical offsets and lengths are fixed-width domain separators. */
    class StructureHash(private val limit: Long = Long.MAX_VALUE) {
        private var bytesSeen = 0L
        private val hash = sha256Digest()
        private val geometry = ByteArray(12)
        fun add(offset: Long, bytes: ByteArray) {
            if (bytes.size.toLong() > limit - bytesSeen) {
                throw LowSpaceException(LowSpaceFailure.UNSUPPORTED_METHOD, "RAR retained metadata proof exceeds its byte budget")
            }
            bytesSeen += bytes.size
            repeat(8) { geometry[it] = (offset ushr (8 * it)).toByte() }
            repeat(4) { geometry[8 + it] = (bytes.size ushr (8 * it)).toByte() }
            hash.update(geometry)
            hash.update(bytes)
        }
        fun finish(): String = hash.digest().toHex()
    }

    /** Bound each independently started chain and aggregate replay work by
     * its actual packed/decoded spans, not its offset in the archive. */
    class ReplayWindow(private val solidArchive: Boolean, private val prefixSize: Long = PREFIX_SIZE) {
        data class Selection(val start: Long = -1, val index: Int = -1, val bytes: Long = 0)
        private var chainStart = -1L
        private var count = 0
        private var total = 0L
        private var work = 0L
        private var metadata = 0L
        fun metadata(count: Int) {
            metadata = minOf(MAX_REPLAY_BYTES + 1, metadata + count)
        }
        private val budget = MAX_REPLAY_BYTES * MAX_REPLAY_MEMBERS * 2

        private fun reject(): Nothing = throw LowSpaceException(
            LowSpaceFailure.UNSUPPORTED_METHOD, "RAR solid replay exceeds the verified dependency or history budget"
        )

        fun member(start: Long, end: Long, size: Long, directory: Boolean, solid: Boolean): Selection {
            if (!solidArchive) {
                if (solid) reject()
                return Selection()
            }
            if (directory) {
                if (chainStart >= 0) count++
                return Selection()
            }
            if (!solid) {
                chainStart = start
                count = 1
                total = size
                return Selection()
            }
            if (chainStart < 0 || count >= MAX_REPLAY_MEMBERS || metadata > MAX_REPLAY_BYTES || total > MAX_REPLAY_BYTES ||
                size > MAX_REPLAY_BYTES - total ||
                end - chainStart > MAX_REPLAY_BYTES - prefixSize
            ) reject()
            // Account for both decoder history and repeated retained-prefix
            // verification without increasing the previous worst-case budget.
            val cost = total + size + (end - chainStart) + prefixSize + metadata
            if (cost > budget - work) reject()
            work += cost
            total += size
            return Selection(chainStart, count++, total)
        }
    }

    private val marker = byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1a, 7, 0)
    val endHeader get() = byteArrayOf(0xc4.toByte(), 0x3d, 0x7b, 0, 0x40, 7, 0)
    const val PREFIX_SIZE = 20L
    private const val MAX_LEGACY_COMMENT = 64 * 1024
    private const val MAX_LEADING_SERVICE_BYTES = PREFIX_SIZE + 36 + 4096 + 35 + MAX_LEGACY_COMMENT

    private fun ByteArray.u8(at: Int) = this[at].toInt() and 255
    private fun ByteArray.u16(at: Int) = u8(at) or (u8(at + 1) shl 8)
    private fun ByteArray.u32(at: Int) = u16(at).toLong() or (u16(at + 2).toLong() shl 16)

    private fun invalid(detail: String): Nothing = throw LowSpaceException(LowSpaceFailure.BAD_FORMAT, detail)
    private fun unsupported(): Nothing = throw LowSpaceException(
        LowSpaceFailure.UNSUPPORTED_METHOD, "Molt requires a single RAR 4 archive with supported independent regular files"
    )

    private fun header(source: RandomAccessSource, offset: Long): ByteArray {
        val remaining = source.length - offset
        if (remaining < 7) invalid("Missing RAR header")
        val size = LowSpaceZipFormat.readBytes(source, offset, 7).u16(5)
        if (size < 7 || size > remaining) invalid("Invalid RAR header length")
        val bytes = LowSpaceZipFormat.readBytes(source, offset, size)
        val crc = CRC32().apply { update(bytes, 2, size - 2) }.value
        if (bytes.u16(5) != size || bytes.u16(0) != (crc.toInt() and 0xffff)) invalid("RAR header CRC mismatch")
        return bytes
    }

    private fun ByteArray.memberSize(low: Int, high: Int, large: Boolean): Long {
        val upper = if (large) u32(high) else 0L
        if (upper > Int.MAX_VALUE) invalid("RAR size exceeds signed file offsets")
        return (upper shl 32) or u32(low)
    }

    private fun memberPath(raw: ByteArray, unicode: Boolean, directory: Boolean): String {
        fun safe(name: String): String {
            MoltRarIndexBudget.requirePath(name)
            return LowSpaceZipFormat.sanitizeRelativePath(name, directory)
                ?.takeIf { it.isNotEmpty() }
                ?: throw LowSpaceException(LowSpaceFailure.UNSAFE_PATH, "Unsafe RAR member")
        }

        if (!unicode) {
            if (raw.any { it.toInt() !in 32..126 }) unsupported()
            return safe(String(raw, Charsets.US_ASCII))
        }
        val separator = raw.indexOf(0)
        if (separator < 0) {
            val name = try {
                raw.decodeToString(throwOnInvalidSequence = true)
            } catch (_: java.nio.charset.CharacterCodingException) {
                invalid("Invalid UTF-8 RAR name")
            }
            return safe(name)
        }
        // Older readers may select the legacy path. Reject traversal and
        // unsafe aliases too, but WinRAR's lossy ANSI fallback uses '?' for
        // characters that do not exist in its code page. Validate those
        // placeholders as ordinary components; never publish the fallback.
        MoltRarIndexBudget.requireEncodedName(separator)
        val legacy = String(raw, 0, separator, Charsets.ISO_8859_1)
        safe(legacy.replace('?', '_'))
        var cursor = separator + 1
        fun next(): Int {
            if (cursor >= raw.size) invalid("Truncated RAR Unicode name")
            return raw.u8(cursor++)
        }
        val high = next() shl 8
        val name = StringBuilder()
        while (cursor < raw.size) {
            val flags = next()
            for (shift in 6 downTo 0 step 2) {
                when ((flags ushr shift) and 3) {
                    0 -> name.append(next().toChar())
                    1 -> name.append((high or next()).toChar())
                    2 -> name.append((next() or (next() shl 8)).toChar())
                    else -> {
                        val run = next()
                        val count = (run and 127) + 2
                        val corrected = run >= 128
                        val delta = if (corrected) next() else 0
                        if (count > separator - name.length) invalid("Invalid RAR name reference")
                        repeat(count) {
                            val low = (raw.u8(name.length) + delta) and 255
                            name.append(((if (corrected) high else 0) or low).toChar())
                        }
                    }
                }
                MoltRarIndexBudget.requireDecodedChars(name.length)
                if (cursor == raw.size) break
            }
        }
        if (name.isEmpty() || !Charsets.UTF_8.newEncoder().canEncode(name)) invalid("Invalid RAR UTF-16 name")
        val resolved = safe(name.toString())
        if ('?' in legacy) {
            // A placeholder is only meaningful in the corresponding Unicode
            // component. It cannot disguise a second ASCII path or topology.
            val fallback = legacy.replace('\\','/').trimEnd('/').split('/')
            val decoded = resolved.split('/')
            if (fallback.size != decoded.size || fallback.indices.any { index ->
                    '?' in fallback[index] && decoded[index].all { it.code < 128 }
                }) invalid("Ambiguous RAR Unicode fallback")
        }
        return resolved
    }

    // Keep the original codec version, dictionary flags and checksums. A fabricated
    // RAR 2.9 header cannot describe older independent streams.
    fun decode(source: RandomAccessSource, entry: StoredMember): ByteArray =
        decodeBlock(source, entry, null, legacy = true)

    // EXTTIME follows the name and optional salt. Modification time reuses
    // the DOS timestamp in the fixed header. Other present times add four bytes.
    private fun readTimes(block: ByteArray, start: Int): Pair<Int, Int> {
        if (start > block.size - 2) invalid("Missing RAR extended time flags")
        val flags = block.u16(start)
        var end = start + 2
        for (shift in 12 downTo 0 step 4) {
            val mode = (flags ushr shift) and 15
            if (mode and 8 != 0) {
                if (shift != 12) end += 4
                end += mode and 3
            }
        }
        if (end != block.size) invalid("Invalid RAR extended time size")
        val mode = (flags ushr 12) and 15
        var fraction = 0
        // Optional mtime fraction consists of the high bytes of a 24-bit
        // little-endian 100 ns counter. Keep exact framing checks above.
        if (mode and 8 != 0) {
            val count = mode and 3
            repeat(count) { index ->
                fraction = fraction or (block.u8(start + 2 + index) shl ((3 - count + index) * 8))
            }
        }
        return mode to fraction
    }

    /** Decode an archive comment only to authenticate its declared size/CRC.
     * The service remains byte-for-byte in the original archive; the temporary
     * virtual ordinary file is never written to disk and its text is not logged.
     */
    private fun verifyComment(block: ByteArray, packed: ByteArray) {
        val size = block.u32(11)
        if (size > MAX_LEGACY_COMMENT) unsupported()
        val method = block.u8(25)
        val plain = if (method == 0x30) {
            if (packed.size.toLong() != size) invalid("Invalid stored RAR comment length")
            packed
        } else {
            if (method !in 0x31..0x35 || block.u8(24) !in listOf(20, 26, 29) ||
                packed.isEmpty() || size == 0L || !RustBridge.isLoaded()
            ) unsupported()
            // Service fields mirror a file header, but carry service-specific
            // attributes. Frame only this independent stream as a regular file.
            val framed = block.clone()
            framed[2] = 0x74
            framed[3] = 0
            framed[4] = 0x80.toByte()
            framed[15] = 2
            framed[28] = 32
            for (i in 29..31) framed[i] = 0
            val headerCrc = CRC32().apply { update(framed, 2, framed.size - 2) }.value
            framed[0] = headerCrc.toByte()
            framed[1] = (headerCrc ushr 8).toByte()
            RustBridge.lowspaceDecodeRar4(framed + packed, size.toInt(), byteArrayOf())
                ?: invalid("RAR comment decompression or checksum failed")
        }
        try {
            if (plain.size.toLong() != size || CRC32().apply { update(plain) }.value != block.u32(16)) {
                invalid("Invalid RAR comment checksum")
            }
        } finally {
            if (plain !== packed) plain.fill(0)
        }
    }

    fun parse(source: RandomAccessSource, limits: LowSpaceLimits, structureLimit: Long = Long.MAX_VALUE,
              allowEmpty: Boolean = false, password: ByteArray? = null,
              authenticatedLegacyProjection: Boolean = false): StoredArchive =
        parseLayout(source, limits, structureLimit, allowEmpty, password, authenticatedLegacyProjection,
            restoringVisibleOriginal = false)

    /** Layout-only validation for a reversible, byte-exact rollback.
     * No file decryption or destructive cut is authorized by this method.
     * Header-encrypted archives retain their normal password/work checks. */
    fun parseForRollback(source: RandomAccessSource, limits: LowSpaceLimits, password: ByteArray?,
                         structureLimit: Long = Long.MAX_VALUE, allowEmpty: Boolean = false): StoredArchive =
        parseLayout(source, limits, structureLimit, allowEmpty, password, false, restoringVisibleOriginal = true)

    private fun parseLayout(source: RandomAccessSource, limits: LowSpaceLimits, structureLimit: Long,
                            allowEmpty: Boolean, password: ByteArray?, authenticatedLegacyProjection: Boolean,
                            restoringVisibleOriginal: Boolean): StoredArchive {
        // Only the hidden-header parser supplies this projection after every
        // header and the exact encrypted ENDARC have authenticated. Do not
        // relax the visible-name legacy password contract for empty records.
        require(!authenticatedLegacyProjection || source is LowSpaceRar5Hidden.Projection)
        if (LowSpaceRar5.matches(source)) {
            if (LowSpaceRar5Hidden.matches(source)) return LowSpaceRar5Hidden.parse(source, limits, structureLimit, allowEmpty, password)
            return if (restoringVisibleOriginal) LowSpaceRar5.parseForRollback(source, limits, structureLimit, allowEmpty)
                else LowSpaceRar5.parse(source, limits, structureLimit, allowEmpty)
        }
        if (LowSpaceRar4Hidden.matches(source)) return LowSpaceRar4Hidden.parse(source, limits, structureLimit, allowEmpty, password)
        val length = source.length
        if (length < PREFIX_SIZE || !LowSpaceZipFormat.readBytes(source, 0, 7).contentEquals(marker)) unsupported()
        val main = header(source, 7)
        if (main.size != 13 || main.u8(2) != 0x73 || main.u16(3) !in listOf(0, 8, 0x40, 0x48)) unsupported()
        val solidArchive = main.u16(3) and 8 != 0
        val hasRecovery = main.u16(3) and 0x40 != 0
        if (hasRecovery && length > LowSpaceLegacyRarRecovery.MAX_PREFIX + LowSpaceLegacyRarRecovery.MAX_TRAILER) unsupported()
        val replayWindow = ReplayWindow(solidArchive)
        val passwordWork = if (restoringVisibleOriginal) null else MoltRarPasswordWork.rar4(solidArchive)
        val structure = StructureHash(structureLimit)
        structure.add(0, marker)
        structure.add(7, main)
        replayWindow.metadata(PREFIX_SIZE.toInt())
        val entries = ArrayList<StoredMember>()
        val names = HashSet<String>()
        val indexBudget = MoltRarIndexBudget()
        val timestampZone = try { ZoneId.systemDefault() } catch (_: Exception) { null }
        var offset = PREFIX_SIZE
        var commentEnd: Long? = null
        var recovery: LowSpaceLegacyRarRecovery.Profile? = null
        var total = 0L
        while (true) {
            val block = header(source, offset)
            structure.add(offset, block)
            replayWindow.metadata(block.size)
            val data = offset + block.size
            if (block.contentEquals(endHeader)) {
                if (data != length || hasRecovery != (recovery != null)) invalid("Invalid RAR end/recovery record")
                break
            }
            if (recovery != null) unsupported()
            if (LowSpaceLegacyRarRecovery.matches(block)) {
                if (!hasRecovery) unsupported()
                recovery = LowSpaceLegacyRarRecovery.verify(source,offset,data,block)
                offset = data + block.u32(7)
                if (offset == length) {
                    // RAR 2.x Protect! may itself be the final block. The
                    // exact complete CRC table and parity prove its entire
                    // prefix and declared payload; no general missing-ENDARC
                    // archive is admitted.
                    if (!recovery.classic) invalid("Missing RAR end record")
                    recovery = recovery.copy(endMarker=false)
                    break
                }
                continue
            }
            // The optional creator marker is a single stored service record.
            if (offset == PREFIX_SIZE && block.u8(2) == 0x7a && block.size == 36 &&
                block.u16(3) == 0xc000 && block.u16(26) == 4 && block.u8(25) == 0x30 &&
                block.copyOfRange(32, 36).contentEquals("RARS".toByteArray())
            ) {
                val count = block.u32(7)
                if (count !in 5L..4096L || count != block.u32(11) || count > length - data) invalid("Invalid RARS marker")
                val payload = LowSpaceZipFormat.readBytes(source, data, count.toInt())
                structure.add(data, payload)
                replayWindow.metadata(payload.size)
                if (CRC32().apply { update(payload) }.value != block.u32(16) ||
                    !payload.decodeToString().startsWith("rars/")
                ) invalid("Invalid RARS marker")
                offset = data + count
                continue
            }
            // A single leading CMT is archive-level metadata, not a user file.
            // Never admit attached per-file services or protected auxiliary data.
            if (entries.isEmpty() && block.u8(2) == 0x7a && block.size == 35 &&
                block.u16(3) == 0x8000 && block.u16(26) == 3 &&
                block.copyOfRange(32, 35).contentEquals("CMT".toByteArray())
            ) {
                if (commentEnd != null || block.u8(15) !in 0..3) unsupported()
                val count = block.u32(7)
                if (count > MAX_LEGACY_COMMENT || count > length - data ||
                    data + count > MAX_LEADING_SERVICE_BYTES
                ) unsupported()
                val payload = LowSpaceZipFormat.readBytes(source, data, count.toInt())
                verifyComment(block, payload)
                structure.add(data, payload)
                replayWindow.metadata(payload.size)
                offset = data + count
                commentEnd = offset
                continue
            }
            if (block.u8(2) != 0x74 || block.size < 33) unsupported()
            val flags = block.u16(3)
            // Accept only salted RAR 3+ encryption with visible file headers.
            if ((flags and 0xe80b) != 0x8000) unsupported()
            val solidMember = flags and 0x10 != 0
            if (solidMember && !solidArchive) unsupported()
            val encrypted = flags and 4 != 0
            if (encrypted != (flags and 0x400 != 0)) unsupported()
            val directory = (flags and 0xe0) == 0xe0
            val large = (flags and 0x100) != 0
            val nameOffset = if (large) 40 else 32
            val nameEnd = nameOffset + block.u16(26)
            val fieldsEnd = nameEnd + if (encrypted) 8 else 0
            if (nameEnd <= nameOffset || fieldsEnd > block.size) unsupported()
            val extraTime = if (flags and 0x1000 != 0) readTimes(block, fieldsEnd) else {
                if (fieldsEnd != block.size) unsupported()
                0 to 0
            }
            val attrs = block.u32(28).toInt()
            when (block.u8(15)) {
                0, 1, 2 -> if ((attrs and 0x408) != 0 || ((attrs and 0x10) != 0) != directory) unsupported()
                3 -> {
                    val type = if (directory) 0x4000 else 0x8000
                    if ((attrs and 0xf000) != type) unsupported()
                }
                else -> unsupported()
            }
            val packed = block.memberSize(7, 32, large)
            val size = block.memberSize(11, 36, large)
            // RAR4 WinRAR solid archives may also mark zero-data directory
            // headers solid, without feeding any dictionary payload.
            if (directory && (packed != 0L || size != 0L || block.u32(16) != 0L || block.u8(25) != 0x30)) unsupported()
            if (packed > length - data) invalid("Truncated RAR payload")
            // RAR4 writers may flag a visible directory as encrypted despite
            // an empty payload. Its zero size/CRC are checked above; there is
            // nothing to decrypt or a password verifier to authenticate.
            val hiddenEmpty = authenticatedLegacyProjection && !directory && size == 0L && packed == 0L &&
                block.u32(16) == 0L && block.u8(25) == 0x30 && !solidMember
            // Stock RAR3/4 compressed empty files can carry a complete salted
            // AES block with the canonical zero-length compressed stream.
            // Never rely on CRC(empty) as a password check: the native reader
            // verifies the entire decrypted block (including its padding).
            val authenticatedCompressedEmpty = encrypted && !directory && !solidMember &&
                size == 0L && packed == 16L && block.u32(16) == 0L &&
                block.u8(24) == 29 && block.u8(25) in 0x31..0x35
            if (encrypted && (block.u8(24) != 29 ||
                    (!directory && !hiddenEmpty && (packed < 16 || packed % 16 != 0L ||
                        (size == 0L && !authenticatedCompressedEmpty) ||
                        size > Long.MAX_VALUE - 15 || !RustBridge.isLoaded())))
            ) unsupported()
            val compressed = when (block.u8(25)) {
                0x30 -> {
                    if (packed != (if (encrypted) (size + 15) and -16L else size)) invalid("Invalid stored RAR size")
                    false
                }
                in 0x31..0x35 -> {
                    val version = block.u8(24)
                    if ((version != 20 && version != 26 && version != 29) || packed <= 0L ||
                        (size == 0L && !authenticatedCompressedEmpty) || !RustBridge.isLoaded()
                    ) unsupported()
                    true
                }
                else -> unsupported()
            }
            if (hasRecovery && entries.size >= LowSpaceLegacyRarRecovery.MAX_MEMBERS) unsupported()
            if (entries.size >= limits.maxEntries || size > limits.maxEntryBytes || size > limits.maxTotalBytes - total) {
                throw LowSpaceException(LowSpaceFailure.RATIO_LIMIT_EXCEEDED, "RAR exceeds extraction limits")
            }
            val unicode = flags and 0x200 != 0
            MoltRarIndexBudget.requireEncodedName(nameEnd - nameOffset, legacyDual = unicode)
            val relative = memberPath(block.copyOfRange(nameOffset, nameEnd), unicode, directory)
            val collision = LowSpaceZipFormat.collisionKey(relative)
            indexBudget.member(relative, collision)
            if (!names.add(collision)) {
                throw LowSpaceException(LowSpaceFailure.DUPLICATE_PATH, "Duplicate RAR member")
            }
            if (compressed) LowSpaceZipFormat.checkCompressionRatio(relative, packed, size, limits)
            if (solidMember && (block.u8(24) !in listOf(20, 26, 29) || !RustBridge.isLoaded())) unsupported()
            val replay = replayWindow.member(offset, data + packed, size, directory, solidMember)
            passwordWork?.member(directory, solidMember, if (encrypted && !directory && !hiddenEmpty) 1L else 0L)
            entries += StoredMember(relative, directory, offset, data, size, data + packed, block.u32(16), compressed,
                encrypted = encrypted && !directory && !hiddenEmpty, rarReplayIndex = replay.index,
                rarReplayBytes = replay.bytes, rarReplayStart = replay.start,
                modifiedMillis = if (directory) null else MoltFileTimes.rar4ModifiedMillis(
                    block.u32(20), extraTime.first, extraTime.second, timestampZone
                ))
            total += size
            offset = data + packed
        }
        if (entries.isEmpty() && !allowEmpty) throw LowSpaceException(LowSpaceFailure.EMPTY, "Empty RAR")
        LowSpaceZipFormat.requireConsistentOutputPaths(entries.asSequence().map { it.relativePath to it.isDirectory })
        val emptyBoundary = commentEnd ?: PREFIX_SIZE
        return StoredArchive(entries, length, rarStructureSha = structure.finish(),
            rarEmptyBoundary = emptyBoundary, rarUserMetadata = commentEnd != null,
            rarLegacyRecovery = recovery?.let { LowSpaceLegacyRarRecovery.plan(it,entries,emptyBoundary,length) })
    }

    /** Bounded empty-container check shared by recovery and deletion. Also rejects
     * a forged legacy prefix or a claimed empty cut which actually retains a file. */
    fun isEmptyRemainder(source: RandomAccessSource, boundary: Long, patch: ByteArray, password: ByteArray? = null): Boolean {
        if (source.length != boundary + patch.size || source.length > LowSpaceRar5.MAX_EMPTY_SIZE) return false
        val expected = if (LowSpaceRar5.matches(source)) LowSpaceRar5.endHeader else endHeader
        val empty = parse(source, LowSpaceLimits(maxEntries = 0), allowEmpty = true, password = password)
        val recovery = empty.rarRecovery
        val legacyRecovery = empty.rarLegacyRecovery
        val trailerMatches = when {
            empty.rarHidden != null -> patch.contentEquals(empty.rarHidden.originalEnd)
            recovery != null -> recovery.offset == boundary && patch.size <= LowSpaceRar5.MAX_RR_TRAILER
            legacyRecovery != null -> legacyRecovery.offset == boundary && patch.size <= LowSpaceLegacyRarRecovery.MAX_TRAILER
            else -> patch.contentEquals(expected)
        }
        return trailerMatches && empty.entries.isEmpty() && boundary == empty.rarEmptyBoundary
    }

    fun needsSeekableStream(entry: StoredMember): Boolean =
        !entry.isDirectory && entry.sevenZ == null &&
            // A header-authenticated empty legacy file has no ciphertext.
            // Its exact zero size and CRC have already been validated.
            !(entry.rarHidden != null && !entry.rar5Encoded && !entry.encrypted && entry.size == 0L &&
                entry.dataOffset == entry.memberEndOffset && entry.crc32 == 0L) &&
            // Legacy compressed empty files may have one real AES block.
            // Its special native verifier authenticates the entire canonical
            // block; a zero-output stream must not be treated as that proof.
            !(entry.rarHidden != null && !entry.rar5Encoded && entry.encrypted && entry.size == 0L &&
                entry.memberEndOffset - entry.dataOffset == 16L) &&
            (entry.rarHidden != null || entry.rar5Encoded || entry.rar29Compressed || entry.encrypted || entry.rarReplayIndex >= 0) &&
            (entry.rarHidden != null || entry.rarReplayIndex >= 0 ||
                entry.memberEndOffset - entry.dataOffset > MAX_CODEC_BYTES || entry.size > MAX_CODEC_BYTES)

    private fun replayPrefix(source: RandomAccessSource, legacy: Boolean): ByteArray {
        // Preserve the full verified main header, including a RAR5 locator.
        if (!legacy) return LowSpaceRar5.solidPrefix(source)
        val prefix = LowSpaceZipFormat.readBytes(source, 0, PREFIX_SIZE.toInt())
        if (!prefix.copyOfRange(0, 7).contentEquals(marker) ||
            prefix.u8(9) != 0x73 || prefix.u16(10) !in listOf(8,0x48) || prefix.u16(12) != 13 ||
            prefix.u16(7) != (CRC32().apply { update(prefix, 9, 11) }.value.toInt() and 0xffff)
        ) invalid("RAR solid main header changed")
        if (prefix.u16(10) == 0x48) {
            // The virtual dictionary replay ends immediately after its last
            // member. Clear the RR flag in this synthetic header only.
            prefix[10] = 8
            val crc = CRC32().apply { update(prefix,9,11) }.value
            prefix[7] = crc.toByte()
            prefix[8] = (crc ushr 8).toByte()
        }
        return prefix
    }

    /** Virtual RAR archive over the original member on the pinned source; never
     * duplicate packed bytes or allocate the complete decoded member. The Rust
     * reader can seek, but its native sink must consume/verify through EOF. */
    fun streamSeekable(source: RandomAccessSource, entry: StoredMember, password: ByteArray?,
                       checkCancelled: () -> Unit, consume: (ByteArray, Int, Int) -> Unit) {
        if ((entry.encrypted || entry.rarHidden != null) && (password == null || password.isEmpty())) {
            throw LowSpaceException(LowSpaceFailure.PASSWORD_REQUIRED, "RAR password required")
        }
        val key = password ?: byteArrayOf()
        checkCancelled()
        val replay = entry.rarReplayIndex >= 0
        val legacy = !entry.rar5Encoded
        val prefix = when {
            entry.rarHidden != null -> entry.rarHidden.prefix
            replay -> replayPrefix(source, legacy)
            legacy -> marker + byteArrayOf(-49, -112, 115, 0, 0, 13, 0, 0, 0, 0, 0, 0, 0)
            else -> byteArrayOf(82, 97, 114, 33, 26, 7, 1, 0, -59, 26, 51, 50, 3, 1, 0, 0)
        }
        val trailer = entry.rarHidden?.originalEnd ?: if (legacy) endHeader else LowSpaceRar5.endHeader
        val originalStart = if (replay) entry.rarReplayStart else entry.memberStartOffset
        if (originalStart !in 0..entry.memberStartOffset) invalid("Invalid RAR replay start")
        val blockLength = entry.memberEndOffset - originalStart
        if (blockLength <= 0 || blockLength > Long.MAX_VALUE - prefix.size - trailer.size) invalid("Invalid RAR block length")
        val dataEnd = prefix.size + blockLength
        val length = dataEnd + trailer.size
        var position = 0L
        val error = java.util.concurrent.atomic.AtomicReference<Exception>()
        val input = object : java.io.InputStream() {
            override fun read(): Int {
                val one = ByteArray(1)
                return if (read(one, 0, 1) == 1) one[0].toInt() and 255 else -1
            }
            override fun reset() { position = 0 }
            override fun skip(n: Long): Long {
                val count = n.coerceIn(0L, length - position)
                position += count
                return count
            }
            override fun read(bytes: ByteArray, offset: Int, len: Int): Int {
                if (len == 0) return 0
                if (position >= length) return -1
                return try {
                    checkCancelled()
                    // A read stops at a virtual segment boundary; Rust can request more.
                    val count = when {
                        position < prefix.size -> minOf(len, prefix.size - position.toInt()).also {
                            prefix.copyInto(bytes, offset, position.toInt(), position.toInt() + it)
                        }
                        position < dataEnd -> minOf(len.toLong(), dataEnd - position).toInt().also {
                            source.readFully(originalStart + (position - prefix.size), bytes, offset, it)
                        }
                        else -> minOf(len.toLong(), length - position).toInt().also {
                            val start = (position - dataEnd).toInt()
                            trailer.copyInto(bytes, offset, start, start + it)
                        }
                    }
                    position += count
                    count
                } catch (e: Exception) {
                    error.compareAndSet(null, e)
                    -1
                }
            }
        }
        val crc = entry.crc32?.let { CRC32() }
        var written = 0L
        val sink = object : java.io.OutputStream() {
            override fun write(value: Int) = write(byteArrayOf(value.toByte()), 0, 1)
            override fun write(bytes: ByteArray, offset: Int, len: Int) {
                checkCancelled()
                if (len > entry.size - written) invalid("RAR output exceeds declared size")
                crc?.update(bytes, offset, len)
                consume(bytes, offset, len)
                written += len
            }
        }
        val memberOffset = prefix.size.toLong() + (entry.memberStartOffset - originalStart)
        val index = if (replay) entry.rarReplayIndex else 0
        val replaySize = if (replay) entry.rarReplayBytes else entry.size
        val verified = if (entry.rarHidden != null) {
            RustBridge.lowspaceStreamRarProtectedSource(input, legacy, dataEnd, memberOffset, index, replaySize, entry.size, key, sink)
        } else {
            RustBridge.lowspaceStreamRarSource(input, legacy, dataEnd, memberOffset, index, replaySize, entry.size, key, sink)
        }
        error.get()?.let { throw it }
        if (!verified || written != entry.size || crc?.value != entry.crc32) {
            throw LowSpaceException(if (entry.encrypted) LowSpaceFailure.WRONG_PASSWORD else LowSpaceFailure.VERIFY_FAILED,
                "RAR streamed member verification failed")
        }
    }

    fun decodeBlock(source: RandomAccessSource, entry: StoredMember, password: ByteArray?, legacy: Boolean): ByteArray {
        if (entry.encrypted && (password == null || password.isEmpty())) {
            throw LowSpaceException(LowSpaceFailure.PASSWORD_REQUIRED, "RAR password required")
        }
        if (legacy && entry.rarHidden != null && entry.encrypted && !entry.isDirectory && entry.size == 0L) {
            val credential = checkNotNull(password)
            val headerBytes = entry.dataOffset - entry.memberStartOffset
            if (headerBytes !in 24L..65544L || entry.memberEndOffset - entry.dataOffset != 16L) unsupported()
            val encryptedHeader = LowSpaceZipFormat.readBytes(source, entry.memberStartOffset, headerBytes.toInt())
            val decoded = RustBridge.lowspaceRar4PlainHeader(encryptedHeader, credential)
                ?: throw LowSpaceException(LowSpaceFailure.WRONG_PASSWORD, "RAR4 encrypted empty header verification failed")
            try {
                if (headerBytes != 8L + ((decoded.size.toLong() + 15L) and -16L)) invalid("RAR4 encrypted empty header geometry changed")
                val payload = LowSpaceZipFormat.readBytes(source, entry.dataOffset, 16)
                val frame = decoded + payload
                try {
                    return RustBridge.lowspaceDecodeRar4(frame, 0, credential)?.takeIf { it.isEmpty() }
                        ?: throw LowSpaceException(LowSpaceFailure.WRONG_PASSWORD, "RAR4 encrypted empty payload verification failed")
                } finally {
                    frame.fill(0)
                    payload.fill(0)
                }
            } finally {
                decoded.fill(0)
                encryptedHeader.fill(0)
            }
        }
        if (entry.isDirectory && entry.encrypted && entry.rarHidden != null) {
            val header = entry.rarHidden as? LowSpaceRar5Hidden.Header ?: unsupported()
            return header.verifyEncryptedDirectory(source, entry, password)
        }
        val count = (entry.memberEndOffset - entry.memberStartOffset).toInt()
        val block = LowSpaceZipFormat.readBytes(source, entry.memberStartOffset, count)
        val key = password ?: byteArrayOf()
        val output = if (legacy) {
            RustBridge.lowspaceDecodeRar4(block, entry.size.toInt(), key)
        } else {
            RustBridge.lowspaceDecodeRar5(block, entry.size.toInt(), key)
        }
        return output?.takeIf { it.size.toLong() == entry.size }
            ?: throw LowSpaceException(
                if (entry.encrypted) LowSpaceFailure.WRONG_PASSWORD else LowSpaceFailure.VERIFY_FAILED,
                "RAR member verification failed"
            )
    }
}
