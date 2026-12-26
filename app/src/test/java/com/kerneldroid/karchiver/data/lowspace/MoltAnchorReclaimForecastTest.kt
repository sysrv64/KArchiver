package com.kerneldroid.karchiver.data.lowspace

import com.kerneldroid.karchiver.data.RustBridge
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class MoltAnchorReclaimForecastTest {
    @get:Rule val tmp = TemporaryFolder()

    private class ProofPart(
        override val device: Long, override val length: Long, private val unit: Long?,
        private val onProbe: () -> Unit = {}
    ) : LowSpaceArchiveAccess {
        override val archive = File("/fixture")
        override val identity = "$device:1"
        override val inode = 1L
        override fun verifyNamedSource() = true
        override fun denseAllocationUnit(): Long? { onProbe(); return unit }
        override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) = error("No payload read")
        override fun writeFully(offset: Long, buffer: ByteArray, srcOffset: Int, count: Int) = error("No mutation")
        override fun truncate(newLength: Long) = error("No mutation")
        override fun sync() = error("No mutation")
        override fun close() = Unit
    }

    @Test fun projectionNeverQueriesOrCreditsOtherDevicesAndRoundsNewEofUp() {
        val a = ProofPart(1, 8192, 4096)
        val other = ProofPart(2, 8192, 4096) { fail("Other device was probed") }
        val b = ProofPart(1, 4097, 4096)
        val raw = checkNotNull(MoltAnchorReclaimForecast.capture(listOf(a, other, b), 1, 8192) {})
        assertEquals(0L, raw.raw(16385)) // New EOF still occupies its first block.
        assertEquals(4096L, raw.raw(16384))
        assertEquals(4096L, raw.raw(8192)) // Entire different-device volume earns zero.
        assertEquals(8192L, raw.raw(1))
        assertEquals(12288L, raw.raw(0)) // Last partial original block is never credited.
        assertNull(MoltAnchorReclaimForecast.capture(listOf(a, other, ProofPart(1, 4096, null)), 1, 8192) {})

        val classic = checkNotNull(MoltAnchorReclaimForecast.capture(listOf(a, other, b), 1, null) {})
        assertEquals(4096L, classic.classic(0, 22))
        assertNull(classic.classic(16384, 8192))
    }

    @Test fun rawSevenZKeepsTheIndexAndNextHeaderWritesOutOfAnchorCredit() {
        val mib = 1024L * 1024L
        val anchor = ProofPart(1, 16L * mib, 4096)
        val other = ProofPart(2, 16L * mib, null) { fail("Foreign extent probe") }
        val f = checkNotNull(MoltAnchorReclaimForecast.capture(listOf(anchor, other, anchor), 1, 16L * mib) {})
        assertEquals(0L, f.rawSevenZ(47L * mib, 4L * mib)) // No guaranteed cut.
        assertEquals(0L, f.rawSevenZ(0, 4L * mib))
        // At 16 and 24 MiB the worst-case index ends in the foreign part.
        // Only the 16 MiB final anchor part funds either transition.
        val credit = f.rawSevenZ(16L * mib, 4L * mib)
        assertEquals(credit, f.rawSevenZ(24L * mib, 4L * mib))
        assertEquals(16L * mib - (4L * mib + 32L + 2L * 4 * 4096), credit)
        // The index can cross onto an anchor part. Credit only full blocks
        // beyond its maximum extent, never the unrewritten raw boundary.
        assertEquals(credit - 2L * mib, f.rawSevenZ(30L * mib, 4L * mib))
        val wide = checkNotNull(MoltAnchorReclaimForecast.capture(
            listOf(ProofPart(1, 16L * mib, 65536), other), 1, 16L * mib) {})
        assertEquals(0L, wide.outputAllocation(0L))
        assertEquals(65536L, wide.outputAllocation(4096L))
        assertEquals(131072L, wide.outputAllocation(65537L))
        assertEquals(131072L, wide.outputAllocation(1L, directoryUnit = 131072L))
    }

    private val count = 16
    private val capacity = 512 * 1024
    private fun data(i: Int, sparse: Boolean): ByteArray =
        if (sparse) ByteArray(128 * 1024) else ByteArray(128 * 1024) { (i + (it % 251) + 1).toByte() }

    private fun zip(sparse: Boolean): ByteArray = ByteArrayOutputStream().apply {
        ZipOutputStream(this).use { zip ->
            repeat(count) { i ->
                val content = data(i, sparse)
                val e = ZipEntry("entry-$i.bin")
                e.method = ZipEntry.STORED
                e.size = content.size.toLong()
                e.compressedSize = e.size
                e.crc = CRC32().apply { update(content) }.value
                zip.putNextEntry(e)
                zip.write(content)
                zip.closeEntry()
            }
        }
    }.toByteArray()

    private fun realParts(anchorDir: File, other: File, sparse: Boolean): List<File> {
        val raw = zip(sparse)
        return (raw.indices step capacity).mapIndexed { index, offset ->
            val bytes = raw.copyOfRange(offset, minOf(raw.size, offset + capacity))
            File(if (index % 2 == 0) anchorDir else other, "mapped.zip." + (index + 1).toString().padStart(3, '0')).also { file ->
                if (sparse && index % 2 == 0) {
                    RandomAccessFile(file, "rw").use { io ->
                        io.setLength(bytes.size.toLong())
                        for (at in bytes.indices step 4096) {
                            val end = minOf(bytes.size, at + 4096)
                            if ((at until end).any { bytes[it] != 0.toByte() }) {
                                io.seek(at.toLong())
                                io.write(bytes, at, end - at)
                            }
                        }
                    }
                    assertArrayEquals(bytes, file.readBytes())
                } else file.writeBytes(bytes)
            }
        }
    }

    private fun withRealMountedParts(sparse: Boolean, action: (List<File>, File, File) -> Unit) {
        assumeTrue(RustBridge.isLoaded())
        val shm = File("/dev/shm")
        assumeTrue(shm.isDirectory && shm.canWrite())
        val other = Files.createTempDirectory(shm.toPath(), "molt-anchor-plan-").toFile()
        try {
            val anchorDir = tmp.newFolder("anchor")
            val parts = realParts(anchorDir, other, sparse)
            assumeTrue(directNamedIdentity(parts.first()).device != directNamedIdentity(parts[1]).device)
            action(parts, tmp.newFolder("out"), tmp.newFolder("journal"))
        } finally { other.deleteRecursively() }
    }

    private fun engine(parts: List<File>, journal: File): LowSpaceZipEngine {
        val id = directMoltNamedIdentity(parts.first(), null, parts)
        return LowSpaceZipEngine(journal, expectedDirectIdentity = id, explicitVolumePaths = parts,
            expectedVolumeLengths = checkNotNull(parseMoltVolumeIdentity(id)).namedPhysicalLengths(parts.first()))
    }

    @Test fun actualDenseAnchorAllocationReducesMixedDeviceBudgetAndExtractsExactly() = withRealMountedParts(false) { parts, out, journal ->
        val anchorDevice = directNamedIdentity(parts.first()).device
        val anchor = parts.filter { directNamedIdentity(it).device == anchorDevice }
        val units = anchor.map { part ->
            openDirectLowSpaceArchive(part, false).use { it.denseAllocationUnit() }
        }
        assumeTrue("The direct filesystem does not provide a dense FIEMAP proof", units.all { it != null })
        val bound = anchor.zip(units).sumOf { (part, unit) -> part.length() / checkNotNull(unit) * unit }
        val e = engine(parts, journal)
        val plan = e.inspect(parts.first(), out)
        assertTrue(plan.toString(), plan.eligible)
        assertTrue(plan.toString(), plan.savedPeakBytes in 1L..bound)
        val projectedBudget = plan.lowSpaceRequiredBytes
        val limited = e.inspect(parts.first(), out, availableBytesOverride = projectedBudget)
        assertTrue(limited.fitsLowSpace)
        assertFalse(limited.fitsNormally)
        println("Molt dense mixed-device forecast saved ${plan.savedPeakBytes} bytes; anchor proof bound $bound")
        val done = e.run(parts.first(), out)
        assertTrue(done.toString(), done is LowSpaceRunResult.Completed)
        repeat(count) { assertArrayEquals(data(it, false), File(out, "entry-$it.bin").readBytes()) }
        assertTrue(parts.drop(1).all { it.isFile && it.length() == 0L })
    }

    @Test fun actualSparseAnchorGivesNoCreditEvenWithDenseOtherDeviceAndExtractsExactly() = withRealMountedParts(true) { parts, out, journal ->
        val unit = openDirectLowSpaceArchive(parts.first(), false).use { it.denseAllocationUnit() }
        assertNull("A sparse ZIP source must not prove dense allocation", unit)
        val e = engine(parts, journal)
        val plan = e.inspect(parts.first(), out)
        assertTrue(plan.toString(), plan.eligible)
        assertEquals(plan.normalRequiredBytes, plan.lowSpaceRequiredBytes)
        val done = e.run(parts.first(), out)
        assertTrue(done.toString(), done is LowSpaceRunResult.Completed)
        repeat(count) { assertArrayEquals(data(it, true), File(out, "entry-$it.bin").readBytes()) }
    }
}
