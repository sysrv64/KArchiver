package com.kerneldroid.karchiver.data

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalFolderPropertySizeTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun ordinaryTreeIncludesFilesButNotLinks() = runBlocking {
        val root = temp.newFolder("root")
        File(root, "file").writeBytes(ByteArray(12))
        val sub = File(root, "sub").apply { mkdir() }
        File(sub, "nested").writeBytes(ByteArray(23))
        val outside = temp.newFile("outside").apply { writeBytes(ByteArray(900)) }
        Files.createSymbolicLink(File(root, "outside-link").toPath(), outside.toPath())
        Files.createSymbolicLink(File(sub, "loop").toPath(), root.toPath())
        assertEquals(LocalPropertySize(35L, true), localFolderPropertySize(root))
    }

    @Test fun boundedWalkDoesNotPretendToKnowExactSize() = runBlocking {
        val root = temp.newFolder("bounded")
        repeat(4) { File(root, "file-$it").writeBytes(ByteArray(10)) }
        val result = localFolderPropertySize(root, maxEntries = 2)
        assertEquals(10L, result.bytes)
        assertFalse(result.complete)
        assertEquals(10L, result.displayBytes)
    }

    @Test fun emptyDirectoryAndMissingDirectoryAreDifferent() = runBlocking {
        val empty = temp.newFolder("empty")
        assertEquals(0L, localFolderPropertySize(empty).displayBytes)
        assertTrue(localFolderPropertySize(empty).complete)
        val missing = localFolderPropertySize(File(empty, "missing"))
        assertNull(missing.displayBytes)
        assertFalse(missing.complete)
    }

    @Test fun linkRootIsNeverTraversed() = runBlocking {
        val root = temp.newFolder("actual")
        File(root, "file").writeBytes(ByteArray(40))
        val link = File(temp.root, "root-link")
        Files.createSymbolicLink(link.toPath(), root.toPath())
        assertNull(localFolderPropertySize(link).displayBytes)
    }
}
