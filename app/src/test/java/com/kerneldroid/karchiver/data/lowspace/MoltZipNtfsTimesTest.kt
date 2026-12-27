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
import java.util.zip.CRC32

class MoltZipNtfsTimesTest {
    @get:Rule val tmp = TemporaryFolder()
    private val epoch = 116_444_736_000_000_000L
    private fun little(size: Int) = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
    private fun tag(type: Int, bytes: ByteArray) = little(4).putShort(type.toShort()).putShort(bytes.size.toShort()).array() + bytes
    private fun attribute(ticks: Long) = tag(1, little(24).putLong(ticks).putLong(0).putLong(0).array())
    private fun ntfs(vararg attributes: ByteArray) = tag(0x000a,
        attributes.fold(ByteArray(4)) { out, attr -> out + attr })
    private fun ut(seconds: Long) = tag(0x5455, little(5).put(1).putInt(seconds.toInt()).array())
    private fun source(bytes: ByteArray) = object : RandomAccessSource {
        override val length = bytes.size.toLong()
        override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
            bytes.copyInto(buffer, dstOffset, offset.toInt(), offset.toInt() + count)
        }
        override fun close() = Unit
    }
    private fun time(file: File) = Files.getLastModifiedTime(file.toPath()).toMillis()

    // Construct local and central extras independently, including malformed
    // optional metadata a high-level ZIP library might normalize away.
    private data class Member(val name: String, val central: ByteArray, val local: ByteArray = byteArrayOf(), val expected: Long?)
    private fun archive(members: List<Member>): ByteArray {
        val body = ByteArrayOutputStream()
        val central = ByteArrayOutputStream()
        val dosDate = (44 shl 9) or (1 shl 5) or 2
        val dosTime = (3 shl 11) or (4 shl 5) or 2
        for (m in members) {
            val name = m.name.toByteArray(); val plain = "payload:${m.name}".toByteArray()
            val crc = CRC32().apply { update(plain) }.value.toInt()
            val offset = body.size()
            body.write(little(30).putInt(0x04034b50).putShort(20).putShort(0).putShort(0)
                .putShort(dosTime.toShort()).putShort(dosDate.toShort()).putInt(crc).putInt(plain.size).putInt(plain.size)
                .putShort(name.size.toShort()).putShort(m.local.size.toShort()).array())
            body.write(name); body.write(m.local); body.write(plain)
            central.write(little(46).putInt(0x02014b50).putShort(20).putShort(20).putShort(0).putShort(0)
                .putShort(dosTime.toShort()).putShort(dosDate.toShort()).putInt(crc).putInt(plain.size).putInt(plain.size)
                .putShort(name.size.toShort()).putShort(m.central.size.toShort()).putShort(0).putShort(0).putShort(0)
                .putInt(0).putInt(offset).array())
            central.write(name); central.write(m.central)
        }
        val end = little(22).putInt(0x06054b50).putShort(0).putShort(0).putShort(members.size.toShort())
            .putShort(members.size.toShort()).putInt(central.size()).putInt(body.size()).putShort(0).array()
        return body.toByteArray() + central.toByteArray() + end
    }

    @Test fun highPrecisionWinsOnlyWhenAllExplicitTimestampsAgree() {
        // More than 2^31 Unix seconds: FILETIME disambiguates legacy UT
        // without guessing from the unrelated DOS fallback date.
        val seconds = 2_298_000_000L
        val ms = seconds * 1000L + 123L
        val exact = epoch + seconds * 10_000_000L + 1_234_567L
        val same = ntfs(attribute(exact))
        val conflict = ntfs(attribute(exact + 20_000L))
        val members = listOf(
            Member("central", same, expected = ms), Member("local", byteArrayOf(), same, ms),
            Member("both", same, same, ms), Member("agrees", same, ut(seconds), ms),
            Member("disagrees", same, ut(seconds - 1), null), Member("conflicting-ntfs", same, conflict, null),
            Member("duplicate-field", same + same, expected = null),
            Member("duplicate-tag", ntfs(attribute(exact), attribute(exact)), expected = null),
            Member("truncated", ntfs(byteArrayOf(1, 0, 24, 0, 0)), expected = null),
            Member("outside-date-range", ntfs(attribute(Long.MAX_VALUE)), expected = null),
            Member("unknown-attribute", ntfs(tag(0x100, byteArrayOf(9, 8, 7)), attribute(exact)), expected = ms),
            Member("pre-epoch", ntfs(attribute(epoch - 1_234_567L)), ut(-1L), -124L)
        )
        val bytes = archive(members)
        val entries = LowSpaceZipFormat.parse(source(bytes)).physicalEntries
        assertEquals(members.associate { it.name to it.expected }, entries.associate { it.relativePath to it.modifiedMillis })
        assumeTrue(RustBridge.isLoaded())
        val file = tmp.newFile("ntfs.zip").apply { writeBytes(bytes) }
        val dest = tmp.newFolder()
        val existing = File(dest, "central").apply {
            writeText("payload:central"); Files.setLastModifiedTime(toPath(), FileTime.fromMillis(1_000_000L))
        }
        val result = LowSpaceZipEngine(tmp.newFolder()).run(file, dest, deleteEmptyZip = false)
        assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
        for (m in members) {
            val out = File(dest, m.name)
            assertEquals("payload:${m.name}", out.readText())
            if (m.expected != null) assertEquals(m.name, if (out == existing) 1_000_000L else m.expected, time(out))
        }
    }

    @Test fun stockSevenZipNtfsExtrasRestoreDatesBeforeAndAfterUnixEpoch() {
        assumeTrue(RustBridge.isLoaded())
        // Generated by 7zz a -tzip -mx=0 -mtm=on -mtc=on -mta=on.
        // All four entries have a genuine central-only NTFS extra field.
        val bytes = checkNotNull(javaClass.getResourceAsStream("/molt/mtime-ntfs.zip")).use { it.readBytes() }
        val file = tmp.newFile("stock-ntfs.zip").apply { writeBytes(bytes) }
        val dest = tmp.newFolder()
        val result = LowSpaceZipEngine(tmp.newFolder()).run(file, dest, deleteEmptyZip = false)
        assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
        val expected = mapOf("future" to 2_298_000_000_123L, "normal" to 1_704_164_645_123L,
            "odd" to 1_704_164_643_123L, "past" to -86_400_124L)
        for ((name, ms) in expected) {
            val out = File(dest, "$name.txt")
            assertEquals("$name-proof", out.readText()); assertEquals(name, ms, time(out))
        }
    }
}
