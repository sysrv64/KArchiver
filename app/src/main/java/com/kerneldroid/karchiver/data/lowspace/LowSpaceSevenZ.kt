package com.kerneldroid.karchiver.data.lowspace

import com.kerneldroid.karchiver.data.RustBridge
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

internal data class SevenZMetadata(
    val created: Long?,
    val accessed: Long?,
    val modified: Long?,
    val attributes: Long?
)

internal data class SevenZBcj2Aes(val compressedSize: Long, val properties: ByteArray)

/** Exact on-disk framing bytes that the parser used to derive the layout. */
internal data class SevenZIndexProof(
    val prefix: ByteArray, val metadataOffset: Long, val sourceSize: Long, val metadataSha: String
)

internal data class SevenZFolder(
    val definition: ByteArray,
    val unpackSizes: ByteArray,
    val direct: Boolean,
    val sizes: List<Long> = emptyList(),
    val blockCrc: Long = 0,
    val streamCodec: Int? = null,
    val streamFilter: Int = 0,
    val streamAes: ByteArray? = null,
    val compressedSize: Long? = null,
    val streamFilters: LongArray = longArrayOf(),
    val codecProperties: ByteArray = byteArrayOf(),
    val packedParts: List<Long> = emptyList(),
    val bcj2Plan: LongArray = longArrayOf(),
    val bcj2Aes: List<SevenZBcj2Aes?> = emptyList(),
    val packedCrcs: List<Long?> = emptyList(),
    /** Ephemeral SHA-256 of a successfully decoded, exact independent frame. */
    val restartPackedSha: String? = null,
    /** Physical LZMA2 restart range needs a virtual terminal marker for decoding. */
    val lzma2Restart: Boolean = false,
    val lzma2Replay: MoltSevenZLzma2Restart.Replay? = null
)

/** Rewrites the 7z index around untouched, independently decoded packed streams. */
internal object LowSpaceSevenZ {
    const val PREFIX_SIZE = 32
    private const val MIN_INDEX = 1024 * 1024
    private const val MAX_INDEX = 4 * 1024 * 1024

    // Scale the complete encoded/plain index and record budgets by heap,
    // not by the compression ratio claimed by untrusted metadata. Native
    // decoding has a separate bounded codec workspace and transport limit.
    internal fun indexBudget(): Int =
        (Runtime.getRuntime().maxMemory() / 128L).coerceIn(MIN_INDEX.toLong(), MAX_INDEX.toLong()).toInt()
    private val signature = byteArrayOf(0x37, 0x7a, 0xbc.toByte(), 0xaf.toByte(), 0x27, 0x1c, 0, 4)
    val emptyIndex get() = byteArrayOf(1, 0)

    private fun unsupported(): Nothing = throw LowSpaceException(
        LowSpaceFailure.SOLID_ARCHIVE_UNSUPPORTED, "7z block layout or size is unsupported for in-place extraction"
    )

    fun parse(source: RandomAccessSource, limits: LowSpaceLimits, password: ByteArray? = null): StoredArchive {
        if (source.length < PREFIX_SIZE || !RustBridge.isLoaded()) unsupported()
        val start = LowSpaceZipFormat.readBytes(source, 0, PREFIX_SIZE)
        val budget = indexBudget()
        val offset = maxOf(PREFIX_SIZE.toLong(), source.length - budget)
        val tail = LowSpaceZipFormat.readBytes(source, offset, (source.length - offset).toInt())
        val plan = JSONObject(RustBridge.lowspaceSevenZLayoutPassword(
            start, tail, offset, budget, budget / 256, password ?: byteArrayOf()
        ) ?: unsupported())
        if (plan.optBoolean("password_required")) throw LowSpaceException(
            LowSpaceFailure.PASSWORD_REQUIRED, "7z filename encryption requires a password"
        )
        if (plan.optBoolean("wrong_password")) throw LowSpaceException(
            LowSpaceFailure.WRONG_PASSWORD, "Wrong password or damaged 7z encrypted header"
        )
        val protection = if (plan.isNull("header_kdf")) null else plan.getInt("header_kdf").also {
            if (it !in 0..22) unsupported()
        }
        val rows = plan.getJSONArray("rows")
        if (rows.length() == 0) throw LowSpaceException(LowSpaceFailure.EMPTY, "Empty 7z archive")
        val entries = ArrayList<StoredMember>(rows.length())
        val names = HashSet<String>()
        var at = PREFIX_SIZE.toLong()
        var total = 0L
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            val packed = row.getLong("packed")
            if (packed < 0 || packed > source.length - at || row.getLong("size") < 0) unsupported()
            val members = row.getJSONArray("members")
            val parts = List(members.length()) { members.getJSONObject(it) }
            val folder = if (packed == 0L) null else SevenZFolder(
                row.getString("folder").hexBytes(), row.getString("unpack_sizes").hexBytes(), row.getBoolean("direct"),
                parts.map { it.getLong("size") }, row.getLong("crc"), row.optionalLong("stream_codec")?.toInt(),
                row.optInt("stream_filter", 0),
                row.optJSONArray("stream_aes")?.bytes(), row.optionalLong("compressed_size"),
                row.getJSONArray("stream_filters").let { array -> LongArray(array.length()) { array.getLong(it) } },
                row.getJSONArray("codec_properties").bytes(),
                row.getJSONArray("packed_parts").let { array -> List(array.length()) { array.getLong(it) } },
                row.getJSONArray("bcj2_plan").let { array -> LongArray(array.length()) { array.getLong(it) } },
                row.optJSONArray("bcj2_aes")?.let { array ->
                    List(array.length()) { i ->
                        if (array.isNull(i)) null else array.getJSONObject(i).let {
                            SevenZBcj2Aes(it.getLong("compressed_size"), it.getJSONArray("properties").bytes())
                        }
                    }
                }.orEmpty(),
                row.optJSONArray("packed_crcs")?.let { a ->
                    List(a.length()) { n -> if (a.isNull(n)) null else a.getLong(n).also {
                        if (it !in 0L..0xffffffffL) unsupported()
                    } }
                }.orEmpty()
            )
            if (folder != null && folder.packedCrcs.isNotEmpty() &&
                folder.packedCrcs.size != folder.packedParts.size.coerceAtLeast(1)) unsupported()
            LowSpaceZipFormat.checkCompressionRatio(row.getString("name"), packed, row.getLong("size"), limits)
            val directory = row.getBoolean("directory")
            for ((part, member) in parts.ifEmpty { listOf(row) }.withIndex()) {
                val size = member.getLong("size")
                if (size < 0L) unsupported()
                if (entries.size >= limits.maxEntries || size > limits.maxEntryBytes || size > limits.maxTotalBytes - total) {
                    throw LowSpaceException(LowSpaceFailure.RATIO_LIMIT_EXCEEDED, "7z exceeds extraction limits")
                }
                val name = LowSpaceZipFormat.sanitizeRelativePath(member.getString("name"), directory)
                    ?: throw LowSpaceException(LowSpaceFailure.UNSAFE_PATH, "Unsafe 7z path")
                if (!names.add(LowSpaceZipFormat.collisionKey(name))) {
                    throw LowSpaceException(LowSpaceFailure.DUPLICATE_PATH, "Duplicate 7z path")
                }
                val metadata = with(member.getJSONObject("metadata")) {
                    SevenZMetadata(optionalLong("created"), optionalLong("accessed"), optionalLong("modified"), optionalLong("attributes"))
                }
                entries += StoredMember(
                    name, directory, at, at, size, at + packed, member.getLong("crc"),
                    encrypted = row.getBoolean("encrypted"), sevenZ = folder, substream = part, sevenZMetadata = metadata,
                    modifiedMillis = if (directory) null else metadata.modified?.let(MoltFileTimes::fileTimeMillis)
                )
                total += size
            }
            if (parts.isNotEmpty()) {
                LowSpaceZipJournal.requireAtomicOutputBudget(entries.takeLast(parts.size).asSequence().map { it.relativePath })
            }
            at += packed
        }
        // The native layout accounts for every payload extent and verifies
        // that their end exactly meets the packed/ordinary metadata. Bind
        // those very bytes from the already-read index, not a later reread.
        val metadataInTail = at - offset
        if (metadataInTail !in 0L..tail.size.toLong()) unsupported()
        val sha = sha256Digest().apply {
            update(tail, metadataInTail.toInt(), tail.size - metadataInTail.toInt())
        }.digest().toHex()
        LowSpaceZipFormat.requireConsistentOutputPaths(entries.asSequence().map { it.relativePath to it.isDirectory })
        return StoredArchive(entries, source.length, sevenZHeaderKdf = protection,
            sevenZIndexProof = SevenZIndexProof(start, at, offset + tail.size, sha))
    }

    /** PackInfo covers on-disk bytes (including encrypted padding), not the
     * decoded files. Only declared checksums cause I/O. This runs before any
     * publication or destructive cut and uses the already pinned source. */
    fun verifyPackedCrcs(source: RandomAccessSource, entries: List<StoredMember>, checkCancelled: () -> Unit) {
        var buffer: ByteArray? = null
        for (entry in entries) {
            val folder = entry.sevenZ ?: continue
            if (entry.substream != 0 || folder.packedCrcs.isEmpty()) continue
            val lengths = folder.packedParts.ifEmpty { listOf(entry.memberEndOffset - entry.dataOffset) }
            if (folder.packedCrcs.size != lengths.size) unsupported()
            var at = entry.dataOffset
            for ((i, length) in lengths.withIndex()) {
                checkCancelled()
                if (length < 0 || length > entry.memberEndOffset - at) unsupported()
                val end = at + length
                folder.packedCrcs[i]?.let { expected ->
                    val bytes = buffer ?: ByteArray(65536).also { buffer = it }
                    val crc = CRC32()
                    while (at < end) {
                        checkCancelled()
                        val count = minOf(bytes.size.toLong(), end - at).toInt()
                        source.readFully(at, bytes, 0, count)
                        crc.update(bytes, 0, count)
                        at += count
                    }
                    if (crc.value != expected) throw LowSpaceException(
                        LowSpaceFailure.VERIFY_FAILED, "7z packed stream CRC mismatch"
                    )
                }
                at = end
            }
            if (at != entry.memberEndOffset) unsupported()
        }
    }

    private fun JSONObject.optionalLong(key: String) = if (isNull(key)) null else getLong(key)

    private fun JSONArray.bytes() = ByteArray(length()) { getInt(it).toByte() }

    private fun String.hexBytes(): ByteArray {
        if (length % 2 != 0) unsupported()
        return ByteArray(length / 2) { i ->
            ((this[i * 2].digitToInt(16) shl 4) or this[i * 2 + 1].digitToInt(16)).toByte()
        }
    }

    private class IndexOutput(private val limit: Int) : ByteArrayOutputStream() {
        override fun write(b: Int) {
            if (size() >= limit) unsupported()
            super.write(b)
        }
        override fun write(b: ByteArray, off: Int, len: Int) {
            if (len > limit - size()) unsupported()
            super.write(b, off, len)
        }
    }

    fun index(entries: List<StoredMember>): ByteArray {
        if (entries.firstOrNull()?.sevenZ?.lzma2Restart == true) {
            return index(MoltSevenZLzma2Restart.retainedEntries(entries))
        }
        if (entries.isEmpty()) return emptyIndex
        val budget = indexBudget()
        val out = IndexOutput(budget)
        out.write(1) // Header
        val streams = entries.filter { it.sevenZ != null }
        if (streams.isNotEmpty()) writeStreams(out, streams)
        out.write(5) // FilesInfo
        out.number(entries.size.toLong())
        // EmptyFile indexes only the entries selected by EmptyStream.
        val empty = entries.filter { it.sevenZ == null }
        if (empty.isNotEmpty()) {
            out.flags(14, entries) { it.sevenZ == null }
            out.flags(15, empty) { !it.isDirectory }
        }
        out.write(17) // inline UTF-16 names
        val names = IndexOutput(budget)
        names.write(0)
        entries.forEach { names.write((it.relativePath + '\u0000').toByteArray(Charsets.UTF_16LE)) }
        out.number(names.size().toLong())
        names.writeTo(out)
        out.timestamp(0x12, entries) { it.created }
        out.timestamp(0x13, entries) { it.accessed }
        out.timestamp(0x14, entries) { it.modified }
        // libarchive rejects sparse WinAttributes. Supply standard DOS defaults
        // only when a retained entry has explicit attributes.
        if (entries.any { it.sevenZMetadata?.attributes != null }) {
            out.write(0x15)
            out.number(2L + 4L * entries.size)
            out.write(byteArrayOf(1, 0)) // all defined, inline
            entries.forEach { entry ->
                val attrs = entry.sevenZMetadata?.attributes ?: if (entry.isDirectory) 0x10L else 0x80L
                repeat(4) { out.write((attrs ushr (it * 8)).toInt()) }
            }
        }
        out.write(byteArrayOf(0, 0))
        return out.toByteArray()
    }

    private fun ByteArrayOutputStream.timestamp(
        id: Int, entries: List<StoredMember>, value: (SevenZMetadata) -> Long?
    ) {
        val values = entries.map { it.sevenZMetadata?.let(value) }
        val defined = values.filterNotNull()
        if (defined.isEmpty()) return
        val mask = if (defined.size == entries.size) byteArrayOf() else bitmap(values) { it != null }
        write(id)
        number(2L + mask.size + 8 * defined.size)
        write(if (mask.isEmpty()) 1 else 0)
        write(mask)
        write(0) // inline data
        for (number in defined) repeat(8) { write((number ushr (it * 8)).toInt()) }
    }

    private fun ByteArrayOutputStream.flags(id: Int, entries: List<StoredMember>, selected: (StoredMember) -> Boolean) {
        val bits = bitmap(entries, selected)
        write(id)
        number(bits.size.toLong())
        write(bits)
    }

    private fun <T> bitmap(entries: List<T>, selected: (T) -> Boolean): ByteArray {
        val bits = ByteArray((entries.size + 7) / 8)
        entries.forEachIndexed { i, entry ->
            if (selected(entry)) bits[i / 8] = (bits[i / 8].toInt() or (0x80 ushr (i % 8))).toByte()
        }
        return bits
    }

    private fun writeStreams(out: ByteArrayOutputStream, entries: List<StoredMember>) {
        val blocks = entries.filter { it.substream == 0 }
        out.write(byteArrayOf(4, 6, 0)) // Header, streams, PackInfo at offset zero
        val packedSizes = blocks.flatMap { block ->
            checkNotNull(block.sevenZ).packedParts.ifEmpty { listOf(block.memberEndOffset - block.dataOffset) }
        }
        out.number(packedSizes.size.toLong())
        out.write(9) // one size for each explicitly ordered packed stream
        packedSizes.forEach { out.number(it) }
        if (blocks.any { checkNotNull(it.sevenZ).packedCrcs.any { crc -> crc != null } }) {
            val crcs = blocks.flatMap { block ->
                val f = checkNotNull(block.sevenZ)
                val count = f.packedParts.size.coerceAtLeast(1)
                if (f.packedCrcs.isEmpty()) List(count) { null }
                else f.packedCrcs.also { if (it.size != count) unsupported() }
            }
            out.write(10) // PackInfo CRC, then definition mask (MSB first).
            if (crcs.all { it != null }) out.write(1) else {
                out.write(0)
                out.write(bitmap(crcs) { it != null })
            }
            crcs.filterNotNull().forEach { crc ->
                repeat(4) { out.write((crc ushr (it * 8)).toInt() and 255) }
            }
        }
        out.write(byteArrayOf(0, 7, 11)) // end PackInfo, UnpackInfo and Folder
        out.number(blocks.size.toLong())
        out.write(0) // inline definitions
        blocks.forEach { out.write(checkNotNull(it.sevenZ).definition) }
        out.write(12) // each coder's unpacked size
        blocks.forEach { out.write(checkNotNull(it.sevenZ).unpackSizes) }
        out.write(byteArrayOf(0, 8)) // end UnpackInfo, SubStreamsInfo
        if (entries.size != blocks.size) {
            out.write(13) // NumUnpackStream
            blocks.forEach { out.number(maxOf(1, checkNotNull(it.sevenZ).sizes.size).toLong()) }
            out.write(9) // The last size in each block is implicit.
            blocks.forEach { block -> checkNotNull(block.sevenZ).sizes.dropLast(1).forEach { out.number(it) } }
        }
        out.write(byteArrayOf(10, 1)) // CRC for every file
        entries.forEach { entry ->
            val crc = checkNotNull(entry.crc32)
            repeat(4) { out.write((crc ushr (it * 8)).toInt() and 255) }
        }
        out.write(byteArrayOf(0, 0)) // end SubStreamsInfo, end streams
    }


    /** Ciphertext payload followed by a 7z EncodedHeader descriptor.
     * The start header addresses and hashes the descriptor only. Neither the
     * names nor the derived key are included in the replacement/undo journal.
     */
    data class Trailer(val bytes: ByteArray, val prefix: ByteArray) {
        fun proof(boundary: Long) = SevenZIndexProof(
            prefix, boundary, Math.addExact(boundary, bytes.size.toLong()), sha256Hex(bytes)
        )
    }

    fun trailer(
        entries: List<StoredMember>, boundary: Long, protection: Int?, password: ByteArray?,
        checkCancelled: () -> Unit, maxPlainBytes: Long = Long.MAX_VALUE
    ): Trailer {
        val raw = index(entries)
        if (entries.firstOrNull()?.sevenZ?.lzma2Restart == true) {
            val end = checkNotNull(entries.last().sevenZ?.lzma2Replay).tail
            if (raw.size >= 65536 || protection != null || raw.size.toLong() + end.size > maxPlainBytes) unsupported()
            // The optional verified raw carry, EOS and index are one WAL
            // window. Only the index is covered by the start header's CRC.
            return Trailer(end + raw, prefix(boundary + end.size, raw))
        }
        // A large plain index may turn a successful low-space cut into an
        // allocation regression. For large retained metadata, or where the
        // plain index would not shrink the source, try a bounded compressed
        // index even without filename encryption.
        if (entries.isEmpty() || (protection == null && raw.size < 64 * 1024 && raw.size <= maxPlainBytes)) {
            return Trailer(raw, prefix(boundary, raw))
        }
        if (protection != null && (password == null || password.isEmpty())) {
            raw.fill(0)
            throw LowSpaceException(LowSpaceFailure.PASSWORD_REQUIRED, "7z filename encryption requires a password")
        }
        val compressed = ByteArray(raw.size)
        var padded = byteArrayOf()
        var keyIv = byteArrayOf()
        try {
            val budget = indexBudget()
            if (raw.size > budget || (protection != null && protection !in 0..22)) unsupported()
            checkCancelled()
            // The input and output are both bounded by the metadata budget;
            // raw Deflate uses a fixed, small encoder workspace.
            val deflater = Deflater(6, true)
            val compressedSize = try {
                deflater.setInput(raw)
                deflater.finish()
                val n = deflater.deflate(compressed)
                // The encoded descriptor also consumes space. Do not replace
                // a plain index with a larger representation.
                if (deflater.finished() && n + (if (protection == null) 64 else 12) < raw.size) n else 0
            } finally {
                deflater.end()
            }
            if (protection == null && compressedSize == 0) {
                return Trailer(raw.copyOf(), prefix(boundary, raw))
            }
            val source = if (compressedSize == 0) raw else compressed
            val meaningful = if (compressedSize == 0) raw.size else compressedSize
            val properties: ByteArray?
            val packed = if (protection != null) {
                padded = ByteArray((meaningful + 15) and -16)
                source.copyInto(padded, endIndex = meaningful)
                val saltIv = ByteArray(32).also { SecureRandom().nextBytes(it) }
                // Fresh 16-byte salt/IV; retain (or upgrade) original cost.
                properties = byteArrayOf((maxOf(protection, 19) or 0xc0).toByte(), 0xff.toByte()) + saltIv
                keyIv = RustBridge.lowspaceSevenZAesKey(properties, checkNotNull(password)) ?: unsupported()
                if (keyIv.size != 48) unsupported()
                checkCancelled()
                Cipher.getInstance("AES/CBC/NoPadding").run {
                    init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyIv, 0, 32, "AES"), IvParameterSpec(keyIv, 32, 16))
                    doFinal(padded)
                }
            } else {
                properties = null
                source.copyOf(meaningful)
            }
            try {
                val descriptor = ByteArrayOutputStream().apply {
                    write(byteArrayOf(0x17, 6)) // EncodedHeader, PackInfo
                    number(boundary - PREFIX_SIZE)
                    number(1)
                    write(9)
                    number(packed.size.toLong())
                    write(byteArrayOf(10, 1))
                    crc(packed)
                    write(byteArrayOf(0, 7, 11, 1, 0)) // one inline folder
                    number(if (properties != null && compressedSize != 0) 2 else 1)
                    if (properties != null) {
                        write(byteArrayOf(0x24, 6, 0xf1.toByte(), 7, 1)) // AES
                        number(properties.size.toLong())
                        write(properties)
                    }
                    if (compressedSize != 0) {
                        write(byteArrayOf(3, 4, 1, 8)) // raw Deflate
                        if (properties != null) write(byteArrayOf(1, 0)) // AES -> Deflate
                    }
                    write(12) // unpack sizes in coder order
                    if (properties != null) number(meaningful.toLong())
                    if (compressedSize != 0) number(raw.size.toLong())
                    write(byteArrayOf(10, 1))
                    crc(raw)
                    write(byteArrayOf(0, 0)) // end UnpackInfo and streams
                }.toByteArray()
                if (packed.size + descriptor.size > budget) {
                    if (protection == null) return Trailer(raw.copyOf(), prefix(boundary, raw))
                    unsupported()
                }
                checkCancelled()
                return Trailer(packed + descriptor, prefix(boundary + packed.size, descriptor))
            } finally {
                packed.fill(0)
            }
        } finally {
            raw.fill(0)
            compressed.fill(0)
            padded.fill(0)
            keyIv.fill(0)
        }
    }

    private fun ByteArrayOutputStream.crc(bytes: ByteArray) {
        val value = CRC32().apply { update(bytes) }.value
        repeat(4) { write((value ushr (it * 8)).toInt() and 255) }
    }

    fun prefix(indexOffset: Long, index: ByteArray): ByteArray {
        val buffer = ByteBuffer.allocate(PREFIX_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put(signature).putInt(0).putLong(indexOffset - PREFIX_SIZE).putLong(index.size.toLong())
        buffer.putInt(CRC32().apply { update(index) }.value.toInt())
        val bytes = buffer.array()
        buffer.putInt(8, CRC32().apply { update(bytes, 12, 20) }.value.toInt())
        return bytes
    }

    internal fun encodedSize(value: Long): ByteArray = ByteArrayOutputStream(9).apply { number(value) }.toByteArray()

    private fun ByteArrayOutputStream.number(value: Long) {
        var marker = 0
        for (extra in 0..7) {
            if (value ushr (7 * (extra + 1)) == 0L) {
                write(marker or (value ushr (8 * extra)).toInt())
                repeat(extra) { write((value ushr (8 * it)).toInt()) }
                return
            }
            marker = marker or (0x80 ushr extra)
        }
        write(255)
        repeat(8) { write((value ushr (8 * it)).toInt()) }
    }

    /** Decodes one complete folder with bounded buffers. No substream can be
     * published until the shared decoder, all file CRCs and packed extent pass. */
    fun streamMembers(
        source: RandomAccessSource,
        entries: List<StoredMember>,
        keys: SevenZKeys,
        checkCancelled: () -> Unit,
        begin: (StoredMember) -> Unit,
        write: (StoredMember, ByteArray, Int, Int) -> Unit,
        finish: (StoredMember) -> Unit
    ) {
        val first = entries.first()
        val folder = checkNotNull(first.sevenZ)
        val codec = checkNotNull(folder.streamCodec)
        require(first.substream == 0 && entries.size == maxOf(1, folder.sizes.size))
        require(entries.withIndex().all { (i, entry) -> entry.sevenZ === folder && entry.substream == i })
        val size = entries.sumOf { it.size }
        val crc = if (folder.sizes.isEmpty()) first.crc32 else folder.blockCrc
        var index = 0
        var completed = 0L
        var active = false
        val memberCrc = CRC32()
        fun nextMember() {
            while (index < entries.size && !active) {
                checkCancelled()
                val entry = entries[index]
                begin(entry)
                completed = 0
                memberCrc.reset()
                active = true
                if (entry.size == 0L) {
                    if (entry.crc32 != 0L) throw verificationFailure()
                    finish(entry)
                    active = false
                    index++
                }
            }
        }
        fun consume(bytes: ByteArray, off: Int, len: Int) {
            var at = off
            val end = off + len
            while (at < end) {
                nextMember()
                val entry = entries.getOrNull(index) ?: throw verificationFailure()
                val count = minOf(entry.size - completed, (end - at).toLong()).toInt()
                memberCrc.update(bytes, at, count)
                write(entry, bytes, at, count)
                completed += count
                at += count
                if (completed == entry.size) {
                    if (memberCrc.value != entry.crc32) throw verificationFailure()
                    finish(entry)
                    active = false
                    index++
                }
            }
        }
        val encrypted = folder.streamAes
        try {
            if (codec == -21) {
                if (encrypted != null) unsupported()
                decodeBcj2(source, first.dataOffset, first.memberEndOffset, size, crc, folder, keys,
                    checkCancelled, ::consume)
            } else if (encrypted == null) {
                if (folder.lzma2Restart) {
                    MoltSevenZLzma2Restart.decodeGroup(source, folder, size, crc, checkCancelled, ::consume)
                } else MoltStream.decode(source, first.dataOffset, first.memberEndOffset, size, crc, codec, checkCancelled,
                    sevenZ = folder, consume = ::consume)
            } else {
                val key = keys.keyIv(encrypted)
                val decrypted = try {
                    SevenZAesSource(source, first.dataOffset, first.memberEndOffset, checkNotNull(folder.compressedSize),
                        key, checkCancelled)
                } finally {
                    key.fill(0)
                }
                decrypted.use {
                    MoltStream.decode(it, 0, it.length, size, crc, codec, checkCancelled,
                        sevenZ = folder, consume = ::consume)
                    it.verifyComplete()
                }
            }
            // Zero-sized substreams at the end have no decoder output callback.
            nextMember()
            if (index != entries.size || active) throw verificationFailure()
        } catch (failure: LowSpaceException) {
            if ((encrypted != null || folder.bcj2Aes.isNotEmpty()) && failure.failure == LowSpaceFailure.VERIFY_FAILED) {
                throw LowSpaceException(LowSpaceFailure.WRONG_PASSWORD, "7z encrypted folder verification failed")
            }
            throw failure
        }
    }

    private fun decodeBcj2(
        source: RandomAccessSource,
        offset: Long,
        end: Long,
        size: Long,
        expectedCrc: Long?,
        folder: SevenZFolder,
        keys: SevenZKeys,
        checkCancelled: () -> Unit,
        consume: (ByteArray, Int, Int) -> Unit
    ) {
        val packedLength = end - offset
        var written = 0L
        val crc = CRC32()
        val sink = object : java.io.OutputStream() {
            override fun write(value: Int) = write(byteArrayOf(value.toByte()), 0, 1)
            override fun write(bytes: ByteArray, off: Int, len: Int) {
                checkCancelled()
                if (len > size - written) throw verificationFailure()
                crc.update(bytes, off, len)
                consume(bytes, off, len)
                written += len
            }
        }
        if (folder.bcj2Aes.isNotEmpty()) keys.requirePassword()
        val input = SevenZBcj2Source(source, offset, packedLength, checkCancelled)
        input.use {
            if (folder.bcj2Aes.isNotEmpty()) {
                input.configureDecryption(folder.packedParts, folder.bcj2Aes, keys)
            }
            if (!RustBridge.lowspaceStreamSevenZBcj2(input, sink, folder.bcj2Plan, input.length, size)) {
                input.rethrowReadError()
                throw verificationFailure()
            }
            input.rethrowReadError()
            if (written != size || crc.value != expectedCrc) throw verificationFailure()
            input.verifyComplete()
        }
    }

    private fun verificationFailure() =
        LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "7z substream length or CRC mismatch")

    fun decode(source: RandomAccessSource, entry: StoredMember, password: ByteArray?): ByteArray {
        if (entry.encrypted && (password == null || password.isEmpty())) {
            throw LowSpaceException(LowSpaceFailure.PASSWORD_REQUIRED, "7z password required")
        }
        val length = (entry.memberEndOffset - entry.dataOffset).toInt()
        val index = index(listOf(entry))
        val frame = ByteArray(PREFIX_SIZE + length + index.size)
        prefix(PREFIX_SIZE.toLong() + length, index).copyInto(frame)
        source.readFully(entry.dataOffset, frame, PREFIX_SIZE, length)
        index.copyInto(frame, PREFIX_SIZE + length)
        return RustBridge.lowspaceDecodeSevenZ(frame, entry.size.toInt(), password ?: byteArrayOf())
            ?.takeIf { it.size.toLong() == entry.size }
            ?: throw LowSpaceException(
                if (entry.encrypted) LowSpaceFailure.WRONG_PASSWORD else LowSpaceFailure.VERIFY_FAILED,
                "7z member verification failed"
            )
    }
}

/** Each BCJ2 reader uses a distinct relative offset within one already
 * pinned source extent. JNI is synchronous; these calls never reopen paths. */
private class SevenZBcj2Source(
    private val source: RandomAccessSource,
    private val offset: Long,
    private val packedLength: Long,
    private val checkCancelled: () -> Unit
) : java.io.Closeable {
    private data class Branch(
        val logicalStart: Long, val logicalLength: Long, val physicalStart: Long, val aes: SevenZAesSource?
    )
    private val branches = ArrayList<Branch>(4)
    var length = packedLength
        private set

    // JNI may interleave reads from the four packed roots. Each encrypted
    // root has its own forward-only cipher; offsets seen by Rust exclude
    // that root's private AES padding and never refer back to a file path.
    fun configureDecryption(sizes: List<Long>, encryption: List<SevenZBcj2Aes?>, keys: SevenZKeys) {
        if (sizes.size != 4 || encryption.size != 4) invalid()
        var physical = 0L
        var logical = 0L
        for ((i, packed) in sizes.withIndex()) {
            checkCancelled()
            if (packed < 0 || packed > packedLength - physical) invalid()
            val spec = encryption[i]
            val n = spec?.compressedSize ?: packed
            if (n !in 0..packed || (spec != null && (packed - n > 15 || packed % 16L != 0L))) invalid()
            val start = offset + physical
            val aes = if (spec == null || n == 0L) null else {
                val key = keys.keyIv(spec.properties)
                try { SevenZAesSource(source, start, start + packed, n, key, checkCancelled) }
                finally { key.fill(0) }
            }
            branches += Branch(logical, n, start, aes)
            physical += packed
            logical += n
        }
        if (physical != packedLength) invalid()
        length = logical
    }

    private val readError = java.util.concurrent.atomic.AtomicReference<Throwable?>()

    fun rethrowReadError() {
        readError.get()?.let { throw it }
    }

    fun readAt(position: Long, bytes: ByteArray, off: Int, count: Int): Int {
        return try {
            checkCancelled()
            if (position < 0 || count < 0 || position > length - count) invalid()
            if (count == 0) return 0
            if (branches.isEmpty()) {
                source.readFully(offset + position, bytes, off, count)
            } else {
                val branch = branches.firstOrNull {
                    position >= it.logicalStart && position - it.logicalStart < it.logicalLength
                } ?: invalid()
                val at = position - branch.logicalStart
                if (count > branch.logicalLength - at) invalid()
                if (branch.aes == null) source.readFully(branch.physicalStart + at, bytes, off, count)
                else branch.aes.readFully(at, bytes, off, count)
            }
            count
        } catch (t: Throwable) {
            readError.compareAndSet(null, t)
            -1
        }
    }

    fun verifyComplete() = branches.forEach { it.aes?.verifyComplete() }
    override fun close() = branches.forEach { it.aes?.close() }
    private fun invalid(): Nothing =
        throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "Invalid BCJ2 packed extent")
}

/** A strictly sequential view of a 7z AES-CBC packed extent. Only the
 * declared compressed bytes enter the decoder; block padding stays private.
 * All reads are block-aligned, including short reads from JNI. */
private class SevenZAesSource(
    private val source: RandomAccessSource,
    private var position: Long,
    private val end: Long,
    override val length: Long,
    keyIv: ByteArray,
    private val checkCancelled: () -> Unit
) : RandomAccessSource {
    private var delivered = 0L
    private val paddedLength = end - position
    private var produced = 0L
    private val ciphertext = ByteArray(65536)
    private val plaintext = ByteArray(65536 + 16)
    private var loaded = 0
    private var at = 0
    private val cipher = javax.crypto.Cipher.getInstance("AES/CBC/NoPadding").apply {
        require(keyIv.size == 48)
        init(javax.crypto.Cipher.DECRYPT_MODE,
            javax.crypto.spec.SecretKeySpec(keyIv, 0, 32, "AES"),
            javax.crypto.spec.IvParameterSpec(keyIv, 32, 16))
    }

    init {
        require(length > 0 && end - position == ((length + 15L) and -16L))
    }

    override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
        if (offset != delivered || count < 0 || count > length - delivered) {
            throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "Invalid 7z encrypted stream extent")
        }
        var out = dstOffset
        var remaining = count
        while (remaining > 0) {
            checkCancelled()
            if (at == loaded) {
                val n = minOf(ciphertext.size.toLong(), end - position).toInt()
                if (n <= 0 || n % 16 != 0) {
                    throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "Truncated 7z encrypted stream")
                }
                source.readFully(position, ciphertext, 0, n)
                position += n
                loaded = if (position == end) cipher.doFinal(ciphertext, 0, n, plaintext, 0)
                    else cipher.update(ciphertext, 0, n, plaintext, 0)
                // JCA providers may buffer a complete block until doFinal().
                // Validate cumulative output instead of requiring update() to
                // return exactly as many bytes as it received on every call.
                if (loaded !in 0..plaintext.size || loaded.toLong() > paddedLength - produced) {
                    throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "Unexpected 7z AES buffer length")
                }
                produced += loaded
                if (position == end && produced != paddedLength) {
                    throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "Incomplete 7z AES output")
                }
                at = 0
            }
            val n = minOf(remaining, loaded - at)
            plaintext.copyInto(buffer, out, at, at + n)
            at += n
            out += n
            remaining -= n
            delivered += n
        }
    }

    fun verifyComplete() {
        if (delivered != length || position != end || produced != paddedLength) {
            throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "Incomplete 7z AES stream")
        }
    }

    override fun close() {
        plaintext.fill(0)
        ciphertext.fill(0)
    }
}

/**
 * One synchronous operation, one copied password, at most 32 derived keys.
 * 7z archives commonly reuse the KDF salt/cycles but vary the cipher IV per
 * folder. Only the KDF result is reusable; every stream has its own IV and
 * cipher state, and all the existing CRC/digest checks still run.
 */
internal class SevenZKeys(
    password: ByteArray?,
    private val derive: (ByteArray, ByteArray) -> ByteArray? = RustBridge::lowspaceSevenZAesKey
) : java.io.Closeable {
    private val password = password?.copyOf()
    private val cache = LinkedHashMap<String, ByteArray>(32, 0.75f, true)
    private var closed = false

    fun requirePassword() {
        check(!closed)
        if (password == null || password.isEmpty()) {
            throw LowSpaceException(LowSpaceFailure.PASSWORD_REQUIRED, "7z password required")
        }
    }

    fun keyIv(properties: ByteArray): ByteArray {
        requirePassword()
        // Format/property limits are checked by the same native parser used
        // for key derivation. A malformed descriptor cannot hit the cache.
        val descriptor = RustBridge.lowspaceSevenZAesDescriptor(properties)
            ?: throw LowSpaceException(LowSpaceFailure.UNSUPPORTED_ENCRYPTION, "Invalid 7z AES properties")
        if (descriptor.size !in 18..34 || (descriptor[1].toInt() and 255) != descriptor.size - 18) {
            throw LowSpaceException(LowSpaceFailure.UNSUPPORTED_ENCRYPTION, "Invalid 7z key descriptor")
        }
        val keyTag = descriptor.copyOfRange(0, descriptor.size - 16).joinToString(",")
        val ivOffset = descriptor.size - 16
        val cached = cache[keyTag]
        if (cached != null) {
            return ByteArray(48).also {
                cached.copyInto(it)
                descriptor.copyInto(it, 32, ivOffset)
            }
        }
        val derived = derive(properties, checkNotNull(password))
            ?: throw LowSpaceException(LowSpaceFailure.WRONG_PASSWORD, "7z key derivation failed")
        if (derived.size != 48 || !derived.copyOfRange(32, 48).contentEquals(descriptor.copyOfRange(ivOffset, descriptor.size))) {
            derived.fill(0)
            throw LowSpaceException(LowSpaceFailure.UNSUPPORTED_ENCRYPTION, "Inconsistent 7z AES properties")
        }
        if (cache.size == 32) {
            val entries = cache.entries.iterator()
            entries.next().value.fill(0)
            entries.remove()
        }
        cache[keyTag] = derived.copyOfRange(0, 32)
        return derived
    }

    override fun close() {
        closed = true
        cache.values.forEach { it.fill(0) }
        cache.clear()
        password?.fill(0)
    }
}

/** Lives for one run. The shared plaintext is wiped on folder changes, pause and failure. */
internal class SevenZDecoder(password: ByteArray?) : java.io.Closeable {
    val keys = SevenZKeys(password)
    private var current: SevenZFolder? = null
    private var block = byteArrayOf()

    fun decode(source: RandomAccessSource, entry: StoredMember, password: ByteArray?): ByteArray {
        val folder = checkNotNull(entry.sevenZ)
        if (folder.sizes.isEmpty()) return LowSpaceSevenZ.decode(source, entry, password)
        if (current !== folder) {
            clearDecodedBlock()
            // A single synthetic stream lets zesven decode the shared dictionary once.
            val whole = entry.copy(size = folder.sizes.sum(), crc32 = folder.blockCrc,
                sevenZ = folder.copy(sizes = emptyList()), substream = 0)
            block = LowSpaceSevenZ.decode(source, whole, password)
            current = folder
        }
        val start = folder.sizes.take(entry.substream).sum().toInt()
        val length = entry.size.toInt()
        if (CRC32().apply { update(block, start, length) }.value != entry.crc32) {
            throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "7z substream CRC mismatch")
        }
        return block.copyOfRange(start, start + length)
    }

    fun clearDecodedBlock() {
        block.fill(0)
        block = byteArrayOf()
        current = null
    }

    override fun close() {
        clearDecodedBlock()
        keys.close()
    }
}
