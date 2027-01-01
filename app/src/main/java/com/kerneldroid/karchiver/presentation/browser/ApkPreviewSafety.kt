package com.kerneldroid.karchiver.presentation.browser

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.zip.CRC32
import java.util.zip.ZipEntry

internal data class ApkPreviewStamp(val path: String, val modified: FileTime, val length: Long, val identity: String?) {
    companion object {
        fun read(file: File): ApkPreviewStamp? = try {
            val path = file.toPath()
            val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            if (!attrs.isRegularFile || !Files.isReadable(path)) null else ApkPreviewStamp(
                file.absolutePath, attrs.lastModifiedTime(), attrs.size(), attrs.fileKey()?.toString()
            )
        } catch (_: IOException) { null } catch (_: SecurityException) { null }
    }
}

/** Positive and short-lived negative entries share a strictly bounded LRU. */
internal class ApkPreviewCache<K, V>(private val capacity: Int, private val retryMs: Long, private val now: () -> Long) {
    internal data class Value<V>(val bitmap: V?, val time: Long)
    private val entries = LinkedHashMap<K, Value<V>>(16, .75f, true)

    @Synchronized fun get(key: K): Value<V>? {
        val value = entries[key] ?: return null
        if (value.bitmap == null && now() - value.time >= retryMs) {
            entries.remove(key)
            return null
        }
        return value
    }

    @Synchronized fun put(key: K, bitmap: V?) {
        entries[key] = Value(bitmap, now())
        val iterator = entries.entries.iterator()
        while (entries.size > capacity && iterator.hasNext()) { iterator.next().let { iterator.remove() } }
    }
}

/** Conservative preview budgets; not general APK/archive extraction limits. */
internal object ApkPreviewSafety {
    const val ICON_PX = 96
    const val MAX_ICON_BYTES = 2L * 1024 * 1024
    const val MAX_BASE_APK_BYTES = 128L * 1024 * 1024
    const val MAX_TABLE_BYTES = 16L * 1024 * 1024
    const val MAX_XML_BYTES = 256L * 1024
    const val MAX_NATIVE_BITMAP_PIXELS = 1024L * 1024
    private const val MAX_SOURCE_DIMENSION = 8192
    private const val MAX_SOURCE_PIXELS = 4L * 1024 * 1024
    private const val MAX_ENTRIES = 20_000
    private const val MAX_CENTRAL_BYTES = 4 * 1024 * 1024
    private const val MAX_RATIO = 256L
    private const val EOCD = 22
    private const val CENTRAL = 46

    /** The long axis controls sampling, including images only one pixel wide or tall. */
    fun bitmapSample(width: Int, height: Int): Int? {
        if (width !in 1..MAX_SOURCE_DIMENSION || height !in 1..MAX_SOURCE_DIMENSION ||
            width.toLong() * height > MAX_SOURCE_PIXELS) return null
        val longest = maxOf(width, height)
        var sample = 1
        while ((longest + sample - 1) / sample > 2 * ICON_PX) sample *= 2
        return sample
    }

    fun allowNativeRaster(width: Int, height: Int): Boolean =
        bitmapSample(width, height) != null && width.toLong() * height <= MAX_NATIVE_BITMAP_PIXELS

    fun allowedEntry(entry: ZipEntry, maxBytes: Long): Boolean {
        val size = entry.size
        val compressed = entry.compressedSize
        return !entry.isDirectory && size in 1..maxBytes && compressed in 1..maxBytes && (size - 1) / MAX_RATIO < compressed &&
            entry.crc in 0..0xffffffffL && entry.method in setOf(ZipEntry.STORED, ZipEntry.DEFLATED)
    }

    /** Guard ZipFile/PackageManager before allowing them to allocate an archive index.
     * APKs and split bundles use ordinary single-volume ZIP; unsupported ZIP64 falls back.
     * APK signing blocks before the central directory are permitted.
     */
    fun acceptZip(file: File, checkActive: () -> Unit = {}): Boolean {
        return try {
            RandomAccessFile(file, "r").use { raf ->
                val length = raf.length()
                if (length < EOCD) return false
                val tail = ByteArray(minOf(length, (65_535 + EOCD).toLong()).toInt())
                raf.seek(length - tail.size)
                raf.readFully(tail)
                val end = (tail.size - EOCD downTo 0).firstOrNull { p ->
                    tail.u32(p) == 0x06054b50L && p + EOCD + tail.u16(p + 20) == tail.size
                } ?: return false
                if (tail.u16(end + 4) != 0 || tail.u16(end + 6) != 0) return false
                val entries = tail.u16(end + 10)
                if (entries !in 1..MAX_ENTRIES || entries != tail.u16(end + 8)) return false
                val cdBytes = tail.u32(end + 12)
                val cdOffset = tail.u32(end + 16)
                val eocdOffset = length - tail.size + end
                if (cdBytes !in CENTRAL.toLong() * entries..MAX_CENTRAL_BYTES.toLong() ||
                    cdOffset + cdBytes != eocdOffset) return false
                checkActive()
                val central = ByteArray(cdBytes.toInt())
                raf.seek(cdOffset)
                raf.readFully(central)
                var pos = 0
                val names = HashSet<String>(entries * 4 / 3 + 1)
                val decoder = Charsets.UTF_8.newDecoder()
                val buffer = ByteBuffer.wrap(central)
                val chars = CharBuffer.allocate(4096)
                repeat(entries) { i ->
                    if (i % 32 == 0) checkActive()
                    if (pos + CENTRAL > central.size || central.u32(pos) != 0x02014b50L) return false
                    val nameLen = central.u16(pos + 28)
                    val extra = central.u16(pos + 30)
                    val comment = central.u16(pos + 32)
                    val next = pos + CENTRAL + nameLen + extra + comment
                    if (nameLen !in 1..4096 || next > central.size) return false
                    val compressed = central.u32(pos + 20)
                    val size = central.u32(pos + 24)
                    val offset = central.u32(pos + 42)
                    if (central.u16(pos + 8) and 0x2041 != 0 || central.u16(pos + 34) != 0 ||
                        size == 0xffffffffL || compressed == 0xffffffffL || offset + 30L + compressed > cdOffset) return false
                    decoder.reset()
                    buffer.limit(central.size)
                    buffer.position(pos + CENTRAL)
                    buffer.limit(pos + CENTRAL + nameLen)
                    chars.clear()
                    if (!decoder.decode(buffer, chars, true).isUnderflow || !decoder.flush(chars).isUnderflow) return false
                    chars.flip()
                    val name = chars.toString()
                    if ('\u0000' in name || !names.add(name)) return false
                    pos = next
                }
                pos == central.size
            }
        } catch (_: IOException) { false } catch (_: SecurityException) { false }
    }

    /** Exact produced length and CRC, not just the central-directory claims. */
    fun copyVerified(input: InputStream, output: OutputStream, size: Long, crc: Long, maxBytes: Long,
                     checkActive: () -> Unit = {}): Boolean {
        if (size !in 1..maxBytes || crc !in 0..0xffffffffL) return false
        val checksum = CRC32()
        val bytes = ByteArray(32 * 1024)
        var count = 0L
        while (true) {
            checkActive()
            val remaining = size - count
            val n = input.read(bytes, 0, if (remaining >= bytes.size) bytes.size else (remaining + 1).toInt())
            if (n < 0) break
            if (n == 0 || n > size - count) return false
            checksum.update(bytes, 0, n)
            output.write(bytes, 0, n)
            count += n
        }
        return count == size && checksum.value == crc
    }

    fun chooseBase(entries: List<ZipEntry>): ZipEntry? {
        val apks = entries.filter { !it.isDirectory && it.name.endsWith(".apk", ignoreCase = true) }
        val exact = apks.filter { it.name.equals("base.apk", ignoreCase = true) }
        if (exact.isNotEmpty()) return exact.singleOrNull()
        val nested = apks.filter { it.name.substringAfterLast('/').equals("base.apk", ignoreCase = true) }
        if (nested.isNotEmpty()) return nested.singleOrNull()
        for (preferred in listOf("base-master.apk", "universal.apk")) {
            val matches = apks.filter { it.name.substringAfterLast('/').equals(preferred, ignoreCase = true) }
            if (matches.isNotEmpty()) return matches.singleOrNull()
        }
        // XAPK often names its base after the package. Prefer that over known split names and
        // refuse to guess among independent ambiguous APKs.
        val unsplit = apks.filter {
            val leaf = it.name.substringAfterLast('/').lowercase()
            !leaf.startsWith("split_") && !leaf.startsWith("config.") && !leaf.startsWith("split.")
        }
        return unsplit.singleOrNull()
    }

    private fun ByteArray.u16(at: Int): Int = (this[at].toInt() and 255) or ((this[at + 1].toInt() and 255) shl 8)
    private fun ByteArray.u32(at: Int): Long = u16(at).toLong() or (u16(at + 2).toLong() shl 16)
}
