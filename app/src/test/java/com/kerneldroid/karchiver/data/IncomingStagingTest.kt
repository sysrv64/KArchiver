package com.kerneldroid.karchiver.data

import java.io.File
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class IncomingStagingTest {
    @get:Rule val temp = TemporaryFolder()
    private val resolver = IncomingUriResolver

    @Test
    fun cacheNamesKeepUnicodeCodePointsAndExtensions() {
        val name = resolver.sanitizeIncomingFileName("📂界".repeat(120) + ".tar.gz")
        assertTrue(name.endsWith(".tar.gz"))
        assertTrue(name.toByteArray().size <= 255)
        assertEquals(name, String(name.toByteArray()))
    }

    @Test
    fun knownLengthsMustMatchEvenIfTheByteBudgetAllowsMore() {
        for (declared in listOf(0L, 3L, 7L)) {
            val target = File(temp.root, "in.bin")
            assertFalse(resolver.copyStreamWithLimit("hello".byteInputStream(), target, 100, declared))
            assertFalse(target.exists())
        }
        val target = File(temp.root, "in.bin")
        assertTrue(resolver.copyStreamWithLimit("hello".byteInputStream(), target, 5, 5))
        assertEquals("hello", target.readText())
    }

    @Test
    fun alreadyOccupiedCachePathIsNeverOpenedOrRemoved() {
        val old = temp.newFile("shared").apply { writeText("original") }
        assertFalse(resolver.copyStreamWithLimit("new".byteInputStream(), old, 2))
        assertEquals("original", old.readText())
    }

    @Test
    fun zeroProgressIsNotConsideredASuccessfulDocument() {
        val input = object : InputStream() {
            var first = true
            override fun read(): Int = -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (!first) return -1
                first = false
                return 0
            }
        }
        val target = File(temp.root, "staged")
        assertFalse(resolver.copyStreamWithLimit(input, target))
        assertFalse(target.exists())
    }

    @Test
    fun cancellationDuringStreamingRemovesOnlyThePartialFile() {
        val target = File(temp.root, "staged")
        var checks = 0
        val result = runCatching {
            resolver.copyStreamWithLimit(ByteArray(180_000).inputStream(), target, isCancelled = { ++checks == 4 })
        }
        assertTrue(result.exceptionOrNull() is CancellationException)
        assertFalse(target.exists())
    }
}
