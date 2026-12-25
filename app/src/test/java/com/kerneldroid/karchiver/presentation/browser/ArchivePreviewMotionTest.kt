package com.kerneldroid.karchiver.presentation.browser

import org.junit.Assert.assertEquals
import org.junit.Test

class ArchivePreviewMotionTest {
    @Test
    fun enteringFolderMovesForward() {
        assertEquals(ArchiveFolderTravel.FORWARD, archiveFolderTravel("", "a/"))
        assertEquals(ArchiveFolderTravel.FORWARD, archiveFolderTravel("a/", "a/sub/"))
    }

    @Test
    fun returningToAnyAncestorMovesBack() {
        assertEquals(ArchiveFolderTravel.BACK, archiveFolderTravel("a/sub/", "a/"))
        assertEquals(ArchiveFolderTravel.BACK, archiveFolderTravel("a/sub/", ""))
    }

    @Test
    fun sameFolderAndUnrelatedPrefixAreNotBackNavigation() {
        assertEquals(ArchiveFolderTravel.NONE, archiveFolderTravel("a/", "a"))
        assertEquals(ArchiveFolderTravel.NONE, archiveFolderTravel("", ""))
        assertEquals(ArchiveFolderTravel.FORWARD, archiveFolderTravel("apple/sub/", "app/"))
    }
}
