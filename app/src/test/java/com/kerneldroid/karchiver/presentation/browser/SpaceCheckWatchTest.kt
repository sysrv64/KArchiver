package com.kerneldroid.karchiver.presentation.browser

import com.kerneldroid.karchiver.data.space.SpaceCheckResult
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SpaceCheckWatchTest {
    private val seen = mutableListOf<SpaceCheckResult>()
    private val stale = SpaceCheckResult.Unavailable(SpaceCheckResult.Reason.STALE)
    private fun quote(refresh: suspend () -> Long? = { 100L }) =
        SpaceCheckResult.Estimate(80L, 20L, 100L, 0L, refresh)

    @Test fun suspendedInitialInspectionExposesRetryBeforeNativeCodeReturns() = runTest {
        val gate = CompletableDeferred<Unit>()
        val work = launch {
            observeSpaceCheck({ withContext(NonCancellable) { gate.await(); quote() } }, seen::add)
        }
        advanceTimeBy(29_999)
        assertTrue(seen.isEmpty())
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(stale), seen)
        assertFalse(work.isCompleted)
        gate.complete(Unit)
        work.join()
        assertEquals(listOf(stale), seen)
    }

    @Test fun stalledRefreshWithdrawsNumbersBeforeItReturnsAndDiscardsLateValue() = runTest {
        val gate = CompletableDeferred<Long>()
        val initial = quote { withContext(NonCancellable) { gate.await() } }
        val work = launch { observeSpaceCheck({ initial }, seen::add) }
        advanceTimeBy(3_999)
        assertEquals(listOf(initial), seen)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(initial, stale), seen)
        gate.complete(0L)
        work.join()
        assertEquals(listOf(initial, stale), seen)
    }

    @Test fun absoluteLeaseDoesNotDriftWithSlowRefreshes() = runTest {
        var calls = 0
        val initial = quote { calls++; delay(1_200L); 100L }
        val work = launch { observeSpaceCheck({ initial }, seen::add) }
        advanceTimeBy(19_999)
        assertEquals(listOf(initial), seen)
        advanceTimeBy(1)
        runCurrent()
        work.join()
        assertEquals(listOf(initial, stale), seen)
        assertEquals(9, calls)
        assertEquals(20_000, testScheduler.currentTime)
    }

    @Test fun quoteLifetimeStartsAfterInspectionRatherThanWhenDialogOpens() = runTest {
        val initial = quote()
        observeSpaceCheck({ delay(22_000); initial }, seen::add)
        assertEquals(listOf(initial, stale), seen)
        assertEquals(42_000, testScheduler.currentTime)
    }

    @Test fun abandoningScreenDoesNotPublishFailureOrLateResponse() = runTest {
        val gate = CompletableDeferred<Unit>()
        val work = launch {
            observeSpaceCheck({ withContext(NonCancellable) { gate.await(); quote() } }, seen::add)
        }
        runCurrent()
        work.cancel()
        advanceTimeBy(60_000)
        gate.complete(Unit)
        work.join()
        assertTrue(seen.isEmpty())
        assertTrue(work.isCancelled)
    }

    @Test fun noInvalidCapacityCanReachTheFormatter() = runTest {
        val initial = quote { -1L }
        observeSpaceCheck({ initial }, seen::add)
        assertEquals(listOf(initial, stale), seen)
        for (invalid in listOf(
            SpaceCheckResult.Estimate(80L, 81L, 1L, 79L) { 1L },
            SpaceCheckResult.Estimate(80L, 20L, -1L, 81L) { 1L }
        )) {
            seen.clear()
            observeSpaceCheck({ invalid }, seen::add)
            assertEquals(listOf(SpaceCheckResult.Unavailable()), seen)
        }
    }

    @Test fun freeSpaceAndShortfallChangeAtomicallyButNotOnIdenticalRefresh() = runTest {
        val values = listOf(0L, 0L, 80L, 150L, null).iterator()
        observeSpaceCheck({ quote { values.next() } }, seen::add)
        assertEquals(listOf(100L to 0L, 0L to 80L, 80L to 0L, 150L to 0L),
            seen.filterIsInstance<SpaceCheckResult.Estimate>().map { it.available to it.shortfall })
        assertEquals(stale, seen.last())
    }

    @Test fun readerFailureIsUnavailableAndDoesNotTerminateTheScreen() = runTest {
        val initial = quote { throw IOException("test reader stopped") }
        observeSpaceCheck({ initial }, seen::add)
        assertEquals(listOf(initial, SpaceCheckResult.Unavailable()), seen)
    }

    @Test fun cancelledReaderDoesNotLeaveAnInfiniteSpinner() = runTest {
        observeSpaceCheck({ throw CancellationException("reader stopped") }, seen::add)
        assertEquals(listOf(stale), seen)
    }
}
