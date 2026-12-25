package com.kerneldroid.karchiver.presentation.browser

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FavoriteDrawerIconTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun directoryUsesItsRealNameAndFilePreviewIdentityCanChangeAtSamePath() {
        val folder = temporary.newFolder("Download")
        val dir = requireNotNull(favoriteIconItem(folder))
        assertTrue(dir.isDirectory)
        assertEquals(FolderGlyph.DOWNLOAD, thematicFolderSymbol(dir.name))
        val svg = File(folder, "icon.SVG").apply { writeText("a") }
        val before = requireNotNull(favoriteIconItem(svg))
        assertFalse(before.isDirectory)
        assertEquals("svg", before.extension)
        assertEquals(1L, before.size)
        svg.writeText("abc")
        val updated = requireNotNull(favoriteIconItem(svg))
        assertEquals(3L, updated.size)
        assertEquals(svg.lastModified(), updated.lastModified)
    }

    @Test fun linkOrVanishedFavoriteIsNotHandedToDecoder() {
        val source = temporary.newFile("source.svg")
        val link = File(temporary.root, "link.svg")
        Files.createSymbolicLink(link.toPath(), source.toPath())
        assertNull(favoriteIconItem(link))
        assertTrue(source.delete())
        assertNull(favoriteIconItem(source))
    }
}
