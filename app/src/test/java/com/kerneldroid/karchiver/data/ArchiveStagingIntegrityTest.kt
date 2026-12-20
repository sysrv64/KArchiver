package com.kerneldroid.karchiver.data

import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.archive.operationFailureLabel
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ArchiveStagingIntegrityTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun onlyExactWriterNamesAreRecognized() {
        assertTrue(isSplitVolumeOf("EXAMPLE.ZIP.001", "example.zip"))
        assertTrue(isSplitVolumeOf("example.zip.100", "example.zip"))
        for (other in listOf("000", "101", "2026", "01", "+11", "1A2", "０１２")) {
            assertFalse(isSplitVolumeOf("example.zip.$other", "example.zip"))
        }
        assertFalse(isSplitVolumeOf("example.zip.001", "another.zip"))
    }

    @Test
    fun externalSplitPublicationRequiresACompleteConflictFreeListing() {
        val base = "sample.zip"
        requireFreshSplitOutput(base, emptyList())
        requireFreshSplitOutput(base, listOf("sample.zip.2026", "other.zip.001"))
        for (listing in listOf(null, listOf("sample.ZIP.003"), listOf("sample.zip.001"))) {
            val error = runCatching { requireFreshSplitOutput(base, listing) }.exceptionOrNull()
            assertTrue(error is SplitVolumeConflictException)
        }
    }

    @Test
    fun longInputNamesKeepTheCompoundExtensionAndStageCleanup() {
        val leaf = "a".repeat(248) + ".tar.gz"
        val read = withArchiveInputSlot(tmp.root, leaf) { file ->
            assertEquals(leaf, file.name)
            file.writeText("staged")
            file.readText()
        }
        assertEquals("staged", read)
        assertEquals(0, tmp.root.listFiles()!!.size)
    }

    @Test
    fun partialStageIsRemovedOnFailureAndCancellation() {
        val existing = tmp.newFile("live.zip").apply { writeText("existing") }
        for (reason in listOf(IOException("interrupted"), CancellationException("cancelled"))) {
            val result = runCatching {
                withArchiveInputSlot(tmp.root, "live.zip") { staged ->
                    staged.writeText("partial")
                    throw reason
                }
            }
            assertEquals(reason, result.exceptionOrNull())
            assertEquals("existing", existing.readText())
            assertEquals(1, tmp.root.listFiles()!!.size)
        }
    }

    @Test
    fun commonDataConflictsMapToLocalizedMessages() {
        assertEquals(R.string.archive_output_is_input, operationFailureLabel(ArchiveOutputConflictException()))
        assertEquals(R.string.archive_split_conflict, operationFailureLabel(SplitVolumeConflictException()))
        assertEquals(R.string.archive_copy_size_changed, operationFailureLabel(TransferLengthException(4, 2)))
        assertEquals(R.string.archive_copy_source_changed, operationFailureLabel(TransferSourceChangedException(File("note"))))
        assertNull(operationFailureLabel(IOException("other")))
    }
}
