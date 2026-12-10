package com.kerneldroid.karchiver.presentation.browser

import com.kerneldroid.karchiver.data.PreviewEntry
import com.kerneldroid.karchiver.data.PreviewListing
import com.kerneldroid.karchiver.data.SortBy
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class ArchiveExplorerSortTest {

    private fun sampleListing(): PreviewListing = PreviewListing(
        entries = listOf(
            PreviewEntry(name = "docs/", size = 0L, isDir = true, encrypted = false, modified = 1_000L),
            PreviewEntry(name = "docs/readme.md", size = 100L, isDir = false, encrypted = false, modified = 2_000L),
            PreviewEntry(name = "zeta.txt", size = 50L, isDir = false, encrypted = false, modified = 5_000L),
            PreviewEntry(name = "alpha.json", size = 500L, isDir = false, encrypted = false, modified = 3_000L),
            PreviewEntry(name = "beta.bin", size = 200L, isDir = false, encrypted = false, modified = 4_000L)
        ),
        encrypted = false
    )

    @Test
    fun initialListingSeedsRowsWithoutLoadingAndHonorsActiveSort() {
        val vm = ArchiveExplorerViewModel(
            archive = File("/tmp/nonexistent-test.zip"),
            initialListing = sampleListing(),
            sortBy = SortBy.SIZE,
            sortAscending = false,
            foldersFirst = true
        )
        assertFalse(vm.state.value.isLoading)
        assertEquals(
            listOf("docs", "alpha.json", "beta.bin", "zeta.txt"),
            vm.state.value.rows.map { it.displayName }
        )
        assertEquals(5_000L, vm.state.value.rows.first { it.displayName == "zeta.txt" }.modified)

        vm.syncSort(SortBy.DATE, ascending = false, foldersFirst = true)
        assertEquals(
            listOf("docs", "zeta.txt", "beta.bin", "alpha.json"),
            vm.state.value.rows.map { it.displayName }
        )

        vm.syncSort(SortBy.TYPE, ascending = true, foldersFirst = false)
        assertEquals(
            listOf("docs", "beta.bin", "alpha.json", "zeta.txt"),
            vm.state.value.rows.map { it.displayName }
        )
    }
}
