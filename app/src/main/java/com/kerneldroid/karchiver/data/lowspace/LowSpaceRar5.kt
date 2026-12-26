package com.kerneldroid.karchiver.data.lowspace

import com.kerneldroid.karchiver.data.RustBridge
import java.util.zip.CRC32

/** CRC-checked physical framing for RAR5/7 reverse cuts; rars owns member decoding. */
internal object LowSpaceRar5 {
    private const val MAX_HEADER = 65536
    private val signature = byteArrayOf(82, 97, 114, 33, 26, 7, 1, 0)
    val endHeader get() = byteArrayOf(25, -78, 58, 53, 3, 5, 0, 0)
    const val PREFIX_SIZE = 16L
    // Published BLAKE2sp digest of the empty payload.
    private const val EMPTY_BLAKE2SP = "dd0e891776933f43c7d032b08a917e25741f8aa9a12c12e1cac8801500f2ca4f"
    // Same ceiling as RAR5_DICT_LIMIT_DEFAULT in the native Molt reader.
    private const val MAX_DICTIONARY = 64L * 1024 * 1024
    const val MAX_QO_PREFIX = 256
    private const val MAX_QO_BYTES = 8L * 1024 * 1024
    private const val MAX_QO_MEMBERS = 4096
    private const val MAX_COMMENT = 64 * 1024
    // Signature, at most three bounded headers, creator/comment payloads, and ENDARC.
    const val MAX_EMPTY_SIZE = PREFIX_SIZE + 3 * MAX_HEADER + 4096 + MAX_COMMENT + 8

    fun matches(source: RandomAccessSource) = source.length >= 8 &&
        LowSpaceZipFormat.readBytes(source, 0, 8).contentEquals(signature)

    private fun invalid(): Nothing = throw LowSpaceException(LowSpaceFailure.BAD_FORMAT, "Invalid RAR5 block")
    private fun unsupported(): Nothing = throw LowSpaceException(
        LowSpaceFailure.UNSUPPORTED_METHOD, "Unsupported RAR5 layout for in-place extraction"
    )

    private class Cursor(val bytes: ByteArray, var pos: Int = 0) {
        fun take(count: Int): ByteArray {
            if (count < 0 || count > bytes.size - pos) invalid()
            val start = pos
            pos += count
            return bytes.copyOfRange(start, pos)
        }

        fun number(): Long {
            var value = 0L
            for (shift in 0..56 step 7) {
                if (pos >= bytes.size) invalid()
                val byte = bytes[pos++].toInt() and 255
                value = value or ((byte and 127).toLong() shl shift)
                if (byte < 128) return value
            }
            // A writer can reserve all ten vint bytes. With a signed Long
            // offset only a zero terminator is representable in slot ten.
            if (pos < bytes.size && bytes[pos++].toInt() == 0) return value
            invalid()
        }

        fun small(): Int = number().takeIf { it <= Int.MAX_VALUE }?.toInt() ?: invalid()
        fun word(): Long = take(4).foldRight(0L) { b, n -> (n shl 8) or (b.toLong() and 255) }
    }

    private fun validateTimes(field: Cursor) {
        val flags = field.small()
        if (flags and 31 != flags || flags and 16 != 0 && flags and 1 == 0) unsupported()
        val count = Integer.bitCount(flags and 14)
        field.take(count * if (flags and 1 != 0) 4 else 8)
        if (flags and 16 != 0) repeat(count) { if (field.word() >= 1_000_000_000L) invalid() }
        if (field.pos != field.bytes.size) invalid()
    }

    private fun header(source: RandomAccessSource, offset: Long): Cursor {
        val left = source.length - offset
        if (left < 7) invalid()
        // The header length itself is at most three bytes. Do not read into
        // an unrelated member just to determine a short main header's extent.
        val prefix = Cursor(LowSpaceZipFormat.readBytes(source, offset, 7), 4)
        val size = prefix.small()
        if (prefix.pos - 4 > 3 || size !in 2..(MAX_HEADER - prefix.pos) || prefix.pos + size > left) invalid()
        val bytes = LowSpaceZipFormat.readBytes(source, offset, prefix.pos + size)
        val cursor = Cursor(bytes)
        val crc = cursor.word()
        if (crc != CRC32().apply { update(bytes, 4, bytes.size - 4) }.value ||
            cursor.small() != size || cursor.pos != prefix.pos
        ) invalid()
        return cursor
    }

    data class QuickOpen(val offset: Long, val original: ByteArray, val cleared: ByteArray)
    private data class Main(val header: ByteArray, val solid: Boolean, val metadata: Boolean, val quick: QuickOpen?) {
        val end: Long get() = 8L + header.size
    }

    private fun mainHeader(source: RandomAccessSource): Main {
        if (!matches(source)) invalid()
        val main = header(source, 8)
        if (main.small() != 1) unsupported()
        val flags = main.small()
        if (flags !in listOf(0, 1, 4, 5)) unsupported()
        val extra = if (flags and 1 != 0) main.small() else 0
        val archiveFlags = main.small()
        if (archiveFlags !in listOf(0, 4) || extra != main.bytes.size - main.pos) unsupported()
        var sawLocator = false
        var sawMetadata = false
        var quick: QuickOpen? = null
        while (main.pos < main.bytes.size) {
            val length = main.small()
            val recordStart = main.pos
            val field = Cursor(main.take(length))
            when (field.small()) {
                1 -> {
                    // WinRAR can reserve a locator even when there is no service to locate.
                    // Never leave a nonzero offset pointing past a future cut.
                    if (sawLocator) invalid()
                    sawLocator = true
                    val present = field.small()
                    if (present !in 0..3) unsupported()
                    if (present and 1 != 0) {
                        val start = recordStart + field.pos
                        val distance = field.number()
                        if (distance != 0L) {
                            if (archiveFlags != 0 || main.bytes.size + signature.size > MAX_QO_PREFIX ||
                                distance > Long.MAX_VALUE - signature.size) unsupported()
                            // Preserve the vint width; do not shift any original member.
                            val cleared = main.bytes.clone()
                            for (i in start until recordStart + field.pos - 1) cleared[i] = 0x80.toByte()
                            cleared[recordStart + field.pos - 1] = 0
                            val crc = CRC32().apply { update(cleared, 4, cleared.size - 4) }.value
                            repeat(4) { cleared[it] = (crc ushr (it * 8)).toByte() }
                            quick = QuickOpen(signature.size + distance, signature + main.bytes, signature + cleared)
                        }
                    }
                    if (present and 2 != 0 && field.number() != 0L) unsupported()
                }
                2 -> {
                    // Display-only original name/time: keep the bytes; never resolve this name.
                    if (sawMetadata) invalid()
                    sawMetadata = true
                    val present = field.small()
                    if (present !in 0..15) unsupported()
                    if (present and 1 != 0) {
                        val raw = field.take(field.small())
                        val end = raw.indexOf(0).let { if (it < 0) raw.size else it }
                        try { raw.decodeToString(endIndex = end, throwOnInvalidSequence = true) }
                        catch (_: java.nio.charset.CharacterCodingException) { invalid() }
                    }
                    if (present and 2 != 0) field.take(if (present and 12 == 4) 4 else 8)
                }
                else -> unsupported()
            }
            if (field.pos != field.bytes.size) invalid()
        }
        return Main(main.bytes, archiveFlags == 4, sawMetadata, quick)
    }

    /** Every discarded byte must belong to a verified cache record whose data
     * is an exact copy of a real regular-file/directory header. */
    private fun validateQuickOpen(source: RandomAccessSource, quickStart: Long, data: Long, end: Long,
                                  entries: List<StoredMember>, checksum: Long?) {
        var pos = data
        var previous = -1L
        var count = 0
        val crc = CRC32()
        while (pos < end) {
            val h = header(source, pos)
            val length = h.bytes.size
            if (length > end - pos || ++count > entries.size || h.number() != 0L) invalid()
            val distance = h.number()
            if (distance > quickStart) invalid()
            val at = quickStart - distance
            if (at <= previous) invalid()
            val idx = entries.binarySearchBy(at) { it.memberStartOffset }
            if (idx < 0) unsupported()
            val cached = h.take(h.small())
            if (h.pos != h.bytes.size || cached.size.toLong() != entries[idx].dataOffset - at ||
                !cached.contentEquals(LowSpaceZipFormat.readBytes(source, at, cached.size))) invalid()
            crc.update(h.bytes)
            pos += length
            previous = at
        }
        if (checksum != null && crc.value != checksum) invalid()
    }

    /** A journal may rewrite only the CRC and the quick-open value from nonzero
     * to padded zero at its original width. Rule applies on save and recovery. */
    fun validQuickTransition(old: ByteArray, cleared: ByteArray, offset: Long): Boolean {
        if (old.size !in 16..MAX_QO_PREFIX || old.size != cleared.size) return false
        val view = object : RandomAccessSource {
            override val length = old.size.toLong()
            override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
                old.copyInto(buffer, dstOffset, offset.toInt(), offset.toInt() + count)
            }
            override fun close() = Unit
        }
        return try {
            val quick = mainHeader(view).quick
            quick != null && quick.offset == offset && quick.original.contentEquals(old) && quick.cleared.contentEquals(cleared)
        } catch (_: LowSpaceException) { false }
    }

    fun solidPrefix(source: RandomAccessSource): ByteArray {
        val main = mainHeader(source)
        if (!main.solid) invalid()
        return signature + main.header
    }

    fun parse(source: RandomAccessSource, limits: LowSpaceLimits, structureLimit: Long = Long.MAX_VALUE,
              allowEmpty: Boolean = false): StoredArchive {
        val main = mainHeader(source)
        // Replaying preceding history in reverse extraction is bounded. No
        // unbounded quadratic traversal or disk-backed decode workspace.
        val replayWindow = LowSpaceRarFormat.ReplayWindow(main.solid, main.end)
        val structure = LowSpaceRarFormat.StructureHash(structureLimit)
        structure.add(0, signature)
        structure.add(8, main.header)
        replayWindow.metadata(main.end.toInt())
        var offset = main.end
        var commentEnd: Long? = null
        var creatorSeen = false
        var sawQuickOpen = false
        var total = 0L
        val entries = ArrayList<StoredMember>()
        val names = HashSet<String>()
        while (true) {
            val h = header(source, offset)
            structure.add(offset, h.bytes)
            replayWindow.metadata(h.bytes.size)
            val data = offset + h.bytes.size
            val kind = h.small()
            val flags = h.small()
            if (kind == 5) {
                if (flags !in listOf(0, 4) || h.number() != 0L || h.pos != h.bytes.size || data != source.length) unsupported()
                if ((main.quick != null) != sawQuickOpen) invalid()
                break
            }
            if (sawQuickOpen) unsupported() // QO must immediately precede ENDARC.
            if (flags > 3 && !(kind == 3 && flags == 6)) unsupported()
            val extra = if (flags and 1 != 0) h.small() else 0
            val packed = if (flags and 2 != 0) h.number() else 0L
            if (packed > source.length - data) invalid()
            val end = data + packed
            if (kind == 3 && main.quick?.offset == offset) {
                if (entries.isEmpty() || packed !in 1..MAX_QO_BYTES || flags !in listOf(2, 3, 6)) unsupported()
                val fileFlags = h.small()
                if (fileFlags !in listOf(0, 4) || h.number() != packed || h.small() != 0) unsupported()
                val checksum = if (fileFlags == 4) h.word() else null
                if (h.small() != 0 || h.small() !in 0..1 || !h.take(h.small()).contentEquals(byteArrayOf(81, 79))) unsupported()
                if (extra != h.bytes.size - h.pos) invalid()
                if (flags and 1 != 0 && (h.small() != 1 || h.small() != 7 || h.pos != h.bytes.size)) unsupported()
                validateQuickOpen(source, offset, data, end, entries, checksum)
                sawQuickOpen = true
                offset = end
                continue
            }
            // Only a leading, bounded, independently checksummed, plain service may
            // be detached from the file records. Never treat file services as comments.
            if (kind == 3 && entries.isEmpty() && flags in listOf(2, 3, 6)) {
                val serviceFlags = h.small()
                if (serviceFlags != 4 || h.number() != packed || h.small() != 0) unsupported()
                val checksum = h.word()
                if (h.small() != 0 || h.small() !in 0..1) unsupported()
                val type = h.take(h.small()).decodeToString()
                if (extra != h.bytes.size - h.pos) invalid()
                if (flags and 1 != 0) {
                    // rars stores a zero-length supplementary service-data record.
                    if (type != "CMT" || h.small() != 1 || h.small() != 7 || h.pos != h.bytes.size) unsupported()
                }
                val isComment = when (type) {
                    "CMT" -> {
                        if (commentEnd != null || packed > MAX_COMMENT) unsupported()
                        true
                    }
                    "RARS" -> {
                        if (creatorSeen || packed !in 5L..4096L || flags != 6) unsupported()
                        creatorSeen = true
                        false
                    }
                    else -> unsupported()
                }
                val payload = LowSpaceZipFormat.readBytes(source, data, packed.toInt())
                if (CRC32().apply { update(payload) }.value != checksum) invalid()
                if (isComment) {
                    try { payload.decodeToString(throwOnInvalidSequence = true) }
                    catch (_: java.nio.charset.CharacterCodingException) { invalid() }
                    commentEnd = end
                } else if (!payload.decodeToString().startsWith("rars/")) invalid()
                structure.add(data, payload)
                replayWindow.metadata(payload.size)
                offset = end
                continue
            }
            if (kind != 2) unsupported()
            val fileFlags = h.small()
            if (fileFlags > 7) unsupported()
            val directory = fileFlags and 1 != 0
            val size = h.number()
            val attrs = h.small()
            if (fileFlags and 2 != 0) h.word()
            val crc = if (fileFlags and 4 != 0) h.word() else null
            val compression = h.small()
            val solidMember = compression and 64 != 0
            if (solidMember && !main.solid) unsupported()
            val version = compression and 63
            if (version > 1 || (version == 0 && compression ushr 14 != 0) ||
                compression ushr 21 != 0) unsupported()
            val method = (compression shr 7) and 7
            if (method > 5) unsupported()
            if (method != 0) {
                val power = (compression ushr 10) and 31
                val fraction = (compression ushr 15) and 31
                val dictionary = (32L + fraction) shl (power + 12)
                if (dictionary > MAX_DICTIONARY) throw LowSpaceException(
                    LowSpaceFailure.UNSUPPORTED_METHOD, "RAR5 dictionary exceeds the 64 MiB decoder limit"
                )
            }
            val host = h.small()
            when (host) {
                0 -> if (attrs and 0x408 != 0 || !directory && attrs and 0x10 != 0) unsupported()
                1 -> if (attrs and 0xf000 != (if (directory) 0x4000 else 0x8000)) unsupported()
                else -> unsupported()
            }
            val name = try {
                h.take(h.small()).decodeToString(throwOnInvalidSequence = true)
            } catch (_: java.nio.charset.CharacterCodingException) { invalid() }
            // The shared output/journal path representation normalizes backslashes.
            // On Unix a backslash in a RAR5 name is literal, not a separator.
            // Mapped high-ASCII names cannot be represented portably either.
            if ((host == 1 && '\\' in name) || '\ufffe' in name) unsupported()
            if (!directory && (name.endsWith('/') || name.endsWith('\\'))) invalid()
            if (extra != h.bytes.size - h.pos) invalid()
            var encrypted = false
            var hasPasswordCheck = false
            var hash = false
            var emptyHash = false
            var timestamps = false
            while (h.pos < h.bytes.size) {
                val field = Cursor(h.take(h.small()))
                when (field.small()) {
                    1 -> {
                        if (encrypted || field.number() != 0L) unsupported()
                        val encryptionFlags = field.small()
                        if (encryptionFlags !in 0..3 || (field.take(1)[0].toInt() and 255) > 20) unsupported()
                        // Salt + IV, then an optional password check and its checksum.
                        hasPasswordCheck = encryptionFlags and 1 != 0
                        val expected = 32 + if (hasPasswordCheck) 12 else 0
                        if (field.bytes.size - field.pos != expected) invalid()
                        encrypted = true
                    }
                    2 -> {
                        // A hash can replace CRC32 only when rars can verify this exact record.
                        if (hash || field.number() != 0L) unsupported()
                        if (field.bytes.size - field.pos != 32) invalid()
                        if (directory) emptyHash = field.take(32).toHex() == EMPTY_BLAKE2SP
                        hash = true
                    }
                    3 -> {
                        if (timestamps) invalid()
                        timestamps = true
                        validateTimes(field)
                    }
                    else -> unsupported() // redirects, versioned files and unknown dependencies
                }
            }
            if (directory && (size != 0L || packed != 0L || method != 0 || solidMember)) invalid()
            // Our native writer annotates visible, empty directory records with encryption
            // metadata too. They have no ciphertext: require a verifiable password check.
            if (directory && encrypted && (!hasPasswordCheck || crc == null || hash)) unsupported()
            if (directory && !encrypted && ((crc != null && crc != 0L) || (hash && !emptyHash))) invalid()
            if (!directory && crc == null && !hash) unsupported()
            val native = encrypted || (!directory && (method != 0 || hash || solidMember))
            if (!native && size != packed) invalid()
            if (native && !RustBridge.isLoaded()) unsupported()
            if (main.quick != null && entries.size >= MAX_QO_MEMBERS) unsupported()
            if (entries.size >= limits.maxEntries || size > limits.maxEntryBytes || size > limits.maxTotalBytes - total) {
                throw LowSpaceException(LowSpaceFailure.RATIO_LIMIT_EXCEEDED, "RAR5 exceeds extraction limits")
            }
            val relative = LowSpaceZipFormat.sanitizeRelativePath(name, directory)
                ?: throw LowSpaceException(LowSpaceFailure.UNSAFE_PATH, "Unsafe RAR5 path")
            if (!names.add(LowSpaceZipFormat.collisionKey(relative))) {
                throw LowSpaceException(LowSpaceFailure.DUPLICATE_PATH, "Duplicate RAR5 path")
            }
            if (!directory) LowSpaceZipFormat.checkCompressionRatio(relative, packed, size, limits)
            val replay = replayWindow.member(offset, end, size, directory, solidMember)
            entries += StoredMember(relative, directory, offset, data, size, end,
                crc32 = if (encrypted || directory) null else crc, rar5Encoded = native, encrypted = encrypted,
                rarReplayIndex = replay.index, rarReplayBytes = replay.bytes, rarReplayStart = replay.start)
            total += size
            offset = end
        }
        if (entries.isEmpty() && !allowEmpty) throw LowSpaceException(LowSpaceFailure.EMPTY, "Empty RAR5")
        return StoredArchive(entries, source.length, rar5 = true, rarStructureSha = structure.finish(), rar5EmptyBoundary = commentEnd ?: main.end, rarUserMetadata = main.metadata || commentEnd != null, rarQuickOpen = main.quick)
    }
}
