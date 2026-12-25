package com.kerneldroid.karchiver.data.lowspace

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class MoltSfxZipTest {
    @get:Rule val tmp = TemporaryFolder()

    // Synthetic PE headers and one bounded raw section; never execute the prefix.
    private fun stub(): ByteArray {
        val bytes = ByteArray(1024)
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        b.putShort(0, 0x5a4d).putInt(60, 128)
        b.putInt(128, 0x00004550).putShort(132, 0x8664.toShort()).putShort(134, 1)
        b.putShort(148, 240).putShort(152, 0x020b)
        val section = 128 + 24 + 240
        b.putInt(section + 16, 512).putInt(section + 20, 512)
        "opaque executable prefix".toByteArray().copyInto(bytes, 512)
        return bytes
    }

    private fun payload(index: Int) = "member-data-$index".toByteArray()

    private fun prefixedZip(prefix: ByteArray, count: Int, absoluteOffsets: Boolean): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            repeat(count) { index ->
                zip.putNextEntry(ZipEntry("part-$index.txt"))
                zip.write(payload(index))
                zip.closeEntry()
            }
        }
        val raw = out.toByteArray()
        if (absoluteOffsets) {
            val b = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
            val eocd = raw.size - 22
            val cd = b.getInt(eocd + 16)
            var at = cd
            repeat(count) {
                assertEquals(0x02014b50, b.getInt(at))
                b.putInt(at + 42, b.getInt(at + 42) + prefix.size)
                at += 46 + (b.getShort(at + 28).toInt() and 0xffff) +
                    (b.getShort(at + 30).toInt() and 0xffff) + (b.getShort(at + 32).toInt() and 0xffff)
            }
            assertEquals(eocd, at)
            b.putInt(eocd + 16, cd + prefix.size)
        }
        return prefix + raw
    }

    private fun source(bytes: ByteArray) = object : RandomAccessSource {
        override val length = bytes.size.toLong()
        override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
            bytes.copyInto(buffer, dstOffset, offset.toInt(), offset.toInt() + count)
        }
        override fun close() = Unit
    }

    @Test fun preservesTheExactPeStubAndBothZipOffsetConventionsAcrossCuts() {
        val prefix = stub()
        val count = MoltBatchWindow.MAX_FILES + 1
        for (absolute in listOf(false, true)) {
            val archive = tmp.newFile("sfx-$absolute.zip").apply { writeBytes(prefixedZip(prefix, count, absolute)) }
            val dest = tmp.newFolder()
            val engine = LowSpaceZipEngine(tmp.newFolder())
            // Independent JDK reader verifies the input and each residual central directory.
            ZipFile(archive).use { assertEquals(count, it.size()) }
            val parsed = LowSpaceZipFormat.parse(source(archive.readBytes()))
            assertEquals(prefix.size.toLong(), parsed.leadingBytes)
            assertEquals(if (absolute) 0L else prefix.size.toLong(), parsed.offsetBase)
            val plan = engine.inspect(archive, dest)
            assertTrue(plan.toString(), plan.eligible)
            var pause = false
            val result = engine.run(archive, dest, onProgress = {
                if (it.phase == LowSpacePhase.SHRINKING) pause = true
            }, isCancelled = { pause })
            assertTrue(result.toString(), result is LowSpaceRunResult.Paused)
            assertArrayEquals(prefix, archive.readBytes().copyOf(prefix.size))
            ZipFile(archive).use { zip ->
                assertEquals(1, zip.size())
                assertArrayEquals(payload(0), zip.getInputStream(zip.getEntry("part-0.txt")).readBytes())
            }
            val resumed = engine.run(archive, dest, deleteEmptyZip = true)
            assertTrue(resumed.toString(), resumed is LowSpaceRunResult.Completed)
            assertFalse((resumed as LowSpaceRunResult.Completed).deletedEmptyZip)
            assertArrayEquals(prefix, archive.readBytes().copyOf(prefix.size))
            assertEquals(prefix.size.toLong() + 22, archive.length())
            ZipFile(archive).use { assertEquals(0, it.size()) }
            assertEquals(LowSpaceFailure.EMPTY, engine.inspect(archive, dest).failure)
            repeat(count) { index -> assertArrayEquals(payload(index), File(dest, "part-$index.txt").readBytes()) }
        }
    }

    @Test fun recoversOrRollsBackAnInterruptedFinalSfxCutWithoutDiscardingItsStub() {
        for (absolute in listOf(false, true)) for (rollback in listOf(false, true)) {
            val prefix = stub()
            val original = prefixedZip(prefix, 1, absolute)
            val archive = tmp.newFile("sfx-recovery-$absolute-$rollback.zip").apply { writeBytes(original) }
            val dest = tmp.newFolder()
            val data = payload(0)
            val output = File(dest, "part-0.txt").apply { writeBytes(data) }
            val dir = tmp.newFolder()
            val parsed = LowSpaceZipFormat.parse(source(original))
            val patch = parsed.buildTrailer(0)
            val size = prefix.size + patch.size
            val beforePatch = original.copyOfRange(prefix.size, size)
            val id = "${Files.getAttribute(archive.toPath(), "unix:dev")}:${Files.getAttribute(archive.toPath(), "unix:ino")}"
            val intent = CutIntent(
                archive.canonicalPath, dest.canonicalPath, id, false, prefix.size.toLong(),
                original.size.toLong(), size.toLong(), sha256Hex(beforePatch), sha256Hex(patch),
                sha256Hex(original.copyOfRange(size, original.size)), 0, 1, 1,
                (original.size - size).toLong(), patch, beforePatch, LowSpaceFormatKind.ZIP,
                listOf(CutOutput(output.name, false, data.size.toLong(), sha256Hex(data)))
            )
            LowSpaceZipJournal(dir).saveIntent(intent)
            RandomAccessFile(archive, "rw").use { file ->
                file.seek(prefix.size.toLong())
                file.write(patch, 0, patch.size / 2)
            }
            val engine = LowSpaceZipEngine(dir)
            if (rollback) {
                assertEquals(LowSpaceRecoveryResult.RolledBack, engine.rollbackPendingCut(archive, dest))
                assertArrayEquals(original, archive.readBytes())
            } else {
                val recovered = engine.resumePendingJob(expectedArchive = archive, expectedDestination = dest)
                assertTrue(recovered.toString(), recovered is LowSpaceRunResult.Completed)
                assertFalse((recovered as LowSpaceRunResult.Completed).deletedEmptyZip)
                assertArrayEquals(prefix + patch, archive.readBytes())
                ZipFile(archive).use { assertEquals(0, it.size()) }
            }
            assertEquals(LowSpacePendingStatus.None, engine.pendingJobStatus())
            assertArrayEquals(data, output.readBytes())
        }
    }

    @Test fun refusesUnrecognizedOrOverlappingPrefixesWithoutChangingAnything() {
        val malformed = listOf(
            ByteArray(1024) { 0x55 },
            stub().also { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putInt(128 + 24 + 240 + 16, 2048) }
        )
        for ((index, prefix) in malformed.withIndex()) for (absolute in listOf(false, true)) {
            val original = prefixedZip(prefix, 1, absolute)
            val archive = tmp.newFile("bad-$index-$absolute.zip").apply { writeBytes(original) }
            val dest = tmp.newFolder()
            val engine = LowSpaceZipEngine(tmp.newFolder())
            assertFalse(engine.inspect(archive, dest).eligible)
            val result = engine.run(archive, dest)
            assertTrue(result.toString(), result is LowSpaceRunResult.Failed)
            assertArrayEquals(original, archive.readBytes())
            assertTrue(dest.listFiles()!!.isEmpty())
            assertEquals(LowSpacePendingStatus.None, engine.pendingJobStatus())
        }
    }
}
