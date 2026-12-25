package com.kerneldroid.karchiver.data.archive

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CooperativeForegroundTest {
    @Test fun workWaitsForItsOwnSuccessfulPromotion() = runBlocking {
        var ran = false
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            if (CooperativeForeground.awaitPromotion(501) {}) ran = true
        }
        val second = async(start = CoroutineStart.UNDISPATCHED) {
            CooperativeForeground.awaitPromotion(502) {}
        }
        assertFalse(ran)
        assertFalse(CooperativeForeground.acknowledge(502, false))
        assertFalse(second.await())
        assertFalse(first.isCompleted)
        assertFalse(CooperativeForeground.acknowledge(502, true))
        assertTrue(CooperativeForeground.acknowledge(501, true))
        first.await()
        assertTrue(ran)
        assertFalse(CooperativeForeground.acknowledge(501, true))
    }

    @Test fun noRegistrationSurvivesFailedOrCancelledStart() = runBlocking {
        val rejected = runCatching {
            CooperativeForeground.awaitPromotion(510) { throw SecurityException("not allowed") }
        }
        assertTrue(rejected.exceptionOrNull() is SecurityException)
        assertFalse(CooperativeForeground.acknowledge(510, true))

        val cancelled = async(start = CoroutineStart.UNDISPATCHED) {
            CooperativeForeground.awaitPromotion(511) {}
        }
        cancelled.cancelAndJoin()
        assertFalse(CooperativeForeground.acknowledge(511, true))
    }
}
