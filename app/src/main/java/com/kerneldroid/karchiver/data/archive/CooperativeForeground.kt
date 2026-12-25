package com.kerneldroid.karchiver.data.archive

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/** startForegroundService() only queues delivery. Do not let Molt open a source for
 * writing until ArchiveService has actually entered the foreground for this exact task. */
internal object CooperativeForeground {
    private val waiting = ConcurrentHashMap<Long, CompletableDeferred<Boolean>>()

    suspend fun awaitPromotion(id: Long, request: () -> Unit): Boolean {
        val reply = CompletableDeferred<Boolean>()
        check(waiting.putIfAbsent(id, reply) == null)
        return try {
            request()
            withTimeoutOrNull(10_000L) { reply.await() } == true
        } finally {
            waiting.remove(id, reply)
        }
    }

    /** Returns true only once, for a live waiter whose promotion succeeded. */
    fun acknowledge(id: Long, promoted: Boolean): Boolean =
        waiting.remove(id)?.complete(promoted) == true && promoted
}
