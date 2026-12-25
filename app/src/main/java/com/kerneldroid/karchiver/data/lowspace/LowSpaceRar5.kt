package com.kerneldroid.karchiver.data.lowspace

import com.kerneldroid.karchiver.data.RustBridge
import java.util.zip.CRC32

/** Physical boundaries for independent RAR5 files. rars owns decompression and decryption. */
internal object LowSpaceRar5 {
    private const val MAX_HEADER = 65536
    private val signature = byteArrayOf(82, 97, 114, 33, 26, 7, 1, 0)
    val endHeader get() = byteArrayOf(25, -78, 58, 53, 3, 5, 0, 0)
    const val PREFIX_SIZE = 16L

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
            invalid()
        }

        fun small(): Int = number().takeIf { it <= Int.MAX_VALUE }?.toInt() ?: invalid()
        fun word(): Long = take(4).foldRight(0L) { b, n -> (n shl 8) or (b.toLong() and 255) }
    }

    private fun header(source: RandomAccessSource, offset: Long): Cursor {
        val left = source.length - offset
        if (left < 7) invalid()
        val prefix = Cursor(LowSpaceZipFormat.readBytes(source, offset, minOf(13L, left).toInt()), 4)
        val size = prefix.small()
        if (size !in 2..(MAX_HEADER - prefix.pos) || prefix.pos + size > left) invalid()
        val bytes = LowSpaceZipFormat.readBytes(source, offset, prefix.pos + size)
        val cursor = Cursor(bytes)
        val crc = cursor.word()
        if (crc != CRC32().apply { update(bytes, 4, bytes.size - 4) }.value ||
            cursor.small() != size || cursor.pos != prefix.pos
        ) invalid()
        return cursor
    }

    fun parse(source: RandomAccessSource, limits: LowSpaceLimits, structureLimit: Long = Long.MAX_VALUE): StoredArchive {
        val main = header(source, 8)
        if (main.small() != 1 || main.small() !in listOf(0, 4)) unsupported()
        val mainFlags = main.number()
        if (mainFlags !in listOf(0L, 4L) || main.pos != 8 || main.pos != main.bytes.size) unsupported()
        val solidArchive = mainFlags == 4L
        // Replaying preceding history in reverse extraction is bounded. No
        // unbounded quadratic traversal or disk-backed decode workspace.
        val replayWindow = LowSpaceRarFormat.ReplayWindow(solidArchive)
        val structure = LowSpaceRarFormat.StructureHash(structureLimit)
        structure.add(0, signature)
        structure.add(8, main.bytes)
        replayWindow.metadata(PREFIX_SIZE.toInt())
        var offset = PREFIX_SIZE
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
                break
            }
            if (flags > 3 && !(kind == 3 && flags == 6)) unsupported()
            val extra = if (flags and 1 != 0) h.small() else 0
            val packed = if (flags and 2 != 0) h.number() else 0L
            if (packed > source.length - data) invalid()
            val end = data + packed
            // rars writes its creator marker directly after the main header.
            if (kind == 3 && offset == PREFIX_SIZE && flags == 6 && packed <= 4096) {
                if (h.small() != 4 || h.number() != packed || h.small() != 0) unsupported()
                val markerCrc = h.word()
                if (h.small() != 0 || h.small() != 0 || h.small() != 4 ||
                    !h.take(4).contentEquals("RARS".toByteArray()) || h.pos != h.bytes.size
                ) unsupported()
                val marker = LowSpaceZipFormat.readBytes(source, data, packed.toInt())
                structure.add(data, marker)
                replayWindow.metadata(marker.size)
                if (CRC32().apply { update(marker) }.value != markerCrc ||
                    !marker.decodeToString().startsWith("rars/")) invalid()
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
            if (solidMember && !solidArchive) unsupported()
            val method = (compression shr 7) and 7
            if (method > 5) unsupported()
            when (h.small()) {
                0 -> if (attrs and 0x408 != 0) unsupported()
                1 -> if (attrs and 0xf000 != (if (directory) 0x4000 else 0x8000)) unsupported()
                else -> unsupported()
            }
            val name = try {
                h.take(h.small()).decodeToString(throwOnInvalidSequence = true)
            } catch (_: java.nio.charset.CharacterCodingException) { invalid() }
            if (extra != h.bytes.size - h.pos) invalid()
            var encrypted = false
            var hasPasswordCheck = false
            var hash = false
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
                        hash = true
                    }
                    3 -> Unit // timestamps
                    else -> unsupported() // redirects, versioned files and unknown dependencies
                }
            }
            if (directory && (size != 0L || packed != 0L || method != 0 || solidMember)) invalid()
            // Our native writer annotates visible, empty directory records with encryption
            // metadata too. They have no ciphertext: require a verifiable password check.
            if (directory && encrypted && (!hasPasswordCheck || crc == null || hash)) unsupported()
            if (!directory && crc == null && !hash) unsupported()
            val native = encrypted || (!directory && (method != 0 || hash || solidMember))
            if (!native && size != packed) invalid()
            if (native && !RustBridge.isLoaded()) unsupported()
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
        if (entries.isEmpty()) throw LowSpaceException(LowSpaceFailure.EMPTY, "Empty RAR5")
        return StoredArchive(entries, source.length, rar5 = true, rarStructureSha = structure.finish())
    }
}
