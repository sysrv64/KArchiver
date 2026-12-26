package com.kerneldroid.karchiver.data.lowspace

import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.Random
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Real, independently encoded streams through Molt's normal inspect/run/resume entry points. */
class MoltPartialFrameTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun inputs(dir: File): List<File> = (0..2).map { index ->
        File(dir, "payload-$index").apply {
            writeBytes(ByteArray(2 * 1024 * 1024).also { Random(133L + index).nextBytes(it) })
        }
    }

    private fun encode(suffix: String, checked: Boolean, archive: File, payloads: List<File>) {
        val generator = File(archive.parentFile, "make-frames.py")
        javaClass.getResourceAsStream("/molt/make-standalone-frames.py")!!.use { input ->
            generator.outputStream().use { input.copyTo(it) }
        }
        val log = File(archive.parentFile, "encoder.log")
        val p = ProcessBuilder(listOf("python3", generator.path, suffix,
            if (checked) "checked" else "unchecked", archive.path) + payloads.map { it.path })
            .redirectErrorStream(true).redirectOutput(log).start()
        if (!p.waitFor(120, TimeUnit.SECONDS)) {
            p.destroyForcibly()
            fail("Independent encoder timed out: $suffix")
        }
        assumeTrue("Independent encoder not installed: $suffix", p.exitValue() != 77)
        assertEquals(log.readText(), 0, p.exitValue())
    }

    private fun exercise(suffix: String, kind: LowSpaceFormatKind) {
        assumeTrue(LowSpaceRustBridge.isAvailable())
        assumeTrue(System.getProperty("os.name") == "Linux")
        val dir = tmp.newFolder()
        val payloads = inputs(dir)
        val archive = File(dir, "payload.bin.$suffix")
        encode(suffix, true, archive, payloads)
        val original = archive.readBytes()
        val dest = File(dir, "output").apply { mkdir() }
        val wal = File(dir, "wal").apply { mkdir() }
        val engine = LowSpaceZipEngine(wal)
        val plan = engine.inspect(archive, dest)
        assertTrue(plan.toString(), plan.eligible)
        assertEquals(kind, plan.formatKind)
        assertTrue(plan.toString(), plan.lowSpaceRequiredBytes < plan.normalRequiredBytes)
        engine.availableSpaceCeiling = plan.lowSpaceRequiredBytes
        val paused = engine.run(archive, dest, deleteEmptyZip = false,
            isCancelled = { archive.length() < original.size })
        assertTrue(paused.toString(), paused is LowSpaceRunResult.Paused)
        val pending = checkNotNull(LowSpaceZipEngine(wal).loadPendingJob())
        assertTrue(pending.partialOutput)
        assertEquals(kind, pending.formatKind)
        assertEquals("MLTPART2\n", File(wal, "low-space-zip.state").inputStream().use {
            String(it.readNBytes(9), Charsets.US_ASCII)
        })
        assertFalse(File(dest, "payload.bin").exists())
        val remaining = archive.readBytes()
        assertTrue(remaining.size < original.size)
        assertArrayEquals(original.copyOf(remaining.size), remaining)

        // A damaged versioned WAL must be fenced off even when the stage is
        // still present: never allow an ordinary extraction or quarantine to
        // discard the only copy of already-retired ranges.
        val state = File(wal, "low-space-zip.state")
        val stateBytes = state.readBytes()
        state.writeBytes(stateBytes.clone().apply { this[75] = (this[75].toInt() xor 1).toByte() })
        assertTrue(LowSpaceZipEngine(wal).pendingJobStatus() is LowSpacePendingStatus.Unreadable)
        assertTrue(LowSpaceZipEngine(wal).quarantinePendingJob() is LowSpaceDiscardResult.Refused)
        assertTrue(LowSpaceZipEngine(wal).run(archive, dest) is LowSpaceRunResult.Failed)
        assertArrayEquals(remaining, archive.readBytes())
        state.writeBytes(stateBytes)

        // Corrupt a still-retained source byte. Resume must neither publish
        // the final name nor retire additional source bytes.
        RandomAccessFile(archive, "rw").use { f ->
            f.seek(19); val b = f.read(); f.seek(19); f.write(b xor 1); f.fd.sync()
        }
        val corrupted = archive.readBytes()
        val refused = LowSpaceZipEngine(wal).resumePendingJob()
        assertTrue(refused.toString(), refused is LowSpaceRunResult.Failed)
        assertArrayEquals(corrupted, archive.readBytes())
        assertFalse(File(dest, "payload.bin").exists())
        archive.writeBytes(remaining)
        // Preserve the stage and source inode; fresh engine uses the recorded codec.
        val resumed = LowSpaceZipEngine(wal).apply { availableSpaceCeiling = plan.lowSpaceRequiredBytes }
            .resumePendingJob()
        assertTrue(resumed.toString(), resumed is LowSpaceRunResult.Completed)
        File(dest, "payload.bin").inputStream().use { output ->
            for (source in payloads) assertArrayEquals(source.readBytes(), output.readNBytes(source.length().toInt()))
            assertEquals(-1, output.read())
        }
        assertArrayEquals(MoltFrame.trailer(kind), archive.readBytes())
        assertEquals(listOf("payload.bin"), dest.list()!!.toList())
        assertNull(LowSpaceZipEngine(wal).loadPendingJob())
    }

    @Test fun bzip2CheckedMembers() = exercise("bz2", LowSpaceFormatKind.BZIP2)
    @Test fun xzCheckedStreamsWithPadding() = exercise("xz", LowSpaceFormatKind.XZ)
    @Test fun zstdCheckedFrames() = exercise("zst", LowSpaceFormatKind.ZSTD)
    @Test fun lz4CheckedFrames() = exercise("lz4", LowSpaceFormatKind.LZ4)

    @Test fun uncheckedFramesDoNotEnterPartialTransaction() {
        assumeTrue(LowSpaceRustBridge.isAvailable())
        assumeTrue(System.getProperty("os.name") == "Linux")
        val dir = tmp.newFolder()
        val payloads = inputs(dir)
        for (suffix in listOf("xz", "zst", "lz4")) {
            val archive = File(dir, "control.bin.$suffix")
            encode(suffix, false, archive, payloads)
            val original = archive.readBytes()
            val dest = Files.createTempDirectory(dir.toPath(), "out-").toFile()
            val wal = Files.createTempDirectory(dir.toPath(), "wal-").toFile()
            val engine = LowSpaceZipEngine(wal)
            val plan = engine.inspect(archive, dest)
            assertTrue(plan.toString(), plan.eligible)
            assertEquals(plan.normalRequiredBytes, plan.lowSpaceRequiredBytes)
            engine.availableSpaceCeiling = 17L * 1024 * 1024
            assertTrue(engine.run(archive, dest, deleteEmptyZip = false) is LowSpaceRunResult.Failed)
            assertArrayEquals(original, archive.readBytes())
            assertFalse(File(dest, "control.bin").exists())
            assertFalse(File(wal, MoltPartialJournal.PRESENCE).exists())
        }
    }
}
