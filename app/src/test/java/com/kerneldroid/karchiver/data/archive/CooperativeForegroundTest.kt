package com.kerneldroid.karchiver.data.archive

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CooperativeForegroundTest {
    @Test fun workWaitsForItsOwnSuccessfulPromotion() = runBlocking {
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            CooperativeForeground.awaitPromotion(501) {}
        }
        val second = async(start = CoroutineStart.UNDISPATCHED) {
            CooperativeForeground.awaitPromotion(502) {}
        }
        try {
            assertFalse(CooperativeForeground.acknowledge(502, false))
            assertEquals(CooperativeAdmission.UNAVAILABLE, second.await())
            assertFalse(first.isCompleted)
            assertFalse(CooperativeForeground.acknowledge(502, true))
            assertTrue(CooperativeForeground.acknowledge(501, true))
            assertEquals(CooperativeAdmission.READY, first.await())
            assertEquals(501L, CooperativeForeground.activeTaskId)
            assertFalse(CooperativeForeground.acknowledge(501, true))
        } finally {
            CooperativeForeground.release(501)
        }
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
        assertNull(CooperativeForeground.activeTaskId)
    }

    @Test fun regularWorkPendingPreventsMoltReservation() = runBlocking {
        val work = async(start = CoroutineStart.UNDISPATCHED) {
            CooperativeForeground.awaitPromotion(520) {}
        }
        assertFalse(CooperativeForeground.acknowledge(520, promoted = true, regularWorkPending = true))
        assertEquals(CooperativeAdmission.BUSY, work.await())
        assertNull(CooperativeForeground.activeTaskId)
    }

    @Test fun onlyTheOwningWorkerReleasesItsReservation() = runBlocking {
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            CooperativeForeground.awaitPromotion(530) {}
        }
        val second = async(start = CoroutineStart.UNDISPATCHED) {
            CooperativeForeground.awaitPromotion(531) {}
        }
        try {
            assertTrue(CooperativeForeground.acknowledge(530, true))
            assertEquals(CooperativeAdmission.READY, first.await())
            CooperativeForeground.release(531)
            assertEquals(530L, CooperativeForeground.activeTaskId)
            assertFalse(CooperativeForeground.reserveRegular(532))
            assertFalse(CooperativeForeground.acknowledge(531, true))
            assertEquals(CooperativeAdmission.BUSY, second.await())
        } finally {
            CooperativeForeground.release(530)
        }
        assertNull(CooperativeForeground.activeTaskId)
    }

    @Test fun regularWorkerOutlivingServiceQueueStillBlocksMolt() = runBlocking {
        assertTrue(CooperativeForeground.reserveRegular(550))
        try {
            val request = async(start = CoroutineStart.UNDISPATCHED) {
                CooperativeForeground.awaitPromotion(551) {}
            }
            assertFalse(CooperativeForeground.acknowledge(551, promoted = true, regularWorkPending = false))
            assertEquals(CooperativeAdmission.BUSY, request.await())
        } finally {
            CooperativeForeground.releaseRegular(550)
        }

        val subsequent = async(start = CoroutineStart.UNDISPATCHED) {
            CooperativeForeground.awaitPromotion(552) {}
        }
        try {
            assertTrue(CooperativeForeground.acknowledge(552, promoted = true))
            assertEquals(CooperativeAdmission.READY, subsequent.await())
        } finally {
            CooperativeForeground.release(552)
        }
    }

    @Test fun rollbackRefusesActiveWorkAndDoesNotEnterItsMutationBlock() = runBlocking {
        assertTrue(CooperativeForeground.reserveRegular(560))
        try {
            assertNull(CooperativeForeground.withMaintenance<Unit> { error("Must not enter rollback") })
            assertFalse(CooperativeForeground.hasExclusiveWork)
        } finally {
            CooperativeForeground.releaseRegular(560)
        }
    }

    @Test fun rollbackBlocksWorkersAndAlwaysReleasesOnCancellation() = runBlocking {
        val stop = CompletableDeferred<Unit>()
        val rollback = async(start = CoroutineStart.UNDISPATCHED) {
            CooperativeForeground.withMaintenance { stop.await() }
        }
        try {
            assertTrue(CooperativeForeground.hasExclusiveWork)
            assertFalse(CooperativeForeground.reserveRegular(561))
            val molt = async(start = CoroutineStart.UNDISPATCHED) {
                CooperativeForeground.awaitPromotion(562) {}
            }
            assertFalse(CooperativeForeground.acknowledge(562, true))
            assertEquals(CooperativeAdmission.BUSY, molt.await())
        } finally {
            rollback.cancelAndJoin()
        }
        assertFalse(CooperativeForeground.hasExclusiveWork)
        try {
            assertTrue(CooperativeForeground.reserveRegular(561))
        } finally {
            CooperativeForeground.releaseRegular(561)
        }
    }

    @Test fun directMutationCoexistsWithRegularWorkersButBlocksMoltAndRecovery() = runBlocking {
        val stop = CompletableDeferred<Unit>()
        val direct = async(start = CoroutineStart.UNDISPATCHED) {
            CooperativeForeground.withDirectMutation { stop.await() }
        }
        assertTrue(CooperativeForeground.reserveRegular(570))
        try {
            val melt = async(start = CoroutineStart.UNDISPATCHED) {
                CooperativeForeground.awaitPromotion(571) {}
            }
            assertFalse(CooperativeForeground.acknowledge(571, true))
            assertEquals(CooperativeAdmission.BUSY, melt.await())
            assertNull(CooperativeForeground.withMaintenance<Unit> { error("Concurrent rollback") })
        } finally {
            CooperativeForeground.releaseRegular(570)
        }
        try {
            // The direct worker alone must still prevent admission.
            val next = async(start = CoroutineStart.UNDISPATCHED) {
                CooperativeForeground.awaitPromotion(572) {}
            }
            assertFalse(CooperativeForeground.acknowledge(572, true))
            assertEquals(CooperativeAdmission.BUSY, next.await())
        } finally {
            direct.cancelAndJoin()
        }
        assertEquals(Unit, CooperativeForeground.withMaintenance { Unit })
    }

    @Test fun activeMoltNeverEntersManualMutationAndExceptionReleasesItsLease() = runBlocking {
        val active = async(start = CoroutineStart.UNDISPATCHED) {
            CooperativeForeground.awaitPromotion(573) {}
        }
        assertTrue(CooperativeForeground.acknowledge(573, true))
        assertEquals(CooperativeAdmission.READY, active.await())
        try {
            assertNull(CooperativeForeground.withDirectMutation<Unit> { error("Concurrent source rename") })
        } finally {
            CooperativeForeground.release(573)
        }
        assertTrue(runCatching {
            CooperativeForeground.withDirectMutation<Unit> { throw IllegalStateException("failed") }
        }.isFailure)
        assertEquals(Unit, CooperativeForeground.withMaintenance { Unit })
    }

    @Test fun exceptionAfterReservationReleasesEvenBeforeAwait() = runBlocking {
        val attempt = runCatching {
            CooperativeForeground.awaitPromotion(563) {
                check(CooperativeForeground.acknowledge(563, true))
                throw IllegalStateException("request did not return")
            }
        }
        assertTrue(attempt.exceptionOrNull() is IllegalStateException)
        assertFalse(CooperativeForeground.hasExclusiveWork)
        assertNull(CooperativeForeground.activeTaskId)
    }

    @Test fun cancellationAfterAcknowledgementButBeforeResumptionDoesNotLeakReservation() = runBlocking {
        val work = async(start = CoroutineStart.UNDISPATCHED) {
            CooperativeForeground.awaitPromotion(540) {}
        }
        assertTrue(CooperativeForeground.acknowledge(540, true))
        assertEquals(540L, CooperativeForeground.activeTaskId)
        work.cancelAndJoin()
        assertNull(CooperativeForeground.activeTaskId)
    }
}
