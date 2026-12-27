package com.kerneldroid.karchiver.data.lowspace

import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

class MoltTarGzipLabelTest {
    @get:Rule val temp = TemporaryFolder()
    private val profiles = listOf("gnu-label-70", "pax-label-70")
    private fun load(profile: String): ByteArray =
        requireNotNull(javaClass.getResourceAsStream("/molt/$profile.tar.gz")).use { it.readBytes() }
    private fun inflate(bytes: ByteArray) = GZIPInputStream(bytes.inputStream()).use { it.readBytes() }
    private fun label(profile: String, packed: ByteArray) =
        inflate(packed).copyOf(if (profile.startsWith("gnu")) 512 else 1024)
    private fun gzip(bytes: ByteArray) = ByteArrayOutputStream().apply {
        GZIPOutputStream(this).use { it.write(bytes) }
    }.toByteArray()
    private fun verify(dest: File) {
        assertEquals(70, dest.walkTopDown().count(File::isFile))
        repeat(70) { i ->
            assertArrayEquals(ByteArray(13) { i.toByte() },
                File(dest, "entry-${i.toString().padStart(2, '0')}.txt").readBytes())
        }
    }

    @Test fun genuineGzipTarRetainsExactOriginalDecodedVolumeLabelAndAllPayloads() {
        assumeTrue(LowSpaceRustBridge.isAvailable())
        for (profile in profiles) {
            val bytes = load(profile)
            val src = File(temp.newFolder(), "stock.tar.gz").apply { writeBytes(bytes) }
            val dest = temp.newFolder()
            val engine = LowSpaceZipEngine(temp.newFolder())
            val plan = engine.inspect(src, dest)
            assertTrue(plan.toString(), plan.eligible && plan.retainsArchiveMetadata)
            assertEquals(70, plan.fileCount)
            val result = engine.run(src, dest, deleteEmptyZip = true)
            assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
            assertFalse((result as LowSpaceRunResult.Completed).deletedEmptyZip)
            assertTrue(src.length() < bytes.size)
            assertArrayEquals(label(profile, bytes) + ByteArray(1024), inflate(src.readBytes()))
            verify(dest)
        }
    }

    private data class Recovery(val source: File, val dest: File, val journal: File,
                                val original: ByteArray, val replacement: ByteArray, val expectedLabel: ByteArray)

    private fun prepare(profile: String, replacement: ByteArray? = null): Recovery {
        val original = load(profile)
        val source = File(temp.newFolder(), "stock.tar.gz").apply { writeBytes(original) }.canonicalFile
        val dest = temp.newFolder().canonicalFile
        val journal = temp.newFolder()
        val prefix = label(profile, original)
        val patch = replacement ?: gzip(prefix + ByteArray(1024))
        val before = original.copyOf(patch.size)
        val outputs = (0 until 70).map { i ->
            val name = "entry-${i.toString().padStart(2, '0')}.txt"
            val bytes = ByteArray(13) { i.toByte() }
            File(dest, name).outputStream().use { it.write(bytes); it.fd.sync() }
            CutOutput(name, false, bytes.size.toLong(), sha256Hex(bytes))
        }
        LowSpaceZipJournal(journal).saveIntent(CutIntent(
            source.path, dest.path, directNamedIdentity(source).toString(), false,
            0L, original.size.toLong(), patch.size.toLong(), sha256Hex(before), sha256Hex(patch),
            sha256Hex(original.copyOfRange(patch.size, original.size)), 0, 70, 70,
            (original.size - patch.size).toLong(), patch, before, formatKind = LowSpaceFormatKind.TAR_GZ,
            outputs = outputs, cumulativeOutputBytes = outputs.sumOf { it.length }
        ))
        return Recovery(source, dest, journal, original, patch, prefix)
    }

    @Test fun tornCompressedLabelCutCanBeRecoveredOrRestoredBeforeTruncation() {
        assumeTrue(LowSpaceRustBridge.isAvailable())
        for (profile in profiles) for (rollback in listOf(false, true)) {
            val f = prepare(profile)
            RandomAccessFile(f.source, "rw").use { it.write(f.replacement, 0, f.replacement.size / 2); it.fd.sync() }
            val engine = LowSpaceZipEngine(f.journal)
            if (rollback) {
                assertEquals(LowSpaceRecoveryResult.RolledBack, engine.rollbackPendingCut(f.source, f.dest))
                assertArrayEquals(f.original, f.source.readBytes())
            } else {
                val result = engine.resumePendingJob(expectedArchive = f.source, expectedDestination = f.dest)
                assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
                assertArrayEquals(f.expectedLabel + ByteArray(1024), inflate(f.source.readBytes()))
                verify(f.dest)
            }
        }
    }

    @Test fun oldSizeWalCannotEraseOrSubstituteValidCompressedLabel() {
        assumeTrue(LowSpaceRustBridge.isAvailable())
        val profile = "pax-label-70"
        val original = load(profile)
        val changed = label(profile, original)
        val expected = "Molt ordinary backup".toByteArray(Charsets.US_ASCII)
        val at = (512 until changed.size - expected.size).first { offset ->
            changed.copyOfRange(offset, offset + expected.size).contentEquals(expected)
        }
        changed[at] = 'N'.code.toByte() // same-length valid PAX label, header unchanged
        for (marker in listOf(checkNotNull(MoltFrame.trailer(LowSpaceFormatKind.TAR_GZ)), gzip(changed + ByteArray(1024)))) {
            val f = prepare(profile, marker)
            val engine = LowSpaceZipEngine(f.journal)
            val result = engine.resumePendingJob(expectedArchive = f.source, expectedDestination = f.dest)
            assertTrue(result.toString(), result is LowSpaceRunResult.Failed)
            assertArrayEquals(f.original, f.source.readBytes())
            assertEquals(LowSpaceRecoveryResult.RolledBack, engine.rollbackPendingCut(f.source, f.dest))
        }
    }

    @Test fun nonGzipLabeledTarStillRefusesWithoutMutation() {
        assumeTrue(LowSpaceRustBridge.isAvailable())
        val original = requireNotNull(javaClass.getResourceAsStream("/molt/pax-label-70.tar.bz2")).use { it.readBytes() }
        val src = File(temp.newFolder(), "stock.tar.bz2").apply { writeBytes(original) }
        val dest = temp.newFolder()
        val engine = LowSpaceZipEngine(temp.newFolder())
        assertFalse(engine.inspect(src, dest).eligible)
        assertTrue(engine.run(src, dest) is LowSpaceRunResult.Failed)
        assertTrue(dest.listFiles()!!.isEmpty())
        assertArrayEquals(original, src.readBytes())
    }
}
