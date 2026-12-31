package com.kerneldroid.karchiver.data.isolation

import kotlinx.coroutines.CancellationException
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
}
