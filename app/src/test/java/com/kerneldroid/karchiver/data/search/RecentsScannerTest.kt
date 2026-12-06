package com.kerneldroid.karchiver.data.search

import com.kerneldroid.karchiver.data.FileItem
import com.kerneldroid.karchiver.data.trash.TRASH_DIR_NAME
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RecentsScannerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun item(file: File, isDir: Boolean, lastModified: Long) = FileItem(
        file = file,
        name = file.name,
        isDirectory = isDir,
        extension = if (isDir) "" else file.extension.lowercase(),
        size = if (isDir) 0L else 128L,
        lastModified = lastModified
    )

    @Test
    fun scanRecentsSortsNewestFirstWithCaseInsensitiveTieBreakAndEnforcesLimit() = runBlocking {
        val root = tempFolder.newFolder("root")
        val sub = File(root, "sub").apply { mkdir() }
        val tree = mapOf(
            root to listOf(
                item(File(root, "old.txt"), isDir = false, lastModified = 100L),
                item(File(root, "Beta.txt"), isDir = false, lastModified = 300L),
                item(File(root, "alpha.txt"), isDir = false, lastModified = 300L),
                item(sub, isDir = true, lastModified = 200L)
            ),
            sub to listOf(
                item(File(sub, "newest.zip"), isDir = false, lastModified = 500L),
                item(File(sub, "zero_ts.log"), isDir = false, lastModified = 0L)
            )
        )

        val result = scanRecents(
            roots = listOf(root),
            listDir = { dir -> tree[dir].orEmpty() },
            maxResults = 3
        )

        assertFalse(result.capped)
        assertEquals(2, result.scanned)
        assertEquals(listOf("newest.zip", "alpha.txt", "Beta.txt"), result.items.map { it.name })
    }

    @Test
    fun scanRecentsSkipsTrashDirectoryAndDeduplicatesRoots() = runBlocking {
        val root = tempFolder.newFolder("root")
        val trash = File(root, TRASH_DIR_NAME).apply { mkdir() }
        var trashListed = false
        val tree = mapOf(
            root to listOf(
                item(trash, isDir = true, lastModified = 9999L),
                item(File(root, "keep.txt"), isDir = false, lastModified = 100L)
            ),
            trash to listOf(
                item(File(trash, "deleted.txt"), isDir = false, lastModified = 99999L)
            )
        )

        val result = scanRecents(
            roots = listOf(root, root),
            listDir = { dir ->
                if (dir == trash) trashListed = true
                tree[dir].orEmpty()
            },
            maxResults = 0
        )

        assertFalse(trashListed)
        assertEquals(1, result.scanned)
        assertEquals(listOf("keep.txt"), result.items.map { it.name })
    }

    @Test
    fun scanRecentsMarksCappedWhenMaxScannedReached() = runBlocking {
        val root = tempFolder.newFolder("root")
        val childA = File(root, "a").apply { mkdir() }
        val childB = File(root, "b").apply { mkdir() }
        val tree = mapOf(
            root to listOf(
                item(childA, isDir = true, lastModified = 10L),
                item(childB, isDir = true, lastModified = 20L)
            ),
            childA to listOf(item(File(childA, "a.txt"), isDir = false, lastModified = 30L)),
            childB to listOf(item(File(childB, "b.txt"), isDir = false, lastModified = 40L))
        )

        val result = scanRecents(
            roots = listOf(root),
            listDir = { dir -> tree[dir].orEmpty() },
            maxScanned = 2
        )

        assertTrue(result.capped)
        assertEquals(2, result.scanned)
    }

    @Test
    fun requiresDeepSearchRespectsQueryPartsAndSearchOptions() {
        val contentQuery = parseSearchQuery("content:secret")
        assertTrue(contentQuery.requiresDeepSearch(SearchOptions(searchInContent = false, searchInArchives = false)))

        val archiveQuery = parseSearchQuery("archive:manifest.xml")
        assertTrue(archiveQuery.requiresDeepSearch(SearchOptions(searchInArchives = true)))
        assertFalse(archiveQuery.requiresDeepSearch(SearchOptions(searchInArchives = false)))

        val nameQuery = parseSearchQuery("readme")
        assertFalse(nameQuery.requiresDeepSearch(SearchOptions(searchInContent = false)))
        assertTrue(nameQuery.requiresDeepSearch(SearchOptions(searchInContent = true)))

        val metadataOnly = parseSearchQuery("ext:zip size:>1mb type:file")
        assertFalse(metadataOnly.requiresDeepSearch(SearchOptions(searchInContent = true, searchInArchives = true)))
    }
}
