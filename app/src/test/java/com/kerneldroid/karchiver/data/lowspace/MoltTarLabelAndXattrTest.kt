package com.kerneldroid.karchiver.data.lowspace

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import java.util.zip.GZIPInputStream

class MoltTarLabelAndXattrTest {
    @get:Rule val temp = TemporaryFolder()

    private fun wrapped(resource: String) =
        requireNotNull(javaClass.getResourceAsStream("/molt/$resource.tar.gz")).use { it.readBytes() }

    private fun load(resource: String, compressed: Boolean = false): File {
        val bytes = wrapped(resource)
        val original = if (compressed) bytes else GZIPInputStream(bytes.inputStream()).use { it.readBytes() }
        return File(temp.newFolder(), if (compressed) "stock.tar.gz" else "stock.tar").apply { writeBytes(original) }.canonicalFile
    }

    private fun labelSize(resource: String) = if (resource.startsWith("gnu-")) 512 else 1024

    private fun verifyXattrOutputs(dest: File, resource: String) {
        if (resource.startsWith("libarchive")) {
            assertArrayEquals(ByteArray(100) { 'a'.code.toByte() }, File(dest, "prefix.dat").readBytes())
            val expected = ByteArray(65536)
            for (start in listOf(4096, 32768)) repeat(4096) { i ->
                expected[start + i] = (i * 17 + start / 4096).toByte()
            }
            assertArrayEquals(expected, File(dest, "subdir/sparse.bin").readBytes())
        } else {
            assertEquals("first payload\n", File(dest, "first.txt").readText())
            assertEquals("second payload\n", File(dest, "second.txt").readText())
        }
        assertEquals(2, dest.walkTopDown().count(File::isFile))
    }

    @Test fun stockGnuAndLibarchiveOpaqueBinaryXattrsDoNotBlockRegularAndSparsePayloads() {
        for (resource in listOf("pax-binary-xattr", "libarchive-binary-xattr-sparse")) {
            for (compressed in listOf(false, true)) {
                if (compressed && !LowSpaceRustBridge.isAvailable()) continue
                val source = load(resource, compressed)
                val dest = temp.newFolder()
                val engine = LowSpaceZipEngine(temp.newFolder())
                val plan = engine.inspect(source, dest)
                assertTrue("$resource / $compressed: $plan", plan.eligible)
                assertEquals(2, plan.fileCount)
                val result = engine.run(source, dest, deleteEmptyZip = false)
                assertTrue("$resource / $compressed: $result", result is LowSpaceRunResult.Completed)
                verifyXattrOutputs(dest, resource)
                assertArrayEquals(if (compressed) checkNotNull(MoltFrame.trailer(LowSpaceFormatKind.TAR_GZ)) else ByteArray(1024),
                    source.readBytes())
            }
        }
    }

    @Test fun stockGnuAndPaxVolumeLabelsSurvivePauseResumeAndDeleteEmptyRequest() {
        for (resource in listOf("gnu-label-70", "pax-label-70")) {
            val source = load(resource)
            val original = source.readBytes()
            val prefix = original.copyOf(labelSize(resource))
            val dest = temp.newFolder().canonicalFile
            val journal = temp.newFolder()
            val engine = LowSpaceZipEngine(journal)
            val plan = engine.inspect(source, dest)
            assertTrue(plan.toString(), plan.eligible && plan.retainsArchiveMetadata)
            assertEquals(70, plan.fileCount)
            var stop = false
            val result = engine.run(source, dest, deleteEmptyZip = true,
                onProgress = { if (it.phase == LowSpacePhase.SHRINKING) stop = true }, isCancelled = { stop })
            assertTrue(result.toString(), result is LowSpaceRunResult.Paused)
            assertEquals(64, (result as LowSpaceRunResult.Paused).filesDone)
            val remainder = source.readBytes()
            assertArrayEquals(original.copyOf(remainder.size - 1024), remainder.copyOf(remainder.size - 1024))
            val checkpoint = checkNotNull(LowSpaceZipJournal(journal).committedRecord())
            assertArrayEquals(prefix, checkpoint.prefix)
            assertFalse(checkpoint.job.deleteEmptyZip)
            assertEquals(6, checkpoint.job.remainingEntries)
            val complete = engine.resumePendingJob(expectedArchive = source, expectedDestination = dest)
            assertTrue(complete.toString(), complete is LowSpaceRunResult.Completed)
            assertFalse((complete as LowSpaceRunResult.Completed).deletedEmptyZip)
            assertEquals(70, complete.filesExtracted)
            for (i in 0 until 70) assertArrayEquals(ByteArray(13) { i.toByte() },
                File(dest, "entry-${i.toString().padStart(2, '0')}.txt").readBytes())
            assertArrayEquals(prefix + ByteArray(1024), source.readBytes())
            assertEquals(LowSpacePendingStatus.None, engine.pendingJobStatus())
        }
    }

    private data class Recovery(
        val source: File, val dest: File, val journal: File, val original: ByteArray, val intent: CutIntent
    )

    private fun prepare(resource: String): Recovery {
        val source = load(resource)
        val original = source.readBytes()
        val dest = temp.newFolder().canonicalFile
        val journal = temp.newFolder()
        val src = object : RandomAccessSource {
            override val length = original.size.toLong()
            override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
                original.copyInto(buffer, dstOffset, offset.toInt(), offset.toInt() + count)
            }
            override fun close() = Unit
        }
        val layout = LowSpaceTarFormat.parse(src)
        val retained = 6
        val boundary = layout.entries[retained].memberStartOffset.toInt()
        val patch = ByteArray(1024)
        val size = boundary + patch.size
        val before = original.copyOfRange(boundary, size)
        val outputs = layout.entries.drop(retained).map { member ->
            val bytes = original.copyOfRange(member.dataOffset.toInt(), (member.dataOffset + member.size).toInt())
            File(dest, member.relativePath).outputStream().use { it.write(bytes); it.fd.sync() }
            CutOutput(member.relativePath, false, member.size, sha256Hex(bytes))
        }
        val prefix = layout.tarLabelPrefix
        val intent = CutIntent(source.path, dest.path, directNamedIdentity(source).toString(), false,
            boundary.toLong(), original.size.toLong(), size.toLong(), sha256Hex(before), sha256Hex(patch),
            sha256Hex(original.copyOfRange(size, original.size)), retained, outputs.size, layout.entries.size,
            (original.size-size).toLong(), patch, before, formatKind = LowSpaceFormatKind.TAR, outputs = outputs,
            prefix = prefix, oldPrefix = prefix, cumulativeOutputBytes = outputs.sumOf { it.length })
        LowSpaceZipJournal(journal).saveIntent(intent)
        return Recovery(source, dest, journal, original, intent)
    }

    @Test fun exactLabelAndPaxBytesAreRetainedOnTornCutRecoveryOrRollback() {
        for (resource in listOf("gnu-label-70", "pax-label-70")) {
            for (rollback in listOf(false, true)) {
                val f = prepare(resource)
                RandomAccessFile(f.source, "rw").use {
                    it.seek(f.intent.boundary)
                    it.write(f.intent.patch, 0, f.intent.patch.size / 2)
                    it.fd.sync()
                }
                val engine = LowSpaceZipEngine(f.journal)
                if (rollback) {
                    assertEquals(LowSpaceRecoveryResult.RolledBack, engine.rollbackPendingCut(f.source, f.dest))
                    assertArrayEquals(f.original, f.source.readBytes())
                } else {
                    val result = engine.resumePendingJob(expectedArchive = f.source, expectedDestination = f.dest)
                    assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
                    assertArrayEquals(f.intent.prefix + ByteArray(1024), f.source.readBytes())
                }
            }
        }
    }

    @Test fun changedLabelAndCompressedLabelAreRefusedWithoutDiscardingMetadata() {
        for (resource in listOf("gnu-label-70", "pax-label-70")) {
            val f = prepare(resource)
            // Replace only the archive label with another well-formed,
            // same-length label. It must parse normally without an existing
            // WAL, but cannot authorize the prior recorded cut.
            val replacement = f.original.copyOf()
            if (resource.startsWith("gnu-")) {
                replacement[0] = 'N'.code.toByte()
                replacement.fill(' '.code.toByte(), 148, 156)
                val checksum = replacement.take(512).sumOf { it.toInt() and 0xff }
                ("%06o".format(checksum) + "\u0000 ").toByteArray(Charsets.US_ASCII).copyInto(replacement, 148)
            } else {
                val label = "Molt ordinary backup".toByteArray(Charsets.US_ASCII)
                val at = (512 until labelSize(resource) - label.size).first { offset ->
                    replacement.copyOfRange(offset, offset + label.size).contentEquals(label)
                }
                replacement[at] = 'N'.code.toByte()
            }
            f.source.outputStream().use { it.write(replacement); it.fd.sync() }
            val changed = f.source.readBytes()
            assertTrue(LowSpaceZipEngine(temp.newFolder()).inspect(f.source, f.dest).eligible)
            assertTrue(LowSpaceZipEngine(f.journal).resumePendingJob(expectedArchive = f.source,
                expectedDestination = f.dest) is LowSpaceRunResult.Failed)
            assertArrayEquals(changed, f.source.readBytes())
            if (LowSpaceRustBridge.isAvailable()) {
                val compressed = load(resource, true)
                val original = compressed.readBytes()
                val dest = temp.newFolder()
                val engine = LowSpaceZipEngine(temp.newFolder())
                assertFalse(engine.inspect(compressed, dest).eligible)
                assertTrue(engine.run(compressed, dest) is LowSpaceRunResult.Failed)
                assertTrue(dest.listFiles()!!.isEmpty())
                assertArrayEquals(original, compressed.readBytes())
            }
        }
    }
}
