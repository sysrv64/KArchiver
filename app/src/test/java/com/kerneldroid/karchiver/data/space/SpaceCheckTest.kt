package com.kerneldroid.karchiver.data.space

import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.presentation.browser.displaySpaceAmount
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SpaceCheckTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var input: File
    private lateinit var out: File
    private lateinit var request: SpaceCheckRequest
    private val probe = TestSpaceProbe()
    private val block = 4096L

    @Before fun prepare() {
        input = File(tmp.root, "album.zip").ordinaryZip(
            "album/nested/note.txt" to "Hello",
            "album/" to "",
            "album/empty/" to "",
            "album/цвет.txt" to "a".repeat(4097),
            "album/zero" to ""
        )
        out = File(tmp.root, "album")
        request = SpaceCheckRequest(input, out, listOf(LocalVolume("internal", tmp.root)))
    }

    private suspend fun quote(req: SpaceCheckRequest = request): SpaceCheckResult.Estimate =
        inspectLocalArchive(req, probe) as SpaceCheckResult.Estimate

    private suspend fun unavailable(req: SpaceCheckRequest = request): SpaceCheckResult.Unavailable =
        inspectLocalArchive(req, probe) as SpaceCheckResult.Unavailable

    @Test fun exactDemandIncludesEmptyNodesImplicitParentsAndRootButNeverTheArchive() = runBlocking {
        val original = input.readBytes()
        val time = input.lastModified()
        val value = quote()
        // New root + album + nested + empty + three files, payload 1+2+0 blocks.
        assertEquals(10L * block + SPACE_FIXED_COST + SPACE_RESERVE, value.required)
        assertEquals(SPACE_RESERVE, value.reserve)
        assertEquals(0L, value.shortfall)
        assertEquals(128L * 1_048_576L, value.available)
        assertEquals(value.available, value.currentAvailable())
        assertFalse(out.exists())
        assertEquals(listOf(input.name), tmp.root.list()!!.toList())
        assertArrayEquals(original, input.readBytes())
        assertEquals(time, input.lastModified())
    }

    @Test fun storedEmptyFileIsRealButEmptyZipIsNotAZeroCostQuote() = runBlocking {
        input.ordinaryZip("zero.dat" to "", store = true)
        assertEquals(2 * block + SPACE_RESERVE + SPACE_FIXED_COST, quote().required)
        input.ordinaryZip()
        unavailable()
        Unit
    }

    @Test fun existingEmptyTargetDoesNotPayForCreatingItAndRemainsEmpty() = runBlocking {
        assertTrue(out.mkdir())
        val value = quote()
        assertEquals(9L * block + SPACE_FIXED_COST + SPACE_RESERVE, value.required)
        assertTrue(out.list()!!.isEmpty())
    }

    @Test fun knownShortfallIncludesReserveAndRoundingPerFile() = runBlocking {
        probe.onBudget = { SpaceBudget(SPACE_FIXED_COST + 10 * block, block) }
        val value = quote()
        assertEquals(SPACE_RESERVE, value.shortfall)
        probe.onBudget = { SpaceBudget(0L, block) }
        assertEquals(0L, value.currentAvailable())
        probe.onBudget = { SpaceBudget(100L, block * 2) }
        assertNull(value.currentAvailable())
    }

    @Test fun staleSourceOrTargetAfterQuoteHidesTheNumbers() = runBlocking {
        val checked = quote()
        out.mkdir()
        assertNull(checked.currentAvailable())
        val second = quote()
        File(out, "existing.txt").writeText("keep")
        assertNull(second.currentAvailable())
        assertEquals(SpaceCheckResult.Reason.TARGET, unavailable().reason)
        val third = quote(request.copy(destination = File(tmp.root, "third")))
        input.ordinaryZip("changed" to "foo", store = true)
        assertNull(third.currentAvailable())
    }

    @Test fun racingFolderCreationRejectsOldResultAndKeepsTheNewContents() = runBlocking {
        probe.onRead = {
            out.mkdir()
            File(out, "from another operation").writeText("mine")
            ordinaryDirectoryJson(it)
        }
        unavailable()
        assertEquals("mine", File(out, "from another operation").readText())
    }

    @Test fun replacedSourceDuringListingCannotPublishTheOldQuote() = runBlocking {
        probe.onRead = {
            val old = ordinaryDirectoryJson(it)
            it.ordinaryZip("different.txt" to "second source")
            old
        }
        assertEquals(SpaceCheckResult.Reason.STALE, unavailable().reason)
        assertFalse(out.exists())
    }

    @Test fun unknownVolumeOrBudgetNeverBecomesZero() = runBlocking {
        unavailable(request.copy(volumes = emptyList()))
        unavailable(request.copy(volumes = listOf(LocalVolume("", tmp.root))))
        probe.onMounted = { false }
        unavailable()
        assertEquals(0, probe.readCalls)
        probe.onMounted = { true }
        probe.onBudget = { SpaceBudget(-1, block) }
        unavailable()
        probe.onBudget = { SpaceBudget(0, 0) }
        unavailable()
        probe.onBudget = { SpaceBudget(1, Long.MAX_VALUE) }
        unavailable()
        Unit
    }

    @Test fun movingBetweenVolumesUsesOnlyTheSelectedBudget() = runBlocking {
        val second = tmp.newFolder("external")
        val next = request.copy(destination = File(second, "output"),
            volumes = request.volumes + LocalVolume("external", second))
        var device = 43L
        probe.onVolume = { if (it.toPath().startsWith(second.toPath())) device else 12L }
        val value = quote(next)
        device = 44L
        assertNull(value.currentAvailable())
        unavailable(next.copy(providerVolumes = setOf("external")))
        assertEquals(1, probe.readCalls)
    }

    @Test fun automationAndUnprovenModesNeverStartANativeRead() = runBlocking {
        val cases = listOf(
            request.copy(enabled = false), request.copy(filtered = true), request.copy(hasPassword = true),
            request.copy(deleteAfter = true), request.copy(relaxedLimits = true), request.copy(elevated = true),
            request.copy(activeWork = true), request.copy(providerVolumes = setOf("internal")),
            request.copy(excludedRoots = listOf(tmp.root)), request.copy(archive = File(tmp.root, "note.gz")),
            request.copy(destination = tmp.root), request.copy(destination = input),
            request.copy(destination = File(tmp.root, "missing/child"))
        )
        for (case in cases) unavailable(case)
        assertEquals(0, probe.readCalls)
        assertFalse(out.exists())
    }

    @Test fun splitOrAmbiguousSiblingNamesAreUnsupported() = runBlocking {
        for (name in listOf("album.z01", "album.Z10", "album.zip.001", "ALBUM.ZIP")) {
            val note = tmp.newFile(name)
            unavailable()
            check(note.delete())
        }
        assertEquals(0, probe.readCalls)
    }

    @Test fun existingNamesAndAliasesAtTheDestinationAreNotFreeSpace() = runBlocking {
        tmp.newFolder("ALBUM")
        unavailable()
        val dir = tmp.newFolder("real")
        val alias = File(tmp.root, "alias")
        Files.createSymbolicLink(alias.toPath(), dir.toPath())
        unavailable(request.copy(destination = File(alias, "out")))
        assertEquals(0, probe.readCalls)
        assertTrue(dir.list()!!.isEmpty())
    }

    @Test fun ambiguousZipNamesNeverReachTheNativePreview() = runBlocking {
        input.ordinaryZip("Folder/First" to "one", "folder/Second" to "two")
        unavailable()
        input.ordinaryZip("plain" to "one", "plain/inside" to "two")
        unavailable()
        input.ordinaryZip("a" to "one", "A" to "two")
        unavailable()
        assertEquals(0, probe.readCalls)
    }

    @Test fun unsupportedLayoutsDoNotFallBackToExtensionOrCopy() = runBlocking {
        input.writeText("not a zip")
        unavailable()
        input.ordinaryZip("file.txt" to "plain", archiveComment = "outside pilot")
        unavailable()
        assertFalse(out.exists())
        assertEquals(0, probe.readCalls)
    }

    @Test fun untrustedSizesAndMissingNativeFlagsNeverBecomeZero() {
        fun verify(size: String) {
            val json = """{"encrypted":false, "entries":[{"name":"a","isDir":false,"encrypted":false,"size":$size}]}"""
            verifyNativeListing(json, listOf(ZipSpaceRecord("a", 0, false)))
        }
        for (s in listOf("null", "-1", "3", "0.0", "1.5", "false", "\"0\"", "18446744073709551615", "9223372036854775808")) {
            assertThrows(Exception::class.java) { verify(s) }
        }
        verify("0")
        for (body in listOf("{}", """{"encrypted":false}""", """{"encrypted":false,"entries":[]}""",
            """{"encrypted":true,"entries":[{"name":"a","size":0,"encrypted":false,"isDir":false}]}""",
            """{"encrypted":false,"entries":[{"name":"a","size":0,"isDir":false}]}""",
            """{"encrypted":false,"entries":[{"name":"a","encrypted":false,"isDir":false}]}""",
            """{"encrypted":false,"entries":[{"name":"a","size":0,"encrypted":true,"isDir":false}]}""",
            """{"encrypted":false,"entries":[{"name":"a","size":0,"encrypted":false,"isDir":"false"}]}""")) {
            assertThrows(Exception::class.java) { verifyNativeListing(body, listOf(ZipSpaceRecord("a", 0, false))) }
        }
    }

    @Test fun unavailableNativeEngineOrPartialReadReturnsNoNumber() = runBlocking {
        probe.onRead = { throw UnsatisfiedLinkError("test") }
        unavailable()
        probe.onRead = { throw IOException("unavailable") }
        unavailable()
        probe.onRead = { """{"encrypted":false,"entries":[]}""" }
        unavailable()
        assertFalse(out.exists())
    }

    @Test fun cancellationIsNotSwallowedOrReplacedByALateQuote() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val resume = CountDownLatch(1)
        var received = false
        probe.onRead = {
            started.complete(Unit)
            check(resume.await(5, TimeUnit.SECONDS))
            ordinaryDirectoryJson(it)
        }
        val pending = launch {
            inspectLocalArchive(request, probe)
            received = true
        }
        withTimeout(5_000) { started.await() }
        pending.cancel()
        resume.countDown()
        pending.join()
        assertTrue(pending.isCancelled)
        assertFalse(received)
        assertFalse(out.exists())
        var checks = 0
        assertThrows(CancellationException::class.java) {
            verifiedZipRecords(input, input.length()) { if (++checks == 3) throw CancellationException() }
        }
        Unit
    }

    @Test fun boundedTreeNeverAllocatesBeyondNodeLimit() {
        val many = (1..20_000).map { ZipSpaceRecord("$it/1/2/3/4/5/file", 0, false) }
        assertThrows(IllegalArgumentException::class.java) { bridgeNodes(many, out, true) }
        assertThrows(IllegalArgumentException::class.java) { bridgeNodes(listOf(ZipSpaceRecord("file", Long.MAX_VALUE, false)), out, false) }
        assertThrows(IllegalArgumentException::class.java) { bridgeNodes(listOf(ZipSpaceRecord("dir/", 1, true)), out, false) }
    }

    @Test fun reservedLabelsAndGeneratedAliasesAreNotProvenFreshTargets() = runBlocking {
        for (name in listOf("aux.txt", "NUL", "Lpt¹.log", "COM2", "PHOTO~1.JPG", "photo.", " photo")) {
            assertFalse(name, portableOutputLeaf(name))
            unavailable(request.copy(destination = File(tmp.root, name)))
        }
        assertEquals(0, probe.readCalls)
        assertTrue(portableOutputLeaf("Album 2026.txt"))
    }

    @Test fun aFolderCreatedDuringTheBudgetReadInvalidatesTheSnapshot() = runBlocking {
        probe.onBudget = { out.mkdir(); SpaceBudget(80_000_000L, block) }
        assertEquals(SpaceCheckResult.Reason.STALE, unavailable().reason)
    }

    @Test fun aTargetCreatedDuringAnAvailabilityRefreshWithdrawsTheQuote() = runBlocking {
        val checked = quote()
        probe.onBudget = { out.mkdir(); SpaceBudget(80_000_000L, block) }
        assertNull(checked.currentAvailable())
        assertTrue(out.isDirectory)
    }

    @Test fun plainAndSpecialAttributesAreDistinguishedBeforeUsingTheNativePreview() {
        requireOrdinaryType(3, 0x81a40000L, false)
        requireOrdinaryType(3, 0x41ed0000L, true)
        requireOrdinaryType(0, 0x20L, false)
        for (value in listOf(0xa0000000L, 0x10000000L, 0x40000000L, 8L)) {
            assertThrows(IllegalArgumentException::class.java) { requireOrdinaryType(3, value, false) }
        }
    }

    @Test fun roundingNeverDisplaysMoreAvailableOrLessRequired() {
        assertEquals("1.01" to R.string.bridge_mib, displaySpaceAmount(1_048_577L, true, Locale.US))
        assertEquals("1" to R.string.bridge_mib, displaySpaceAmount(1_048_577L, false, Locale.US))
        assertEquals("1,01" to R.string.bridge_kib, displaySpaceAmount(1025, true, Locale.forLanguageTag("ru")))
        assertEquals("1" to R.string.bridge_bytes, displaySpaceAmount(1, true, Locale.US))
        assertEquals("0" to R.string.bridge_bytes, displaySpaceAmount(0, false, Locale.US))
        assertEquals(R.string.bridge_tib, displaySpaceAmount(Long.MAX_VALUE, true, Locale.US).second)
    }

    @Test fun spaceCheckRequestAllowsOrdinaryStorageWhenGlobalElevationEnabled() {
        val primary = com.kerneldroid.karchiver.data.storage.AppVolume(
            id = "primary",
            label = "Internal",
            root = File("/storage/emulated/0"),
            isRemovable = false,
            isPrimary = true,
            kind = com.kerneldroid.karchiver.data.storage.VolumeKind.INTERNAL
        )
        val ordinary = com.kerneldroid.karchiver.presentation.browser.buildSpaceCheckRequest(
            archive = File("/storage/emulated/0/Download/KArchiver-release (1).zip"),
            destination = File("/storage/emulated/0/Download/KArchiver-release (1)"),
            volumes = listOf(primary),
            forcedSaf = emptySet(),
            excludedRoots = emptyList(),
            elevationMode = "nightzuku",
            activeTaskCount = 0
        )
        assertFalse(ordinary.elevated)
        assertTrue(ordinary.providerVolumes.isEmpty())
        assertTrue(ordinary.eligible())

        val androidData = com.kerneldroid.karchiver.presentation.browser.buildSpaceCheckRequest(
            archive = File("/storage/emulated/0/Android/data/com.example/files/a.zip"),
            destination = File("/storage/emulated/0/Download/out"),
            volumes = listOf(primary),
            forcedSaf = emptySet(),
            excludedRoots = emptyList(),
            elevationMode = "nightzuku",
            activeTaskCount = 0
        )
        assertTrue(androidData.elevated)
        assertFalse(androidData.eligible())

        val forced = com.kerneldroid.karchiver.presentation.browser.buildSpaceCheckRequest(
            archive = File("/storage/emulated/0/Download/a.zip"),
            destination = File("/storage/emulated/0/Download/a"),
            volumes = listOf(primary),
            forcedSaf = setOf("primary"),
            excludedRoots = emptyList(),
            elevationMode = "off",
            activeTaskCount = 0
        )
        assertEquals(setOf("primary"), forced.providerVolumes)
    }
}
