package com.kerneldroid.karchiver.data.search

import com.kerneldroid.karchiver.BuildConfig
import com.kerneldroid.karchiver.data.DirectoryListingResult
import com.kerneldroid.karchiver.data.FileItem
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeNoException
import org.junit.Test

class SearchDirectoryScopeTest {
    @Test fun protectedStartingDirectoryIsNotListedWhenExcluded() = runBlocking {
        var calls = 0
        val result = listSearchScopedDirectory(File("/system/etc"), excludeElevated = true) {
            calls++
            DirectoryListingResult(listOf(FileItem(File("/system/etc/needle.txt"))))
        }
        assertEquals(0, calls)
        assertTrue(result.items.isEmpty())
    }

    @Test fun ordinaryBrowseRemainsUnchangedWhenExclusionDoesNotApply() = runBlocking {
        val listing = DirectoryListingResult(listOf(FileItem(File("/system/etc/needle.txt"))))
        val result = listSearchScopedDirectory(File("/system/etc"), excludeElevated = false) { allow ->
            assertTrue(allow)
            listing
        }
        assertSame(listing, result)
    }

    @Test fun publicSearchUsesOnlyUnprivilegedListingAndRejectsProtectedEntries() = runBlocking {
        val root = Files.createTempDirectory("ordinary-search").toFile()
        try {
            val safe = FileItem(File(root, "ordinary.txt").apply { writeText("fixture") })
            val protected = FileItem(File("/storage/emulated/0/Android/data/com.example.other/needle.txt"))
            val system = FileItem(File("/system/etc/needle.txt"))
            val own = FileItem(File("/storage/emulated/0/Android/data/${BuildConfig.APPLICATION_ID}/files/needle.txt"))
            val result = listSearchScopedDirectory(root, excludeElevated = true) { allow ->
                assertFalse(allow)
                DirectoryListingResult(listOf(safe, protected, system, own))
            }
            assertEquals(listOf(safe, own), result.items)
        } finally { root.deleteRecursively() }
    }

    @Test fun aliasToProtectedPathCannotAppearInShallowResults() = runBlocking {
        val root = Files.createTempDirectory("ordinary-search-alias").toFile()
        try {
            val alias = File(root, "needle.txt")
            try {
                // A real host system file gives deterministic canonical resolution.
                // Only the link and its path are examined; no target data is read.
                Files.createSymbolicLink(alias.toPath(), File("/etc/hosts").toPath())
            } catch (e: UnsupportedOperationException) { assumeNoException(e) }
              catch (e: java.nio.file.FileSystemException) { assumeNoException(e) }
            val result = listSearchScopedDirectory(root, excludeElevated = true) {
                DirectoryListingResult(listOf(FileItem(alias)))
            }
            assertTrue(result.items.isEmpty())
        } finally { root.deleteRecursively() }
    }
}
