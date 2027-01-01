package com.kerneldroid.karchiver.data.isolation

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import org.junit.Assert.*
import org.junit.Test

class ArchiveInspectionExchangeTest {
    @Test
    fun firstConnectionAndReplyWinWithoutHoldingResources() = runBlocking {
        val exchange = ArchiveInspectionExchange<String>()
        exchange.connected("worker")
        exchange.connected("later")
        assertEquals("worker", exchange.awaitConnection())
        assertTrue(exchange.claimReply())
        assertFalse(exchange.claimReply())
        val data = byteArrayOf(1, 2, 3)
        exchange.reply(data)
        exchange.interrupted()
        assertArrayEquals(data, exchange.awaitReply())
        exchange.close()
        exchange.close()
        assertFalse(exchange.claimReply())
    }

    @Test
    fun unavailableBeforeConnectionIsTypedAndCannotBeReconnected() = runBlocking {
        val exchange = ArchiveInspectionExchange<String>()
        exchange.unavailable()
        exchange.connected("late")
        assertEquals(ArchiveInspectionStatus.UNAVAILABLE,
            (runCatching { exchange.awaitConnection() }.exceptionOrNull() as IsolatedInspectionException).status)
        assertFalse(exchange.claimReply())
        exchange.close()
    }

    @Test
    fun interruptedAfterBindingButBeforeReplyIsTyped() = runBlocking {
        val exchange = ArchiveInspectionExchange<String>()
        exchange.connected("worker")
        assertEquals("worker", exchange.awaitConnection())
        exchange.interrupted()
        assertFalse(exchange.claimReply())
        assertEquals(ArchiveInspectionStatus.INTERRUPTED,
            (runCatching { exchange.awaitReply() }.exceptionOrNull() as IsolatedInspectionException).status)
        exchange.close()
    }

    @Test
    fun cancelledAwaitDoesNotRetainOrAcceptLateReply() = runBlocking {
        supervisorScope {
            val exchange = ArchiveInspectionExchange<String>()
            exchange.connected("worker")
            val waiter = async(start = CoroutineStart.UNDISPATCHED) {
                try { exchange.awaitReply() } finally { exchange.close() }
            }
            waiter.cancelAndJoin()
            assertFalse(exchange.claimReply())
            exchange.reply(byteArrayOf(1))
            assertTrue(runCatching { exchange.awaitReply() }.exceptionOrNull() is CancellationException)
        }
    }

    @Test
    fun typedNativePasswordFailureIsPreserved() = runBlocking {
        val exchange = ArchiveInspectionExchange<String>()
        exchange.connected("worker")
        assertTrue(exchange.claimReply())
        exchange.replyFailed(IsolatedInspectionException(ArchiveInspectionStatus.WRONG_PASSWORD))
        assertEquals(ArchiveInspectionStatus.WRONG_PASSWORD,
            (runCatching { exchange.awaitReply() }.exceptionOrNull() as IsolatedInspectionException).status)
        exchange.close()
    }

    @Test
    fun clientStatusesCannotBeAcceptedFromNativeResult() {
        for (status in listOf(ArchiveInspectionStatus.BUSY, ArchiveInspectionStatus.TIMEOUT,
            ArchiveInspectionStatus.UNAVAILABLE, ArchiveInspectionStatus.INTERRUPTED)) {
            assertNull(ArchiveInspectionStatus.fromCode(status.code))
        }
    }

    @Test
    fun closingUnconsumedOrLatePrivateSnapshotsClearsTheirBytes() = runBlocking {
        val exchange = ArchiveInspectionExchange<String>()
        assertTrue(exchange.claimReply())
        val queued = byteArrayOf(3, 4, 5)
        exchange.reply(queued)
        exchange.close()
        assertArrayEquals(ByteArray(3), queued)

        val late = byteArrayOf(5, 6)
        exchange.reply(late)
        assertArrayEquals(ByteArray(2), late)
    }

    @Test
    fun interruptedCopyIsNotDeliveredAndDoesNotLeaveItsSnapshot() = runBlocking {
        val exchange = ArchiveInspectionExchange<String>()
        assertTrue(exchange.claimReply())
        exchange.interrupted()
        val bytes = byteArrayOf(1, 2)
        exchange.reply(bytes)
        assertArrayEquals(ByteArray(2), bytes)
        val error = runCatching { exchange.awaitReply() }.exceptionOrNull()
        assertEquals(ArchiveInspectionStatus.INTERRUPTED, (error as IsolatedInspectionException).status)
        exchange.close()
    }

    @Test
    fun cancellationAfterSendBeforeReceiverResumesClearsBytes() = runBlocking {
        val exchange = ArchiveInspectionExchange<String>()
        val waiter = async(start = CoroutineStart.UNDISPATCHED) { exchange.awaitReply() }
        assertTrue(exchange.claimReply())
        val bytes = byteArrayOf(9, 8)
        exchange.reply(bytes)
        // Same runBlocking event loop: send scheduled the suspended receiver, but
        // it cannot execute until this coroutine yields.
        waiter.cancelAndJoin()
        assertArrayEquals(ByteArray(2), bytes)
        exchange.close()
    }

    @Test
    fun onlyPublishedRawMemberEscapesWiping() {
        val raw = byteArrayOf(1, 2, 3)
        val returned = ArchiveInspectionSnapshot().use { copy -> copy.releaseResult(copy.own(raw)) }
        assertSame(raw, returned)
        assertArrayEquals(byteArrayOf(1, 2, 3), returned)

        val report = byteArrayOf(65, 66)
        val text = ArchiveInspectionSnapshot().use { copy ->
            copy.releaseResult(copy.own(report).decodeToString())
        }
        assertEquals("AB", text)
        assertArrayEquals(ByteArray(2), report)

        val abandoned = byteArrayOf(1, 2)
        assertThrows(IsolatedInspectionException::class.java) {
            ArchiveInspectionSnapshot().use { copy ->
                copy.own(abandoned)
                throw IsolatedInspectionException(ArchiveInspectionStatus.INVALID)
            }
        }
        assertArrayEquals(ByteArray(2), abandoned)
    }

    @Test
    fun nextParserDoesNotStartUntilPriorWorkerDeathIsObserved() = runBlocking {
        val queue = ArchiveInspectionQueue()
        val death = CompletableDeferred<Unit>()
        queue.withRequest { turn -> turn.track { death.await() } }
        var started = false
        val next = async(start = CoroutineStart.UNDISPATCHED) {
            queue.withRequest { started = true }
        }
        assertFalse(started)
        death.complete(Unit)
        next.await()
        assertTrue(started)
    }

    @Test
    fun cancelledCallerAndCancelledSuccessorCannotClearRetirement() = runBlocking {
        val queue = ArchiveInspectionQueue()
        val death = CompletableDeferred<Unit>()
        val hold = CompletableDeferred<Unit>()
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            queue.withRequest { turn -> turn.track { death.await() }; hold.await() }
        }
        first.cancelAndJoin()
        val waiting = async(start = CoroutineStart.UNDISPATCHED) {
            queue.withRequest { fail("Cancelled waiter started another worker") }
        }
        waiting.cancelAndJoin()
        var started = false
        val retry = async(start = CoroutineStart.UNDISPATCHED) {
            queue.withRequest { started = true }
        }
        assertFalse(started)
        death.complete(Unit)
        retry.await()
        assertTrue(started)
    }

    @Test
    fun boundedRetirementWaitReturnsBusyWithoutForgettingTheWorker() = runBlocking {
        val queue = ArchiveInspectionQueue(retirementGraceMs = 20)
        val death = CompletableDeferred<Unit>()
        queue.withRequest { turn -> turn.track { death.await() } }
        repeat(2) {
            val error = runCatching { queue.withRequest { fail("Previous worker still lives") } }.exceptionOrNull()
            assertEquals(ArchiveInspectionStatus.BUSY, (error as IsolatedInspectionException).status)
        }
        death.complete(Unit)
        assertEquals("ok", queue.withRequest { "ok" })
    }

    @Test
    fun retiringWorkerCannotReleaseAnInProgressParentCopy() = runBlocking {
        val queue = ArchiveInspectionQueue()
        val exchange = ArchiveInspectionExchange<String>()
        val death = CompletableDeferred<Unit>()
        val copy = exchange.copyFence
        queue.withRequest { turn ->
            turn.track { death.await(); copy.awaitDrain() }
            assertTrue(exchange.claimReply())
        }
        exchange.close()
        death.complete(Unit)
        assertFalse(exchange.claimReply())
        var started = false
        val next = async(start = CoroutineStart.UNDISPATCHED) {
            queue.withRequest { started = true }
        }
        assertFalse(started)
        copy.finishCopy()
        next.await()
        assertTrue(started)

        val neverClaimed = ArchiveInspectionExchange<String>()
        neverClaimed.close()
        neverClaimed.copyFence.awaitDrain()
        assertFalse(neverClaimed.claimReply())
    }
}
