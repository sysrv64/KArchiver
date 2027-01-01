package com.kerneldroid.karchiver.data.lowspace

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile

class MoltClassicSpannedDirectoryTest {
    @get:Rule val temp = TemporaryFolder()

    private data class Profile(val resource: String, val smallFiles: Int, val padding: Int, val zip64: Boolean)
    private val ordinary = Profile("classic-spanned-infozip-fixture.zip", 900, 5000, false)
    private val wide = Profile("classic-spanned-zip64-fixture.zip", 760, 500, true)

    private fun fixture(profile: Profile) = MoltClassicZipTest.fixture(temp.newFolder(), profile.resource)
    private fun payload(name: String, profile: Profile): ByteArray =
        if (name == "padding.bin") ByteArray(profile.padding) { (it * 17).toByte() }
        else byteArrayOf(name.removePrefix("e").toInt().toByte())

    private fun expectedName(i: Int) = "e${i.toString().padStart(4, '0')}"

    private fun verifyAll(destination: File, profile: Profile) {
        assertArrayEquals(payload("padding.bin", profile), File(destination, "padding.bin").readBytes())
        repeat(profile.smallFiles) { i ->
            val name = expectedName(i)
            assertArrayEquals(name, payload(name, profile), File(destination, name).readBytes())
        }
        assertEquals(profile.smallFiles + 1, destination.walkTopDown().count(File::isFile))
    }

    @Test fun stockInfoZipDistributedCentralDirectoryBecomesCanonicalWhollyFinalRemainder() {
        for (profile in listOf(ordinary, wide)) {
            val final = fixture(profile)
            val original = MoltClassicZipTest.lengths(final)
            val identity = MoltClassicZipAccess.namedIdentity(final).toString()
            val dest = temp.newFolder()
            val journal = temp.newFolder()
            MoltClassicZipAccess.open(final, false).use {
                assertTrue(it.hasSpannedDirectory)
                val parsed = LowSpaceZipFormat.parse(it)
                assertEquals(profile.smallFiles + 1, parsed.physicalEntries.size)
                assertEquals(profile.zip64, parsed.usesZip64)
            }
            val engine = LowSpaceZipEngine(journal, expectedDirectIdentity = identity)
            val plan = engine.inspect(final, dest)
            assertTrue(plan.toString(), plan.eligible)
            assertEquals(profile.smallFiles + 1, plan.fileCount)
            var pause = false
            val first = engine.run(final, dest, onProgress = { if (it.phase == LowSpacePhase.SHRINKING) pause = true },
                isCancelled = { pause })
            assertTrue(first.toString(), first is LowSpaceRunResult.Paused)
            assertEquals(64, (first as LowSpaceRunResult.Paused).filesDone)
            val after = MoltClassicZipTest.lengths(final)
            assertTrue(after.sum() < original.sum())
            assertTrue(after.zip(original).all { (a,b) -> a <= b })
            assertEquals(identity, MoltClassicZipAccess.namedIdentity(final).toString())
            MoltClassicZipAccess.open(final, false).use {
                assertFalse(it.hasSpannedDirectory)
                val parsed = LowSpaceZipFormat.parse(it)
                assertEquals(profile.smallFiles + 1 - 64, parsed.physicalEntries.size)
                assertEquals(profile.zip64, parsed.usesZip64)
            }
            val done = engine.resumePendingJob(expectedArchive = final, expectedDestination = dest)
            assertTrue(done.toString(), done is LowSpaceRunResult.Completed)
            assertEquals(profile.smallFiles + 1, (done as LowSpaceRunResult.Completed).filesExtracted)
            verifyAll(dest, profile)
            assertEquals(listOf(4L, 22L), MoltClassicZipTest.lengths(final))
        }
    }

    private fun prepare(final: File, destination: File, journal: File, profile: Profile): CutIntent =
        MoltClassicZipAccess.open(final, true).use { source ->
            val parsed = LowSpaceZipFormat.parse(source)
            assertTrue(source.hasSpannedDirectory)
            val retain = parsed.physicalEntries.size - 64
            val boundary = parsed.physicalEntries[retain].localOffset
            val replacement = parsed.buildTrailer(retain)
            val before = LowSpaceZipFormat.readBytes(source, boundary, replacement.size)
            val newSize = boundary + replacement.size
            val suffix = LowSpaceZipFormat.readBytes(source, newSize, (source.length - newSize).toInt())
            val outputs = parsed.physicalEntries.drop(retain).map {
                val data = payload(it.relativePath, profile)
                assertEquals(it.uncompressedSize, data.size.toLong())
                File(destination, it.relativePath).outputStream().use { f -> f.write(data); f.fd.sync() }
                CutOutput(it.relativePath, false, data.size.toLong(), sha256Hex(data))
            }
            assertTrue(source.canPlace(boundary, replacement.size))
            val proof = source.captureCut(boundary, source.length, HeapCutWindow(replacement)) {}
            val intent = CutIntent(
                archivePath = final.path, destDir = destination.canonicalPath, sourceId = source.identity,
                deleteEmptyZip = false, boundary = boundary, oldSize = source.length, newSize = newSize,
                oldFileSha = sha256Hex(before), newFileSha = sha256Hex(replacement), suffixSha = sha256Hex(suffix),
                remainingEntries = retain, filesDone = outputs.size, filesTotal = parsed.physicalEntries.size,
                reclaimedBytes = source.length - newSize, patch = replacement, oldPatch = before,
                outputs = outputs, cumulativeOutputBytes = outputs.sumOf { it.length }, classic = proof
            )
            LowSpaceZipJournal(journal).saveIntent(intent)
            intent
        }

    @Test fun tornFinalDirectoryRestoresExactOriginalSpannedCentralRecords() {
        for (profile in listOf(ordinary, wide)) {
            val final = fixture(profile)
            val original = MoltClassicZipTest.bytes(final)
            val dest = temp.newFolder()
            val journal = temp.newFolder()
            val intent = prepare(final, dest, journal, profile)
            val cut = checkNotNull(intent.classic)
            RandomAccessFile(final, "rw").use {
                it.seek(cut.finalOffset)
                it.write(cut.replacement, 0, cut.replacement.size / 2)
                it.fd.sync()
            }
            val engine = LowSpaceZipEngine(journal)
            assertTrue(engine.discardPendingJob(final) is LowSpaceDiscardResult.Refused)
            assertEquals(LowSpaceRecoveryResult.RolledBack, engine.rollbackPendingCut(final, dest))
            MoltClassicZipTest.verifyUnchanged(original, final)
            MoltClassicZipAccess.open(final, false).use {
                assertTrue(it.hasSpannedDirectory)
                assertEquals(profile.smallFiles + 1, LowSpaceZipFormat.parse(it).physicalEntries.size)
            }
        }
    }

    @Test fun physicallyRetiredFinalTailResumesWithoutDependingOnOldDistributedDirectory() {
        for (profile in listOf(ordinary, wide)) {
            val final = fixture(profile)
            val dest = temp.newFolder()
            val journal = temp.newFolder()
            val intent = prepare(final, dest, journal, profile)
            MoltClassicZipTest.tear(final, intent, afterParts = 1)
            val engine = LowSpaceZipEngine(journal)
            val checkpoint = MoltClassicZipTest.bytes(final)
            assertTrue(engine.rollbackPendingCut(final, dest) is LowSpaceRecoveryResult.Refused)
            MoltClassicZipTest.verifyUnchanged(checkpoint, final)
            val expected = checkNotNull(intent.classic).parts.map { it.newLength }
            val recovered = engine.resumePendingJob(expectedArchive = final, expectedDestination = dest,
                isCancelled = { MoltClassicZipTest.lengths(final) == expected })
            assertTrue(recovered.toString(), recovered is LowSpaceRunResult.Paused)
            assertEquals(expected, MoltClassicZipTest.lengths(final))
            MoltClassicZipAccess.open(final, false).use {
                assertFalse(it.hasSpannedDirectory)
                assertEquals(profile.smallFiles + 1 - 64, LowSpaceZipFormat.parse(it).physicalEntries.size)
            }
        }
    }

    @Test fun tinyFinalVolumeRequiresTheWholeFirstGroupBeforeAnyReclaim() {
        val profile = Profile("classic-spanned-no-fit-fixture.zip", 900, 6000, false)
        val final = fixture(profile)
        val original = MoltClassicZipTest.bytes(final)
        val destination = temp.newFolder()
        val journal = temp.newFolder()
        val identity = MoltClassicZipAccess.namedIdentity(final).toString()
        val engine = LowSpaceZipEngine(journal, expectedDirectIdentity = identity)
        val plan = engine.inspect(final, destination)
        assertTrue(plan.toString(), plan.eligible)
        assertTrue(plan.lowSpaceRequiredBytes >= 16L * 1024 * 1024 + 890L * 4096)
        engine.availableSpaceCeiling = 17L * 1024 * 1024
        val result = engine.run(final, destination)
        assertTrue(result.toString(), result is LowSpaceRunResult.Failed)
        assertEquals(LowSpaceFailure.INSUFFICIENT_SPACE, (result as LowSpaceRunResult.Failed).failure)
        assertTrue(destination.listFiles()!!.isEmpty())
        MoltClassicZipTest.verifyUnchanged(original, final)
        assertEquals(LowSpacePendingStatus.None, engine.pendingJobStatus())

        engine.availableSpaceCeiling = null
        var pause = false
        val first = engine.run(final, destination,
            onProgress = { if (it.phase == LowSpacePhase.SHRINKING) pause = true },
            isCancelled = { pause })
        assertTrue(first.toString(), first is LowSpaceRunResult.Paused)
        assertTrue((first as LowSpaceRunResult.Paused).filesDone in 890..900)
        val lengths = MoltClassicZipTest.lengths(final)
        assertTrue(lengths.zip(original).all { (length, bytes) -> length <= bytes.size })
        val resumed = LowSpaceZipEngine(journal).resumePendingJob(expectedArchive = final, expectedDestination = destination)
        assertTrue(resumed.toString(), resumed is LowSpaceRunResult.Completed)
        verifyAll(destination, profile)
        assertEquals(listOf(4L, 0L, 22L), MoltClassicZipTest.lengths(final))
    }
}
