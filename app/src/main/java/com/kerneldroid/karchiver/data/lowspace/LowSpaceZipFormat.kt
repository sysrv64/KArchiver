package com.kerneldroid.karchiver.data.lowspace

import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.zip.CRC32

enum class LowSpaceFailure {
    NOT_ZIP,
    MULTI_VOLUME,
    ENCRYPTED,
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
    JOURNAL_CORRUPT,
    CANCELLED,
    IO_ERROR
}

class LowSpaceException(val failure: LowSpaceFailure, message: String, cause: Throwable? = null) :
    IOException(message, cause)

interface RandomAccessSource : Closeable {
    val length: Long
    fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int = 0, count: Int = buffer.size - dstOffset)
}

internal class ZipEntryRecord(
    val relativePath: String,
    val isDirectory: Boolean,
    val method: Int,
    val flags: Int,
    val crc32: Long,
    val localOffset: Long,
    val dataOffset: Long,
    val packedSize: Long,
    val uncompressedSize: Long,
    val endOffset: Long,
    val hasDescriptor: Boolean,
    val centralRecord: ByteArray,
    val centralIndex: Int
)

internal class ParsedZip64(
    val physicalEntries: List<ZipEntryRecord>,
    val centralEntries: List<ZipEntryRecord>,
    val cdOffset: Long,
    val cdSize: Long,
    val archiveSize: Long,
    val usesZip64: Boolean
) {
    fun buildTrailer(retainedPhysicalCount: Int): ByteArray {
        require(retainedPhysicalCount in 0..physicalEntries.size)
        if (retainedPhysicalCount == 0) {
            return ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(SIG_EOCD)
                .putShort(0).putShort(0)
                .putShort(0).putShort(0)
                .putInt(0)
                .putInt(0)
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
        val needsZip64 = usesZip64 ||
            retainedCount >= 0xFFFF ||
            cdBytes >= SENTINEL_U32 ||
            boundary >= SENTINEL_U32
        val extraSize = if (needsZip64) 56 + 20 else 0
        val out = ByteBuffer.allocate(cdBytes.toInt() + extraSize + 22).order(ByteOrder.LITTLE_ENDIAN)
        for (entry in centralEntries) {
            if (entry.localOffset < boundary) {
                out.put(entry.centralRecord)
            }
        }
        if (needsZip64) {
            val zip64EocdOffset = boundary + cdBytes
            out.putInt(SIG_EOCD64)
                .putLong(44L)
                .putShort(45)
                .putShort(45)
                .putInt(0)
                .putInt(0)
                .putLong(retainedCount.toLong())
                .putLong(retainedCount.toLong())
                .putLong(cdBytes)
                .putLong(boundary)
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
            .putInt(if (boundary >= SENTINEL_U32) SENTINEL_U32.toInt() else boundary.toInt())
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
            usesZip64 = usesZip64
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
private const val MAX_CD_BYTES = 128L * 1024L * 1024L // 128 MiB central directory sanity bound
private const val MAX_ENTRIES = 250_000L
private const val FLAG_ENCRYPTED = 0x0001
private const val FLAG_DATA_DESCRIPTOR = 0x0008
private const val FLAG_STRONG_ENCRYPT = 0x0040
private const val FLAG_UTF8 = 0x0800
private const val UNIX_TYPE_MASK = 0b1111_0000_0000_0000
private const val UNIX_DIR = 0x4000
private const val UNIX_REG = 0x8000
private const val UNIX_SYMLINK = 0xA000
private val WINDOWS_RESERVED = Regex("^(?:CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])$")

internal object LowSpaceZipFormat {

    fun parse(source: RandomAccessSource, verifyLocalHeaders: Boolean = true): ParsedZip64 {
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
        var expectedCdEnd = eocdPos

        if (eocdPos >= 20L) {
            val loc = readBytes(source, eocdPos - 20L, 20)
            if (u32(loc, 0) == SIG_LOC64.toLong()) {
                val locDisk = u32(loc, 4)
                val zip64Offset = u64(loc, 8)
                val totalDisks = u32(loc, 16)
                if (locDisk != 0L || totalDisks != 1L) {
                    throw LowSpaceException(LowSpaceFailure.MULTI_VOLUME, "Multi-volume ZIP64 archives are not supported")
                }
                if (zip64Offset < 0L || zip64Offset > eocdPos - 76L) {
                    throw LowSpaceException(LowSpaceFailure.NOT_ZIP, "Invalid ZIP64 EOCD offset")
                }
                val z = readBytes(source, zip64Offset, 56)
                if (u32(z, 0) != SIG_EOCD64.toLong() || u32(z, 16) != 0L || u32(z, 20) != 0L) {
                    throw LowSpaceException(LowSpaceFailure.NOT_ZIP, "Unsupported ZIP64 end record")
                }
                diskCount = u64(z, 24)
                totalCount = u64(z, 32)
                cdSize = u64(z, 40)
                cdOffset = u64(z, 48)
                expectedCdEnd = zip64Offset
                usesZip64 = true
            }
        }

        if (totalCount != diskCount) {
            throw LowSpaceException(LowSpaceFailure.MULTI_VOLUME, "Split ZIP entry counts disagree")
        }
        if (totalCount == 0L) {
            throw LowSpaceException(LowSpaceFailure.EMPTY, "ZIP archive is empty")
        }
        if (totalCount > MAX_ENTRIES || cdSize < 0L || cdSize > MAX_CD_BYTES) {
            throw LowSpaceException(LowSpaceFailure.NOT_ZIP, "Central directory exceeds safe bounds")
        }
        if (cdOffset < 0L || cdOffset > expectedCdEnd || cdOffset + cdSize != expectedCdEnd) {
            throw LowSpaceException(LowSpaceFailure.NON_CONTIGUOUS, "Central directory boundary mismatch")
        }

        val cd = readBytes(source, cdOffset, cdSize.toInt())
        val centralEntries = ArrayList<ZipEntryRecord>(totalCount.toInt().coerceAtMost(4096))
        val seenFiles = HashSet<String>()
        var p = 0
        val cdLen = cd.size

        for (index in 0 until totalCount.toInt()) {
            if (p > cdLen - 46 || u32(cd, p) != SIG_CD.toLong()) {
                throw LowSpaceException(LowSpaceFailure.NOT_ZIP, "Corrupt central directory entry")
            }
            val madeBy = cd[p + 5].toInt() and 0xFF
            val flags = u16(cd, p + 8)
            val method = u16(cd, p + 10)
            if ((flags and (FLAG_ENCRYPTED or FLAG_STRONG_ENCRYPT)) != 0) {
                throw LowSpaceException(LowSpaceFailure.ENCRYPTED, "Encrypted ZIP archives are not supported")
            }
            if (method != 0 && method != 8) {
                throw LowSpaceException(LowSpaceFailure.UNSUPPORTED_METHOD, "Unsupported compression method: $method")
            }
            val crc = u32(cd, p + 16)
            var packed = u32(cd, p + 20)
            var raw = u32(cd, p + 24)
            val nameLen = u16(cd, p + 28)
            val extraLen = u16(cd, p + 30)
            val commentLen = u16(cd, p + 32)
            val entryDisk = u16(cd, p + 34)
            val extAttr = u32(cd, p + 38)
            var localOff = u32(cd, p + 42)
            val recordLen = 46 + nameLen + extraLen + commentLen
            if (entryDisk != 0 || recordLen > cdLen - p) {
                throw LowSpaceException(LowSpaceFailure.MULTI_VOLUME, "Unsupported multi-disk or truncated entry")
            }
            val nameBytes = cd.copyOfRange(p + 46, p + 46 + nameLen)
            val extraStart = p + 46 + nameLen
            val parsedExtra = parseExtra(
                data = cd,
                start = extraStart,
                len = extraLen,
                needRaw = raw == SENTINEL_U32,
                needPacked = packed == SENTINEL_U32,
                needLocal = localOff == SENTINEL_U32,
                nameBytes = nameBytes
            )
            if (raw == SENTINEL_U32) raw = parsedExtra.raw
            if (packed == SENTINEL_U32) packed = parsedExtra.packed
            if (localOff == SENTINEL_U32) localOff = parsedExtra.local
            if (raw < 0L || packed < 0L || localOff < 0L) {
                throw LowSpaceException(LowSpaceFailure.NOT_ZIP, "Missing or invalid ZIP64 size/offset")
            }
            if (method == 0 && packed != raw) {
                throw LowSpaceException(LowSpaceFailure.NOT_ZIP, "STORE entry packed and uncompressed sizes differ")
            }

            val rawName = parsedExtra.unicodePath ?: decodeName(nameBytes, (flags and FLAG_UTF8) != 0)
            val unixType = (extAttr ushr 16).toInt() and UNIX_TYPE_MASK
            if (madeBy == 3 && unixType == UNIX_SYMLINK) {
                throw LowSpaceException(LowSpaceFailure.SYMLINK, "Symbolic links inside ZIP are not supported")
            }
            val isDir = rawName.endsWith('/') || rawName.endsWith('\\') ||
                (extAttr and 0x10L) != 0L || (madeBy == 3 && unixType == UNIX_DIR)
            val normalized = sanitizeRelativePath(rawName, isDir)
                ?: throw LowSpaceException(LowSpaceFailure.UNSAFE_PATH, "Unsafe entry path: $rawName")

            if (!isDir && normalized.isNotEmpty()) {
                val key = normalized.lowercase(Locale.ROOT)
                if (!seenFiles.add(key)) {
                    throw LowSpaceException(LowSpaceFailure.DUPLICATE_PATH, "Duplicate entry path: $normalized")
                }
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
                flags = flags,
                crc32 = crc,
                localOffset = localOff,
                dataOffset = dataOffset,
                packedSize = packed,
                uncompressedSize = raw,
                endOffset = endOffset,
                hasDescriptor = hasDesc,
                centralRecord = cd.copyOfRange(p, p + recordLen),
                centralIndex = index
            )
            p += recordLen
        }

        if (p != cdLen) {
            throw LowSpaceException(LowSpaceFailure.NOT_ZIP, "Trailing bytes in central directory")
        }

        val physical = centralEntries.sortedBy { it.localOffset }
        if (verifyLocalHeaders) {
            var expectedLocal = 0L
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
            usesZip64 = usesZip64
        )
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
        val unicodePath: String?
    )

    private fun parseExtra(
        data: ByteArray,
        start: Int,
        len: Int,
        needRaw: Boolean,
        needPacked: Boolean,
        needLocal: Boolean,
        nameBytes: ByteArray
    ): ExtraValues {
        var raw = -1L
        var packed = -1L
        var local = -1L
        var unicodePath: String? = null
        var pos = start
        val end = start + len
        while (pos <= end - 4) {
            val tag = u16(data, pos)
            val fSize = u16(data, pos + 2)
            pos += 4
            if (fSize > end - pos) break
            if (tag == 0x0001) {
                var q = pos
                if (needRaw && q + 8 <= pos + fSize) {
                    raw = u64(data, q); q += 8
                }
                if (needPacked && q + 8 <= pos + fSize) {
                    packed = u64(data, q); q += 8
                }
                if (needLocal && q + 8 <= pos + fSize) {
                    local = u64(data, q)
                }
            } else if (tag == 0x7075 && fSize >= 6 && data[pos].toInt() == 1) {
                val expectedCrc = u32(data, pos + 1)
                val crc = CRC32().apply { update(nameBytes) }.value
                if (crc == expectedCrc) {
                    unicodePath = String(data, pos + 5, fSize - 5, StandardCharsets.UTF_8)
                }
            }
            pos += fSize
        }
        return ExtraValues(raw, packed, local, unicodePath)
    }

    private fun decodeName(bytes: ByteArray, utf8Flag: Boolean): String {
        if (utf8Flag) return String(bytes, StandardCharsets.UTF_8)
        // Best-effort UTF-8 decode if high bytes are valid UTF-8, otherwise ISO-8859-1.
        return try {
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (_: Exception) {
            String(bytes, StandardCharsets.ISO_8859_1)
        }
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
                if (ch.isISOControl() || ch == '\u0000') return null
            }
            if (seg.endsWith(' ') || seg.endsWith('.')) {
                // Allow dotfiles like ".gitignore", reject trailing dot/space except safe names?
                if (seg != "." && seg.trimEnd('.', ' ').isEmpty()) return null
            }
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
