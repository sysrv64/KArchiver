package com.kerneldroid.karchiver.data.lowspace

import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Random
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Independent stock XZ encoder/decoder and real Molt transaction/child-JVM recovery. */
class MoltXzProjectionTest {
    @get:Rule val tmp = TemporaryFolder()
    private val chunks = (0..3).map { i -> ByteArray(256 * 1024).also { Random(85L + i).nextBytes(it) } }
    private val memberBytes = chunks[0].size + 512
    private fun tar(members: List<ByteArray> = chunks): ByteArray = ByteArrayOutputStream().apply {
        members.forEachIndexed { i, data ->
            val h = ByteArray(512)
            "member-$i".toByteArray().copyInto(h)
            fun octal(at: Int, width: Int, n: Int) {
                n.toString(8).padStart(width - 1, '0').toByteArray().copyInto(h, at)
            }
            octal(100, 8, 420); octal(108, 8, 0); octal(116, 8, 0)
            octal(124, 12, data.size); octal(136, 12, 0); h.fill(32, 148, 156)
            h[156] = 48; byteArrayOf(117,115,116,97,114,0,48,48).copyInto(h,257)
            octal(148, 7, h.sumOf { it.toInt() and 255 }); h[155] = 32
            write(h); write(data)
        }
        write(ByteArray(1024))
    }.toByteArray()

    private fun tools() {
        assumeTrue(LowSpaceRustBridge.isAvailable())
        assumeTrue(runCatching { ProcessBuilder("xz", "--version").start().waitFor() == 0 }.getOrDefault(false))
    }
    private fun xz(file: File, vararg options: String): ByteArray {
        val p = ProcessBuilder(listOf("xz") + options + listOf("--", file.path)).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        val bytes = p.inputStream.use { it.readBytes() }
        assertEquals(0, p.waitFor())
        return bytes
    }
    private fun archive(vararg flags: String, content: ByteArray = tar()): File {
        val input = File(tmp.newFolder(), "original.tar").apply { writeBytes(content) }
        return File(input.parentFile, "original.tar.xz").apply { writeBytes(xz(input, "-c", "-1", *flags)) }
    }
    private fun countBlocks(file: File): Int = xz(file, "--robot", "--list", "--verbose")
        .toString(Charsets.US_ASCII).lineSequence().count { it.startsWith("block\t") }
    private fun source(b: ByteArray) = object : RandomAccessSource {
        override val length = b.size.toLong()
        override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
            b.copyInto(buffer, dstOffset, offset.toInt(), offset.toInt() + count)
        }
        override fun close() = Unit
    }
    private fun cut(bytes: ByteArray) = MoltFrame.open(
        LowSpaceFormatKind.TAR_XZ, source(bytes), LowSpaceLimits()).use {
        it.frameCut(chunks.size, bytes.size.toLong())
    }

    @Test fun checkedSingleBlockAndMultiblockStockArchivesStayReadableAcrossProgressiveCuts() {
        tools()
        for ((single, options) in listOf(
            true to arrayOf("-T1", "--check=crc64"),
            true to arrayOf("-T1", "--check=sha256"),
            true to arrayOf("-T1", "--delta=dist=4", "--lzma2=dict=1MiB"),
            true to arrayOf("-T1", "--x86", "--lzma2=dict=1MiB"),
            false to arrayOf("-T2", "--check=crc32", "--block-size=$memberBytes"),
            false to arrayOf("-T2", "--check=crc64", "--block-size=262144", "--x86", "--lzma2=dict=1MiB")
        )) {
            val file = archive(*options)
            val original = file.readBytes()
            assertEquals(single, countBlocks(file) == 1)
            val c = checkNotNull(cut(original))
            assertTrue(c.retained in 1 until chunks.size)
            assertTrue(MoltXzProjection.validMarker(c.marker, c.boundary))
            assertFalse(MoltXzProjection.validMarker(c.marker, c.boundary + 1))
            val bad = c.marker.clone().also { it[it.size - 1] = 0 }
            assertFalse(MoltXzProjection.validMarker(bad, c.boundary))
            // Index/size and footer must refer to one stream, not slices of
            // two guessed archives. The native reader sees the same contents.
            val journal = tmp.newFolder(); val dest = tmp.newFolder()
            val engine = LowSpaceZipEngine(journal)
            val plan = engine.inspect(file, dest)
            assertTrue(plan.toString(), plan.eligible && plan.lowSpaceRequiredBytes < plan.normalRequiredBytes)
            val stop = AtomicBoolean()
            engine.committedOutputObserver = { stop.set(true) }
            val paused = engine.run(file, dest, deleteEmptyZip = false, isCancelled = stop::get)
            assertTrue(paused.toString(), paused is LowSpaceRunResult.Paused)
            val pending = checkNotNull(engine.loadPendingJob())
            assertEquals(c.retained, pending.remainingEntries)
            val remainder = file.readBytes()
            assertArrayEquals(original.copyOf(c.boundary.toInt()) + c.marker, remainder)
            assertArrayEquals(tar().copyOf(memberBytes * c.retained) + ByteArray(1024), xz(file, "-dc"))
            assertEquals((c.retained until chunks.size).map { "member-$it" }.toSet(), dest.list()!!.toSet())
            if (single) assertEquals(2, countBlocks(file))
            // Reject a modified retained byte before any subsequent cut.
            val tampered = remainder.clone().also { it[24] = (it[24].toInt() xor 1).toByte() }
            file.writeBytes(tampered)
            assertTrue(LowSpaceZipEngine(journal).resumePendingJob() is LowSpaceRunResult.Failed)
            assertArrayEquals(tampered, file.readBytes())
            assertEquals(c.retained, checkNotNull(engine.loadPendingJob()).remainingEntries)
            file.writeBytes(remainder)
            val done = LowSpaceZipEngine(journal).resumePendingJob()
            assertTrue(done.toString(), done is LowSpaceRunResult.Completed)
            chunks.forEachIndexed { i, b -> assertArrayEquals(b, File(dest, "member-$i").readBytes()) }
            assertArrayEquals(MoltFrame.trailer(LowSpaceFormatKind.TAR_XZ), file.readBytes())
        }
    }

    @Test fun earlierPlannedCutsSurviveReopeningASampledPrefix() {
        tools()
        val members = (0 until 45).map { ByteArray(32 * 1024).also { b -> Random(it.toLong()).nextBytes(b) } }
        val file = archive("-T2", "--block-size=${members[0].size + 512}", content = tar(members))
        val original = file.readBytes()
        val cuts = mutableListOf<MoltFrame.FrameCut>()
        MoltFrame.open(LowSpaceFormatKind.TAR_XZ, source(original), LowSpaceLimits()).use { proof ->
            var count = members.size; var size = original.size.toLong()
            while (true) {
                val next = proof.frameCut(count, size) ?: break
                cuts.add(next); count = next.retained; size = next.boundary + next.marker.size
            }
        }
        assertTrue("Expected actual sampling: ${cuts.size} cuts", cuts.size in 4..16)
        for (outer in listOf(cuts.first(), cuts[cuts.size / 2])) {
            val remainder = original.copyOf(outer.boundary.toInt()) + outer.marker
            MoltFrame.open(LowSpaceFormatKind.TAR_XZ, source(remainder), LowSpaceLimits()).use { reopened ->
                for (inner in cuts.filter { it.retained < outer.retained }) {
                    assertTrue("Lost planned cut ${inner.retained} after ${outer.retained}",
                        reopened.provesFrameCut(inner.retained, inner.boundary, inner.marker))
                }
            }
        }
    }

    @Test fun singleSizedOrUncheckedBlocksDoNotAcquireAnInteriorCut() {
        tools()
        for (opts in listOf(
            arrayOf("-T1", "--check=none"),
            arrayOf("-T2", "--block-size=8MiB")
        )) {
            val file = archive(*opts)
            assertEquals(1, countBlocks(file))
            assertNull(opts.joinToString(), cut(file.readBytes()))
        }
    }

    @Test fun tornXzChunkPatchRollsBackOrResumesWithoutLosingRetainedMembers() {
        tools()
        assumeTrue(System.getProperty("os.name") == "Linux")
        for ((mode, rollback) in listOf("torn" to true, "torn" to false, "after-truncate" to false)) {
            val file = archive("-T1", "--check=crc64")
            val original = file.readBytes()
            val c = checkNotNull(cut(original))
            val journal = tmp.newFolder(); val dest = tmp.newFolder()
            val proc = ProcessBuilder(File(System.getProperty("java.home"), "bin/java").path,
                "-Xmx256m", "-XX:ActiveProcessorCount=2", "-Djava.library.path=" + System.getProperty("java.library.path"),
                "-cp", System.getProperty("java.class.path"), MoltGzipRestartCrashChild::class.java.name,
                file.path, dest.path, journal.path, mode).redirectErrorStream(true).start()
            if (!proc.waitFor(90, TimeUnit.SECONDS)) { proc.destroyForcibly(); fail("XZ child timed out") }
            assertEquals(proc.inputStream.bufferedReader().readText(), 73, proc.exitValue())
            val engine = LowSpaceZipEngine(journal); val pending = checkNotNull(engine.loadPendingJob())
            assertEquals(MoltRecoveryStage.CUT_INTENT, pending.recoveryStage)
            assertEquals(c.retained, pending.remainingEntries)
            if (rollback) {
                assertEquals(LowSpaceRecoveryResult.RolledBack, engine.rollbackPendingCut(file, dest, pending.journalGeneration))
                assertArrayEquals(original, file.readBytes())
                assertTrue(engine.run(file, dest, deleteEmptyZip = false) is LowSpaceRunResult.Completed)
            } else {
                if (mode == "after-truncate")
                    assertArrayEquals(tar().copyOf(memberBytes * c.retained) + ByteArray(1024), xz(file, "-dc"))
                val done = engine.resumePendingJob(expectedGeneration = pending.journalGeneration)
                assertTrue(done.toString(), done is LowSpaceRunResult.Completed)
            }
            chunks.forEachIndexed { i, b -> assertArrayEquals(b, File(dest, "member-$i").readBytes()) }
            assertArrayEquals(MoltFrame.trailer(LowSpaceFormatKind.TAR_XZ), file.readBytes())
        }
    }
}
