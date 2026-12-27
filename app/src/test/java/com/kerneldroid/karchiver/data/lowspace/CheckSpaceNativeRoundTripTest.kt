// SPDX-License-Identifier: GPL-3.0-only
package com.kerneldroid.karchiver.data.lowspace

import com.kerneldroid.karchiver.data.RustBridge
import java.io.File
import java.security.MessageDigest
import java.util.Random
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The check is compared with the normal Rust extraction entry point, not a Molt cut. */
class CheckSpaceNativeRoundTripTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun sha(file: File): ByteArray = MessageDigest.getInstance("SHA-256").digest(file.readBytes())

    private val payload = ByteArray(16_391).also(Random(1901)::nextBytes).let { chunk ->
        ByteArray(chunk.size * 9 + 113) { chunk[it % chunk.size] }
    }

    @Test fun archiveTreeCheckMatchesNormalExtractionWithoutWriting() {
        assumeTrue("Requires host JNI", RustBridge.isLoaded())
        val root = temporary.newFolder()
        val tree = File(root, "tree").apply { mkdir() }
        val nested = File(tree, "nested").apply { mkdir() }
        File(nested, "payload.bin").writeBytes(payload)
        File(nested, "tiny.txt").writeText("data")
        File(tree, "zero.bin").createNewFile()
        File(tree, "empty-dir").mkdir()
        val expected = tree.walkTopDown().filter { it.isFile }
            .associate { it.relativeTo(root).invariantSeparatorsPath to sha(it) }

        for ((i, ext) in listOf("zip", "7z", "tar", "tar.gz", "tar.bz2", "tar.xz", "tar.zst", "tar.lz4").withIndex()) {
            val archive = File(root, "input-$i.$ext")
            assertEquals(ext, RustBridge.CODE_OK, RustBridge.compress(45100L + i, arrayOf(tree.absolutePath), archive.absolutePath, 3))
            val before = sha(archive)
            val bytes = archive.length()
            val journal = File(root, "journal-$i")
            val destination = File(root, "output-$i")
            val contents = requireNotNull(LowSpaceZipEngine(journal).inspectNormalContents(archive)) { "No quote for $ext" }
            assertEquals(ext, bytes, contents.packedBytes)
            assertEquals(ext, 3, contents.fileCount)
            assertEquals(ext, 3, contents.dirCount)
            assertEquals(ext, payload.size.toLong() + 4L, contents.totalBytes)
            assertTrue(ext, contents.requiredBytes(4096L)!! >= contents.totalBytes)
            assertTrue(ext, contents.requiredBytes(4096L, treeCopies = 2)!! > contents.requiredBytes(4096L)!!)
            assertFalse(ext, destination.exists())
            assertFalse(ext, journal.exists())
            assertArrayEquals(ext, before, sha(archive))

            assertEquals(ext, RustBridge.CODE_OK, RustBridge.extract(45200L + i, archive.absolutePath, destination.absolutePath))
            val actual = destination.walkTopDown().filter { it.isFile }
                .associate { it.relativeTo(destination).invariantSeparatorsPath to sha(it) }
            assertEquals(ext, expected.keys, actual.keys)
            expected.forEach { (path, hash) -> assertArrayEquals("$ext:$path", hash, actual.getValue(path)) }
            assertTrue(ext, File(destination, "tree/empty-dir").isDirectory)
            assertEquals(ext, contents.totalBytes, destination.walkTopDown().filter { it.isFile }.sumOf { it.length() })
            assertArrayEquals(ext, before, sha(archive))
        }
    }

    @Test fun standaloneCheckCountsDecodedRatherThanPackedBytes() {
        assumeTrue("Requires host JNI", RustBridge.isLoaded())
        val root = temporary.newFolder()
        val original = File(root, "original.bin").apply { writeBytes(payload) }
        for ((i, ext) in listOf("gz", "bz2", "xz", "zst", "lz4").withIndex()) {
            val archive = File(root, "payload-$i.bin.$ext")
            assertEquals(ext, RustBridge.CODE_OK, RustBridge.compress(45300L + i, arrayOf(original.absolutePath), archive.absolutePath, 3))
            val before = sha(archive)
            assertTrue(ext, archive.length() < original.length())
            val journal = File(root, "journal-$i")
            val contents = requireNotNull(LowSpaceZipEngine(journal).inspectNormalContents(archive)) { "No quote for $ext" }
            assertEquals(ext, 1, contents.fileCount)
            assertEquals(ext, 0, contents.dirCount)
            assertEquals(ext, original.length(), contents.totalBytes)
            assertEquals(ext, archive.length(), contents.packedBytes)
            assertFalse(ext, journal.exists())
            assertArrayEquals(ext, before, sha(archive))
            val destination = File(root, "output-$i")
            assertEquals(ext, RustBridge.CODE_OK, RustBridge.extract(45400L + i, archive.absolutePath, destination.absolutePath))
            assertArrayEquals(ext, payload, destination.listFiles()!!.single().readBytes())
            assertArrayEquals(ext, before, sha(archive))
        }
    }
}
