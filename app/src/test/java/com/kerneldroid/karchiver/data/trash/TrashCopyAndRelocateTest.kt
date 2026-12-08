package com.kerneldroid.karchiver.data.trash

import com.kerneldroid.karchiver.data.elevation.ElevatedFS
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TrashCopyAndRelocateTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun copyTrashRecursively_copiesNestedFoldersAndOverwritesWithoutCopyAttributes() {
        val src = tmp.newFolder("src_dir")
        val nested = File(src, "a/b").apply { mkdirs() }
        val file1 = File(src, "root.txt").apply { writeText("hello") }
        val file2 = File(nested, "deep.bin").apply { writeBytes(byteArrayOf(1, 2, 3, 4, 5)) }
        val symlink = File(src, "link.txt")
        Files.createSymbolicLink(symlink.toPath(), file1.toPath())

        val dst = File(tmp.root, "dst_dir")
        assertTrue(copyTrashRecursively(src, dst))

        assertEquals("hello", File(dst, "root.txt").readText())
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5), File(dst, "a/b/deep.bin").readBytes())
        assertFalse("Symlinks must be skipped", Files.exists(File(dst, "link.txt").toPath()))

        // Overwrite existing file cleanly (REPLACE_EXISTING without COPY_ATTRIBUTES)
        file1.writeText("updated")
        assertTrue(copyTrashRecursively(src, dst))
        assertEquals("updated", File(dst, "root.txt").readText())
    }

    @Test
    fun relocateViaElevated_fallsBackToCopyAndDeleteOnCrossMountRenameFailure() = runBlocking {
        val src = File(tmp.root, "src.txt").apply { writeText("payload") }
        val dst = File(tmp.root, "dst.txt")
        var copyCalled = false
        val deleted = mutableListOf<File>()

        val fakeElevated = object : ElevatedFS {
            override suspend fun listFiles(dir: File): List<File>? = emptyList()
            override suspend fun rename(src: File, dst: File): Boolean = false
            override suspend fun copyInto(src: File, dst: File): Boolean {
                copyCalled = true
                src.copyTo(dst, overwrite = true)
                return true
            }
            override suspend fun deleteRecursively(targets: List<File>): Boolean {
                deleted.addAll(targets)
                return targets.all { it.deleteRecursively() }
            }
            override suspend fun mkdirs(dir: File): Boolean = dir.mkdirs()
            override suspend fun chmod(path: File, mode: Int): Boolean = false
        }

        assertTrue(relocateViaElevated(fakeElevated, src, dst))
        assertTrue("Expected cross-mount fallback copyInto", copyCalled)
        assertEquals(listOf(src), deleted)
        assertFalse(src.exists())
        assertEquals("payload", dst.readText())
    }

    @Test
    fun relocateViaElevated_cleansUpDestWhenSourceDeleteFails() = runBlocking {
        val src = File(tmp.root, "src2.txt").apply { writeText("payload2") }
        val dst = File(tmp.root, "dst2.txt")
        val deleted = mutableListOf<File>()

        val fakeElevated = object : ElevatedFS {
            override suspend fun listFiles(dir: File): List<File>? = emptyList()
            override suspend fun rename(src: File, dst: File): Boolean = false
            override suspend fun copyInto(src: File, dst: File): Boolean {
                src.copyTo(dst, overwrite = true)
                return true
            }
            override suspend fun deleteRecursively(targets: List<File>): Boolean {
                deleted.addAll(targets)
                if (targets == listOf(src)) return false
                return targets.all { it.deleteRecursively() }
            }
            override suspend fun mkdirs(dir: File): Boolean = dir.mkdirs()
            override suspend fun chmod(path: File, mode: Int): Boolean = false
        }

        assertFalse(relocateViaElevated(fakeElevated, src, dst))
        assertEquals(listOf(src, dst), deleted)
        assertTrue(src.exists())
        assertFalse("Destination must be cleaned up when source delete fails", dst.exists())
    }
}
