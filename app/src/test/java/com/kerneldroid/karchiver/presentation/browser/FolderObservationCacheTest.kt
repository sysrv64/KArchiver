package com.kerneldroid.karchiver.presentation.browser

import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FolderObservationCacheTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun releasingTheFingerHidesEvenDuringReturnAnimationAndRefresh() {
        assertTrue(shouldShowPullMeasurement(true, .60f, false, false))
        assertFalse(shouldShowPullMeasurement(true, .01f, false, false))
        assertFalse(shouldShowPullMeasurement(false, .60f, true, false))
        assertFalse(shouldShowPullMeasurement(false, 1f, false, false))
        assertFalse(shouldShowPullMeasurement(true, .60f, true, false))
        assertFalse(shouldShowPullMeasurement(true, .60f, false, true))
    }

    @Test fun releaseCoalescesAlreadyRunningOrFinishedGestureButNewPullRevalidates() {
        assertFalse(shouldRequestFolderMeasurement(true, true, false, false))
        assertFalse(shouldRequestFolderMeasurement(true, true, false, true))
        assertFalse(shouldRequestFolderMeasurement(true, false, true, false))
        assertTrue(shouldRequestFolderMeasurement(true, false, true, true))
        assertTrue(shouldRequestFolderMeasurement(false, true, false, false))
        assertTrue(shouldRequestFolderMeasurement(true, false, false, false))
    }

    @Test fun lateFolderAResultCannotReplaceBOrReopenTheReleasedCard() {
        val a = "/storage/A"
        val b = "/storage/B"
        assertTrue(ownsFolderMeasurement(1, 1, 0, 0, a, a))
        // Actual pointer release changes only visibility; ownership of the background scan
        // is unchanged until navigation invalidates it.
        assertFalse(shouldShowPullMeasurement(false, 1f, true, false))
        assertTrue(ownsFolderMeasurement(1, 1, 0, 0, a, a))
        assertFalse(ownsFolderMeasurement(1, 2, 0, 0, a, b))
        assertTrue(ownsFolderMeasurement(2, 2, 0, 0, b, b))
        // A -> B -> A is an ABA, not permission for the old A worker to publish.
        assertFalse(ownsFolderMeasurement(1, 3, 0, 0, a, a))
        assertFalse(ownsFolderMeasurement(3, 3, 0, 1, a, a))
        assertFalse(shouldShowPullMeasurement(false, 1f, false, false))
    }

    @Test fun historicCacheRequiresSameAuthorityIdentityAndFreshEnoughSnapshot() {
        val cache = FolderObservationCache<Pair<String, String>>(maxFolders = 2, maxAgeMs = 100)
        val key = "/storage/Download" to "local-user"
        val observed = FolderScanObservation(FolderMeasurement(100L), setOf("/storage/Download/sub"), false)
        cache.store(key, "device-inode-A", 1000, observed)
        assertEquals(100L, cache.previous(key, "device-inode-A", 1099)?.bytes)
        assertNull(cache.previous(key.first to "root", "device-inode-A", 1050))
        assertNull(cache.previous(key, "device-inode-B", 1050))
        cache.store(key, "device-inode-A", 1000, observed)
        assertNull(cache.previous(key, "device-inode-A", 1101))
        cache.store(key, "device-inode-A", 1000, observed.copy(usedNonlocal = true))
        assertNull(cache.previous(key, "device-inode-A", 1001))
        cache.store(key, "device-inode-A", 1000, observed.copy(measured = FolderMeasurement(100L, skipped = 1)))
        assertNull(cache.previous(key, "device-inode-A", 1001))
    }

    @Test fun cachedDirectoryMtimeNeverHidesChangedExistingFilesOrNewNestedPaths() = runBlocking {
        val root = tmp.newFolder("root").canonicalFile
        val sub = File(root, "existing").apply { mkdir() }
        val file = File(sub, "a.bin").apply { writeBytes(ByteArray(100)) }
        var first: FolderScanObservation? = null
        val route: suspend (File) -> SizeReadRoute = { SizeReadRoute.LOCAL }
        val granted: suspend (File, SizeReadRoute) -> Sequence<FolderSizeChild>? =
            { _, _ -> error("unexpected grant") }
        assertEquals(100L, scanBrowserFolder(root, route, granted, onObservation = { first = it }).exactBytes)
        val oldRoot = Files.getLastModifiedTime(root.toPath())
        val oldSub = Files.getLastModifiedTime(sub.toPath())
        val oldFile = Files.getLastModifiedTime(file.toPath())
        file.writeBytes(ByteArray(200))
        Files.setLastModifiedTime(file.toPath(), oldFile)
        val newDir = File(sub, "new").apply { mkdir() }
        File(newDir, "b").writeBytes(ByteArray(7))
        Files.setLastModifiedTime(sub.toPath(), oldSub)
        Files.setLastModifiedTime(root.toPath(), oldRoot)
        assertEquals(207L, scanBrowserFolder(root, route, granted,
            priorDirectories = requireNotNull(first).directoryHints).exactBytes)
    }

    @Test fun localDirectoriesRunConcurrentlyButNeverBeyondTheWorkerLimit() = runBlocking {
        val root = tmp.newFolder("wide").canonicalFile
        repeat(12) { File(root, "child-$it").apply { mkdir() }.resolve("file").writeBytes(ByteArray(14)) }
        val active = AtomicInteger()
        val peak = AtomicInteger()
        val measured = withContext(Dispatchers.IO) {
            scanBrowserFolder(root, { dir ->
                if (dir != root) {
                    val now = active.incrementAndGet()
                    peak.updateAndGet { maxOf(it, now) }
                    try { delay(50) } finally { active.decrementAndGet() }
                }
                SizeReadRoute.LOCAL
            }, { _, _ -> error("unexpected grant") }, parallelism = 100)
        }
        assertEquals(168L, measured.exactBytes)
        assertTrue(peak.get() >= 2)
        assertTrue(peak.get() <= FOLDER_SCAN_WORKERS)
    }

    @Test fun grantedProviderCallsRemainSerializedWhileWorkerQueueProcessesSiblings() = runBlocking {
        val root = tmp.newFolder("scoped").canonicalFile
        val active = AtomicInteger()
        val peak = AtomicInteger()
        val result = scanBrowserFolder(root, { SizeReadRoute.SCOPED }, { dir, _ ->
            val now = active.incrementAndGet()
            peak.updateAndGet { maxOf(it, now) }
            try {
                delay(15)
                if (dir == root) (0 until 9).asSequence().map { FolderSizeChild(File(dir, "app-$it"), null) }
                else sequenceOf(FolderSizeChild(File(dir, "file"), 4))
            } finally { active.decrementAndGet() }
        })
        assertEquals(36L, result.exactBytes)
        assertEquals(1, peak.get())
    }

    @Test fun warmFrontierPrioritizesNewDirectoryWithoutSkippingKnownDirectory() = runBlocking {
        val root = tmp.newFolder("warm").canonicalFile
        val old = File(root, "old").apply { mkdir() }
        val fresh = File(root, "fresh").apply { mkdir() }
        File(old, "a").writeBytes(ByteArray(7))
        File(fresh, "b").writeBytes(ByteArray(9))
        val seen = mutableListOf<File>()
        val observation = scanBrowserFolder(root, { dir -> seen += dir; SizeReadRoute.LOCAL },
            { _, _ -> error("unexpected grant") }, priorDirectories = setOf(root.path, old.path), parallelism = 1)
        assertEquals(FolderMeasurement(16L), observation)
        assertEquals(listOf(root, fresh, old), seen)
    }
}
