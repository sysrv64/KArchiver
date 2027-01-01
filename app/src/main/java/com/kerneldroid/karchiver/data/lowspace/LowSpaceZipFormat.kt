package com.kerneldroid.karchiver.data.lowspace

import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale
import java.util.TreeMap
import java.util.zip.CRC32
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

enum class LowSpaceFormatKind(internal val standaloneFrame: Boolean = false) {
    ZIP,
    TAR,
    TAR_GZ,
    TAR_BZ2,
    TAR_XZ,
    TAR_ZST,
    ZSTD(true),
    TAR_LZ4,
    SEVEN_Z,
    RAR,
    UNKNOWN,
    GZIP(true),
    BZIP2(true),
    XZ(true),
    LZ4(true)
}

enum class LowSpaceStrategy {
    /** Extract entries from highest physical offset backwards and ftruncate the archive tail. */
    TAIL_TRUNCATE,

    /** Reclaim consumed blocks from the front via fallocate(FALLOC_FL_PUNCH_HOLE | FALLOC_FL_KEEP_SIZE). */
    FRONT_PUNCH_HOLE,

    /** Cannot reclaim in place without filesystem hole-punching or non-solid stream layout. */
    UNSUPPORTED
}

enum class LowSpaceFailure {
    NOT_ZIP,
    BAD_FORMAT,
    MULTI_VOLUME,
    ENCRYPTED,
    PASSWORD_REQUIRED,
    WRONG_PASSWORD,
    UNSUPPORTED_ENCRYPTION,
    UNSUPPORTED_METHOD,
    NON_CONTIGUOUS,
    SYMLINK,
    UNSAFE_PATH,
    DUPLICATE_PATH,
    EMPTY,
    OVERWRITE_CONFLICT,
    INSUFFICIENT_SPACE,
    SOURCE_CHANGED,
    VERIFY_FAILED,
    RATIO_LIMIT_EXCEEDED,
    PUNCH_HOLE_UNSUPPORTED,
    SOLID_ARCHIVE_UNSUPPORTED,
    JOURNAL_CORRUPT,
    JOB_PENDING,
    DIFFERENT_VOLUME,
    CANCELLED,
    IO_ERROR,
    ARCHIVE_SERVICE_BUSY,
    STAGING_EVIDENCE_LIMIT,
    UNSAFE_DESTINATION,
    UNSAFE_STAGING,
    RECOVERY_PATH_CONFLICT,
    UNSUPPORTED_ENTRY,
    ACCESS_UNAVAILABLE
}

data class LowSpaceLimits(
    val maxEntries: Long = 250_000L,
    val maxEntryBytes: Long = 64L * 1024L * 1024L * 1024L, // 64 GiB per file
    val maxTotalBytes: Long = 256L * 1024L * 1024L * 1024L, // 256 GiB total
    val maxCompressionRatio: Double = 200.0,
    val ratioCheckMinBytes: Long = 1024L * 1024L, // skip ratio check for tiny files < 1 MiB
    val workerThreads: Int = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
)

class LowSpaceException(val failure: LowSpaceFailure, message: String, cause: Throwable? = null) :
    IOException(message, cause)

interface RandomAccessSource : Closeable {
    val length: Long
    fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int = 0, count: Int = buffer.size - dstOffset)
}

internal enum class ZipEncryptionKind {
    NONE,
    ZIP_CRYPTO,
    WINZIP_AE1,
    WINZIP_AE2,
    UNSUPPORTED
}

internal data class ZipAesMetadata(
    val version: Int, // 1 = AE-1, 2 = AE-2
    val strength: Int, // 1 = 128-bit, 2 = 192-bit, 3 = 256-bit
    val actualMethod: Int
) {
    val keyBytes: Int
        get() = when (strength) {
            1 -> 16
            2 -> 24
            3 -> 32
            else -> throw LowSpaceException(LowSpaceFailure.UNSUPPORTED_ENCRYPTION, "Unsupported AES strength: $strength")
        }

    val saltBytes: Int get() = keyBytes / 2
}

internal class ZipEntryRecord(
    val relativePath: String,
    val isDirectory: Boolean,
    val method: Int,
    val actualMethod: Int,
    val flags: Int,
    val encryption: ZipEncryptionKind,
    val aesMeta: ZipAesMetadata?,
    val dosTime: Int,
    val crc32: Long,
    val localOffset: Long,
    val dataOffset: Long,
    val packedSize: Long,
    val uncompressedSize: Long,
    val endOffset: Long,
    val hasDescriptor: Boolean,
    val centralRecord: ByteArray,
    val centralIndex: Int,
    val centralRecordLength: Int = centralRecord.size,
    var centralRecordOffset: Long = 0L,
    val centralRecordProof: ByteArray? = null,
    val modifiedMillis: Long? = null
) {
    val isEncrypted: Boolean get() = encryption != ZipEncryptionKind.NONE
}

internal class ParsedZip64(
    val physicalEntries: List<ZipEntryRecord>,
    val centralEntries: List<ZipEntryRecord>,
    val cdOffset: Long,
    val cdSize: Long,
    val archiveSize: Long,
    val usesZip64: Boolean,
    val hasEncryptedEntries: Boolean,
    /** Opaque PE executable prefix; always retain it. Central offsets may be
     * relative to this prefix or absolute from the start of the file. */
    val leadingBytes: Long = 0L,
    val offsetBase: Long = 0L,
    /** Archive-level EOCD comment is user metadata, not an entry or text to re-encode. */
    val archiveComment: ByteArray = byteArrayOf()
) {
    val streamedCentralRecords: Boolean = centralEntries.firstOrNull()?.centralRecordProof != null

    private fun retainedBoundary(retainedPhysicalCount: Int): Long {
        require(retainedPhysicalCount in 0..physicalEntries.size)
        return if (retainedPhysicalCount == physicalEntries.size) cdOffset
        else physicalEntries[retainedPhysicalCount].localOffset
    }

    private fun needsZip64Footer(retainedCount: Int, boundary: Long, directoryBytes: Long): Boolean =
        retainedCount != 0 && (usesZip64 || retainedCount >= 0xFFFF ||
            directoryBytes >= SENTINEL_U32 || boundary - offsetBase >= SENTINEL_U32)

    /** Exact size of the replacement directory/footer without allocating or
     * rebuilding its records. The caller supplies the sum of retained raw
     * central record lengths in physical-prefix order. */
    fun projectedTrailerSize(retainedCount: Int, boundary: Long, directoryBytes: Long): Long {
        require(retainedCount in 0..physicalEntries.size && directoryBytes >= 0L)
        val footerBytes = if (needsZip64Footer(retainedCount, boundary, directoryBytes)) 56 + 20 else 0
        return Math.addExact(directoryBytes, (footerBytes + 22 + archiveComment.size).toLong())
    }

    private fun footer(retainedCount: Int, boundary: Long, directoryBytes: Long): ByteArray {
        val storedBoundary = boundary - offsetBase
        val needsZip64 = needsZip64Footer(retainedCount, boundary, directoryBytes)
        val extraSize = if (needsZip64) 56 + 20 else 0
        val out = ByteBuffer.allocate(extraSize + 22 + archiveComment.size)
            .order(ByteOrder.LITTLE_ENDIAN)
        if (needsZip64) {
            val zip64EocdOffset = storedBoundary + directoryBytes
            out.putInt(SIG_EOCD64)
                .putLong(44L)
                .putShort(45)
                .putShort(45)
                .putInt(0)
                .putInt(0)
                .putLong(retainedCount.toLong())
                .putLong(retainedCount.toLong())
                .putLong(directoryBytes)
                .putLong(storedBoundary)
            out.putInt(SIG_LOC64)
                .putInt(0)
                .putLong(zip64EocdOffset)
                .putInt(1)
        }
        out.putInt(SIG_EOCD)
            .putShort(0)
            .putShort(0)
            .putShort(if (retainedCount >= 0xFFFF) 0xFFFF.toShort() else retainedCount.toShort())
            .putShort(if (retainedCount >= 0xFFFF) 0xFFFF.toShort() else retainedCount.toShort())
            .putInt(if (directoryBytes >= SENTINEL_U32) SENTINEL_U32.toInt() else directoryBytes.toInt())
            .putInt(if (storedBoundary >= SENTINEL_U32) SENTINEL_U32.toInt() else storedBoundary.toInt())
            .putShort(archiveComment.size.toShort())
            .put(archiveComment)
        return out.array()
    }

    /** Ordinary small indexes retain their exact raw records. */
    fun buildTrailer(retainedPhysicalCount: Int): ByteArray {
        val boundary = retainedBoundary(retainedPhysicalCount)
        val kept = centralEntries.filter { it.localOffset < boundary }
        require(kept.size == retainedPhysicalCount)
        val directoryBytes = kept.sumOf { it.centralRecordLength.toLong() }
        return heapTrailer(kept, footer(retainedPhysicalCount, boundary, directoryBytes), directoryBytes)
    }

    private fun heapTrailer(kept: List<ZipEntryRecord>, tail: ByteArray, directoryBytes: Long): ByteArray {
        require(kept.all { it.centralRecord.size == it.centralRecordLength })
        val out = ByteBuffer.allocate(Math.addExact(Math.toIntExact(directoryBytes), tail.size))
        kept.forEach { out.put(it.centralRecord) }
        out.put(tail)
        return out.array()
    }

    /**
     * A large central directory is a read-only indexed view, not a new heap
     * array. The original raw records are individually authenticated before
     * they can enter the new trailer. After a durable cut, [retain] rebinds
     * only their offsets, preserving each exact record proof.
     *
     * Even a normally small index can encounter memory pressure during
     * extraction. Budget both trailer arrays BEFORE allocating the replacement;
     * fall back to the indexed view over already-retained raw records if needed.
     */
    fun buildTrailerWindow(retainedPhysicalCount: Int, source: RandomAccessSource,
                           maxHeapBytes: Long = Runtime.getRuntime().maxMemory(),
                           liveHeapBytes: Long = currentZipHeapBytes()): MoltCutWindow {
        val boundary = retainedBoundary(retainedPhysicalCount)
        val kept = centralEntries.filter { it.localOffset < boundary }
        require(kept.size == retainedPhysicalCount)
        val directoryBytes = kept.sumOf { it.centralRecordLength.toLong() }
        val tail = footer(retainedPhysicalCount, boundary, directoryBytes)
        if (kept.isEmpty()) return HeapCutWindow(tail)
        val length = Math.addExact(Math.toIntExact(directoryBytes), tail.size)
        if (!streamedCentralRecords &&
            LowSpaceZipJournal.trailerFitsHeap(length, fresh = false, maxHeapBytes, liveHeapBytes)
        ) {
            return HeapCutWindow(heapTrailer(kept, tail, directoryBytes))
        }
        return IndexedZipTrailer(source, kept, tail)
    }

    fun retain(retainedPhysicalCount: Int, newArchiveSize: Long): ParsedZip64 {
        require(retainedPhysicalCount in 0..physicalEntries.size)
        val boundary = if (retainedPhysicalCount == physicalEntries.size) cdOffset
        else physicalEntries[retainedPhysicalCount].localOffset
        val keptPhysical = physicalEntries.subList(0, retainedPhysicalCount).toList()
        val keptCentral = centralEntries.filter { it.localOffset < boundary }
        var nextRecord = boundary
        for (entry in keptCentral) {
            entry.centralRecordOffset = nextRecord
            nextRecord += entry.centralRecordLength
        }
        return ParsedZip64(
            physicalEntries = keptPhysical,
            centralEntries = keptCentral,
            cdOffset = boundary,
            cdSize = (newArchiveSize - boundary).coerceAtLeast(0L),
            archiveSize = newArchiveSize,
            usesZip64 = usesZip64,
            hasEncryptedEntries = keptPhysical.any { it.isEncrypted },
            leadingBytes = leadingBytes,
            offsetBase = offsetBase,
            archiveComment = archiveComment
        )
    }
}

/** The largest individual ZIP central record is bounded by three unsigned
 * 16-bit lengths, even when the total directory is 128 MiB. Keep only one
 * authenticated record and a compact offset table in the projected trailer. */
private class IndexedZipTrailer(
    private val source: RandomAccessSource,
    private val entries: List<ZipEntryRecord>,
    private val tail: ByteArray
) : MoltCutWindow {
    private val offsets = IntArray(entries.size + 1)
    init {
        for (i in entries.indices) offsets[i + 1] = Math.addExact(offsets[i], entries[i].centralRecordLength)
    }
    private val directoryBytes = offsets.last()
    override val size: Int = Math.addExact(directoryBytes, tail.size)
    private var cachedRecord = -1
    private var bytes = byteArrayOf()

    override fun readFully(offset: Int, buffer: ByteArray, dstOffset: Int, count: Int) {
        if (offset < 0 || count < 0 || offset > size - count || dstOffset < 0 || dstOffset > buffer.size - count) {
            throw java.io.EOFException("Outside indexed ZIP trailer")
        }
        var at = offset
        var dst = dstOffset
        var left = count
        while (left > 0 && at < directoryBytes) {
            val position = offsets.binarySearch(at)
            val index = if (position >= 0) position else -position - 2
            if (cachedRecord != index) {
                val record = entries[index]
                val raw = if (record.centralRecord.isNotEmpty()) {
                    // Small index retained immutable raw bytes at parse time;
                    // avoid allocating a second complete trailer under pressure.
                    check(record.centralRecord.size == record.centralRecordLength)
                    record.centralRecord
                } else {
                    LowSpaceZipFormat.readBytes(source, record.centralRecordOffset, record.centralRecordLength).also {
                        if (!sha256Digest().digest(it).contentEquals(record.centralRecordProof)) {
                            throw LowSpaceException(LowSpaceFailure.SOURCE_CHANGED, "Retained ZIP central record changed")
                        }
                    }
                }
                bytes = raw
                cachedRecord = index
            }
            val local = at - offsets[index]
            val n = minOf(left, bytes.size - local)
            bytes.copyInto(buffer, dst, local, local + n)
            at += n
            dst += n
            left -= n
        }
        if (left > 0) tail.copyInto(buffer, dst, at - directoryBytes, at - directoryBytes + left)
    }

    override fun close() { bytes = byteArrayOf(); cachedRecord = -1 }
}

private fun currentZipHeapBytes(): Long = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }

private const val SIG_EOCD = 0x06054b50
private const val SIG_LOC64 = 0x07064b50
private const val SIG_EOCD64 = 0x06064b50
private const val SIG_CD = 0x02014b50
private const val SIG_LOCAL = 0x04034b50
private const val SIG_DESC = 0x08074b50
private const val SENTINEL_U32 = 0xffffffffL
private const val MAX_COMMENT_LEN = 65535
private const val MAX_SFX_PREFIX_BYTES = 64L * 1024L * 1024L
private const val MAX_CD_BYTES = 128L * 1024L * 1024L // 128 MiB central directory sanity bound
private const val CD_HEADER_BYTES = 46
private const val CD_WINDOW_BYTES = 64 * 1024
private const val CD_ENTRY_HEAP_ESTIMATE = 320L
private const val FLAG_ENCRYPTED = 0x0001
private const val FLAG_DATA_DESCRIPTOR = 0x0008
private const val FLAG_STRONG_ENCRYPT = 0x0040
private const val FLAG_UTF8 = 0x0800
private const val METHOD_STORE = 0
private const val METHOD_DEFLATE = 8
private const val METHOD_WINZIP_AES = 99
private const val EXTRA_ZIP64 = 0x0001
private const val EXTRA_UNICODE_PATH = 0x7075
private const val EXTRA_WINZIP_AES = 0x9901
private const val EXTRA_EXTENDED_TIMESTAMP = 0x5455
private const val EXTRA_NTFS_TIMESTAMP = 0x000a
private const val UNIX_TYPE_MASK = 0b1111_0000_0000_0000
private const val UNIX_DIR = 0x4000
private const val UNIX_REG = 0x8000
private const val UNIX_SYMLINK = 0xA000
private const val UNIX_FIFO = 0x1000
private const val UNIX_CHR = 0x2000
private const val UNIX_BLK = 0x6000
private const val UNIX_SOCK = 0xC000
private const val FORBIDDEN_CHARS = "<>:\"|?*"
private val WINDOWS_RESERVED = Regex("^(?:CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])$")

/**
 * Clean-room archive format detector combining magic bytes and extension.
 */
internal object LowSpaceFormatDetector {
    fun supportsName(name: String) = fromExtension(name.lowercase(Locale.ROOT)) != LowSpaceFormatKind.UNKNOWN

    fun detect(name: String, source: RandomAccessSource): LowSpaceFormatKind {
        val headLen = minOf(source.length, 512L).toInt()
        val head = if (headLen > 0) LowSpaceZipFormat.readBytes(source, 0L, headLen) else ByteArray(0)
        return detectFrom(name, head)
    }

    fun detectFrom(name: String, head: ByteArray): LowSpaceFormatKind {
        val lower = name.lowercase(Locale.ROOT)
        val byMagic = fromMagic(head)
        val byExt = fromExtension(lower)
        return when {
            byMagic == LowSpaceFormatKind.ZIP || byMagic == LowSpaceFormatKind.SEVEN_Z || byMagic == LowSpaceFormatKind.RAR -> byMagic
            // A plain stream and its TAR wrapper share magic. A known single-file suffix
            // selects the strict decoder for that codec; never probe alternative payloads.
            byExt.standaloneFrame -> byExt
            byExt == LowSpaceFormatKind.TAR_GZ || byExt == LowSpaceFormatKind.TAR_BZ2 ||
                byExt == LowSpaceFormatKind.TAR_XZ || byExt == LowSpaceFormatKind.TAR_ZST ||
                byExt == LowSpaceFormatKind.TAR_LZ4 -> byExt
            byMagic != LowSpaceFormatKind.UNKNOWN -> byMagic
            lower.endsWith(".exe") && head.size >= 2 &&
                head[0] == 'M'.code.toByte() && head[1] == 'Z'.code.toByte() -> LowSpaceFormatKind.ZIP
            else -> byExt
        }
    }

    private fun fromMagic(h: ByteArray): LowSpaceFormatKind {
        if (h.size >= 4) {
            if (h[0] == 0x50.toByte() && h[1] == 0x4B.toByte() &&
                ((h[2] == 0x03.toByte() && h[3] == 0x04.toByte()) ||
                    (h[2] == 0x05.toByte() && h[3] == 0x06.toByte()) ||
                    (h[2] == 0x07.toByte() && h[3] == 0x08.toByte()))
            ) return LowSpaceFormatKind.ZIP
        }
        if (h.size >= 6 &&
            h[0] == 0x37.toByte() && h[1] == 0x7A.toByte() && h[2] == 0xBC.toByte() &&
            h[3] == 0xAF.toByte() && h[4] == 0x27.toByte() && h[5] == 0x1C.toByte()
        ) return LowSpaceFormatKind.SEVEN_Z
        if (h.size >= 7 &&
            h[0] == 0x52.toByte() && h[1] == 0x61.toByte() && h[2] == 0x72.toByte() &&
            h[3] == 0x21.toByte() && h[4] == 0x1A.toByte() && h[5] == 0x07.toByte() &&
            (h[6] == 0x00.toByte() || (h.size >= 8 && h[6] == 0x01.toByte() && h[7] == 0x00.toByte()))
        ) return LowSpaceFormatKind.RAR
        if (h.size >= 2 && h[0] == 0x1F.toByte() && h[1] == 0x8B.toByte()) return LowSpaceFormatKind.TAR_GZ
        if (h.size >= 3 && h[0] == 0x42.toByte() && h[1] == 0x5A.toByte() && h[2] == 0x68.toByte()) return LowSpaceFormatKind.TAR_BZ2
        if (h.size >= 6 &&
            h[0] == 0xFD.toByte() && h[1] == 0x37.toByte() && h[2] == 0x7A.toByte() &&
            h[3] == 0x58.toByte() && h[4] == 0x5A.toByte() && h[5] == 0x00.toByte()
        ) return LowSpaceFormatKind.TAR_XZ
        if (h.size >= 4 &&
            h[0] == 0x28.toByte() && h[1] == 0xB5.toByte() && h[2] == 0x2F.toByte() && h[3] == 0xFD.toByte()
        ) return LowSpaceFormatKind.TAR_ZST
        if (h.size >= 4 &&
            h[0] == 0x04.toByte() && h[1] == 0x22.toByte() && h[2] == 0x4D.toByte() && h[3] == 0x18.toByte()
        ) return LowSpaceFormatKind.TAR_LZ4
        if (h.size >= 262 &&
            h[257] == 'u'.code.toByte() && h[258] == 's'.code.toByte() &&
            h[259] == 't'.code.toByte() && h[260] == 'a'.code.toByte() && h[261] == 'r'.code.toByte()
        ) return LowSpaceFormatKind.TAR
        return LowSpaceFormatKind.UNKNOWN
    }

    private fun fromExtension(lower: String): LowSpaceFormatKind = when {
        MoltSplitArchiveAccess.isFirst(lower) -> checkNotNull(MoltSplitArchiveAccess.profile(lower))
        lower.endsWith(".tar.gz") || lower.endsWith(".tgz") -> LowSpaceFormatKind.TAR_GZ
        lower.endsWith(".tar.bz2") || lower.endsWith(".tbz2") || lower.endsWith(".tbz") -> LowSpaceFormatKind.TAR_BZ2
        lower.endsWith(".tar.xz") || lower.endsWith(".txz") -> LowSpaceFormatKind.TAR_XZ
        lower.endsWith(".tar.zst") || lower.endsWith(".tzst") -> LowSpaceFormatKind.TAR_ZST
        lower.endsWith(".tar.lz4") || lower.endsWith(".tlz4") -> LowSpaceFormatKind.TAR_LZ4
        lower.endsWith(".gz") -> LowSpaceFormatKind.GZIP
        lower.endsWith(".bz2") -> LowSpaceFormatKind.BZIP2
        lower.endsWith(".xz") -> LowSpaceFormatKind.XZ
        lower.endsWith(".zst") -> LowSpaceFormatKind.ZSTD
        lower.endsWith(".lz4") -> LowSpaceFormatKind.LZ4
        lower.endsWith(".zip") || lower.endsWith(".cbz") -> LowSpaceFormatKind.ZIP
        lower.endsWith(".tar") -> LowSpaceFormatKind.TAR
        lower.endsWith(".7z") -> LowSpaceFormatKind.SEVEN_Z
        lower.endsWith(".rar") || lower.endsWith(".cbr") -> LowSpaceFormatKind.RAR
        else -> LowSpaceFormatKind.UNKNOWN
    }
}

/**
 * Clean-room Traditional PKWARE ZipCrypto stream cipher implementation (APPNOTE 6.1.5-6.1.6).
 */
internal class ZipCryptoCipher(passwordBytes: ByteArray) {
    private var key0 = 0x12345678
    private var key1 = 0x23456789
    private var key2 = 0x34567890

    init {
        for (b in passwordBytes) {
            updateKeys(b.toInt() and 0xFF)
        }
    }

    private fun updateKeys(byteVal: Int) {
        key0 = crc32Byte(key0, byteVal)
        key1 = key1 + (key0 and 0xFF)
        key1 = key1 * 134775813 + 1
        key2 = crc32Byte(key2, (key1 ushr 24) and 0xFF)
    }

    private fun decryptByte(): Int {
        val temp = (key2 or 2) and 0xFFFF
        return ((temp * (temp xor 1)) ushr 8) and 0xFF
    }

    fun decryptInPlace(buffer: ByteArray, offset: Int, count: Int) {
        for (i in offset until offset + count) {
            val c = (buffer[i].toInt() and 0xFF) xor decryptByte()
            updateKeys(c)
            buffer[i] = c.toByte()
        }
    }

    /**
     * Verifies the 12-byte ZipCrypto header.
     * Note: PKWARE check byte has a ~1/256 false-positive rate; callers MUST still
     * verify decompressed byte length and full CRC-32.
     */
    fun verifyHeader(header12: ByteArray, entry: ZipEntryRecord): Boolean {
        val copy = header12.copyOf()
        decryptInPlace(copy, 0, copy.size)
        val check = copy[11].toInt() and 0xFF
        val expectedCrcHigh = ((entry.crc32 ushr 24) and 0xFFL).toInt()
        if (check == expectedCrcHigh) return true
        // When flag bit 3 (data descriptor) is set, Info-ZIP writes the high byte of DOS mod time.
        if (entry.hasDescriptor) {
            val expectedTimeHigh = (entry.dosTime ushr 8) and 0xFF
            return check == expectedTimeHigh
        }
        return false
    }

    fun wipe() {
        key0 = 0
        key1 = 0
        key2 = 0
    }

    private companion object {
        val CRC_TABLE = IntArray(256) { i ->
            var c = i
            repeat(8) {
                c = if ((c and 1) != 0) -306674912 xor (c ushr 1) else c ushr 1
            }
            c
        }

        fun crc32Byte(crc: Int, b: Int): Int = (crc ushr 8) xor CRC_TABLE[(crc xor b) and 0xFF]
    }
}

/**
 * Clean-room WinZip AE-1 / AE-2 decryption and constant-time HMAC-SHA1-80 verifier
 * following WinZip AES Encryption Information v1.04 (extra field 0x9901).
 */
internal object WinZipAesCrypto {
    private const val PBKDF2_ITERATIONS = 1000
    const val PW_VERIFIER_BYTES = 2
    const val AUTH_CODE_BYTES = 10

    class DerivedKeys(
        val encKey: ByteArray,
        val macKey: ByteArray,
        val pwVerifier: ByteArray
    ) : Closeable {
        override fun close() {
            encKey.fill(0)
            macKey.fill(0)
            pwVerifier.fill(0)
        }
    }

    fun deriveKeys(passwordChars: CharArray, salt: ByteArray, meta: ZipAesMetadata): DerivedKeys {
        val keyLen = meta.keyBytes
        val totalBits = (keyLen * 2 + PW_VERIFIER_BYTES) * 8
        val spec = PBEKeySpec(passwordChars, salt, PBKDF2_ITERATIONS, totalBits)
        val raw = try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
        return try {
            DerivedKeys(
                encKey = raw.copyOfRange(0, keyLen),
                macKey = raw.copyOfRange(keyLen, keyLen * 2),
                pwVerifier = raw.copyOfRange(keyLen * 2, keyLen * 2 + PW_VERIFIER_BYTES)
            )
        } finally {
            raw.fill(0)
        }
    }

    /** Constant-time equality check to avoid timing side channels. */
    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean = MessageDigest.isEqual(a, b)

    fun createHmac(macKey: ByteArray): Mac = Mac.getInstance("HmacSHA1").apply {
        init(SecretKeySpec(macKey, "HmacSHA1"))
    }

    /**
     * WinZip AE-1/AE-2 AES-CTR keystream uses a 16-byte little-endian counter starting at 1.
     */
    class CtrDecryptor(encKey: ByteArray) : Closeable {
        // Only the counter block enters AES. File data is XORed with the WinZip CTR stream.
        @android.annotation.SuppressLint("GetInstance")
        private val cipher = Cipher.getInstance("AES/ECB/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(encKey, "AES"))
        }
        private val counter = ByteArray(16)
        private val keystream = ByteArray(16)
        private var ksPos = 16

        private fun nextBlock() {
            // Increment 16-byte little-endian counter (starts at 1 for WinZip AES).
            for (i in 0 until 16) {
                val next = (counter[i].toInt() and 0xFF) + 1
                counter[i] = next.toByte()
                if (next <= 0xFF) break
            }
            cipher.doFinal(counter, 0, 16, keystream, 0)
            ksPos = 0
        }

        fun decryptInPlace(buffer: ByteArray, offset: Int, count: Int) {
            for (i in offset until offset + count) {
                if (ksPos >= 16) nextBlock()
                buffer[i] = ((buffer[i].toInt() and 0xFF) xor (keystream[ksPos].toInt() and 0xFF)).toByte()
                ksPos++
            }
        }

        override fun close() {
            counter.fill(0)
            keystream.fill(0)
        }
    }
}

internal object LowSpaceZipFormat {

    fun parse(
        source: RandomAccessSource,
        verifyLocalHeaders: Boolean = true,
        limits: LowSpaceLimits = LowSpaceLimits(),
        maxHeapBytes: Long = Runtime.getRuntime().maxMemory(),
        allowOpaqueZip64EndForRollback: Boolean = false
    ): ParsedZip64 = parseInternal(source, verifyLocalHeaders, limits, maxHeapBytes, retainCentralRecords = true,
        allowOpaqueZip64EndForRollback = allowOpaqueZip64EndForRollback)

    /** Use compact authenticated raw-record locators for a large directory.
     * Small indexes preserve their existing in-memory fast path. */
    fun parseForExtraction(source: RandomAccessSource, limits: LowSpaceLimits,
                           maxHeapBytes: Long = Runtime.getRuntime().maxMemory(),
                           liveHeapBytes: Long = currentZipHeapBytes()): ParsedZip64 =
        parseInternal(source, true, limits, maxHeapBytes, retainCentralRecords = false,
            adaptiveRecords = true, liveHeapBytes = liveHeapBytes)

    /**
     * Recovery validates the complete layout but never rebuilds another trailer
     * from this result. The opaque per-record metadata can be discarded as soon
     * as each record is parsed; local header, path collision and contiguity
     * checks and the entry/name heap admission limit remain identical.
     */
    fun verifyLayout(source: RandomAccessSource, limits: LowSpaceLimits,
                     maxHeapBytes: Long = Runtime.getRuntime().maxMemory(),
                     allowOpaqueZip64EndForRollback: Boolean = false): Int =
        parseInternal(source, true, limits, maxHeapBytes, retainCentralRecords = false,
            allowOpaqueZip64EndForRollback = allowOpaqueZip64EndForRollback)
            .physicalEntries.size

    /**
     * A recovery record is not trusted to describe the removed members merely
     * because its sidecar SHA-256 checks match. Before redoing a still-reversible
     * ZIP cut, derive the omitted physical suffix from the authenticated original
     * view, and require a one-to-one record for every file/non-root directory.
     *
     * The topology alone proves names, kind and length, not plaintext.
     * After validating the complete proof set, give the decoder the recorded
     * output proof only for physically removed entries. This lets recovery
     * bind original plaintext to each output before an irreversible cut, and
     * authenticate retained encrypted members without decoding removed ones
     * twice. Duplicate explicit directory entries with the same normalized
     * path are represented once, just like the live cut writer.
     */
    fun verifyCutTopology(
        original: RandomAccessSource,
        boundary: Long,
        remainingEntries: Int,
        outputs: List<CutOutput>,
        limits: LowSpaceLimits,
        replacement: MoltCutWindow,
        checkCancelled: () -> Unit = {},
        verifyMember: ((ZipEntryRecord, CutOutput?) -> Unit)? = null
    ) {
        val parsed = parseInternal(original, true, limits, Runtime.getRuntime().maxMemory(),
            retainCentralRecords = false)
        // Older WALs can predate the competing-overlay guard. An old-size
        // redo can still refuse safely; byte-only rollback uses verifyLayout
        // instead so it can restore the exact original bytes.
        requireUnsignedSfxPrefix(original, parsed.leadingBytes, checkCancelled)
        val entries = parsed.physicalEntries
        if (remainingEntries !in 0 until entries.size ||
            entries[remainingEntries].localOffset != boundary
        ) throw LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT, "ZIP cut boundary or remaining member count")
        val expected = LinkedHashMap<String, Pair<Boolean, Long>>()
        for (i in remainingEntries until entries.size) {
            val entry = entries[i]
            if (entry.isDirectory && entry.relativePath.isEmpty()) continue
            expected[entry.relativePath] = entry.isDirectory to if (entry.isDirectory) 0L else entry.uncompressedSize
            if (expected.size > LowSpaceZipJournal.MAX_ATOMIC_OUTPUTS) {
                throw LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT, "ZIP cut exceeds output proof limit")
            }
        }
        val recorded = outputs.associateBy(CutOutput::relativePath)
        if (recorded.size != outputs.size || recorded.size != expected.size ||
            expected.any { (path, kindAndLength) ->
                val proof = recorded[path]
                proof == null || (proof.isDirectory to proof.length) != kindAndLength
            }
        ) throw LowSpaceException(LowSpaceFailure.JOURNAL_CORRUPT, "ZIP cut output proofs do not cover the removed members")
        verifyRetainedCentralRecords(original, parsed, remainingEntries, replacement, checkCancelled)
        // A null proof means retained metadata or a root directory marker,
        // never an omitted regular file: the exact set was checked above.
        if (verifyMember != null) entries.forEachIndexed { i, entry ->
            verifyMember(entry, if (i >= remainingEntries) recorded[entry.relativePath] else null)
        }
    }

    private data class RecoveryOffset(val value: Long, val slot: Int, val width: Int)

    /** Locate the exact fixed-width offset field chosen by the record's
     * ZIP64 sentinel. Other ZIP64 fields, names, attributes and extras are
     * still authenticated as opaque bytes. */
    private fun recoveryOffset(header: ByteArray, readExtra: (Int, Int) -> ByteArray): RecoveryOffset {
        val classic = u32(header, 42)
        if (classic != SENTINEL_U32) return RecoveryOffset(classic, 42, 4)
        val extraAt = CD_HEADER_BYTES + u16(header, 28)
        val extra = readExtra(extraAt, u16(header, 30))
        var at = 0
        var found: RecoveryOffset? = null
        while (at < extra.size) {
            if (extra.size - at < 4) throw recoveryMetadataMismatch()
            val tag = u16(extra, at)
            val size = u16(extra, at + 2)
            val start = at + 4
            if (size > extra.size - start) throw recoveryMetadataMismatch()
            if (tag == EXTRA_ZIP64) {
                if (found != null) throw recoveryMetadataMismatch()
                var slot = start
                if (u32(header, 24) == SENTINEL_U32) slot += 8
                if (u32(header, 20) == SENTINEL_U32) slot += 8
                if (slot > start + size - 8) throw recoveryMetadataMismatch()
                val offset = u64(extra, slot)
                if (offset < 0) throw recoveryMetadataMismatch()
                found = RecoveryOffset(offset, extraAt + slot, 8)
            }
            at = start + size
        }
        return found ?: throw recoveryMetadataMismatch()
    }

    private fun recoveryMetadataMismatch() = LowSpaceException(
        LowSpaceFailure.VERIFY_FAILED, "ZIP replacement does not preserve the retained central records"
    )

    /**
     * Reversible recovery must keep every retained original central record,
     * including kind/attributes/comments/extra fields. Compare bounded
     * per-record SHA-256 streams rather than constructing a second complete
     * index or trailer. Match by physical local-header offset, not directory
     * order: a valid ZIP can list retained records in a different order.
     * The original and replacement are normalized logical views for classic
     * split ZIPs. For SFX, accept the same-width local offset expressed in
     * either valid PE-relative or absolute form; the projected ZIP parser
     * independently verifies the chosen global offset convention.
     */
    private fun verifyRetainedCentralRecords(
        original: RandomAccessSource,
        parsed: ParsedZip64,
        remaining: Int,
        replacement: MoltCutWindow,
        checkCancelled: () -> Unit
    ) {
        val entries = parsed.physicalEntries
        val seen = BooleanArray(remaining)
        val buffer = ByteArray(64 * 1024)
        fun digest(length: Int, offset: RecoveryOffset?, read: (Int, ByteArray, Int) -> Unit): ByteArray {
            val hash = sha256Digest()
            var at = 0
            while (at < length) {
                checkCancelled()
                val count = minOf(buffer.size, length - at)
                read(at, buffer, count)
                if (offset != null) {
                    val first = maxOf(at, offset.slot)
                    val last = minOf(at + count, offset.slot + offset.width)
                    if (first < last) buffer.fill(0, first - at, last - at)
                }
                hash.update(buffer, 0, count)
                at += count
            }
            return hash.digest()
        }

        var at = 0
        repeat(remaining) {
            checkCancelled()
            if (at > replacement.size - CD_HEADER_BYTES) throw recoveryMetadataMismatch()
            val header = ByteArray(CD_HEADER_BYTES)
            replacement.readFully(at, header, 0, header.size)
            if (u32(header, 0) != SIG_CD.toLong()) throw recoveryMetadataMismatch()
            val length = CD_HEADER_BYTES + u16(header, 28) + u16(header, 30) + u16(header, 32)
            if (length > replacement.size - at) throw recoveryMetadataMismatch()
            val address = recoveryOffset(header) { start, count ->
                ByteArray(count).also { replacement.readFully(at + start, it, 0, count) }
            }
            val candidates = if (parsed.leadingBytes != 0L && address.value <= Long.MAX_VALUE - parsed.leadingBytes)
                longArrayOf(address.value, address.value + parsed.leadingBytes) else longArrayOf(address.value)
            var exact = -1
            var normalized = -1
            var ambiguous = false
            for (local in candidates) {
                val i = entries.binarySearchBy(local) { it.localOffset }
                if (i !in 0 until remaining || seen[i]) continue
                val record = entries[i]
                if (record.centralRecordLength != length) continue
                val oldHeader = readBytes(original, record.centralRecordOffset, CD_HEADER_BYTES)
                val oldAddress = recoveryOffset(oldHeader) { start, count ->
                    readBytes(original, record.centralRecordOffset + start, count)
                }
                if (oldAddress.slot != address.slot || oldAddress.width != address.width) continue
                val relocated = oldAddress.value != address.value
                val expected = digest(length, if (relocated) oldAddress else null) { offset, bytes, count ->
                    original.readFully(record.centralRecordOffset + offset, bytes, 0, count)
                }
                val actual = digest(length, if (relocated) address else null) { offset, bytes, count ->
                    replacement.readFully(at + offset, bytes, 0, count)
                }
                if (!expected.contentEquals(actual)) continue
                if (!relocated) exact = i
                else if (normalized != -1) ambiguous = true
                else normalized = i
            }
            val match = if (exact != -1) exact else if (!ambiguous) normalized else -1
            if (match == -1) throw recoveryMetadataMismatch()
            seen[match] = true
            at += length
        }
        if (seen.any { !it } || replacement.size - at < 22) throw recoveryMetadataMismatch()
    }

    private fun parseInternal(
        source: RandomAccessSource,
        verifyLocalHeaders: Boolean,
        limits: LowSpaceLimits,
        maxHeapBytes: Long,
        retainCentralRecords: Boolean,
        allowOpaqueZip64EndForRollback: Boolean = false,
        adaptiveRecords: Boolean = false,
        liveHeapBytes: Long = 0L
    ): ParsedZip64 {
        val fileSize = source.length
        if (fileSize < 22L) {
            throw LowSpaceException(LowSpaceFailure.NOT_ZIP, "File is too small to be a ZIP archive")
        }
        val eocdPos = findEocdOffset(source, fileSize)
            ?: throw LowSpaceException(LowSpaceFailure.NOT_ZIP, "End of central directory not found")

        val eocd = readBytes(source, eocdPos, 22)
        val archiveComment = readArchiveComment(source, eocdPos, eocd)
        val diskNum = u16(eocd, 4)
        val cdDisk = u16(eocd, 6)
        if (diskNum != 0 || cdDisk != 0) {
            throw LowSpaceException(LowSpaceFailure.MULTI_VOLUME, "Multi-volume ZIP archives are not supported")
        }
        var diskCount = u16(eocd, 8).toLong()
        var totalCount = u16(eocd, 10).toLong()
        var cdSize = u32(eocd, 12)
        var cdOffset = u32(eocd, 16)
        var usesZip64 = false
        var zip64OffsetBase = 0L
        var fixedZip64End = false
        var expectedCdEnd = eocdPos

        if (eocdPos >= 20L) {
            val loc = readBytes(source, eocdPos - 20L, 20)
            if (u32(loc, 0) == SIG_LOC64.toLong()) {
                val locDisk = u32(loc, 4)
                val recordedOffset = u64(loc, 8)
                val totalDisks = u32(loc, 16)
                if (locDisk != 0L || totalDisks != 1L) {
                    throw LowSpaceException(LowSpaceFailure.MULTI_VOLUME, "Multi-volume ZIP64 archives are not supported")
                }
                val locatorOffset = eocdPos - 20L
                if (recordedOffset < 0L || recordedOffset > locatorOffset - 56L) {
                    throw LowSpaceException(LowSpaceFailure.NOT_ZIP, "Invalid ZIP64 EOCD offset")
                }

                // Classic PE-prefixed ZIP64: a fixed EOCD64 record directly before its
                // locator lets us independently derive the physical offset. A nonzero
                // shift must agree with the central directory and the actual PE prefix.
                val fixedOffset = locatorOffset - 56L
                val candidate = readBytes(source, fixedOffset, 56)
                fixedZip64End = u32(candidate, 0) == SIG_EOCD64.toLong() && u64(candidate, 4) == 44L
                val physicalOffset = if (fixedZip64End) fixedOffset else recordedOffset
                zip64OffsetBase = physicalOffset - recordedOffset
                if (zip64OffsetBase !in 0L..MAX_SFX_PREFIX_BYTES) {
                    throw LowSpaceException(LowSpaceFailure.NON_CONTIGUOUS, "Unsupported ZIP64 locator offset base")
                }
                if (zip64OffsetBase != 0L) {
                    val alternate = readBytes(source, recordedOffset, 12)
                    if (u32(alternate, 0) == SIG_EOCD64.toLong() &&
                        u64(alternate, 4) == locatorOffset - recordedOffset - 12L
                    ) {
                        throw LowSpaceException(LowSpaceFailure.NON_CONTIGUOUS, "Ambiguous ZIP64 end-record locations")
                    }
                }
                val z = if (fixedZip64End) candidate else readBytes(source, physicalOffset, 56)
                val zip64RecordSize = u64(z, 4)
                if (u32(z, 0) != SIG_EOCD64.toLong() || u32(z, 16) != 0L || u32(z, 20) != 0L ||
                    zip64RecordSize < 44L || zip64RecordSize != locatorOffset - physicalOffset - 12L
                ) {
                    throw LowSpaceException(LowSpaceFailure.NOT_ZIP, "Unsupported ZIP64 end record")
                }
                // A larger record has an extensible data sector. Its opaque
                // semantics may depend on entries/offsets we intend to remove.
                // Only a byte-for-byte restoration of an older WAL may parse it.
                if (zip64RecordSize > 44L && !allowOpaqueZip64EndForRollback) {
                    throw LowSpaceException(LowSpaceFailure.UNSUPPORTED_METHOD, "ZIP64 extensible end metadata cannot be rewritten safely")
                }

                val zip64DiskCount = u64(z, 24)
                val zip64TotalCount = u64(z, 32)
                val zip64CdSize = u64(z, 40)
                val zip64CdOffset = u64(z, 48)
                // The classic compatibility fields must agree or contain their
                // explicit sentinels; do not cut an archive with competing indexes.
                if ((diskCount != 0xFFFFL && diskCount != zip64DiskCount) ||
                    (totalCount != 0xFFFFL && totalCount != zip64TotalCount) ||
                    (cdSize != SENTINEL_U32 && cdSize != zip64CdSize) ||
                    (cdOffset != SENTINEL_U32 && cdOffset != zip64CdOffset)
                ) {
                    throw LowSpaceException(LowSpaceFailure.NOT_ZIP, "ZIP and ZIP64 end records disagree")
                }
                diskCount = zip64DiskCount
                totalCount = zip64TotalCount
                cdSize = zip64CdSize
                cdOffset = zip64CdOffset
                expectedCdEnd = physicalOffset
                usesZip64 = true
            }
        }

        if (totalCount != diskCount) {
            throw LowSpaceException(LowSpaceFailure.MULTI_VOLUME, "Split ZIP entry counts disagree")
        }
        if (totalCount == 0L) {
            throw LowSpaceException(LowSpaceFailure.EMPTY, "ZIP archive is empty")
        }
        if (totalCount < 0L) {
            throw LowSpaceException(LowSpaceFailure.NOT_ZIP, "Invalid ZIP64 entry count")
        }
        if (totalCount > limits.maxEntries || cdSize < 0L || cdSize > MAX_CD_BYTES) {
            throw LowSpaceException(LowSpaceFailure.RATIO_LIMIT_EXCEEDED, "Central directory exceeds safe bounds")
        }
        if (totalCount > cdSize / CD_HEADER_BYTES) {
            throw LowSpaceException(LowSpaceFailure.NOT_ZIP, "Central directory entry count exceeds its size")
        }
        // The exact records must remain available to rebuild a retained ZIP,
        // alongside parsed entries, names, and sorting/collision indexes. Keep
        // the other heap capacity for staging, WAL payloads and the application.
        val normalBudget = minOf(MAX_CD_BYTES, maxHeapBytes / 4L)
        // Compact records do not allocate the two trailer-sized arrays.
        // Leave bounded parsing/IO headroom here, while separately requiring
        // the journal's larger pair headroom for the optional heap fast path.
        val compactReserve = (maxHeapBytes / 8L).coerceIn(4L * 1024 * 1024, 32L * 1024 * 1024)
        val metadataBudget = if (adaptiveRecords && liveHeapBytes > 0L) {
            minOf(normalBudget, (maxHeapBytes - liveHeapBytes - compactReserve).coerceAtLeast(0L))
        } else normalBudget
        val trailerLength = Math.toIntExact(cdSize + archiveComment.size + 98L)
        val heapRecords = retainCentralRecords || (adaptiveRecords &&
            cdSize <= minOf(4L * 1024 * 1024, maxHeapBytes / 16L) &&
            cdSize <= (metadataBudget - archiveComment.size - totalCount * CD_ENTRY_HEAP_ESTIMATE) / 2L &&
            LowSpaceZipJournal.trailerFitsHeap(trailerLength, fresh = false, maxHeapBytes,
                liveHeapBytes + cdSize + archiveComment.size + totalCount * CD_ENTRY_HEAP_ESTIMATE))
        val streamedRecords = adaptiveRecords && !heapRecords
        // Streaming adds one digest and an offset table entry per retained record.
        // Charge this above ordinary metadata estimates, rather than treating
        // metadata as free just because the raw central bytes are not retained.
        val estimate = CD_ENTRY_HEAP_ESTIMATE + if (streamedRecords) 80L else 0L
        var metadataRemaining = metadataBudget -
            (if (heapRecords) cdSize else 0L) - archiveComment.size - totalCount * estimate
        if (metadataRemaining < 0L) throw centralHeapLimit()
        if (cdOffset < 0L || cdSize > expectedCdEnd || cdOffset > expectedCdEnd - cdSize) {
            throw LowSpaceException(LowSpaceFailure.NON_CONTIGUOUS, "Central directory boundary mismatch")
        }
        // Prepended ZIPs may include the executable in their offsets or use
        // offsets relative to the beginning of the ZIP records. ZIP64 must use
        // the same offset base in the CD and locator.
        val offsetBase = expectedCdEnd - cdSize - cdOffset
        if (offsetBase > MAX_SFX_PREFIX_BYTES || (usesZip64 && offsetBase != zip64OffsetBase)) {
            throw LowSpaceException(LowSpaceFailure.NON_CONTIGUOUS, "Unsupported ZIP offset base")
        }
        cdOffset += offsetBase

        val cd = CentralInput(source, cdOffset, cdSize)
        val header = ByteArray(CD_HEADER_BYTES)
        val centralEntries = ArrayList<ZipEntryRecord>(totalCount.toInt().coerceAtMost(4096))
        val seenFiles = HashSet<String>()
        var totalUncompressed = 0L
        var hasEncrypted = false
        val timestampZone = try { java.time.ZoneId.systemDefault() } catch (_: java.time.DateTimeException) { null }

        for (index in 0 until totalCount.toInt()) {
            val recordOffset = cdOffset + cdSize - cd.remaining
            cd.readFully(header)
            if (u32(header, 0) != SIG_CD.toLong()) {
                throw LowSpaceException(LowSpaceFailure.NOT_ZIP, "Corrupt central directory entry")
            }
            val madeBy = header[5].toInt() and 0xFF
            val flags = u16(header, 8)
            val method = u16(header, 10)
            val dosTime = u16(header, 12)
            val dosDate = u16(header, 14)
            if ((flags and (FLAG_STRONG_ENCRYPT or (1 shl 13))) != 0) {
                throw LowSpaceException(LowSpaceFailure.UNSUPPORTED_ENCRYPTION, "Strong or masked ZIP encryption is not supported")
            }
            // APPNOTE 4.4.4: only the codec options, encryption marker,
            // descriptor and UTF-8 language flag are implemented here.
            // Patched data, alternate streams and reserved transforms must
            // never become ordinary outputs for destructive extraction.
            if (flags and 0x080F.inv() != 0) {
                throw LowSpaceException(LowSpaceFailure.UNSUPPORTED_METHOD, "Unsupported ZIP general-purpose flag")
            }
            val crc = u32(header, 16)
            var packed = u32(header, 20)
            var raw = u32(header, 24)
            val nameLen = u16(header, 28)
            val extraLen = u16(header, 30)
            val commentLen = u16(header, 32)
            val entryDisk = u16(header, 34)
            val extAttr = u32(header, 38)
            var localOff = u32(header, 42)
            val recordLen = CD_HEADER_BYTES + nameLen + extraLen + commentLen
            if (recordLen - CD_HEADER_BYTES > cd.remaining) {
                throw LowSpaceException(LowSpaceFailure.NOT_ZIP, "Truncated central directory entry")
            }
            if (entryDisk != 0 && entryDisk != 0xFFFF) {
                throw LowSpaceException(LowSpaceFailure.MULTI_VOLUME, "Unsupported multi-disk entry")
            }
            val record = header.copyOf(recordLen)
            cd.readFully(record, CD_HEADER_BYTES)
            val nameBytes = record.copyOfRange(CD_HEADER_BYTES, CD_HEADER_BYTES + nameLen)
            val extraStart = CD_HEADER_BYTES + nameLen
            val parsedExtra = parseExtra(
                data = record,
                start = extraStart,
                len = extraLen,
                needRaw = raw == SENTINEL_U32,
                needPacked = packed == SENTINEL_U32,
                needLocal = localOff == SENTINEL_U32,
                nameBytes = nameBytes,
                needDisk = entryDisk == 0xFFFF
            )
            // ZIP64 can explicitly encode disk zero through the disk-number
            // sentinel. Never mistake the sentinel itself for a split archive.
            if (entryDisk == 0xFFFF) {
                if (parsedExtra.disk < 0L) {
                    throw LowSpaceException(LowSpaceFailure.NOT_ZIP, "Missing ZIP64 entry disk number")
                }
                if (parsedExtra.disk != 0L) {
                    throw LowSpaceException(LowSpaceFailure.MULTI_VOLUME, "ZIP64 entry starts on another disk")
                }
            }
            if (raw == SENTINEL_U32) raw = parsedExtra.raw
            if (packed == SENTINEL_U32) packed = parsedExtra.packed
            if (localOff == SENTINEL_U32) localOff = parsedExtra.local
            if (raw < 0L || packed < 0L || localOff < 0L || localOff > cdOffset - offsetBase) {
                throw LowSpaceException(LowSpaceFailure.NOT_ZIP, "Missing or invalid ZIP64 size/offset")
            }
            localOff += offsetBase

            val encryptedFlag = (flags and FLAG_ENCRYPTED) != 0
            val encryption: ZipEncryptionKind
            val actualMethod: Int
            val aesMeta = parsedExtra.aesMeta
            when {
                method == METHOD_WINZIP_AES -> {
                    if (!encryptedFlag || aesMeta == null) {
                        throw LowSpaceException(LowSpaceFailure.UNSUPPORTED_ENCRYPTION, "Missing WinZip AES metadata (0x9901)")
                    }
                    encryption = when (aesMeta.version) {
                        1 -> ZipEncryptionKind.WINZIP_AE1
                        2 -> ZipEncryptionKind.WINZIP_AE2
                        else -> throw LowSpaceException(LowSpaceFailure.UNSUPPORTED_ENCRYPTION, "Unsupported WinZip AE version: ${aesMeta.version}")
                    }
                    actualMethod = aesMeta.actualMethod
                    hasEncrypted = true
                }
                encryptedFlag -> {
                    if (aesMeta != null) throw LowSpaceException(
                        LowSpaceFailure.UNSUPPORTED_ENCRYPTION, "Unexpected WinZip AES metadata"
                    )
                    encryption = ZipEncryptionKind.ZIP_CRYPTO
                    actualMethod = method
                    hasEncrypted = true
                }
                else -> {
                    if (aesMeta != null) throw LowSpaceException(
                        LowSpaceFailure.UNSUPPORTED_ENCRYPTION, "Unexpected WinZip AES metadata"
                    )
                    encryption = ZipEncryptionKind.NONE
                    actualMethod = method
                }
            }
            if (encryption == ZipEncryptionKind.WINZIP_AE2 && crc != 0L) {
                throw LowSpaceException(LowSpaceFailure.NOT_ZIP, "WinZip AE-2 CRC field must be zero")
            }
            if (actualMethod != METHOD_STORE && actualMethod != METHOD_DEFLATE &&
                (MoltStream.zipCodec(actualMethod) == null || !LowSpaceRustBridge.isAvailable())
            ) {
                throw LowSpaceException(LowSpaceFailure.UNSUPPORTED_METHOD, "Unsupported compression method: $actualMethod")
            }
            if (encryption == ZipEncryptionKind.NONE && actualMethod == METHOD_STORE && packed != raw) {
                throw LowSpaceException(LowSpaceFailure.NOT_ZIP, "STORE entry packed and uncompressed sizes differ")
            }
            if (encryption == ZipEncryptionKind.ZIP_CRYPTO && packed < 12L) {
                throw LowSpaceException(LowSpaceFailure.NOT_ZIP, "Truncated ZipCrypto header")
            }
            if ((encryption == ZipEncryptionKind.WINZIP_AE1 || encryption == ZipEncryptionKind.WINZIP_AE2) && aesMeta != null) {
                val minOverhead = aesMeta.saltBytes + WinZipAesCrypto.PW_VERIFIER_BYTES + WinZipAesCrypto.AUTH_CODE_BYTES
                if (packed < minOverhead.toLong()) {
                    throw LowSpaceException(LowSpaceFailure.NOT_ZIP, "Truncated WinZip AES payload")
                }
            }

            val hasDesc = (flags and FLAG_DATA_DESCRIPTOR) != 0
            val local = if (verifyLocalHeaders) {
                verifyAndMeasureLocal(
                    source = source,
                    cdOffset = cdOffset,
                    localOffset = localOff,
                    nameLen = nameLen,
                    nameBytes = nameBytes,
                    method = method,
                    flags = flags,
                    dosTime = dosTime,
                    crc = crc,
                    packed = packed,
                    raw = raw,
                    hasDesc = hasDesc,
                    aesMeta = aesMeta
                )
            } else LocalRecord(0L, localOff, null)
            val centralUnicode = parsedExtra.unicodePath
            val localUnicode = local.unicodePath
            val encodedName = decodeName(nameBytes, flags and FLAG_UTF8 != 0)
            // The central directory is authoritative for the filename (stock
            // Info-ZIP/7-Zip likewise choose its name). Refuse a local-only
            // Unicode override that would change the output of a central reader.
            if ((localUnicode != null && localUnicode != (centralUnicode ?: encodedName)) ||
                (flags and FLAG_UTF8 != 0 &&
                    ((centralUnicode != null && centralUnicode != encodedName) ||
                        (localUnicode != null && localUnicode != encodedName)))
            ) throw LowSpaceException(LowSpaceFailure.NOT_ZIP, "Conflicting ZIP Unicode paths")
            val rawName = centralUnicode ?: encodedName
            val unixType = (extAttr ushr 16).toInt() and UNIX_TYPE_MASK
            val unixAttributes = madeBy == 3 || madeBy == 19 // Unix or macOS/Darwin
            if (unixAttributes) {
                when (unixType) {
                    UNIX_SYMLINK -> throw LowSpaceException(LowSpaceFailure.SYMLINK, "Symbolic links inside ZIP are not supported")
                    UNIX_FIFO, UNIX_CHR, UNIX_BLK, UNIX_SOCK ->
                        throw LowSpaceException(LowSpaceFailure.UNSUPPORTED_ENTRY, "Special filesystem node inside ZIP is not supported")
                }
            }
            val isDir = rawName.endsWith('/') || rawName.endsWith('\\') ||
                (extAttr and 0x10L) != 0L || (unixAttributes && unixType == UNIX_DIR)
            if (isDir && raw != 0L) {
                throw LowSpaceException(LowSpaceFailure.BAD_FORMAT, "ZIP directory has a data payload")
            }
            val normalized = sanitizeZipRelativePath(rawName, isDir)
                ?: throw LowSpaceException(LowSpaceFailure.UNSAFE_PATH, "Unsafe entry path: $rawName")
            // UTF-16 storage plus normalization/collision-key copies. Charge
            // this separately instead of treating a long opaque comment as a name.
            metadataRemaining -= normalized.length * 8L
            if (metadataRemaining < 0L) throw centralHeapLimit()

            if (!isDir && normalized.isNotEmpty()) {
                val key = collisionKey(normalized)
                if (!seenFiles.add(key)) {
                    throw LowSpaceException(LowSpaceFailure.DUPLICATE_PATH, "Duplicate or NFC-colliding entry path: $normalized")
                }
                if (raw > limits.maxEntryBytes) {
                    throw LowSpaceException(LowSpaceFailure.RATIO_LIMIT_EXCEEDED, "Entry exceeds maximum size limit: $normalized")
                }
                totalUncompressed += raw
                if (totalUncompressed < 0L || totalUncompressed > limits.maxTotalBytes) {
                    throw LowSpaceException(LowSpaceFailure.RATIO_LIMIT_EXCEEDED, "Archive exceeds maximum uncompressed size limit")
                }
                checkCompressionRatio(normalized, packed, raw, limits)
            }

            centralEntries += ZipEntryRecord(
                relativePath = normalized,
                isDirectory = isDir,
                method = method,
                actualMethod = actualMethod,
                flags = flags,
                encryption = encryption,
                aesMeta = aesMeta,
                dosTime = dosTime,
                crc32 = crc,
                localOffset = localOff,
                dataOffset = local.dataOffset,
                packedSize = packed,
                uncompressedSize = raw,
                endOffset = local.endOffset,
                hasDescriptor = hasDesc,
                centralRecord = if (heapRecords) record else byteArrayOf(),
                centralIndex = index,
                centralRecordLength = recordLen,
                centralRecordOffset = recordOffset,
                centralRecordProof = if (streamedRecords) sha256Digest().digest(record) else null,
                modifiedMillis = if (isDir) null else MoltFileTimes.zipModifiedMillis(
                    parsedExtra.timestamp, local.timestamp, dosDate, dosTime, timestampZone
                )
            )
        }

        if (cd.remaining != 0L) {
            throw LowSpaceException(LowSpaceFailure.NOT_ZIP, "Trailing bytes in central directory")
        }

        requireConsistentOutputPaths(centralEntries.asSequence().map { it.relativePath to it.isDirectory })
        val physical = centralEntries.sortedBy { it.localOffset }
        val leadingBytes = physical.first().localOffset
        if (leadingBytes != 0L) {
            if ((usesZip64 && !fixedZip64End) || (!usesZip64 && totalCount >= 0xFFFF) ||
                (offsetBase != 0L && offsetBase != leadingBytes) || !validPePrefix(source, leadingBytes)
            ) {
                throw LowSpaceException(LowSpaceFailure.NON_CONTIGUOUS, "Unsupported prepended ZIP layout")
            }
        } else if (offsetBase != 0L) {
            throw LowSpaceException(LowSpaceFailure.NON_CONTIGUOUS, "Invalid ZIP offset base")
        }
        if (verifyLocalHeaders) {
            var expectedLocal = leadingBytes
            for (entry in physical) {
                if (entry.localOffset != expectedLocal) {
                    throw LowSpaceException(
                        LowSpaceFailure.NON_CONTIGUOUS,
                        "Archive layout is non-contiguous (gap or overlap detected)"
                    )
                }
                expectedLocal = entry.endOffset
            }
            if (expectedLocal != cdOffset) {
                throw LowSpaceException(
                    LowSpaceFailure.NON_CONTIGUOUS,
                    "Archive contains unindexed bytes before central directory"
                )
            }
        }

        return ParsedZip64(
            physicalEntries = physical,
            centralEntries = centralEntries,
            cdOffset = cdOffset,
            cdSize = cdSize,
            archiveSize = fileSize,
            usesZip64 = usesZip64,
            hasEncryptedEntries = hasEncrypted,
            leadingBytes = leadingBytes,
            offsetBase = offsetBase,
            archiveComment = archiveComment
        )
    }

    private fun centralHeapLimit() = LowSpaceException(
        LowSpaceFailure.RATIO_LIMIT_EXCEEDED,
        "ZIP central directory exceeds the available index memory budget"
    )

    /** Buffered positioned view over the directory only. Do not hold the
     * full directory and its per-entry retained copies in memory together. */
    private class CentralInput(
        private val source: RandomAccessSource,
        private val start: Long,
        size: Long
    ) {
        private val window = ByteArray(minOf(size, CD_WINDOW_BYTES.toLong()).toInt())
        var remaining = size
            private set
        private var loaded = 0L
        private var position = 0
        private var valid = 0

        fun readFully(out: ByteArray, offset: Int = 0) {
            var cursor = offset
            if (out.size - cursor > remaining) {
                throw LowSpaceException(LowSpaceFailure.NOT_ZIP, "Truncated central directory entry")
            }
            while (cursor < out.size) {
                if (position == valid) {
                    valid = minOf(remaining, window.size.toLong()).toInt()
                    source.readFully(start + loaded, window, 0, valid)
                    loaded += valid
                    position = 0
                }
                val count = minOf(out.size - cursor, valid - position)
                window.copyInto(out, cursor, position, position + count)
                cursor += count
                position += count
                remaining -= count
            }
        }
    }

    /**
     * Accept only an opaque, bounded PE stub whose PE headers and every nonempty
     * section's raw byte range lie wholly before the ZIP. Never execute it.
     * This does not claim the self-extractor's own code can understand a remainder.
     */
    private fun peImageEnd(source: RandomAccessSource, length: Long): Long? {
        if (length !in 64L..MAX_SFX_PREFIX_BYTES || length > source.length) return null
        val dos = readBytes(source, 0L, 64)
        if (dos[0] != 'M'.code.toByte() || dos[1] != 'Z'.code.toByte()) return null
        val peOffset = u32(dos, 60)
        if (peOffset !in 64L..(length - 24L)) return null
        val pe = readBytes(source, peOffset, 24)
        if (u32(pe, 0) != 0x00004550L || u16(pe, 4) == 0) return null
        val sections = u16(pe, 6)
        val optionalSize = u16(pe, 20)
        if (sections !in 1..96 || optionalSize < 96) return null
        val sectionOffset = peOffset + 24L + optionalSize
        val sectionEnd = sectionOffset + sections * 40L
        if (sectionEnd > length) return null
        val optionalMagic = u16(readBytes(source, peOffset + 24L, 2), 0)
        if (optionalMagic !in listOf(0x10b, 0x20b) || (optionalMagic == 0x20b && optionalSize < 112)) return null
        val table = readBytes(source, sectionOffset, sections * 40)
        var imageEnd = sectionEnd
        for (index in 0 until sections) {
            val rawSize = u32(table, index * 40 + 16)
            val rawOffset = u32(table, index * 40 + 20)
            if (rawSize != 0L && (rawOffset < sectionEnd || rawOffset > length || rawSize > length - rawOffset)) {
                return null
            }
            if (rawSize != 0L) imageEnd = maxOf(imageEnd, rawOffset + rawSize)
        }
        return imageEnd
    }

    private fun validPePrefix(source: RandomAccessSource, length: Long): Boolean =
        peImageEnd(source, length) != null

    /**
     * The PE headers prove mapped sections, not arbitrary bytes after them.
     * Do not treat an earlier independent ZIP index in that overlay as part
     * of the executable when the last EOCD describes a different archive.
     * Read at most the existing 64 MiB PE-prefix limit, in 64 KiB windows.
     *
     * A bare signature (or an empty end record) is insufficient: a nonempty
     * candidate must have plausible central directory geometry, a central
     * record and a corresponding local-header location, or a standard ZIP64
     * locator with an unambiguous nonempty directory. An overlay's unknown
     * data can remain opaque, but competing indexes are not rewritten.
     */
    private fun requireSinglePeZipOverlay(source: RandomAccessSource, imageEnd: Long, leading: Long,
                                          checkCancelled: () -> Unit) {
        if (leading - imageEnd < 22L) return
        fun refuse(): Nothing = throw LowSpaceException(
            LowSpaceFailure.NON_CONTIGUOUS, "PE overlay contains a competing or ambiguous ZIP index"
        )
        fun plausibleDirectory(cdEnd: Long, count: Long, size: Long, recordedStart: Long): Boolean {
            if (count <= 0L || size < CD_HEADER_BYTES || count > size / CD_HEADER_BYTES ||
                recordedStart < 0L || cdEnd < imageEnd || size > cdEnd - imageEnd
            ) return false
            val start = cdEnd - size
            if (recordedStart > start) return false
            val central = readBytes(source, start, CD_HEADER_BYTES)
            if (u32(central, 0) != SIG_CD.toLong() ||
                CD_HEADER_BYTES + u16(central, 28) + u16(central, 30) + u16(central, 32) > size
            ) return false
            val local = u32(central, 42)
            // ZIP64 sentinel selects an offset in the central extra fields.
            // The independently framed central record is enough to refuse an
            // ambiguous secondary index rather than interpreting that data.
            if (local == SENTINEL_U32) return true
            val shift = start - recordedStart
            val physical = local + shift
            return physical >= imageEnd && physical <= start - 30L &&
                u32(readBytes(source, physical, 4), 0) == SIG_LOCAL.toLong()
        }
        fun candidate(end: Long): Boolean {
            if (end > leading - 22L) return false
            val footer = readBytes(source, end, 22)
            if (source.length - end < 22L + u16(footer, 20)) return false
            val disk = u16(footer, 4)
            val cdDisk = u16(footer, 6)
            if (disk != 0 || cdDisk != 0) return false
            val here = u16(footer, 8).toLong()
            val count = u16(footer, 10).toLong()
            if (here != count || count == 0L) return false
            val size = u32(footer, 12)
            val offset = u32(footer, 16)
            if (end >= imageEnd + 76L) {
                val locator = readBytes(source, end - 20L, 20)
                if (u32(locator, 0) == SIG_LOC64.toLong() && u32(locator, 4) == 0L &&
                    u32(locator, 16) == 1L && u64(locator, 8) in 0L..(end - 76L)
                ) {
                    val fixedAt = end - 76L
                    val fixed = readBytes(source, fixedAt, 56)
                    if (u32(fixed, 0) == SIG_EOCD64.toLong() && u64(fixed, 4) == 44L &&
                        u32(fixed, 16) == 0L && u32(fixed, 20) == 0L &&
                        u64(fixed, 24) == u64(fixed, 32)
                    ) {
                        val n = u64(fixed, 32)
                        // EOCD64 and the classic footer may use exact values
                        // or sentinels. Refuse nonempty coherent alternatives.
                        if ((count == 0xffffL || count == n) &&
                            (size == SENTINEL_U32 || size == u64(fixed, 40)) &&
                            (offset == SENTINEL_U32 || offset == u64(fixed, 48)) &&
                            plausibleDirectory(fixedAt, n, u64(fixed, 40), u64(fixed, 48))
                        ) return true
                    } else if (count == 0xffffL && size == SENTINEL_U32 && offset == SENTINEL_U32) {
                        // An earlier nonstandard extensible ZIP64 terminator
                        // with a coherent locator cannot safely be dismissed
                        // as executable padding.
                        return true
                    }
                }
            }
            return plausibleDirectory(end, count, size, offset)
        }

        val buffer = ByteArray(CD_WINDOW_BYTES + 3)
        var at = imageEnd
        var probes = 0
        while (at <= leading - 4L) {
            checkCancelled()
            val read = minOf(buffer.size.toLong(), leading - at).toInt()
            source.readFully(at, buffer, 0, read)
            val starts = read - 3
            for (i in 0 until starts) {
                if (u32(buffer, i) != SIG_EOCD.toLong()) continue
                // The overlap lets signatures cross a window boundary. Bound
                // candidate reads even for an adversarial opaque prefix.
                if (++probes > 1024 || candidate(at + i)) refuse()
            }
            at += starts
        }
    }

    /**
     * Authenticode excludes only specific PE fields/certificate bytes, not an
     * arbitrary ZIP overlay. Shrinking a signed executable would invalidate
     * its signature even if every prefix byte were retained. Admit only a
     * structurally valid PE32/PE32+ optional header with no Security directory.
     * Leave the older structural predicate separate for recovery/rollback.
     */
    fun requireUnsignedSfxPrefix(source: RandomAccessSource, length: Long) =
        requireUnsignedSfxPrefix(source, length, checkCancelled = {})

    private fun requireUnsignedSfxPrefix(source: RandomAccessSource, length: Long, checkCancelled: () -> Unit) {
        if (length == 0L) return
        fun refuse(): Nothing = throw LowSpaceException(
            LowSpaceFailure.UNSUPPORTED_METHOD, "A signed or ambiguous PE executable cannot be shrunk safely"
        )
        val imageEnd = peImageEnd(source, length) ?: refuse()
        val dos = readBytes(source, 0L, 64)
        val peOffset = u32(dos, 60)
        val pe = readBytes(source, peOffset, 24)
        val optionalSize = u16(pe, 20)
        val optional = readBytes(source, peOffset + 24L, optionalSize)
        val directoryStart = when (u16(optional, 0)) {
            0x10b -> 96
            0x20b -> 112
            else -> refuse()
        }
        if (optionalSize < directoryStart) refuse()
        val declaredCount = u32(optional, directoryStart - 4)
        if (declaredCount > ((optionalSize - directoryStart) / 8).toLong()) refuse()
        val security = directoryStart + 4 * 8
        if (declaredCount > 4L && optionalSize < security + 8) refuse()
        // Refuse both a declared nonzero certificate table and malformed
        // optional headers that hide nonzero certificate fields beyond the
        // reported directory count. Never interpret certificate contents.
        if (optionalSize > security &&
            (security until minOf(optionalSize, security + 8)).any { optional[it] != 0.toByte() }
        ) refuse()
        requireSinglePeZipOverlay(source, imageEnd, length, checkCancelled)
    }

    /** Final classic ZIP trailer, including original opaque comment and optional PE prefix. */
    fun isEmptyRemainder(source: RandomAccessSource, boundary: Long, patch: ByteArray, deleteEmpty: Boolean): Boolean {
        if (patch.size !in 22..(22 + MAX_COMMENT_LEN) || source.length < patch.size ||
            boundary != source.length - patch.size || u32(patch, 0) != SIG_EOCD.toLong() ||
            (4 until 16).any { patch[it] != 0.toByte() } || u16(patch, 20) != patch.size - 22 ||
            (deleteEmpty && patch.size != 22)
        ) return false
        val cdOffset = u32(patch, 16)
        if (boundary == 0L) return cdOffset == 0L
        return !deleteEmpty && (cdOffset == 0L || cdOffset == boundary) && validPePrefix(source, boundary)
    }

    internal fun checkCompressionRatio(name: String, packed: Long, uncompressed: Long, limits: LowSpaceLimits) {
        if (uncompressed < limits.ratioCheckMinBytes) return
        if (packed <= 0L) {
            throw LowSpaceException(LowSpaceFailure.RATIO_LIMIT_EXCEEDED, "Zero packed size for large entry: $name")
        }
        val ratio = uncompressed.toDouble() / packed.toDouble()
        if (ratio > limits.maxCompressionRatio) {
            throw LowSpaceException(
                LowSpaceFailure.RATIO_LIMIT_EXCEEDED,
                "Compression ratio ${"%.1f".format(Locale.ROOT, ratio)}x exceeds limit for $name"
            )
        }
    }

    private data class LocalRecord(
        val dataOffset: Long, val endOffset: Long, val unicodePath: String?,
        val timestamp: MoltFileTimes.ZipTimeHint = MoltFileTimes.ZipTimeHint()
    )

    private fun verifyAndMeasureLocal(
        source: RandomAccessSource,
        cdOffset: Long,
        localOffset: Long,
        nameLen: Int,
        nameBytes: ByteArray,
        method: Int,
        flags: Int,
        dosTime: Int,
        crc: Long,
        packed: Long,
        raw: Long,
        hasDesc: Boolean,
        aesMeta: ZipAesMetadata?
    ): LocalRecord {
        if (localOffset < 0L || localOffset > cdOffset - 30L) {
            throw LowSpaceException(LowSpaceFailure.NOT_ZIP, "Local header outside data region")
        }
        val lh = readBytes(source, localOffset, 30)
        if (u32(lh, 0) != SIG_LOCAL.toLong() || u16(lh, 6) != flags || u16(lh, 8) != method) {
            throw LowSpaceException(LowSpaceFailure.NOT_ZIP, "Local header mismatches central directory")
        }
        val lNameLen = u16(lh, 26)
        val lExtraLen = u16(lh, 28)
        if (lNameLen != nameLen || localOffset + 30L + lNameLen + lExtraLen > cdOffset) {
            throw LowSpaceException(LowSpaceFailure.NOT_ZIP, "Local header name/extra mismatch")
        }
        val localRest = readBytes(source, localOffset + 30L, lNameLen + lExtraLen)
        if (!localRest.copyOfRange(0, lNameLen).contentEquals(nameBytes)) {
            throw LowSpaceException(LowSpaceFailure.NOT_ZIP, "Local and central filenames differ")
        }
        val lCrc = u32(lh, 14)
        var lPacked = u32(lh, 18)
        var lRaw = u32(lh, 22)
        val localZip64 = lRaw == SENTINEL_U32 || lPacked == SENTINEL_U32
        val ex = parseExtra(
            data = localRest,
            start = lNameLen,
            len = lExtraLen,
            needRaw = lRaw == SENTINEL_U32,
            needPacked = lPacked == SENTINEL_U32,
            needLocal = false,
            nameBytes = nameBytes
        )
        if (lRaw == SENTINEL_U32) lRaw = ex.raw
        if (lPacked == SENTINEL_U32) lPacked = ex.packed
        if (lRaw < 0L || lPacked < 0L || ex.aesMeta != aesMeta) {
            throw LowSpaceException(LowSpaceFailure.NOT_ZIP, "Local ZIP64/AES extra fields disagree with central directory")
        }
        if ((!hasDesc && (lCrc != crc || lPacked != packed || lRaw != raw)) ||
            (hasDesc && ((lCrc != 0L && lCrc != crc) || (lPacked != 0L && lPacked != packed) ||
                (lRaw != 0L && lRaw != raw)))
        ) throw LowSpaceException(LowSpaceFailure.NOT_ZIP, "Local sizes/CRC differ from central directory")
        if (hasDesc && flags and FLAG_ENCRYPTED != 0 && aesMeta == null && u16(lh, 10) != dosTime) {
            throw LowSpaceException(LowSpaceFailure.NOT_ZIP, "Local ZipCrypto verification time differs")
        }
        val dataOff = localOffset + 30L + lNameLen + lExtraLen
        if (packed > cdOffset - dataOff) {
            throw LowSpaceException(LowSpaceFailure.NOT_ZIP, "Compressed entry extends past central directory")
        }
        val after = dataOff + packed
        val end = if (hasDesc) {
            measureDescriptor(source, after, cdOffset, crc, packed, raw, localZip64)
        } else after
        return LocalRecord(dataOff, end, ex.unicodePath, ex.timestamp)
    }

    /** ZIP data descriptors may omit their signature, and an actual CRC
     * may equal that signature. ZIP64 streaming writers can also leave
     * sizes zero in the local header until the data descriptor is written.
     * Test only bounded exact candidates. If both match, the next record
     * boundary must uniquely resolve the ambiguity; the complete physical
     * layout is still checked after parsing the central directory. */
    private fun measureDescriptor(
        source: RandomAccessSource,
        start: Long,
        cdOffset: Long,
        crc: Long,
        packed: Long,
        raw: Long,
        localZip64: Boolean
    ): Long {
        val desc = readBytes(source, start, minOf(24L, cdOffset - start).toInt())
        val candidates = ArrayList<Long>(2)
        val requires64 = localZip64 || packed >= SENTINEL_U32 || raw >= SENTINEL_U32
        for (signature in 0..1) {
            val prefix = signature * 4
            if (signature != 0 && (desc.size < 4 || u32(desc, 0) != SIG_DESC.toLong())) continue
            for (width in 0..1) {
                val wide = width == 1
                if (requires64 && !wide) continue
                val size = prefix + if (wide) 20 else 12
                if (size > desc.size || u32(desc, prefix) != crc) continue
                val dPacked = if (wide) u64(desc, prefix + 4) else u32(desc, prefix + 4)
                val dRaw = if (wide) u64(desc, prefix + 12) else u32(desc, prefix + 8)
                if (dPacked == packed && dRaw == raw) candidates.add(start + size)
            }
        }
        if (candidates.size == 1) return candidates.single()
        val aligned = candidates.filter { end ->
            end == cdOffset || (end <= cdOffset - 4 &&
                u32(readBytes(source, end, 4), 0) == SIG_LOCAL.toLong())
        }
        return aligned.singleOrNull() ?: throw LowSpaceException(
            LowSpaceFailure.NOT_ZIP, "Missing or ambiguous ZIP data descriptor"
        )
    }

    private fun findEocdOffset(source: RandomAccessSource, fileSize: Long): Long? {
        val searchLen = minOf(fileSize, (MAX_COMMENT_LEN + 22).toLong()).toInt()
        val start = fileSize - searchLen
        val tail = readBytes(source, start, searchLen)
        for (i in searchLen - 22 downTo 0) {
            if (u32(tail, i) == SIG_EOCD.toLong()) {
                val commentLen = u16(tail, i + 20)
                if (i + 22 + commentLen == searchLen) {
                    return start + i
                }
            }
        }
        return null
    }

    /** Read the raw archive comment independently of the directory or payloads.
     * A legacy WAL must never abandon an unknown ZIP64 extensible data sector. */
    fun archiveCommentForCut(source: RandomAccessSource): ByteArray {
        val end = findEocdOffset(source, source.length)
            ?: throw LowSpaceException(LowSpaceFailure.NOT_ZIP, "End of central directory not found")
        val eocd = readBytes(source, end, 22)
        // Final empty classic ZIPs need no ZIP64 record, even after a PE stub.
        val empty = u16(eocd, 8) == 0 && u16(eocd, 10) == 0 && u32(eocd, 12) == 0L
        if (!empty && end >= 20L) {
            val locator = end - 20L
            val loc = readBytes(source, locator, 20)
            if (u32(loc, 0) == SIG_LOC64.toLong()) {
                val fixed = if (locator >= 56L) readBytes(source, locator - 56L, 56) else null
                if (fixed == null || u32(fixed, 0) != SIG_EOCD64.toLong() || u64(fixed, 4) != 44L) {
                    throw LowSpaceException(LowSpaceFailure.UNSUPPORTED_METHOD, "ZIP64 extensible end metadata cannot be rewritten safely")
                }
            }
        }
        return readArchiveComment(source, end, eocd)
    }

    private fun readArchiveComment(source: RandomAccessSource, end: Long, eocd: ByteArray): ByteArray {
        val size = u16(eocd, 20)
        if (u32(eocd, 0) != SIG_EOCD.toLong() || source.length - end != 22L + size) {
            throw LowSpaceException(LowSpaceFailure.NOT_ZIP, "Invalid ZIP end comment")
        }
        return if (size == 0) byteArrayOf() else readBytes(source, end + 22L, size)
    }

    private class ExtraValues(
        val raw: Long,
        val packed: Long,
        val local: Long,
        val disk: Long,
        val unicodePath: String?,
        val aesMeta: ZipAesMetadata?,
        val timestamp: MoltFileTimes.ZipTimeHint
    )

    private fun parseExtra(
        data: ByteArray,
        start: Int,
        len: Int,
        needRaw: Boolean,
        needPacked: Boolean,
        needLocal: Boolean,
        nameBytes: ByteArray,
        needDisk: Boolean = false
    ): ExtraValues {
        var raw = -1L
        var packed = -1L
        var local = -1L
        var disk = -1L
        var zip64Seen = false
        var unicodePath: String? = null
        var unicodeSeen = false
        var aesMeta: ZipAesMetadata? = null
        var timestamp = MoltFileTimes.ZipTimeHint()
        var timestampSeen = false
        var ntfsTime = MoltFileTimes.NtfsTimeHint()
        var ntfsSeen = false
        var pos = start
        val end = start + len
        while (pos <= end - 4) {
            val tag = u16(data, pos)
            val fSize = u16(data, pos + 2)
            pos += 4
            if (fSize > end - pos) {
                throw LowSpaceException(LowSpaceFailure.NOT_ZIP, "Truncated ZIP extra field")
            }
            when (tag) {
                EXTRA_ZIP64 -> {
                    if (zip64Seen) {
                        throw LowSpaceException(LowSpaceFailure.NOT_ZIP, "Ambiguous duplicate ZIP64 extra field")
                    }
                    zip64Seen = true
                    var q = pos
                    if (needRaw && q + 8 <= pos + fSize) {
                        raw = u64(data, q); q += 8
                    }
                    if (needPacked && q + 8 <= pos + fSize) {
                        packed = u64(data, q); q += 8
                    }
                    if (needLocal && q + 8 <= pos + fSize) {
                        local = u64(data, q); q += 8
                    }
                    if (needDisk && q + 4 <= pos + fSize) {
                        disk = u32(data, q)
                    }
                }
                EXTRA_UNICODE_PATH -> {
                    if (unicodeSeen || fSize < 5) throw LowSpaceException(
                        LowSpaceFailure.NOT_ZIP, "Duplicate or truncated ZIP Unicode path"
                    )
                    unicodeSeen = true
                    if (data[pos].toInt() == 1) {
                        val expectedCrc = u32(data, pos + 1)
                        val crc = CRC32().apply { update(nameBytes) }.value
                        if (crc == expectedCrc) {
                            unicodePath = strictUtf8(data, pos + 5, fSize - 5)
                        }
                    }
                }
                EXTRA_WINZIP_AES -> {
                    if (aesMeta != null || fSize < 7 ||
                        data[pos + 2] != 'A'.code.toByte() || data[pos + 3] != 'E'.code.toByte()
                    ) throw LowSpaceException(LowSpaceFailure.NOT_ZIP, "Invalid or duplicate WinZip AES extra field")
                    val vendorVersion = u16(data, pos)
                    val strength = data[pos + 4].toInt() and 0xFF
                    val actualMethod = u16(data, pos + 5)
                    aesMeta = ZipAesMetadata(vendorVersion, strength, actualMethod)
                }
                EXTRA_EXTENDED_TIMESTAMP -> {
                    timestamp = if (timestampSeen) MoltFileTimes.ZipTimeHint(declared = true)
                    else MoltFileTimes.zipExtendedTime(data, pos, fSize)
                    timestampSeen = true
                }
                EXTRA_NTFS_TIMESTAMP -> {
                    ntfsTime = if (ntfsSeen) MoltFileTimes.NtfsTimeHint(declared = true)
                    else MoltFileTimes.zipNtfsTime(data, pos, fSize)
                    ntfsSeen = true
                }
            }
            pos += fSize
        }
        // Some writers use up to three raw zero padding bytes after their
        // last extra record. Nothing else may be left unframed.
        if ((pos until end).any { data[it] != 0.toByte() }) {
            throw LowSpaceException(LowSpaceFailure.NOT_ZIP, "Incomplete ZIP extra record")
        }
        return ExtraValues(raw, packed, local, disk, unicodePath, aesMeta, timestamp.copy(ntfs = ntfsTime))
    }

    private fun strictUtf8(bytes: ByteArray, offset: Int, length: Int): String = try {
        StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes, offset, length)).toString()
    } catch (e: java.nio.charset.CharacterCodingException) {
        throw LowSpaceException(LowSpaceFailure.NOT_ZIP, "Invalid UTF-8 in ZIP path", e)
    }

    private fun decodeName(bytes: ByteArray, utf8Flag: Boolean): String {
        if (utf8Flag) return strictUtf8(bytes, 0, bytes.size)
        // Preserve interoperability with non-conforming writers which omit
        // the UTF-8 flag, otherwise use ZIP's DOS code page 437 default.
        // Inline the standard high-half character map to avoid provider-
        // specific charset availability differences across Android versions.
        return try {
            strictUtf8(bytes, 0, bytes.size)
        } catch (_: LowSpaceException) {
            buildString(bytes.size) {
                for (byte in bytes) {
                    val value = byte.toInt() and 255
                    append(if (value < 128) value.toChar() else CP437_HIGH[value - 128])
                }
            }
        }
    }

    private const val CP437_HIGH =
        "ÇüéâäàåçêëèïîìÄÅÉæÆôöòûùÿÖÜ¢£¥₧ƒáíóúñÑªº¿⌐¬½¼¡«»░▒▓│┤╡╢╖╕╣║╗╝╜╛┐" +
            "└┴┬├─┼╞╟╚╔╩╦╠═╬╧╨╤╥╙╘╒╓╫╪┘┌█▄▌▐▀αßΓπΣσµτΦΘΩδ∞φε∩≡±≥≤⌠⌡÷≈°∙·√ⁿ²■ "

    /** A file cannot also be a directory or an ancestor of another output. */
    internal fun requireConsistentOutputPaths(paths: Sequence<Pair<String, Boolean>>) {
        val byKey = TreeMap<String, Boolean>()
        for ((path, isDirectory) in paths) {
            if (path.isEmpty()) continue
            val key = collisionKey(path)
            val previous = byKey.putIfAbsent(key, isDirectory)
            if (previous != null && (!previous || !isDirectory)) {
                throw LowSpaceException(LowSpaceFailure.DUPLICATE_PATH, "Conflicting output path: $path")
            }
        }
        for ((key, isDirectory) in byKey) {
            if (!isDirectory && byKey.ceilingKey("$key/")?.startsWith("$key/") == true) {
                throw LowSpaceException(LowSpaceFailure.DUPLICATE_PATH, "Output file is also a directory: $key")
            }
        }
    }

    /** Canonical case-insensitive + Unicode NFC key to catch collisions on Android FUSE / FAT32 / exFAT. */
    internal fun collisionKey(normalizedPath: String): String =
        Normalizer.normalize(normalizedPath, Normalizer.Form.NFC).lowercase(Locale.ROOT)

    /** ZIP tools can store paths relative to ".". Remove only complete leading
     * current-directory components, never a parent or an empty component. The
     * remainder passes through the complete cross-filesystem path policy.
     * Raw names in local/central records and retained trailers do not change. */
    private fun sanitizeZipRelativePath(raw: String, isDir: Boolean): String? {
        var start = 0
        while (start + 1 < raw.length && raw[start] == '.' &&
            (raw[start + 1] == '/' || raw[start + 1] == '\\')) start += 2
        val relative = raw.substring(start)
        if (relative == "." || (start != 0 && relative.isEmpty())) return if (isDir) "" else null
        return sanitizeRelativePath(relative, isDir)
    }

    internal fun sanitizeRelativePath(rawName: String, isDir: Boolean): String? {
        if (rawName.isEmpty()) return null
        val unified = rawName.replace('\\', '/')
        if (unified.startsWith("/") || (unified.length >= 2 && unified[1] == ':' && unified[0].isLetter())) {
            return null
        }
        val trimmed = unified.trimEnd('/')
        if (trimmed.isEmpty()) return if (isDir) "" else null
        val segments = trimmed.split('/')
        val clean = ArrayList<String>(segments.size)
        for (seg in segments) {
            if (seg.isEmpty() || seg == "." || seg == "..") return null
            if (seg.toByteArray(StandardCharsets.UTF_8).size > 255) return null
            for (ch in seg) {
                if (ch.isISOControl() || ch == '\u0000' || ch in FORBIDDEN_CHARS) return null
            }
            // Reject trailing dots or spaces (forbidden on Windows / FAT32 / exFAT UI layers).
            if (seg.endsWith(' ') || seg.endsWith('.')) return null
            val stem = seg.substringBefore('.').trim().uppercase(Locale.ROOT)
            if (WINDOWS_RESERVED.matches(stem)) return null
            clean += seg
        }
        return clean.joinToString("/")
    }

    fun readBytes(source: RandomAccessSource, offset: Long, count: Int): ByteArray {
        if (count == 0) return ByteArray(0)
        val out = ByteArray(count)
        source.readFully(offset, out, 0, count)
        return out
    }

    private fun u16(b: ByteArray, o: Int): Int = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)
    private fun u32(b: ByteArray, o: Int): Long = u16(b, o).toLong() or (u16(b, o + 2).toLong() shl 16)
    private fun u64(b: ByteArray, o: Int): Long = u32(b, o) or (u32(b, o + 4) shl 32)
}
