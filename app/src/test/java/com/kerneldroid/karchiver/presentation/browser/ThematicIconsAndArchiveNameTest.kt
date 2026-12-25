package com.kerneldroid.karchiver.presentation.browser

import com.kerneldroid.karchiver.data.CompressFormat
import com.kerneldroid.karchiver.data.suggestedArchiveName
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ThematicIconsAndArchiveNameTest {

    @Test
    fun thematicFolderSymbolMatchesCommonAndroidFolders() {
        assertEquals(FolderGlyph.DOWNLOAD, thematicFolderSymbol("Download"))
        assertEquals(FolderGlyph.DOWNLOAD, thematicFolderSymbol("downloads"))
        assertEquals(FolderGlyph.MUSIC, thematicFolderSymbol("Music"))
        assertEquals(FolderGlyph.MUSIC, thematicFolderSymbol("Podcasts"))
        assertEquals(FolderGlyph.IMAGE, thematicFolderSymbol("Pictures"))
        assertEquals(FolderGlyph.CAMERA, thematicFolderSymbol("DCIM"))
        assertEquals(FolderGlyph.PLAY, thematicFolderSymbol("Movies"))
        assertEquals(FolderGlyph.TEXT, thematicFolderSymbol("Documents"))
        assertEquals(FolderGlyph.ANDROID, thematicFolderSymbol("Android"))
        assertEquals(FolderGlyph.TRASH, thematicFolderSymbol(".trash-storage"))
        assertEquals(FolderGlyph.BOOK, thematicFolderSymbol("Audiobooks"))
        assertNull(thematicFolderSymbol("MyCustomProject"))
    }

    @Test
    fun suggestedArchiveNameUsesSingleItemNameAndSanitizesUnsafeInput() {
        assertEquals("MyFolder.zip", suggestedArchiveName(listOf("MyFolder"), CompressFormat.ZIP))
        assertEquals("report.7z", suggestedArchiveName(listOf("report.pdf"), CompressFormat.SEVEN_Z))
        assertEquals("archive.zip", suggestedArchiveName(listOf("a.txt", "b.txt"), CompressFormat.ZIP))
        assertEquals("archive.zip", suggestedArchiveName(emptyList(), CompressFormat.ZIP))
        assertEquals("archive.zip", suggestedArchiveName(listOf(".."), CompressFormat.ZIP))
        assertEquals("a_b.zip", suggestedArchiveName(listOf("a/b"), CompressFormat.ZIP))
        assertEquals("_evil.tar.zst", suggestedArchiveName(listOf("..\\evil\u0000"), CompressFormat.TAR_ZST))
    }
}
