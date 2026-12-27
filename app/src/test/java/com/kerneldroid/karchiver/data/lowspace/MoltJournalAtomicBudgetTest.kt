package com.kerneldroid.karchiver.data.lowspace

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class MoltJournalAtomicBudgetTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun roundTripsFourThousandNinetySixEvidenceRecordsWithinStateBudget() {
        val dir = tmp.newFolder()
        val paths = (0 until LowSpaceZipJournal.MAX_ATOMIC_OUTPUTS).map { "nested/тест-$it.bin" }
        LowSpaceZipJournal.requireAtomicOutputBudget(paths.asSequence())
        val digest = sha256Hex(byteArrayOf(1))
        val outputs = paths.map { CutOutput(it, false, 1, digest) }
        val patch = byteArrayOf(1)
        val old = byteArrayOf(2)
        val intent = CutIntent(
            archivePath = File(dir, "source.tar.gz").absolutePath,
            destDir = File(dir, "out").absolutePath,
            sourceId = "1:2", deleteEmptyZip = false,
            boundary = 0, oldSize = 2, newSize = 1,
            oldFileSha = sha256Hex(old), newFileSha = sha256Hex(patch),
            suffixSha = digest, remainingEntries = 0,
            filesDone = paths.size, filesTotal = paths.size, reclaimedBytes = 1,
            patch = patch, oldPatch = old,
            formatKind = LowSpaceFormatKind.TAR_GZ, outputs = outputs
        )
        val journal = LowSpaceZipJournal(dir)
        journal.saveIntent(intent)
        assertEquals(outputs, journal.loadIntent()!!.outputs)
        assertTrue(File(dir, "low-space-zip.state").length() < 2 * 1024 * 1024)
        journal.clear()
        assertFalse(journal.hasPending())
    }

    @Test fun boundsFreshAndRecoveryTrailerAllocationSeparately() {
        val mib = 1024 * 1024
        val heap = 32L * mib
        // A fresh run already holds one copy. A restart must load both.
        assertTrue(LowSpaceZipJournal.trailerFitsHeap(8 * mib, fresh = true, heap, 16L * mib))
        assertFalse(LowSpaceZipJournal.trailerFitsHeap(8 * mib, fresh = false, heap, 16L * mib))
        assertTrue(LowSpaceZipJournal.trailerFitsHeap(8 * mib, fresh = false, heap, 8L * mib))
        // Never admit a fresh trailer that cannot fit after restart, even on an empty heap.
        assertFalse(LowSpaceZipJournal.trailerFitsHeap(13 * mib, fresh = true, heap, 0L))
    }

    @Test fun refusesExcessiveCountOrEscapedMetadataBeforeJournalWrites() {
        val overCount = (0..LowSpaceZipJournal.MAX_ATOMIC_OUTPUTS).asSequence().map { "file-$it" }
        val countFailure = runCatching { LowSpaceZipJournal.requireAtomicOutputBudget(overCount) }.exceptionOrNull()
        assertEquals(LowSpaceFailure.RATIO_LIMIT_EXCEEDED, (countFailure as LowSpaceException).failure)
        val overBytes = (0 until LowSpaceZipJournal.MAX_ATOMIC_OUTPUTS).asSequence().map {
            "nested/" + "界".repeat(700) + it
        }
        val metadataFailure = runCatching { LowSpaceZipJournal.requireAtomicOutputBudget(overBytes) }.exceptionOrNull()
        assertEquals(LowSpaceFailure.RATIO_LIMIT_EXCEEDED, (metadataFailure as LowSpaceException).failure)
    }
}
