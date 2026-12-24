package com.kerneldroid.karchiver.presentation

import com.kerneldroid.karchiver.data.search.ContentScanner
import java.io.File
import java.util.zip.ZipFile
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FixturesTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun generatesIndependentFoldersWithRealConflict() {
        val first = newSamples(temp.root, 12)
        val note = File(first, "Copy from/duplicate.txt")
        assertNotEquals(note.readText(), File(first, "Paste here/duplicate.txt").readText())
        note.writeText("retain")
        val second = newSamples(temp.root, 100)
        assertNotEquals(first, second)
        assertEquals("retain", note.readText())
        assertEquals(100, File(second, "Long list").list()!!.size)
        assertTrue(File(second, "Empty").list()!!.isEmpty())
        assertTrue(File(second, ".hidden.txt").isHidden)
    }

    @Test fun scannerReadsArchiveAndRejectsBinary() {
        val root = newSamples(temp.root, 500)
        assertEquals(500, File(root, "Long list").list()!!.size)
        ZipFile(File(root, SAMPLE_ZIP)).use { zip ->
            assertEquals(4, zip.size())
            val scanner = ContentScanner()
            val match = scanner.scan(zip.getInputStream(zip.getEntry("Documents/readme.txt")), TOKEN)
            assertEquals(2, match?.line)
            assertNull(scanner.scan(zip.getInputStream(zip.getEntry("payload.bin")), TOKEN))
            assertEquals(0L, zip.getEntry("empty.txt").size)
            assertNotNull(zip.getEntry("資料/пример.txt"))
        }
        assertTrue(runCatching { ZipFile(File(root, "Damaged.zip")).close() }.isFailure)
    }

    @Test fun invalidSizeCreatesNothing() {
        assertTrue(runCatching { newSamples(temp.root, Int.MAX_VALUE) }.isFailure)
        assertTrue(temp.root.list()!!.isEmpty())
    }
}
