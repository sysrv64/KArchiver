package com.kerneldroid.karchiver.presentation.browser

import java.io.File
import java.nio.file.Files
import java.util.concurrent.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BrowserFolderSizeTest {
    @get:Rule val tmp = TemporaryFolder()

    private suspend fun measureBrowserFolder(
        root: File,
        isScoped: (File) -> Boolean,
        readGranted: suspend (File) -> Sequence<FolderSizeChild>?,
        maxEntries: Int = 50_000,
        timeoutMs: Long = 10_000
    ): Long? = scanBrowserFolder(root,
        { if (isScoped(it)) SizeReadRoute.SCOPED else SizeReadRoute.LOCAL },
        { file, _ -> readGranted(file) }, maxEntries, timeoutMs).exactBytes

    @Test fun storageRootKeepsDownloadAndMediaWhenDataAndObbAreBlocked() = runBlocking {
        val root = tmp.newFolder("storage", "emulated", "0").canonicalFile
        val download = File(root, "Download").apply { mkdir() }
        File(download, "package.zip").writeBytes(ByteArray(57))
        val android = File(root, "Android").apply { mkdir() }
        File(android, "media/com.example").apply { mkdirs() }.resolve("song").writeBytes(ByteArray(32))
        val data = File(android, "data").apply { mkdir() }
        val obb = File(android, "obb").apply { mkdir() }
        File(data, ".nomedia").createNewFile()
        val route = { f: File -> if (f == data || f == obb) SizeReadRoute.SCOPED else SizeReadRoute.LOCAL }
        val denied: suspend (File, SizeReadRoute) -> Sequence<FolderSizeChild>? = { _,_ -> null }
        assertEquals(FolderMeasurement(89, skipped = 2), scanBrowserFolder(root, route, denied))
        assertEquals(FolderMeasurement(32, skipped = 2), scanBrowserFolder(android, route, denied))
        assertEquals(FolderMeasurement(0, skipped = 1), scanBrowserFolder(data, route, denied))
        assertEquals(FolderMeasurement(57), scanBrowserFolder(download, route, denied))
    }

    @Test fun partialOrThrowingGrantNeverErasesAlreadyMeasuredSiblings() = runBlocking {
        val root = tmp.newFolder("data").canonicalFile
        val result = scanBrowserFolder(root, { SizeReadRoute.SCOPED }, { dir, _ ->
            if (dir == root) sequenceOf(
                FolderSizeChild(File(dir, "readable"), 256),
                FolderSizeChild(File(dir, "gone"), null),
                FolderSizeChild(File(dir, "unmeasured"), -1L),
                FolderSizeChild(File(dir, "linked-folder"), null, skipLink = true)
            ) else if (dir.name == "gone") throw IllegalStateException("provider disconnected")
            else error("followed a remote symlink")
        })
        assertEquals(FolderMeasurement(256, skipped = 2), result)
        assertNull(result.exactBytes)
    }

    @Test fun scopedFuseSubsetIsStillUsefulWhenNoGrantCanSeeTheWholeDirectory() = runBlocking {
        val root = tmp.newFolder("Android", "data").canonicalFile
        File(root, "visible.pkg").apply { mkdir() }.resolve("visible.bin").writeBytes(ByteArray(42))
        val result = scanBrowserFolder(root, { SizeReadRoute.SCOPED }, { _, _ -> null })
        assertEquals(42L, result.bytes)
        assertEquals(2, result.skipped)
        assertNull(result.exactBytes)
    }

    @Test fun forcedSafUsesProviderNotLocalFacadeEvenWhenLocallyReadable() = runBlocking {
        val root = tmp.newFolder("ABCD-1234").canonicalFile
        File(root, "facade").writeBytes(ByteArray(123))
        assertEquals(FolderMeasurement(9), scanBrowserFolder(root, { SizeReadRoute.SAF }, { dir, route ->
            assertEquals(SizeReadRoute.SAF, route)
            sequenceOf(FolderSizeChild(File(dir, "actual.bin"), 9))
        }))
    }

    @Test fun slowGrantCompletesAfterPublishingAnExplicitLowerBound() = runBlocking {
        val root = tmp.newFolder("slow").canonicalFile
        val snapshots = mutableListOf<FolderMeasurement>()
        val result = scanBrowserFolder(root, { SizeReadRoute.SCOPED }, { dir, _ ->
            if (dir == root) sequenceOf(FolderSizeChild(File(dir, "one"), 9), FolderSizeChild(File(dir, "child"), null))
            else {
                delay(260)
                sequenceOf(FolderSizeChild(File(dir, "two"), 11))
            }
        }, onProgress = snapshots::add)
        assertEquals(FolderMeasurement(20), result)
        assertEquals(9L, snapshots.last().bytes)
    }

    @Test fun validSlowProtectedScanSurvivesThePreviousTenSecondDeadline() = runTest {
        val root = tmp.newFolder("slow-root").canonicalFile
        val measured = scanBrowserFolder(root, { SizeReadRoute.SCOPED }, { dir, _ ->
            delay(12_000) // virtual time: the former outer 10s timeout returned null here
            sequenceOf(FolderSizeChild(File(dir, "readable"), 4_194_304L))
        })
        assertEquals(FolderMeasurement(4_194_304L), measured)
    }

    @Test fun timeoutRetainsKnownBytesAndMarksLimitInsteadOfCachingUnknown() = runBlocking {
        val root = tmp.newFolder("budget").canonicalFile
        val result = scanBrowserFolder(root, { SizeReadRoute.SCOPED }, { dir, _ ->
            if (dir != root) delay(2_000)
            sequenceOf(FolderSizeChild(File(dir, "one"), 99), FolderSizeChild(File(dir, "slow"), null))
        }, timeoutMs = 100)
        assertEquals(FolderMeasurement(99, limited = true), result)
        assertNull(result.exactBytes)
    }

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
