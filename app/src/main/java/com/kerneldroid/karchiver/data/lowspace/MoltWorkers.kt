package com.kerneldroid.karchiver.data.lowspace

import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Workers may only read or stage private outputs. Never queue one task per archive member. */
internal object MoltWorkers {
    private val pool by lazy {
        Executors.newFixedThreadPool(4) { task ->
            Thread(task, "Molt worker").apply { isDaemon = true }
        }
    }

    fun <T> forEach(items: List<T>, workers: Int, action: (T) -> Unit) {
        val count = minOf(items.size, workers.coerceIn(1, 4))
        if (count <= 1) return items.forEach(action)
        val next = AtomicInteger()
        val failure = AtomicReference<Throwable>()
        val jobs = ArrayList<CompletableFuture<Void>>(count)
        try {
            repeat(count) {
                jobs += CompletableFuture.runAsync({
                    try {
                        while (failure.get() == null) {
                            val index = next.getAndIncrement()
                            if (index >= items.size) break
                            action(items[index])
                        }
                    } catch (error: Throwable) {
                        failure.compareAndSet(null, error)
                    }
                }, pool)
            }
        } finally {
            // Even on submission failure, no reader may outlive the password or source.
            jobs.forEach { it.join() }
        }
        failure.get()?.let { throw it }
    }
}
