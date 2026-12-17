package com.kerneldroid.karchiver.data

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.FileAlreadyExistsException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive

internal const val COPY_BUFFER_SIZE = 64 * 1024

internal class TransferLengthException(expected: Long, actual: Long) :
    IOException("Incomplete transfer: expected $expected bytes, received $actual")

/** Never turn a stop signal or a data conflict into a retry via a different storage backend. */
internal fun Throwable.rethrowIfTransferAborted() {
    if (this is CancellationException || this is FileAlreadyExistsException ||
        this is TransferSourceChangedException || this is TransferLengthException
    ) throw this
}

internal suspend fun transferCancellation(external: () -> Boolean = { false }): () -> Boolean {
    val caller = currentCoroutineContext()
    return { !caller.isActive || external() }
}

/** The provider may return a pipe with no length, or a document with a known length. */
internal fun transferStream(
    input: InputStream,
    output: OutputStream,
    isCancelled: () -> Boolean,
    expectedBytes: Long? = null,
    buffer: ByteArray = ByteArray(COPY_BUFFER_SIZE),
    maxBytes: Long = Long.MAX_VALUE,
    onBytesCopied: (Long) -> Unit = {}
): Long {
    require(buffer.isNotEmpty() && maxBytes >= 0L)
    if (expectedBytes != null && expectedBytes > maxBytes) throw IOException("Insufficient staging space")
    var total = 0L
    while (true) {
        checkTransferActive(isCancelled)
        val n = input.read(buffer)
        checkTransferActive(isCancelled)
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
