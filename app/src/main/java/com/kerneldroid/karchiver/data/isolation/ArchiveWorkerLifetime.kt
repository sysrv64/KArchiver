package com.kerneldroid.karchiver.data.isolation

/**
 * One fixed lifetime from the first service binding, independent of requests.
 * A worker can admit one operation and publish at most one result.
 * All transitions are process-local and monotonic.
 */
internal class ArchiveWorkerLifetime(private val timeoutMs: Long = ArchiveInspectionPolicy.TIMEOUT_MS) {
    private enum class State { NEW, BOUND, RUNNING, RESPONDED, RETIRED }

    private var state = State.NEW
    private var startedAt = 0L

    init {
        require(timeoutMs > 0)
    }

    /** True only for the initial bind, which must arm the independent watchdog. */
    @Synchronized
    fun bind(now: Long): Boolean {
        if (state != State.NEW) return false
        startedAt = now
        state = State.BOUND
        return true
    }

    @Synchronized
    fun admit(now: Long): Boolean {
        if (state != State.BOUND || expired(now)) return false
        state = State.RUNNING
        return true
    }

    @Synchronized
    fun canRun(now: Long): Boolean = state == State.RUNNING && !expired(now)

    @Synchronized
    fun claimResponse(now: Long): Boolean {
        if (!canRun(now)) return false
        state = State.RESPONDED
        return true
    }

    @Synchronized
    fun retire() {
        state = State.RETIRED
    }

    private fun expired(now: Long): Boolean {
        if (now >= startedAt && now - startedAt < timeoutMs) return false
        state = State.RETIRED
        return true
    }
}
