package com.kerneldroid.karchiver.data.isolation

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import java.util.concurrent.atomic.AtomicBoolean

/** One binding, one receiver. Never retain a descriptor or live mapping. */
internal class ArchiveInspectionExchange<T : Any> {
    private val connection = CompletableDeferred<T>()
    // A deferred can keep a successful byte array even if cancellation wins at
    // the dispatch boundary. Channel's undelivered hook also covers that race.
    private val response = Channel<ByteArray>(1, onUndeliveredElement = { it.fill(0) })
    private val closed = AtomicBoolean(false)
    val copyFence = ArchiveInspectionCopyFence()
    private val terminal = AtomicBoolean(false)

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
        replyFailed(error)
    }

    /** A true result must be paired with finishCopy after all callback resources are closed. */
    fun claimReply(): Boolean {
        if (!copyFence.begin()) return false
        if (closed.get() || terminal.get()) {
            copyFence.finishCopy()
            return false
        }
        return true
    }

    /** Consume ownership even if timeout, disconnect, or cancellation won. */
    fun reply(bytes: ByteArray) {
        if (closed.get() || !copyFence.copying || !terminal.compareAndSet(false, true) ||
            response.trySend(bytes).isFailure
        ) {
            // trySend does not invoke onUndeliveredElement on failure.
            bytes.fill(0)
        }
    }

    fun replyFailed(error: IsolatedInspectionException) {
        if (terminal.compareAndSet(false, true)) response.close(error)
    }

    suspend fun awaitReply(): ByteArray = response.receive()

    fun close() {
        if (closed.compareAndSet(false, true)) {
            copyFence.closeAdmission()
            connection.cancel()
            response.cancel()
        }
    }
}

/**
 * Only the first authentic callback may copy a result. Cancellation shuts the
 * gate to late calls but does not pretend that a callback already copying has
 * released its mapping. This fence retains no bytes, binder, or descriptor.
 */
internal class ArchiveInspectionCopyFence {
    private val claimed = AtomicBoolean(false)
    private val drained = CompletableDeferred<Unit>()

    val copying: Boolean get() = claimed.get() && !drained.isCompleted

    fun begin(): Boolean = claimed.compareAndSet(false, true)

    fun closeAdmission() {
        if (begin()) finishCopy()
    }

    fun finishCopy() {
        drained.complete(Unit)
    }

    suspend fun awaitDrain() = drained.await()
}

/**
 * Own the private copy across dispatch back to the original coroutine. Structured
 * concurrency joins the decoding block before cleanup. Only a successfully returned
 * raw member transfers ownership; copied reports and abandoned results are cleared.
 */
internal class ArchiveInspectionSnapshot : AutoCloseable {
    private var owned: ByteArray? = null

    fun own(bytes: ByteArray): ByteArray {
        check(owned == null)
        owned = bytes
        return bytes
    }

    fun <T : Any> releaseResult(value: T): T {
        if (value === owned) owned = null
        return value
    }

    override fun close() {
        owned?.fill(0)
        owned = null
    }
}
