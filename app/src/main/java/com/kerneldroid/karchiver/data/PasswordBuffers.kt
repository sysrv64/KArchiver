package com.kerneldroid.karchiver.data

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction

/**
 * A short-lived UTF-8 buffer for JNI. The supplied CharArray is borrowed;
 * its owner is responsible for clearing it after all operations finish.
 */
internal inline fun <T> withWipedPasswordChars(password: CharArray?, block: (ByteArray) -> T): T {
    if (password == null || password.isEmpty()) return block(ByteArray(0))

    val encoder = Charsets.UTF_8.newEncoder()
        .onMalformedInput(CodingErrorAction.REPLACE)
        .onUnmappableCharacter(CodingErrorAction.REPLACE)
    // UTF-8 needs at most three bytes per UTF-16 code unit (including pairs).
    // Prepare the full buffer ourselves so the encoder needn't grow/copy it.
    val scratch = ByteArray(Math.multiplyExact(password.size, 3))
    try {
        val output = ByteBuffer.wrap(scratch)
        val encoded = encoder.encode(CharBuffer.wrap(password), output, true)
        check(encoded.isUnderflow) { "Password encoding failed" }
        check(encoder.flush(output).isUnderflow) { "Password encoding failed" }
        val exact = scratch.copyOf(output.position())
        scratch.fill(0)
        try {
            return block(exact)
        } finally {
            exact.fill(0)
        }
    } finally {
        scratch.fill(0)
    }
}

/** Legacy String boundary: no new immutable String is created below this point. */
internal inline fun <T> withWipedPassword(password: String, block: (ByteArray) -> T): T {
    val chars = password.toCharArray()
    try {
        return withWipedPasswordChars(chars, block)
    } finally {
        chars.fill('\u0000')
    }
}

internal inline fun <T> withWipedPasswordSource(
    password: String?,
    passwordChars: CharArray?,
    block: (ByteArray) -> T
): T =
    if (passwordChars != null) withWipedPasswordChars(passwordChars, block)
    else withWipedPassword(password.orEmpty(), block)

/**
 * Accept legacy callers without retaining the input String in an archive
 * operation. A supplied mutable buffer is borrowed; only locally created
 * buffers are wiped here, after the suspend call has completed.
 */
internal suspend fun <T> withBorrowedPassword(
    password: String?,
    passwordChars: CharArray?,
    block: suspend (CharArray?) -> T
): T {
    if (passwordChars != null) return block(passwordChars)
    val owned = password?.takeIf { it.isNotEmpty() }?.toCharArray()
    try {
        return block(owned)
    } finally {
        owned?.fill('\u0000')
    }
}
