package com.kerneldroid.karchiver.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class MediaScanHelperTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun collectScanPaths_includesCreatedDirAndNestedFiles() {
        val root = tmp.newFolder("extracted_archive")
        val sub = File(root, "docs").apply { mkdirs() }
        val f1 = File(root, "readme.txt").apply { writeText("hi") }
        val f2 = File(sub, "note.txt").apply { writeText("hello") }

        val paths = MediaScanHelper.collectScanPaths(root)

        assertTrue(paths.contains(root.absolutePath))
        assertTrue(paths.contains(sub.absolutePath))
        assertTrue(paths.contains(f1.absolutePath))
        assertTrue(paths.contains(f2.absolutePath))
        assertTrue(paths.contains(root.parentFile!!.absolutePath))
    }

    @Test
    fun collectScanPaths_respectsMaxEntries() {
        val root = tmp.newFolder("big")
        for (i in 1..20) {
            File(root, "f$i.txt").writeText("x")
        }
        val paths = MediaScanHelper.collectScanPaths(root, maxEntries = 5)
        assertEquals(5, paths.size)
        assertEquals(root.absolutePath, paths.first())
    }

    @Test
    fun collectScanPaths_handlesSingleFile() {
        val f = tmp.newFile("out.7z")
        val paths = MediaScanHelper.collectScanPaths(f)
        assertTrue(paths.contains(f.absolutePath))
        assertTrue(paths.contains(f.parentFile!!.absolutePath))
    }
}
