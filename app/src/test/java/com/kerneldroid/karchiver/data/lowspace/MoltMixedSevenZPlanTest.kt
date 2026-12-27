package com.kerneldroid.karchiver.data.lowspace

import com.kerneldroid.karchiver.data.RustBridge
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.util.zip.CRC32

class MoltMixedSevenZPlanTest {
    // Keep the anchor with the checkout so Linux hosts with a tmpfs TMPDIR
    // can exercise dense FIEMAP on the first volume and tmpfs on the other.
    @get:Rule val tmp = TemporaryFolder(File("build").canonicalFile.also { it.mkdirs() })
    private val count = 160
    private val memberSize = 256 * 1024

    private fun content(i: Int, size: Int = memberSize) = ByteArray(size) { (i + it % 137).toByte() }

    private fun parts(foreign: File, count: Int = this.count, size: Int = memberSize): List<File> {
        val archive = tmp.newFile()
        val records = List(count) { i ->
            val off = 32L + i.toLong() * size
            StoredMember("file-$i.bin", false, off, off, size.toLong(), off + size,
                CRC32().apply { update(content(i, size)) }.value, sevenZ = SevenZFolder(
                    byteArrayOf(1, 1, 0), LowSpaceSevenZ.encodedSize(size.toLong()), true))
        }
        val header = LowSpaceSevenZ.index(records)
        archive.outputStream().buffered().use { out ->
            out.write(LowSpaceSevenZ.prefix(32L + count.toLong() * size, header))
            repeat(count) { out.write(content(it, size)) }
            out.write(header)
        }
        val anchor = tmp.newFolder("anchor")
        val parts = mutableListOf<File>()
        archive.inputStream().buffered().use { input ->
            while (true) {
                val bytes = input.readNBytes(2 * 1024 * 1024)
                if (bytes.isEmpty()) break
                val dir = if (parts.size % 2 == 0) anchor else foreign
                val part = File(dir, "set.7z." + (parts.size + 1).toString().padStart(3, '0'))
                part.writeBytes(bytes)
                parts.add(part)
            }
        }
        return parts
    }

    private fun onTwoFilesystems(action: (File, Long) -> Unit) {
        assumeTrue(RustBridge.isLoaded())
        val anchorDev = (Files.getAttribute(tmp.root.toPath(), "unix:dev") as Number).toLong()
        val second = listOf(File(checkNotNull(System.getProperty("java.io.tmpdir"))), File("/dev/shm")).firstOrNull {
            it.isDirectory && it.canWrite() && (Files.getAttribute(it.toPath(), "unix:dev") as Number).toLong() != anchorDev
        }
        assumeTrue("A second writable filesystem is required", second != null)
        val foreign = Files.createTempDirectory(checkNotNull(second).toPath(), "molt-7z-plan-").toFile()
        try { action(foreign, anchorDev) } finally { foreign.deleteRecursively() }
    }

    @Test fun noCreditWhenAllFoldersCanShareOneAtomicBatch() = onTwoFilesystems { other, _ ->
        // 24 MiB fits a single 64-file / 32-MiB window: even if a much
        // smaller runtime window is used, the planner cannot bank on it.
        val parts = parts(other, count = 24, size = 1024 * 1024)
        val plan = LowSpaceZipEngine(tmp.newFolder(), explicitVolumePaths = parts).inspect(parts.first(), tmp.newFolder())
        assertTrue(plan.toString(), plan.eligible)
        assertEquals(plan.normalRequiredBytes, plan.lowSpaceRequiredBytes)
    }

    @Test fun rawSevenZPlansAgainstTheChosenDeviceAndRejectsReboundPartBeforeCommittedResume() =
        onTwoFilesystems { foreign, anchorDev ->
            val parts = parts(foreign)
            val journal = tmp.newFolder("journal")
            val out = tmp.newFolder("out")
            val identity = directMoltNamedIdentity(parts.first(), null, parts)
            val engine = LowSpaceZipEngine(journal, expectedDirectIdentity = identity, explicitVolumePaths = parts,
                expectedVolumeLengths = checkNotNull(parseMoltVolumeIdentity(identity)).namedPhysicalLengths(parts.first()))
            val plan = engine.inspect(parts.first(), out)
            assertTrue(plan.toString(), plan.eligible)
            val proved = parts.filter { directNamedIdentity(it).device == anchorDev }.map { part ->
                openDirectLowSpaceArchive(part, false).use { src ->
                    src.denseAllocationUnit()?.let { unit -> src.length / unit * unit }
                }
            }
            if (proved.all { it != null }) {
                assertTrue(plan.toString(), plan.savedPeakBytes in 1..proved.filterNotNull().sum())
            } else {
                assertEquals(plan.toString(), 0L, plan.savedPeakBytes)
            }
            val foreignPlan = engine.inspect(parts.first(), foreign)
            assertTrue(foreignPlan.toString(), foreignPlan.eligible)
            val foreignProof = parts.filter { directNamedIdentity(it).device != anchorDev }.map { part ->
                openDirectLowSpaceArchive(part, false).use { src -> src.denseAllocationUnit()?.let { src.length / it * it } }
            }
            val foreignBound = if (foreignProof.any { it == null }) 0L else foreignProof.filterNotNull().sum()
            assertTrue(foreignPlan.toString(), foreignPlan.savedPeakBytes in 0L..foreignBound)
            var pause = false
            assertTrue(engine.run(parts.first(), out, onProgress = {
                if (it.phase == LowSpacePhase.SHRINKING) pause = true
            }, isCancelled = { pause }) is LowSpaceRunResult.Paused)
            val before = parts.map(File::length)
            assertTrue(before.drop(1).any { it == 0L })
            val part = parts[1]
            val backup = File(foreign, "saved-part")
            Files.move(part.toPath(), backup.toPath())
            Files.copy(backup.toPath(), part.toPath())
            val resumed = LowSpaceZipEngine(journal)
            val refused = resumed.resumePendingJob(expectedArchive = parts.first(), expectedDestination = out)
            assertTrue(refused.toString(), refused is LowSpaceRunResult.Failed)
            assertEquals(before, parts.map(File::length))
            Files.delete(part.toPath())
            Files.move(backup.toPath(), part.toPath())
            val done = resumed.resumePendingJob(expectedArchive = parts.first(), expectedDestination = out)
            assertTrue(done.toString(), done is LowSpaceRunResult.Completed)
            repeat(count) { assertArrayEquals(content(it), File(out, "file-$it.bin").readBytes()) }
            assertEquals(34L, parts.sumOf(File::length))
            assertTrue(parts.drop(1).all { it.isFile && it.length() == 0L })
            println("Mixed 7z: anchor credit saved ${plan.savedPeakBytes} B at peak; dense proof ${proved.all { it != null }}")
        }
}
