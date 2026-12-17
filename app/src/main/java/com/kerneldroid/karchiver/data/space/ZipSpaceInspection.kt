package com.kerneldroid.karchiver.data.space

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.text.Normalizer
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/*
 * Strict read-only subset of PKWARE APPNOTE 4.3/4.4/4.5.3. This is a metadata
 * witness for the existing Rust reader, not a second extractor. Reject layouts
 * we cannot account for instead of guessing a byte count. Never read payloads
 * to cache, launch a backend fallback, or treat a partial listing as complete.
 */
private const val MAX_RECORDS = 8_192
private const val MAX_CENTRAL = 2 * 1_048_576
private const val MAX_FIELD = 4_096
private const val MAX_PATH = 1_024
private const val MAX_PATH_STORAGE = 8 * 1_048_576
// A conservative ceiling for a removable target whose per-file limit is unknown.
private const val MAX_ITEM = 4_294_967_294L
private const val MAX_TOTAL = 64L * 1_073_741_824L
private const val UNSET = 0xffff_ffffL
private const val UTF8 = 0x800
private const val DESCRIPTOR = 8
private const val ALLOWED_FLAGS = UTF8 or DESCRIPTOR or 6

internal data class ZipSpaceRecord(val path: String, val size: Long, val directory: Boolean)

private fun ByteArray.u16(i: Int) = (this[i].toInt() and 255) or ((this[i + 1].toInt() and 255) shl 8)
private fun ByteArray.u32(i: Int) = u16(i).toLong() or (u16(i + 2).toLong() shl 16)
private fun ByteArray.nonnegative64(i: Int): Long {
    val high = u32(i + 4)
    require(high <= Int.MAX_VALUE)
    return u32(i) or (high shl 32)
}

private fun RandomAccessFile.bytes(pos: Long, length: Int): ByteArray {
    require(pos >= 0 && length in 0..MAX_CENTRAL)
    seek(pos)
    return ByteArray(length).also { readFully(it) }
}

/** Support the paired 64-bit size fields emitted even for small KArchiver ZIPs. */
private fun sizes(size: Long, compressed: Long, extra: ByteArray): Pair<Long, Long> {
    var i = 0
    var expanded: Pair<Long, Long>? = null
    while (i < extra.size) {
        require(i + 4 <= extra.size)
        val tag = extra.u16(i)
        val length = extra.u16(i + 2)
        i += 4
        require(i + length <= extra.size)
        when (tag) {
            1 -> {
                require(expanded == null && length == 16 && size == UNSET && compressed == UNSET)
                expanded = extra.nonnegative64(i) to extra.nonnegative64(i + 8)
            }
            0x5455, 0x7875, 0x000a -> Unit // extended timestamps, Unix IDs, NTFS timestamps
            else -> error("Unsupported ZIP metadata")
        }
        i += length
    }
    if (expanded != null) return expanded
    require(size != UNSET && compressed != UNSET)
    return size to compressed
}

internal fun requireOrdinaryType(platform: Int, attributes: Long, directory: Boolean) {
    // ZIP exposes the Unix type separately from POSIX permission bits.
    // Native listArchiveDetailed omits the type, so its mode alone is insufficient.
    val type = (attributes ushr 16).toInt() and 0xf000
    val dos = attributes.toInt() and 0xffff
    require(dos and 0x37.inv() == 0 && (dos and 0x10 == 0 || directory))
    when (platform) {
        0 -> require(type == 0)
        3 -> require(type == 0 || type == if (directory) 0x4000 else 0x8000)
        else -> error("Unsupported ZIP attribute platform")
    }
}

private fun ordinaryRatio(bytes: Long, compressed: Long): Boolean =
    bytes == 0L || (compressed > 0L && (bytes <= 1_048_576L || bytes / compressed <= 1_000L))

private fun RandomAccessFile.endRecord(length: Long): Pair<Int, Long> {
    // No multi-disk, ZIP64 directory, extra trailer or archive comment in this pilot.
    val end = bytes(length - 22, 22)
    require(end.u32(0) == 0x06054b50L && end.u16(4) == 0 && end.u16(6) == 0 && end.u16(20) == 0)
    val count = end.u16(10)
    val offset = end.u32(16)
    val lengthOfDirectory = end.u32(12)
    require(count in 1..MAX_RECORDS && count == end.u16(8))
    require(lengthOfDirectory in count * 46L..MAX_CENTRAL.toLong())
    require(offset != UNSET && offset + lengthOfDirectory == length - 22)
    return count to offset
}

internal fun verifiedZipRecords(
    archive: File,
    expectedLength: Long,
    checkActive: () -> Unit
): List<ZipSpaceRecord> = RandomAccessFile(archive, "r").use { input ->
    require(input.length() == expectedLength && expectedLength in 22L until UNSET)
    val (count, offset) = input.endRecord(expectedLength)
    val central = input.bytes(offset, (expectedLength - 22 - offset).toInt())
    val records = ArrayList<ZipSpaceRecord>(count)
    val spans = ArrayList<Pair<Long, Long>>(count)
    var output = 0L
    var i = 0
    repeat(count) {
        checkActive()
        require(i + 46 <= central.size && central.u32(i) == 0x02014b50L)
        val flags = central.u16(i + 8)
        val method = central.u16(i + 10)
        val crc = central.u32(i + 16)
        val nameLength = central.u16(i + 28)
        val extraLength = central.u16(i + 30)
        val commentLength = central.u16(i + 32)
        val localOffset = central.u32(i + 42)
        require(central.u16(i + 34) == 0 && localOffset < offset)
        require(flags and ALLOWED_FLAGS.inv() == 0 && (method == 0 || method == 8))
        require(nameLength in 1..MAX_PATH && extraLength <= MAX_FIELD)
        val nameStart = i + 46
        val extraStart = nameStart + nameLength
        val next = extraStart + extraLength + commentLength
        require(next <= central.size)
        val raw = central.copyOfRange(nameStart, extraStart)
        require(flags and UTF8 != 0 || raw.all { it >= 0 })
        val name = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(raw)).toString()
        val directory = name.endsWith('/')
        requireOrdinaryType(central[i + 5].toInt() and 255, central.u32(i + 38), directory)
        val (size, compressed) = sizes(
            central.u32(i + 24), central.u32(i + 20), central.copyOfRange(extraStart, extraStart + extraLength)
        )
        require(size in 0..MAX_ITEM && compressed in 0..offset)
        require(!directory || size == 0L)
        require(method != 0 || size == compressed)
        require(ordinaryRatio(size, compressed))
        output += size
        require(output <= MAX_TOTAL && ordinaryRatio(output, expectedLength))

        val local = input.bytes(localOffset, 30)
        require(local.u32(0) == 0x04034b50L && local.u16(6) == flags && local.u16(8) == method)
        require(local.u16(26) == nameLength && local.u16(28) <= MAX_FIELD)
        require(input.bytes(localOffset + 30, nameLength).contentEquals(raw))
        val extra = input.bytes(localOffset + 30 + nameLength, local.u16(28))
        val localSizes = sizes(local.u32(22), local.u32(18), extra)
        var end = localOffset + 30 + nameLength + extra.size + compressed
        require(end <= offset)
        if (flags and DESCRIPTOR != 0) {
            // Standard signed 32-bit descriptor emitted by java.util.zip.
            require(local.u32(14) == 0L && localSizes.first == 0L && localSizes.second == 0L)
            val descriptor = input.bytes(end, 16)
            require(descriptor.u32(0) == 0x08074b50L && descriptor.u32(4) == crc)
            require(descriptor.u32(8) == compressed && descriptor.u32(12) == size)
            end += 16
        } else {
            require(local.u32(14) == crc && localSizes.first == size && localSizes.second == compressed)
        }
        spans.add(localOffset to end)
        records.add(ZipSpaceRecord(name, size, directory))
        i = next
    }
    require(i == central.size)
    var expected = 0L
    for ((start, end) in spans.sortedBy { it.first }) {
        checkActive()
        require(start == expected)
        expected = end
    }
    require(expected == offset && input.length() == expectedLength)
    records
}

private val reservedLeaf = Regex("""(?:CON|PRN|AUX|NUL|COM[1-9¹²³]|LPT[1-9¹²³])""")

internal fun portableOutputLeaf(leaf: String): Boolean {
    if (leaf.isBlank() || leaf != leaf.trim() || leaf.endsWith('.') || leaf.toByteArray().size > 255) return false
    if (leaf.any { it.isISOControl() || it in "\\:*?\"<>|~" }) return false
    if (!Normalizer.isNormalized(leaf, Normalizer.Form.NFC)) return false
    // Do not treat reserved DOS names or a possible generated 8.3 alias as a fresh item.
    return !reservedLeaf.matches(leaf.substringBefore('.').trimEnd().uppercase(Locale.ROOT))
}

internal fun portablePathKey(name: String): String {
    // Collapse simple case pairs before full uppercase expansions: one whole-string
    // upper/lower pass mapped ß to "ss", but ẞ to "ß". Check both implicit ZIP
    // directories and real siblings the same way, without renaming either.
    // Normalize the full uppercase result first so precomposed İ and i + dot
    // continue to collapse as they did in the original conservative check.
    val upper = Normalizer.normalize(name, Normalizer.Form.NFKC).uppercase(Locale.ROOT)
    val normalized = Normalizer.normalize(upper, Normalizer.Form.NFKC)
    val simple = buildString(normalized.length) {
        var offset = 0
        while (offset < normalized.length) {
            val code = normalized.codePointAt(offset)
            appendCodePoint(Character.toLowerCase(Character.toUpperCase(code)))
            offset += Character.charCount(code)
        }
    }
    return Normalizer.normalize(simple.uppercase(Locale.ROOT), Normalizer.Form.NFKC)
}

private data class OutputNode(val path: String, val directory: Boolean, var explicit: Boolean)

/** Only names left unchanged by the actual ZIP extractor are eligible. */
internal fun bridgeNodes(
    records: List<ZipSpaceRecord>,
    destination: File,
    createRoot: Boolean,
    checkActive: () -> Unit = {}
): List<BridgePlanner.Entry> {
    require(records.isNotEmpty() && records.size <= BridgePlanner.MAX_ENTRIES)
    val seen = HashMap<String, OutputNode>()
    val nodes = ArrayList<BridgePlanner.Entry>()
    var stored = 0
    val rootBytes = destination.absolutePath.toByteArray().size
    if (createRoot) nodes.add(BridgePlanner.Entry(0, 0L, true))
    for (record in records) {
        checkActive()
        require(record.size in 0..MAX_ITEM && (!record.directory || record.size == 0L))
        require(record.directory == record.path.endsWith('/'))
        val name = record.path.removeSuffix("/")
        require(name.toByteArray().size <= MAX_PATH && name.toByteArray().size + rootBytes + 64 < 4096)
        val parts = name.split('/')
        require(parts.size <= 64)
        var path = ""
        for ((index, leaf) in parts.withIndex()) {
            require(portableOutputLeaf(leaf))
            path = if (path.isEmpty()) leaf else "$path/$leaf"
            val key = portablePathKey(path)
            val previous = seen[key]
            val last = index == parts.lastIndex
            val directory = !last || record.directory
            if (previous == null) {
                require(nodes.size < BridgePlanner.MAX_ENTRIES)
                stored += path.toByteArray().size
                require(stored <= MAX_PATH_STORAGE)
                seen[key] = OutputNode(path, directory, last)
                nodes.add(BridgePlanner.Entry(0, if (directory) 0L else record.size, directory))
            } else {
                require(previous.path == path && previous.directory && directory)
                if (last) {
                    require(!previous.explicit)
                    previous.explicit = true
                }
            }
        }
    }
    return nodes
}

/** Cross-check the complete independent structure against the actual native engine.
 * No optLong, optBoolean, numeric strings, fractions or default zero on failure. */
internal fun verifyNativeListing(json: String, records: List<ZipSpaceRecord>, checkActive: () -> Unit = {}) {
    require(json.length <= 4 * 1_048_576 && records.size in 1..MAX_RECORDS)
    val root = JSONObject(json)
    require(root.get("encrypted") == false)
    val entries = root.get("entries") as? JSONArray ?: error("Missing directory")
    require(entries.length() == records.size)
    val remaining = records.associateByTo(HashMap()) { it.path }
    require(remaining.size == records.size)
    for (i in records.indices) {
        checkActive()
        val record = entries.getJSONObject(i)
        val name = record.get("name") as? String ?: error("Missing entry name")
        val expected = remaining.remove(name) ?: error("Not a unique ZIP record")
        val bytes = when (val value = record.get("size")) {
            is Long -> value
            is Int -> value.toLong()
            else -> error("Non-integer size")
        }
        require(bytes >= 0 && expected.size == bytes)
        require(record.get("isDir") == expected.directory && record.get("encrypted") == false)
    }
    require(remaining.isEmpty())
}
