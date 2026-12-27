package com.kerneldroid.karchiver.data.search

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first

/** A pause is cooperative: at most the already admitted file evaluations finish. */
enum class DeepSearchPhase { RUNNING, PAUSED }

internal class SearchRoundGate(
    private val now: () -> Long = System::nanoTime,
    private val roundNanos: Long = 10_000_000_000L,
) {
    private val lock = Any()
    private val mutablePhase = MutableStateFlow(DeepSearchPhase.RUNNING)
    val phase: StateFlow<DeepSearchPhase> = mutablePhase
    private var roundStarted = now()

    fun pause() = synchronized(lock) {
        mutablePhase.value = DeepSearchPhase.PAUSED
    }

    fun resume() = synchronized(lock) {
        roundStarted = now()
        mutablePhase.value = DeepSearchPhase.RUNNING
    }

    /** Never wait for the user while holding a file descriptor or decoder permit. */
    suspend fun checkpoint() {
        while (true) {
            currentCoroutineContext().ensureActive()
            val allowed = synchronized(lock) {
                if (mutablePhase.value == DeepSearchPhase.RUNNING && now() - roundStarted >= roundNanos) {
                    mutablePhase.value = DeepSearchPhase.PAUSED
                }
                mutablePhase.value != DeepSearchPhase.PAUSED
            }
            if (allowed) return
            phase.first { it != DeepSearchPhase.PAUSED }
        }
    }
}
