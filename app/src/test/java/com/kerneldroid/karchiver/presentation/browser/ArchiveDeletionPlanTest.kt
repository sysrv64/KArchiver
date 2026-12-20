package com.kerneldroid.karchiver.presentation.browser

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ArchiveDeletionPlanTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun capture(file: File): ArchiveDeletionPlan = checkNotNull(ArchiveDeletionPlan.capture(file))

    @Test
    fun recognizedFamiliesOnlyIncludeTheDisplayedParts() {
        val families = listOf(
            listOf("a.zip.001", "a.zip.002"), listOf("b.7z.001", "b.7z.002"),
            listOf("c.part1.rar", "c.part2.rar"), listOf("d.z01", "d.z02", "d.zip"),
            listOf("e.r00", "e.r01", "e.rar"), listOf("f.tar.gz"), listOf("g.zip")
        )
        for (names in families) {
            val files = names.map { tmp.newFile(it) }
            for (file in files) {
                val plan = capture(file)
                assertEquals(names, plan.names)
                assertEquals(files, plan.unchangedFiles())
            }
        }
    }

    @Test
    fun newMatchingSiblingAfterExtractionCancelsTheWholeCleanup() {
        val part = tmp.newFile("out.zip.001")
        val plan = capture(part)
        tmp.newFile("out.zip.002")
        assertTrue(plan.unchangedFiles().isEmpty())
    }

    @Test
    fun replacingOnePartDisablesDeletionEvenWithSameSizeAndDate() {
        val part = tmp.newFile("out.zip.001").apply { writeText("old") }
        val second = tmp.newFile("out.zip.002")
        val plan = capture(second)
        val replacement = tmp.newFile("replacement").apply { writeText("new") }
        Files.setLastModifiedTime(replacement.toPath(), Files.getLastModifiedTime(part.toPath()))
        Files.move(replacement.toPath(), part.toPath(), StandardCopyOption.REPLACE_EXISTING)
        assertTrue(plan.unchangedFiles().isEmpty())
    }

    @Test
    fun changedOrMissingOriginalIsKept() {
        val file = tmp.newFile("archive.zip")
        val plan = capture(file)
        file.writeText("new bytes")
        assertTrue(plan.unchangedFiles().isEmpty())
        val after = capture(file)
        Files.setLastModifiedTime(file.toPath(), FileTime.fromMillis(12_345))
        assertTrue(after.unchangedFiles().isEmpty())
        file.delete()
        assertNull(ArchiveDeletionPlan.capture(file))
    }

    @Test
    fun incompleteSetOrUnexpectedFileTypeCannotBeAutomaticallyDeleted() {
        val first = tmp.newFile("bad.zip.001")
        tmp.newFile("bad.zip.003")
        assertNull(ArchiveDeletionPlan.capture(first))
        val other = tmp.newFile("other.zip.001")
        tmp.newFolder("other.zip.002")
        assertNull(ArchiveDeletionPlan.capture(other))
        val link = File(tmp.root, "link.tar")
        Files.createSymbolicLink(link.toPath(), first.toPath())
        assertNull(ArchiveDeletionPlan.capture(link))
    }

    @Test
    fun adjacentDatedNotesRemainSeparate() {
        val first = tmp.newFile("backup.zip.001")
        val last = tmp.newFile("backup.zip.002")
        tmp.newFile("backup.zip.2026")
        val plan = capture(first)
        assertEquals(listOf(first, last), plan.unchangedFiles())
    }
}
