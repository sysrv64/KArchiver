package com.kerneldroid.karchiver.presentation.browser

import java.io.File
import java.nio.file.Files
import java.util.concurrent.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BrowserFolderSizeTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun partiallyVisibleScopedRootUsesGrantedMetadataForPackagesAndTheirContents() = runBlocking {
        val data = tmp.newFolder("Android", "data").canonicalFile
        File(data, "my.app").mkdir()
        File(data, ".nomedia").createNewFile()
        val calls = mutableListOf<File>()
        val result = measureBrowserFolder(data, { true }, { dir ->
            calls += dir
            when (dir) {
                data -> sequenceOf(
                    FolderSizeChild(File(dir, "my.app"), null),
                    FolderSizeChild(File(dir, "other.app"), null)
                )
                File(data, "my.app") -> sequenceOf(FolderSizeChild(File(dir, "one"), 3L))
                File(data, "other.app") -> sequenceOf(FolderSizeChild(File(dir, "two"), 7L))
                else -> error("unexpected directory: $dir")
            }
        })
        assertEquals(10L, result)
        assertEquals(setOf(data, File(data, "my.app"), File(data, "other.app")), calls.toSet())
    }

    @Test fun restrictedContainerWithoutFullListingIsUnknownNotFalseZero() = runBlocking {
        val dir = tmp.newFolder("Android", "obb")
        File(dir, ".nomedia").writeBytes(byteArrayOf(1))
        assertNull(measureBrowserFolder(dir, { true }, { null }))
        val pkg = File(dir, "other.app").apply { mkdir() }
        File(pkg, "visible").writeBytes(ByteArray(2))
        assertNull(measureBrowserFolder(pkg, { true }, { null }))
        assertEquals(0L, measureBrowserFolder(dir, { true }, { emptySequence() }))
    }

    @Test fun brokenDescendantCannotPublishSubtotal() = runBlocking {
        val dir = tmp.newFolder("Android", "data").canonicalFile
        assertNull(measureBrowserFolder(dir, { true }, {
            if (it == dir) sequenceOf(
                FolderSizeChild(File(dir, "visible"), 99L),
                FolderSizeChild(File(dir, "inaccessible"), null)
            ) else null
        }))
    }

    @Test fun ordinaryTreesRemainLocalAndRespectEntryLimit() = runBlocking {
        val dir = tmp.newFolder("ordinary")
        File(dir, "data.bin").writeBytes(ByteArray(17))
        val sub = File(dir, "sub").also { it.mkdir() }
        File(sub, "more.bin").writeBytes(ByteArray(4))
        Files.createSymbolicLink(File(dir, "cycle").toPath(), dir.toPath())
        assertEquals(21L, measureBrowserFolder(dir, { false }, { error("unexpected elevation") }))
        assertNull(measureBrowserFolder(dir, { false }, { error("unexpected elevation") }, maxEntries = 2))
    }

    @Test fun remoteOverflowAndEscapingEntriesAreUnknown() = runBlocking {
        val dir = tmp.newFolder("Android", "data").canonicalFile
        assertNull(measureBrowserFolder(dir, { true }, {
            sequenceOf(FolderSizeChild(File(dir, "big"), Long.MAX_VALUE), FolderSizeChild(File(dir, "small"), 1L))
        }))
        assertNull(measureBrowserFolder(dir, { true }, { sequenceOf(FolderSizeChild(dir.parentFile!!, null)) }))
    }

    @Test fun selectedSizeSumRejectsUnknownNegativeAndOverflowingContributions() {
        assertEquals(32L, listOf(4L, 28L, 0L).fold<Long?, Long?>(0L, ::addFolderSizes))
        assertNull(listOf(4L, null, 28L).fold<Long?, Long?>(0L, ::addFolderSizes))
        assertNull(addFolderSizes(4L, -1L))
        assertNull(addFolderSizes(Long.MAX_VALUE, 1L))
    }

    @Test(expected = CancellationException::class)
    fun cancelledGrantedReadStopsTheWalk() = runBlocking<Unit> {
        val dir = tmp.newFolder("Android", "data")
        measureBrowserFolder(dir, { true }, { throw CancellationException("cancel") })
    }

    @Test fun expiredTimeBudgetReturnsNullWithoutHanging() = runBlocking {
        val dir = tmp.newFolder("huge").canonicalFile
        val result = measureBrowserFolder(
            root = dir,
            isScoped = { true },
            readGranted = {
                Thread.sleep(25L)
                sequenceOf(
                    FolderSizeChild(File(it, "sub"), null),
                    FolderSizeChild(File(it, "file"), 10L)
                )
            },
            timeoutMs = 10L
        )
        assertNull(result)
    }
}
