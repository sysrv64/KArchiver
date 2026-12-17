package com.kerneldroid.karchiver.presentation.browser

import com.kerneldroid.karchiver.data.space.SpaceCheckResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeoutOrNull

private const val INITIAL_LIMIT_MS = 30_000L
private const val QUOTE_LIFETIME_MS = 20_000L
private const val POLL_INTERVAL_MS = 1_000L
private const val REFRESH_LIMIT_MS = 3_000L

/**
 * The numeric result is a lease, not a cache. Blocking file or JNI calls can finish
 * long after cancellation. Time out the await, not the call: publish "stale" before
 * waiting for a non-cooperative worker to leave the structured scope. Only this
 * observer publishes, never a worker. Leaving the dialog cancels both.
 */
internal suspend fun observeSpaceCheck(
    inspect: suspend () -> SpaceCheckResult,
    publish: (SpaceCheckResult) -> Unit
) = supervisorScope {
    suspend fun <T> bounded(millis: Long, read: suspend () -> T): T? {
        // This job belongs to the supervisor, outside both timeout scopes.
        val worker = async { read() }
        return try {
            withTimeoutOrNull(millis) { worker.await() }
        } catch (_: CancellationException) {
            // A cancelled parent must not publish even an error for an old folder.
            currentCoroutineContext().ensureActive()
            null
        } finally {
            worker.cancel()
        }
    }

    val stale = SpaceCheckResult.Unavailable(SpaceCheckResult.Reason.STALE)
    try {
        val checked = bounded(INITIAL_LIMIT_MS, inspect)
        currentCoroutineContext().ensureActive()
        if (checked !is SpaceCheckResult.Estimate) {
            publish(checked ?: stale)
            return@supervisorScope
        }
        if (checked.required < 0L || checked.reserve !in 0..checked.required || checked.available < 0L) {
            publish(SpaceCheckResult.Unavailable())
            return@supervisorScope
        }
        publish(checked)
        var last = checked.available
        withTimeoutOrNull(QUOTE_LIFETIME_MS) {
            while (true) {
                delay(POLL_INTERVAL_MS)
                val free = bounded(REFRESH_LIMIT_MS, checked.currentAvailable) ?: break
                currentCoroutineContext().ensureActive()
                if (free < 0L) break
                if (free != last) {
                    publish(SpaceCheckResult.Estimate(
                        checked.required, checked.reserve, free,
                        (checked.required - free).coerceAtLeast(0L), checked.currentAvailable
                    ))
                    last = free
                }
            }
        }
        currentCoroutineContext().ensureActive()
        publish(stale)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        publish(SpaceCheckResult.Unavailable())
    }
}
