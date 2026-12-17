package com.kerneldroid.karchiver.presentation.browser

import com.kerneldroid.karchiver.data.storage.AppVolume
import com.kerneldroid.karchiver.data.storage.VolumeKind
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BrowserVolumeSelectionTest {

    private val internal = AppVolume(
        id = "primary",
        label = "Internal storage",
        root = File("/storage/emulated/0"),
        isRemovable = false,
        isPrimary = true,
        kind = VolumeKind.INTERNAL
    )

    private val sdCard = AppVolume(
        id = "ABCD-1234",
        label = "SD card",
        root = File("/storage/ABCD-1234"),
        isRemovable = true,
        isPrimary = false,
        kind = VolumeKind.SD_CARD
    )

    @Test
    fun returnsSingleVolumeWhenOnlyInternalStorageIsAvailable() {
        assertEquals(internal, resolveSingleVolumeTarget(listOf(internal)))
    }

    @Test
    fun returnsNullWhenMultipleVolumesExistSoPickerIsShown() {
        assertNull(resolveSingleVolumeTarget(listOf(internal, sdCard)))
    }

    @Test
    fun returnsNullWhenNoVolumesAreAvailable() {
        assertNull(resolveSingleVolumeTarget(emptyList()))
    }
}
