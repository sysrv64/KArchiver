package com.kerneldroid.karchiver.data.lowspace

import org.junit.Assert.*
import org.junit.Test

class LowSpaceRarHiddenNoncesTest {
    @Test fun bothNonceWidthsRejectOriginalAndAlreadyGeneratedValues() {
        for (width in listOf(8, 16)) {
            var call = 0
            val pool = LowSpaceRarHiddenNonces(width) { bytes ->
                bytes.fill(when (++call) { 1 -> 1; 2 -> 2; 3 -> 2; else -> 3 }.toByte())
            }
            pool.observe(ByteArray(width + 5) { 1 }, 5)
            assertArrayEquals(ByteArray(width) { 2 }, pool.fresh())
            assertArrayEquals(ByteArray(width) { 3 }, pool.fresh())
            assertEquals(4, call)
        }
    }

    @Test fun persistentRandomCollisionFailsClosedInsteadOfReusingNonce() {
        val pool = LowSpaceRarHiddenNonces(16) { it.fill(42) }
        pool.observe(ByteArray(16) { 42 })
        try {
            pool.fresh()
            fail("reused an observed nonce")
        } catch (e: LowSpaceException) { assertEquals(LowSpaceFailure.IO_ERROR, e.failure) }
    }
}
