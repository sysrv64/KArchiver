package com.kerneldroid.karchiver.presentation.browser

import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.DirectoryAccessIssue
import com.kerneldroid.karchiver.data.DirectoryAccessReason
import com.kerneldroid.karchiver.data.DirectoryListingResult
import com.kerneldroid.karchiver.data.FileItem
import com.kerneldroid.karchiver.data.PreviewEntry
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ExtractionConflictPlanTest {
    @get:Rule val tmp = TemporaryFolder()
    private val denied = DirectoryListingResult(emptyList(), DirectoryAccessIssue(DirectoryAccessReason.IO_ERROR))
    private fun listing(dir: File) = dir.listFiles()?.let { DirectoryListingResult(it.map(::FileItem)) } ?: denied
    private fun item(name: String) = PreviewEntry(name, 0, name.endsWith('/'), false)

    @Test
    fun verifiedAbsentNewFolderIsAllowedButAnUnlistedExistingOneIsNot() = runBlocking {
        val path = File(tmp.root, "album")
        assertTrue(extractionDirectoryEntries(path, allowNew = true) { listing(it) }.isEmpty())
        path.mkdir()
        val result = runCatching {
            extractionDirectoryEntries(path, allowNew = true) { if (it == path) denied else listing(it) }
        }
        assertTrue(result.exceptionOrNull() is ExtractionDestinationUnavailable)
    }

    @Test
    fun aDeniedParentDoesNotProveThatTheTargetIsFree() = runBlocking {
        val result = runCatching { extractionDirectoryEntries(tmp.root, true) { denied } }
        assertTrue(result.exceptionOrNull() is ExtractionDestinationUnavailable)
    }

    @Test
    fun nestedConflictChecksKeepEmptyDirectoriesAndExactNames() = runBlocking {
        val album = tmp.newFolder("album")
        File(album, "cover.jpg").writeText("old")
        tmp.newFile("blocked")
        val entries = listOf("album/", "album/COVER.JPG", "album/new.jpg", "album/ raw ", "album/empty/",
            "album/new.jpg", "blocked/file", "empty/").map(::item)
        val reads = mutableMapOf<File, Int>()
        val available = availableExtractionEntries(tmp.root, entries) {
            reads[it] = (reads[it] ?: 0) + 1
            listing(it)
        }
        assertEquals(listOf("album/new.jpg", "album/ raw ", "album/empty", "empty"), available)
        assertEquals(mapOf(tmp.root to 1, album to 1), reads)
    }

    @Test
    fun unreadableNestedFolderIsNotAnEmptyFolder() = runBlocking {
        val directory = tmp.newFolder("album")
        val result = runCatching {
            availableExtractionEntries(tmp.root, listOf(item("album/file"))) {
                if (it == directory) denied else listing(it)
            }
        }
        assertTrue(result.exceptionOrNull() is ExtractionDestinationUnavailable)
    }

    @Test
    fun ambiguousCaseVariantsCannotSelectAnArbitraryDirectory() = runBlocking {
        val duplicates = listOf("ALBUM", "album").map { FileItem(File(tmp.root, it), isDirectory = true) }
        val result = runCatching {
            availableExtractionEntries(tmp.root, listOf(item("album/file"))) { DirectoryListingResult(duplicates) }
        }
        assertTrue(result.exceptionOrNull() is ExtractionDestinationUnavailable)
    }

    @Test
    fun inspectionFailureAndCancellationAreNotMistakenForAvailability() = runBlocking {
        val entries = listOf(item("file"))
        val io = runCatching { availableExtractionEntries(tmp.root, entries) { throw IOException() } }
        assertTrue(io.exceptionOrNull() is ExtractionDestinationUnavailable)
        assertTrue(io.exceptionOrNull()?.cause is IOException)
        val stop = runCatching { availableExtractionEntries(tmp.root, entries) { throw CancellationException() } }
        assertTrue(stop.exceptionOrNull() is CancellationException)
    }

    @Test
    fun nestedArchiveInputCannotBeReplacedByAnIdenticalEntry() {
        val folder = tmp.newFolder("in")
        val archive = File(folder, "Album.zip").apply { writeText("original") }
        assertTrue(extractionIncludesSource(archive, tmp.root, listOf(item("./in/album.zip"))))
        assertTrue(extractionIncludesSource(archive, folder, listOf(item("Album.zip"))))
        assertFalse(extractionIncludesSource(archive, tmp.newFolder("out"), listOf(item("Album.zip"))))
        assertFalse(extractionIncludesSource(archive, folder, listOf(item("Album.zip.old"))))
    }

    @Test
    fun companionVolumesOfTheSourceAreAlsoRetained() {
        val first = tmp.newFile("album.zip.001")
        tmp.newFile("album.zip.002")
        assertTrue(extractionIncludesSource(first, tmp.root, listOf(item("album.zip.002"))))
        assertFalse(extractionIncludesSource(first, tmp.root, listOf(item("album.zip.2026"))))
    }

    @Test
    fun partialExtractionAndUncertainDestinationsHaveSpecificMessages() {
        assertEquals(R.string.archive_partial_extraction, archiveOpMessageImpl(PartialExtraction(), 1, 2))
        assertEquals(R.string.archive_destination_uncertain, archiveOpMessageImpl(ExtractionDestinationUnavailable(), 1, 2))
        assertEquals(R.string.archive_would_replace_source, archiveOpMessageImpl(ExtractionWouldReplaceSource(), 1, 2))
    }
}
