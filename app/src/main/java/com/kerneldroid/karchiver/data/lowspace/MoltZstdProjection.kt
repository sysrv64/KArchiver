package com.kerneldroid.karchiver.data.lowspace

import com.kerneldroid.karchiver.data.RustBridge
import java.io.InputStream

/**
 * A block need not be independently decompressible: its complete history
 * remains in the retained blocks. Only the fixed-width frame content size,
 * a bounded raw TAR carry, the EOF and content checksum may change. Both
 * the original and projected complete frame must independently decode.
 */
internal object MoltZstdProjection {
    // Last_Block=1, Block_Type=RLE, Block_Size=1024, repeated byte=0.
    val endBlock get() = byteArrayOf(3, 32, 0, 0)
    private const val MAX_CARRY = MoltFrame.MAX_PROJECTION_CARRY
    // A checked/sized frame may end a TAR record in the next decoded block.
    // Reserve no more than one Zstd block of original TAR bytes per candidate.
    private const val MAX_BLOCK_CARRY = 128 * 1024
    const val markerLimit = MAX_BLOCK_CARRY + 11

    private fun validBody(bytes: ByteArray, end: Int): Boolean {
        if (end == 4) return endBlock.indices.all { bytes[it] == endBlock[it] }
        val n = end - 7
        if (n !in 1..MAX_BLOCK_CARRY || bytes[0] != (n shl 3).toByte() ||
            bytes[1] != (n ushr 5).toByte() || bytes[2] != (n ushr 13).toByte()) return false
        return endBlock.indices.all { bytes[3 + n + it] == endBlock[it] }
    }
    fun validMarker(bytes: ByteArray): Boolean =
        validBody(bytes, bytes.size) || (bytes.size >= 8 && validBody(bytes, bytes.size - 4))

    fun marker(carry: ByteArray, checksum: Long? = null): ByteArray {
        require(carry.size <= MAX_BLOCK_CARRY)
        val n = carry.size
        val body = if (n == 0) endBlock else
            byteArrayOf((n shl 3).toByte(), (n ushr 5).toByte(), (n ushr 13).toByte()) + carry + endBlock
        return if (checksum == null) body else body + ByteArray(4) { (checksum ushr (8 * it)).toByte() }
    }

    private val magic = byteArrayOf(0x28, 0xb5.toByte(), 0x2f, 0xfd.toByte())
    const val MAX_HEADER = 14 // magic + descriptor + window + up to eight FCS bytes
    private data class Header(val descriptor: Int, val sizeBytes: Int, val size: Long?) {
        val length = 5 + (if (descriptor and 32 == 0) 1 else 0) + sizeBytes
        val checked get() = descriptor and 4 != 0
    }
    private fun header(bytes: ByteArray): Header? {
        if (bytes.size < 5 || magic.indices.any { bytes[it] != magic[it] }) return null
        val descriptor = bytes[4].toInt() and 255
        if (descriptor and 0x1b != 0) return null // no dictionaries or reserved flags
        val single = descriptor and 32 != 0
        val width = when (descriptor ushr 6) { 0 -> if (single) 1 else 0; 1 -> 2; 2 -> 4; else -> 8 }
        val first = if (single) 5 else 6
        if (bytes.size < first + width) return null
        var n = if (width == 2) 256L else 0L
        for (i in 0 until width) {
            val value = bytes[first + i].toLong() and 255
            if (i > 3 && value != 0L) return null // bounded Molt profile
            n += value shl (i * 8)
        }
        if (width != 0 && n !in 1024L..MAX_STREAM) return null
        return Header(descriptor, width, if (width == 0) null else n)
    }

    /** The only mutable bytes of a nonempty retained frame header are its
     * FCS. Keep the original field width and framing parameters. */
    fun validTransition(old: ByteArray, new: ByteArray): Boolean {
        val before = header(old) ?: return false
        val after = header(new) ?: return false
        if (old.size != before.length || new.size != after.length || before.descriptor != after.descriptor ||
            before.size == null || after.size == null || after.size >= before.size) return false
        return (0 until old.size - before.sizeBytes).all { old[it] == new[it] }
    }

    private fun surveyed(source: RandomAccessSource, layout: StoredArchive, decodedLength: Long,
                         bytes: ByteArray, header: Header, cancelled: () -> Boolean): List<MoltFrame.Projection> {
        val count = layout.entries.size - 1
        if (count < 1 || (header.size != null && header.size != decodedLength)) return emptyList()
        // At most 32 replay proofs, capped on total work, including subsequent
        // reopens after each destructive cut. Never weaken an older active WAL.
        val cost = decodedLength + source.length + MAX_BLOCK_CARRY + 1024
        val samples = minOf(count, 32, (512L * 1024 * 1024 / cost).coerceAtLeast(1).toInt())
        if (count > (32L * 1024 * 1024 * 1024 / cost / samples)) return emptyList()
        // As the archive shrinks, the stride can only halve. Previously
        // available cuts therefore do not disappear from the next plan merely
        // because the count changed. Always offer the last file when feasible.
        var stride = 1
        while ((count + stride - 1) / stride > samples) stride *= 2
        val indices = (stride..count step stride).toMutableList()
        if (count % stride != 0) indices.add(count)
        val targets = indices.map { layout.entries[it].memberStartOffset }.toLongArray()
        val result = LongArray(indices.size * 3)
        val packedSize = source.length
        var read = 0L
        val readError = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val input = object : InputStream() {
            override fun read(): Int = error("Only bulk reads are supported")
            override fun read(buffer: ByteArray, start: Int, length: Int): Int {
                return try {
                    if (cancelled()) throw LowSpaceException(LowSpaceFailure.CANCELLED, "Zstandard survey paused")
                    if (length == 0) return 0
                    if (read == packedSize) return -1
                    val n = minOf(length.toLong(), packedSize - read).toInt()
                    source.readFully(read, buffer, start, n); read += n
                    n
                } catch (t: Throwable) {
                    readError.compareAndSet(null, t)
                    -1
                }
            }
        }
        val ok = try {
            RustBridge.lowspaceZstdBlocks(input, packedSize, decodedLength, targets, result)
        } catch (_: UnsatisfiedLinkError) {
            // An older native library can still decode the original normally.
            // It cannot attest to new Zstandard cut candidates.
            false
        }
        readError.get()?.let { throw it }
        if (cancelled()) throw LowSpaceException(LowSpaceFailure.CANCELLED, "Zstandard survey paused")
        if (!ok || read != packedSize || source.length != packedSize) return emptyList()
        return indices.mapIndexedNotNull { i, index ->
            val cut = result[3 * i]
            val plain = result[3 * i + 1]
            val target = targets[i]
            val carry = target - plain
            val check = result[3 * i + 2].takeIf { header.checked }
            val markerSize = 4L + (if (carry > 0) 3 + carry else 0) + (if (check != null) 4 else 0)
            if (plain !in 1..target || carry !in 0..MAX_BLOCK_CARRY.toLong() ||
                cut !in header.length.toLong() until packedSize - markerSize ||
                cut + markerSize <= checkNotNull(MoltFrame.trailer(LowSpaceFormatKind.TAR_ZST)).size ||
                (check != null && check !in 0..0xffff_ffffL)) return@mapIndexedNotNull null
            val prefix = if (header.size == null) byteArrayOf() else {
                val new = bytes.copyOf(header.length)
                val encoded = target + 1024 - if (header.sizeBytes == 2) 256 else 0
                for (j in 0 until header.sizeBytes) new[new.size - header.sizeBytes + j] = (encoded ushr (8 * j)).toByte()
                if (!validTransition(bytes.copyOf(header.length), new)) return@mapIndexedNotNull null
                new
            }
            MoltFrame.Projection(index, cut, plain, "", byteArrayOf(), carry.toInt(), prefix, check)
        }
    }

    private const val MAX_BLOCKS = 32
    private const val MAX_STREAM = 1024L * 1024 * 1024
    private const val MAX_WORK = 256L * 1024 * 1024

    fun probe(source: RandomAccessSource, layout: StoredArchive, decodedLength: Long,
              limits: LowSpaceLimits, cancelled: () -> Boolean): List<MoltFrame.Projection> {
        val size = source.length
        if (layout.tarLabelPrefix.isNotEmpty() || layout.entries.size < 2 ||
            size !in 10L..MAX_STREAM || decodedLength !in 1024L..MAX_STREAM) return emptyList()
        val bytes = LowSpaceZipFormat.readBytes(source, 0, minOf(MAX_HEADER.toLong(), size).toInt())
        val header = header(bytes) ?: return emptyList()
        if (header.descriptor == 0 && size <= MAX_WORK && decodedLength <= MAX_WORK) {
            // Preserve every previous projection and its selection order. An
            // earlier WAL must remain replayable after upgrading this module.
            val legacy = legacyProbe(source, layout, decodedLength, limits, cancelled)
            if (legacy.isNotEmpty()) return legacy
        }
        return surveyed(source, layout, decodedLength, bytes, header, cancelled)
    }

    private fun legacyProbe(source: RandomAccessSource, layout: StoredArchive, decodedLength: Long,
                            limits: LowSpaceLimits, cancelled: () -> Boolean): List<MoltFrame.Projection> {
        val size = source.length
        val ends = ArrayList<Long>()
        var start = 6L // Fixed magic, descriptor and one window byte.
        var work = 0L
        while (true) {
            if (cancelled()) throw LowSpaceException(LowSpaceFailure.CANCELLED, "Zstandard projection paused")
            if (start > size - 3) return emptyList()
            val bytes = LowSpaceZipFormat.readBytes(source, start, 3)
            val block = (bytes[0].toInt() and 255) or ((bytes[1].toInt() and 255) shl 8) or
                ((bytes[2].toInt() and 255) shl 16)
            val type = (block ushr 1) and 3
            val length = block ushr 3
            if (type == 3 || length > 128 * 1024) return emptyList()
            start += 3 + if (type == 1) 1 else length
            if (start > size) return emptyList()
            if (block and 1 != 0) {
                if (start != size) return emptyList()
                break
            }
            // The complete native decoder first proved the source frame. Cap
            // subsequent projection reads and worst-case decoded work together.
            work += 2 * (start + decodedLength + MAX_CARRY + 1024)
            if (ends.size == MAX_BLOCKS || work > MAX_WORK) return emptyList()
            if (start + endBlock.size < size) ends.add(start)
        }
        val starts = java.util.TreeMap<Long, Int>()
        layout.entries.forEachIndexed { i, e -> starts[e.memberStartOffset] = i }
        if (starts.size != layout.entries.size) return emptyList()
        val marker = endBlock
        return ends.mapNotNull { boundary ->
            val view = LowSpaceZipEngine.TrailerView(source, boundary, marker, boundary + marker.size)
            if (view.length <= checkNotNull(MoltFrame.trailer(LowSpaceFormatKind.TAR_ZST)).size) return@mapNotNull null
            try {
                MoltFrame.decode(LowSpaceFormatKind.TAR_ZST, view,
                    limits.copy(maxTotalBytes = minOf(limits.maxTotalBytes, decodedLength + 1024)), cancelled).use { decoded ->
                    val n = decoded.length - 1024
                    if (n < 0) return@mapNotNull null
                    val next = starts.ceilingEntry(n) ?: return@mapNotNull null
                    val carry = next.key - n
                    if (next.value == 0 || carry !in 0L..MAX_CARRY.toLong() ||
                        (carry > 0 && boundary + 7 + carry >= size)) null
                    else MoltFrame.Projection(next.value, boundary, n, decoded.decodedDigest, marker, carry.toInt())
                }
            } catch (e: LowSpaceException) {
                // A candidate is optional. A valid original can still exceed a
                // ratio limit after replacement. Never suppress cancellation.
                if (e.failure == LowSpaceFailure.RATIO_LIMIT_EXCEEDED) null else throw e
            }
        }
    }
}
