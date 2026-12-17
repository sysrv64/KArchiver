package com.kerneldroid.karchiver.data

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PlainTextDetectionTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun classifiesExtensionlessAndUnknownExtensionsAsUnrecognized() {
        assertTrue(FormatRegistry.isUnrecognizedFile("temp"))
        assertTrue(FormatRegistry.isUnrecognizedFile("Makefile"))
        assertTrue(FormatRegistry.isUnrecognizedFile("notes.scratch"))
        assertTrue(FormatRegistry.isUnrecognizedFile(".gitignore"))
        assertTrue(FormatRegistry.isUnrecognizedFile("/storage/emulated/0/Download/temp"))

        assertFalse(FormatRegistry.isUnrecognizedFile("notes.txt"))
        assertFalse(FormatRegistry.isUnrecognizedFile("config.json"))
        assertFalse(FormatRegistry.isUnrecognizedFile("photo.png"))
        assertFalse(FormatRegistry.isUnrecognizedFile("video.mp4"))
        assertFalse(FormatRegistry.isUnrecognizedFile("doc.pdf"))
        assertFalse(FormatRegistry.isUnrecognizedFile("app.apk"))
        assertFalse(FormatRegistry.isUnrecognizedFile("bundle.zip"))
        assertFalse(FormatRegistry.isUnrecognizedFile("bundle.tar.gz"))
        assertFalse(FormatRegistry.isUnrecognizedFile("bundle.zip.001"))
    }

    @Test
    fun acceptsEmptyAndValidPlainTextEncodings() {
        assertTrue(FormatRegistry.isPlainTextContent(ByteArray(0)))
        assertTrue(FormatRegistry.isPlainTextContent("hello scratch\nsecond line\tTabbed\r\n".encodeToByteArray()))
        assertTrue(FormatRegistry.isPlainTextContent("Привет, мир! 你好世界\n".encodeToByteArray()))

        val utf8Bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "hello".encodeToByteArray()
        assertTrue(FormatRegistry.isPlainTextContent(utf8Bom))

        val utf16Le = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + "Hello\n".toByteArray(Charsets.UTF_16LE)
        assertTrue(FormatRegistry.isPlainTextContent(utf16Le))

        val utf16Be = byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + "Hello\n".toByteArray(Charsets.UTF_16BE)
        assertTrue(FormatRegistry.isPlainTextContent(utf16Be))
    }

    @Test
    fun rejectsBinarySignaturesNulBytesAndControlNoise() {
        assertFalse(FormatRegistry.isPlainTextContent(byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(), 2, 1)))
        assertFalse(FormatRegistry.isPlainTextContent(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0x0D, 0x0A, 0x1A, 0x0A)))
        assertFalse(FormatRegistry.isPlainTextContent("%PDF-1.7\n".encodeToByteArray()))
        assertFalse(FormatRegistry.isPlainTextContent(byteArrayOf('P'.code.toByte(), 'K'.code.toByte(), 0x03, 0x04, 0x14, 0x00)))
        assertFalse(FormatRegistry.isPlainTextContent("plain\u0000binary".encodeToByteArray()))
        assertFalse(FormatRegistry.isPlainTextContent(byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00, 0x00)))
        assertFalse(FormatRegistry.isPlainTextContent(byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05, 0x06)))
    }

    @Test
    fun fileCandidateCheckRespectsTypeContentAndSizeLimit() {
        val scratch = File(temp.root, "temp").apply { writeText("scratch notes\n") }
        assertTrue(FormatRegistry.isPlainTextFileCandidate(scratch))

        val empty = File(temp.root, "empty_temp").apply { createNewFile() }
        assertTrue(FormatRegistry.isPlainTextFileCandidate(empty))

        val binary = File(temp.root, "blob").apply {
            writeBytes(byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(), 0x00, 0x01))
        }
        assertFalse(FormatRegistry.isPlainTextFileCandidate(binary))

        assertFalse(FormatRegistry.isPlainTextFileCandidate(scratch, maxBytes = 4L))
        assertFalse(FormatRegistry.isPlainTextFileCandidate(temp.newFolder("dir")))
    }
}
