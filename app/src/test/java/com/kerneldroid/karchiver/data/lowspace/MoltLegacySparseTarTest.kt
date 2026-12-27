package com.kerneldroid.karchiver.data.lowspace

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

class MoltLegacySparseTarTest {
    @get:Rule val tmp = TemporaryFolder()

    private val formats = listOf("pax00", "oldgnu")
    private val longPath = "nested/long-" + "ж".repeat(66) + ".dat"
    private fun wrapped(format: String): ByteArray = requireNotNull(
        javaClass.getResourceAsStream("/molt/$format-sparse.tar.gz")
    ).use { it.readBytes() }
    private fun inflate(bytes: ByteArray) = GZIPInputStream(bytes.inputStream()).use { it.readBytes() }
    private fun gzip(bytes: ByteArray): ByteArray = ByteArrayOutputStream().apply {
        GZIPOutputStream(this).use { it.write(bytes) }
    }.toByteArray()
    private fun golden() = ByteArray(128 * 65536 + 37).apply {
        repeat(128) { i -> fill((i + 1).toByte(), i * 65536 + 4096, i * 65536 + 8192) }
    }

    private fun verifyOutput(dest: File) {
        assertArrayEquals(golden(), File(dest, "many.bin").readBytes())
        assertArrayEquals(ByteArray(524288), File(dest, "hole.dat").readBytes())
        assertArrayEquals(ByteArray(524288).apply { fill('Z'.code.toByte(), 4096, 12288) }, File(dest, longPath).readBytes())
        assertEquals("after sparse member", File(dest, "after.txt").readText())
        repeat(64) { i ->
            val index = i.toString().padStart(2, '0')
            assertEquals("tail $index\n", File(dest, "tail-$index.txt").readText())
        }
        assertEquals(68, dest.walkTopDown().count(File::isFile))
    }

    @Test fun gnuTarSparseFormatsPreserveLogicalPayloadAndRealNames() {
        for (format in formats) {
            for (compressed in listOf(false, true)) {
                if (compressed && !LowSpaceRustBridge.isAvailable()) continue
                val bytes = wrapped(format)
                val original = if (compressed) bytes else inflate(bytes)
                val src = File(tmp.newFolder(), if (compressed) "$format.tar.gz" else "$format.tar").apply { writeBytes(original) }
                val dest = tmp.newFolder()
                val engine = LowSpaceZipEngine(tmp.newFolder())
                val plan = engine.inspect(src, dest)
                assertTrue("$format / $compressed: $plan", plan.eligible)
                assertEquals(68, plan.fileCount)
                assertEquals(128L * 65536 + 37 + 2 * 524288 + 19 + 64 * 8, plan.totalUncompressedBytes)
                val result = engine.run(src, dest, deleteEmptyZip = false)
                assertTrue("$format / $compressed: $result", result is LowSpaceRunResult.Completed)
                verifyOutput(dest)
                val remainder = if (compressed) checkNotNull(MoltFrame.trailer(LowSpaceFormatKind.TAR_GZ)) else ByteArray(1024)
                assertArrayEquals(remainder, src.readBytes())
                assertEquals(LowSpacePendingStatus.None, engine.pendingJobStatus())
            }
        }
    }

    @Test fun pauseAndResumeDirectTarRetainsCompleteLegacySparseMetadata() {
        for (format in formats) {
            val original = inflate(wrapped(format))
            val source = tmp.newFile("$format.tar").apply { writeBytes(original) }
            val dest = tmp.newFolder()
            val engine = LowSpaceZipEngine(tmp.newFolder())
            var stop = false
            val paused = engine.run(source, dest, deleteEmptyZip = false, onProgress = {
                if (it.phase == LowSpacePhase.SHRINKING) stop = true
            }, isCancelled = { stop })
            assertTrue("$format: $paused", paused is LowSpaceRunResult.Paused)
            assertFalse(File(dest, "many.bin").exists())
            assertTrue(File(dest, "tail-63.txt").isFile)
            val retained = engine.inspect(source, dest)
            assertTrue("$format: $retained", retained.eligible)
            assertEquals(4, retained.fileCount)
            // The old GNU extension chain (or PAX offset pairs) is part of the
            // retained physical prefix and should not be re-encoded on cut.
            val prefix = source.readBytes()
            assertArrayEquals(original.copyOf(prefix.size - 1024), prefix.copyOf(prefix.size - 1024))
            val done = engine.resumePendingJob(expectedArchive = source, expectedDestination = dest)
            assertTrue("$format: $done", done is LowSpaceRunResult.Completed)
            verifyOutput(dest)
        }
    }

    @Test fun malformedLegacyMapsNeverPublishOrShrink() {
        val pax = inflate(wrapped("pax00"))
        val old = inflate(wrapped("oldgnu"))
        val malformed = listOf(
            change(pax, "GNU.sparse.numblocks=129", "GNU.sparse.numblocks=128"),
            change(pax, "GNU.sparse.offset=69632", "GNU.sparse.offset=04096"),
            change(pax, "GNU.sparse.numbytes=4096", "GNU.sparse.numbytes=4095"),
            change(pax, "GNU.sparse.offset=4096", "GNU.sparse.numbyt=4096"),
            change(pax, "GNU.sparse.offset=4096", "GNU.sparse.offset=-100"),
            change(pax, "GNU.sparse.size=8388645", "GNU.sparse.size=0000010"),
            editedHeader(old, 0) { this[482] = 2 }, // nonboolean continuation
            editedHeader(old, 0) { this[369] = '1'.code.toByte() }, // multivolume offset
            editedHeader(old, 0) { this[397] = '9'.code.toByte() }, // invalid extent numeric suffix
            editedHeader(old, 0) { this[386] = 0xff.toByte() }, // negative extent
            old.clone().apply { this[512 + 504] = 2 },
            old.clone().apply { this[512 + 505] = 1 },
            old.clone().apply { fill(0, 512, 512 + 24) }, // descriptor gap
            old.clone().apply { fill(0, 512, 1024) }, // empty extension
            old.copyOf(1024), // truncated continuation chain and payload
            editedHeader(old, 0) { this[124] = '1'.code.toByte() } // bad stored length
        )
        for (corrupt in malformed) {
            for (compressed in listOf(false, true)) {
                if (compressed && !LowSpaceRustBridge.isAvailable()) continue
                val bytes = if (compressed) gzip(corrupt) else corrupt
                val src = File(tmp.newFolder(), if (compressed) "corrupt.tar.gz" else "corrupt.tar").apply { writeBytes(bytes) }
                val dest = tmp.newFolder()
                val engine = LowSpaceZipEngine(tmp.newFolder())
                val plan = engine.inspect(src, dest)
                assertFalse(plan.toString(), plan.eligible)
                assertTrue(engine.run(src, dest) is LowSpaceRunResult.Failed)
                assertArrayEquals(bytes, src.readBytes())
                assertTrue(dest.listFiles()!!.isEmpty())
                assertEquals(LowSpacePendingStatus.None, engine.pendingJobStatus())
            }
        }
    }

    @Test fun rejectsMissingEndDescriptorThatGnuTarCouldExtractAsAShorterFile() {
        // These are real GNU-generated sparse archives with only the terminal
        // zero-length descriptor removed. GNU tar has produced truncated
        // files (or an error) for these cases despite the declared real size.
        for (format in listOf("oldgnu", "pax00", "pax01", "pax10")) {
            val fixture = requireNotNull(javaClass.getResourceAsStream("/molt/$format-no-sparse-eof.tar.gz"))
                .use { it.readBytes() }
            for (compressed in listOf(false, true)) {
                if (compressed && !LowSpaceRustBridge.isAvailable()) continue
                val source = File(tmp.newFolder(), if (compressed) "$format.tar.gz" else "$format.tar")
                val original = if (compressed) fixture else inflate(fixture)
                source.writeBytes(original)
                val dest = tmp.newFolder()
                val engine = LowSpaceZipEngine(tmp.newFolder())
                val plan = engine.inspect(source, dest)
                assertFalse("$format / $compressed: $plan", plan.eligible)
                assertEquals(LowSpaceFailure.BAD_FORMAT, plan.failure)
                assertTrue(engine.run(source, dest) is LowSpaceRunResult.Failed)
                assertArrayEquals(original, source.readBytes())
                assertTrue(dest.listFiles()!!.isEmpty())
                assertEquals(LowSpacePendingStatus.None, engine.pendingJobStatus())
            }
        }
    }

    @Test fun sparseTypesRejectLinksAndSpecialFilesRatherThanTreatThemAsRegularData() {
        val old = inflate(wrapped("oldgnu"))
        for (type in listOf('1', '2', '3', '4', '6', 'K')) {
            val bytes = editedHeader(old, 0) { this[156] = type.code.toByte() }
            val src = File(tmp.newFolder(), "special.tar").apply { writeBytes(bytes) }
            val dest = tmp.newFolder()
            val engine = LowSpaceZipEngine(tmp.newFolder())
            assertFalse(engine.inspect(src, dest).eligible)
            assertTrue(engine.run(src, dest) is LowSpaceRunResult.Failed)
            assertArrayEquals(bytes, src.readBytes())
            assertTrue(dest.listFiles()!!.isEmpty())
        }
    }

    @Test fun sparseLegacyLogicalExpansionAndPauseBeforePublicationRemainSafe() {
        for (format in formats) {
            for (compressed in listOf(false, true)) {
                if (compressed && !LowSpaceRustBridge.isAvailable()) continue
                // Exclude the 64 tiny tail files here: cancellation should
                // interrupt the first batch while staging a sparse hole, not
                // arrive at the already completed first tail batch.
                val raw = inflate(wrapped(format))
                val tailName = "tail-00.txt".toByteArray()
                val cut = (0 until raw.size - 512 step 512).first { at ->
                    tailName.indices.all { raw[at + it] == tailName[it] } &&
                        raw[at + tailName.size] == 0.toByte()
                }
                val sparseOnly = raw.copyOf(cut) + ByteArray(1024)
                val original = if (compressed) gzip(sparseOnly) else sparseOnly
                val src = File(tmp.newFolder(), if (compressed) "$format.tar.gz" else "$format.tar").apply { writeBytes(original) }
                val dest = tmp.newFolder()
                val limited = LowSpaceZipEngine(tmp.newFolder(), LowSpaceLimits(maxCompressionRatio = 10.0))
                assertEquals(LowSpaceFailure.RATIO_LIMIT_EXCEEDED, limited.inspect(src, dest).failure)
                val engine = LowSpaceZipEngine(tmp.newFolder())
                var stop = false
                val paused = engine.run(src, dest, deleteEmptyZip = false, onProgress = {
                    if (it.phase == LowSpacePhase.EXTRACTING) stop = true
                }, isCancelled = { stop })
                assertTrue(paused.toString(), paused is LowSpaceRunResult.Paused)
                assertArrayEquals(original, src.readBytes())
                // Staging may have created the nested output directory before
                // cancellation; no regular output or staging artifact may remain.
                assertTrue(dest.walkTopDown().all(File::isDirectory))
            }
        }
    }

    private fun editedHeader(bytes: ByteArray, offset: Int, edit: ByteArray.() -> Unit): ByteArray {
        val out = bytes.clone()
        val header = bytes.copyOfRange(offset, offset + 512).apply(edit)
        header.fill(' '.code.toByte(), 148, 156)
        val checksum = header.sumOf { it.toInt() and 255 }.toString(8).padStart(6, '0')
        (checksum + "\u0000 ").toByteArray().copyInto(header, 148)
        header.copyInto(out, offset)
        return out
    }

    private fun change(bytes: ByteArray, before: String, after: String): ByteArray {
        val old = before.toByteArray()
        val replacement = after.toByteArray()
        require(old.size == replacement.size)
        val out = bytes.clone()
        val index = (0..out.size - old.size).first { at -> old.indices.all { out[at + it] == old[it] } }
        replacement.copyInto(out, index)
        return out
    }
}
