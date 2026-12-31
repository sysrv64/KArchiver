package com.kerneldroid.karchiver.presentation.browser

import com.kerneldroid.karchiver.data.storage.AppVolume
import com.kerneldroid.karchiver.data.storage.VolumeKind
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class BrowserFolderTitleTest {
    @Test fun toolbarUsesStorageRootLabelAndRealNestedNameWithoutPanePrefix() {
        val primary = File("/storage/emulated/0")
        val sd = File("/storage/ABCD")
        val volumes = listOf(AppVolume("sd", "SD card", sd, true, false, VolumeKind.SD_CARD))
        assertEquals("Internal storage", browserFolderTitle(primary, volumes, primary, "Internal storage"))
        assertEquals("Download", browserFolderTitle(File(primary, "Download"), volumes, primary, "Internal storage"))
        assertEquals("0", browserFolderTitle(File(primary, "Download/0"), volumes, primary, "Internal storage"))
        assertEquals("SD card", browserFolderTitle(sd, volumes, primary, "Internal storage"))
        assertEquals("Pictures", browserFolderTitle(File(sd, "Pictures"), volumes, primary, "Internal storage"))
    }
}
