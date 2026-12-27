package com.kerneldroid.karchiver.data.lowspace

import com.kerneldroid.karchiver.data.RustBridge
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class MoltFileTimesTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun dosDate(year: Int, month: Int, day: Int) = ((year - 1980) shl 9) or (month shl 5) or day
    private fun dosTime(hour: Int, minute: Int, second: Int) = (hour shl 11) or (minute shl 5) or (second / 2)
    private fun timestamp(seconds: Int) = ByteBuffer.allocate(5).order(ByteOrder.LITTLE_ENDIAN)
        .put(1).putInt(seconds).array()
    private fun readTime(file: File) = Files.getLastModifiedTime(file.toPath()).toMillis()
    private fun setTime(file: File, millis: Long) = Files.setLastModifiedTime(file.toPath(), FileTime.fromMillis(millis))
    private fun source(bytes: ByteArray) = object : RandomAccessSource {
        override val length = bytes.size.toLong()
        override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
            bytes.copyInto(buffer, dstOffset, offset.toInt(), offset.toInt() + count)
        }
        override fun close() = Unit
    }

    @Test fun validatesUtcAndLocalTimestampsAndRejectsAmbiguousOrInvalidMetadata() {
        val date = dosDate(2023, 1, 15)
        val time = dosTime(12, 34, 56)
        val wall = LocalDateTime.of(2023, 1, 15, 12, 34, 56)
        assertEquals(wall.toInstant(ZoneOffset.UTC).toEpochMilli(), MoltFileTimes.zipDosMillis(date, time, ZoneOffset.UTC))
        val berlin = ZoneId.of("Europe/Berlin")
        assertEquals(wall.atZone(berlin).toInstant().toEpochMilli(), MoltFileTimes.zipDosMillis(date, time, berlin))
        val ny = ZoneId.of("America/New_York")
        assertNull(MoltFileTimes.zipDosMillis(dosDate(2021, 3, 14), dosTime(2, 30, 0), ny))
        assertNull(MoltFileTimes.zipDosMillis(dosDate(2021, 11, 7), dosTime(1, 30, 0), ny))
        assertNull(MoltFileTimes.zipDosMillis(0, 0, ZoneOffset.UTC))
        val explicit = MoltFileTimes.zipExtendedTime(timestamp(1_234_567_890), 0, 5)
        val missing = MoltFileTimes.ZipTimeHint()
        assertEquals(1_234_567_890_000L, MoltFileTimes.zipModifiedMillis(explicit, missing, date, time, berlin))
        assertEquals(-1_000L, MoltFileTimes.zipExtendedTime(timestamp(-1), 0, 5).millis)
        assertEquals(-1_000L, MoltFileTimes.zipModifiedMillis(
            MoltFileTimes.zipExtendedTime(timestamp(-1), 0, 5), missing, dosDate(1980, 1, 1), 0, ZoneOffset.UTC
        ))
        val future = MoltFileTimes.zipExtendedTime(timestamp(2_208_988_800L.toInt()), 0, 5)
        assertEquals(2_208_988_800_000L, MoltFileTimes.zipModifiedMillis(
            future, missing, dosDate(2040, 1, 1), 0, ZoneOffset.UTC
        ))
        assertNull(MoltFileTimes.zipModifiedMillis(future, missing, date, time, ZoneOffset.UTC))
        val malformed = MoltFileTimes.zipExtendedTime(byteArrayOf(1), 0, 1)
        assertNull(MoltFileTimes.zipModifiedMillis(malformed, missing, date, time, ZoneOffset.UTC))
        assertNull(MoltFileTimes.zipModifiedMillis(explicit, MoltFileTimes.zipExtendedTime(timestamp(1), 0, 5), date, time, ZoneOffset.UTC))
        assertEquals(1_700_000_000_123L, MoltFileTimes.paxMillis("1700000000.123456789"))
        assertEquals(-2L, MoltFileTimes.paxMillis("-0.0015"))
        assertEquals(0L, MoltFileTimes.paxMillis("0"))
        for (bad in listOf("", ".2", "1.", "1e6", "NaN", "999999999999999999", "1.2.3")) {
            assertNull(bad, MoltFileTimes.paxMillis(bad))
        }
    }

    @Test fun zipExtendedUtcTimesSurviveBatchPauseResumeWithoutChangingMatchingExistingFile() {
        assumeTrue("Linux/native Molt JNI is required", RustBridge.isLoaded())
        val count = MoltBatchWindow.MAX_FILES + 1
        fun millis(index: Int) = 1_610_000_000_000L + index * 2000L
        fun payload(index: Int) = "data $index".toByteArray()
        for (nativeRename in listOf(false, true)) {
            val archive = tmp.newFile("mtime-$nativeRename.zip")
            ZipOutputStream(archive.outputStream()).use { zip ->
                repeat(count) { i ->
                    zip.putNextEntry(ZipEntry("nested/file-$i").apply { setLastModifiedTime(FileTime.fromMillis(millis(i))) })
                    zip.write(payload(i))
                    zip.closeEntry()
                }
            }
            val parsed = LowSpaceZipFormat.parse(source(archive.readBytes()))
            repeat(count) { assertEquals(millis(it), parsed.physicalEntries[it].modifiedMillis) }
            val dest = tmp.newFolder()
            val existing = File(dest, "nested/file-${count - 1}").apply { parentFile!!.mkdirs(); writeBytes(payload(count - 1)) }
            val preserved = 946_684_800_000L
            setTime(existing, preserved)
            val rename: ((File, File) -> Int)? = if (nativeRename) { src, dst ->
                RustBridge.lowspaceRenameNoReplace(src.absolutePath, dst.absolutePath)
            } else null
            val engine = LowSpaceZipEngine(tmp.newFolder(), renameNoReplace = rename)
            var pause = false
            val first = engine.run(archive, dest, deleteEmptyZip = false, onProgress = {
                if (it.phase == LowSpacePhase.SHRINKING) pause = true
            }, isCancelled = { pause })
            assertTrue(first.toString(), first is LowSpaceRunResult.Paused)
            assertEquals(preserved, readTime(existing))
            val result = engine.resumePendingJob(expectedArchive = archive, expectedDestination = dest)
            assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
            repeat(count) { i ->
                val out = File(dest, "nested/file-$i")
                assertArrayEquals(payload(i), out.readBytes())
                assertEquals("mtime of $i, rename=$nativeRename", if (i == count - 1) preserved else millis(i), readTime(out))
            }
        }
    }

    @Test fun zipUsesValidatedDosTimeWhenUtIsAbsentAndSkipsMissingDates() {
        assumeTrue("Linux/native Molt JNI is required", RustBridge.isLoaded())
        val date = dosDate(2024, 1, 15)
        val time = dosTime(12, 30, 14)
        for (valid in listOf(true, false)) {
            val file = tmp.newFile("dos-$valid.zip")
            ZipOutputStream(file.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("plain.txt"))
                zip.write("ordinary data".toByteArray())
                zip.closeEntry()
            }
            val raw = file.readBytes()
            val b = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
            val cd = b.getInt(raw.size - 22 + 16)
            b.putShort(10, time.toShort()).putShort(12, if (valid) date.toShort() else 0)
            b.putShort(cd + 12, time.toShort()).putShort(cd + 14, if (valid) date.toShort() else 0)
            file.writeBytes(raw)
            val expected = if (valid) MoltFileTimes.zipDosMillis(date, time, ZoneId.systemDefault()) else null
            val parsed = LowSpaceZipFormat.parse(source(raw))
            assertEquals(expected, parsed.physicalEntries.single().modifiedMillis)
            val dest = tmp.newFolder()
            val result = LowSpaceZipEngine(tmp.newFolder()).run(file, dest)
            assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
            val output = File(dest, "plain.txt")
            assertEquals("ordinary data", output.readText())
            if (expected != null) assertEquals(expected, readTime(output))
        }
    }

    private fun tarHeader(name: String, size: Int, seconds: Long?, kind: Char): ByteArray {
        val bytes = ByteArray(512)
        fun octal(start: Int, length: Int, value: Long) {
            value.toString(8).padStart(length - 1, '0').toByteArray().copyInto(bytes, start)
        }
        name.toByteArray().copyInto(bytes)
        octal(100, 8, 420)
        octal(108, 8, 0)
        octal(116, 8, 0)
        octal(124, 12, size.toLong())
        if (seconds != null) {
            if (seconds >= 0) octal(136, 12, seconds)
            else {
                // Sign-extended 12-byte GNU base-256 timestamp (encoding marker included).
                bytes.fill(0xff.toByte(), 136, 148)
                ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN).putLong(140, seconds)
            }
        }
        bytes.fill(' '.code.toByte(), 148, 156)
        bytes[156] = kind.code.toByte()
        "ustar\u0000".toByteArray().copyInto(bytes, 257)
        "00".toByteArray().copyInto(bytes, 263)
        val sum = bytes.sumOf { it.toInt() and 255 }
        sum.toString(8).padStart(6, '0').toByteArray().copyInto(bytes, 148)
        bytes[154] = 0
        bytes[155] = ' '.code.toByte()
        return bytes
    }

    private fun pax(mtime: String): ByteArray {
        val body = "mtime=$mtime\n".toByteArray()
        var length = body.size + 2
        while (length != body.size + length.toString().length + 1) length = body.size + length.toString().length + 1
        return "$length ".toByteArray() + body
    }

    @Test fun tarAndWrappedTarApplyLocalGlobalPaxAndLegacyTimesWithoutTouchingReusedFiles() {
        assumeTrue("Linux/native Molt JNI is required", RustBridge.isLoaded())
        val out = ByteArrayOutputStream()
        val expected = linkedMapOf<String, Long?>()
        fun add(name: String, type: Char, seconds: Long?, data: ByteArray) {
            out.write(tarHeader(name, data.size, seconds, type))
            out.write(data)
            out.write(ByteArray((512 - data.size % 512) % 512))
        }
        fun member(name: String, seconds: Long?, millis: Long?) {
            expected[name] = millis
            add(name, '0', seconds, name.toByteArray())
        }
        member("header", 946_684_800L, 946_684_800_000L)
        add("GlobalHeader", 'g', 0, pax("1700000000.125"))
        member("global", 100L, 1_700_000_000_125L)
        add("PaxHeader", 'x', 0, pax("1600000000.25"))
        member("local", 100L, 1_600_000_000_250L)
        add("PaxHeader", 'x', 0, pax(""))
        member("local-delete", 120L, 120_000L)
        add("PaxHeader", 'x', 0, pax("invalid"))
        member("invalid", 100L, null)
        member("global-again", 100L, 1_700_000_000_125L)
        add("GlobalHeader", 'g', 0, pax(""))
        member("clear", 200L, 200_000L)
        member("negative", -1L, -1_000L)
        member("missing", null, null)
        repeat(MoltBatchWindow.MAX_FILES) { index -> member("filler-$index", 1_500_000_000L, 1_500_000_000_000L) }
        out.write(ByteArray(1024))
        val tar = out.toByteArray()
        val parsed = LowSpaceTarFormat.parse(source(tar), LowSpaceLimits())
        assertEquals(expected, parsed.entries.associate { it.relativePath to it.modifiedMillis })

        for (wrapped in listOf(false, true)) {
            val file = tmp.newFile(if (wrapped) "mtime.tar.gz" else "mtime.tar")
            if (wrapped) GZIPOutputStream(file.outputStream()).use { it.write(tar) } else file.writeBytes(tar)
            val dest = tmp.newFolder()
            val reusedName = "filler-${MoltBatchWindow.MAX_FILES - 1}"
            val existing = File(dest, reusedName).apply { writeText(reusedName) }
            val keptTime = 978_307_200_000L
            setTime(existing, keptTime)
            val engine = LowSpaceZipEngine(tmp.newFolder())
            assertTrue(engine.inspect(file, dest).eligible)
            if (!wrapped) {
                var pause = false
                val first = engine.run(file, dest, false, onProgress = {
                    if (it.phase == LowSpacePhase.SHRINKING) pause = true
                }, isCancelled = { pause })
                assertTrue(first.toString(), first is LowSpaceRunResult.Paused)
            }
            val done = if (wrapped) engine.run(file, dest, false) else engine.resumePendingJob(expectedArchive = file, expectedDestination = dest)
            assertTrue(done.toString(), done is LowSpaceRunResult.Completed)
            for ((name, millis) in expected) {
                val extracted = File(dest, name)
                assertArrayEquals(name.toByteArray(), extracted.readBytes())
                val expectedTime = if (name == reusedName) keptTime else millis
                if (expectedTime != null) assertEquals(name, expectedTime, readTime(extracted))
            }
        }
    }
}
