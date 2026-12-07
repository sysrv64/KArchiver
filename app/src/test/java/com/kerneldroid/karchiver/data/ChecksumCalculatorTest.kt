package com.kerneldroid.karchiver.data

import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChecksumCalculatorTest {

    @Test
    fun emptyFileMatchesKnownVectors() = runBlocking {
        val file = Files.createTempFile("karchiver-empty", ".bin").toFile()
        try {
            val result = ChecksumCalculator.compute(file)
            assertEquals(0L, result.bytesRead)
            assertEquals("d41d8cd98f00b204e9800998ecf8427e", result.md5)
            assertEquals("da39a3ee5e6b4b0d3255bfef95601890afd80709", result.sha1)
            assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", result.sha256)
        } finally {
            file.delete()
        }
    }

    @Test
    fun abcMatchesStandardNistVectors() = runBlocking {
        val file = Files.createTempFile("karchiver-abc", ".txt").toFile()
        try {
            file.writeText("abc")
            val result = ChecksumCalculator.compute(file)
            assertEquals(3L, result.bytesRead)
            assertEquals("900150983cd24fb0d6963f7d28e17f72", result.md5)
            assertEquals("a9993e364706816aba3e25717850c26c9cd0d89d", result.sha1)
            assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", result.sha256)
        } finally {
            file.delete()
        }
    }

    @Test
    fun multiChunkStreamReportsProgressAcross256KiBBoundary() = runBlocking {
        val size = ChecksumCalculator.BUFFER_SIZE * 2 + 1234
        val data = ByteArray(size) { (it % 251).toByte() }
        val chunks = AtomicInteger(0)
        var lastRead = 0L
        val result = ChecksumCalculator.compute(
            input = ByteArrayInputStream(data),
            totalBytes = size.toLong()
        ) { read, total ->
            chunks.incrementAndGet()
            lastRead = read
            assertEquals(size.toLong(), total)
        }
        assertEquals(size.toLong(), result.bytesRead)
        assertEquals(size.toLong(), lastRead)
        assertTrue("Expected at least 3 chunks for >512 KiB stream", chunks.get() >= 3)
        assertEquals(32, result.md5.length)
        assertEquals(40, result.sha1.length)
        assertEquals(64, result.sha256.length)
    }

    @Test
    fun cooperativeCancellationStopsHashing() = runBlocking {
        val data = ByteArray(ChecksumCalculator.BUFFER_SIZE * 4)
        var cancelled = false
        val job = launch {
            try {
                ChecksumCalculator.compute(ByteArrayInputStream(data), data.size.toLong()) { _, _ ->
                    this.cancel()
                }
            } catch (_: CancellationException) {
                cancelled = true
            }
        }
        job.join()
        assertTrue(cancelled)
    }

    @Test
    fun matchesHashNormalizesWhitespaceColonsAndCase() {
        val sha256 = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        assertTrue(ChecksumCalculator.matchesHash("  BA78:16BF 8F01 CFEA 4141 40DE 5DAE 2223 B003 61A3 9617 7A9C B410 FF61 F200 15AD  ", sha256))
        assertTrue(ChecksumCalculator.matchesHash(sha256.uppercase(), sha256))
        assertFalse(ChecksumCalculator.matchesHash("0000", sha256))
        assertFalse(ChecksumCalculator.matchesHash("   ", sha256))
        assertFalse(ChecksumCalculator.matchesHash(sha256, ""))
    }
}
