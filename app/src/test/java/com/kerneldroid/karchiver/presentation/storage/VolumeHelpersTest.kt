package com.kerneldroid.karchiver.presentation.storage

import com.kerneldroid.karchiver.data.storage.AppVolume
import com.kerneldroid.karchiver.data.storage.VolumeKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class VolumeHelpersTest {

    private fun volume(id: String, path: String, kind: VolumeKind = VolumeKind.INTERNAL) = AppVolume(
        id = id,
        label = id,
        root = File(path),
        isRemovable = kind != VolumeKind.INTERNAL,
        isPrimary = id == "primary",
        kind = kind
    )

    @Test
    fun isWithinMatchesExactRootAndDescendantsButRejectsSiblingPrefix() {
        val root = File("/storage/emulated/0")
        assertTrue(File("/storage/emulated/0").isWithin(root))
        assertTrue(File("/storage/emulated/0/Download").isWithin(root))
        assertTrue(File("/storage/emulated/0/Download/a/b.zip").isWithin(root))
        assertTrue(File("/storage/emulated/0/Download").isWithin(File("/storage/emulated/0/")))

        assertFalse(File("/storage/emulated/02").isWithin(root))
        assertFalse(File("/storage/emulated/02/Download").isWithin(root))
        assertFalse(File("/storage/emulated").isWithin(root))
        assertFalse(File("/mnt/media_rw/ABCD-1234").isWithin(root))
    }

    @Test
    fun deepestVolumeForSelectsMostSpecificMatchingRoot() {
        val outer = volume("outer", "/mnt")
        val nested = volume("sd", "/mnt/media_rw/ABCD-1234", VolumeKind.SD_CARD)
        val primary = volume("primary", "/storage/emulated/0")

        assertEquals(
            nested,
            deepestVolumeFor(File("/mnt/media_rw/ABCD-1234/DCIM"), listOf(outer, nested, primary))
        )
        assertEquals(
            nested,
            deepestVolumeFor(File("/mnt/media_rw/ABCD-1234/DCIM"), listOf(nested, outer, primary))
        )
        assertEquals(
            outer,
            deepestVolumeFor(File("/mnt/other"), listOf(outer, nested, primary))
        )
    }

    @Test
    fun deepestVolumeForReturnsNullWhenNoVolumeContainsDirectory() {
        val primary = volume("primary", "/storage/emulated/0")
        assertNull(deepestVolumeFor(File("/storage/emulated/01/Download"), listOf(primary)))
        assertNull(deepestVolumeFor(File("/tmp/work"), emptyList()))
    }
}
