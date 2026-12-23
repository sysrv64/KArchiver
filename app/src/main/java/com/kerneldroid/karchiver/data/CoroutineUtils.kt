package com.kerneldroid.karchiver.data

import kotlinx.coroutines.CancellationException

/**
 * Like [runCatching], but preserves structured coroutine cancellation by rethrowing [CancellationException].
 */
inline fun <T> runCatchingCancellable(block: () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Result.failure(e)
    }
