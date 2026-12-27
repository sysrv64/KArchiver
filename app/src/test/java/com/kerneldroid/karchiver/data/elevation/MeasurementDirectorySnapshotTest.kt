package com.kerneldroid.karchiver.data.elevation

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.util.Base64
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MeasurementDirectorySnapshotTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun cappedProviderSnapshotRejectsExtraNamesWithoutReturningAnExactSubset() {
        val root = tmp.newFolder("wide").canonicalFile
        File(root, "a").createNewFile()
        File(root, "b").createNewFile()
        assertEquals(setOf("a", "b"), MeasurementDirectorySnapshot.read(root, 2)?.names?.toSet())
        assertNull(MeasurementDirectorySnapshot.read(root, 1))
        File(root, "new").createNewFile()
        assertNull(MeasurementDirectorySnapshot.read(root, 2))
    }

    @Test fun snapshotRejectsDirectoryChangesBeforeNextCursorPage() {
        val root = tmp.newFolder("changing").canonicalFile
        File(root, "a").createNewFile()
        val snapshot = requireNotNull(MeasurementDirectorySnapshot.read(root))
        assertTrue(snapshot.current(root))
        File(root, "b").createNewFile()
        val previous = Files.getLastModifiedTime(root.toPath()).toMillis()
        Files.setLastModifiedTime(root.toPath(), FileTime.fromMillis(previous - 60_000))
        assertFalse(snapshot.current(root))
    }

    @Test fun rootDecoderRejectsOverLimitWithoutReturningPartialRows() {
        val dir = tmp.root
        val data = "./a\u0000./b\u0000\u000081a4 11\n81a4 22\n\u0000END"
        val encoded = Base64.getEncoder().encodeToString(data.toByteArray())
        assertNull(decodeRootFolderMeasurement(dir, encoded, maxEntries = 1))
        assertEquals(listOf(11L, 22L), decodeRootFolderMeasurement(dir, encoded, maxEntries = 2)?.map { it.size })
    }
}
