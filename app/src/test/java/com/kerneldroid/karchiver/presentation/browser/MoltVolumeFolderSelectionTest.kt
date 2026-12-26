package com.kerneldroid.karchiver.presentation.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class MoltVolumeFolderSelectionTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun part(dir: File, name: String) = File(dir, name).apply { writeBytes(byteArrayOf(1)) }.canonicalFile

    @Test fun rawVolumesAreBoundInNumericOrderAcrossExplicitFolders() {
        val a = tmp.newFolder("a").canonicalFile
        val b = tmp.newFolder("b").canonicalFile
        val c = tmp.newFolder("c").canonicalFile
        val first = part(a, "sample.7z.001")
        val second = part(c, "sample.7z.002")
        val third = part(b, "sample.7z.003")
        part(c, "unrelated.7z.004")
        assertEquals(listOf(first, second, third),
            MoltVolumeFolderSelection.resolve(first, listOf(a, b, c)) { true })
        assertNull(MoltVolumeFolderSelection.resolve(first, listOf(a, b)) { true })
        assertNull(MoltVolumeFolderSelection.resolve(first, listOf(a, b, c), isCancelled = { true }) { true })
        assertNull(MoltVolumeFolderSelection.resolve(first, listOf(a, b, c)) { it != c })
        part(b, "sample.7z.002")
        assertNull(MoltVolumeFolderSelection.resolve(first, listOf(a, b, c)) { true })
    }

    @Test fun classicFinalAnchorComesAfterDataVolumesAndRarNamesStayExact() {
        val a = tmp.newFolder("a").canonicalFile
        val b = tmp.newFolder("b").canonicalFile
        val final = part(a, "archive.zip")
        val one = part(b, "archive.z01")
        val two = part(a, "archive.z02")
        assertEquals(listOf(one, two, final),
            MoltVolumeFolderSelection.resolve(final, listOf(a, b)) { true })
        val rar1 = part(a, "multi.part01.rar")
        val rar2 = part(b, "multi.part02.rar")
        assertEquals(listOf(rar1, rar2),
            MoltVolumeFolderSelection.resolve(rar1, listOf(a, b)) { true })
        part(a, "multi.part003.rar")
        assertNull(MoltVolumeFolderSelection.resolve(rar1, listOf(a, b)) { true })
    }

    @Test fun upperCaseAliasesAndSymlinksDoNotAuthorizeParts() {
        val a = tmp.newFolder("a").canonicalFile
        val b = tmp.newFolder("b").canonicalFile
        val first = part(a, "sample.zip.001")
        val wrong = part(b, "SAMPLE.zip.002")
        assertNull(MoltVolumeFolderSelection.resolve(first, listOf(a, b)) { true })
        wrong.delete()
        val target = part(a, "elsewhere.bin")
        Files.createSymbolicLink(File(b, "sample.zip.002").toPath(), target.toPath())
        assertNull(MoltVolumeFolderSelection.resolve(first, listOf(a, b)) { true })
    }
}
