package com.kerneldroid.karchiver.data.lowspace

import org.junit.Assert.*
import org.junit.Test

class MoltArchiveGuardsTest {
    private val job = PendingLowSpaceJob(
        "/storage/Example.zip.001", "/out", 2, 4, 2, 64, false,
        sourceIdentity = "split-v1:10:100,101,102", journalGeneration = "generation"
    )

    @Test fun everyJournaledSplitSiblingIsProtectedEvenWhenNotOnDisk() {
        for (name in listOf("/storage/Example.zip.001", "/storage/Example.zip.002", "/storage/Example.zip.003")) {
            assertTrue(name, moltJobContainsArchive(job, name))
        }
        assertFalse(moltJobContainsArchive(job, "/storage/Example.zip.004"))
        assertFalse(moltJobContainsArchive(job, "/other/Example.zip.002"))
        assertFalse(moltJobContainsArchive(job, "/storage/Example2.zip.002"))
        assertFalse(moltJobContainsArchive(job, "/storage/Example.zip"))
    }

    @Test fun conventionalZipProtectsAllRecordedDataVolumesAndTheFinalAnchor() {
        val classic = job.copy(
            archivePath = "/storage/Example.zip",
            sourceIdentity = "classic-v1:10:100,101,102"
        )
        assertTrue(moltJobContainsArchive(classic, "/storage/Example.z01"))
        assertTrue(moltJobContainsArchive(classic, "/storage/Example.Z02"))
        assertTrue(moltJobContainsArchive(classic, "/storage/Example.zip"))
        assertFalse(moltJobContainsArchive(classic, "/storage/Example.z03"))
        assertFalse(moltJobContainsArchive(classic, "/other/Example.z01"))
        val malformed = classic.copy(sourceIdentity = "classic-v1:broken")
        assertTrue(moltJobContainsArchive(malformed, "/storage/Example.z04"))
    }

    @Test fun conventionalGroupCountsPhysicalSpanMarkerExactlyOnce() {
        val group = checkNotNull(parseMoltVolumeIdentity("classic-v1:10:100,101,102"))
        assertEquals(MoltVolumeProfile.CLASSIC_ZIP, group.profile)
        assertEquals(3, group.inodes.size)
        assertEquals(104L, group.physicalSizeForLogicalArchive(100L))
        assertEquals(listOf("/storage/Example.z01", "/storage/Example.z02", "/storage/Example.zip"),
            group.paths(java.io.File("/storage/Example.zip")).map { it.path })
        val raw = checkNotNull(parseMoltVolumeIdentity("split-v1:10:100,101"))
        assertEquals(100L, raw.physicalSizeForLogicalArchive(100L))
    }

    @Test fun ambiguousLegacySplitRecordCannotAuthorizeSiblingDeletion() {
        for (identity in listOf(null, "10:100", "split-v1:broken")) {
            val ambiguous = job.copy(sourceIdentity = identity)
            assertTrue(moltJobContainsArchive(ambiguous, "/storage/Example.zip.002"))
            assertTrue(moltJobContainsArchive(ambiguous, "/storage/EXAMPLE.ZIP.008"))
            assertFalse(moltJobContainsArchive(ambiguous, "/storage/Example.zip"))
            assertFalse(moltJobContainsArchive(ambiguous, "/storage/Unrelated.zip.002"))
        }
    }
}
