package com.kerneldroid.karchiver

import android.content.Context
import android.os.Environment
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kerneldroid.karchiver.data.RustBridge
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Instrumented tests running on real Android FUSE / emulated storage to catch
 * filesystem regressions (chmod EPERM/EOPNOTSUPP, symlink EPERM/EOPNOTSUPP,
 * Zip Slip security enforcement) that Linux ext4/tmpfs CI cannot reproduce.
 */
@RunWith(AndroidJUnit4::class)
class RustArchiveInstrumentedTest {

    private lateinit var context: Context
    private lateinit var externalWorkDir: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        assertTrue("libkarchiver_rs.so failed to load", RustBridge.isLoaded())
        // App-specific external files dir sits on Android FUSE / emulated storage (/storage/emulated/0/Android/data/...)
        val base = context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS)
            ?: context.filesDir
        externalWorkDir = File(base, "rust_instrumented_${System.currentTimeMillis()}").apply {
            mkdirs()
        }
    }

    @After
    fun tearDown() {
        externalWorkDir.deleteRecursively()
    }

    @Test
    fun extractZipWithModesAndSubdirsOnEmulatedStorageSucceeds() {
        val archive = File(externalWorkDir, "sample.zip")
        ZipOutputStream(FileOutputStream(archive)).use { zos ->
            zos.putNextEntry(ZipEntry("dir/"))
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("dir/hello.txt"))
            zos.write("hello android fuse".toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }

        val dest = File(externalWorkDir, "out_zip").apply { mkdirs() }
        val code = RustBridge.extract(1001L, archive.absolutePath, dest.absolutePath)
        assertEquals(RustBridge.CODE_OK, code)

        val extracted = File(dest, "dir/hello.txt")
        assertTrue("Extracted file should exist", extracted.isFile)
        assertEquals("hello android fuse", extracted.readText(Charsets.UTF_8))
    }

    @Test
    fun extractTarWithRelativeSymlinkOnEmulatedStorageDoesNotCrash() {
        // Build a POSIX ustar TAR containing a regular file + a safe relative symlink.
        // On Android FUSE / emulated storage, symlink(2) fails with EPERM/EOPNOTSUPP;
        // extraction MUST succeed (logging warning & skipping symlink) rather than crashing.
        val archive = File(externalWorkDir, "with_symlink.tar")
        FileOutputStream(archive).use { out ->
            writeTarEntry(out, "sub/target.txt", "payload".toByteArray(Charsets.UTF_8), typeFlag = '0'.code.toByte())
            writeTarEntry(out, "sub/link.txt", ByteArray(0), typeFlag = '2'.code.toByte(), linkName = "target.txt")
            // Two 512-byte zero blocks for EOF
            out.write(ByteArray(1024))
        }

        val dest = File(externalWorkDir, "out_tar_sym").apply { mkdirs() }
        val code = RustBridge.extract(1002L, archive.absolutePath, dest.absolutePath)
        assertEquals(RustBridge.CODE_OK, code)

        val target = File(dest, "sub/target.txt")
        assertTrue("Regular file in TAR must be extracted", target.isFile)
        assertEquals("payload", target.readText(Charsets.UTF_8))
    }

    @Test
    fun extractTarWithEscapingSymlinkStillFailsSecurity() {
        val archive = File(externalWorkDir, "evil_symlink.tar")
        FileOutputStream(archive).use { out ->
            writeTarEntry(out, "escape_link", ByteArray(0), typeFlag = '2'.code.toByte(), linkName = "../../etc/passwd")
            out.write(ByteArray(1024))
        }

        val dest = File(externalWorkDir, "out_tar_evil").apply { mkdirs() }
        try {
            RustBridge.extract(1003L, archive.absolutePath, dest.absolutePath)
            fail("Expected escaping symlink to throw security exception")
        } catch (e: Exception) {
            val msg = e.message.orEmpty().lowercase()
            assertTrue(
                "Expected security/escape error, got: ${e.message}",
                msg.contains("security") || msg.contains("escape") || msg.contains("symlink") || msg.contains("outside")
            )
        }
    }

    @Test
    fun extractZipWithRelativeSymlinkOnEmulatedStorageDoesNotCrash() {
        val archive = File(externalWorkDir, "with_symlink.zip")
        writeZipWithRelativeSymlink(archive)

        val dest = File(externalWorkDir, "out_zip_sym").apply { mkdirs() }
        val code = RustBridge.extract(1004L, archive.absolutePath, dest.absolutePath)
        assertEquals(RustBridge.CODE_OK, code)

        val target = File(dest, "real.txt")
        assertTrue("Regular file in ZIP must be extracted", target.isFile)
        assertEquals("zip payload", target.readText(Charsets.UTF_8))
    }

    @Test
    fun extractSingleGzipOnEmulatedStorageSucceeds() {
        val archive = File(externalWorkDir, "note.txt.gz")
        GZIPOutputStream(FileOutputStream(archive)).use { gz ->
            gz.write("single stream android test".toByteArray(Charsets.UTF_8))
        }

        val dest = File(externalWorkDir, "out_gz").apply { mkdirs() }
        val code = RustBridge.extract(1005L, archive.absolutePath, dest.absolutePath)
        assertEquals(RustBridge.CODE_OK, code)

        val extracted = File(dest, "note.txt")
        assertTrue("Decompressed gz file must exist", extracted.isFile)
        assertEquals("single stream android test", extracted.readText(Charsets.UTF_8))
    }

    @Test
    fun compressAndExtractRoundTrip7zAndTarZstOnEmulatedStorage() {
        val srcDir = File(externalWorkDir, "src_data").apply { mkdirs() }
        File(srcDir, "a.txt").writeText("alpha 12345")
        File(srcDir, "nested").apply { mkdirs() }
        File(srcDir, "nested/b.txt").writeText("beta 67890")

        for (ext in listOf("7z", "tar.zst", "zip")) {
            val outArchive = File(externalWorkDir, "roundtrip.$ext")
            val cCode = RustBridge.compress(
                1010L,
                arrayOf(srcDir.absolutePath),
                outArchive.absolutePath,
                3
            )
            assertEquals("compress $ext failed", RustBridge.CODE_OK, cCode)
            assertTrue("archive $ext missing", outArchive.isFile && outArchive.length() > 0)

            val dest = File(externalWorkDir, "out_$ext").apply { mkdirs() }
            val eCode = RustBridge.extract(1011L, outArchive.absolutePath, dest.absolutePath)
            assertEquals("extract $ext failed", RustBridge.CODE_OK, eCode)
            assertEquals("alpha 12345", File(dest, "src_data/a.txt").readText())
            assertEquals("beta 67890", File(dest, "src_data/nested/b.txt").readText())
        }
    }

    private fun writeTarEntry(
        out: FileOutputStream,
        name: String,
        data: ByteArray,
        typeFlag: Byte,
        linkName: String = ""
    ) {
        val header = ByteArray(512)
        fun putStr(offset: Int, value: String, maxLen: Int) {
            val bytes = value.toByteArray(Charsets.UTF_8)
            System.arraycopy(bytes, 0, header, offset, minOf(bytes.size, maxLen))
        }
        fun putOctal(offset: Int, value: Long, len: Int) {
            val s = value.toString(8).padStart(len - 1, '0')
            putStr(offset, s, len - 1)
            header[offset + len - 1] = 0
        }
        putStr(0, name, 100)
        putOctal(100, if (typeFlag == '2'.code.toByte()) 0x1FFL else 0x1A4L, 8) // 0777 / 0644
        putOctal(108, 0, 8)
        putOctal(116, 0, 8)
        putOctal(124, data.size.toLong(), 12)
        putOctal(136, 1700000000L, 12)
        // Checksum field filled with spaces during computation
        for (i in 148 until 156) header[i] = ' '.code.toByte()
        header[156] = typeFlag
        if (linkName.isNotEmpty()) putStr(157, linkName, 100)
        putStr(257, "ustar", 6)
        putStr(263, "00", 2)

        var sum = 0L
        for (b in header) sum += (b.toInt() and 0xFF)
        val cksum = sum.toString(8).padStart(6, '0')
        putStr(148, cksum, 6)
        header[154] = 0
        header[155] = ' '.code.toByte()

        out.write(header)
        if (data.isNotEmpty()) {
            out.write(data)
            val pad = (512 - (data.size % 512)) % 512
            if (pad > 0) out.write(ByteArray(pad))
        }
    }

    /**
     * Minimal valid ZIP with Unix symlink external attributes (0120777 << 16) + regular file.
     */
    private fun writeZipWithRelativeSymlink(destFile: File) {
        data class EntrySpec(val name: String, val data: ByteArray, val externalAttrs: Int)
        val entries = listOf(
            EntrySpec("real.txt", "zip payload".toByteArray(Charsets.UTF_8), (0x81A4 shl 16)),
            EntrySpec("link.txt", "real.txt".toByteArray(Charsets.UTF_8), (0xA1FF shl 16))
        )
        val body = ByteArrayOutputStream()
        val central = ByteArrayOutputStream()

        fun le16(v: Int) = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(v.toShort()).array()
        fun le32(v: Int) = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()

        for (e in entries) {
            val nameBytes = e.name.toByteArray(Charsets.UTF_8)
            val crc = CRC32().apply { update(e.data) }.value.toInt()
            val localOffset = body.size()

            // Local file header
            body.write(le32(0x04034b50))
            body.write(le16(20)) // version needed
            body.write(le16(0))  // flags
            body.write(le16(0))  // STORE
            body.write(le16(0))  // mod time
            body.write(le16(0))  // mod date
            body.write(le32(crc))
            body.write(le32(e.data.size))
            body.write(le32(e.data.size))
            body.write(le16(nameBytes.size))
            body.write(le16(0))
            body.write(nameBytes)
            body.write(e.data)

            // Central directory header
            central.write(le32(0x02014b50))
            central.write(le16((3 shl 8) or 20)) // version made by: Unix (3)
            central.write(le16(20)) // version needed
            central.write(le16(0))  // flags
            central.write(le16(0))  // STORE
            central.write(le16(0))
            central.write(le16(0))
            central.write(le32(crc))
            central.write(le32(e.data.size))
            central.write(le32(e.data.size))
            central.write(le16(nameBytes.size))
            central.write(le16(0))
            central.write(le16(0))
            central.write(le16(0))
            central.write(le16(0))
            central.write(le32(e.externalAttrs))
            central.write(le32(localOffset))
            central.write(nameBytes)
        }

        val centralOffset = body.size()
        val centralBytes = central.toByteArray()
        body.write(centralBytes)

        // End of central directory
        body.write(le32(0x06054b50))
        body.write(le16(0))
        body.write(le16(0))
        body.write(le16(entries.size))
        body.write(le16(entries.size))
        body.write(le32(centralBytes.size))
        body.write(le32(centralOffset))
        body.write(le16(0))

        destFile.writeBytes(body.toByteArray())
    }
}
