package com.kerneldroid.karchiver.data.lowspace

import com.kerneldroid.karchiver.data.RustBridge
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Random

/** Production Kotlin journal + native writer/decoder, with disposable nested fixtures. */
class MoltCrossFormatTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun encryptedZipPreservesNestedFilesAndWrongPasswords() =
        roundTrips(listOf("zip"), encrypted = true)

    @Test fun encryptedRarPreservesNestedFilesAndWrongPasswords() =
        roundTrips(listOf("rar"), encrypted = true)

    @Test fun encryptedSevenZPreservesNestedFilesAndWrongPasswords() =
        roundTrips(listOf("7z"), encrypted = true)

    @Test fun plainAndWrappedTarPreserveNestedFilesAndEmptyDirectories() =
        roundTrips(listOf("tar", "tar.gz", "tar.bz2", "tar.xz", "tar.zst", "tar.lz4"), encrypted = false)

    private fun roundTrips(formats: List<String>, encrypted: Boolean) {
        assumeTrue("Requires the real native library", RustBridge.isLoaded())
        val root = temp.newFolder()
        val tree = File(root, "tree").apply { mkdir() }
        val expected = mapOf(
            "tree/alpha.bin" to ByteArray(29_347).also(Random(11)::nextBytes),
            "tree/nested/βета.txt" to "Кириллица and Unicode\n".toByteArray(),
            "tree/nested/deeper/empty.bin" to ByteArray(0)
        )
        expected.forEach { (path, bytes) ->
            File(root, path).apply { parentFile!!.mkdirs(); writeBytes(bytes) }
        }
        assertTrue(File(tree, "empty-dir").mkdir())
        val key = "molt-βeta".toByteArray()
        try {
            for ((i, ext) in formats.withIndex()) {
                val archive = File(root, "input-$i.$ext")
                val output = File(root, "output-$i").apply { mkdir() }
                val engine = LowSpaceZipEngine(File(root, "journal-$i"))
                val paths = arrayOf(tree.absolutePath)
                val result = if (encrypted) RustBridge.compressWithPasswordOptions(
                    8200L + i, paths, archive.absolutePath, 3, key, false
                ) else RustBridge.compress(8300L + i, paths, archive.absolutePath, 3)
                assertEquals("writer $ext", RustBridge.CODE_OK, result)
                val plan = engine.inspect(archive, output)
                assertTrue("inspect $ext: $plan", plan.eligible)
                assertEquals("password flag $ext", encrypted, plan.requiresPassword)
                assertEquals("size $ext", expected.values.sumOf { it.size.toLong() }, plan.totalUncompressedBytes)
                if (encrypted) {
                    val before = archive.readBytes()
                    val failed = engine.run(archive, output, password = "bad".toCharArray())
                    assertTrue("$ext $failed", failed is LowSpaceRunResult.Failed)
                    assertEquals(ext, LowSpaceFailure.WRONG_PASSWORD, (failed as LowSpaceRunResult.Failed).failure)
                    assertArrayEquals(ext, before, archive.readBytes())
                    assertTrue(ext, output.listFiles()!!.isEmpty())
                }
                val extracted = engine.run(archive, output, password = if (encrypted) "molt-βeta".toCharArray() else null)
                assertTrue("extract $ext: $extracted", extracted is LowSpaceRunResult.Completed)
                val files = output.walkTopDown().filter { it.isFile }.associateBy { it.relativeTo(output).invariantSeparatorsPath }
                assertEquals("file list $ext", expected.keys, files.keys)
                expected.forEach { (path, bytes) -> assertArrayEquals("$ext:$path", bytes, files.getValue(path).readBytes()) }
                assertTrue("empty directory $ext", File(output, "tree/empty-dir").isDirectory)
                assertFalse("source $ext", archive.exists())
                assertNull("journal $ext", engine.loadPendingJob())
            }
        } finally {
            key.fill(0)
        }
    }
}
