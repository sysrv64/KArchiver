package com.kerneldroid.karchiver.presentation.browser

import com.kerneldroid.karchiver.data.CompressFormat
import com.kerneldroid.karchiver.data.suggestedArchiveName
import com.kerneldroid.karchiver.presentation.components.AppSymbols
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ThematicIconsAndArchiveNameTest {

    @Test
    fun thematicFolderSymbolMatchesCommonAndroidFolders() {
        assertEquals(AppSymbols.Download, thematicFolderSymbol("Download"))
        assertEquals(AppSymbols.Download, thematicFolderSymbol("downloads"))
        assertEquals(AppSymbols.AudioFile, thematicFolderSymbol("Music"))
        assertEquals(AppSymbols.AudioFile, thematicFolderSymbol("Podcasts"))
        assertEquals(AppSymbols.Image, thematicFolderSymbol("Pictures"))
        assertEquals(AppSymbols.Image, thematicFolderSymbol("DCIM"))
        assertEquals(AppSymbols.VideoFile, thematicFolderSymbol("Movies"))
        assertEquals(AppSymbols.Description, thematicFolderSymbol("Documents"))
        assertEquals(AppSymbols.Android, thematicFolderSymbol("Android"))
        assertEquals(AppSymbols.Delete, thematicFolderSymbol(".trash-storage"))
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
