package com.kerneldroid.karchiver.data.archive

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

internal enum class CooperativeAdmission { READY, BUSY, UNAVAILABLE }

internal class CooperativeArchiveBusyException : IllegalStateException("Another archive operation is active")

/**
 * startForegroundService() only queues delivery. Molt must hold an exclusive
 * service-worker reservation before opening a source for writing. The
 * reservation belongs to the operation rather than the service instance: if
 * Android stops the service, the worker can finish its current atomic boundary.
 */
internal object CooperativeForeground {
    private val lock = Any()
    private val waiting = HashMap<Long, CompletableDeferred<CooperativeAdmission>>()
    private val regularWorkers = HashSet<Long>()
    private var directMutationWorkers = 0

    @Volatile
    private var maintenanceActive = false

    val hasExclusiveWork: Boolean get() = maintenanceActive || activeTaskId != null

    @Volatile
    var activeTaskId: Long? = null
        private set

    suspend fun awaitPromotion(id: Long, request: () -> Unit): CooperativeAdmission {
        val reply = CompletableDeferred<CooperativeAdmission>()
        synchronized(lock) {
            check(id !in waiting && id != activeTaskId)
            waiting[id] = reply
        }
        var admission = CooperativeAdmission.UNAVAILABLE
        return try {
            request()
            admission = withTimeoutOrNull(10_000L) { reply.await() } ?: CooperativeAdmission.UNAVAILABLE
            admission
        } finally {
            synchronized(lock) {
                waiting.remove(id, reply)
                // A timeout/cancel may win immediately after acknowledgement.
                // Never leave an unclaimed reservation behind in that case.
                if (admission != CooperativeAdmission.READY && activeTaskId == id) activeTaskId = null
            }
        }
    }

    /** Returns true only for the exact live waiter that took the reservation. */
    fun acknowledge(id: Long, promoted: Boolean, regularWorkPending: Boolean = false): Boolean = synchronized(lock) {
        val reply = waiting.remove(id) ?: return@synchronized false
        val admission = when {
            !promoted -> CooperativeAdmission.UNAVAILABLE
            regularWorkPending || regularWorkers.isNotEmpty() || directMutationWorkers > 0 ||
                hasExclusiveWork -> CooperativeAdmission.BUSY
            else -> CooperativeAdmission.READY
        }
        if (admission == CooperativeAdmission.READY) activeTaskId = id
        val granted = reply.complete(admission) && admission == CooperativeAdmission.READY
        if (!granted && activeTaskId == id) activeTaskId = null
        granted
    }

    /** Pin the real worker lifetime, not merely the task's queue or UI status. */
    fun reserveRegular(id: Long): Boolean = synchronized(lock) {
        !hasExclusiveWork && regularWorkers.add(id)
    }

    fun releaseRegular(id: Long) {
        synchronized(lock) { regularWorkers.remove(id) }
    }

    /** Explicit journal rollback can write the source without a background task. */
    suspend fun <T : Any> withMaintenance(action: suspend () -> T): T? {
        synchronized(lock) {
            if (hasExclusiveWork || regularWorkers.isNotEmpty() || directMutationWorkers > 0) return null
            maintenanceActive = true
        }
        return try {
            action()
        } finally {
            synchronized(lock) { maintenanceActive = false }
        }
    }

    /**
     * File-manager mutations that do not use ArchiveService still participate
     * in Molt admission. Ordinary work may coexist; an in-progress Molt cut
     * or journal maintenance may not. Pin the lease through the entire
     * asynchronous mutation, including cancellation/cleanup.
     */
    suspend fun <T : Any> withDirectMutation(action: suspend () -> T): T? {
        synchronized(lock) {
            if (hasExclusiveWork) return null
            directMutationWorkers++
        }
        return try {
            action()
        } finally {
            synchronized(lock) { directMutationWorkers-- }
        }
    }

    fun release(id: Long) = synchronized(lock) {
        if (activeTaskId == id) activeTaskId = null
    }
}
