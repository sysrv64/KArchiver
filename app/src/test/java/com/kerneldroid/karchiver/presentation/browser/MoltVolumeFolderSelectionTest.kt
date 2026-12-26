package com.kerneldroid.karchiver.presentation.browser

import com.kerneldroid.karchiver.data.lowspace.LowSpaceFailure
import com.kerneldroid.karchiver.data.lowspace.LowSpaceZipEngine
import com.kerneldroid.karchiver.data.lowspace.MoltClassicZipAccess
import com.kerneldroid.karchiver.data.lowspace.MoltClassicZipTest
import com.kerneldroid.karchiver.data.lowspace.MoltSplitArchiveAccess
import com.kerneldroid.karchiver.data.lowspace.directMoltNamedIdentity
import com.kerneldroid.karchiver.presentation.browser.MoltVolumeFolderSelection.Scan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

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
        assertEquals(Scan.Ready(listOf(first, second, third)),
            MoltVolumeFolderSelection.resolve(first, listOf(a, b, c)) { true })
        assertEquals(Scan.Incomplete, MoltVolumeFolderSelection.resolve(first, listOf(a, b)) { true })
        assertEquals(Scan.Invalid, MoltVolumeFolderSelection.resolve(first, listOf(a, b, c), isCancelled = { true }) { true })
        assertEquals(Scan.Invalid, MoltVolumeFolderSelection.resolve(first, listOf(a, b, c)) { it != c })
        part(b, "sample.7z.002")
        assertEquals(Scan.Invalid, MoltVolumeFolderSelection.resolve(first, listOf(a, b, c)) { true })
    }

    @Test fun classicFinalAnchorComesAfterDataVolumesAndRarNamesStayExact() {
        val a = tmp.newFolder("a").canonicalFile
        val b = tmp.newFolder("b").canonicalFile
        val final = MoltClassicZipTest.fixture(a)
        val parts = MoltClassicZipAccess.discover(final)
        val lastData = parts[parts.lastIndex - 1]
        val moved = Files.move(lastData.toPath(), File(b, lastData.name).toPath()).toFile()
        val expected = parts.map { if (it == lastData) moved else it }
        // A contiguous prefix of .zNN files is not a complete classic set.
        assertEquals(Scan.Incomplete, MoltVolumeFolderSelection.resolve(final, listOf(a)) { true })
        assertEquals(Scan.Ready(expected), MoltVolumeFolderSelection.resolve(final, listOf(a, b)) { true })
        val rar1 = part(a, "multi.part01.rar")
        val rar2 = part(b, "multi.part02.rar")
        assertEquals(Scan.Ready(listOf(rar1, rar2)),
            MoltVolumeFolderSelection.resolve(rar1, listOf(a, b)) { true })
        part(a, "multi.part003.rar")
        assertEquals(Scan.Invalid, MoltVolumeFolderSelection.resolve(rar1, listOf(a, b)) { true })
    }

    @Test fun upperCaseAliasesAndSymlinksDoNotAuthorizeParts() {
        val a = tmp.newFolder("a").canonicalFile
        val b = tmp.newFolder("b").canonicalFile
        val first = part(a, "sample.zip.001")
        val wrong = part(b, "SAMPLE.zip.002")
        assertEquals(Scan.Invalid, MoltVolumeFolderSelection.resolve(first, listOf(a, b)) { true })
        wrong.delete()
        val target = part(a, "elsewhere.bin")
        Files.createSymbolicLink(File(b, "sample.zip.002").toPath(), target.toPath())
        assertEquals(Scan.Invalid, MoltVolumeFolderSelection.resolve(first, listOf(a, b)) { true })
    }

    @Test fun singleZipNeverOffersVolumeFoldersEvenWithAnUnrelatedOrStaleSibling() {
        val a = tmp.newFolder().canonicalFile
        val zip = File(a, "single-game.zip")
        ZipOutputStream(zip.outputStream()).use { out ->
            repeat(31) { index ->
                out.putNextEntry(ZipEntry("assets/part-$index.bin"))
                out.write(index)
                out.closeEntry()
            }
        }
        part(a, "different.z01")
        part(a, "single-game.z01") // must not be combined with a single-disk EOCD
        var classic = false
        directMoltNamedIdentity(zip, null, null) { classic = true }
        assertFalse(classic)
        for (molt in listOf(false, true)) for (unresolved in listOf(false, true)) {
            assertFalse(MoltVolumeFolderSelection.offerFolders(true, false, classic, false, molt, unresolved))
        }
        assertEquals(Scan.Invalid, MoltVolumeFolderSelection.resolve(zip, listOf(a)) { true })
    }

    @Test fun missingAllDataPartsStillAdvertisesClassicZipAndZip64FromTheirOwnFooter() {
        for (resource in listOf("classic-split-infozip-fixture.zip", "classic-split-zip64-fixture.zip")) {
            val a = tmp.newFolder().canonicalFile
            val b = tmp.newFolder().canonicalFile
            val final = MoltClassicZipTest.fixture(a, resource)
            val parts = MoltClassicZipAccess.discover(final)
            assertEquals(parts.lastIndex, MoltClassicZipAccess.declaredDataParts(final))
            var classic = false
            directMoltNamedIdentity(final, null, null) { classic = true }
            assertTrue(classic)
            assertFalse(MoltVolumeFolderSelection.offerFolders(true, false, classic, false, false, false))
            assertTrue(MoltVolumeFolderSelection.offerFolders(true, false, classic, false, true, false))
            val movedParts = parts.dropLast(1).map { Files.move(it.toPath(), File(b, it.name).toPath()).toFile() } + final
            classic = false
            assertTrue(runCatching { directMoltNamedIdentity(final, null, null) { classic = true } }.isFailure)
            assertTrue(classic)
            assertTrue(MoltVolumeFolderSelection.offerFolders(true, false, classic, false, false, true))
            assertEquals(Scan.Incomplete, MoltVolumeFolderSelection.resolve(final, listOf(a)) { true })
            assertEquals(Scan.Ready(movedParts), MoltVolumeFolderSelection.resolve(final, listOf(a, b)) { true })
            assertEquals(Scan.Invalid, MoltVolumeFolderSelection.resolve(final, listOf(a, b)) { it != b })
            part(b, "stock.z99")
            assertEquals(Scan.Invalid, MoltVolumeFolderSelection.resolve(final, listOf(a, b)) { true })
        }
    }

    @Test fun aContiguousRawZipPrefixCanStillNeedPartsFromAnotherFolder() {
        val here = tmp.newFolder().canonicalFile
        val elsewhere = tmp.newFolder().canonicalFile
        ZipInputStream(requireNotNull(javaClass.getResourceAsStream("/molt/raw-split-zip-7z-fixture.zip"))).use { outer ->
            while (true) {
                val entry = outer.nextEntry ?: break
                require(entry.name.matches(Regex("""stock\.zip\.[0-9]{3}""")))
                File(here, entry.name).outputStream().use { outer.copyTo(it) }
            }
        }
        val first = File(here, "stock.zip.001")
        val all = MoltSplitArchiveAccess.discover(first)
        assertTrue(all.size > 2)
        val last = all.last()
        val relocated = Files.move(last.toPath(), File(elsewhere, last.name).toPath()).toFile()
        val prefixIdentity = directMoltNamedIdentity(first, null)
        val plan = LowSpaceZipEngine(tmp.newFolder(), expectedDirectIdentity = prefixIdentity)
            .inspect(first, tmp.newFolder(), availableBytesOverride = Long.MAX_VALUE)
        assertEquals(plan.toString(), LowSpaceFailure.NOT_ZIP, plan.failure)
        assertTrue(MoltVolumeFolderSelection.offerFolders(true, true, false, false, false, false, plan.failure))
        assertEquals(Scan.Ready(all.dropLast(1) + relocated),
            MoltVolumeFolderSelection.resolve(first, listOf(here, elsewhere)) { true })
        // A known group failing an unrelated policy is not a missing-volume warning.
        assertFalse(MoltVolumeFolderSelection.offerFolders(true, true, false, false, false, false, LowSpaceFailure.OVERWRITE_CONFLICT))
    }

    @Test fun rawAnchorNeedsDirectAccessAndEitherMoltOrAnUnresolvedSet() {
        val picker = MoltVolumeFolderSelection
        assertFalse(picker.offerFolders(true, true, false, false, false, false))
        assertTrue(picker.offerFolders(true, true, false, false, true, false))
        assertTrue(picker.offerFolders(true, true, false, false, false, true))
        assertFalse(picker.offerFolders(false, true, false, false, true, true))
        assertFalse(picker.offerFolders(false, false, true, false, true, true))
        // If access changes, the user must still be able to clear their explicit map.
        assertTrue(picker.offerFolders(false, false, false, true, false, false))
    }
}
