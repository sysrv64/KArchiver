package com.kerneldroid.karchiver.data.log

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LogReportTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun readTailReturnsFullTextForSmallFile() {
        val file = tmp.newFile("small.log")
        file.writeText("line 1\nline 2\n")
        assertEquals("line 1\nline 2", LogReport.readTail(file, maxBytes = 1024))
    }

    @Test
    fun readTailBoundsLargeFileToTailWithTruncationHeader() {
        val file = tmp.newFile("large.log")
        val content = buildString {
            for (i in 1..2000) {
                append("log-entry-").append(i).append("-payload-0123456789\n")
            }
        }
        file.writeText(content)
        val tail = LogReport.readTail(file, maxBytes = 512)
        assertTrue(tail.startsWith("... (truncated, showing last 512 bytes"))
        assertTrue(tail.contains("log-entry-2000-payload-0123456789"))
        assertFalse(tail.contains("log-entry-1-payload-0123456789"))
        assertTrue(tail.toByteArray(Charsets.UTF_8).size < 1024)
    }

    @Test
    fun readTailHandlesMissingOrEmptyFile() {
        val missing = File(tmp.root, "does-not-exist.log")
        assertEquals("", LogReport.readTail(missing))
        val empty = tmp.newFile("empty.log")
        assertEquals("", LogReport.readTail(empty))
    }

    @Test
    fun readCappedBoundsOversizedStream() {
        val payload = "A".repeat(4096)
        val result = LogReport.readCapped(payload.byteInputStream(), maxBytes = 256)
        assertTrue(result.startsWith("A".repeat(256)))
        assertTrue(result.contains("truncated at 256 bytes"))
    }
}
