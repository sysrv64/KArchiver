package com.kerneldroid.karchiver.presentation.home

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HomeQuickFoldersTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun listingIsReadOnlyAndOnlyConfirmedDirectoriesAreCreated() {
        val root = temporary.newFolder("primary")
        val downloads = File(root, "Download").apply { mkdir() }
        val pictures = File(root, "Pictures")
        val music = File(root, "Music")
        assertEquals(QuickFolderState.AVAILABLE, quickFolderState(root, root))
        assertEquals(QuickFolderState.AVAILABLE, quickFolderState(root, downloads))
        assertEquals(QuickFolderState.MISSING, quickFolderState(root, music))
        assertFalse(music.exists())
        assertTrue(createQuickFolder(root, pictures))
        assertTrue(createQuickFolder(root, pictures))
        assertFalse(music.exists())
        assertEquals(QuickFolderState.AVAILABLE, quickFolderState(root, pictures))
        assertTrue(pictures.delete())
        assertEquals(QuickFolderState.MISSING, quickFolderState(root, pictures))
    }

    @Test fun unmountedOrNestedPathNeverCreatesStorageHierarchy() {
        val primary = File(temporary.root, "unmounted")
        val missing = File(primary, "Movies")
        assertEquals(QuickFolderState.UNAVAILABLE, quickFolderState(primary, missing))
        assertFalse(createQuickFolder(primary, missing))
        assertFalse(primary.exists())
        val root = temporary.newFolder("primary")
        listOf(File(root, "."), File(root, ".."), File(root, "deep/child"), temporary.root).forEach {
            assertEquals(QuickFolderState.UNAVAILABLE, quickFolderState(root, it))
            assertFalse(createQuickFolder(root, it))
        }
        assertFalse(File(root, "deep").exists())
    }

    @Test fun fileOrSymlinkIsNeverOfferedOrReplaced() {
        val root = temporary.newFolder("primary")
        val link = File(root, "Download")
        val target = temporary.newFolder("other")
        Files.createSymbolicLink(link.toPath(), target.toPath())
        val regular = File(root, "Music").apply { writeText("unchanged") }
        for (entry in listOf(link, regular)) {
            assertEquals(QuickFolderState.UNAVAILABLE, quickFolderState(root, entry))
            assertFalse(createQuickFolder(root, entry))
        }
        assertTrue(Files.isSymbolicLink(link.toPath()))
        assertEquals("unchanged", regular.readText())
    }
}
