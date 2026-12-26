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
import java.util.zip.CRC32

class MoltRarSevenZFileTimesTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun crc(bytes: ByteArray) = CRC32().apply { update(bytes) }.value
    private fun le(n: Long, width: Int) = ByteArray(width) { (n ushr (8 * it)).toByte() }
    private fun vint(value: Int): ByteArray {
        var n = value
        val out = ByteArrayOutputStream()
        while (n >= 128) { out.write((n and 127) or 128); n = n ushr 7 }
        out.write(n)
        return out.toByteArray()
    }
    private fun time(file: File) = Files.getLastModifiedTime(file.toPath()).toMillis()
    private fun setTime(file: File, ms: Long) = Files.setLastModifiedTime(file.toPath(), FileTime.fromMillis(ms))
    private fun source(bytes: ByteArray) = object : RandomAccessSource {
        override val length = bytes.size.toLong()
        override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
            bytes.copyInto(buffer, dstOffset, offset.toInt(), offset.toInt() + count)
        }
        override fun close() = Unit
    }

    @Test fun convertsFiletimeAndUnsignedUnixAndSkipsBadOrConflictingTimes() {
        val epoch = 116_444_736_000_000_000L
        assertEquals(0L, MoltFileTimes.fileTimeMillis(epoch))
        assertEquals(-1L, MoltFileTimes.fileTimeMillis(epoch - 1))
        assertEquals(2_298_000_000_123L, MoltFileTimes.fileTimeMillis(epoch + 22_980_000_001_234_567L))
        assertNull(MoltFileTimes.fileTimeMillis(Long.MIN_VALUE))
        assertNull(MoltFileTimes.fileTimeMillis(Long.MAX_VALUE))
        assertEquals(4_294_967_295_999L, MoltFileTimes.rar5UnixMillis(0xffff_ffffL, 999_999_999L))
        assertNull(MoltFileTimes.rar5UnixMillis(-1L))
        assertNull(MoltFileTimes.rar5UnixMillis(0L, 1_000_000_000L))
        val ext = MoltFileTimes.Rar5TimeHint(true, 1_234_567L)
        assertEquals(1_234_567L, MoltFileTimes.rar5ModifiedMillis(1234L, ext))
        assertNull(MoltFileTimes.rar5ModifiedMillis(1235L, ext))
        assertNull(MoltFileTimes.rar5ModifiedMillis(1234L, MoltFileTimes.Rar5TimeHint(true)))
    }

    private val rar4Signature = "Rar!".toByteArray() + byteArrayOf(26, 7, 0)
    private fun rar4Header(body: ByteArray) = le(crc(body) and 0xffff, 2) + body
    private val dosStamp = (((44 shl 9) or (1 shl 5) or 2).toLong() shl 16) or
        ((3 shl 11) or (4 shl 5) or 2).toLong() // 2024-01-02 03:04:04 local
    private fun rar4Member(name: String, mode: Int?, fraction: Int = 0, extra: ByteArray = byteArrayOf(),
                           dos: Long = dosStamp): ByteArray {
        val data = "payload:$name".toByteArray()
        val path = name.toByteArray()
        val count = mode?.let { it and 3 } ?: 0
        val times = if (mode == null) byteArrayOf() else le((mode shl 12).toLong(), 2) +
            le((fraction ushr (8 * (3 - count))).toLong(), count) + extra
        val size = 32 + path.size + times.size
        val body = ByteBuffer.allocate(size - 2).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(0x74); putShort((if (mode == null) 0x8000 else 0x9000).toShort()); putShort(size.toShort())
            putInt(data.size); putInt(data.size); put(3); putInt(crc(data).toInt()); putInt(dos.toInt())
            put(29); put(0x30); putShort(path.size.toShort()); putInt(0x81a4); put(path); put(times)
        }.array()
        return rar4Header(body) + data
    }
    private fun rar4Archive(vararg members: ByteArray) = rar4Signature +
        rar4Header(byteArrayOf(0x73, 0, 0, 13, 0, 0, 0, 0, 0, 0, 0)) +
        members.fold(byteArrayOf()) { out, record -> out + record } + rar4Header(byteArrayOf(0x7b, 0, 0x40, 7, 0))

    @Test fun rar4LocalExtendedTimesRestoreOnlyNewRegularFiles() {
        val archive = rar4Archive(
            rar4Member("whole", null), rar4Member("full", 15, 1_234_567),
            rar4Member("hi1", 13, 0x010000), rar4Member("hi2", 14, 0x123400),
            rar4Member("odd", 12), rar4Member("badFraction", 15, 0xffffff),
            rar4Member("badDate", null, dos = 0L)
        )
        val base = LocalDateTime.of(2024, 1, 2, 3, 4, 4).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val expected = mapOf("whole" to base, "full" to base + 1123L,
            "hi1" to base + 1006L, "hi2" to base + 1119L, "odd" to base + 1000L,
            "badFraction" to null, "badDate" to null)
        val parsed = LowSpaceRarFormat.parse(source(archive), LowSpaceLimits())
        assertEquals(expected, parsed.entries.associate { it.relativePath to it.modifiedMillis })
        assumeTrue(RustBridge.isLoaded())
        val file = tmp.newFile("times.rar").apply { writeBytes(archive) }
        val dest = tmp.newFolder()
        val existing = File(dest, "whole").apply { writeText("payload:whole"); setTime(this, 1_000_000L) }
        val result = LowSpaceZipEngine(tmp.newFolder()).run(file, dest, deleteEmptyZip = false)
        assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
        for ((name, expectedTime) in expected) {
            val out = File(dest, name)
            assertEquals("payload:$name", out.readText())
            if (expectedTime != null) assertEquals(name, if (out == existing) 1_000_000L else expectedTime, time(out))
        }
    }

    private val rar5Signature = "Rar!".toByteArray() + byteArrayOf(26, 7, 1, 0)
    private fun rar5Header(body: ByteArray) = (vint(body.size) + body).let { le(crc(it), 4) + it }
    private val rar5Main = rar5Signature + rar5Header(byteArrayOf(1, 0, 0))
    private val rar5End = rar5Header(byteArrayOf(5, 4, 0))
    private fun rar5Time(flags: Int, raw: ByteArray): ByteArray = byteArrayOf(3, flags.toByte()).let {
        vint(it.size + raw.size) + it + raw
    }
    private fun rar5Member(name: String, base: Long? = null, extra: ByteArray = byteArrayOf()): ByteArray {
        val path = name.toByteArray()
        val data = "payload:$name".toByteArray()
        val flags = if (extra.isNotEmpty()) 3 else 2
        return rar5Header(byteArrayOf(2, flags.toByte()) + (if (extra.isEmpty()) byteArrayOf() else vint(extra.size)) +
            vint(data.size) + byteArrayOf(if (base == null) 4 else 6) + vint(data.size) + vint(0x81a4) +
            (base?.let { le(it, 4) } ?: byteArrayOf()) + le(crc(data), 4) + byteArrayOf(0, 1) +
            vint(path.size) + path + extra) + data
    }

    @Test fun rar5HighPrecisionAndFiletimeSurviveBatchPauseResume() {
        val epoch = 116_444_736_000_000_000L
        val expected = LinkedHashMap<String, Long?>()
        val archive = ByteArrayOutputStream().apply {
            write(rar5Main)
            repeat(70) { i ->
                val name = "entry-$i"
                val sec = 2_298_000_000L + i
                val (record, ms) = when (i % 7) {
                    0 -> rar5Member(name, sec) to sec * 1000L
                    1 -> rar5Member(name, extra = rar5Time(0x13, le(sec, 4) + le(123_456_789, 4))) to sec * 1000L + 123L
                    2 -> rar5Member(name, sec, rar5Time(0x13, le(sec, 4) + le(987_654_321L, 4))) to sec * 1000L + 987L
                    3 -> rar5Member(name, extra = rar5Time(2, le(epoch - 1_234_567L - i, 8))) to -124L
                    4 -> rar5Member(name, sec, rar5Time(3, le(sec - 1, 4))) to null
                    5 -> rar5Member(name, extra = rar5Time(2, le(Long.MAX_VALUE, 8))) to null
                    else -> rar5Member(name) to null
                }
                write(record); expected[name] = ms
            }
            write(rar5End)
        }.toByteArray()
        assertEquals(expected, LowSpaceRar5.parse(source(archive), LowSpaceLimits()).entries.associate { it.relativePath to it.modifiedMillis })
        assumeTrue(RustBridge.isLoaded())
        val file = tmp.newFile("times5.rar").apply { writeBytes(archive) }
        val dest = tmp.newFolder()
        val journal = tmp.newFolder()
        val engine = LowSpaceZipEngine(journal)
        val existing = File(dest, "entry-63").apply { writeText("payload:entry-63"); setTime(this, 2_000_000L) }
        var cancelled = false
        val first = engine.run(file, dest, deleteEmptyZip = false, onProgress = {
            if (it.phase == LowSpacePhase.SHRINKING) cancelled = true
        }, isCancelled = { cancelled })
        assertTrue(first.toString(), first is LowSpaceRunResult.Paused)
        val result = LowSpaceZipEngine(journal).resumePendingJob(expectedArchive = file, expectedDestination = dest)
        assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
        for ((name, expectedTime) in expected) {
            val out = File(dest, name)
            assertEquals("payload:$name", out.readText())
            if (expectedTime != null) assertEquals(name, if (out == existing) 2_000_000L else expectedTime, time(out))
        }
    }

    @Test fun sevenZStockFiletimeFixtureRestoresBeforeAndAfterUnixEpoch() {
        assumeTrue(RustBridge.isLoaded())
        // 7zz a -mx=0 mtime-filetime.7z *.txt. Four small files with explicit
        // mtimes (including pre-1970 and post-2038), independently checked with
        // stock 7zz l -slt and extraction. FILETIME resolution is 100 ns.
        val archive = tmp.newFile("times.7z").apply {
            writeBytes(checkNotNull(this@MoltRarSevenZFileTimesTest.javaClass.getResourceAsStream("/molt/mtime-filetime.7z"))
                .use { it.readBytes() })
        }
        val expected = mapOf("future" to 2_298_000_000_123L, "normal" to 1_704_164_645_123L,
            "odd" to 1_704_164_643_123L, "past" to -86_400_124L)
        val dest = tmp.newFolder()
        val result = LowSpaceZipEngine(tmp.newFolder()).run(archive, dest, deleteEmptyZip = false)
        assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
        expected.forEach { (name, ms) ->
            val out = File(dest, "$name.txt")
            assertEquals("$name-proof", out.readText())
            assertEquals(name, ms, time(out))
        }
    }
}
