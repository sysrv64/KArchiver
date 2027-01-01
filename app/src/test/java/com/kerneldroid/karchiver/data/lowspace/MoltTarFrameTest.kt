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
        for (bad in listOf(bytes + bytes.copyOf(4), bytes.clone().apply { this[lastIndex] = 0 })) {
            file.writeBytes(bad)
            assertTrue(engine.run(file, dest) is LowSpaceRunResult.Failed)
            assertArrayEquals(bad, file.readBytes())
            assertNoPublishedStandaloneOutput(dest)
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
        file.writeBytes(bytes + bytes)
        val both = tmp.newFolder()
        assertTrue(engine.run(file, both, deleteEmptyZip = false) is LowSpaceRunResult.Completed)
        assertEquals("Molt Zstandard payload".repeat(2), File(both, "отчёт.txt").readText())
    }

    @Test fun standaloneCodecsKeepOnlyTheFinalSuffixAndPublishVerifiedBytesBeforeCut() {
        org.junit.Assume.assumeTrue(LowSpaceRustBridge.isAvailable())
        // Independent encoders: gzip, libbz2, liblzma and liblz4 (content checksum enabled).
        val frames = listOf(
            Triple("GZ", LowSpaceFormatKind.GZIP, "1f8b08000000000002030bc849cccc53482b4acc4d552848acccc94f4ce10200d15837d314000000"),
            Triple("bz2", LowSpaceFormatKind.BZIP2, "425a6839314159265359885e2fed000001d3800010400040002727d0202000314c0001469919a4f28e39bb04821ad32984ff177245385090885e2fed"),
            Triple("xz", LowSpaceFormatKind.XZ, "fd377a585a000004e6d6b4460200210116000000742fe5a3010013506c61696e206672616d65207061796c6f61640a00f3c7a658be63fa8c00012c14f80a6d031fb6f37d010000000004595a"),
            Triple("lz4", LowSpaceFormatKind.LZ4, "04224d186c4014000000000000004d14000080506c61696e206672616d65207061796c6f61640a00000000be9f6151")
        )
        for ((suffix, kind, hex) in frames) {
            val codec = when (kind) {
                LowSpaceFormatKind.GZIP -> 1
                LowSpaceFormatKind.BZIP2 -> 2
                LowSpaceFormatKind.XZ -> 3
                else -> 5
            }
            val bytes = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            val src = tmp.newFile("данные.log.$suffix").apply { writeBytes(bytes) }
            val dest = tmp.newFolder()
            val engine = LowSpaceZipEngine(tmp.newFolder())
            val plan = engine.inspect(src, dest)
            assertTrue(plan.toString(), plan.eligible)
            assertEquals(kind, plan.formatKind)
            assertEquals(1, plan.fileCount)
            assertEquals(plan.normalRequiredBytes, plan.lowSpaceRequiredBytes)
            assertTrue(LowSpaceFormatDetector.supportsName(src.name))
            val limited = LowSpaceZipEngine(tmp.newFolder(), LowSpaceLimits(maxEntryBytes = 10))
            assertEquals(LowSpaceFailure.RATIO_LIMIT_EXCEEDED, limited.inspect(src, dest).failure)
            // BZip2 may pad its last byte. Flip the block CRC, not a padding bit.
            val corrupt = bytes.clone().apply {
                val pos = if (kind == LowSpaceFormatKind.BZIP2) 10 else lastIndex
                this[pos] = (this[pos].toInt() xor 1).toByte()
            }
            for (bad in listOf(bytes + bytes.copyOf(4), bytes + 0x7f.toByte(), bytes.copyOf(bytes.size - 1), corrupt)) {
                src.writeBytes(bad)
                assertTrue("$kind accepted malformed input", engine.run(src, dest) is LowSpaceRunResult.Failed)
                assertArrayEquals(bad, src.readBytes())
                assertNoPublishedStandaloneOutput(dest)
            }
            src.writeBytes(bytes)
            val conflict = File(dest, "данные.log").apply { writeText("keep") }
            assertTrue(engine.run(src, dest) is LowSpaceRunResult.Failed)
            assertArrayEquals(bytes, src.readBytes())
            assertEquals("keep", conflict.readText())
            val output = tmp.newFolder()
            val mtime = java.nio.file.attribute.FileTime.fromMillis(1_704_164_645_123L)
            java.nio.file.Files.setLastModifiedTime(src.toPath(), mtime)
            val expectedTime = java.nio.file.Files.getLastModifiedTime(src.toPath()).toMillis()
            val result = engine.run(src, output, deleteEmptyZip = false)
            assertTrue("$kind $result", result is LowSpaceRunResult.Completed)
            val published = File(output, "данные.log")
            assertEquals("Plain frame payload\n", published.readText())
            assertEquals("$kind original source mtime", expectedTime,
                java.nio.file.Files.getLastModifiedTime(published.toPath()).toMillis())
            assertArrayEquals(MoltFrame.trailer(kind), src.readBytes())
            assertArrayEquals(ByteArray(0), com.kerneldroid.karchiver.data.RustBridge.lowspaceDecodeTar(src.readBytes(), codec))
            assertEquals(LowSpaceFailure.EMPTY, engine.inspect(src, output).failure)
            src.writeBytes(if (kind == LowSpaceFormatKind.XZ) bytes + ByteArray(4) + bytes + ByteArray(8) else bytes + bytes)
            val both = tmp.newFolder()
            assertTrue("$kind concatenated", engine.run(src, both, deleteEmptyZip = false) is LowSpaceRunResult.Completed)
            assertEquals("Plain frame payload\n".repeat(2), File(both, "данные.log").readText())
        }
    }

    @Test fun changedSourceLengthCannotIncreaseApprovedFrameRead() {
        org.junit.Assume.assumeTrue(LowSpaceRustBridge.isAvailable())
        val source = object : RandomAccessSource {
            var reads = 0
            override val length get() = if (reads++ == 0) 64L else 65L
            override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
                assertEquals(64, count)
            }
            override fun close() = Unit
        }
        val failure = assertThrows(LowSpaceException::class.java) {
            MoltFrame.open(LowSpaceFormatKind.GZIP, source, LowSpaceLimits()).close()
        }
        assertEquals(LowSpaceFailure.SOURCE_CHANGED, failure.failure)
    }

    @Test fun standaloneZstdRejectsMetadataOnlyFrameWithoutPublication() {
        org.junit.Assume.assumeTrue(LowSpaceRustBridge.isAvailable())
        // Zstd skippable frames carry application metadata, not a compressed data stream.
        val metadata = byteArrayOf(0x50, 0x2a, 0x4d, 0x18, 4, 0, 0, 0, 1, 2, 3, 4)
        val src = tmp.newFile("metadata.zst").apply { writeBytes(metadata) }
        val dest = tmp.newFolder()
        assertTrue(LowSpaceZipEngine(tmp.newFolder()).run(src, dest) is LowSpaceRunResult.Failed)
        assertArrayEquals(metadata, src.readBytes())
        assertTrue(dest.listFiles()!!.isEmpty())
    }

    @Test fun tarFromDotKeepsNestedDirectoriesAndRejectsNormalizedNameCollisions() {
        // GNU tar --format=gnu --sort=name --owner=0 --group=0 --mtime=@0 -cf out.tar -C input .
        val gnu = "1f8b0800000000000203edd14b0ac2301845e17fec2ab282240d79ac27900885a2d246d0dd5b9c597498a278bec9bdf3a38d7467572984e7aeb6fbe647eb9da8203bb82e2dcf4ac99fd2a68cb3f9bafed159faefd7ff384e55b75bebd73f7affb9ff905efb0fd6a528cad2bfbb535d5a2dea92efd3399783000000000000000000000000e0b73c00a1a54c3500280000"
        // Two ordinary ustar files, "./log.txt" and "log.txt".
        val collision = "1f8b0800000000000203edd33d0ac2401080d1398a27c88f59e37952a51102c90ae2e95dad248d10884dde6b669866aaafaa6fd358e5478efd34459fd26716eb59b45ffbfb7e4d6d17a726fee0bee4612e2fe3989ec191ed5fffa6fecf975efffa0700000000000000e0971708752fe800280000"
        for (wrapped in listOf(false, true)) {
            if (wrapped && !LowSpaceRustBridge.isAvailable()) continue
            val dir = tmp.newFolder()
            val src = File(dir, if (wrapped) "nested.tar.gz" else "nested.tar")
            fun fixture(hex: String): ByteArray {
                val gz = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
                return if (wrapped) gz else java.util.zip.GZIPInputStream(gz.inputStream()).use { it.readBytes() }
            }
            val dest = tmp.newFolder()
            val engine = LowSpaceZipEngine(tmp.newFolder())
            val conflicting = fixture(collision)
            src.writeBytes(conflicting)
            val failed = engine.run(src, dest) as LowSpaceRunResult.Failed
            assertEquals(LowSpaceFailure.DUPLICATE_PATH, failed.failure)
            assertArrayEquals(conflicting, src.readBytes())
            assertTrue(dest.listFiles()!!.isEmpty())

            src.writeBytes(fixture(gnu))
            assertEquals(1, engine.inspect(src, dest).fileCount)
            val result = engine.run(src, dest, deleteEmptyZip = false)
            assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
            assertEquals("nested payload\n", File(dest, "dir/file.txt").readText())
            assertEquals(LowSpaceFailure.EMPTY, engine.inspect(src, dest).failure)
        }
    }

    private fun gzip(bytes: ByteArray): ByteArray {
        val buffer = java.io.ByteArrayOutputStream()
        java.util.zip.GZIPOutputStream(buffer).use { it.write(bytes) }
        return buffer.toByteArray()
    }

    @Test fun largeStandaloneStreamsMeasureAndReplayIntoOneStage() {
        org.junit.Assume.assumeTrue(LowSpaceRustBridge.isAvailable())
        val raw = ByteArray(9 * 1024 * 1024).also { java.util.Random(1).nextBytes(it) }
        val bytes = gzip(raw)
        assertTrue(bytes.size > 8 * 1024 * 1024)
        val journal = tmp.newFolder()
        val dest = tmp.newFolder()
        val src = tmp.newFile("large.dat.gz").apply { writeBytes(bytes) }
        val engine = LowSpaceZipEngine(journal)
        val plan = engine.inspect(src, dest)
        assertTrue(plan.toString(), plan.eligible)
        assertEquals(raw.size.toLong(), plan.totalUncompressedBytes)
        assertTrue(journal.listFiles()!!.all { it.name == MoltJournalLock.NAME && it.length() == 0L })
        assertTrue(dest.listFiles()!!.isEmpty())

        var calls = 0
        val paused = engine.run(src, dest, isCancelled = { ++calls > 100 })
        assertTrue(paused.toString(), paused is LowSpaceRunResult.Paused)
        assertArrayEquals(bytes, src.readBytes())
        assertNoPublishedStandaloneOutput(dest)

        val damaged = bytes.copyOf(bytes.size - 5)
        src.writeBytes(damaged)
        assertTrue(engine.run(src, dest) is LowSpaceRunResult.Failed)
        assertArrayEquals(damaged, src.readBytes())
        assertNoPublishedStandaloneOutput(dest)

        src.writeBytes(bytes)
        val result = engine.run(src, dest, deleteEmptyZip = false)
        assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
        assertArrayEquals(raw, File(dest, "large.dat").readBytes())
        assertEquals(listOf("large.dat"), dest.list()!!.toList())
        assertArrayEquals(MoltFrame.trailer(LowSpaceFormatKind.GZIP), src.readBytes())

        // A completed output can be reused after publication/restart without making another copy.
        src.writeBytes(bytes)
        val reused = engine.run(src, dest, deleteEmptyZip = false, isCancelled = {
            assertEquals(listOf("large.dat"), dest.list()!!.toList())
            false
        })
        assertTrue(reused.toString(), reused is LowSpaceRunResult.Completed)
        assertArrayEquals(raw, File(dest, "large.dat").readBytes())
    }

    @Test fun largeFrameChangedAtCutLeavesSourceUnshrunk() {
        org.junit.Assume.assumeTrue(LowSpaceRustBridge.isAvailable())
        val raw = ByteArray(9 * 1024 * 1024).also { java.util.Random(42).nextBytes(it) }
        val bytes = gzip(raw)
        val source = tmp.newFile("racing.gz").apply { writeBytes(bytes) }
        val changed = bytes.clone().apply { this[2000] = (this[2000].toInt() xor 1).toByte() }
        val dest = tmp.newFolder()
        val engine = LowSpaceZipEngine(tmp.newFolder())
        var mutated = false
        val result = engine.run(source, dest, deleteEmptyZip = false, onProgress = {
            if (!mutated && it.phase == LowSpacePhase.SHRINKING) {
                mutated = true
                source.writeBytes(changed)
            }
        })
        assertTrue(mutated)
        assertEquals(LowSpaceFailure.SOURCE_CHANGED, (result as LowSpaceRunResult.Failed).failure)
        assertArrayEquals(changed, source.readBytes())
    }

    @Test fun lz4ZeroLengthRawBlockIsNotAnEndMarker() {
        org.junit.Assume.assumeTrue(LowSpaceRustBridge.isAvailable())
        val bad = "04224d1860408214000080506c61696e206672616d65207061796c6f61640a00000080"
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val src = tmp.newFile("bad.lz4").apply { writeBytes(bad) }
        val dest = tmp.newFolder()
        assertTrue(LowSpaceZipEngine(tmp.newFolder()).run(src, dest) is LowSpaceRunResult.Failed)
        assertArrayEquals(bad, src.readBytes())
        assertNoPublishedStandaloneOutput(dest)
    }

    private fun assertNoPublishedStandaloneOutput(dest: File) {
        // Standalone replay now has the same durable exact owned-marker
        // cleanup as known-length archive members, including on host JVM.
        assertTrue(dest.listFiles()!!.isEmpty())
    }

    @Test fun interruptedStandaloneStageIsReclaimedBeforeReplayButLegacyUnknownFileSurvives() {
        org.junit.Assume.assumeTrue(LowSpaceRustBridge.isAvailable())
        val raw = ByteArray(128 * 4096) { it.toByte() }
        val archive = tmp.newFile("replay.gz").canonicalFile.apply { writeBytes(gzip(raw)) }
        val original = archive.readBytes()
        val dest = tmp.newFolder().canonicalFile
        val journal = tmp.newFolder().canonicalFile
        val scope = MoltStageLedger.Scope(archive, directNamedIdentity(archive).toString(), dest, null)
        val abandoned = MoltStageLedger(journal).create(scope, File(dest, "replay"), raw.size.toLong())
        // Model a process exiting before the stream finishes: the actual
        // private ticket + marker survive while only a prefix is decoded.
        abandoned.channel.use {
            it.write(java.nio.ByteBuffer.wrap(raw, 0, 65536))
            it.force(true)
        }
        val legacy = File(dest, ".karchiver-frame-00000000-0000-0000-0000-000000000000.kpart")
            .apply { writeText("unknown old stage") }
        val engine = LowSpaceZipEngine(journal)
        val plan = engine.inspect(archive, dest)
        assertTrue(plan.toString(), plan.eligible)
        assertTrue(plan.normalRequiredBytes >= 16L * 1024L * 1024L + raw.size + 4096L)
        assertArrayEquals(original, archive.readBytes())
        assertTrue(abandoned.file.exists()) // inspection is read-only
        val result = engine.run(archive, dest, deleteEmptyZip = false)
        assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
        assertFalse(abandoned.file.exists())
        assertEquals("unknown old stage", legacy.readText())
        assertArrayEquals(raw, File(dest, "replay").readBytes())
        assertArrayEquals(MoltFrame.trailer(LowSpaceFormatKind.GZIP), archive.readBytes())
        assertEquals(setOf(legacy.name, "replay"), dest.list()!!.toSet())
        assertTrue(journal.listFiles()!!.all { it.name == MoltJournalLock.NAME && it.length() == 0L })
    }

    @Test fun standaloneZstdMtimeAndReusedGzipArePreserved() {
        org.junit.Assume.assumeTrue(LowSpaceRustBridge.isAvailable())
        val mtime = java.nio.file.attribute.FileTime.fromMillis(1_704_164_645_123L)
        val zstd = tmp.newFile("zstd.txt.zst").canonicalFile.apply {
            writeBytes("28b52ffd0458b100004d6f6c74205a7374616e64617264207061796c6f616449bfe860"
                .chunked(2).map { it.toInt(16).toByte() }.toByteArray())
        }
        java.nio.file.Files.setLastModifiedTime(zstd.toPath(), mtime)
        val zdest = tmp.newFolder()
        assertTrue(LowSpaceZipEngine(tmp.newFolder()).run(zstd, zdest, deleteEmptyZip = false) is LowSpaceRunResult.Completed)
        assertEquals(mtime.toMillis(), java.nio.file.Files.getLastModifiedTime(File(zdest, "zstd.txt").toPath()).toMillis())

        val raw = "existing output".toByteArray()
        val src = tmp.newFile("existing.gz").canonicalFile.apply { writeBytes(gzip(raw)) }
        java.nio.file.Files.setLastModifiedTime(src.toPath(), mtime)
        val dest = tmp.newFolder()
        val output = File(dest, "existing").apply { writeBytes(raw) }
        val existingTime = java.nio.file.attribute.FileTime.fromMillis(1_600_000_000_321L)
        java.nio.file.Files.setLastModifiedTime(output.toPath(), existingTime)
        assertTrue(LowSpaceZipEngine(tmp.newFolder()).run(src, dest, deleteEmptyZip = false) is LowSpaceRunResult.Completed)
        assertEquals(existingTime.toMillis(), java.nio.file.Files.getLastModifiedTime(output.toPath()).toMillis())
        assertArrayEquals(raw, output.readBytes())
    }

    @Test fun standaloneReplayCannotOverwriteItsMarkerWhenDecodedLengthChanges() {
        org.junit.Assume.assumeTrue(LowSpaceRustBridge.isAvailable())
        val small = gzip(ByteArray(8192).also { java.util.Random(4).nextBytes(it) })
        val larger = gzip(ByteArray(16384).also { java.util.Random(5).nextBytes(it) })
        // Use a valid gzip FEXTRA field to equalize both compressed lengths.
        // The changed stream is valid but would write through the old EOF
        // marker if replay were not constrained to the first decoded length.
        val extra = larger.size - small.size - 2
        assertTrue(extra in 0..65535)
        val original = small.copyOfRange(0, 10).apply { this[3] = 4 } +
            byteArrayOf(extra.toByte(), (extra ushr 8).toByte()) + ByteArray(extra) +
            small.copyOfRange(10, small.size)
        assertEquals(larger.size, original.size)
        val archive = tmp.newFile("longer.gz").apply { writeBytes(original) }
        val dest = tmp.newFolder()
        val journal = tmp.newFolder()
        var changedAtReplay = false
        val engine = LowSpaceZipEngine(journal)
        assertTrue(engine.inspect(archive, dest).eligible)
        val result = engine.run(archive, dest, deleteEmptyZip = false, isCancelled = {
            if (!changedAtReplay && dest.listFiles()?.any { it.name.endsWith(".kpart") } == true) {
                changedAtReplay = true
                archive.writeBytes(larger)
            }
            false
        })
        assertTrue(changedAtReplay)
        assertTrue(result.toString(), result is LowSpaceRunResult.Failed)
        assertArrayEquals(larger, archive.readBytes())
        assertNoPublishedStandaloneOutput(dest)
        assertTrue(journal.listFiles()!!.all { it.name == MoltJournalLock.NAME && it.length() == 0L })
    }

    @Test fun standaloneReplayRejectsSameLengthValidDifferentPayload() {
        org.junit.Assume.assumeTrue(LowSpaceRustBridge.isAvailable())
        val original = gzip(ByteArray(32768).also { java.util.Random(10).nextBytes(it) })
        val different = gzip(ByteArray(32768).also { java.util.Random(11).nextBytes(it) })
        assertEquals(original.size, different.size)
        val archive = tmp.newFile("different.gz").apply { writeBytes(original) }
        val dest = tmp.newFolder()
        val journal = tmp.newFolder()
        var changedAtReplay = false
        val result = LowSpaceZipEngine(journal).run(archive, dest, deleteEmptyZip = false, isCancelled = {
            if (!changedAtReplay && dest.listFiles()?.any { it.name.endsWith(".kpart") } == true) {
                changedAtReplay = true
                archive.writeBytes(different)
            }
            false
        })
        assertTrue(changedAtReplay)
        assertEquals(LowSpaceFailure.SOURCE_CHANGED, (result as LowSpaceRunResult.Failed).failure)
        assertArrayEquals(different, archive.readBytes())
        assertNoPublishedStandaloneOutput(dest)
        assertTrue(journal.listFiles()!!.all { it.name == MoltJournalLock.NAME && it.length() == 0L })
    }

    @Test fun frameCloseDoesNotRemoveRepopulatedStageNameAfterSuccessfulRename() {
        org.junit.Assume.assumeTrue(LowSpaceRustBridge.isAvailable())
        val raw = ByteArray(65536) { it.toByte() }
        val archive = tmp.newFile("renamed.gz").apply { writeBytes(gzip(raw)) }
        val dest = tmp.newFolder()
        var replacement: File? = null
        val engine = LowSpaceZipEngine(tmp.newFolder(), renameNoReplace = { stage, output ->
            java.nio.file.Files.move(stage.toPath(), output.toPath())
            stage.writeText("new unrelated file")
            replacement = stage
            0
        })
        val result = engine.run(archive, dest, deleteEmptyZip = false)
        assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
        assertArrayEquals(raw, File(dest, "renamed").readBytes())
        assertEquals("new unrelated file", checkNotNull(replacement).readText())
        assertArrayEquals(MoltFrame.trailer(LowSpaceFormatKind.GZIP), archive.readBytes())
    }

    @Test fun frameCancellationNeverUnlinksASubstitutedTemporaryName() {
        org.junit.Assume.assumeTrue(LowSpaceRustBridge.isAvailable())
        val raw = ByteArray(2 * 1024 * 1024).also { java.util.Random(71).nextBytes(it) }
        val bytes = gzip(raw)
        val archive = tmp.newFile("cancel-stage.gz").apply { writeBytes(bytes) }
        val dest = tmp.newFolder()
        var replaced: File? = null
        val own = File(dest, "moved-stage")
        val result = LowSpaceZipEngine(tmp.newFolder()).run(archive, dest, deleteEmptyZip = false,
            isCancelled = {
                val stage = dest.listFiles()?.firstOrNull { it.name.startsWith(".karchiver-") && it.name.endsWith(".kpart") && it.length() > 0 }
                if (replaced == null && stage != null) {
                    java.nio.file.Files.move(stage.toPath(), own.toPath())
                    stage.writeText("user replacement")
                    replaced = stage
                }
                replaced != null
            })
        assertTrue(result.toString(), result is LowSpaceRunResult.Paused)
        assertEquals("user replacement", checkNotNull(replaced).readText())
        assertTrue(own.isFile)
        assertFalse(File(dest, "cancel-stage").exists())
        assertArrayEquals(bytes, archive.readBytes())
    }

    private fun appendTar(out: java.io.OutputStream, name: String, data: ByteArray) {
        val header = ByteArray(512)
        name.toByteArray().copyInto(header)
        fun octal(value: Int, offset: Int, width: Int) {
            value.toString(8).padStart(width - 1, '0').toByteArray().copyInto(header, offset)
        }
        octal(420,100,8); octal(0,108,8); octal(0,116,8)
        octal(data.size,124,12); octal(0,136,12)
        header.fill(32,148,156)
        header[156] = '0'.code.toByte()
        "ustar\u000000".toByteArray().copyInto(header,257)
        octal(header.sumOf { it.toInt() and 255 },148,7)
        header[155] = 32
        out.write(header)
        out.write(data)
        out.write(ByteArray((512 - data.size % 512) % 512))
    }

    @Test fun lz4FrameSignatureMayCrossJniChunkBoundary() {
        org.junit.Assume.assumeTrue(LowSpaceRustBridge.isAvailable())
        val raw = ByteArray(65519).also { java.util.Random(3).nextBytes(it) }
        val header = "04224d18604082".chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val block = java.nio.ByteBuffer.allocate(4).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            .putInt(raw.size or Int.MIN_VALUE).array()
        val frame = header + block + raw + ByteArray(4)
        assertEquals(65534, frame.size)
        val src = tmp.newFile("boundary.lz4").apply { writeBytes(frame + frame) }
        val dest = tmp.newFolder()
        val result = LowSpaceZipEngine(tmp.newFolder()).run(src, dest, deleteEmptyZip = false)
        assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
        assertArrayEquals(raw + raw, File(dest, "boundary").readBytes())
    }

    @Test fun wrappedTarAboveJournalCountNeverPublishes() {
        org.junit.Assume.assumeTrue(LowSpaceRustBridge.isAvailable())
        val tar = java.io.ByteArrayOutputStream().apply {
            for (i in 0..LowSpaceZipJournal.MAX_ATOMIC_OUTPUTS) {
                appendTar(this, "item-$i", i.toString().toByteArray())
            }
            write(ByteArray(1024))
        }.toByteArray()
        val src = tmp.newFile("over-budget.tar.gz").apply { writeBytes(gzip(tar)) }
        val original = src.readBytes()
        val dest = tmp.newFolder()
        val engine = LowSpaceZipEngine(tmp.newFolder())
        assertFalse(engine.inspect(src, dest).eligible)
        assertTrue(engine.run(src, dest) is LowSpaceRunResult.Failed)
        assertArrayEquals(original, src.readBytes())
        assertTrue(dest.listFiles()!!.isEmpty())
    }

    @Test fun cancelledWrappedTarInspectionLeavesNoScratchOrOutput() {
        org.junit.Assume.assumeTrue(LowSpaceRustBridge.isAvailable())
        val raw = ByteArray(10 * 1024 * 1024).also { java.util.Random(7).nextBytes(it) }
        val tar = java.io.ByteArrayOutputStream().apply {
            appendTar(this, "nested/data.dat", raw)
            write(ByteArray(1024))
        }.toByteArray()
        val frames = gzip(tar)
        val src = tmp.newFile("cancel.tar.gz").apply { writeBytes(frames) }
        val journal = tmp.newFolder()
        val dest = tmp.newFolder()
        val engine = LowSpaceZipEngine(journal)
        var checks = 0
        val plan = engine.inspect(src, dest, isCancelled = { ++checks > 280 })
        assertFalse(plan.eligible)
        assertEquals(LowSpaceFailure.CANCELLED, plan.failure)
        assertArrayEquals(frames, src.readBytes())
        assertTrue(dest.listFiles()!!.isEmpty())
        assertTrue(journal.listFiles()!!.all { it.name == MoltJournalLock.NAME && it.length() == 0L })
    }

    @Test fun wrappedTarReplayRejectsChangedContentBeforePublicationAndCleansStagedFiles() {
        org.junit.Assume.assumeTrue(LowSpaceRustBridge.isAvailable())
        val raw = ByteArray(10 * 1024 * 1024).also { java.util.Random(19).nextBytes(it) }
        val tar = java.io.ByteArrayOutputStream().apply {
            appendTar(this, "first.txt", "first".toByteArray())
            appendTar(this, "large.dat", raw)
            write(ByteArray(1024))
        }.toByteArray()
        val packed = gzip(tar)
        val changed = packed.clone().apply {
            val late = size - 4000
            this[late] = (this[late].toInt() xor 1).toByte()
        }
        val src = tmp.newFile("replay.tar.gz").apply { writeBytes(packed) }
        val journal = tmp.newFolder()
        val dest = tmp.newFolder()
        val engine = LowSpaceZipEngine(journal)
        var observedReplay = false
        val result = engine.run(src, dest, deleteEmptyZip = false, onProgress = {
            if (!observedReplay && it.phase == LowSpacePhase.EXTRACTING && it.currentEntry == "large.dat") {
                observedReplay = true
                src.writeBytes(changed)
            }
        })
        assertTrue(observedReplay)
        assertTrue(result.toString(), result is LowSpaceRunResult.Failed)
        assertArrayEquals(changed, src.readBytes())
        assertTrue(dest.listFiles()!!.isEmpty())
        assertTrue(journal.listFiles()!!.all { it.name == MoltJournalLock.NAME && it.length() == 0L })
    }

    @Test fun cancellingWrappedTarReplayJoinsDecoderAndRemovesTemporaryFiles() {
        org.junit.Assume.assumeTrue(LowSpaceRustBridge.isAvailable())
        val raw = ByteArray(9 * 1024 * 1024).also { java.util.Random(23).nextBytes(it) }
        val tar = java.io.ByteArrayOutputStream().apply {
            appendTar(this, "first.txt", "first".toByteArray())
            appendTar(this, "payload.dat", raw)
            write(ByteArray(1024))
        }.toByteArray()
        val packed = gzip(tar)
        val src = tmp.newFile("paused.tar.gz").apply { writeBytes(packed) }
        val journal = tmp.newFolder()
        val dest = tmp.newFolder()
        val engine = LowSpaceZipEngine(journal)
        val cancel = java.util.concurrent.atomic.AtomicBoolean(false)
        val result = engine.run(src, dest, deleteEmptyZip = false, onProgress = {
            if (it.phase == LowSpacePhase.EXTRACTING && it.currentEntry == "payload.dat") cancel.set(true)
        }, isCancelled = cancel::get)
        assertTrue(result.toString(), result is LowSpaceRunResult.Paused)
        assertArrayEquals(packed, src.readBytes())
        assertTrue(dest.listFiles()!!.isEmpty())
        assertTrue(journal.listFiles()!!.all { it.name == MoltJournalLock.NAME && it.length() == 0L })
        assertTrue(Thread.getAllStackTraces().keys.none { it.name == "Molt-TAR-decoder" && it.isAlive })
    }

    @Test fun largeWrappedTarStreamsWithoutScratchAndAcceptsSplitGzipFrames() {
        org.junit.Assume.assumeTrue(LowSpaceRustBridge.isAvailable())
        val raw = ByteArray(9 * 1024 * 1024).also { java.util.Random(2).nextBytes(it) }
        val tar = java.io.ByteArrayOutputStream().apply {
            appendTar(this, "nested/main.dat", raw)
            for (i in 0..89) appendTar(this, "nested/small-$i.txt", "item-$i".toByteArray())
            appendTar(this, "nested/end.txt", "tail".toByteArray())
            write(ByteArray(1024))
        }.toByteArray()
        val split = tar.size / 2
        // A valid TAR split across two separately checksummed gzip members.
        val frames = gzip(tar.copyOfRange(0, split)) + gzip(tar.copyOfRange(split, tar.size))
        val src = tmp.newFile("large.tar.gz").apply { writeBytes(frames) }
        val dir = tmp.newFolder()
        val dest = tmp.newFolder()
        val engine = LowSpaceZipEngine(dir)
        val plan = engine.inspect(src, dest)
        assertTrue(plan.toString(), plan.eligible)
        assertEquals(92, plan.fileCount)
        assertEquals(plan.normalRequiredBytes, plan.lowSpaceRequiredBytes)
        assertTrue(plan.lowSpaceRequiredBytes >= raw.size.toLong() + 16L * 1024 * 1024)
        assertTrue(plan.lowSpaceRequiredBytes < raw.size.toLong() + tar.size + 16L * 1024 * 1024)
        // The read-only scan does not need a writable journal or a decoded spool.
        val unwritableScratch = tmp.newFile()
        val noScratch = LowSpaceZipEngine(unwritableScratch).inspect(src, dest)
        assertTrue(noScratch.toString(), noScratch.eligible)
        assertTrue(dir.listFiles()!!.isEmpty())
        val result = engine.run(src, dest, deleteEmptyZip = false)
        assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
        assertArrayEquals(raw, File(dest, "nested/main.dat").readBytes())
        assertEquals("tail", File(dest, "nested/end.txt").readText())
        for (i in 0..89) assertEquals("item-$i", File(dest, "nested/small-$i.txt").readText())
        // The permanent interprocess lock must survive the last writer.
        // No decoded spool, WAL or temporary payload may remain beside it.
        val lock = dir.listFiles()!!.single()
        assertEquals(MoltJournalLock.NAME, lock.name)
        assertTrue(java.nio.file.Files.isRegularFile(lock.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assertEquals(0L, lock.length())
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

    @Test fun alignedGzipFramesRetireAllocatedSuffixBetweenBatchesAndResume() {
        org.junit.Assume.assumeTrue(LowSpaceRustBridge.isAvailable())
        val raw = (0..2).map { i ->
            ByteArray(1024 * 1024).also { java.util.Random(101L + i).nextBytes(it) }
        }
        val frames = raw.mapIndexed { i, bytes ->
            gzip(java.io.ByteArrayOutputStream().apply {
                appendTar(this, "member-$i.dat", bytes)
                if (i == 2) write(ByteArray(1024))
            }.toByteArray())
        }
        val src = tmp.newFile("aligned.tar.gz").apply {
            outputStream().use { out -> frames.forEach(out::write) }
        }
        val dest = tmp.newFolder()
        val journal = tmp.newFolder()
        val engine = LowSpaceZipEngine(journal)
        val plan = engine.inspect(src, dest)
        assertTrue(plan.toString(), plan.eligible)
        assertEquals(3, plan.fileCount)
        assertTrue(plan.toString(), plan.lowSpaceRequiredBytes < plan.normalRequiredBytes)

        // Linux stat reports physical allocation (512-byte sectors), not
        // merely the logical file length. Other hosts still test recovery.
        fun allocated(): Long {
            val p = ProcessBuilder("stat", "-c", "%b", src.absolutePath).start()
            val n = p.inputStream.bufferedReader().use { it.readText().trim().toLong() }
            assertEquals(0, p.waitFor())
            return n * 512
        }
        val linux = System.getProperty("os.name") == "Linux"
        val allocatedBefore = if (linux) allocated() else 0L
        val cancel = java.util.concurrent.atomic.AtomicBoolean()
        engine.committedOutputObserver = { cancel.set(true) }
        val pause = engine.run(src, dest, deleteEmptyZip = false, isCancelled = cancel::get)
        assertTrue(pause.toString(), pause is LowSpaceRunResult.Paused)
        assertEquals(setOf("member-2.dat"), dest.list()!!.toSet())
        assertArrayEquals(raw[2], File(dest, "member-2.dat").readBytes())
        val remainder = frames[0] + frames[1] + checkNotNull(MoltFrame.trailer(LowSpaceFormatKind.TAR_GZ))
        assertArrayEquals(remainder, src.readBytes())
        if (linux) assertTrue("Physical allocation did not drop", allocatedBefore - allocated() > 900 * 1024)
        val pending = checkNotNull(engine.loadPendingJob())
        assertEquals(2, pending.remainingEntries)
        assertEquals(MoltRecoveryStage.COMMITTED_REMAINDER, pending.recoveryStage)
        assertEquals(2, engine.inspect(src, dest).fileCount)

        // Same-length, still-valid gzip metadata edit: retained-prefix proof
        // must refuse it before any new output or source mutation.
        val changed = remainder.clone().apply { this[4] = (this[4].toInt() xor 1).toByte() }
        src.writeBytes(changed)
        val resumedEngine = LowSpaceZipEngine(journal)
        val refused = resumedEngine.resumePendingJob()
        assertEquals(LowSpaceFailure.SOURCE_CHANGED, (refused as LowSpaceRunResult.Failed).failure)
        assertArrayEquals(changed, src.readBytes())
        assertEquals(setOf("member-2.dat"), dest.list()!!.toSet())

        src.writeBytes(remainder)
        val done = resumedEngine.resumePendingJob()
        assertTrue(done.toString(), done is LowSpaceRunResult.Completed)
        raw.forEachIndexed { i, bytes -> assertArrayEquals(bytes, File(dest, "member-$i.dat").readBytes()) }
        assertArrayEquals(MoltFrame.trailer(LowSpaceFormatKind.TAR_GZ), src.readBytes())
        assertNull(resumedEngine.loadPendingJob())
    }

    @Test fun singleGzipMemberFlushProjectionRetiresVerifiedTarSuffix() {
        org.junit.Assume.assumeTrue(LowSpaceRustBridge.isAvailable())
        val raw = (0..2).map { i ->
            ByteArray(1024 * 1024).also { java.util.Random(301L + i).nextBytes(it) }
        }
        val buffer = java.io.ByteArrayOutputStream()
        java.util.zip.GZIPOutputStream(buffer, 65536, true).use { gz ->
            raw.forEachIndexed { i, bytes ->
                appendTar(gz, "single-$i.dat", bytes)
                if (i < raw.lastIndex) gz.flush() // One gzip member; Z_SYNC_FLUSH in its DEFLATE stream.
            }
            gz.write(ByteArray(1024))
        }
        // GNU-style FNAME plus FEXTRA, FCOMMENT and FHCRC. Those bytes must
        // remain untouched across the intra-member DEFLATE cut.
        val plain = buffer.toByteArray()
        val header = plain.copyOf(10).apply { this[3] = 0x1f } +
            byteArrayOf(6, 0, 75, 65, 2, 0, 0, -1) + "fixture.tar\u0000note\u0000".toByteArray(Charsets.US_ASCII)
        val crc = java.util.zip.CRC32().apply { update(header) }.value
        val original = header + byteArrayOf(crc.toByte(), (crc ushr 8).toByte()) + plain.copyOfRange(10, plain.size)
        val archive = tmp.newFile("single-frame.tar.gz").apply { writeBytes(original) }
        val dest = tmp.newFolder()
        val journal = tmp.newFolder()
        val engine = LowSpaceZipEngine(journal)
        val plan = engine.inspect(archive, dest)
        assertTrue(plan.toString(), plan.eligible)
        assertTrue(plan.toString(), plan.lowSpaceRequiredBytes < plan.normalRequiredBytes)
        val canceled = java.util.concurrent.atomic.AtomicBoolean()
        engine.committedOutputObserver = { canceled.set(true) }
        val paused = engine.run(archive, dest, deleteEmptyZip = false, isCancelled = canceled::get)
        assertTrue(paused.toString(), paused is LowSpaceRunResult.Paused)
        assertEquals(setOf("single-2.dat"), dest.list()!!.toSet())
        assertArrayEquals(raw[2], File(dest, "single-2.dat").readBytes())
        assertTrue(archive.length() < original.size - 900 * 1024)
        val marker = archive.readBytes().takeLast(MoltGzipProjection.markerSize).toByteArray()
        assertTrue(MoltGzipProjection.validMarker(marker))
        assertEquals(2, engine.inspect(archive, dest).fileCount)
        val result = LowSpaceZipEngine(journal).resumePendingJob()
        assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
        raw.forEachIndexed { i, bytes -> assertArrayEquals(bytes, File(dest, "single-$i.dat").readBytes()) }
        assertArrayEquals(MoltFrame.trailer(LowSpaceFormatKind.TAR_GZ), archive.readBytes())
    }

    @Test fun arbitraryFlushMagicInsideStoredPayloadCannotAuthorizeProjection() {
        org.junit.Assume.assumeTrue(LowSpaceRustBridge.isAvailable())
        val data = ByteArray(20000) { 7 }.apply { byteArrayOf(0, 0, -1, -1).copyInto(this, 1000) }
        val tar = java.io.ByteArrayOutputStream().apply {
            appendTar(this, "first", data)
            appendTar(this, "second", "small".toByteArray())
            write(ByteArray(1024))
        }.toByteArray()
        val raw = java.io.ByteArrayOutputStream()
        val deflater = java.util.zip.Deflater(0, true)
        java.util.zip.DeflaterOutputStream(raw, deflater).use { it.write(tar) }
        deflater.end()
        val crc = java.util.zip.CRC32().apply { update(tar) }.value
        val trailer = ByteArray(8) { i -> if (i < 4) (crc ushr (i * 8)).toByte()
            else (tar.size ushr ((i - 4) * 8)).toByte() }
        val bytes = byteArrayOf(0x1f, 0x8b.toByte(), 8, 0, 0, 0, 0, 0, 0, 0) + raw.toByteArray() + trailer
        val source = tmp.newFile("false-flush.tar.gz").apply { writeBytes(bytes) }
        val dest = tmp.newFolder()
        val engine = LowSpaceZipEngine(tmp.newFolder())
        val plan = engine.inspect(source, dest)
        assertTrue(plan.toString(), plan.eligible)
        assertEquals(plan.normalRequiredBytes, plan.lowSpaceRequiredBytes)
        val result = engine.run(source, dest, deleteEmptyZip = false)
        assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
        assertArrayEquals(data, File(dest, "first").readBytes())
    }
}
