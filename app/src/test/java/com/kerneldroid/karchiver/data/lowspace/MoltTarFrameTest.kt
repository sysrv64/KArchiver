package com.kerneldroid.karchiver.data.lowspace

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class MoltTarFrameTest {
    @get:Rule val tmp = TemporaryFolder()

    // The same two-entry ustar archive wrapped by each command-line encoder.
    private val samples = mapOf(
        LowSpaceFormatKind.TAR_GZ to "1f8b0800000000000003edd3410a82501006608fd20d1479e6798284044930a5eb37b50a772e9e167cdf6686c7c0cce2fde3bd2b72abc239a54f0deb1a9aaffefd1ed3a93855d92f0bcb63be4cb1728f5d3fe8d60dc378f4111ce6da4fe5fcccfb03b6e7bfad9b5afef720ff0000000000000000ffed05f2916f1600280000",
        LowSpaceFormatKind.TAR_BZ2 to "425a6839314159265359bde9c19500008ffb80c98000204000d780002266659e800848200074129468681a34d0d1a647a82494c81a6400003edf3803873000cf49088c78262a0b4b0aca4421806573860230a810841820c1b0c4208f1cd1a5413167214f22508ad64a87aa29f28fd8440fc5dc914e14242f7a706540",
        LowSpaceFormatKind.TAR_XZ to "fd377a585a000004e6d6b44604c07580502101160000000000000000f52e2139e027ff006d5d00379b88cc531a1adbc2394edd512a7a1f54b01993fce3e3238fe455f4e730a9acbe62d0e0fc04431f87e39edd275e3a72b51b27260ef6f01faa25d1e84e8e39073abdaa29ed5d1edccc25107c2f79b8ed90b8331fa7550ab6a534cdc6f4be5e2c8001eda82e319d366a012e000000000000b5064d15ef3c325d000191018050000000a0eaa9b1c467fb020000000004595a",
        LowSpaceFormatKind.TAR_ZST to "28b52ffd0458fd0200f4026f6e65003030303036343430303030303035000034002030757374617200303068656c6c6f6469722f7477373235321000fd9febc15850d103e4086c0131550aa8807935943a7354089ee10abc314351b503228041031c2b97e9091001d569597f",
        LowSpaceFormatKind.TAR_LZ4 to "04224d186440a7970000004f6f6e650001004d713030303036343408003c30303008004430303035140000010011002e004f3400203099004d0001007f757374617200306c00520f0100805f68656c6c6f9800800f9200ff566f6469722f747702024b00d5030f00041b4f373235320004ffffff560f6705ff550f6601ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff9f50000000000000000000670ed540"
    )

    @Test fun standaloneZstdChecksChecksumLimitsAndDestinationBeforeCut() {
        val bytes = "28b52ffd0458b100004d6f6c74205a7374616e64617264207061796c6f616449bfe860"
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val file = tmp.newFile("отчёт.txt.ZST").apply { writeBytes(bytes) }
        val dest = tmp.newFolder()
        val engine = LowSpaceZipEngine(tmp.newFolder())
        val plan = engine.inspect(file, dest)
        assertTrue(LowSpaceFormatDetector.supportsName(file.name))
        assertEquals(LowSpaceFormatKind.ZSTD, plan.formatKind)
        if (!LowSpaceRustBridge.isAvailable()) {
            assertFalse(plan.eligible)
            return
        }
        assertEquals(1, plan.fileCount)
        val limited = LowSpaceZipEngine(tmp.newFolder(), LowSpaceLimits(maxEntryBytes = 5))
        assertEquals(LowSpaceFailure.RATIO_LIMIT_EXCEEDED, limited.inspect(file, dest).failure)
        for (bad in listOf(bytes + bytes, bytes.clone().apply { this[lastIndex] = 0 })) {
            file.writeBytes(bad)
            assertTrue(engine.run(file, dest) is LowSpaceRunResult.Failed)
            assertArrayEquals(bad, file.readBytes())
            assertTrue(dest.listFiles()!!.isEmpty())
        }
        file.writeBytes(bytes)
        val conflict = File(dest, "отчёт.txt").apply { writeText("existing") }
        assertTrue(engine.run(file, dest) is LowSpaceRunResult.Failed)
        assertArrayEquals(bytes, file.readBytes())
        assertEquals("existing", conflict.readText())
        val output = tmp.newFolder()
        val result = engine.run(file, output, deleteEmptyZip = false)
        assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
        assertEquals("Molt Zstandard payload", File(output, "отчёт.txt").readText())
        assertArrayEquals(MoltFrame.trailer(LowSpaceFormatKind.ZSTD), file.readBytes())
        assertEquals(LowSpaceFailure.EMPTY, engine.inspect(file, output).failure)
    }

    @Test fun validatesEntireFrameAndLeavesAReadableEmptyTar() {
        for ((kind, hex) in samples) {
            val bytes = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            val source = tmp.newFile().apply { writeBytes(bytes) }
            val dest = tmp.newFolder()
            val engine = LowSpaceZipEngine(tmp.newFolder())
            val plan = engine.inspect(source, dest)
            if (!LowSpaceRustBridge.isAvailable()) {
                assertFalse(plan.eligible)
                continue
            }
            assertEquals(plan.toString(), kind, plan.formatKind)
            assertEquals(plan.toString(), 2, plan.fileCount)
            assertEquals(plan.normalRequiredBytes, plan.lowSpaceRequiredBytes)
            for (bad in listOf(bytes + bytes, bytes.copyOf(bytes.size - 1))) {
                source.writeBytes(bad)
                assertTrue(kind.name, engine.run(source, dest) is LowSpaceRunResult.Failed)
                assertArrayEquals(bad, source.readBytes())
                assertTrue(dest.listFiles()!!.isEmpty())
            }
            source.writeBytes(bytes)
            val result = engine.run(source, dest, deleteEmptyZip = false)
            assertTrue("$kind $result", result is LowSpaceRunResult.Completed)
            assertEquals("hello", File(dest, "one").readText())
            assertEquals("hello", File(dest, "dir/two").readText())
            assertArrayEquals(MoltFrame.trailer(kind), source.readBytes())
            assertEquals(LowSpaceFailure.EMPTY, engine.inspect(source, dest).failure)
            assertArrayEquals(ByteArray(1024), com.kerneldroid.karchiver.data.RustBridge.lowspaceDecodeTar(
                source.readBytes(), samples.keys.indexOf(kind) + 1
            ))
        }
    }
}
