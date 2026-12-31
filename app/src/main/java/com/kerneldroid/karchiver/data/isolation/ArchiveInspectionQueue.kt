package com.kerneldroid.karchiver.data.isolation

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock

/** One active parser, at most one cancellable waiter. Further requests fail closed. */
internal class ArchiveInspectionQueue {
    private val operation = Mutex()
    private val permits = Semaphore(ArchiveInspectionPolicy.MAX_INFLIGHT_REQUESTS)

    suspend fun <T> withRequest(block: suspend () -> T): T {
        if (!permits.tryAcquire()) throw IsolatedInspectionException(ArchiveInspectionStatus.BUSY)
        try {
            return operation.withLock { block() }
        } finally {
            permits.release()
        }
    }
}
