package com.kerneldroid.karchiver.data.lowspace

import com.kerneldroid.karchiver.data.RustBridge
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32

internal data class SevenZMetadata(
    val created: Long?,
    val accessed: Long?,
    val modified: Long?,
    val attributes: Long?
)

internal data class SevenZFolder(
    val definition: ByteArray,
    val unpackSizes: ByteArray,
    val direct: Boolean,
    val sizes: List<Long> = emptyList(),
    val blockCrc: Long = 0,
    val lzma2Dictionary: Int? = null
)

/** Rewrites the 7z index around untouched, independently decoded packed streams. */
internal object LowSpaceSevenZ {
    const val PREFIX_SIZE = 32
    private const val MAX_INDEX = 1024 * 1024
    private val signature = byteArrayOf(0x37, 0x7a, 0xbc.toByte(), 0xaf.toByte(), 0x27, 0x1c, 0, 4)
    val emptyIndex get() = byteArrayOf(1, 0)

    private fun unsupported(): Nothing = throw LowSpaceException(
        LowSpaceFailure.SOLID_ARCHIVE_UNSUPPORTED, "7z block layout or size is unsupported for in-place extraction"
    )

    fun parse(source: RandomAccessSource, limits: LowSpaceLimits): StoredArchive {
        if (source.length < PREFIX_SIZE || !RustBridge.isLoaded()) unsupported()
        val start = LowSpaceZipFormat.readBytes(source, 0, PREFIX_SIZE)
        val offset = maxOf(PREFIX_SIZE.toLong(), source.length - MAX_INDEX)
        val tail = LowSpaceZipFormat.readBytes(source, offset, (source.length - offset).toInt())
        val plan = RustBridge.lowspaceSevenZLayout(start, tail, offset) ?: unsupported()
        val rows = JSONArray(plan)
        if (rows.length() == 0) throw LowSpaceException(LowSpaceFailure.EMPTY, "Empty 7z archive")
        val entries = ArrayList<StoredMember>(rows.length())
        val names = HashSet<String>()
        var at = PREFIX_SIZE.toLong()
        var total = 0L
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            val packed = row.getLong("packed")
            val members = row.getJSONArray("members")
            val parts = List(members.length()) { members.getJSONObject(it) }
            val folder = if (packed == 0L) null else SevenZFolder(
                row.getJSONArray("folder").bytes(), row.getJSONArray("unpack_sizes").bytes(), row.getBoolean("direct"),
                parts.map { it.getLong("size") }, row.getLong("crc"), row.optionalLong("lzma2_dictionary")?.toInt()
            )
            LowSpaceZipFormat.checkCompressionRatio(row.getString("name"), packed, row.getLong("size"), limits)
            val directory = row.getBoolean("directory")
            for ((part, member) in parts.ifEmpty { listOf(row) }.withIndex()) {
                val size = member.getLong("size")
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
                    encrypted = row.getBoolean("encrypted"), sevenZ = folder, substream = part, sevenZMetadata = metadata
                )
                total += size
            }
            at += packed
        }
        return StoredArchive(entries, source.length)
    }

    private fun JSONObject.optionalLong(key: String) = if (isNull(key)) null else getLong(key)

    private fun JSONArray.bytes() = ByteArray(length()) { getInt(it).toByte() }

    fun index(entries: List<StoredMember>): ByteArray {
        if (entries.isEmpty()) return emptyIndex
        val out = ByteArrayOutputStream()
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
        val names = ByteArrayOutputStream()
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
        if (out.size() > MAX_INDEX) unsupported()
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
        out.number(blocks.size.toLong())
        out.write(9) // packed sizes
        blocks.forEach { out.number(it.memberEndOffset - it.dataOffset) }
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

    fun prefix(indexOffset: Long, index: ByteArray): ByteArray {
        val buffer = ByteBuffer.allocate(PREFIX_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put(signature).putInt(0).putLong(indexOffset - PREFIX_SIZE).putLong(index.size.toLong())
        buffer.putInt(CRC32().apply { update(index) }.value.toInt())
        val bytes = buffer.array()
        buffer.putInt(8, CRC32().apply { update(bytes, 12, 20) }.value.toInt())
        return bytes
    }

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

    /** Keep reads on the pinned descriptor, including SAF and Shizuku sources. */
    fun streamLzma2(
        source: RandomAccessSource,
        entry: StoredMember,
        dictionary: Int,
        checkCancelled: () -> Unit,
        consume: (ByteArray, Int, Int) -> Unit
    ) {
        var position = entry.dataOffset
        var written = 0L
        val crc = CRC32()
        val input = object : java.io.InputStream() {
            override fun read(): Int {
                val single = ByteArray(1)
                return if (read(single, 0, 1) < 0) -1 else single[0].toInt() and 255
            }

            override fun read(bytes: ByteArray, off: Int, len: Int): Int {
                checkCancelled()
                if (len == 0) return 0
                if (position == entry.memberEndOffset) return -1
                val count = minOf(len.toLong(), entry.memberEndOffset - position).toInt()
                source.readFully(position, bytes, off, count)
                position += count
                return count
            }
        }
        val output = object : java.io.OutputStream() {
            override fun write(value: Int) = write(byteArrayOf(value.toByte()), 0, 1)

            override fun write(bytes: ByteArray, off: Int, len: Int) {
                checkCancelled()
                if (len > entry.size - written) {
                    throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "7z output exceeds declared size")
                }
                crc.update(bytes, off, len)
                consume(bytes, off, len)
                written += len
            }
        }
        if (!RustBridge.lowspaceStreamLzma2(input, output, dictionary, entry.size) ||
            position != entry.memberEndOffset || written != entry.size || crc.value != entry.crc32
        ) {
            throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "7z LZMA2 stream verification failed")
        }
    }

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

/** Lives for one run. The shared plaintext is wiped on folder changes, pause and failure. */
internal class SevenZDecoder : java.io.Closeable {
    private var current: SevenZFolder? = null
    private var block = byteArrayOf()

    fun decode(source: RandomAccessSource, entry: StoredMember, password: ByteArray?): ByteArray {
        val folder = checkNotNull(entry.sevenZ)
        if (folder.sizes.isEmpty()) return LowSpaceSevenZ.decode(source, entry, password)
        if (current !== folder) {
            close()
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

    override fun close() {
        block.fill(0)
        block = byteArrayOf()
        current = null
    }
}
