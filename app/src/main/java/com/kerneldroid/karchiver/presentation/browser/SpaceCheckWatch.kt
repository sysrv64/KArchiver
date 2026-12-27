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
) = observeSpaceLease(
    inspect = {
        val checked = inspect()
        if (checked is SpaceCheckResult.Estimate &&
            (checked.required < 0L || checked.reserve !in 0..checked.required || checked.available < 0L)
        ) SpaceCheckResult.Unavailable() else checked
    },
    publish = publish,
    stale = SpaceCheckResult.Unavailable(SpaceCheckResult.Reason.STALE),
    unavailable = SpaceCheckResult.Unavailable(),
    refreshable = { it is SpaceCheckResult.Estimate },
    refresh = {
        val checked = it as SpaceCheckResult.Estimate
        val free = checked.currentAvailable()
        if (free == null || free < 0L) null
        else if (free == checked.available) checked
        else SpaceCheckResult.Estimate(checked.required, checked.reserve, free,
            (checked.required - free).coerceAtLeast(0L), checked.currentAvailable)
    },
)

internal suspend fun observeBrowserOrdinarySpace(
    inspect: suspend () -> BrowserOrdinarySpaceResult,
    publish: (BrowserOrdinarySpaceResult) -> Unit
) = observeSpaceLease(
    inspect = {
        val first = inspect()
        // Android may settle the source timestamp on its first read. Retry only
        // a stale proof, once within the same deadline, and recheck every stamp.
        if (first == BrowserOrdinarySpaceResult.Stale) inspect() else first
    },
    publish = publish,
    stale = BrowserOrdinarySpaceResult.Stale,
    unavailable = BrowserOrdinarySpaceResult.Unavailable,
    refreshable = { it is BrowserOrdinarySpaceResult.Estimate },
    refresh = {
        val checked = it as BrowserOrdinarySpaceResult.Estimate
        val fresh = checked.refresh()
        fresh?.let { quote -> checked.copy(quote = quote) }
    },
)

private suspend fun <T : Any> observeSpaceLease(
    inspect: suspend () -> T,
    publish: (T) -> Unit,
    stale: T,
    unavailable: T,
    refreshable: (T) -> Boolean,
    refresh: suspend (T) -> T?,
) = supervisorScope {
    suspend fun <R> bounded(millis: Long, read: suspend () -> R): R? {
        // This job belongs to the supervisor, outside both timeout scopes.
        val worker = async { read() }
        return try {
            withTimeoutOrNull(millis) { worker.await() }
        } catch (_: CancellationException) {
            currentCoroutineContext().ensureActive()
            null
        } finally {
            worker.cancel()
        }
    }

    try {
        val initial = bounded(INITIAL_LIMIT_MS, inspect)
        currentCoroutineContext().ensureActive()
        if (initial == null) {
            publish(stale)
            return@supervisorScope
        }
        publish(initial)
        if (!refreshable(initial)) return@supervisorScope
        var value: T = initial
        withTimeoutOrNull(QUOTE_LIFETIME_MS) {
            while (true) {
                delay(POLL_INTERVAL_MS)
                val previous = value
                val updated = bounded(REFRESH_LIMIT_MS) { refresh(previous) } ?: break
                currentCoroutineContext().ensureActive()
                if (updated != previous) {
                    publish(updated)
                    value = updated
                }
            }
        }
        currentCoroutineContext().ensureActive()
        publish(stale)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        publish(unavailable)
    } catch (_: LinkageError) {
        currentCoroutineContext().ensureActive()
        publish(unavailable)
    }
}
