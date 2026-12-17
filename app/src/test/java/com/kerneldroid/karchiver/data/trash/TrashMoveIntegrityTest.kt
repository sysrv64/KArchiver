package com.kerneldroid.karchiver.data.trash

import com.kerneldroid.karchiver.data.elevation.ElevatedFS
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TrashMoveIntegrityTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun anIncompleteFolderRemovalMustRetainTheOnlyCompleteCopy() = runBlocking {
        val source = tmp.newFolder("src")
        val first = File(source, "first").apply { writeText("part I") }
        File(source, "second").writeText("part II")
        val target = File(tmp.root, "target")
        // Only temporary files, no elevated access. Simulate a storage backend
        // which could remove the first child but not the second.
        val backend = object : ElevatedFS {
            override suspend fun listFiles(dir: File): List<File>? = dir.listFiles()?.toList()
            override suspend fun rename(src: File, dst: File): Boolean = false
            override suspend fun copyInto(src: File, dst: File): Boolean = src.copyRecursively(dst)
            override suspend fun deleteRecursively(targets: List<File>): Boolean {
                if (targets.single() == source) {
                    assertTrue(first.delete())
                    return false
                }
                return targets.single().deleteRecursively()
            }
            override suspend fun mkdirs(dir: File): Boolean = dir.mkdirs()
            override suspend fun chmod(path: File, mode: Int): Boolean = false
        }
        val result = runCatching { relocateViaElevated(backend, source, target) }
        assertFalse(result.getOrDefault(false))
        assertEquals("part I", File(target, "first").readText())
        assertEquals("part II", File(target, "second").readText())
    }
}
