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

/** Exercise the actual estimator, destructive cut, recovery journal and host JNI decoder. */
class MoltTarRestartTest {
    @get:Rule val tmp = TemporaryFolder()
    private fun fixture(name: String) = checkNotNull(javaClass.getResourceAsStream("/molt/$name")).use { it.readBytes() }
    private fun payload(i: Int): ByteArray {
        var x = i + 1
        val pattern = ByteArray(8192) {
            x = x xor (x shl 13); x = x xor (x ushr 17); x = x xor (x shl 5)
            x.toByte()
        }
        return ByteArray(16384) { pattern[it % pattern.size] }
    }
    private val cases = listOf(
        "restart-frames.tar.bz2" to LowSpaceFormatKind.TAR_BZ2,
        "restart-frames.tar.xz" to LowSpaceFormatKind.TAR_XZ,
        "restart-frames.tar.zst" to LowSpaceFormatKind.TAR_ZST,
        "restart-frames.tar.lz4" to LowSpaceFormatKind.TAR_LZ4,
        "restart-blocks.tar.zst" to LowSpaceFormatKind.TAR_ZST,
        "carry-blocks.tar.zst" to LowSpaceFormatKind.TAR_ZST,
        "carry-blocks.tar.gz" to LowSpaceFormatKind.TAR_GZ
    )

    @Test fun eachNativeOffsetDecodesExactlyOneCompleteStream() {
        assumeTrue(LowSpaceRustBridge.isAvailable())
        for ((i, ext) in listOf("bz2", "xz", "zst", "lz4").withIndex()) {
            val original = fixture("restart-frames.tar.$ext")
            val index = LongArray(7)
            val full = ByteArrayOutputStream()
            assertTrue(ext, RustBridge.lowspaceStreamFrameRestarts(original.inputStream(), full, i + 2, index))
            assertEquals(ext, 3L, index[0])
            val expected = full.toByteArray()
            repeat(3) { j ->
                val start = index[1 + j * 2].toInt()
                val end = if (j == 2) original.size else index[3 + j * 2].toInt()
                val ds = index[2 + j * 2].toInt()
                val de = if (j == 2) expected.size else index[4 + j * 2].toInt()
                assertEquals(ext, j * (16384 + 512), ds)
                assertEquals(ext, (j + 1) * (16384 + 512) + (if (j == 2) 1024 else 0), de)
                val one = LongArray(3)
                val out = ByteArrayOutputStream()
                assertTrue(ext, RustBridge.lowspaceStreamFrameRestarts(original.inputStream(start, end - start), out, i + 2, one))
                assertArrayEquals(ext, longArrayOf(1, 0, 0), one)
                assertArrayEquals(ext, expected.copyOfRange(ds, de), out.toByteArray())
            }
        }
    }

    @Test fun witnessedSuffixLeavesAValidRemainderAndResumesAfterProcessRestart() {
        assumeTrue(LowSpaceRustBridge.isAvailable())
        for ((name, kind) in cases) {
            val journal = tmp.newFolder()
            val dest = tmp.newFolder()
            val archive = File(tmp.newFolder(), name).apply { writeBytes(fixture(name)) }
            val engine = LowSpaceZipEngine(journal)
            val plan = engine.inspect(archive, dest)
            assertTrue("$name $plan", plan.eligible)
            assertEquals(kind, plan.formatKind)
            assertTrue("$name $plan", plan.lowSpaceRequiredBytes < plan.normalRequiredBytes)
            val pause = AtomicBoolean()
            engine.committedOutputObserver = { pause.set(true) }
            val first = engine.run(archive, dest, deleteEmptyZip = false, isCancelled = pause::get)
            assertTrue("$name $first", first is LowSpaceRunResult.Paused)
            assertEquals(setOf("part-2.dat"), dest.list()!!.toSet())
            assertArrayEquals(payload(2), File(dest, "part-2.dat").readBytes())
            val marker = when (name) {
                "restart-blocks.tar.zst" -> MoltZstdProjection.endBlock
                "carry-blocks.tar.zst" -> MoltZstdProjection.marker(payload(1).takeLast(173).toByteArray())
                "carry-blocks.tar.gz" -> archive.readBytes().takeLast(MoltGzipProjection.markerSize + 173).toByteArray().also {
                    assertTrue(MoltGzipProjection.validMarker(it))
                    assertArrayEquals(payload(1).takeLast(173).toByteArray(), it.copyOfRange(5, 178))
                }
                else -> checkNotNull(MoltFrame.trailer(kind))
            }
            val remainder = archive.readBytes()
            assertArrayEquals(marker, remainder.copyOfRange(remainder.size - marker.size, remainder.size))
            assertEquals(2, engine.inspect(archive, dest).fileCount)
            val resumed = LowSpaceZipEngine(journal)
            val pending = checkNotNull(resumed.loadPendingJob())
            assertEquals(2, pending.remainingEntries)
            assertEquals(MoltRecoveryStage.COMMITTED_REMAINDER, pending.recoveryStage)
            File(dest, "part-2.dat").writeBytes(payload(1))
            assertTrue("$name changed published output", resumed.resumePendingJob() is LowSpaceRunResult.Failed)
            assertArrayEquals(remainder, archive.readBytes())
            File(dest, "part-2.dat").writeBytes(payload(2))
            val done = resumed.resumePendingJob()
            assertTrue("$name $done", done is LowSpaceRunResult.Completed)
            for (i in 0..2) assertArrayEquals(payload(i), File(dest, "part-$i.dat").readBytes())
            assertArrayEquals(MoltFrame.trailer(kind), archive.readBytes())
            assertNull(resumed.loadPendingJob())
        }
    }

    @Test fun tornNewFormatMarkerCanRollbackOrReplay() {
        assumeTrue(LowSpaceRustBridge.isAvailable() && System.getProperty("os.name") == "Linux")
        for ((name, kind) in cases) for (rollback in listOf(true, false)) {
            val original = fixture(name)
            val archive = File(tmp.newFolder(), name).apply { writeBytes(original) }
            val dest = tmp.newFolder()
            val journal = tmp.newFolder()
            val child = ProcessBuilder(File(System.getProperty("java.home"), "bin/java").path,
                "-Xmx256m", "-XX:ActiveProcessorCount=2",
                "-Djava.library.path=" + System.getProperty("java.library.path"),
                "-cp", System.getProperty("java.class.path"), MoltGzipRestartCrashChild::class.java.name,
                archive.path, dest.path, journal.path, "torn").redirectErrorStream(true).start()
            if (!child.waitFor(90, TimeUnit.SECONDS)) {
                child.destroyForcibly()
                fail("Timeout: $name")
            }
            assertEquals(child.inputStream.bufferedReader().use { it.readText() }, 73, child.exitValue())
            val resume = LowSpaceZipEngine(journal)
            val pending = checkNotNull(resume.loadPendingJob())
            assertEquals(MoltRecoveryStage.CUT_INTENT, pending.recoveryStage)
            assertEquals(2, pending.remainingEntries)
            if (rollback) {
                assertEquals(LowSpaceRecoveryResult.RolledBack,
                    resume.rollbackPendingCut(archive, dest, pending.journalGeneration))
                assertArrayEquals(original, archive.readBytes())
            }
            val done = if (rollback) resume.run(archive, dest, deleteEmptyZip = false) else resume.resumePendingJob()
            assertTrue("$name $done", done is LowSpaceRunResult.Completed)
            for (i in 0..2) assertArrayEquals(payload(i), File(dest, "part-$i.dat").readBytes())
            assertArrayEquals(MoltFrame.trailer(kind), archive.readBytes())
            assertNull(resume.loadPendingJob())
        }
    }

    @Test fun checkedOrOversizedCarryZstdBlocksNowRetireARealSuffix() {
        assumeTrue(LowSpaceRustBridge.isAvailable())
        for (name in listOf("unaligned-blocks.tar.zst", "sized-checksum-blocks.tar.zst")) {
            val archive = File(tmp.newFolder(), name).apply { writeBytes(fixture(name)) }
            val dest = tmp.newFolder()
            val engine = LowSpaceZipEngine(tmp.newFolder())
            val plan = engine.inspect(archive, dest)
            assertTrue("$name $plan", plan.eligible)
            if (name == "unaligned-blocks.tar.zst") {
                // A real suffix cut is not automatically a smaller peak.
                // This tiny fixture needs a large carried TAR record; both
                // durable WAL windows must be charged before any retirement.
                assertTrue("large carry must not advertise a false saving: $plan",
                    plan.lowSpaceRequiredBytes >= plan.normalRequiredBytes)
            } else {
                assertTrue("$name $plan", plan.lowSpaceRequiredBytes < plan.normalRequiredBytes)
            }
            val pause = AtomicBoolean()
            engine.committedOutputObserver = { pause.set(true) }
            assertTrue(engine.run(archive, dest, deleteEmptyZip = false, isCancelled = pause::get) is LowSpaceRunResult.Paused)
            val kept = if (name == "sized-checksum-blocks.tar.zst") 2 else 1
            assertEquals(kept, engine.loadPendingJob()?.remainingEntries)
            assertTrue(archive.length() < fixture(name).size)
            assertTrue(engine.resumePendingJob() is LowSpaceRunResult.Completed)
            for (i in 0..2) assertArrayEquals(payload(i), File(dest, "part-$i.dat").readBytes())
        }
    }

    @Test fun incompleteLastStreamOrInvalidDeclaredChecksumRefusesBeforeAnyCut() {
        assumeTrue(LowSpaceRustBridge.isAvailable())
        val names = cases.map { it.first } + "sized-checksum-blocks.tar.zst"
        for (name in names) {
            val source = fixture(name)
            val bad = when (name) {
                "restart-frames.tar.xz" -> source.copyOf(source.size - 9) // footer, not just padding
                "sized-checksum-blocks.tar.zst" -> source.clone().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
                else -> source.copyOf(source.size - 1)
            }
            val archive = File(tmp.newFolder(), name).apply { writeBytes(bad) }
            val dest = tmp.newFolder()
            val engine = LowSpaceZipEngine(tmp.newFolder())
            assertFalse(name, engine.inspect(archive, dest).eligible)
            assertTrue(name, engine.run(archive, dest) is LowSpaceRunResult.Failed)
            assertTrue(name, dest.list()!!.isEmpty())
            assertArrayEquals(name, bad, archive.readBytes())
        }
    }

    @Test fun invalidXzStreamPaddingCannotAuthorizePublication() {
        assumeTrue(LowSpaceRustBridge.isAvailable())
        val name = "restart-frames.tar.xz"
        val original = fixture(name)
        // Source has eight bytes of valid trailing padding, and two eight-byte inter-stream pads.
        val magic = original.copyOf(6)
        val secondHeader = (6..original.size - 6).first { pos -> magic.indices.all { original[pos + it] == magic[it] } }
        for (invalid in listOf(original.copyOf(original.size - 1), original.copyOfRange(0, secondHeader - 1) + original.copyOfRange(secondHeader, original.size))) {
            val archive = File(tmp.newFolder(), name).apply { writeBytes(invalid) }
            val dest = tmp.newFolder()
            val engine = LowSpaceZipEngine(tmp.newFolder())
            assertFalse(engine.inspect(archive, dest).eligible)
            assertTrue(engine.run(archive, dest) is LowSpaceRunResult.Failed)
            assertTrue(dest.list()!!.isEmpty())
            assertArrayEquals(invalid, archive.readBytes())
        }
    }
}
