package com.kerneldroid.karchiver.data

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.CancellationException

private const val STAGED_INPUT_BUFFER_SIZE = 64 * 1024

internal class TransferLengthException(expected: Long, actual: Long) :
    IOException("Incomplete transfer: expected $expected bytes, received $actual")

internal fun checkIncomingTransferActive(isCancelled: () -> Boolean) {
    if (isCancelled()) throw CancellationException("Cancelled")
}

/** The provider may return a pipe with no length, or a document with a known length. */
internal fun transferStream(
    input: InputStream,
    output: OutputStream,
    isCancelled: () -> Boolean,
    expectedBytes: Long? = null,
    buffer: ByteArray = ByteArray(STAGED_INPUT_BUFFER_SIZE),
    maxBytes: Long = Long.MAX_VALUE,
    onBytesCopied: (Long) -> Unit = {}
): Long {
    require(buffer.isNotEmpty() && maxBytes >= 0L)
    if (expectedBytes != null && expectedBytes > maxBytes) throw IOException("Insufficient staging space")
    var total = 0L
    while (true) {
        checkIncomingTransferActive(isCancelled)
        val n = input.read(buffer)
        checkIncomingTransferActive(isCancelled)
        if (n < 0) break
        if (n == 0) throw IOException("Input stream made no progress")
        if (n > maxBytes - total) throw IOException("Insufficient staging space")
        val next = total + n
        if (expectedBytes != null && next > expectedBytes) throw TransferLengthException(expectedBytes, next)
        output.write(buffer, 0, n)
        total = next
        onBytesCopied(n.toLong())
    }
    if (expectedBytes != null && total != expectedBytes) throw TransferLengthException(expectedBytes, total)
    return total
}
