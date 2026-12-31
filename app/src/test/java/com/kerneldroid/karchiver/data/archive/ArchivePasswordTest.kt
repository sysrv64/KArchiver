package com.kerneldroid.karchiver.data.archive

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ArchivePasswordTest {
    @Test fun closingOriginalInvalidatesNewReadsButDoesNotRaceActiveSnapshot() = runBlocking {
        val owner = checkNotNull(ArchivePassword.fromInput("synthetic 🔐"))
        val duplicate = owner.duplicate()
        val started = CompletableDeferred<CharArray>()
        val job = launch {
            owner.withChars {
                started.complete(checkNotNull(it))
                awaitCancellation()
            }
        }
        val snapshot = started.await()
        owner.close()
        assertTrue(runCatching { owner.copyChars() }.exceptionOrNull() is IllegalStateException)
        assertArrayEquals("synthetic 🔐".toCharArray(), snapshot)
        job.cancelAndJoin()
        assertTrue(snapshot.all { it == '\u0000' })
        duplicate.withChars { assertArrayEquals("synthetic 🔐".toCharArray(), it) }
        duplicate.close()
        assertTrue(runCatching { duplicate.copyChars() }.isFailure)
    }

    @Test fun snapshotIsErasedOnExceptionAndSuccess() = runBlocking {
        val owner = checkNotNull(ArchivePassword.fromInput("fixture"))
        lateinit var captured: CharArray
        try {
            owner.withChars { captured = checkNotNull(it) }
            assertTrue(captured.all { it == '\u0000' })
            val failure = runCatching {
                owner.withChars {
                    captured = checkNotNull(it)
                    error("synthetic failure")
                }
            }.exceptionOrNull()
            assertTrue(failure is IllegalStateException)
            assertTrue(captured.all { it == '\u0000' })
        } finally {
            owner.close()
        }
    }

    @Test fun secretIsRedactedAndCopiesAreIndependent() {
        val input = "fixture-never-print".toCharArray()
        val owner = checkNotNull(ArchivePassword.copyOf(input))
        try {
            assertFalse(owner.toString().contains("fixture"))
            input.fill('x')
            val snapshot = owner.copyChars()
            assertArrayEquals("fixture-never-print".toCharArray(), snapshot)
            snapshot.fill('z')
            val second = owner.copyChars()
            assertArrayEquals("fixture-never-print".toCharArray(), second)
            second.fill('\u0000')
        } finally {
            owner.close()
            owner.close()
        }
    }

    @Test fun noCredentialIsRepresentedByNull() = runBlocking {
        assertNull(ArchivePassword.fromInput(""))
        assertNull(ArchivePassword.copyOf(CharArray(0)))
        val owner: ArchivePassword? = null
        owner.withChars { assertNull(it) }
    }
}
