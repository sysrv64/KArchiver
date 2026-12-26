package com.kerneldroid.karchiver.data.lowspace

import com.kerneldroid.karchiver.data.RustBridge
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Ordinary streaming-frame checksum, fixed-width FCS rewrites and process interruption. */
class MoltZstdSizedRestartTest {
    @get:Rule val tmp = TemporaryFolder()
    private fun fixture() = checkNotNull(javaClass.getResourceAsStream("/molt/sized-checksum-blocks.tar.zst"))
        .use { it.readBytes() }
    private fun decode(bytes: ByteArray): ByteArray = ByteArrayOutputStream().use {
        assertTrue(RustBridge.lowspaceStreamFrame(bytes.inputStream(), it, 4)); it.toByteArray()
    }
    // Encode only framing around the same real compressed block sequence.
    private fun variant(bytes: ByteArray, width: Int, checked: Boolean, single: Boolean): ByteArray {
        val n = 3 * 16896 + 1024
        val descriptor = (when (width) { 0 -> 0; 2 -> 64; 4 -> 128; 8 -> 192; else -> error("width") }) +
            (if (single) 32 else 0) + (if (checked) 4 else 0)
        val encoded = n.toLong() - (if (width == 2) 256 else 0)
        val header = bytes.copyOf(4) + descriptor.toByte() +
            (if (single) byteArrayOf() else byteArrayOf(0x38)) + ByteArray(width) { (encoded ushr (8*it)).toByte() }
        return header + bytes.copyOfRange(7, bytes.size - if (checked) 0 else 4)
    }

    @Test fun stockBlocksCarryTheSameHeaderOptionsChecksumAndExactRetainedTar() {
        assumeTrue(LowSpaceRustBridge.isAvailable())
        val stock = fixture()
        val raw = decode(stock)
        for (width in listOf(0,2,4,8)) for (single in listOf(true,false)) for (checked in listOf(true,false)) {
            if (width == 0 && (single || !checked)) continue
            val original = variant(stock, width, checked, single)
            assertArrayEquals(raw, decode(original))
            val dir = tmp.newFolder()
            val file = File(dir, "data.tar.zst").apply { writeBytes(original) }
            val dest = File(dir, "out").apply { mkdir() }
            val journal = File(dir, "journal").apply { mkdir() }
            val engine = LowSpaceZipEngine(journal)
            val pause = AtomicBoolean()
            engine.committedOutputObserver = { pause.set(true) }
            val result = engine.run(file, dest, deleteEmptyZip = false, isCancelled = pause::get)
            assertTrue("$width/$single/$checked: $result", result is LowSpaceRunResult.Paused)
            val remainder = file.readBytes()
            assertEquals(original[4], remainder[4])
            assertEquals(2, engine.loadPendingJob()?.remainingEntries)
            assertArrayEquals(raw.copyOfRange(0,2 * 16896) + ByteArray(1024), decode(remainder))
            // Restore on a fresh engine; the three outputs must equal original member bytes.
            assertTrue(LowSpaceZipEngine(journal).resumePendingJob() is LowSpaceRunResult.Completed)
            for (i in 0..2) assertArrayEquals(raw.copyOfRange(i*16896+512, (i+1)*16896),
                File(dest,"part-$i.dat").readBytes())
        }
    }

    @Test fun tornMutableSizeAndMarkerEachRollBackOrReplay() {
        assumeTrue(LowSpaceRustBridge.isAvailable() && System.getProperty("os.name") == "Linux")
        // Add a zero-filled TAR record span so TWO bytes of the 4-byte FCS
        // differ across the first cut. A torn-size halt leaves a real hybrid,
        // not accidentally the complete new header.
        val base = variant(fixture(),4,true,false).dropLast(4).toByteArray()
        var block = 10
        while (base[block].toInt() and 1 == 0) {
            val h = (base[block].toInt() and 255) or ((base[block+1].toInt() and 255) shl 8) or
                ((base[block+2].toInt() and 255) shl 16)
            block += 3 + if ((h ushr 1) and 3 == 1) 1 else h ushr 3
        }
        base[block] = (base[block].toInt() and 254).toByte()
        base[8] = 1 // 51712 + 65536
        // Last RLE block of 65536 zeros; XXH64 low word from stock libxxhash.
        val original = base + byteArrayOf(3,0,8,0,0xeb.toByte(),0xc5.toByte(),0x61,0xcb.toByte())
        val plain = decode(original)
        for (mode in listOf("torn", "torn-size", "after-truncate")) for (restore in listOf(true,false)) {
            if (mode == "after-truncate" && restore) continue
            val dir = tmp.newFolder()
            val f = File(dir, "checked.tar.zst").apply { writeBytes(original) }
            val d = File(dir, "out").apply { mkdir() }
            val j = File(dir, "wal").apply { mkdir() }
            val child = ProcessBuilder(File(System.getProperty("java.home"), "bin/java").path,
                "-Xmx256m", "-XX:ActiveProcessorCount=2",
                "-Djava.library.path=" + System.getProperty("java.library.path"),
                "-cp", System.getProperty("java.class.path"), MoltGzipRestartCrashChild::class.java.name,
                f.path, d.path, j.path, mode).redirectErrorStream(true).start()
            if (!child.waitFor(90, TimeUnit.SECONDS)) { child.destroyForcibly(); fail("Timeout: $mode") }
            assertEquals(child.inputStream.bufferedReader().use { it.readText() },73,child.exitValue())
            val e = LowSpaceZipEngine(j)
            val job = checkNotNull(e.loadPendingJob())
            assertEquals(2, job.remainingEntries)
            if (mode == "torn-size") {
                val actual = f.readBytes()
                assertNotEquals(original[7],actual[7]); assertEquals(original[8],actual[8])
                assertEquals(1,actual[8].toInt())
            }
            if (mode == "after-truncate") assertArrayEquals(plain.copyOfRange(0,33792) + ByteArray(1024), decode(f.readBytes()))
            if (restore) {
                assertEquals(LowSpaceRecoveryResult.RolledBack, e.rollbackPendingCut(f,d,job.journalGeneration))
                assertArrayEquals(original, f.readBytes())
            } else {
                val state = f.readBytes()
                // A pre-existing retained block is not covered by the mutable
                // header/marker allowance, even for a torn, restorable cut.
                RandomAccessFile(f,"rw").use { it.seek(100); it.write(state[100].toInt() xor 1) }
                val modified = f.readBytes()
                assertTrue(e.resumePendingJob() is LowSpaceRunResult.Failed)
                assertArrayEquals(modified, f.readBytes())
                RandomAccessFile(f,"rw").use { it.seek(100); it.write(state[100].toInt()) }
                assertTrue(e.resumePendingJob() is LowSpaceRunResult.Completed)
                for (i in 0..2) assertArrayEquals(plain.copyOfRange(i*16896+512,(i+1)*16896),
                    File(d,"part-$i.dat").readBytes())
            }
        }
    }

    /** Vendor tools are optional on ordinary developer hosts; the fixture tests
     * above need only the project's JNI. No Android device/emulator required. */
    @Test fun normalStockZstdChecksItsOwnRemainderAfterAnUnalignedLargeCut() {
        assumeTrue(LowSpaceRustBridge.isAvailable())
        val zstd = File("/usr/bin/zstd")
        val tar = File("/usr/bin/tar")
        assumeTrue(zstd.canExecute() && tar.canExecute())
        val dir = tmp.newFolder()
        val input = File(dir, "input").apply { mkdir() }
        val large = System.getenv("MOLT_TEST_LARGE_ZSTD") == "1"
        val sizes = if (large) listOf(137 * 1048576 + 1, 181 * 1048576 + 99, 208 * 1048576 + 3)
            else listOf(1700001, 1600099, 1599003, 1490301)
        val names = sizes.indices.map { "part-$it.dat" }
        for ((i, size) in sizes.withIndex()) {
            val random = java.util.Random(919210L + i)
            val chunk = ByteArray(65536)
            File(input, names[i]).outputStream().buffered().use { output ->
                var left = size
                var index = 0
                while (left > 0) {
                    if (!large || index % 16 == 0) random.nextBytes(chunk)
                    val n = minOf(left, chunk.size)
                    output.write(chunk, 0, n)
                    left -= n
                    index++
                }
            }
        }
        fun digest(file: File): ByteArray {
            val sha = java.security.MessageDigest.getInstance("SHA-256")
            file.inputStream().buffered().use { stream ->
                val chunk = ByteArray(65536)
                while (true) {
                    val n = stream.read(chunk)
                    if (n < 0) break
                    sha.update(chunk, 0, n)
                }
            }
            return sha.digest()
        }
        fun run(vararg args: String): String {
            val p = ProcessBuilder(*args).redirectErrorStream(true).start()
            val text = p.inputStream.bufferedReader().use { it.readText() }
            assertEquals(text, 0, p.waitFor())
            return text
        }
        val raw = File(dir,"plain.tar")
        val f = File(dir,"stock.tar.zst")
        run(tar.path,"--format=ustar","-b","1","-cf",raw.path,"-C",input.path,*names.toTypedArray())
        run(zstd.path,"-q","--check",if (large) "-1" else "-3",raw.path,"-o",f.path)
        val before = f.length()
        val header = f.inputStream().use { it.readNBytes(5) }[4].toInt() and 255
        assertTrue("stock must declare a checked FCS", header and 4 != 0 && (header and 32 != 0 || header ushr 6 != 0))
        val dest = File(dir,"out").apply { mkdir() }
        val journal = File(dir,"wal").apply { mkdir() }
        val engine = LowSpaceZipEngine(journal)
        val plan = engine.inspect(f,dest)
        assertTrue(plan.toString(),plan.eligible && plan.lowSpaceRequiredBytes < plan.normalRequiredBytes)
        val pause = AtomicBoolean()
        engine.committedOutputObserver = { pause.set(true) }
        assertTrue(engine.run(f,dest, deleteEmptyZip = false, isCancelled = pause::get) is LowSpaceRunResult.Paused)
        assertEquals(names.lastIndex, engine.loadPendingJob()?.remainingEntries)
        assertTrue(f.length() < before)
        run(zstd.path,"-qt",f.path)
        val remaining = File(dir,"remain.tar")
        run(zstd.path,"-qd",f.path,"-o",remaining.path)
        val entries = run(tar.path,"-tf",remaining.path).trim().lines()
        assertEquals(names.dropLast(1),entries)
        val foreign = File(dir,"foreign").apply { mkdir() }
        run(tar.path,"-xf",remaining.path,"-C",foreign.path)
        for (name in entries) assertArrayEquals(digest(File(input,name)), digest(File(foreign,name)))
        println("stock-zstd: decoded=${raw.length()} archive=$before remainder=${f.length()} normal=${plan.normalRequiredBytes} low=${plan.lowSpaceRequiredBytes}")
        assertTrue(LowSpaceZipEngine(journal).resumePendingJob() is LowSpaceRunResult.Completed)
        for (name in names) assertArrayEquals(digest(File(input,name)), digest(File(dest,name)))
    }

    @Test fun malformedSizeTransitionsAndOverlongOrTruncatedMarkersRefused() {
        val h = variant(fixture(),4,true,false).copyOf(10)
        val valid = h.clone().also { it[7] = 0x44 }
        assertTrue(MoltZstdProjection.validTransition(h,valid))
        assertFalse(MoltZstdProjection.validTransition(h,h))
        assertFalse(MoltZstdProjection.validTransition(valid,h))
        assertFalse(MoltZstdProjection.validTransition(h,valid.clone().also { it[5]++ }))
        assertFalse(MoltZstdProjection.validTransition(h,valid.clone().also { it[4] = (it[4].toInt() xor 4).toByte() }))
        assertFalse(MoltZstdProjection.validTransition(h,valid + 0))
        val full = MoltZstdProjection.marker(ByteArray(131072) { 1 }, 0xffff_ffffL)
        assertTrue(MoltZstdProjection.validMarker(full))
        assertFalse(MoltZstdProjection.validMarker(full.copyOf(full.size - 1)))
        assertFalse(MoltZstdProjection.validMarker(full + 0))
    }
}
