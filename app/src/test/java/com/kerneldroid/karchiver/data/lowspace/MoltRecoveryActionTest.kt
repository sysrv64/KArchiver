package com.kerneldroid.karchiver.data.lowspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class MoltRecoveryActionTest {
    @get:Rule val tmp = TemporaryFolder()
    private val job = PendingLowSpaceJob(
        archivePath = "/archive.zip", destDir = "/out",
        filesDone = 1, filesTotal = 2, remainingEntries = 1, reclaimedBytes = 64L,
        deleteEmptyZip = false, sourceIdentity = "12:34", journalGeneration = "original"
    )

    @Test fun routeProbePinsEvenAnUnparseableRemainderAndRejectsReplacementIdentity() {
        val archive = tmp.newFile("torn.zip").canonicalFile.apply { writeText("not a valid ZIP yet") }
        val identity = directNamedIdentity(archive).toString()
        assertTrue(recordedDirectSourceReadable(archive, identity))
        assertTrue(Files.move(archive.toPath(), File(tmp.root, "old.zip").toPath()).toFile().exists())
        archive.writeText("replacement")
        assertFalse(recordedDirectSourceReadable(archive, identity))
    }

    @Test fun routeProbeRequiresEveryRecordedSplitVolumeNotJustTheFirstIdentity() {
        val parent = tmp.newFolder().canonicalFile
        val first = File(parent, "torn.zip.001").apply { writeBytes(ByteArray(64)) }
        val second = File(parent, "torn.zip.002").apply { writeBytes(ByteArray(10)) }
        val vector = MoltSplitArchiveAccess.namedIdentity(first).toString()
        assertTrue(recordedDirectSourceReadable(first, vector))
        assertFalse(recordedDirectSourceReadable(first, directNamedIdentity(first).toString()))
        Files.move(second.toPath(), File(parent, "old-second").toPath())
        second.writeBytes(ByteArray(10))
        assertFalse(recordedDirectSourceReadable(first, vector))
    }

    @Test fun recoveryChecksWriteCapabilityForEveryPartIncludingAnEmptyRetiredVolume() {
        val parent = tmp.newFolder().canonicalFile
        val first = File(parent, "paused.zip.001").apply { writeBytes(ByteArray(64)) }
        val retired = File(parent, "paused.zip.002").apply { writeBytes(ByteArray(0)) }
        val vector = MoltSplitArchiveAccess.namedIdentity(first).toString()
        val checked = mutableListOf<File>()
        assertTrue(recordedDirectSourceReadable(first, vector) { checked.add(it); true })
        assertEquals(listOf(first, retired), checked)
        assertFalse(recordedDirectSourceReadable(first, vector) { it != retired })
        assertEquals(0L, retired.length())
        assertFalse(recordedDirectSourceReadable(first, vector) { false })
    }

    @Test fun classicRecoveryUsesRecordedFinalAnchorWithoutParsingTornEocd() {
        val parent = tmp.newFolder().canonicalFile
        val first = File(parent, "classic.z01").apply { writeBytes(ByteArray(64)) }
        val final = File(parent, "classic.zip").apply { writeBytes(ByteArray(10)) }
        val vector = MoltClassicZipAccess.namedIdentity(final).toString()
        assertFalse(MoltClassicZipAccess.candidate(final))
        assertTrue(recordedDirectSourceReadable(final, vector))
        assertFalse(recordedDirectSourceReadable(first, vector))
        Files.move(first.toPath(), File(parent, "old-z01").toPath())
        first.writeBytes(ByteArray(64))
        assertFalse(recordedDirectSourceReadable(final, vector))
    }

    @Test fun quarantineTargetsOnlyTheConfirmedJournalGeneration() {
        val original = LowSpacePendingStatus.Pending(job, true)
        assertTrue(sameMoltQuarantineSnapshot(original, original.copy(discardCandidate = false)))
        assertFalse(sameMoltQuarantineSnapshot(original, original.copy(job = job.copy(journalGeneration = "new"))))
        assertFalse(sameMoltQuarantineSnapshot(original, original.copy(job = job.copy(destDir = "/different"))))
        assertFalse(sameMoltQuarantineSnapshot(original, LowSpacePendingStatus.Busy))
        assertFalse(sameMoltQuarantineSnapshot(original, LowSpacePendingStatus.None))
    }

    @Test fun unreadableConfirmationCannotQuarantineAReadableReplacement() {
        val broken = LowSpacePendingStatus.Unreadable("old")
        assertTrue(sameMoltQuarantineSnapshot(broken, LowSpacePendingStatus.Unreadable("still unreadable")))
        assertFalse(sameMoltQuarantineSnapshot(broken, LowSpacePendingStatus.Pending(job, true)))
        assertFalse(sameMoltQuarantineSnapshot(broken, LowSpacePendingStatus.None))
        assertFalse(sameMoltQuarantineSnapshot(broken, LowSpacePendingStatus.Busy))
    }
}
