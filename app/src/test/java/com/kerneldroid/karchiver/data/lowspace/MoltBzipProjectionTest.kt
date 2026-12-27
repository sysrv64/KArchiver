package com.kerneldroid.karchiver.data.lowspace

import com.kerneldroid.karchiver.data.RustBridge
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The fixture is one stock bzip2 -1 stream, not several joined streams. */
class MoltBzipProjectionTest {
    @get:Rule val tmp = TemporaryFolder()
    private val bytes get() = checkNotNull(javaClass.getResourceAsStream("/molt/bit-blocks.tar.bz2")).use { it.readBytes() }
    private fun payload(index: Int): ByteArray {
        var x = index + 1
        val pattern = ByteArray(4096) {
            x = x xor (x shl 13); x = x xor (x ushr 17); x = x xor (x shl 5)
            x.toByte()
        }
        return ByteArray(24576) { pattern[it % pattern.size] }
    }
    private fun nativeTar(packed: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        val frames = LongArray(9)
        assertTrue(RustBridge.lowspaceStreamFrameRestarts(packed.inputStream(), out, 2, frames))
        assertEquals("the retained archive is one complete BZIP2 stream", 1L, frames[0])
        return out.toByteArray()
    }

    @Test fun threeBitCutsKeepExactlyTheOriginalTarPrefixAndSingleStream() {
        assumeTrue(LowSpaceRustBridge.isAvailable())
        val source = bytes
        val full = nativeTar(source)
        val expected = listOf(13 to 90008, 9 to 58484, 5 to 28491)
        val dir = tmp.newFolder()
        val archive = File(dir, "one.tar.bz2").apply { writeBytes(source) }
        val dest = File(dir, "out").apply { mkdir() }
        val journal = File(dir, "wal").apply { mkdir() }
        val old = LowSpaceZipEngine(journal).inspect(archive, dest)
        assertTrue(old.toString(), old.eligible && old.lowSpaceRequiredBytes < old.normalRequiredBytes)
        for ((i, cut) in expected.withIndex()) {
            val engine = LowSpaceZipEngine(journal)
            val stop = AtomicBoolean()
            engine.committedOutputObserver = { if (File(dest, "part-${cut.first}.dat").isFile) stop.set(true) }
            val result = if (i == 0) engine.run(archive, dest, false, isCancelled = stop::get)
                else engine.resumePendingJob(isCancelled = stop::get)
            assertTrue(result.toString(), result is LowSpaceRunResult.Paused)
            val (n, packed) = cut
            val pending = checkNotNull(engine.loadPendingJob())
            assertEquals(MoltRecoveryStage.COMMITTED_REMAINDER, pending.recoveryStage)
            assertEquals(n, pending.remainingEntries)
            val projected = archive.readBytes()
            assertTrue(projected.size < source.size)
            assertArrayEquals(source.copyOf(packed), projected.copyOf(packed))
            // The compressor ended the retained data on bit 5, 5 and 2,
            // respectively. The upper bits of the shared byte are untouched.
            val keepMask = if (n == 5) 0xc0 else 0xf8
            assertEquals(source[packed].toInt() and keepMask, projected[packed].toInt() and keepMask)
            val keptTar = full.copyOf(n * (24576 + 512)) + ByteArray(1024)
            assertArrayEquals(keptTar, nativeTar(projected))
            // Optional independent stock witness for host CI; Android builds
            // do not bundle a bzip2 executable.
            System.getProperty("molt.test.bzip2")?.let { binary ->
                val reader = ProcessBuilder(binary, "-dc", archive.path).start()
                val unpacked = reader.inputStream.use { it.readBytes() }
                assertEquals(reader.errorStream.bufferedReader().use { it.readText() }, 0, reader.waitFor())
                assertArrayEquals(keptTar, unpacked)
            }
            for (idx in n until 14) assertArrayEquals(payload(idx), File(dest, "part-$idx.dat").readBytes())
        }
        val result = LowSpaceZipEngine(journal).resumePendingJob()
        assertTrue(result.toString(), result is LowSpaceRunResult.Completed && result.filesExtracted == 14)
        for (i in 0 until 14) assertArrayEquals(payload(i), File(dest, "part-$i.dat").readBytes())
        assertArrayEquals(MoltFrame.trailer(LowSpaceFormatKind.TAR_BZ2), archive.readBytes())
    }

    @Test fun levelNineCarriesTwoHundredKiBAcrossNonalignedMember() {
        assumeTrue(LowSpaceRustBridge.isAvailable())
        val packed = checkNotNull(javaClass.getResourceAsStream("/molt/wide-bit-blocks.tar.bz2")).use { it.readBytes() }
        val full = nativeTar(packed)
        val archive = File(tmp.newFolder(), "wide.tar.bz2").apply { writeBytes(packed) }
        val dest = tmp.newFolder()
        val journal = tmp.newFolder()
        val engine = LowSpaceZipEngine(journal)
        val pause = AtomicBoolean()
        engine.committedOutputObserver = { pause.set(true) }
        val result = engine.run(archive, dest, false, isCancelled = pause::get)
        assertTrue(result.toString(), result is LowSpaceRunResult.Paused)
        val pending = checkNotNull(engine.loadPendingJob())
        assertEquals(8, pending.remainingEntries)
        // Eight padded USTAR records. The immutable part ends at bit
        // 75745:3, 201950 decoded bytes before this member boundary.
        val expected = full.copyOf(8 * 250880) + ByteArray(1024)
        assertArrayEquals(expected, nativeTar(archive.readBytes()))
        System.getProperty("molt.test.bzip2")?.let { binary ->
            val check = ProcessBuilder(binary, "-dc", archive.path).start()
            val actual = check.inputStream.use { it.readBytes() }
            assertEquals(0, check.waitFor())
            assertArrayEquals(expected, actual)
        }
        assertTrue(LowSpaceZipEngine(journal).resumePendingJob() is LowSpaceRunResult.Completed)
        for (i in 0 until 11)
            assertArrayEquals(full.copyOfRange(i * 250880 + 512, i * 250880 + 512 + 250123),
                File(dest, "part-$i.dat").readBytes())
    }

    @Test fun realTornBitMarkerRestoresOrReplaysAndRejectsChangedPrefix() {
        assumeTrue(LowSpaceRustBridge.isAvailable() && System.getProperty("os.name") == "Linux")
        for (rollback in listOf(true, false)) {
            val original = bytes
            val archive = File(tmp.newFolder(), "one.tar.bz2").apply { writeBytes(original) }
            val dest = tmp.newFolder()
            val journal = tmp.newFolder()
            val child = ProcessBuilder(File(System.getProperty("java.home"), "bin/java").path,
                "-Xmx256m", "-XX:ActiveProcessorCount=2",
                "-Djava.library.path=" + System.getProperty("java.library.path"),
                "-cp", System.getProperty("java.class.path"), MoltGzipRestartCrashChild::class.java.name,
                archive.path, dest.path, journal.path, "torn").redirectErrorStream(true).start()
            if (!child.waitFor(90, TimeUnit.SECONDS)) { child.destroyForcibly(); fail("Torn cut timed out") }
            assertEquals(child.inputStream.bufferedReader().use { it.readText() }, 73, child.exitValue())
            val engine = LowSpaceZipEngine(journal)
            val pending = checkNotNull(engine.loadPendingJob())
            assertEquals(MoltRecoveryStage.CUT_INTENT, pending.recoveryStage)
            assertEquals(13, pending.remainingEntries)
            assertArrayEquals(payload(13), File(dest, "part-13.dat").readBytes())
            val torn = archive.readBytes()
            val bad = torn.clone().apply { this[40] = (this[40].toInt() xor 1).toByte() }
            archive.writeBytes(bad)
            assertTrue(engine.resumePendingJob() is LowSpaceRunResult.Failed)
            assertArrayEquals(bad, archive.readBytes())
            archive.writeBytes(torn)
            // Corruption of either durable patch must not be mistaken for
            // a recoverable torn write to the archive itself.
            for (name in listOf("low-space-zip.patch", "low-space-zip.oldpatch")) {
                val patch = File(journal, name)
                val good = patch.readBytes()
                assertTrue(good.size > MoltFrame.maxLabelTrailer)
                patch.writeBytes(good.clone().apply { this[lastIndex / 2] = (this[lastIndex / 2].toInt() xor 1).toByte() })
                assertTrue(engine.resumePendingJob() is LowSpaceRunResult.Failed)
                assertArrayEquals(torn, archive.readBytes())
                patch.writeBytes(good)
            }
            if (rollback) {
                assertEquals(LowSpaceRecoveryResult.RolledBack,
                    engine.rollbackPendingCut(archive, dest, pending.journalGeneration))
                assertArrayEquals(original, archive.readBytes())
            }
            val done = if (rollback) engine.run(archive, dest, false) else engine.resumePendingJob()
            assertTrue(done.toString(), done is LowSpaceRunResult.Completed)
            for (i in 0 until 14) assertArrayEquals(payload(i), File(dest, "part-$i.dat").readBytes())
        }
    }

    @Test fun exactRecordCutsRoundTripAtAllEightBitAlignments() {
        assumeTrue(LowSpaceRustBridge.isAvailable())
        val packed = checkNotNull(javaClass.getResourceAsStream("/molt/all-bit-offsets.tar.bz2")).use { it.readBytes() }
        val src = object : RandomAccessSource {
            override val length = packed.size.toLong()
            override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
                packed.copyInto(buffer, dstOffset, offset.toInt(), offset.toInt() + count)
            }
            override fun close() = Unit
        }
        val full = nativeTar(packed)
        MoltFrame.open(LowSpaceFormatKind.TAR_BZ2, src, LowSpaceLimits()).use { proof ->
            var length = src.length
            for (n in 8 downTo 1) {
                val cut = checkNotNull(proof.frameCut(n + 1, length))
                assertEquals(n, cut.retained)
                val rem = packed.copyOf(cut.boundary.toInt()) + cut.marker
                val expected = full.copyOf(n * 1536) + ByteArray(1024)
                assertArrayEquals("boundary bit ${n - 1}", expected, nativeTar(rem))
                length = rem.size.toLong()
            }
        }
    }

    @Test fun corruptBlockCrcDoesNotStageOrChangeSource() {
        assumeTrue(LowSpaceRustBridge.isAvailable())
        val bad = bytes.apply { this[10] = (this[10].toInt() xor 1).toByte() }
        val archive = File(tmp.newFolder(), "bad.tar.bz2").apply { writeBytes(bad) }
        val dest = tmp.newFolder()
        val engine = LowSpaceZipEngine(tmp.newFolder())
        assertFalse(engine.inspect(archive, dest).eligible)
        assertTrue(engine.run(archive, dest, false) is LowSpaceRunResult.Failed)
        assertArrayEquals(bad, archive.readBytes())
        assertTrue(dest.list()!!.isEmpty())
    }
}
