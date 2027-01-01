package com.kerneldroid.karchiver.data.isolation

import android.content.Context
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kerneldroid.karchiver.BuildConfig
import com.kerneldroid.karchiver.data.FileSystemRepository
import com.kerneldroid.karchiver.data.RustBridge
import com.kerneldroid.karchiver.data.lowspace.LowSpacePendingStatus
import com.kerneldroid.karchiver.data.lowspace.LowSpacePhase
import com.kerneldroid.karchiver.data.lowspace.LowSpaceZipFormat
import com.kerneldroid.karchiver.data.lowspace.LowSpaceRunResult
import com.kerneldroid.karchiver.data.lowspace.LowSpaceZipEngine
import com.kerneldroid.karchiver.data.lowspace.MoltClassicZipAccess
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import java.nio.file.Files
import java.util.zip.ZipInputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ClassicVolumeDeviceTest {
    private data class Fixture(val name: String, val count: Int, val padding: Int? = null)

    private val ordinary = listOf(
        Fixture("classic-split-infozip-fixture.zip", 72),
        Fixture("classic-split-zip64-fixture.zip", 72),
        Fixture("classic-spanned-infozip-fixture.zip", 900, 5000),
        Fixture("classic-spanned-zip64-fixture.zip", 760, 500),
    )

    private fun root(): File {
        assumeTrue(Build.VERSION.SDK_INT >= 29 && BuildConfig.ISOLATED_ZIP_INSPECTION)
        val context = ApplicationProvider.getApplicationContext<Context>()
        IsolatedZipInspector.attach(context)
        assertTrue("Native archive backend unavailable", RustBridge.isLoaded())
        return Files.createTempDirectory(context.cacheDir.toPath(), "classic-volume-").toFile().canonicalFile
    }

    /** The outer asset only packages independently generated physical ZIP volumes. */
    private fun unpack(root: File, asset: String): List<File> {
        val directory = File(root, asset.removeSuffix(".zip")).apply { check(mkdir()) }.canonicalFile
        val parts = ArrayList<File>()
        val source = InstrumentationRegistry.getInstrumentation().context.assets.open(asset)
        ZipInputStream(source).use { input ->
            while (true) {
                val entry = input.nextEntry ?: break
                check(entry.name.matches(Regex("stock\\.(zip|z[0-9]{2})")))
                val target = File(directory, entry.name)
                check(target.canonicalFile.parentFile == directory)
                target.outputStream().use { output -> input.copyTo(output) }
                parts.add(target.canonicalFile)
                input.closeEntry()
            }
        }
        check(parts.size >= 2)
        return parts.sortedBy { if (it.name == "stock.zip") Int.MAX_VALUE else it.name.substringAfterLast('z').toInt() }
    }

    private fun fileName(index: Int, fixture: Fixture) = if (fixture.padding == null)
        "entry-${index.toString().padStart(2, '0')}.dat" else "e${index.toString().padStart(4, '0')}"

    private fun payload(index: Int, fixture: Fixture) = if (fixture.padding == null) {
        ByteArray(8193 + index * 3) { j -> (index * 31 + j * 17 + (j ushr 7) * 19).toByte() }
    } else byteArrayOf(index.toByte())

    private fun verifyOutput(out: File, fixture: Fixture) {
        repeat(fixture.count) { index ->
            val name = fileName(index, fixture)
            assertArrayEquals("${fixture.name}: $name", payload(index, fixture), File(out, name).readBytes())
        }
        fixture.padding?.let { n ->
            assertArrayEquals(ByteArray(n) { (it * 17).toByte() }, File(out, "padding.bin").readBytes())
        }
        assertEquals(fixture.count + if (fixture.padding == null) 0 else 1, out.walkTopDown().count(File::isFile))
    }

    @Test fun diskRelativeZipAndZip64ListVerifyExtractAndRejectMissingVolume() = runBlocking {
        val root = root()
        try {
            val repo = FileSystemRepository()
            for (fixture in ordinary) {
                val parts = unpack(root, fixture.name)
                val before = parts.map(File::readBytes)
                // Discover from a data volume, not only the final .zip anchor.
                val selected = parts[(parts.size - 1) / 2]
                val expectedNames = (0 until fixture.count).map { fileName(it, fixture) }.toMutableSet()
                if (fixture.padding != null) expectedNames.add("padding.bin")
                val catalog = repo.previewArchive(selected).getOrThrow()
                assertEquals(fixture.name, expectedNames, catalog.entries.map { it.name }.toSet())
                val report = repo.testArchive(selected).getOrThrow()
                assertTrue("${fixture.name}: $report", report.ok)
                assertEquals(fixture.name, expectedNames.size, report.entries)
                val out = File(root, "output-${fixture.name}").canonicalFile
                repo.extract(selected, out).getOrThrow()
                verifyOutput(out, fixture)
                parts.zip(before).forEach { (file, original) -> assertArrayEquals(file.name, original, file.readBytes()) }
                assertTrue(parts.first().delete())
                assertTrue(fixture.name, repo.previewArchive(parts.last()).isFailure)
                assertTrue(fixture.name, repo.testArchive(parts.last()).isFailure)
                val missingOut = File(root, "missing-${fixture.name}").canonicalFile
                assertTrue(fixture.name, repo.extract(parts.last(), missingOut).isFailure)
                assertFalse(missingOut.exists() && missingOut.walkTopDown().any(File::isFile))
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun fullBinderSetAndLargeDirectoryCrossBothOldLimits() = runBlocking {
        val root = root()
        try {
            val count = ArchiveInspectionPolicy.MAX_INPUTS - 1
            val buffer = ByteArrayOutputStream()
            val starts = ArrayList<Int>()
            ZipOutputStream(buffer).use { zip ->
                repeat(count) { i ->
                    starts += buffer.size()
                    zip.putNextEntry(ZipEntry("file-$i.txt").apply {
                        method = ZipEntry.STORED
                        size = 1
                        compressedSize = 1
                        crc = CRC32().apply { update(i) }.value
                        comment = "x".repeat(900)
                    })
                    zip.write(i)
                    zip.closeEntry()
                }
                starts += buffer.size()
            }
            // One complete local record per disk. The final volume starts
            // with a directory larger than the former 128 KiB ceiling.
            val bytes = buffer.toByteArray()
            val view = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            var at = starts.last()
            repeat(count) { i ->
                val file = File(root, "limit.z" + (i + 1).toString().padStart(2, '0'))
                file.outputStream().use { stream ->
                    if (i == 0) stream.write(byteArrayOf(0x50, 0x4b, 7, 8))
                    stream.write(bytes, starts[i], starts[i + 1] - starts[i])
                }
                check(view.getInt(at) == 0x02014b50)
                view.putShort(at + 34, i.toShort())
                view.putInt(at + 42, if (i == 0) 4 else 0)
                at += 46 + view.getShort(at + 28) + view.getShort(at + 30) + view.getShort(at + 32)
            }
            check(view.getInt(at) == 0x06054b50)
            view.putShort(at + 4, count.toShort())
            view.putShort(at + 6, count.toShort())
            view.putInt(at + 16, 0)
            val archive = File(root, "limit.zip").apply { writeBytes(bytes.copyOfRange(starts.last(), bytes.size)) }
            assertTrue(archive.length() > 128 * 1024)
            val repo = FileSystemRepository()
            assertEquals(count, repo.previewArchive(File(root, "limit.z100")).getOrThrow().entries.size)
            assertTrue(repo.testArchive(archive).getOrThrow().ok)
            val out = File(root, "out").apply { check(mkdir()) }
            val journal = File(root, "journal").apply { check(mkdir()) }
            val engine = LowSpaceZipEngine(journal, expectedDirectIdentity = MoltClassicZipAccess.namedIdentity(archive).toString())
            val plan = engine.inspect(archive, out)
            assertTrue(plan.toString(), plan.eligible)
            assertEquals(count, plan.fileCount)
            val extra = File(root, "limit.z${count + 1}").apply { writeBytes(byteArrayOf(1)) }
            assertTrue(repo.previewArchive(archive).isFailure)
            assertFalse(engine.inspect(archive, out).eligible)
            assertTrue(extra.delete())
            assertTrue(out.listFiles()!!.isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun moltDistributedDirectoryBatchesMoreThanSixtyFourAndResumes() {
        val root = root()
        try {
            val fixture = Fixture("classic-spanned-no-fit-fixture.zip", 900, 6000)
            val parts = unpack(root, fixture.name)
            val archive = parts.last()
            val initialLengths = parts.map(File::length)
            val out = File(root, "molt-output").apply { check(mkdir()) }.canonicalFile
            val journal = File(root, "molt-journal").apply { check(mkdir()) }.canonicalFile
            val identity = MoltClassicZipAccess.namedIdentity(archive).toString()
            val engine = LowSpaceZipEngine(journal, expectedDirectIdentity = identity)
            val plan = engine.inspect(archive, out)
            assertTrue(plan.toString(), plan.eligible)
            assertEquals(901, plan.fileCount)
            var pause = false
            val first = engine.run(archive, out, deleteEmptyZip = true,
                onProgress = { if (it.phase == LowSpacePhase.SHRINKING) pause = true },
                isCancelled = { pause })
            assertTrue(first.toString(), first is LowSpaceRunResult.Paused)
            assertTrue("First safe cut must include more than 64 files: $first", (first as LowSpaceRunResult.Paused).filesDone > 64)
            assertTrue(parts.sumOf(File::length) < initialLengths.sum())
            assertEquals(identity, MoltClassicZipAccess.namedIdentity(archive).toString())
            val completed = engine.resumePendingJob(expectedArchive = archive, expectedDestination = out)
            assertTrue(completed.toString(), completed is LowSpaceRunResult.Completed)
            assertEquals(901, (completed as LowSpaceRunResult.Completed).filesExtracted)
            assertFalse(completed.deletedEmptyZip)
            verifyOutput(out, fixture)
            // Classic-volume recovery retains a valid empty remainder and all names.
            assertTrue(parts.all(File::isFile))
            assertEquals(listOf(4L) + List(parts.size - 2) { 0L } + 22L, parts.map(File::length))
            MoltClassicZipAccess.open(archive, false).use {
                // A second extraction intentionally returns EMPTY. Check the
                // whole normalized empty EOCD, including all counts and offsets.
                assertEquals(22L, it.length)
                val empty = byteArrayOf(0x50, 0x4b, 5, 6) + ByteArray(18)
                assertArrayEquals(empty, LowSpaceZipFormat.readBytes(it, 0, empty.size))
            }
            assertEquals(identity, MoltClassicZipAccess.namedIdentity(archive).toString())
            assertEquals(LowSpacePendingStatus.None, engine.pendingJobStatus())
        } finally {
            root.deleteRecursively()
        }
    }
}
