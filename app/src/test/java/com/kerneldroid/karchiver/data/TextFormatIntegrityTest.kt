package com.kerneldroid.karchiver.data

import com.kerneldroid.karchiver.text.api.LineEnding
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TextFormatIntegrityTest {
    @Test
    fun utf32BomIsNotSilentlyMislabelledAsUtf16OrUtf8() {
        val signatures = listOf(
            byteArrayOf(-1, -2, 0, 0, 65, 0, 0, 0),
            byteArrayOf(0, 0, -2, -1, 0, 0, 0, 65)
        )
        signatures.forEach { bytes -> assertTrue(runCatching { detectCharsetAndBom(bytes) }.isFailure) }
    }

    @Test
    fun newlineStyleAfterALongFirstLineIsStillDetected() {
        val text = "x".repeat(70_000) + "\r\nsecond\r\n"
        assertEquals(LineEnding.CRLF, detectLineEnding(text.toByteArray()))
        for (encoding in listOf(Charsets.UTF_16LE, Charsets.UTF_16BE)) {
            val withBom = "\uFEFF$text".toByteArray(encoding)
            val (name, bom) = detectCharsetAndBom(withBom)
            assertEquals(encoding.name(), name)
            assertEquals(2, bom)
            assertEquals(LineEnding.CRLF, detectLineEnding(withBom, name, bom))
        }
    }

    @Test
    fun newlinesAreCountedByCodeUnitNotUtf16ByteValue() {
        val text = "\u0A10\u100A\u0A21\u220A\r\n"
        for (encoding in listOf(Charsets.UTF_16LE, Charsets.UTF_16BE)) {
            assertEquals(LineEnding.CRLF, detectLineEnding(text.toByteArray(encoding), encoding.name()))
        }
    }

    @Test
    fun currentUtf8BomAndLfBehaviorIsPreserved() {
        val input = "\uFEFFhello\nworld\n".toByteArray()
        assertEquals("UTF-8" to 3, detectCharsetAndBom(input))
        assertEquals(LineEnding.LF, detectLineEnding(input, "UTF-8", 3))
    }
}
