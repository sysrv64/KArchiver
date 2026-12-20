package com.kerneldroid.karchiver.data

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferStreamTest {
    @Test
    fun readsUnknownSizePipeAndKnownZeroByteFile() {
        val data = ByteArray(123_456) { it.toByte() }
        val output = ByteArrayOutputStream()
        var progress = 0L
        assertEquals(data.size.toLong(), transferStream(data.inputStream(), output, { false }) { progress += it })
        assertEquals(data.size.toLong(), progress)
        assertArrayEquals(data, output.toByteArray())
        assertEquals(0L, transferStream(ByteArray(0).inputStream(), output, { false }, 0L))
    }

    @Test
    fun shortAndLongStreamsCannotReportSuccessAgainstKnownDocumentSize() {
        for (size in listOf(5L, 7L)) {
            val result = runCatching {
                transferStream("sample".byteInputStream(), ByteArrayOutputStream(), { false }, size)
            }
            assertTrue(result.exceptionOrNull() is TransferLengthException)
        }
    }

    @Test
    fun stopsAfterReadIfCancelArrivedWhileWaitingForTheProvider() {
        var cancelled = false
        val input = object : ByteArrayInputStream(ByteArray(24)) {
            override fun read(b: ByteArray, offset: Int, length: Int): Int {
                cancelled = true
                return super.read(b, offset, length)
            }
        }
        val output = ByteArrayOutputStream()
        val result = runCatching { transferStream(input, output, { cancelled }) }
        assertTrue(result.exceptionOrNull() is CancellationException)
        assertEquals(0, output.size())
    }

    @Test
    fun zeroProgressProviderCannotCauseAnInfiniteLoop() {
        var calls = 0
        val input = object : InputStream() {
            override fun read(): Int = -1
            override fun read(b: ByteArray, off: Int, len: Int): Int = if (++calls == 1) 0 else -1
        }
        val result = runCatching { transferStream(input, ByteArrayOutputStream(), { false }) }
        assertTrue(result.exceptionOrNull() is IOException)
        assertEquals(1, calls)
    }
}
