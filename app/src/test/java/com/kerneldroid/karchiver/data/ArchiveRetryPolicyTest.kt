package com.kerneldroid.karchiver.data

import java.io.IOException
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ArchiveRetryPolicyTest {
    @Test
    fun wordOperationIsNotACompressionRatio() {
        assertFalse(isNonRetryableArchiveError(IOException("i/o error: Operation not permitted (os error 1)")))
        assertFalse(isNonRetryableArchiveError(IOException("Operation failed: folder not readable")))
    }

    @Test
    fun existingFatalSignalsDoNotStartAnotherBackend() {
        for (message in listOf(
            "limit exceeded: total bytes", "Compression ratio exceeded",
            "entry_ratio_limit", "archive error: invalid archive",
            "Operation cancelled", "Rust extract failed code=2", "wrong password",
            "security violation", "no space left", "CRC mismatch", NATIVE_ENGINE_UNAVAILABLE
        )) assertTrue(message, isNonRetryableArchiveError(IOException(message)))
        assertTrue(isNonRetryableArchiveError(CancellationException()))
        assertTrue(isNonRetryableArchiveError(TransferLengthException(2, 1)))
        assertTrue(isNonRetryableArchiveError(SecurityException("Permission check failed")))
    }
}
