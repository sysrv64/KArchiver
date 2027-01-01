package com.kerneldroid.karchiver.data.isolation

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * One parser admission, at most one waiter. Releasing a caller's mutex or requesting
 * cancellation does not prove that a remote native parser has actually stopped.
 */
internal class ArchiveInspectionQueue(private val retirementGraceMs: Long = 1_500L) {
    private val operation = Mutex()
    private val permits = Semaphore(ArchiveInspectionPolicy.MAX_INFLIGHT_REQUESTS)

    // Read and written only while the operation mutex is held. The retained callback
    // observes Binder death; it must not retain archive data, credentials or a request.
    private var retiring: (suspend () -> Unit)? = null

    internal class Turn {
        internal var retirement: (suspend () -> Unit)? = null
            private set

        /** Register exactly one linked worker before dispatching any archive descriptor. */
        fun track(awaitDeath: suspend () -> Unit) {
            check(retirement == null)
            retirement = awaitDeath
        }
    }

    init {
        require(retirementGraceMs > 0)
    }

    suspend fun <T> withRequest(block: suspend (Turn) -> T): T {
        if (!permits.tryAcquire()) throw IsolatedInspectionException(ArchiveInspectionStatus.BUSY)
        try {
            return operation.withLock {
                retiring?.let { awaitDeath ->
                    val retired = withTimeoutOrNull(retirementGraceMs) {
                        awaitDeath()
                        true
                    }
                    // Neither a short timeout nor external cancellation clears the fence.
                    if (retired != true) throw IsolatedInspectionException(ArchiveInspectionStatus.BUSY)
                    retiring = null
                }
                val turn = Turn()
                try {
                    block(turn)
                } finally {
                    retiring = turn.retirement
                }
            }
        } finally {
            permits.release()
        }
    }
}
