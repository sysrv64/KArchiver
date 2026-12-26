package com.kerneldroid.karchiver.data.lowspace

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

class MoltSparseTarTest {
    @get:Rule val tmp = TemporaryFolder()

    // Actual GNU tar --format=pax --sparse --sparse-version=1.0
    // generated from a file with leading, interior and trailing holes, followed
    // by an ordinary file. The PAX header's logical size is 3 MiB + 37 bytes.
    private val wrapped = "1f8b0800000000000003eddcc18e93501406e0ae790a9e807281c2b8e84217eaca98181fe09a6252d3ce34c024d5a717d18c4da3aea665e27cdfe6dc1c16e792cbcff266cbf7f1f8b68d9bb6eb9787f875771737d9260e8b47948feaaa9aeae8bce661553caca77e28ca55b3488f8fb989bfb9ef87d88de3af31eb092a8af4cdbb8f597f885ddf66fbf8e5ae5b87e4acbbbd1dbb795286d3ee6ddcb7eb932fe6ec71d7c65dbffdd6aecb50ad9a7a95ccfda6fc49b61ccfecc37464afb7bb36ab2ff013f867fe4308a7ff825ff96f9ab048af92c9679eff32a9f2177512eaf2a64a425edd8c594d8ab1fe88fbcfe0e6a2fbff7a09000000000000000000000000000000cc6ec6ab075e01000000000000000000000000000000b39bf1ea01000000785ee2e7a1edb2e1385c70463eaaab6aaaa3f39ae745f97b3df59b3a2f16697ec13d3db8ef87d88d23af31eb099ace3fed0fb1ebdb74dfee3fb5dddc5b02e00abe0335f0780500a00000"
        .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun tar() = GZIPInputStream(wrapped.inputStream()).use { it.readBytes() }
    private fun pax01(): ByteArray =
        requireNotNull(javaClass.getResourceAsStream("/molt/pax-01-sparse.tar.gz")).use { it.readBytes() }
    private fun gzip(bytes: ByteArray): ByteArray = ByteArrayOutputStream().apply {
        GZIPOutputStream(this).use { it.write(bytes) }
    }.toByteArray()
    private fun expected() = ByteArray(3 * 1024 * 1024 + 37).apply {
        fill('A'.code.toByte(), 4096, 4096 + 16384)
        fill('B'.code.toByte(), 1024 * 1024 + 123, 1024 * 1024 + 123 + 16384)
    }

    @Test fun gnuPaxSparsePreservesEveryLogicalByteAndTrailerInDirectAndWrappedTar() {
        for (compressed in listOf(false, true)) {
            if (compressed && !LowSpaceRustBridge.isAvailable()) continue
            val packed = if (compressed) wrapped else tar()
            val src = File(tmp.newFolder(), if (compressed) "sparse.tar.gz" else "sparse.tar").apply { writeBytes(packed) }
            val dest = tmp.newFolder()
            val engine = LowSpaceZipEngine(tmp.newFolder())
            val plan = engine.inspect(src, dest)
            assertTrue(plan.toString(), plan.eligible)
            assertEquals(2, plan.fileCount)
            assertEquals(expected().size.toLong() + 19, plan.totalUncompressedBytes)
            assertTrue(plan.lowSpaceRequiredBytes >= expected().size.toLong())
            assertTrue(plan.copyFallbackRequiredBytes >= plan.lowSpaceRequiredBytes)
            val run = engine.run(src, dest, deleteEmptyZip = false)
            assertTrue(run.toString(), run is LowSpaceRunResult.Completed)
            assertArrayEquals(expected(), File(dest, "payload.dat").readBytes())
            assertEquals("after sparse member", File(dest, "after.txt").readText())
            val remainder = if (compressed) checkNotNull(MoltFrame.trailer(LowSpaceFormatKind.TAR_GZ)) else ByteArray(1024)
            assertArrayEquals(remainder, src.readBytes())
            assertEquals(LowSpaceFailure.EMPTY, engine.inspect(src, dest).failure)
        }
    }

    @Test fun actualGnuSparseLongNestedNameAndCompletelyEmptyExtentFile() {
        // Separate GNU-generated PAX 1.0 fixture: a nested long name plus a
        // completely sparse 512 KiB file containing only the final hole marker.
        val compressedFixture = "1f8b0800000000000003eddacb6ac240188661d77315de80714e4974e1b6edaa144a37dd4d716853622c8905e9d537da2c3c54a530464bde673361084cc2377ffe59a4f0d5c24f87bd7392b5348ed7636d77fce53ad53aedf5e3b33e55e3b35ab8b25eb28db5ae50f193ff835bde7937f5653574793e789be73e7ac98a306bac424dac3d98bf4ad476fecac4b1ecf59761963faee3f96bddbfbd7f8aaa0f57563e9ab9f77939516267362bea5929cc7873b670333f69b6cfe69e11466ede567a9757d9979fc4daead1485cfa85b1a509b00eec719dd74d56a79884fd089ca87fb5f7fd57562575fdb752931daf7f259aba94546617edf7ff7c5ebc0e96219deaffd6ecf47f630dfdbf1d7fe9ff5aa6870e00e137cd594553b7e09cb272a0ff07cdf378fdebfdfe6f4c6234fdbf0d5a58394ec4488d3527810e7a060000000000000000000000ffdea5ff3f000000000000000000000084f10d31be404600500000"
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        for (compressed in listOf(false, true)) {
            if (compressed && !LowSpaceRustBridge.isAvailable()) continue
            val data = if (compressed) compressedFixture else GZIPInputStream(compressedFixture.inputStream()).use { it.readBytes() }
            val src = File(tmp.newFolder(), if (compressed) "long.tar.gz" else "long.tar").apply { writeBytes(data) }
            val dest = tmp.newFolder()
            val engine = LowSpaceZipEngine(tmp.newFolder())
            assertTrue(engine.inspect(src, dest).eligible)
            val result = engine.run(src, dest, deleteEmptyZip = false)
            assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
            assertArrayEquals(ByteArray(524288), File(dest, "nested/all-hole.bin").readBytes())
            val expected = ByteArray(524288).apply { fill('Z'.code.toByte(), 4096, 4096 + 8192) }
            assertArrayEquals(expected, File(dest, "nested/long-" + "x".repeat(170) + ".dat").readBytes())
        }
    }

    @Test fun gnuPax01InlineMapPreservesHolesAndUsesTheRealLongName() {
        val wrapped01 = pax01()
        for (compressed in listOf(false, true)) {
            if (compressed && !LowSpaceRustBridge.isAvailable()) continue
            val original = if (compressed) wrapped01 else
                GZIPInputStream(wrapped01.inputStream()).use { it.readBytes() }
            val src = tmp.newFile(if (compressed) "pax01.tar.gz" else "pax01.tar").apply { writeBytes(original) }
            val dest = tmp.newFolder()
            val engine = LowSpaceZipEngine(tmp.newFolder())
            val plan = engine.inspect(src, dest)
            assertTrue(plan.toString(), plan.eligible)
            assertEquals(4, plan.fileCount)
            assertEquals(expected().size.toLong() + 2 * 524288 + 19, plan.totalUncompressedBytes)
            val result = engine.run(src, dest, deleteEmptyZip = false)
            assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
            assertArrayEquals(expected(), File(dest, "payload.dat").readBytes())
            assertArrayEquals(ByteArray(524288), File(dest, "hole.bin").readBytes())
            val nested = File(dest, "nested/long-" + "x".repeat(170) + ".dat")
            assertArrayEquals(ByteArray(524288).apply { fill('Z'.code.toByte(), 4096, 4096 + 8192) }, nested.readBytes())
            assertEquals(listOf(nested), nested.parentFile!!.listFiles()!!.toList())
            assertEquals("after sparse member", File(dest, "after.txt").readText())
            val remainder = if (compressed) checkNotNull(MoltFrame.trailer(LowSpaceFormatKind.TAR_GZ)) else ByteArray(1024)
            assertArrayEquals(remainder, src.readBytes())
        }
    }

    @Test fun gnuPax01RefusesInconsistentMapOrCompetingAliasBeforePublication() {
        val original = GZIPInputStream(pax01().inputStream()).use { it.readBytes() }
        val bad = listOf(
            change(original, "GNU.sparse.numblocks=3", "GNU.sparse.numblocks=2"),
            change(original, "4096,16384,1048576,20480", "4096,16384,0008192,20480"),
            change(original, "4096,16384,1048576,20480", "4096,16383,1048576,20480"),
            change(original, "3145765,0\n", "3145765,1\n"),
            change(original, "GNU.sparse.name=payload.dat", "GNU.sparse.name=../evil.dat"),
            change(original, "path=nested/GNUSparseFile.", "path=nested/GNUSparseFail.")
        )
        for (compressed in listOf(false, true)) {
            if (compressed && !LowSpaceRustBridge.isAvailable()) continue
            for (corrupt in bad) {
                val packed = if (compressed) gzip(corrupt) else corrupt
                val src = File(tmp.newFolder(), if (compressed) "bad01.tar.gz" else "bad01.tar").apply { writeBytes(packed) }
                val dest = tmp.newFolder()
                val engine = LowSpaceZipEngine(tmp.newFolder())
                assertFalse(engine.inspect(src, dest).eligible)
                assertTrue(engine.run(src, dest) is LowSpaceRunResult.Failed)
                assertArrayEquals(packed, src.readBytes())
                assertTrue(dest.listFiles()!!.isEmpty())
                assertEquals(LowSpacePendingStatus.None, engine.pendingJobStatus())
            }
        }
    }

    @Test fun gnuPax10RecognizesOnlyTheExactTruncatedUstarDirectoryAlias() {
        val wrap = requireNotNull(javaClass.getResourceAsStream("/molt/pax-10-truncated-alias.tar.gz")).use { it.readBytes() }
        val original = GZIPInputStream(wrap.inputStream()).use { it.readBytes() }
        val bad = change(original, "/приб\n", "/прик\n")
        val directory = "метео-" + "層".repeat(26) + "/прибор-" + "λ".repeat(48)
        val fileName = "замер-" + "ж".repeat(50) + ".bin"
        val golden = ByteArray(524288).apply { fill('Z'.code.toByte(), 4096, 4096 + 8192) }
        for (compressed in listOf(false, true)) {
            if (compressed && !LowSpaceRustBridge.isAvailable()) continue
            val source = File(tmp.newFolder(), if (compressed) "unicode.tar.gz" else "unicode.tar")
            val dest = tmp.newFolder()
            val engine = LowSpaceZipEngine(tmp.newFolder())
            val corrupted = if (compressed) gzip(bad) else bad
            source.writeBytes(corrupted)
            assertFalse(engine.inspect(source, dest).eligible)
            assertTrue(engine.run(source, dest) is LowSpaceRunResult.Failed)
            assertArrayEquals(corrupted, source.readBytes())
            assertTrue(dest.listFiles()!!.isEmpty())
            assertEquals(LowSpacePendingStatus.None, engine.pendingJobStatus())

            source.writeBytes(if (compressed) wrap else original)
            val plan = engine.inspect(source, dest)
            assertTrue(plan.toString(), plan.eligible)
            assertEquals(2, plan.fileCount)
            val result = engine.run(source, dest, deleteEmptyZip = false)
            assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
            assertArrayEquals(golden, File(dest, "$directory/$fileName").readBytes())
            assertArrayEquals(ByteArray(524288), File(dest, "$directory/пустое-место.bin").readBytes())
            assertEquals(2, dest.walkTopDown().count(File::isFile))
        }
    }

    @Test fun rollbackRevalidatesSparseOriginalAndKeepsVerifiedOutputs() {
        for (compressed in listOf(false, true)) {
            if (compressed && !LowSpaceRustBridge.isAvailable()) continue
            val original = if (compressed) wrapped else tar()
            val kind = if (compressed) LowSpaceFormatKind.TAR_GZ else LowSpaceFormatKind.TAR
            val src = File(tmp.newFolder(), if (compressed) "recovery.tar.gz" else "recovery.tar").apply { writeBytes(original) }
            val dest = tmp.newFolder()
            val payload = expected()
            val after = "after sparse member".toByteArray()
            File(dest, "payload.dat").writeBytes(payload)
            File(dest, "after.txt").writeBytes(after)
            val journalDir = tmp.newFolder()
            val patch = if (compressed) checkNotNull(MoltFrame.trailer(kind)) else ByteArray(1024)
            val oldPatch = original.copyOf(patch.size)
            val device = java.nio.file.Files.getAttribute(src.toPath(), "unix:dev")
            val inode = java.nio.file.Files.getAttribute(src.toPath(), "unix:ino")
            val intent = CutIntent(
                archivePath = src.canonicalPath, destDir = dest.canonicalPath,
                sourceId = "$device:$inode", deleteEmptyZip = false,
                boundary = 0, oldSize = original.size.toLong(), newSize = patch.size.toLong(),
                oldFileSha = sha256Hex(oldPatch), newFileSha = sha256Hex(patch),
                suffixSha = sha256Hex(original.copyOfRange(patch.size, original.size)),
                remainingEntries = 0, filesDone = 2, filesTotal = 2,
                reclaimedBytes = (original.size - patch.size).toLong(), patch = patch, oldPatch = oldPatch,
                formatKind = kind, outputs = listOf(
                    CutOutput("payload.dat", false, payload.size.toLong(), sha256Hex(payload)),
                    CutOutput("after.txt", false, after.size.toLong(), sha256Hex(after))
                )
            )
            LowSpaceZipJournal(journalDir).saveIntent(intent)
            java.io.RandomAccessFile(src, "rw").use { it.write(patch, 0, patch.size - 1) }
            val engine = LowSpaceZipEngine(journalDir)
            assertEquals(LowSpaceRecoveryResult.RolledBack, engine.rollbackPendingCut(src, dest))
            assertArrayEquals(original, src.readBytes())
            assertArrayEquals(payload, File(dest, "payload.dat").readBytes())
            assertArrayEquals(after, File(dest, "after.txt").readBytes())
        }
    }

    private fun change(bytes: ByteArray, before: String, after: String): ByteArray {
        val old = before.toByteArray()
        val replacement = after.toByteArray()
        require(old.size == replacement.size)
        val out = bytes.clone()
        val start = (0..out.size - old.size).first { at -> old.indices.all { out[at + it] == old[it] } }
        replacement.copyInto(out, start)
        return out
    }

    @Test fun invalidSparseMapsAndNamesNeverPublishOrShrink() {
        val original = tar()
        val bad = listOf(
            change(original, "1048576\n20480", "0008192\n20480"), // overlapping extents
            change(original, "4096\n16384", "4096\n16383"), // packed length mismatch
            original.clone().apply { this[1536 + 70] = 1 }, // map padding is not zero
            change(original, "GNU.sparse.major=1", "GNU.sparse.major=2"),
            change(original, "GNU.sparse.name=payload.dat", "GNU.sparse.name=../evil.dat")
        )
        for (compressed in listOf(false, true)) {
            if (compressed && !LowSpaceRustBridge.isAvailable()) continue
            for (bytes in bad) {
                val packed = if (compressed) gzip(bytes) else bytes
                val src = File(tmp.newFolder(), if (compressed) "bad.tar.gz" else "bad.tar").apply { writeBytes(packed) }
                val dest = tmp.newFolder()
                val engine = LowSpaceZipEngine(tmp.newFolder())
                assertFalse(engine.inspect(src, dest).eligible)
                assertTrue(engine.run(src, dest) is LowSpaceRunResult.Failed)
                assertArrayEquals(packed, src.readBytes())
                assertTrue(dest.listFiles()!!.isEmpty())
            }
        }
    }

    @Test fun logicalExpansionLimitsAndSparseHoleCancellationLeaveSourceUntouched() {
        for (compressed in listOf(false, true)) {
            if (compressed && !LowSpaceRustBridge.isAvailable()) continue
            val packed = if (compressed) wrapped else tar()
            val src = File(tmp.newFolder(), if (compressed) "paused.tar.gz" else "paused.tar").apply { writeBytes(packed) }
            val dest = tmp.newFolder()
            val limited = LowSpaceZipEngine(tmp.newFolder(), LowSpaceLimits(maxCompressionRatio = 20.0))
            assertEquals(LowSpaceFailure.RATIO_LIMIT_EXCEEDED, limited.inspect(src, dest).failure)
            val engine = LowSpaceZipEngine(tmp.newFolder())
            val paused = AtomicBoolean(false)
            val result = engine.run(src, dest, deleteEmptyZip = false, onProgress = {
                if (it.phase == LowSpacePhase.EXTRACTING && it.currentEntry == "payload.dat") paused.set(true)
            }, isCancelled = paused::get)
            assertTrue(result.toString(), result is LowSpaceRunResult.Paused)
            assertArrayEquals(packed, src.readBytes())
            assertTrue(dest.listFiles()!!.isEmpty())
        }
    }
}
