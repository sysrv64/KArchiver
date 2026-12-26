package com.kerneldroid.karchiver.data.lowspace

import com.kerneldroid.karchiver.data.RustBridge
import java.util.zip.CRC32

/**
 * Verified RAR Protect! and stored or bounded independently compressed Protect+ recovery services.
 *
 * Each 512-byte protected sector (zero padded at the end) contributes a
 * complemented CRC32 low word and its bytes to one parity row, selected
 * modulo the original recovery-sector count. Regeneration preserves every
 * useful parity row, not a guessed percentage from the source geometry.
 * No user member is rewritten and no recovery metadata is silently dropped.
 */
internal object LowSpaceLegacyRarRecovery {
    const val MAX_PREFIX = 32L * 1024 * 1024
    const val MAX_TRAILER = 2 * 1024 * 1024
    const val MAX_MEMBERS = 256
    private const val HEADER = 54
    private const val SECTOR = 512
    private const val MAX_COMPRESSED_BYTES = 512 * 1024
    private val marker = byteArrayOf(82,97,114,33,26,7,0)
    private val protect = "RRProtect+".toByteArray(Charsets.US_ASCII)
    private val classicProtect = "Protect!".toByteArray(Charsets.US_ASCII)

    data class Profile(
        val offset: Long,
        val rows: Int,
        val header: ByteArray,
        val groups: List<LowSpaceRar5.RecoveryGroup> = emptyList(),
        val endMarker: Boolean = true
    ) {
        val classic: Boolean get() = header.size == 26
        val endBytes: Int get() = if (endMarker) LowSpaceRarFormat.endHeader.size else 0
    }

    private fun unsupported(): Nothing = throw LowSpaceException(
        LowSpaceFailure.UNSUPPORTED_METHOD, "Unsupported legacy RAR recovery record geometry"
    )
    private fun invalid(): Nothing = throw LowSpaceException(
        LowSpaceFailure.BAD_FORMAT, "Invalid legacy RAR recovery record"
    )
    private fun ByteArray.u8(at: Int) = this[at].toInt() and 255
    private fun ByteArray.u16(at: Int) = u8(at) or (u8(at+1) shl 8)
    private fun ByteArray.u32(at: Int): Long =
        u16(at).toLong() or (u16(at+2).toLong() shl 16)
    private fun ByteArray.putWord(at: Int, value: Long, count: Int) {
        repeat(count) { this[at+it] = (value ushr (8*it)).toByte() }
    }

    /** This flag is covered by the immutable main header and by full-prefix
     * transaction evidence. The service itself carries no mutable locator. */
    fun hasMainFlag(source: RandomAccessSource): Boolean {
        if (source.length < LowSpaceRarFormat.PREFIX_SIZE) return false
        val prefix = LowSpaceZipFormat.readBytes(source,0,LowSpaceRarFormat.PREFIX_SIZE.toInt())
        if (!prefix.copyOfRange(0,7).contentEquals(marker) || prefix.u8(9) != 0x73 ||
            prefix.u16(12) != 13 || prefix.u16(10) !in listOf(0x40,0x48)) return false
        return prefix.u16(7) == (CRC32().apply { update(prefix,9,11) }.value.toInt() and 0xffff)
    }

    fun matches(header: ByteArray): Boolean {
        if (header.size < 7 || header.u16(3) != 0xc000) return false
        return when (header.u8(2)) {
            0x7a -> header.size == HEADER && header.u16(26) == 2 &&
                header.copyOfRange(32,42).contentEquals(protect)
            0x78 -> header.size == 26 && header.u8(11) == 20 &&
                header.copyOfRange(18,26).contentEquals(classicProtect)
            else -> false
        }
    }

    private fun sectors(boundary: Long): Int {
        if (boundary !in LowSpaceRarFormat.PREFIX_SIZE..MAX_PREFIX) unsupported()
        return ((boundary + SECTOR - 1) / SECTOR).toInt()
    }

    private fun payloadSize(sectors: Int, rows: Int): Int {
        if (rows <= 0) invalid()
        val count = 2L * sectors + SECTOR.toLong() * rows
        if (count !in 1..(MAX_TRAILER - HEADER - 7).toLong()) unsupported()
        return count.toInt()
    }

    private fun payload(
        source: RandomAccessSource, boundary: Long, rows: Int,
        checkCancelled: () -> Unit
    ): ByteArray {
        val sectors = sectors(boundary)
        val bytes = ByteArray(payloadSize(sectors,rows))
        val crc = CRC32()
        val crcTableBytes = 2 * sectors
        // Batch physical reads, including brokered Android reads, in at most
        // 64 KiB. Never hold the protected packed archive in memory.
        val block = ByteArray(64 * 1024)
        var start = 0L
        var sector = 0
        while (start < boundary) {
            checkCancelled()
            val n = minOf(block.size.toLong(), boundary - start).toInt()
            source.readFully(start, block, 0, n)
            val padded = ((n + SECTOR - 1) / SECTOR) * SECTOR
            block.fill(0, n, padded)
            for (offset in 0 until padded step SECTOR) {
                crc.reset()
                crc.update(block,offset,SECTOR)
                bytes.putWord(2*sector,crc.value xor 0xffffffffL,2)
                val row = crcTableBytes + (sector % rows) * SECTOR
                for (i in 0 until SECTOR) {
                    bytes[row+i] = (bytes[row+i].toInt() xor block[offset+i].toInt()).toByte()
                }
                sector++
            }
            start += n
        }
        block.fill(0)
        checkCancelled()
        check(sector == sectors)
        return bytes
    }

    fun verify(source: RandomAccessSource, offset: Long, data: Long, header: ByteArray): Profile {
        if (!matches(header) || data != offset + header.size) unsupported()
        val classic = header.u8(2) == 0x78
        val method = if (classic) 0x30 else header.u8(25)
        if (!classic && (header.u8(15) !in 0..3 || header.u8(24) != 29 ||
                method !in 0x30..0x35 || header.u32(28) != 0L || header.u32(50) != 0L)) unsupported()
        val sectors = sectors(offset)
        val rowCount = if (classic) header.u16(12).toLong() else header.u32(42)
        val rows = rowCount.takeIf { it in 1..Int.MAX_VALUE.toLong() }?.toInt() ?: invalid()
        val length = payloadSize(sectors,rows)
        val declaredSectors = if (classic) header.u32(14) else header.u32(46)
        val packed = header.u32(7)
        if (declaredSectors != sectors.toLong() || (!classic && header.u32(11) != length.toLong()) ||
            packed > source.length-data) invalid()
        val compressed = method != 0x30
        if (compressed) {
            if (!RustBridge.isLoaded() || packed !in 1L..MAX_COMPRESSED_BYTES.toLong() ||
                length > MAX_COMPRESSED_BYTES) unsupported()
            LowSpaceZipJournal.requireTrailerMemory(2*maxOf(packed.toInt(),length),fresh=false)
        } else {
            if (packed != length.toLong()) invalid()
            LowSpaceZipJournal.requireTrailerMemory(header.size+length+7,fresh=true)
        }
        val expected = payload(source,offset,rows,{})
        if (compressed) {
            // Protect+ compression is an independent legacy member stream.
            // Frame it only in memory as an ordinary regular file with the
            // checksum of the independently generated expected parity. This
            // also rejects a corrupt stream whose RR-specific CRC is stale.
            val bytes = ByteArray(packed.toInt())
            var at = 0
            while (at < bytes.size) {
                val take = minOf(64 * 1024,bytes.size-at)
                source.readFully(data+at,bytes,at,take)
                at += take
            }
            val frame = header.copyOf(34)
            frame[2] = 0x74
            frame.putWord(3,0x8000,2)
            frame.putWord(5,frame.size.toLong(),2)
            frame[15] = 2
            frame.putWord(16,CRC32().apply { update(expected) }.value,4)
            frame.putWord(28,32,4)
            frame.putWord(0,CRC32().apply { update(frame,2,frame.size-2) }.value,2)
            val decoded = RustBridge.lowspaceDecodeRar4(frame + bytes,length,byteArrayOf())
                ?: throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED,"Legacy RAR recovery decompression failed")
            if (!decoded.contentEquals(expected)) throw LowSpaceException(
                LowSpaceFailure.VERIFY_FAILED,"Legacy RAR recovery data differs from its protected sectors")
        } else {
            val scratch = ByteArray(minOf(64 * 1024, length))
            var at = 0
            while (at < length) {
                val take = minOf(scratch.size,length-at)
                source.readFully(data+at,scratch,0,take)
                // Some historical writers use a different service checksum.
                // Exact parity plus every sector CRC is a stronger validation
                // than accepting that standalone checksum field.
                for (i in 0 until take) if (scratch[i] != expected[at+i]) {
                    throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "Legacy RAR recovery data differs from its protected sectors")
                }
                at += take
            }
        }
        return Profile(offset,rows,header)
    }

    fun retainedRows(profile: Profile, boundary: Long): Int =
        minOf(profile.rows,sectors(boundary))

    private fun residualSize(profile: Profile, boundary: Long): Long =
        boundary + profile.header.size + payloadSize(sectors(boundary),retainedRows(profile,boundary)) + profile.endBytes

    fun plan(profile: Profile, entries: List<StoredMember>, emptyBoundary: Long, archiveSize: Long): Profile {
        if (entries.isEmpty()) return profile
        // The initial compressed RR can be smaller than its new stored
        // equivalent. Group only complete adjacent members until every cut
        // monotonically reclaims bytes, rather than expanding the archive.
        data class Boundary(val count: Int, val size: Long)
        val stack = ArrayList<Boundary>()
        stack += Boundary(0,residualSize(profile,emptyBoundary))
        for (i in 1..entries.size) {
            val size = if (i == entries.size) archiveSize else residualSize(profile,entries[i].memberStartOffset)
            if (size <= stack.first().size) {
                if (i == entries.size) unsupported()
                continue
            }
            while (stack.size > 1 && stack.last().size >= size) stack.removeAt(stack.lastIndex)
            stack += Boundary(i,size)
        }
        val groups = stack.zipWithNext { before,after ->
            if (after.count-before.count > MoltBatchWindow.MAX_FILES) unsupported()
            LowSpaceRar5.RecoveryGroup(before.count,after.count,after.size-before.size)
        }
        return profile.copy(groups=groups)
    }

    fun trailer(source: RandomAccessSource, boundary: Long, profile: Profile, checkCancelled: () -> Unit): ByteArray {
        val rows = retainedRows(profile,boundary)
        val size = payloadSize(sectors(boundary),rows)
        LowSpaceZipJournal.requireTrailerMemory(profile.header.size+size+profile.endBytes,fresh=true)
        val parity = payload(source,boundary,rows,checkCancelled)
        val block = profile.header.clone()
        block.putWord(7,parity.size.toLong(),4)
        if (profile.classic) {
            block.putWord(12,rows.toLong(),2)
            block.putWord(14,sectors(boundary).toLong(),4)
        } else {
            // Stored recovery rows are lossless, straightforward to verify
            // and avoid a second codec during every shrinking transaction.
            block[25] = 0x30
            block.putWord(11,parity.size.toLong(),4)
            block.putWord(16,CRC32().apply { update(parity) }.value,4)
            block.putWord(42,rows.toLong(),4)
            block.putWord(46,sectors(boundary).toLong(),8)
        }
        block.putWord(0,CRC32().apply { update(block,2,block.size-2) }.value,2)
        checkCancelled()
        return if (profile.endMarker) block + parity + LowSpaceRarFormat.endHeader else block + parity
    }

    /** Original writer metadata stays identical except for fields derived
     * solely from the changed protection geometry and payload. */
    fun sameServiceMetadata(original: Profile, retained: Profile): Boolean {
        if (original.classic != retained.classic || original.endMarker != retained.endMarker) return false
        if (!retained.classic && retained.header.u8(25) != 0x30) return false
        val mutableFields = if (original.classic) (0..1).toSet() + (7..10) + (12..17)
            else (0..1).toSet() + (7..14) + (16..19) + 25 + (42..53)
        return original.header.indices.all { it in mutableFields || original.header[it] == retained.header[it] }
    }
}
