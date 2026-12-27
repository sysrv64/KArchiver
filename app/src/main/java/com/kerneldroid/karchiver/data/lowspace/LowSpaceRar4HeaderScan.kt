package com.kerneldroid.karchiver.data.lowspace

import com.kerneldroid.karchiver.data.RustBridge
import java.io.Closeable
import java.io.InputStream
import java.util.concurrent.atomic.AtomicReference

/** Scoped metadata transfer from the native RAR4 header scanner. Exact raw
 * header ciphertext and its corresponding CRC-checked plaintext travel in
 * the same bounded record, not two independent reads of a mutable source. */
internal class LowSpaceRar4HeaderScan private constructor(private val bytes: ByteArray) : Closeable {
    private var position = 9
    private var consumed = 0
    val count = word(1, 4).toInt()
    val misses = word(5, 4).toInt()
    data class Record(val physical: Long, val raw: ByteArray, val plain: ByteArray)

    private fun word(at: Int, width: Int): Long {
        if (at < 0 || at > bytes.size - width) invalid()
        var result = 0L
        repeat(width) { result = result or ((bytes[at + it].toLong() and 255L) shl (8 * it)) }
        return result
    }
    fun exhausted() = consumed == count && position == bytes.size

    fun next(): Record? {
        if (consumed == count) {
            if (position != bytes.size) invalid()
            return null
        }
        val physical = word(position, 8)
        val disk = word(position + 8, 4)
        val plain = word(position + 12, 4)
        position += 16
        if (physical < 20L || plain !in 7L..65535L || disk != 8L + ((plain + 15L) and -16L) ||
            disk + plain > bytes.size - position) invalid()
        val raw = bytes.copyOfRange(position, position + disk.toInt())
        position += disk.toInt()
        val header = bytes.copyOfRange(position, position + plain.toInt())
        position += plain.toInt()
        consumed++
        if (consumed == count && position != bytes.size) {
            header.fill(0)
            invalid()
        }
        return Record(physical, raw, header)
    }

    override fun close() { bytes.fill(0) }

    companion object {
        private fun invalid(): Nothing = throw LowSpaceException(LowSpaceFailure.BAD_FORMAT, "Invalid RAR4 encrypted header scan")

        fun open(source: RandomAccessSource, password: ByteArray, metadataBudget: Long,
                 checkCancelled: () -> Unit): LowSpaceRar4HeaderScan {
            val length = source.length
            var at = 0L
            val failure = AtomicReference<Exception>()
            val input = object : InputStream() {
                override fun read(): Int {
                    val one = ByteArray(1)
                    return if (read(one, 0, 1) == 1) one[0].toInt() and 255 else -1
                }
                override fun reset() { at = 0L }
                override fun skip(n: Long): Long {
                    val count = n.coerceIn(0L, length - at)
                    at += count
                    return count
                }
                override fun read(buffer: ByteArray, offset: Int, len: Int): Int {
                    if (len == 0) return 0
                    if (at >= length) return -1
                    return try {
                        checkCancelled()
                        val count = minOf(len.toLong(), length - at).toInt()
                        source.readFully(at, buffer, offset, count)
                        at += count
                        count
                    } catch (e: Exception) {
                        failure.compareAndSet(null, e)
                        -1
                    }
                }
            }
            val result = RustBridge.lowspaceScanRar4Headers(input, length, metadataBudget.toInt(), password)
            try {
                failure.get()?.let { throw it }
                checkCancelled()
                when (result?.firstOrNull()?.toInt()) {
                    0 -> Unit
                    1 -> throw LowSpaceException(LowSpaceFailure.WRONG_PASSWORD, "Wrong password or damaged encrypted RAR4 header")
                    2 -> throw LowSpaceException(LowSpaceFailure.UNSUPPORTED_ENCRYPTION, "RAR4 encrypted header work exceeds its bounded budget or framing")
                    3 -> throw LowSpaceException(LowSpaceFailure.IO_ERROR, "Truncated or unavailable encrypted RAR4 metadata")
                    else -> invalid()
                }
                if (result.size < 9 || result.size.toLong() > 2L * metadataBudget + 16L * 2048 + 9L) invalid()
                val transfer = LowSpaceRar4HeaderScan(result)
                if (transfer.count !in 1..2048 || transfer.misses !in 1..transfer.count) invalid()
                return transfer
            } catch (e: Throwable) {
                result?.fill(0)
                throw e
            }
        }
    }
}
