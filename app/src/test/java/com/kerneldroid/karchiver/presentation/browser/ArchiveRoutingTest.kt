package com.kerneldroid.karchiver.presentation.browser

import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.CompressFormat
import com.kerneldroid.karchiver.data.FileSystemRepository
import java.io.File
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ArchiveRoutingTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun numberedNotesAreNotInputsToDeleteAfterExtraction() {
        val first = tmp.newFile("reports.zip.001")
        val second = tmp.newFile("reports.zip.002")
        tmp.newFile("reports.zip.2026")
        assertEquals(setOf(first, second), collectSplitArchiveVolumes(first).toSet())
    }

    @Test
    fun anIncompleteSelectionDoesNotOfferAutomaticPartDeletion() {
        val first = tmp.newFile("reports.zip.001")
        tmp.newFile("reports.zip.003")
        assertTrue(collectSplitArchiveVolumes(first).isEmpty())
    }

    @Test
    fun cancellationLikeFileNamesAreStillRealFailures() {
        val ex = IOException("Could not open cancelled invoices.zip")
        assertEquals(R.string.browser_could_not_read_archive, previewArchiveError(ex))
        assertEquals(R.string.browser_extraction_failed, archiveOpMessageImpl(ex, R.string.browser_extracted, R.string.browser_extraction_failed))
        assertEquals(R.string.browser_cancelled, previewArchiveError(IOException("Operation cancelled")))
    }

    @Test
    fun queuedCreationDoesNotReplaceSomeoneElsesArchive() = runBlocking {
        val source = tmp.newFile("source")
        val occupied = tmp.newFile("previous.zip").apply { writeText("initial data") }
        val result = FileSystemRepository().compress(listOf(source), File(tmp.root, "previous"), CompressFormat.ZIP)
        assertTrue(result.exceptionOrNull() is FileAlreadyExistsException)
        assertEquals("initial data", occupied.readText())
    }
}
