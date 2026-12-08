package com.kerneldroid.karchiver.data

import java.io.File
import java.time.LocalDate
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BatchRenamerTest {

    private val fixedMillis = LocalDate.of(2026, 5, 19)
        .atStartOfDay(ZoneOffset.UTC)
        .toInstant()
        .toEpochMilli()

    private fun item(name: String, isDir: Boolean = false, modified: Long = fixedMillis): FileItem =
        FileItem(
            file = File("/tmp", name),
            name = name,
            isDirectory = isDir,
            extension = if (isDir) "" else name.substringAfterLast('.', ""),
            size = 100L,
            lastModified = modified
        )

    @Test
    fun templateTokensExpandNameExtIndexAndDate() {
        val items = listOf(item("alpha.jpg"), item("beta.png"))
        val config = BatchRenameConfig(template = "{date}_{name}_{n:03}.{ext}")
        val preview = BatchRenamer.preview(items, config, zoneId = ZoneOffset.UTC)
        assertEquals(listOf("20260519_alpha_001.jpg", "20260519_beta_002.png"), preview.map { it.newName })
        assertTrue(preview.all { it.conflict == null })
    }

    @Test
    fun templateWithoutExtPreservesOriginalExtensionAndSupportsZeroPadding() {
        val items = listOf(item("one.txt"), item("two.txt"), item("README"))
        val config = BatchRenameConfig(template = "doc_{n:02}_{n}")
        val preview = BatchRenamer.preview(items, config, zoneId = ZoneOffset.UTC)
        assertEquals(listOf("doc_01_1.txt", "doc_02_2.txt", "doc_03_3"), preview.map { it.newName })
    }

    @Test
    fun findAndReplacePlainStringRespectsCaseSensitivity() {
        val items = listOf(item("IMG_01.jpg"), item("img_02.jpg"))
        val sensitive = BatchRenamer.preview(
            items,
            BatchRenameConfig(find = "IMG", replace = "PIC", caseSensitive = true)
        )
        assertEquals(listOf("PIC_01.jpg", "img_02.jpg"), sensitive.map { it.newName })

        val insensitive = BatchRenamer.preview(
            items,
            BatchRenameConfig(find = "IMG", replace = "PIC", caseSensitive = false)
        )
        assertEquals(listOf("PIC_01.jpg", "PIC_02.jpg"), insensitive.map { it.newName })
    }

    @Test
    fun findAndReplaceRegexSupportsGroupsAndHandlesInvalidPatternSafely() {
        val items = listOf(item("photo_2026_01.jpg"), item("photo_2026_02.jpg"))
        val valid = BatchRenamer.previewWithValidation(
            items,
            BatchRenameConfig(find = """photo_(\d{4})_(\d{2})""", replace = "$1-$2", useRegex = true)
        )
        assertNull(valid.regexError)
        assertEquals(listOf("2026-01.jpg", "2026-02.jpg"), valid.items.map { it.newName })

        val invalidConfig = BatchRenameConfig(find = "[unclosed(", replace = "x", useRegex = true)
        assertNotNull(BatchRenamer.validateFindPattern(invalidConfig))
        val invalidPreview = BatchRenamer.previewWithValidation(items, invalidConfig)
        assertNotNull(invalidPreview.regexError)
        assertEquals(listOf("photo_2026_01.jpg", "photo_2026_02.jpg"), invalidPreview.items.map { it.newName })
    }

    @Test
    fun prefixSuffixAndCaseModesTransformBaseName() {
        val items = listOf(item("my_report_final.pdf"))
        assertEquals(
            listOf("2026_my_report_final_v2.pdf"),
            BatchRenamer.preview(items, BatchRenameConfig(prefix = "2026_", suffix = "_v2")).map { it.newName }
        )
        assertEquals(
            listOf("MY_REPORT_FINAL.pdf"),
            BatchRenamer.preview(items, BatchRenameConfig(caseMode = BatchRenameCaseMode.UPPER)).map { it.newName }
        )
        assertEquals(
            listOf("My_Report_Final.pdf"),
            BatchRenamer.preview(items, BatchRenameConfig(caseMode = BatchRenameCaseMode.TITLE)).map { it.newName }
        )
        assertEquals(
            listOf("hello world.txt"),
            BatchRenamer.preview(listOf(item("HELLO WORLD.txt")), BatchRenameConfig(caseMode = BatchRenameCaseMode.LOWER)).map { it.newName }
        )
    }

    @Test
    fun conflictDetectionCoversEmptyInvalidDuplicateAndAlreadyExists() {
        val emptyPreview = BatchRenamer.preview(
            listOf(item("foo")),
            BatchRenameConfig(find = "foo", replace = "")
        )
        assertEquals(BatchRenameConflict.EMPTY, emptyPreview.single().conflict)

        val invalidPreview = BatchRenamer.preview(
            listOf(item("foo.txt")),
            BatchRenameConfig(prefix = "bad/name_")
        )
        assertEquals(BatchRenameConflict.INVALID_CHARS, invalidPreview.single().conflict)

        val dupPreview = BatchRenamer.preview(
            listOf(item("a.txt"), item("b.txt")),
            BatchRenameConfig(template = "same")
        )
        assertEquals(
            listOf(BatchRenameConflict.DUPLICATE_TARGET, BatchRenameConflict.DUPLICATE_TARGET),
            dupPreview.map { it.conflict }
        )

        val existsPreview = BatchRenamer.preview(
            listOf(item("a.txt")),
            BatchRenameConfig(template = "taken"),
            existingNames = setOf("a.txt", "TAKEN.TXT")
        )
        assertEquals(BatchRenameConflict.ALREADY_EXISTS, existsPreview.single().conflict)
    }

    @Test
    fun caseOnlySelfRenameIsNotFlaggedAsAlreadyExists() {
        val items = listOf(item("doc.txt"))
        val preview = BatchRenamer.preview(
            items,
            BatchRenameConfig(caseMode = BatchRenameCaseMode.TITLE),
            existingNames = setOf("doc.txt", "other.txt")
        )
        assertEquals("Doc.txt", preview.single().newName)
        assertNull(preview.single().conflict)
        assertTrue(preview.single().hasChanged)
    }

    @Test
    fun indexShiftWithinBatchIsNotFlaggedAsAlreadyExists() {
        val items = listOf(item("photo_1.jpg"), item("photo_2.jpg"))
        val preview = BatchRenamer.preview(
            items,
            BatchRenameConfig(template = "photo_{n}", startIndex = 2),
            existingNames = setOf("photo_1.jpg", "photo_2.jpg", "other.jpg")
        )
        assertEquals(listOf("photo_2.jpg", "photo_3.jpg"), preview.map { it.newName })
        assertTrue(preview.all { it.conflict == null })
    }

    @Test
    fun swapWithinBatchIsNotFlaggedAsAlreadyExists() {
        val items = listOf(item("a.txt"), item("b.txt"))
        val preview = BatchRenamer.preview(
            items,
            BatchRenameConfig(find = "^(a|b)$", replace = "\$1", useRegex = true)
        )
        assertEquals(listOf("a.txt", "b.txt"), preview.map { it.newName })

        val swapped = BatchRenamer.preview(
            listOf(item("b.txt"), item("a.txt")),
            BatchRenameConfig(template = "{n}"),
            existingNames = setOf("a.txt", "b.txt", "1.txt", "2.txt")
        )
        assertEquals(listOf(BatchRenameConflict.ALREADY_EXISTS, BatchRenameConflict.ALREADY_EXISTS), swapped.map { it.conflict })

        val trueSwap = BatchRenamer.preview(
            listOf(item("item_1.txt"), item("item_2.txt")),
            BatchRenameConfig(find = "item_1", replace = "item_2"),
            existingNames = setOf("item_1.txt", "item_2.txt")
        )
        // item_1 -> item_2, item_2 stays item_2 => DUPLICATE_TARGET
        assertEquals(listOf(BatchRenameConflict.DUPLICATE_TARGET, BatchRenameConflict.DUPLICATE_TARGET), trueSwap.map { it.conflict })

        val cyclicSwap = BatchRenamer.preview(
            listOf(item("2.txt"), item("1.txt")),
            BatchRenameConfig(template = "{n}", startIndex = 1),
            existingNames = setOf("1.txt", "2.txt")
        )
        assertEquals(listOf("1.txt", "2.txt"), cyclicSwap.map { it.newName })
        assertTrue(cyclicSwap.all { it.conflict == null })
    }

    @Test
    fun invalidRegexReplacementSyntaxSurfacesRegexError() {
        val items = listOf(item("photo_1.jpg"))

        val badGroup = BatchRenamer.previewWithValidation(
            items,
            BatchRenameConfig(find = "photo_(\\d+)", replace = "\$9", useRegex = true)
        )
        assertNotNull(badGroup.regexError)

        val trailingBackslash = BatchRenamer.previewWithValidation(
            items,
            BatchRenameConfig(find = "photo", replace = "pic\\", useRegex = true)
        )
        assertNotNull(trailingBackslash.regexError)
    }
}
