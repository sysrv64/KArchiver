package com.kerneldroid.karchiver.data

import java.util.concurrent.CancellationException

/** For optional cleanup and metadata only. Never consume cancellation or VM errors. */
internal inline fun bestEffort(operation: () -> Unit) {
    try {
        operation()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        // Failure of optional work must not replace the primary result.
    }
}
