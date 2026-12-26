package com.kerneldroid.karchiver.data.lowspace

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.zip.CRC32

/** Independent stored-record fixtures, including WinRAR's reserved, padded zero locator. */
class MoltRarMetadataTest {
    @get:Rule val tmp = TemporaryFolder()
    private val signature = byteArrayOf(82, 97, 114, 33, 26, 7, 1, 0)
    private val trailer = byteArrayOf(25, -78, 58, 53, 3, 5, 0, 0)
    private fun vint(input: Int): ByteArray {
        var n = input
        return buildList<Byte> {
            do {
                val group = n and 127
                n = n ushr 7
                add((if (n == 0) group else 128 or group).toByte())
            } while (n != 0)
        }.toByteArray()
    }
    private fun word(value: Long) = ByteArray(4) { (value ushr (it * 8)).toByte() }
    private fun crc(bytes: ByteArray) = CRC32().apply { update(bytes) }.value
    private fun header(data: ByteArray): ByteArray = (vint(data.size) + data).let { word(crc(it)) + it }
    private fun main(locator: Int = 0): ByteArray =
        signature + header(byteArrayOf(1, 5, 6, 0, 5, 1, 1, -128, -128, locator.toByte()))

    private fun service(content: ByteArray, name: String = "CMT", flags: Int = 2,
                        extra: ByteArray = byteArrayOf(), checksum: Long = crc(content)): ByteArray {
        val fields = byteArrayOf(3, flags.toByte()) +
            (if (flags and 1 == 0) byteArrayOf() else vint(extra.size)) +
            vint(content.size) + byteArrayOf(4) + vint(content.size) + byteArrayOf(0) +
            word(checksum) + byteArrayOf(0, 0) + vint(name.length) + name.toByteArray() + extra
        return header(fields) + content
    }

    private fun entry(path: String, data: ByteArray = "ok".toByteArray(), dir: Boolean = false,
                      host: Int = 0, attrs: Int = if (dir) 16 else 32, checksum: Long = crc(data),
                      compression: Int = 0, extra: ByteArray = byteArrayOf(), unpacked: Int = data.size): ByteArray {
        val flags = if (extra.isEmpty()) 2 else 3
        return header(byteArrayOf(2, flags.toByte()) + (if (flags == 3) vint(extra.size) else byteArrayOf()) +
            vint(data.size) + byteArrayOf(if (dir) 5 else 4) + vint(unpacked) + vint(attrs) +
            word(checksum) + vint(compression) + vint(host) + vint(path.toByteArray().size) + path.toByteArray() + extra) + data
    }

    @Test fun preservesArchiveMetadataOnPauseAndFinalCutEvenWhenDeletingEmptyContainers() {
        val comment = "В архиве\n".repeat(400).toByteArray()
        val marker = service("rars/test".toByteArray(), "RARS", 6)
        for (delete in listOf(false, true)) {
            val metadata = byteArrayOf(2, 3, 3) + "rar".toByteArray() + ByteArray(8)
            val extra = byteArrayOf(5, 1, 1, -128, -128, 0) + vint(metadata.size) + metadata
            val mainWithMetadata = signature + header(byteArrayOf(1, 5, extra.size.toByte(), 0) + extra)
            val prefix = mainWithMetadata + marker + service(comment, flags = 3, extra = byteArrayOf(1, 7))
            val archive = tmp.newFile().apply {
                outputStream().use { out ->
                    out.write(prefix)
                    repeat(70) { out.write(entry("nested/$it")) }
                    out.write(trailer)
                }
            }
            val dest = tmp.newFolder()
            val journal = tmp.newFolder()
            val engine = LowSpaceZipEngine(journal)
            val plan = engine.inspect(archive, dest)
            assertEquals(plan.toString(), 70, plan.fileCount)
            var stop = false
            val paused = engine.run(archive, dest, delete, onProgress = {
                if (it.phase == LowSpacePhase.SHRINKING) stop = true
            }, isCancelled = { stop })
            assertTrue(paused.toString(), paused is LowSpaceRunResult.Paused)
            assertArrayEquals(prefix, archive.readBytes().copyOf(prefix.size))
            val reopened = LowSpaceZipEngine(journal)
            assertEquals(6, reopened.inspect(archive, dest).fileCount)
            val result = reopened.resumePendingJob(expectedArchive = archive, expectedDestination = dest)
            assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
            assertFalse((result as LowSpaceRunResult.Completed).deletedEmptyZip)
            assertArrayEquals(prefix + trailer, archive.readBytes())
            repeat(70) { assertEquals("ok", File(dest, "nested/$it").readText()) }
            assertFalse(File(dest, "CMT").exists())
        }
    }

    @Test fun deletesOnlyLocatorOnlyEmptyArchiveWhenRequested() {
        val locator = byteArrayOf(12, 1, 1) + ByteArray(9) { 0x80.toByte() } + byteArrayOf(0)
        val main = signature + header(byteArrayOf(1, 5, locator.size.toByte(), 0) + locator)
        val archive = tmp.newFile().apply { writeBytes(main + entry("ok") + trailer) }
        val dest = tmp.newFolder()
        val engine = LowSpaceZipEngine(tmp.newFolder())
        val result = engine.run(archive, dest, true)
        assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
        assertTrue((result as LowSpaceRunResult.Completed).deletedEmptyZip)
        assertFalse(archive.exists())
        assertEquals("ok", File(dest, "ok").readText())
    }

    @Test fun refusesOversizedDictionaryBeforeIndependentTailIsPublished() {
        org.junit.Assume.assumeTrue(LowSpaceRustBridge.isAvailable())
        // Existing RAR5 level-3 test stream, reframed with a declared dictionary.
        val packed = "c2811934433fb224aecb8d2607d9435fea4a0e173abf81e264da8bc0"
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val plain = "hello molt!".repeat(200).toByteArray()
        val archive = tmp.newFile()
        val dest = tmp.newFolder()
        val engine = LowSpaceZipEngine(tmp.newFolder())
        fun first(compression: Int) = entry("first", packed, checksum = crc(plain),
            compression = compression, unpacked = plain.size)
        // One batch of later, valid records could otherwise be removed before the
        // native reader refuses the first entry's 128 MiB dictionary.
        val basic = signature + header(byteArrayOf(1, 0, 0))
        val suffix = (1..70).fold(byteArrayOf()) { records, i -> records + entry("later/$i") }
        for (info in listOf((10 shl 10) or 384, 1 or (9 shl 10) or (1 shl 15) or 384)) {
            val original = basic + first(info) + suffix + trailer
            archive.writeBytes(original)
            assertEquals(LowSpaceFailure.UNSUPPORTED_METHOD, engine.inspect(archive, dest).failure)
            val failed = engine.run(archive, dest) as LowSpaceRunResult.Failed
            assertEquals(LowSpaceFailure.UNSUPPORTED_METHOD, failed.failure)
            assertArrayEquals(original, archive.readBytes())
            assertTrue(dest.listFiles()!!.isEmpty())
        }
        // At the 64 MiB dictionary ceiling, the same compressed payload decodes.
        archive.writeBytes(basic + first((9 shl 10) or 384) + trailer)
        val complete = engine.run(archive, dest, false)
        assertTrue(complete.toString(), complete is LowSpaceRunResult.Completed)
        assertArrayEquals(plain, File(dest, "first").readBytes())
    }

    @Test fun recoverAfterPartialEndHeaderWriteOrRejectChangedComment() {
        for (action in listOf("resume", "rollback", "tamper")) {
            val prefix = main() + service("version A".toByteArray())
            val original = prefix + entry("nested/file") + trailer
            val destination = tmp.newFolder()
            val source = File(tmp.root, "actor-$action.rar")
            val access = object : LowSpaceArchiveAccess {
                var bytes = original.clone()
                var interrupt = true
                override val archive = source
                override val inode = 123L
                override val device = (Files.getAttribute(destination.toPath(), "unix:dev") as Number).toLong()
                override val identity = "test:$device:$inode"
                override val length get() = bytes.size.toLong()
                override fun verifyNamedSource() = true
                override fun close() = Unit
                override fun sync() = Unit
                override fun truncate(newLength: Long) { bytes = bytes.copyOf(newLength.toInt()) }
                override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
                    bytes.copyInto(buffer, dstOffset, offset.toInt(), offset.toInt() + count)
                }
                override fun writeFully(offset: Long, buffer: ByteArray, srcOffset: Int, count: Int) {
                    val n = if (interrupt) minOf(3, count) else count
                    buffer.copyInto(bytes, offset.toInt(), srcOffset, srcOffset + n)
                    if (interrupt) {
                        interrupt = false
                        throw IOException("Simulated interruption after journal publication")
                    }
                }
            }
            val journal = tmp.newFolder()
            val engine = LowSpaceZipEngine(journal, archiveAccess = access)
            assertTrue(engine.run(source, destination, false) is LowSpaceRunResult.Failed)
            assertNotNull(engine.loadPendingJob())
            val reopened = LowSpaceZipEngine(journal, archiveAccess = access)
            if (action == "rollback") {
                assertEquals(LowSpaceRecoveryResult.RolledBack, reopened.rollbackPendingCut(source, destination))
                assertArrayEquals(original, access.bytes)
            } else {
                if (action == "tamper") {
                    // Valid header CRC, valid data CRC, identical geometry, different content.
                    (main() + service("version B".toByteArray())).copyInto(access.bytes)
                }
                val before = access.bytes.clone()
                val recovered = reopened.resumePendingJob(expectedArchive = source, expectedDestination = destination)
                if (action == "tamper") {
                    assertTrue(recovered.toString(), recovered is LowSpaceRunResult.Failed)
                    assertArrayEquals(before, access.bytes)
                } else {
                    assertTrue(recovered.toString(), recovered is LowSpaceRunResult.Completed)
                    assertArrayEquals(prefix + trailer, access.bytes)
                }
            }
            assertEquals("ok", File(destination, "nested/file").readText())
        }
    }

    @Test fun acceptsZeroPayloadDirectoryMarkedSolidOnlyInSolidArchive() {
        val dir = entry("dir", byteArrayOf(), dir = true, compression = 64)
        val file = entry("dir/file")
        val archive = tmp.newFile()
        val dest = tmp.newFolder()
        val engine = LowSpaceZipEngine(tmp.newFolder())
        val solidMain = signature + header(byteArrayOf(1, 0, 4))
        val cases = listOf(
            signature + header(byteArrayOf(1, 0, 0)) + file + dir + trailer,
            solidMain + file + entry("dir", "x".toByteArray(), dir = true, compression = 64) + trailer,
            solidMain + file + entry("dir", byteArrayOf(), dir = true, compression = 64 or 128) + trailer
        )
        for (bad in cases) {
            archive.writeBytes(bad)
            assertFalse(engine.inspect(archive,dest).eligible)
            assertTrue(engine.run(archive,dest) is LowSpaceRunResult.Failed)
            assertArrayEquals(bad,archive.readBytes())
            assertTrue(dest.listFiles()!!.isEmpty())
        }
        archive.writeBytes(solidMain + file + dir + trailer)
        assertTrue(engine.inspect(archive,dest).eligible)
        val done = engine.run(archive,dest,false)
        assertTrue(done.toString(),done is LowSpaceRunResult.Completed)
        assertEquals("ok",File(dest,"dir/file").readText())
    }

    @Test fun rejectsAmbiguousMetadataBeforeCutOrPublication() {
        val note = "note".toByteArray()
        val file = entry("file")
        val empty = byteArrayOf()
        val oversized = byteArrayOf(12, 1, 1) + ByteArray(9) { 0x80.toByte() } + byteArrayOf(1)
        val badLayouts = listOf(
            signature + header(byteArrayOf(1, 5, oversized.size.toByte(), 0) + oversized) + file,
            main(1) + file,
            main() + service(note, name = "QO") + file,
            main() + service(note) + service(note) + file,
            main() + file + service(note),
            main() + service(note, checksum = 123) + file,
            main() + service(byteArrayOf(-1)) + file,
            main() + service(ByteArray(65537)) + file,
            main() + service(note, flags = 3, extra = byteArrayOf(2, 7, 1)) + file,
            main() + entry("dir", empty, dir = true, checksum = 1),
            main() + entry("dir", empty, dir = true, extra = byteArrayOf(34, 2, 0) + ByteArray(32)),
            main() + entry("file", attrs = 16),
            main() + entry("regular/"),
            main() + entry("literal\\backslash", host = 1, attrs = 0x81a4),
            main() + entry("file", compression = 2),
            main() + entry("file", extra = byteArrayOf(2, 3, 3)), // missing mtime seconds
            main() + entry("file", extra = byteArrayOf(10, 3, 19) + word(0) + word(1_000_000_000L))
        )
        val archive = tmp.newFile()
        val dest = tmp.newFolder()
        val engine = LowSpaceZipEngine(tmp.newFolder())
        for ((index, bad) in badLayouts.withIndex()) {
            val original = bad + trailer
            archive.writeBytes(original)
            assertFalse("layout $index accepted", engine.inspect(archive, dest).eligible)
            assertTrue(engine.run(archive, dest) is LowSpaceRunResult.Failed)
            assertArrayEquals(original, archive.readBytes())
            assertTrue(dest.listFiles()!!.isEmpty())
        }
        val emptyBlake = "dd0e891776933f43c7d032b08a917e25741f8aa9a12c12e1cac8801500f2ca4f"
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        archive.writeBytes(main() + entry("dir", empty, dir = true, extra = byteArrayOf(34, 2, 0) + emptyBlake) +
            entry("dir/ok", extra = byteArrayOf(10, 3, 19) + word(100) + word(999_999_999L)) + trailer)
        val good = engine.run(archive, dest, false)
        assertTrue(good.toString(), good is LowSpaceRunResult.Completed)
        assertArrayEquals(main() + trailer, archive.readBytes())
        assertEquals("ok", File(dest, "dir/ok").readText())
    }
}
