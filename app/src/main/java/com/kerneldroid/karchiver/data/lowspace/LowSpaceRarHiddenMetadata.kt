package com.kerneldroid.karchiver.data.lowspace

import com.kerneldroid.karchiver.data.RustBridge
import java.nio.ByteBuffer
import java.util.zip.CRC32

/** Authenticate only recognized archive-level encrypted CMT records. A
 * temporary regular-file header allows the existing exact native member
 * decoder to verify the original encrypted packed stream, including its
 * CRC/MAC and optional password verifier. The source never receives this
 * synthetic header or the decrypted comment text. */
internal object LowSpaceRarHiddenMetadata {
    private const val MAX_COMMENT = 64 * 1024
    private val cmt = byteArrayOf(67, 77, 84)
    private fun invalid(): Nothing = throw LowSpaceException(LowSpaceFailure.BAD_FORMAT, "Invalid encrypted RAR archive comment")
    private fun unsupported(): Nothing = throw LowSpaceException(LowSpaceFailure.UNSUPPORTED_ENCRYPTION,
        "Unsupported encrypted RAR archive comment framing")
    private fun ByteArray.u8(i: Int) = this[i].toInt() and 255
    private fun ByteArray.u16(i: Int) = u8(i) or (u8(i + 1) shl 8)
    private fun ByteArray.u32(i: Int) = u16(i).toLong() or (u16(i + 2).toLong() shl 16)

    private class Cursor(val bytes: ByteArray, var at: Int = 0) {
        fun byte(): Int {
            if (at >= bytes.size) invalid()
            return bytes[at++].toInt() and 255
        }
        fun number(): Long {
            var v = 0L
            for (shift in 0..56 step 7) {
                val b = byte()
                v = v or ((b and 127).toLong() shl shift)
                if (b < 128) return v
            }
            if (byte() == 0) return v
            invalid()
        }
        fun take(n: Long): ByteArray {
            if (n < 0L || n > bytes.size - at) invalid()
            return bytes.copyOfRange(at, at + n.toInt()).also { at += n.toInt() }
        }
        fun end() = at == bytes.size
    }

    internal class EncryptedComment(private val syntheticHeader: ByteArray, val packed: Long,
                                    private val size: Int, val cycles: Int, private val legacy: Boolean, val nonce: ByteArray? = null) {
        fun verify(ciphertext: ByteArray, password: ByteArray?) {
            if (ciphertext.size.toLong() != packed) invalid()
            if (password == null || password.isEmpty()) {
                throw LowSpaceException(LowSpaceFailure.PASSWORD_REQUIRED, "Encrypted RAR archive comment requires a password")
            }
            val framed = syntheticHeader + ciphertext
            try {
                val plain = if (legacy) RustBridge.lowspaceDecodeRar4(framed, size, password)
                    else RustBridge.lowspaceDecodeRar5(framed, size, password)
                if (plain == null || plain.size != size) {
                    plain?.fill(0)
                    throw LowSpaceException(LowSpaceFailure.WRONG_PASSWORD, "Encrypted RAR archive comment verification failed")
                }
                try {
                    // Stock encrypted CMT stores a NUL-terminated UTF-8
                    // comment in a block-aligned declared size. The checked
                    // bytes after the terminator can be random encryption
                    // padding; the existing native CRC/MAC verifies them all.
                    val nul = plain.indexOf(0)
                    val textEnd = if (nul < 0) plain.size else nul
                    if (plain.size - textEnd > 16) invalid()
                    val chars = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(plain, 0, textEnd))
                    if (chars.hasArray()) chars.array().fill('\u0000')
                } catch (_: java.nio.charset.CharacterCodingException) {
                    invalid()
                } finally {
                    plain.fill(0)
                }
            } finally {
                framed.fill(0)
                syntheticHeader.fill(0)
            }
        }
    }

    data class Rar5Service(val isComment: Boolean, val encrypted: EncryptedComment?)

    /** Preserve ordinary RARS/plain CMT handling in LowSpaceRar5. The only
     * independently accepted encrypted service is the canonical stored CMT
     * with one version-zero salted AES/password-check extra field. */
    fun rar5(header: ByteArray, packed: Long): Rar5Service {
        val h = Cursor(header, 4)
        h.number() // bounded header-size vint already CRC-checked by caller
        val typeAt = h.at
        if (h.number() != 3L) invalid()
        val singleType = h.at == typeAt + 1
        val flags = h.number()
        val extra = if (flags and 1L != 0L) h.number() else 0L
        val dataSize = if (flags and 2L != 0L) h.number() else 0L
        if (dataSize != packed) invalid()
        if (h.number() != 4L) return Rar5Service(false, null) // normal parser remains strict
        val size = h.number()
        val attrs = h.number()
        h.take(4) // data CRC or CRC MAC checked by native decoder
        val compression = h.number()
        val host = h.number()
        if (!h.take(h.number()).contentEquals(cmt)) return Rar5Service(false, null)
        if (extra != header.size - h.at.toLong()) invalid()
        if (extra == 0L) return Rar5Service(true, null)
        val field = Cursor(h.take(h.number()))
        if (field.number() != 1L) return Rar5Service(true, null) // plain canonical supplementary service field
        if (!singleType || flags != 3L || attrs != 0L || compression != 0L || host !in 0L..1L ||
            size !in 1L..MAX_COMMENT.toLong() || packed != ((size + 15) and -16L) || !h.end() ||
            field.number() != 0L || field.number() !in listOf(1L, 3L)) unsupported()
        val cycles = field.byte()
        if (cycles > 20) unsupported()
        val saltAndIv = field.take(32)
        val verifier = field.take(12)
        if (verifier.take(8).all { it == 0.toByte() } || !field.end()) unsupported()
        val synthetic = header.clone()
        synthetic[typeAt] = 2 // same-width FILE_HEAD, not a real source mutation
        val crc = CRC32().apply { update(synthetic, 4, synthetic.size - 4) }.value
        repeat(4) { synthetic[it] = (crc ushr (8 * it)).toByte() }
        return Rar5Service(true, EncryptedComment(synthetic, packed, size.toInt(), cycles, false, saltAndIv.copyOfRange(16, 32)))
    }

    /** Stock RAR 6.24 -ma4 -hp uses NEWSUB CMT, salted legacy AES,
     * and may compress the comment even when ordinary files are stored. */
    fun rar4(header: ByteArray): EncryptedComment {
        if (header.size != 43 || header.u8(2) != 0x7a || header.u16(3) != 0x8404 ||
            header.u16(5) != header.size || header.u8(15) !in 0..3 ||
            header.u8(24) != 29 || header.u8(25) !in 0x30..0x35 ||
            header.u16(26) != 3 || header.u32(28) != 0L ||
            !header.copyOfRange(32, 35).contentEquals(cmt)) unsupported()
        val packed = header.u32(7)
        val size = header.u32(11)
        if (size !in 1L..MAX_COMMENT.toLong() || packed !in 16L..(MAX_COMMENT + 16).toLong() || packed % 16 != 0L ||
            header.u8(25) == 0x30 && packed != ((size + 15) and -16L)) unsupported()
        val synthetic = header.clone()
        synthetic[2] = 0x74 // FILE_HEAD, same exact codec flags/salt/checksum
        synthetic[15] = 2 // ordinary DOS file attributes, not a service record
        synthetic[28] = 0x20
        val crc = CRC32().apply { update(synthetic, 2, synthetic.size - 2) }.value.toInt()
        synthetic[0] = crc.toByte()
        synthetic[1] = (crc ushr 8).toByte()
        return EncryptedComment(synthetic, packed, size.toInt(), 18, true)
    }
}
