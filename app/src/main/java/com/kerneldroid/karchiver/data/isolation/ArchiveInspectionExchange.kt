package com.kerneldroid.karchiver.data.isolation

import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One binding and one response. Binder notifications never own a descriptor
 * or SharedMemory mapping after returning; only a private response is retained.
 */
internal class ArchiveInspectionExchange<T : Any> {
    private val connection = CompletableDeferred<T>()
    private val response = CompletableDeferred<ByteArray>()
    private val closed = AtomicBoolean(false)
    private val accepted = AtomicBoolean(false)

    fun connected(endpoint: T) {
        if (!closed.get()) connection.complete(endpoint)
    }

    suspend fun awaitConnection(): T = connection.await()

    fun unavailable() = fail(ArchiveInspectionStatus.UNAVAILABLE)

    fun interrupted() = fail(ArchiveInspectionStatus.INTERRUPTED)

    private fun fail(status: ArchiveInspectionStatus) {
        if (closed.get()) return
        val error = IsolatedInspectionException(status)
        connection.completeExceptionally(error)
        response.completeExceptionally(error)
    }

    /** Claim only the first reply; the caller remains responsible for closing every received handle. */
    fun claimReply(): Boolean =
        !closed.get() && accepted.compareAndSet(false, true) && !response.isCompleted

    fun reply(bytes: ByteArray) {
        if (!closed.get()) response.complete(bytes)
    }

    fun replyFailed(error: IsolatedInspectionException) {
        if (!closed.get()) response.completeExceptionally(error)
    }

    suspend fun awaitReply(): ByteArray = response.await()

    fun close() {
        if (closed.compareAndSet(false, true)) {
            connection.cancel()
            response.cancel()
        }
    }
}
