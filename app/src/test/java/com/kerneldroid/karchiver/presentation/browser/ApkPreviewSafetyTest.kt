package com.kerneldroid.karchiver.presentation.browser

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.concurrent.CancellationException
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class ApkPreviewSafetyTest {
    @Test fun skinnyAndHugeBitmapDimensionsAreBounded() {
        assertEquals(1, ApkPreviewSafety.bitmapSample(96, 96))
        assertEquals(32, ApkPreviewSafety.bitmapSample(4096, 1))
        assertEquals(32, ApkPreviewSafety.bitmapSample(1, 4096))
        assertNull(ApkPreviewSafety.bitmapSample(65_536, 1))
        assertNull(ApkPreviewSafety.bitmapSample(Int.MAX_VALUE, Int.MAX_VALUE))
        assertNull(ApkPreviewSafety.bitmapSample(8192, 8192))
        assertNull(ApkPreviewSafety.bitmapSample(-1, 1))
        assertFalse(ApkPreviewSafety.allowNativeRaster(2048, 1024))
        assertTrue(ApkPreviewSafety.allowNativeRaster(512, 512))
    }

    @Test fun stampInvalidatesSizeMtimeAndSamePathReplacement() {
        val dir = Files.createTempDirectory("apk-stamp").toFile()
        try {
            val f = File(dir, "a.apk").also { it.writeText("abc") }
            val a = ApkPreviewStamp.read(f)!!
            assertEquals(a, ApkPreviewStamp.read(f))
            f.appendText("x")
            assertNotEquals(a, ApkPreviewStamp.read(f))
            val b = ApkPreviewStamp.read(f)!!
            assertTrue(f.setLastModified(b.modified.toMillis() + 10_000))
            assertNotEquals(b, ApkPreviewStamp.read(f))
            val c = ApkPreviewStamp.read(f)!!
            val replacement = File(dir, "replacement").also { it.writeText("1234"); it.setLastModified(c.modified.toMillis()) }
            Files.move(replacement.toPath(), f.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            assertNotEquals(c, ApkPreviewStamp.read(f))
        } finally { dir.deleteRecursively() }
    }

    @Test fun cacheBoundsAndTemporaryNegativeHits() {
        var ms = 20L
        val cache = ApkPreviewCache<String, String>(2, 100L) { ms }
        cache.put("bad", null)
        assertNotNull(cache.get("bad"))
        assertNull(cache.get("bad")!!.bitmap)
        ms += 99
        assertNotNull(cache.get("bad"))
        ms++
        assertNull(cache.get("bad"))
        cache.put("one", "bitmap")
        cache.put("two", null)
        cache.get("one")
        cache.put("three", "other")
        assertNull(cache.get("two"))
        assertEquals("bitmap", cache.get("one")!!.bitmap)
    }

    @Test fun choosingBaseIsDeterministicAndDoesNotGuessAtSplits() {
        fun base(vararg paths: String): String? = ApkPreviewSafety.chooseBase(paths.map(::ZipEntry))?.name
        assertEquals("base.apk", base("split_config.arm64.apk", "base.apk"))
        assertEquals("nested/base.apk", base("nested/config.fr.apk", "nested/base.apk"))
        assertEquals("splits/base-master.apk", base("splits/base-xhdpi.apk", "splits/base-master.apk"))
        assertEquals("universal.apk", base("config.arm.apk", "universal.apk"))
        assertEquals("com.example.apk", base("config.hdpi.apk", "com.example.apk"))
        assertNull(base("split_config.fr.apk", "config.hdpi.apk"))
        assertNull(base("package.one.apk", "package.two.apk"))
        assertNull(base("first/base.apk", "second/base.apk"))
    }

    private fun archive(action: (File) -> Unit) {
        val f = File.createTempFile("apk-safety", ".xapk")
        try {
            ZipOutputStream(f.outputStream()).use { zip ->
                for (name in listOf("one", "two")) {
                    zip.putNextEntry(ZipEntry(name)); zip.write(byteArrayOf(1, 2, 3)); zip.closeEntry()
                }
            }
            action(f)
        } finally { f.delete() }
    }

    @Test fun validZipAndCappedEntriesAreAccepted() = archive { f ->
        assertTrue(ApkPreviewSafety.acceptZip(f))
        ZipFile(f).use { zip ->
            assertTrue(ApkPreviewSafety.allowedEntry(zip.getEntry("one"), 100L))
            assertFalse(ApkPreviewSafety.allowedEntry(zip.getEntry("one"), 2L))
        }
    }

    @Test fun malformedAndOversizedCentralDirectoryRejectedBeforeZipFile() = archive { f ->
        val saved = f.readBytes()
        RandomAccessFile(f, "rw").use {
            it.seek(f.length() - 22 + 12)
            it.write(byteArrayOf(0, 0, 0x40, 0)) // 4MiB claimed in a tiny archive
        }
        assertFalse(ApkPreviewSafety.acceptZip(f))
        f.writeBytes(saved)
        RandomAccessFile(f, "rw").use {
            it.seek(f.length() - 22 + 8); it.write(byteArrayOf(1, 0, 1, 0))
        }
        assertFalse(ApkPreviewSafety.acceptZip(f)) // actual directory count differs
        f.writeBytes(saved)
        f.writeBytes(saved.copyOf(saved.size - 1))
        assertFalse(ApkPreviewSafety.acceptZip(f))
    }

    @Test fun duplicateCentralNamesAreRejected() = archive { f ->
        val bytes = f.readBytes()
        var found = 0
        for (i in 0..bytes.size - 50) {
            if (bytes.copyOfRange(i, i + 4).contentEquals(byteArrayOf(0x50, 0x4b, 1, 2)) && ++found == 2) {
                "one".toByteArray().copyInto(bytes, i + 46)
                break
            }
        }
        assertEquals(2, found)
        f.writeBytes(bytes)
        assertFalse(ApkPreviewSafety.acceptZip(f))
    }

    @Test fun verifiedCopyRejectsBadCrcAndDeclaredLength() {
        val data = ByteArray(100) { it.toByte() }
        val crc = CRC32().apply { update(data) }.value
        fun copy(size: Long = 100, expectedCrc: Long = crc, max: Long = 1024): Pair<Boolean, ByteArray> {
            val out = ByteArrayOutputStream()
            return ApkPreviewSafety.copyVerified(ByteArrayInputStream(data), out, size, expectedCrc, max) to out.toByteArray()
        }
        val result = copy()
        assertTrue(result.first); assertArrayEquals(data, result.second)
        assertFalse(copy(size = 99).first)
        assertFalse(copy(size = 101).first)
        assertFalse(copy(expectedCrc = crc xor 1).first)
        assertFalse(copy(max = 99).first)
        val bomb = ZipEntry("icon.png").apply {
            size = 10_000; compressedSize = 10; this.crc = crc; method = ZipEntry.DEFLATED
        }
        assertFalse(ApkPreviewSafety.allowedEntry(bomb, 20_000))
    }

    @Test fun cancellationStopsArchiveInspectionAndStreamCopy() = archive { f ->
        try {
            ApkPreviewSafety.acceptZip(f) { throw CancellationException() }
            fail("Expected cancellation")
        } catch (_: CancellationException) { }
        val data = ByteArray(1024 * 1024) { it.toByte() }
        var checks = 0
        val out = ByteArrayOutputStream()
        try {
            ApkPreviewSafety.copyVerified(ByteArrayInputStream(data), out, data.size.toLong(), 0, data.size.toLong()) {
                if (++checks == 2) throw CancellationException()
            }
            fail("Expected cancellation")
        } catch (_: CancellationException) {
            assertTrue(out.size() in 1 until data.size)
        }
    }
}
