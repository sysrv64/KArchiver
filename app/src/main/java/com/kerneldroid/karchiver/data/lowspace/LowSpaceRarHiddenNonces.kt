package com.kerneldroid.karchiver.data.lowspace

import java.security.SecureRandom

/** Public salt/IV values only, scoped to the parsed hidden archive. Never
 * give a newly constructed end header a nonce already observed in its
 * encrypted metadata or payload descriptors. No password/key is retained. */
internal class LowSpaceRarHiddenNonces(private val width: Int,
    private val random: (ByteArray) -> Unit = SecureRandom().let { it::nextBytes }) {
    init { require(width == 8 || width == 16) }
    private data class Nonce(val low: Long, val high: Long)
    private val seen = HashSet<Nonce>()
    private fun value(bytes: ByteArray, offset: Int): Nonce {
        require(offset >= 0 && offset <= bytes.size - width)
        var low = 0L
        var high = 0L
        repeat(8) { low = low or ((bytes[offset + it].toLong() and 255L) shl (it * 8)) }
        if (width == 16) repeat(8) { high = high or ((bytes[offset + 8 + it].toLong() and 255L) shl (it * 8)) }
        return Nonce(low, high)
    }
    fun observe(bytes: ByteArray, offset: Int = 0) { seen.add(value(bytes, offset)) }
    fun fresh(): ByteArray {
        val nonce = ByteArray(width)
        repeat(32) {
            random(nonce)
            if (seen.add(value(nonce, 0))) return nonce
        }
        throw LowSpaceException(LowSpaceFailure.IO_ERROR, "Could not generate a distinct encrypted RAR end-header nonce")
    }
}
