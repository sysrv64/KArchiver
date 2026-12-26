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
    ARCHIVE_SERVICE_BUSY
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
    val centralIndex: Int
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
    val offsetBase: Long = 0L
) {
    fun buildTrailer(retainedPhysicalCount: Int): ByteArray {
        require(retainedPhysicalCount in 0..physicalEntries.size)
        if (retainedPhysicalCount == 0) {
            return ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(SIG_EOCD)
                .putShort(0).putShort(0)
                .putShort(0).putShort(0)
                .putInt(0)
                .putInt((leadingBytes - offsetBase).toInt())
                .putShort(0)
                .array()
        }
        val boundary = if (retainedPhysicalCount == physicalEntries.size) cdOffset
        else physicalEntries[retainedPhysicalCount].localOffset
        var cdBytes = 0L
        var retainedCount = 0
        for (entry in centralEntries) {
            if (entry.localOffset < boundary) {
                cdBytes += entry.centralRecord.size
                retainedCount++
            }
        }
        require(retainedCount == retainedPhysicalCount) { "Retained count mismatch" }
        val storedBoundary = boundary - offsetBase
        val needsZip64 = usesZip64 ||
            retainedCount >= 0xFFFF ||
            cdBytes >= SENTINEL_U32 ||
            storedBoundary >= SENTINEL_U32
        val extraSize = if (needsZip64) 56 + 20 else 0
        val out = ByteBuffer.allocate(cdBytes.toInt() + extraSize + 22).order(ByteOrder.LITTLE_ENDIAN)
        for (entry in centralEntries) {
            if (entry.localOffset < boundary) {
                out.put(entry.centralRecord)
            }
        }
        if (needsZip64) {
            val zip64EocdOffset = storedBoundary + cdBytes
            out.putInt(SIG_EOCD64)
                .putLong(44L)
                .putShort(45)
                .putShort(45)
                .putInt(0)
                .putInt(0)
                .putLong(retainedCount.toLong())
                .putLong(retainedCount.toLong())
                .putLong(cdBytes)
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
            .putInt(if (cdBytes >= SENTINEL_U32) SENTINEL_U32.toInt() else cdBytes.toInt())
            .putInt(if (storedBoundary >= SENTINEL_U32) SENTINEL_U32.toInt() else storedBoundary.toInt())
            .putShort(0)
        return out.array()
    }

    fun retain(retainedPhysicalCount: Int, newArchiveSize: Long): ParsedZip64 {
        require(retainedPhysicalCount in 0..physicalEntries.size)
        val boundary = if (retainedPhysicalCount == physicalEntries.size) cdOffset
        else physicalEntries[retainedPhysicalCount].localOffset
        val keptPhysical = physicalEntries.subList(0, retainedPhysicalCount).toList()
        val keptCentral = centralEntries.filter { it.localOffset < boundary }
        return ParsedZip64(
            physicalEntries = keptPhysical,
            centralEntries = keptCentral,
            cdOffset = boundary,
            cdSize = (newArchiveSize - boundary).coerceAtLeast(0L),
            archiveSize = newArchiveSize,
            usesZip64 = usesZip64,
            hasEncryptedEntries = keptPhysical.any { it.isEncrypted },
            leadingBytes = leadingBytes,
            offsetBase = offsetBase
        )
    }
}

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
        maxHeapBytes: Long = Runtime.getRuntime().maxMemory()
    ): ParsedZip64 {
        val fileSize = source.length
        if (fileSize < 22L) {
            throw LowSpaceException(LowSpaceFailure.NOT_ZIP, "File is too small to be a ZIP archive")
        }
        val eocdPos = findEocdOffset(source, fileSize)
            ?: throw LowSpaceException(LowSpaceFailure.NOT_ZIP, "End of central directory not found")

        val eocd = readBytes(source, eocdPos, 22)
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
        var metadataRemaining = minOf(MAX_CD_BYTES, maxHeapBytes / 4L) -
            cdSize - totalCount * CD_ENTRY_HEAP_ESTIMATE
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

        for (index in 0 until totalCount.toInt()) {
            cd.readFully(header)
            if (u32(header, 0) != SIG_CD.toLong()) {
                throw LowSpaceException(LowSpaceFailure.NOT_ZIP, "Corrupt central directory entry")
            }
            val madeBy = header[5].toInt() and 0xFF
            val flags = u16(header, 8)
            val method = u16(header, 10)
            val dosTime = u16(header, 12)
            if ((flags and FLAG_STRONG_ENCRYPT) != 0) {
                throw LowSpaceException(LowSpaceFailure.UNSUPPORTED_ENCRYPTION, "Strong ZIP encryption (PKWARE SES) is not supported")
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
                    encryption = ZipEncryptionKind.ZIP_CRYPTO
                    actualMethod = method
                    hasEncrypted = true
                }
                else -> {
                    encryption = ZipEncryptionKind.NONE
                    actualMethod = method
                }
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

            val rawName = parsedExtra.unicodePath ?: decodeName(nameBytes, (flags and FLAG_UTF8) != 0)
            val unixType = (extAttr ushr 16).toInt() and UNIX_TYPE_MASK
            if (madeBy == 3) {
                when (unixType) {
                    UNIX_SYMLINK -> throw LowSpaceException(LowSpaceFailure.SYMLINK, "Symbolic links inside ZIP are not supported")
                    UNIX_FIFO, UNIX_CHR, UNIX_BLK, UNIX_SOCK ->
                        throw LowSpaceException(LowSpaceFailure.UNSAFE_PATH, "Special filesystem node inside ZIP is not supported")
                }
            }
            val isDir = rawName.endsWith('/') || rawName.endsWith('\\') ||
                (extAttr and 0x10L) != 0L || (madeBy == 3 && unixType == UNIX_DIR)
            if (isDir && raw != 0L) {
                throw LowSpaceException(LowSpaceFailure.BAD_FORMAT, "ZIP directory has a data payload")
            }
            val normalized = sanitizeRelativePath(rawName, isDir)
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

            val hasDesc = (flags and FLAG_DATA_DESCRIPTOR) != 0
            val (dataOffset, endOffset) = if (verifyLocalHeaders) {
                verifyAndMeasureLocal(
                    source = source,
                    cdOffset = cdOffset,
                    localOffset = localOff,
                    nameLen = nameLen,
                    nameBytes = nameBytes,
                    method = method,
                    flags = flags,
                    crc = crc,
                    packed = packed,
                    raw = raw,
                    hasDesc = hasDesc
                )
            } else {
                0L to localOff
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
                dataOffset = dataOffset,
                packedSize = packed,
                uncompressedSize = raw,
                endOffset = endOffset,
                hasDescriptor = hasDesc,
                centralRecord = record,
                centralIndex = index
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
            offsetBase = offsetBase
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
    private fun validPePrefix(source: RandomAccessSource, length: Long): Boolean {
        if (length !in 64L..MAX_SFX_PREFIX_BYTES || length > source.length) return false
        val dos = readBytes(source, 0L, 64)
        if (dos[0] != 'M'.code.toByte() || dos[1] != 'Z'.code.toByte()) return false
        val peOffset = u32(dos, 60)
        if (peOffset !in 64L..(length - 24L)) return false
        val pe = readBytes(source, peOffset, 24)
        if (u32(pe, 0) != 0x00004550L || u16(pe, 4) == 0) return false
        val sections = u16(pe, 6)
        val optionalSize = u16(pe, 20)
        if (sections !in 1..96 || optionalSize < 96) return false
        val sectionOffset = peOffset + 24L + optionalSize
        val sectionEnd = sectionOffset + sections * 40L
        if (sectionEnd > length) return false
        val optionalMagic = u16(readBytes(source, peOffset + 24L, 2), 0)
        if (optionalMagic !in listOf(0x10b, 0x20b) || (optionalMagic == 0x20b && optionalSize < 112)) return false
        val table = readBytes(source, sectionOffset, sections * 40)
        for (index in 0 until sections) {
            val rawSize = u32(table, index * 40 + 16)
            val rawOffset = u32(table, index * 40 + 20)
            if (rawSize != 0L && (rawOffset < sectionEnd || rawOffset > length || rawSize > length - rawOffset)) {
                return false
            }
        }
        return true
    }

    /** Final classic ZIP trailer, optionally following a preserved PE prefix. */
    fun isEmptyRemainder(source: RandomAccessSource, boundary: Long, patch: ByteArray, deleteEmpty: Boolean): Boolean {
        if (patch.size != 22 || u32(patch, 0) != SIG_EOCD.toLong() ||
            (4 until 16).any { patch[it] != 0.toByte() } || u16(patch, 20) != 0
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

    private fun verifyAndMeasureLocal(
        source: RandomAccessSource,
        cdOffset: Long,
        localOffset: Long,
        nameLen: Int,
        nameBytes: ByteArray,
        method: Int,
        flags: Int,
        crc: Long,
        packed: Long,
        raw: Long,
        hasDesc: Boolean
    ): Pair<Long, Long> {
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
        var lCrc = u32(lh, 14)
        var lPacked = u32(lh, 18)
        var lRaw = u32(lh, 22)
        val localZip64 = lRaw == SENTINEL_U32 || lPacked == SENTINEL_U32
        if (localZip64) {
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
        }
        if (!hasDesc && (lCrc != crc || lPacked != packed || lRaw != raw)) {
            throw LowSpaceException(LowSpaceFailure.NOT_ZIP, "Local sizes/CRC differ from central directory")
        }
        val dataOff = localOffset + 30L + lNameLen + lExtraLen
        if (packed > cdOffset - dataOff) {
            throw LowSpaceException(LowSpaceFailure.NOT_ZIP, "Compressed entry extends past central directory")
        }
        var after = dataOff + packed
        if (hasDesc) {
            val remaining = cdOffset - after
            val signedLen = if (localZip64) 24L else 16L
            val unsignedLen = if (localZip64) 20L else 12L
            if (remaining >= signedLen) {
                val d = readBytes(source, after, signedLen.toInt())
                if (u32(d, 0) == SIG_DESC.toLong()) {
                    val dCrc = u32(d, 4)
                    val dPacked = if (localZip64) u64(d, 8) else u32(d, 8)
                    val dRaw = if (localZip64) u64(d, 16) else u32(d, 12)
                    if (dCrc != crc || dPacked != packed || dRaw != raw) {
                        throw LowSpaceException(LowSpaceFailure.NOT_ZIP, "Data descriptor disagrees with central directory")
                    }
                    after += signedLen
                    return dataOff to after
                }
            }
            if (remaining >= unsignedLen) {
                val d = readBytes(source, after, unsignedLen.toInt())
                val dCrc = u32(d, 0)
                val dPacked = if (localZip64) u64(d, 4) else u32(d, 4)
                val dRaw = if (localZip64) u64(d, 12) else u32(d, 8)
                if (dCrc != crc || dPacked != packed || dRaw != raw) {
                    throw LowSpaceException(LowSpaceFailure.NOT_ZIP, "Unsigned data descriptor disagrees with central directory")
                }
                after += unsignedLen
            } else {
                throw LowSpaceException(LowSpaceFailure.NOT_ZIP, "Truncated data descriptor")
            }
        }
        return dataOff to after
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

    private class ExtraValues(
        val raw: Long,
        val packed: Long,
        val local: Long,
        val disk: Long,
        val unicodePath: String?,
        val aesMeta: ZipAesMetadata?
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
        var aesMeta: ZipAesMetadata? = null
        var pos = start
        val end = start + len
        while (pos <= end - 4) {
            val tag = u16(data, pos)
            val fSize = u16(data, pos + 2)
            pos += 4
            if (fSize > end - pos) {
                if (needDisk) throw LowSpaceException(LowSpaceFailure.NOT_ZIP, "Truncated ZIP64 disk extra field")
                break
            }
            when (tag) {
                EXTRA_ZIP64 -> {
                    if (zip64Seen && (needRaw || needPacked || needLocal || needDisk)) {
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
                    if (fSize >= 6 && data[pos].toInt() == 1) {
                        val expectedCrc = u32(data, pos + 1)
                        val crc = CRC32().apply { update(nameBytes) }.value
                        if (crc == expectedCrc) {
                            unicodePath = String(data, pos + 5, fSize - 5, StandardCharsets.UTF_8)
                        }
                    }
                }
                EXTRA_WINZIP_AES -> {
                    if (fSize >= 7) {
                        val vendorVersion = u16(data, pos)
                        val vendorIdA = data[pos + 2].toInt() and 0xFF
                        val vendorIdE = data[pos + 3].toInt() and 0xFF
                        if (vendorIdA == 'A'.code && vendorIdE == 'E'.code) {
                            val strength = data[pos + 4].toInt() and 0xFF
                            val actualMethod = u16(data, pos + 5)
                            aesMeta = ZipAesMetadata(vendorVersion, strength, actualMethod)
                        }
                    }
                }
            }
            pos += fSize
        }
        if (needDisk && pos != end) {
            throw LowSpaceException(LowSpaceFailure.NOT_ZIP, "Incomplete ZIP64 disk extra record")
        }
        return ExtraValues(raw, packed, local, disk, unicodePath, aesMeta)
    }

    private fun decodeName(bytes: ByteArray, utf8Flag: Boolean): String {
        if (utf8Flag) return String(bytes, StandardCharsets.UTF_8)
        return try {
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (_: Exception) {
            String(bytes, StandardCharsets.ISO_8859_1)
        }
    }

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
