package com.kerneldroid.karchiver

import android.content.Context
import android.os.Environment
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kerneldroid.karchiver.data.RustBridge
import com.kerneldroid.karchiver.data.lowspace.LowSpaceLimits
import com.kerneldroid.karchiver.data.lowspace.LowSpacePhase
import com.kerneldroid.karchiver.data.lowspace.LowSpaceRunResult
import com.kerneldroid.karchiver.data.lowspace.LowSpaceZipEngine
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest
import java.util.Random
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Live JNI archive operations, deliberately not the synthetic test-mode backend.
 * Every write is inside a unique directory in the isolated application's private
 * or app-specific external storage. Never fill the device or use user files.
 */
@RunWith(AndroidJUnit4::class)
class ReleaseArchiveGateInstrumentedTest {
    private lateinit var root: File
    private var nextTask = 80_000L
    private val seed: Long by lazy {
        InstrumentationRegistry.getArguments().getString("releaseGateSeed", "20261229").toLong()
    }

    @Before fun setup() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        // Do not add these new release cases to ordinary production-ID test runs.
        assumeTrue("Requires isolated live release-gate debug package",
            context.packageName == "com.kerneldroid.karchiver.releasegate")
        assertTrue("Real native library must be loaded", RustBridge.isLoaded())
        val base = requireNotNull(context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS))
        assertTrue("At least 128 MiB of free space is required for bounded fixtures", base.usableSpace >= 128L * 1024 * 1024)
        root = Files.createTempDirectory(base.toPath(), "release-gate-").toFile().canonicalFile
    }

    @After fun teardown() {
        if (::root.isInitialized) assertTrue("Could not remove isolated case directory", root.deleteRecursively())
    }

    private fun dir(parent: File, name: String): File =
        File(parent, name).apply { assertTrue("mkdir $name", mkdir()) }

    private fun bytes(n: Int, salt: Long): ByteArray =
        ByteArray(n).also(Random(seed xor salt)::nextBytes)

    private fun put(parent: File, name: String, data: ByteArray): File =
        File(parent, name).apply {
            assertTrue(parentFile!!.isDirectory || parentFile!!.mkdirs())
            writeBytes(data)
        }

    private fun sha(file: File): String {
        val hash = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { stream ->
            val chunk = ByteArray(16 * 1024)
            while (true) {
                val read = stream.read(chunk)
                if (read < 0) break
                hash.update(chunk, 0, read)
            }
        }
        return hash.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    /** Strict tree oracle: relative names, explicit empty directories, hashes; no symlinks or unknown nodes. */
    private fun snapshot(parent: File): Map<String, String> {
        val result = sortedMapOf<String, String>()
        Files.walk(parent.toPath()).use { nodes ->
            nodes.forEach { path ->
                if (path != parent.toPath()) {
                    val name = parent.toPath().relativize(path).toString()
                    assertFalse("Unexpected symbolic link $name", Files.isSymbolicLink(path))
                    when {
                        Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) -> result[name] = "dir"
                        Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) -> result[name] = sha(path.toFile())
                        else -> fail("Unexpected node $name")
                    }
                }
            }
        }
        return result
    }

    private fun zip(file: File, entries: List<Pair<String, ByteArray>>) {
        ZipOutputStream(file.outputStream()).use { out ->
            entries.forEach { (name, payload) ->
                val entry = ZipEntry(name).apply {
                    // Known fixed metadata and exact payload offset enable corruption fixtures.
                    method = ZipEntry.STORED
                    size = payload.size.toLong()
                    compressedSize = size
                    crc = CRC32().apply { update(payload) }.value
                    time = 1700000000000L
                }
                out.putNextEntry(entry)
                out.write(payload)
                out.closeEntry()
            }
        }
    }

    private fun verify(archive: File): Boolean =
        JSONObject(RustBridge.testArchive(nextTask++, archive.absolutePath)).getBoolean("ok")

    private fun denied(block: () -> Int): Boolean = try {
        block() != RustBridge.CODE_OK
    } catch (_: Exception) {
        // Expected native status or exception. AssertionError and fatal errors remain failures.
        true
    }

    @Test fun strictTreeRoundTripAcrossWritableFormats() {
        val source = dir(root, "input")
        val tree = dir(source, "tree")
        put(tree, "nested/space name.txt", "текст α 🔑".toByteArray())
        put(tree, "nested/.hidden", bytes(17, 11))
        put(tree, "nested/zero.bin", ByteArray(0))
        put(tree, "unicode/日本語.bin", bytes(67_113, 12))
        put(tree, "long/" + "x".repeat(85) + "/" + "a".repeat(92) + ".bin", bytes(32_771, 13))
        dir(tree, "empty-dir")
        val expected = snapshot(source)
        for (ext in listOf("zip", "7z", "rar", "tar", "tar.gz", "tar.bz2", "tar.xz", "tar.zst", "tar.lz4")) {
            val archive = File(root, "roundtrip.$ext")
            assertEquals("create $ext", RustBridge.CODE_OK, RustBridge.compress(nextTask++, arrayOf(tree.absolutePath), archive.absolutePath, 3))
            assertTrue("verify $ext", verify(archive))
            val before = sha(archive)
            val destination = dir(root, "out-$ext")
            assertEquals("extract $ext", RustBridge.CODE_OK, RustBridge.extract(nextTask++, archive.absolutePath, destination.absolutePath))
            assertEquals("exact tree $ext", expected, snapshot(destination))
            assertEquals("ordinary extraction must not mutate source $ext", before, sha(archive))
            assertEquals("compression must not mutate input $ext", expected, snapshot(source))
        }
    }

    @Test fun independentZipOracleAndFilteredExactTree() {
        val archive = File(root, "independent.zip")
        val a = bytes(12_001, 22)
        val b = bytes(92, 23)
        zip(archive, listOf("a/" to ByteArray(0), "a/item.bin" to a, "b.txt" to b, "empty.bin" to ByteArray(0)))
        assertTrue(verify(archive))
        val expected = dir(root, "expected")
        put(expected, "a/item.bin", a)
        put(expected, "b.txt", b)
        put(expected, "empty.bin", ByteArray(0))
        val dest = dir(root, "all")
        assertEquals(RustBridge.CODE_OK, RustBridge.extract(nextTask++, archive.absolutePath, dest.absolutePath))
        assertEquals(snapshot(expected), snapshot(dest))
        val filtered = dir(root, "filtered")
        assertEquals(RustBridge.CODE_OK, RustBridge.extractFiltered(nextTask++, archive.absolutePath, filtered.absolutePath, arrayOf("a/item.bin")))
        assertEquals(setOf("a", "a/item.bin"), snapshot(filtered).keys)
        assertArrayEquals(a, File(filtered, "a/item.bin").readBytes())
        val written = File(root, "written.zip")
        assertEquals(RustBridge.CODE_OK, RustBridge.compress(nextTask++, arrayOf(File(expected, "b.txt").absolutePath), written.absolutePath, 3))
        // Independent Java ZIP reader checks the app-created archive, not only a paired Rust round trip.
        ZipFile(written).use { reader ->
            assertEquals(1, reader.size())
            assertArrayEquals(b, reader.getInputStream(reader.getEntry("b.txt")).use { it.readBytes() })
        }
    }

    @Test fun unsafePathsAndTruncationCannotModifyGuardOrPublishCorruptFile() {
        val guard = put(root, "guard.txt", bytes(63, 33))
        val originalGuard = sha(guard)
        for ((index, name) in listOf("../guard.txt", guard.absolutePath, "nested/../../guard.txt").withIndex()) {
            val archive = File(root, "escape-$index.zip")
            zip(archive, listOf(name to bytes(64, 34)))
            val out = dir(root, "escape-out-$index")
            val before = snapshot(root)
            assertTrue("unsafe entry $name accepted", denied { RustBridge.extract(nextTask++, archive.absolutePath, out.absolutePath) })
            // Security rejection must not write anywhere in the fixture tree.
            assertEquals(before, snapshot(root))
            assertEquals(originalGuard, sha(guard))
        }
        val archive = File(root, "truncated.zip")
        zip(archive, listOf("same.bin" to bytes(32_768, 35)))
        archive.writeBytes(archive.readBytes().copyOf(archive.length().toInt() / 2))
        val out = dir(root, "truncated-out")
        put(out, "same.bin", bytes(128, 36))
        val before = snapshot(root)
        assertTrue("truncated ZIP unexpectedly verifies", runCatching { !verify(archive) }.getOrDefault(true))
        assertTrue("truncated ZIP unexpectedly extracts", denied { RustBridge.extract(nextTask++, archive.absolutePath, out.absolutePath) })
        assertEquals(before, snapshot(root))
    }

    @Test fun duplicateNameIsRejectedByDestructiveMoltAndOrdinaryExtractionStaysBounded() {
        val a = bytes(39, 41)
        val b = bytes(43, 42)
        val archive = File(root, "duplicate.zip")
        zip(archive, listOf("dupA.bin" to a, "dupB.bin" to b))
        val raw = archive.readBytes()
        val old = "dupB.bin".toByteArray()
        val replacement = "dupA.bin".toByteArray()
        var replaced = 0
        for (offset in 0..raw.size - old.size) {
            if (old.indices.all { raw[offset + it] == old[it] }) {
                replacement.copyInto(raw, offset)
                replaced++
            }
        }
        assertEquals("must change both local and central name", 2, replaced)
        archive.writeBytes(raw)
        val digest = sha(archive)
        val out = dir(root, "molt-dupe")
        val engine = LowSpaceZipEngine(dir(root, "dupe-journal"))
        assertFalse("destructive Molt must reject duplicate paths", engine.inspect(archive, out).eligible)
        assertTrue(snapshot(out).isEmpty())
        assertEquals(digest, sha(archive))
        // Ordinary ZIP has no declared winner policy; require a deterministic, bounded
        // rejection or one of the two legitimate byte sequences, never arbitrary outputs.
        val outcomes = (0..1).map { i ->
            val target = dir(root, "ordinary-$i")
            val rejected = denied { RustBridge.extract(nextTask++, archive.absolutePath, target.absolutePath) }
            val result = snapshot(target)
            assertTrue(result.keys.all { it == "dupA.bin" })
            val file = File(target, "dupA.bin")
            if (file.exists()) assertTrue(file.readBytes().contentEquals(a) || file.readBytes().contentEquals(b))
            if (!rejected) assertTrue(file.isFile)
            rejected to result
        }
        assertEquals("duplicate handling must be reproducible", outcomes[0], outcomes[1])
        assertEquals(digest, sha(archive))
    }

    @Test fun missingSplitVolumeCannotPublishAndRestoredVolumesRoundTrip() {
        val payload = bytes(196_609, 51)
        val source = put(root, "split.bin", payload)
        val archive = File(root, "split.zip")
        assertEquals(RustBridge.CODE_OK, RustBridge.compressWithFullOptions(
            nextTask++, arrayOf(source.absolutePath), archive.absolutePath, 3, byteArrayOf(), false, 64 * 1024L
        ))
        val first = File(root, "split.zip.001")
        val second = File(root, "split.zip.002")
        assertTrue(first.isFile && second.isFile)
        val held = File(root, "held-volume")
        assertTrue(second.renameTo(held))
        val out = dir(root, "missing-volume")
        val existing = put(out, "split.bin", bytes(31, 52))
        val before = snapshot(out)
        assertTrue(denied { RustBridge.extract(nextTask++, first.absolutePath, out.absolutePath) })
        assertEquals(before, snapshot(out))
        assertTrue(existing.isFile)
        assertTrue(held.renameTo(second))
        assertTrue(verify(first))
        val full = dir(root, "full-split")
        assertEquals(RustBridge.CODE_OK, RustBridge.extract(nextTask++, first.absolutePath, full.absolutePath))
        assertEquals(setOf("split.bin"), snapshot(full).keys)
        assertArrayEquals(payload, File(full, "split.bin").readBytes())
    }

    @Test fun passwordFailurePreservesExistingOutputAndArchive() {
        val payload = bytes(65_537, 61)
        val source = put(root, "secret.bin", payload)
        val password = "fixture β 🔑".toByteArray()
        val wrong = "definitely wrong".toByteArray()
        try {
            for (ext in listOf("zip", "7z", "rar")) {
                val archive = File(root, "secret.$ext")
                assertEquals(RustBridge.CODE_OK, RustBridge.compressWithPasswordOptions(
                    nextTask++, arrayOf(source.absolutePath), archive.absolutePath, 3, password, ext == "7z"
                ))
                val digest = sha(archive)
                val out = dir(root, "wrong-$ext")
                put(out, source.name, bytes(19, 62))
                val before = snapshot(out)
                assertTrue(denied { RustBridge.extractWithPassword(nextTask++, archive.absolutePath, out.absolutePath, wrong) })
                assertEquals(before, snapshot(out))
                assertEquals(digest, sha(archive))
                assertTrue(JSONObject(RustBridge.testArchiveWithPassword(nextTask++, archive.absolutePath, password)).getBoolean("ok"))
                val correct = dir(root, "correct-$ext")
                assertEquals(RustBridge.CODE_OK, RustBridge.extractWithPassword(nextTask++, archive.absolutePath, correct.absolutePath, password))
                assertEquals(setOf(source.name), snapshot(correct).keys)
                assertArrayEquals(payload, File(correct, source.name).readBytes())
                assertEquals(digest, sha(archive))
            }
        } finally {
            password.fill(0)
            wrong.fill(0)
        }
    }

    @Test fun moltReadOnlySpaceEstimateAndInterruptedResume() {
        val source = File(root, "resume.zip")
        val entries = (0 until 70).associate { "dir/item-$it.bin" to bytes(40 + it, 70L + it) }
        zip(source, entries.toList())
        val journal = dir(root, "resume-journal")
        val destination = dir(root, "resume-out")
        val engine = LowSpaceZipEngine(journal)
        val digest = sha(source)
        val starved = engine.inspect(source, destination, availableBytesOverride = 0)
        assertTrue(starved.toString(), starved.eligible)
        assertFalse("0-byte synthetic quote must not claim fit", starved.fitsNormally || starved.fitsLowSpace)
        assertEquals(digest, sha(source))
        assertTrue(snapshot(destination).isEmpty())
        assertFalse(LowSpaceZipEngine(dir(root, "limited-journal"), LowSpaceLimits(maxEntries = 2)).inspect(source, destination).eligible)
        assertEquals(digest, sha(source))
        var cancelled = false
        val paused = engine.run(source, destination, onProgress = {
            if (it.phase == LowSpacePhase.SHRINKING) cancelled = true
        }, isCancelled = { cancelled })
        assertTrue("expected real interrupted batch: $paused", paused is LowSpaceRunResult.Paused)
        val reopened = LowSpaceZipEngine(journal)
        assertNotNull("committed remainder must be recoverable", reopened.loadPendingJob())
        val resumed = reopened.resumePendingJob(expectedArchive = source, expectedDestination = destination)
        assertTrue("resume failed: $resumed", resumed is LowSpaceRunResult.Completed)
        val expected = dir(root, "resume-expected")
        entries.forEach { (name, payload) -> put(expected, name, payload) }
        assertEquals(snapshot(expected), snapshot(destination))
        assertFalse("successful destructive extraction should remove source", source.exists())
        assertNull(reopened.loadPendingJob())
    }
}
