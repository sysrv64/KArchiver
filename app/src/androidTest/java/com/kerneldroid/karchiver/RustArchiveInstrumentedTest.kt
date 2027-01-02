package com.kerneldroid.karchiver

import android.content.Context
import android.os.Environment
import android.os.ParcelFileDescriptor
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
import org.json.JSONObject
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
        val base = requireNotNull(context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS))
        externalWorkDir = File(base, "rust_instrumented_${System.currentTimeMillis()}").apply {
            mkdirs()
        }
    }

    @After
    fun tearDown() {
        if (::externalWorkDir.isInitialized) externalWorkDir.deleteRecursively()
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

        val dest = File(externalWorkDir, "new_zip_parent/out_zip")
        assertFalse("Destination should not be created by the caller", requireNotNull(dest.parentFile).exists())
        val code = RustBridge.extract(1001L, archive.absolutePath, dest.absolutePath)
        assertEquals(RustBridge.CODE_OK, code)

        val extracted = File(dest, "dir/hello.txt")
        assertTrue("Extracted file should exist", extracted.isFile)
        assertEquals("hello android fuse", extracted.readText(Charsets.UTF_8))
    }

    @Test
    fun extractTimestampedTarOnEmulatedStorageKeepsDataAndMtime() {
        val archive = File(externalWorkDir, "timestamped.tar")
        val payload = ByteArray(256 * 1024 + 17) { (it % 251).toByte() }
        FileOutputStream(archive).use { out ->
            writeTarEntry(out, "timestamped.bin", payload, typeFlag = '0'.code.toByte())
            out.write(ByteArray(1024))
        }

        // Timestamp restoration remains best effort on filesystems that do not
        // support it. Probe the same volume with the fixture's exact mtime.
        val expectedMtime = 1_700_000_000_000L
        val probe = File(externalWorkDir, "mtime_probe").apply { writeText("probe") }
        val supportsMtime = probe.setLastModified(expectedMtime) &&
            probe.lastModified() == expectedMtime
        val dest = File(externalWorkDir, "out_timestamped")
        assertEquals(RustBridge.CODE_OK, RustBridge.extract(1054L, archive.absolutePath, dest.absolutePath))
        val extracted = File(dest, "timestamped.bin")
        assertTrue(payload.contentEquals(extracted.readBytes()))
        if (supportsMtime) assertEquals(expectedMtime, extracted.lastModified())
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

        val dest = File(externalWorkDir, "new_gz_parent/out_gz")
        assertFalse("Destination should not be created by the caller", requireNotNull(dest.parentFile).exists())
        val code = RustBridge.extract(1005L, archive.absolutePath, dest.absolutePath)
        assertEquals(RustBridge.CODE_OK, code)

        val extracted = File(dest, "note.txt")
        assertTrue("Decompressed gz file must exist", extracted.isFile)
        assertEquals("single stream android test", extracted.readText(Charsets.UTF_8))
    }

    @Test
    fun compressAndExtractAllWritableFormatsOnEmulatedStorage() {
        val srcDir = File(externalWorkDir, "src_data").apply { mkdirs() }
        File(srcDir, "a.txt").writeText("alpha 12345")
        File(srcDir, "nested").apply { mkdirs() }
        File(srcDir, "nested/b.txt").writeText("beta 67890")

        for (ext in listOf("7z", "tar", "tar.gz", "tar.bz2", "tar.xz", "tar.zst", "zip", "rar")) {
            val outArchive = File(externalWorkDir, "roundtrip.$ext")
            val cCode = RustBridge.compress(
                1010L,
                arrayOf(srcDir.absolutePath),
                outArchive.absolutePath,
                3
            )
            assertEquals("compress $ext failed", RustBridge.CODE_OK, cCode)
            assertTrue("archive $ext missing", outArchive.isFile && outArchive.length() > 0)

            val listing = JSONObject(RustBridge.listArchiveDetailed(outArchive.absolutePath))
            val entries = listing.getJSONArray("entries")
            assertTrue("listing $ext missing file", (0 until entries.length()).any {
                entries.getJSONObject(it).getString("name").endsWith("nested/b.txt")
            })
            assertTrue("verify $ext failed", JSONObject(RustBridge.testArchive(1012L, outArchive.absolutePath)).getBoolean("ok"))

            val dest = File(externalWorkDir, "new_parent_$ext/out_$ext")
            assertFalse("Destination should not be created by the caller", requireNotNull(dest.parentFile).exists())
            val eCode = RustBridge.extract(1011L, outArchive.absolutePath, dest.absolutePath)
            assertEquals("extract $ext failed", RustBridge.CODE_OK, eCode)
            assertEquals("alpha 12345", File(dest, "src_data/a.txt").readText())
            assertEquals("beta 67890", File(dest, "src_data/nested/b.txt").readText())
        }
    }

    @Test
    fun filteredExtractionAndDescriptorAccessPreserveContent() {
        val first = File(externalWorkDir, "first.txt").apply { writeText("Unique needle\n") }
        val second = File(externalWorkDir, "second.txt").apply { writeText("other content\n") }
        val archive = File(externalWorkDir, "filtered.zip")
        assertEquals(RustBridge.CODE_OK, RustBridge.compress(1020L, arrayOf(first.absolutePath, second.absolutePath), archive.absolutePath, 3))
        val dest = File(externalWorkDir, "new_filtered_parent/filtered_out")
        assertFalse("Destination should not be created by the caller", requireNotNull(dest.parentFile).exists())
        assertEquals(RustBridge.CODE_OK, RustBridge.extractFiltered(1021L, archive.absolutePath, dest.absolutePath, arrayOf(first.name)))
        assertEquals(first.readText(), File(dest, first.name).readText())
        assertFalse(File(dest, second.name).exists())

        ParcelFileDescriptor.open(archive, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            val listing = JSONObject(RustBridge.listArchiveDetailedFd(pfd.fd, archive.name))
            assertEquals(2, listing.getJSONArray("entries").length())
        }
        ParcelFileDescriptor.open(archive, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            assertTrue(JSONObject(RustBridge.testArchiveFd(1022L, pfd.fd, archive.name)).getBoolean("ok"))
        }
        ParcelFileDescriptor.open(archive, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            val matches = JSONObject(RustBridge.searchArchiveContentFd(pfd.fd, "needle", true, 4096, byteArrayOf(), archive.name)).getJSONArray("matches")
            assertEquals(1, matches.length())
            assertEquals(first.name, matches.getJSONObject(0).getString("name"))
        }
        val fdDest = File(externalWorkDir, "new_fd_parent/fd_out")
        assertFalse("Destination should not be created by the caller", requireNotNull(fdDest.parentFile).exists())
        ParcelFileDescriptor.open(archive, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            assertEquals(RustBridge.CODE_OK, RustBridge.extractFd(1023L, pfd.fd, fdDest.absolutePath, archive.name))
        }
        assertEquals(second.readText(), File(fdDest, second.name).readText())
    }

    @Test
    fun archiveEditsRoundTripAcrossWritableFormats() {
        val initial = File(externalWorkDir, "initial.txt").apply { writeText("original content") }
        val extra = File(externalWorkDir, "extra.txt").apply { writeText("additional content") }
        for (ext in listOf("zip", "7z", "tar", "tar.gz", "tar.bz2", "tar.xz", "tar.zst")) {
            val archive = File(externalWorkDir, "edit.$ext")
            assertEquals("compress $ext", RustBridge.CODE_OK, RustBridge.compress(1030L, arrayOf(initial.absolutePath), archive.absolutePath, 3))
            RustBridge.renameArchiveEntryWithTask(1031L, archive.absolutePath, initial.name, "renamed.txt", byteArrayOf())
            RustBridge.addFilesToArchiveWithTask(1032L, archive.absolutePath, arrayOf(extra.absolutePath), "", byteArrayOf())
            RustBridge.deleteArchiveEntriesWithTask(1033L, archive.absolutePath, arrayOf("renamed.txt"), byteArrayOf())
            assertTrue("verify edited $ext", JSONObject(RustBridge.testArchive(1034L, archive.absolutePath)).getBoolean("ok"))
            val dest = File(externalWorkDir, "edit_out_$ext").apply { mkdirs() }
            assertEquals(RustBridge.CODE_OK, RustBridge.extract(1035L, archive.absolutePath, dest.absolutePath))
            assertFalse(File(dest, initial.name).exists())
            assertFalse(File(dest, "renamed.txt").exists())
            assertEquals(extra.readText(), File(dest, extra.name).readText())
        }
    }

    @Test
    fun encryptedArchivesRequirePasswordAndRoundTrip() {
        val source = File(externalWorkDir, "secret.txt").apply { writeText("encrypted payload") }
        val password = "test-only-password".toByteArray()
        try {
            for (ext in listOf("zip", "7z", "rar")) {
                val archive = File(externalWorkDir, "encrypted.$ext")
                assertEquals("compress encrypted $ext", RustBridge.CODE_OK, RustBridge.compressWithPasswordOptions(1040L, arrayOf(source.absolutePath), archive.absolutePath, 3, password, ext == "7z"))
                val withoutPassword = JSONObject(RustBridge.testArchive(1041L, archive.absolutePath))
                assertFalse("unencrypted test unexpectedly passed for $ext", withoutPassword.getBoolean("ok"))
                assertTrue("password test failed for $ext", JSONObject(RustBridge.testArchiveWithPassword(1042L, archive.absolutePath, password)).getBoolean("ok"))
                val dest = File(externalWorkDir, "encrypted_out_$ext").apply { mkdirs() }
                assertEquals(RustBridge.CODE_OK, RustBridge.extractWithPassword(1043L, archive.absolutePath, dest.absolutePath, password))
                assertEquals(source.readText(), File(dest, source.name).readText())
            }
        } finally {
            password.fill(0)
        }
    }

    @Test
    fun splitZipRoundTripAndIntegrityOnEmulatedStorage() {
        val payload = ByteArray(192 * 1024).also { java.util.Random(42L).nextBytes(it) }
        val source = File(externalWorkDir, "split-payload.bin").apply { writeBytes(payload) }
        val archive = File(externalWorkDir, "volumes.zip")
        assertEquals(RustBridge.CODE_OK, RustBridge.compressWithFullOptions(1050L, arrayOf(source.absolutePath), archive.absolutePath, 3, byteArrayOf(), false, 64 * 1024L))
        val first = File(externalWorkDir, "volumes.zip.001")
        assertTrue(first.isFile)
        assertTrue(File(externalWorkDir, "volumes.zip.002").isFile)
        assertTrue(JSONObject(RustBridge.testArchive(1051L, first.absolutePath)).getBoolean("ok"))
        val destination = File(externalWorkDir, "split_out").apply { mkdirs() }
        assertEquals(RustBridge.CODE_OK, RustBridge.extract(1052L, first.absolutePath, destination.absolutePath))
        assertTrue(payload.contentEquals(File(destination, source.name).readBytes()))
    }

    @Test
    fun corruptZipDoesNotReplaceExistingDestination() {
        val source = File(externalWorkDir, "existing.txt")
        val payload = "new archive contents".toByteArray()
        val archive = File(externalWorkDir, "corrupt.zip")
        ZipOutputStream(archive.outputStream()).use { out ->
            out.putNextEntry(ZipEntry(source.name).apply {
                method = ZipEntry.STORED
                size = payload.size.toLong()
                compressedSize = size
                crc = CRC32().apply { update(payload) }.value
            })
            out.write(payload)
            out.closeEntry()
        }
        val bytes = archive.readBytes()
        val offset = 30 + source.name.toByteArray().size
        bytes[offset] = (bytes[offset].toInt() xor 1).toByte()
        archive.writeBytes(bytes)
        val destination = File(externalWorkDir, "corrupt_out").apply { mkdirs() }
        val original = File(destination, source.name).apply { writeText("original") }
        val result = runCatching { RustBridge.extract(1053L, archive.absolutePath, destination.absolutePath) }
        assertTrue(result.isFailure || result.getOrNull() != RustBridge.CODE_OK)
        assertEquals("original", original.readText())
        assertEquals(listOf(source.name), destination.list()?.toList())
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
