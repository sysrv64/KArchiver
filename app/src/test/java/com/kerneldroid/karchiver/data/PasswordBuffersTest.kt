package com.kerneldroid.karchiver.data

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class PasswordBuffersTest {
    @Test fun utf8PreservesLegacyEncodingAndWipesOnlyOwnedBytes() {
        val input = "é雪🔐\u0000\uD800x"
        val borrowed = input.toCharArray()
        lateinit var observed: ByteArray
        withWipedPasswordChars(borrowed) {
            assertArrayEquals(input.toByteArray(Charsets.UTF_8), it)
            observed = it
        }
        assertTrue(observed.all { it == 0.toByte() })
        assertArrayEquals(input.toCharArray(), borrowed)
    }

    @Test fun wipesEncodedBufferEvenWhenNativeCallFails() {
        lateinit var observed: ByteArray
        val failure = runCatching {
            withWipedPasswordSource("not-selected", charArrayOf('x')) {
                assertArrayEquals(byteArrayOf('x'.code.toByte()), it)
                observed = it
                error("synthetic failure")
            }
        }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertArrayEquals(byteArrayOf(0), observed)
    }

    @Test fun mutableSourceIsPreferredEvenWhenEmpty() {
        withWipedPasswordSource("fallback", CharArray(0)) { assertEquals(0, it.size) }
    }

    @Test fun legacyPathWipesTemporaryCharsOnCancellation() = runBlocking {
        val started = CompletableDeferred<CharArray>()
        val job = launch {
            withBorrowedPassword("fixture", null) {
                started.complete(checkNotNull(it))
                awaitCancellation()
            }
        }
        val captured = started.await()
        assertArrayEquals("fixture".toCharArray(), captured)
        job.cancelAndJoin()
        assertTrue(captured.all { it == '\u0000' })
    }

    @Test fun borrowedMutablePathDoesNotEraseCallersBuffer() = runBlocking {
        val chars = "fixture".toCharArray()
        withBorrowedPassword("unused", chars) { assertSame(chars, it) }
        assertArrayEquals("fixture".toCharArray(), chars)
    }
}
