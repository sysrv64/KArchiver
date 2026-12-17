package com.kerneldroid.karchiver.presentation.browser

import com.kerneldroid.karchiver.data.PreviewEntry
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ArchiveSelectionIndexTest {
    @get:Rule val temp = TemporaryFolder()

    private fun file(name: String) = PreviewEntry(name, 10, false, false)

    @Test
    fun parentDirectoriesMatchOnlyCompletePathComponents() {
        val entries = listOf("abc/1", "ab/1", "ab/2/3", "ab2/1", "doc.txt").map(::file)
        val selected = selectedArchiveEntries(entries, listOf("doc.txt", "./ab/", "ab", "ab/1"))
        assertEquals(listOf("ab/1", "ab/2/3", "doc.txt"), selected.map { it.name })
    }

    @Test
    fun largeSelectionRetainsListingOrderAndCanBeCancelled() {
        val entries = (1..10_000).map { file("photos/$it.jpg") }
        val selected = entries.filterIndexed { i, _ -> i % 2 == 0 }.reversed().map { it.name }
        assertEquals(selected.reversed(), selectedArchiveEntries(entries, selected).map { it.name })
        var checks = 0
        val result = runCatching {
            selectedArchiveEntries(entries, selected) {
                if (++checks > selected.size + 2) throw CancellationException()
            }
        }
        assertTrue(result.exceptionOrNull() is CancellationException)
    }

    @Test
    fun twoLongDisplayNamesDoNotCollideDuringAddFiles() {
        val requested = "🌱".repeat(80) + ".txt"
        val first = uniqueChild(temp.root, requested).apply { writeText("one") }
        val second = uniqueChild(temp.root, requested).apply { writeText("two") }
        assertEquals("one", first.readText())
        assertEquals("two", second.readText())
        assertTrue(first != second && first.parentFile == temp.root && second.parentFile == temp.root)
    }
}
