package com.kerneldroid.karchiver.data.space

import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.presentation.browser.displaySpaceAmount
import com.kerneldroid.karchiver.presentation.browser.needsExactSpaceAmounts
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Regression checks for read-only Bridge. Every ZIP and destination is a test fixture. */
class BridgeStabilityTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var root: File
    private lateinit var from: File
    private lateinit var to: File
    private lateinit var zip: File
    private lateinit var request: SpaceCheckRequest
    private val probe = TestSpaceProbe()

    @Before fun prepare() {
        root = tmp.newFolder("volume").canonicalFile
        from = File(root, "incoming").apply { check(mkdir()) }
        to = File(root, "outgoing").apply { check(mkdir()) }
        zip = File(from, "album.zip").ordinaryZip("cover" to "art")
        request = SpaceCheckRequest(zip, File(to, "album"), listOf(LocalVolume("primary", root)))
    }

    private fun stampProbe(change: (File, SpaceStamp) -> SpaceStamp) = object : SpaceProbe by probe {
        override fun stamp(path: File) = probe.stamp(path)?.let { change(path, it) }
    }

    @Test fun archiveParentWithUnknownIdentityCannotValidateCompanions() = runBlocking {
        val noIdentity = stampProbe { path, s -> if (path == from) s.copy(inode = 0L) else s }
        assertTrue(inspectLocalArchive(request, noIdentity) is SpaceCheckResult.Unavailable)
        assertEquals(0, probe.readCalls)
    }

    @Test fun changedMountRootWithdrawsQuoteEvenWhenDeviceNumberIsReused() = runBlocking {
        var generation = 100L
        val changing = stampProbe { path, s -> if (path == root) s.copy(inode = generation) else s }
        val first = inspectLocalArchive(request, changing) as SpaceCheckResult.Estimate
        generation++
        assertNull(first.currentAvailable())
        assertFalse(request.destination.exists())
    }

    @Test fun remountedSourceDuringReadInvalidatesACrossVolumeQuote() = runBlocking {
        val sd = tmp.newFolder("sd").canonicalFile
        val cross = request.copy(destination = File(sd, "target"),
            volumes = request.volumes + LocalVolume("sd", sd))
        var sourceGeneration = 100L
        val changing = stampProbe { path, s ->
            when {
                path == root -> s.copy(inode = sourceGeneration)
                path.toPath().startsWith(sd.toPath()) -> s.copy(device = 81L)
                else -> s
            }
        }
        probe.onRead = { sourceGeneration++; ordinaryDirectoryJson(it) }
        assertEquals(SpaceCheckResult.Unavailable(SpaceCheckResult.Reason.STALE),
            inspectLocalArchive(cross, changing))
        assertFalse(cross.destination.exists())
    }

    @Test fun unrelatedChangesToVolumeRootDoNotExpireAValidQuote() = runBlocking {
        var rootTick = 11L
        val changing = stampProbe { path, s -> if (path == root) s.copy(modifiedSeconds = rootTick) else s }
        val first = inspectLocalArchive(request, changing) as SpaceCheckResult.Estimate
        rootTick++
        assertEquals(first.available, first.currentAvailable())
    }

    @Test fun ambiguousLabelsInARealArchiveDoNotReachTheBackend() = runBlocking {
        val aliases = listOf(
            "Straße" to "STRAẞE", "İ" to "i", "İ" to "i\u0307", "straße" to "STRASSE",
            "Σ" to "ς", "Ｋ" to "K"
        )
        for ((a, b) in aliases) {
            zip.ordinaryZip("$a/one" to "one", "$b/two" to "two")
            assertTrue("cannot assume separate folders: $a / $b",
                inspectLocalArchive(request, probe) is SpaceCheckResult.Unavailable)
        }
        assertEquals(0, probe.readCalls)
        assertFalse(request.destination.exists())
    }

    @Test fun candidateFolderCannotAliasAnExistingCaseVariant() = runBlocking {
        val original = File(to, "Straße").apply { check(mkdir()) }
        val keep = File(original, "keep.txt").apply { writeText("original") }
        val same = request.copy(destination = File(to, "STRAẞE"))
        assertEquals(SpaceCheckResult.Unavailable(SpaceCheckResult.Reason.TARGET),
            inspectLocalArchive(same, probe))
        assertEquals("original", keep.readText())
        assertEquals(0, probe.readCalls)
    }

    @Test fun cancelledNativeCheckCannotOverlapTheNextListing() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val second = CompletableDeferred<Unit>()
        val reads = AtomicInteger()
        probe.onRead = {
            if (reads.incrementAndGet() == 1) {
                entered.complete(Unit)
                check(release.await(5, TimeUnit.SECONDS))
            } else second.complete(Unit)
            ordinaryDirectoryJson(it)
        }
        val old = launch { inspectLocalArchive(request, probe) }
        withTimeout(4_000) { entered.await() }
        old.cancel()
        val fresh = async { inspectLocalArchive(request, probe) }
        val overlap = try { withTimeoutOrNull(250) { second.await(); true } } finally { release.countDown() }
        old.cancelAndJoin()
        assertTrue(withTimeout(4_000) { fresh.await() } is SpaceCheckResult.Estimate)
        assertNull("previous native call was still inside the backend", overlap)
        assertEquals(2, reads.get())
        assertFalse(request.destination.exists())
    }

    @Test fun eachNodeRoundedOnceAtMultipleBlockSizesAndBudgetEdges() = runBlocking {
        for (block in listOf(512L, 4096L, 16_384L, 65_536L)) {
            val sizes = listOf(0, 1, block.toInt() - 1, block.toInt(), block.toInt() + 1)
            zip.ordinaryZip(*sizes.mapIndexed { n, size -> "folder/file$n" to "x".repeat(size) }.toTypedArray(),
                store = true)
            val original = zip.readBytes()
            // Five data blocks and seven metadata blocks: root + folder + five files.
            val expected = 65L * 1_048_576L + 12L * block
            for (available in listOf(0L, expected - 1, expected, expected + 1, Long.MAX_VALUE)) {
                probe.onBudget = { SpaceBudget(available, block) }
                val actual = inspectLocalArchive(request, probe) as SpaceCheckResult.Estimate
                assertEquals(expected, actual.required)
                assertEquals((expected - available).coerceAtLeast(0), actual.shortfall)
                assertEquals(available, actual.currentAvailable())
            }
            assertArrayEquals(original, zip.readBytes())
            assertFalse(request.destination.exists())
        }
    }

    @Test fun repeatedRefreshIsNotAnotherNativeScanAndNeverCreatesTheTarget() = runBlocking {
        val original = zip.readBytes()
        val value = inspectLocalArchive(request, probe) as SpaceCheckResult.Estimate
        repeat(64) { i ->
            val bytes = if (i % 2 == 0) 0L else value.required + i
            probe.onBudget = { SpaceBudget(bytes, 4096L) }
            assertEquals(bytes, value.currentAvailable())
        }
        assertEquals(1, probe.readCalls)
        assertFalse(request.destination.exists())
        assertArrayEquals(original, zip.readBytes())
    }

    @Test fun exactFitAndSmallHeadroomNeverDisplayAnApparentShortage() {
        val need = 65L * 1_048_576 + 10 * 4096
        assertEquals("65.04", displaySpaceAmount(need, true, Locale.US).first)
        assertEquals("65.03", displaySpaceAmount(need, false, Locale.US).first)
        for (available in listOf(need, need + 1)) {
            assertTrue(needsExactSpaceAmounts(need, available))
            assertEquals("68,198,400" to R.string.bridge_bytes,
                displaySpaceAmount(need, true, Locale.US, exact = true))
        }
        assertFalse(needsExactSpaceAmounts(need, need - 1L))
        assertFalse(needsExactSpaceAmounts(need, need + 4096L))
        assertFalse(needsExactSpaceAmounts(64L * 1_048_576, 64L * 1_048_576))
        assertTrue(needsExactSpaceAmounts(Long.MAX_VALUE, Long.MAX_VALUE))
    }
}
