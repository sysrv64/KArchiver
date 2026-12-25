package com.kerneldroid.karchiver.presentation.browser

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class BatchExtractSelectionTest {

    @Test
    fun groupsNumberedZipAndSevenZipSplitsByLowestPart() {
        val dir = File("/storage/emulated/0/Download")
        val input = listOf(
            File(dir, "game.zip.002"),
            File(dir, "docs.tar.gz"),
            File(dir, "game.zip.001"),
            File(dir, "backup.7z.003"),
            File(dir, "backup.7z.001")
        )
        val result = dedupeSplitArchiveSelections(input).map { it.name }
        assertEquals(listOf("game.zip.001", "docs.tar.gz", "backup.7z.001"), result)
    }

    @Test
    fun prefersClassicAnchorOverSidecarVolumes() {
        val dir = File("/storage/emulated/0/Download")
        val input = listOf(
            File(dir, "album.z01"),
            File(dir, "album.zip"),
            File(dir, "movie.r00"),
            File(dir, "movie.rar")
        )
        val result = dedupeSplitArchiveSelections(input).map { it.name }
        assertEquals(listOf("album.zip", "movie.rar"), result)
    }

    @Test
    fun keepsDistinctFoldersAndPartRarFamiliesSeparate() {
        val a = File("/storage/emulated/0/A")
        val b = File("/storage/emulated/0/B")
        val input = listOf(
            File(a, "set.part2.rar"),
            File(a, "set.part1.rar"),
            File(b, "set.part1.rar")
        )
        val result = dedupeSplitArchiveSelections(input).map { "${it.parentFile?.name}/${it.name}" }
        assertEquals(listOf("A/set.part1.rar", "B/set.part1.rar"), result)
    }
}
