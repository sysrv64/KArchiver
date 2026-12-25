package com.kerneldroid.karchiver.data.lowspace

import com.kerneldroid.karchiver.data.RustBridge
import java.util.zip.CRC32

/** RAR 4-family framing with independent stored, RAR 2.0/2.6 or RAR 2.9 members. Only accept layouts whose ENDARC
 * can move without invalidating a volume checksum or an auxiliary block. */
internal object LowSpaceRarFormat {
    const val MAX_CODEC_BYTES = 8L * 1024 * 1024
    const val MAX_STREAM_OUTPUT = 256L * 1024 * 1024
    private val marker = byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1a, 7, 0)
    val endHeader get() = byteArrayOf(0xc4.toByte(), 0x3d, 0x7b, 0, 0x40, 7, 0)
    const val PREFIX_SIZE = 20L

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
        fun safe(name: String): String = LowSpaceZipFormat.sanitizeRelativePath(name, directory)
            ?.takeIf { it.isNotEmpty() }
            ?: throw LowSpaceException(LowSpaceFailure.UNSAFE_PATH, "Unsafe RAR member")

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
        // Older readers may select the legacy path. Reject unsafe aliases too.
        safe(String(raw, 0, separator, Charsets.ISO_8859_1))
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
                if (cursor == raw.size) break
            }
        }
        if (name.isEmpty() || !Charsets.UTF_8.newEncoder().canEncode(name)) invalid("Invalid RAR UTF-16 name")
        return safe(name.toString())
    }

    // Keep the original codec version, dictionary flags and checksums. A fabricated
    // RAR 2.9 header cannot describe older independent streams.
    fun decode(source: RandomAccessSource, entry: StoredMember): ByteArray =
        decodeBlock(source, entry, null, legacy = true)

    // EXTTIME follows the name and optional salt. Modification time reuses
    // the DOS timestamp in the fixed header. Other present times add four bytes.
    private fun validateTimes(block: ByteArray, start: Int) {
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
    }

    fun parse(source: RandomAccessSource, limits: LowSpaceLimits): StoredArchive {
        if (LowSpaceRar5.matches(source)) return LowSpaceRar5.parse(source, limits)
        val length = source.length
        if (length < PREFIX_SIZE || !LowSpaceZipFormat.readBytes(source, 0, 7).contentEquals(marker)) unsupported()
        val main = header(source, 7)
        if (main.size != 13 || main.u8(2) != 0x73 || main.u16(3) != 0) unsupported()
        val entries = ArrayList<StoredMember>()
        val names = HashSet<String>()
        var offset = PREFIX_SIZE
        var total = 0L
        while (true) {
            val block = header(source, offset)
            val data = offset + block.size
            if (block.contentEquals(endHeader)) {
                if (data != length) invalid("Trailing RAR data")
                break
            }
            // The optional creator marker is a single stored service record.
            if (offset == PREFIX_SIZE && block.u8(2) == 0x7a && block.size == 36 &&
                block.u16(3) == 0xc000 && block.u16(26) == 4 && block.u8(25) == 0x30 &&
                block.copyOfRange(32, 36).contentEquals("RARS".toByteArray())
            ) {
                val count = block.u32(7)
                if (count !in 5L..4096L || count != block.u32(11) || count > length - data) invalid("Invalid RARS marker")
                val payload = LowSpaceZipFormat.readBytes(source, data, count.toInt())
                if (CRC32().apply { update(payload) }.value != block.u32(16) ||
                    !payload.decodeToString().startsWith("rars/")
                ) invalid("Invalid RARS marker")
                offset = data + count
                continue
            }
            if (block.u8(2) != 0x74 || block.size < 33) unsupported()
            val flags = block.u16(3)
            // Accept only salted RAR 3+ encryption with visible file headers.
            if ((flags and 0xe81b) != 0x8000) unsupported()
            val encrypted = flags and 4 != 0
            if (encrypted != (flags and 0x400 != 0)) unsupported()
            val directory = (flags and 0xe0) == 0xe0
            val large = (flags and 0x100) != 0
            val nameOffset = if (large) 40 else 32
            val nameEnd = nameOffset + block.u16(26)
            val fieldsEnd = nameEnd + if (encrypted) 8 else 0
            if (nameEnd <= nameOffset || fieldsEnd > block.size) unsupported()
            if (flags and 0x1000 != 0) validateTimes(block, fieldsEnd)
            else if (fieldsEnd != block.size) unsupported()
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
            if (directory && (packed != 0L || size != 0L || block.u32(16) != 0L)) unsupported()
            if (packed > length - data) invalid("Truncated RAR payload")
            if (encrypted && (directory || block.u8(24) != 29 || packed !in 16L..MAX_CODEC_BYTES ||
                    packed % 16 != 0L || size !in 1L..MAX_CODEC_BYTES || !RustBridge.isLoaded())
            ) unsupported()
            val compressed = when (block.u8(25)) {
                0x30 -> {
                    if (packed != (if (encrypted) (size + 15) and -16L else size)) invalid("Invalid stored RAR size")
                    false
                }
                in 0x31..0x35 -> {
                    val version = block.u8(24)
                    if ((version != 20 && version != 26 && version != 29) || packed !in 1L..MAX_CODEC_BYTES ||
                        size !in 1L..MAX_STREAM_OUTPUT || !RustBridge.isLoaded()
                    ) unsupported()
                    true
                }
                else -> unsupported()
            }
            if (entries.size >= limits.maxEntries || size > limits.maxEntryBytes || size > limits.maxTotalBytes - total) {
                throw LowSpaceException(LowSpaceFailure.RATIO_LIMIT_EXCEEDED, "RAR exceeds extraction limits")
            }
            val relative = memberPath(block.copyOfRange(nameOffset, nameEnd), (flags and 0x200) != 0, directory)
            if (!names.add(LowSpaceZipFormat.collisionKey(relative))) {
                throw LowSpaceException(LowSpaceFailure.DUPLICATE_PATH, "Duplicate RAR member")
            }
            if (compressed) LowSpaceZipFormat.checkCompressionRatio(relative, packed, size, limits)
            entries += StoredMember(relative, directory, offset, data, size, data + packed, block.u32(16), compressed, encrypted = encrypted)
            total += size
            offset = data + packed
        }
        if (entries.isEmpty()) throw LowSpaceException(LowSpaceFailure.EMPTY, "Empty RAR")
        return StoredArchive(entries, length)
    }

    fun needsSeekableStream(entry: StoredMember): Boolean =
        entry.rar5Encoded && !entry.isDirectory &&
            (entry.rar5ReplayIndex >= 0 || entry.memberEndOffset - entry.dataOffset > MAX_CODEC_BYTES || entry.size > MAX_CODEC_BYTES)

    /** Virtual RAR5 archive over the original member on the pinned source; never
     * duplicate packed bytes or allocate the complete decoded member. The Rust
     * reader can seek, but its native sink must consume/verify through EOF. */
    fun streamSeekable(source: RandomAccessSource, entry: StoredMember, password: ByteArray?,
                       checkCancelled: () -> Unit, consume: (ByteArray, Int, Int) -> Unit) {
        if (entry.encrypted && (password == null || password.isEmpty())) {
            throw LowSpaceException(LowSpaceFailure.PASSWORD_REQUIRED, "RAR password required")
        }
        val key = password ?: byteArrayOf()
        val replay = entry.rar5ReplayIndex >= 0
        val prefix = if (replay) byteArrayOf() else byteArrayOf(82, 97, 114, 33, 26, 7, 1, 0, -59, 26, 51, 50, 3, 1, 0, 0)
        val trailer = LowSpaceRar5.endHeader
        val originalStart = if (replay) 0L else entry.memberStartOffset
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
                            source.readFully(originalStart + position - prefix.size, bytes, offset, it)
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
        val verified = RustBridge.lowspaceStreamRar5Source(input, dataEnd,
            if (replay) entry.memberStartOffset else prefix.size.toLong(),
            if (replay) entry.rar5ReplayIndex else 0,
            if (replay) entry.rar5ReplayBytes else entry.size,
            entry.size, key, sink)
        error.get()?.let { throw it }
        if (!verified || written != entry.size || crc?.value != entry.crc32) {
            throw LowSpaceException(if (entry.encrypted) LowSpaceFailure.WRONG_PASSWORD else LowSpaceFailure.VERIFY_FAILED,
                "RAR streamed member verification failed")
        }
    }

    fun streamLarge(source: RandomAccessSource, entry: StoredMember, checkCancelled: () -> Unit,
                    consume: (ByteArray, Int, Int) -> Unit) {
        check(!entry.encrypted && entry.size in MAX_CODEC_BYTES + 1..MAX_STREAM_OUTPUT)
        val length = entry.memberEndOffset - entry.memberStartOffset
        if (length !in 1..(MAX_CODEC_BYTES + 65536)) invalid("Invalid bounded RAR record size")
        val block = ByteArray(length.toInt())
        var read = 0
        while (read < block.size) {
            checkCancelled()
            val count = minOf(64 * 1024, block.size - read)
            source.readFully(entry.memberStartOffset + read, block, read, count)
            read += count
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
        if (!RustBridge.lowspaceStreamRar(block, entry.size, !entry.rar5Encoded, sink) ||
            written != entry.size || crc?.value != entry.crc32) {
            throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "RAR streamed member verification failed")
        }
    }

    fun decodeBlock(source: RandomAccessSource, entry: StoredMember, password: ByteArray?, legacy: Boolean): ByteArray {
        if (entry.encrypted && (password == null || password.isEmpty())) {
            throw LowSpaceException(LowSpaceFailure.PASSWORD_REQUIRED, "RAR password required")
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
