package com.kerneldroid.karchiver.data.lowspace

import com.kerneldroid.karchiver.data.RustBridge
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest

class MoltSplitSevenZTest {
    @get:Rule val tmp = TemporaryFolder()
    private val password = "Molt-hidden-test-λ"

    private fun fixture(name: String): ByteArray =
        checkNotNull(javaClass.getResourceAsStream("/molt/$name")).use { it.readBytes() }

    private fun hiddenName(i: Int) = "item-${i.toString().padStart(2, '0')}.txt"
    private fun hiddenBytes(i: Int) = (0 until 64).flatMap { block ->
        MessageDigest.getInstance("SHA-256").digest("Molt hidden file $i:$block".toByteArray()).asIterable()
    }.toByteArray()
    private fun hiddenManifest() = (0..69).associate { hiddenName(it) to hiddenBytes(it) }

    private fun split(bytes: ByteArray, capacity: Int): List<File> {
        val root = tmp.newFolder()
        return (bytes.indices step capacity).mapIndexed { index, offset ->
            File(root, "protected.7z.${(index + 1).toString().padStart(3, '0')}").apply {
                writeBytes(bytes.copyOfRange(offset, minOf(bytes.size, offset + capacity)))
            }
        }
    }

    private fun assertFiles(dest: File, manifest: Map<String, ByteArray>) {
        val outputs = dest.walkTopDown().filter(File::isFile).map { it.relativeTo(dest).path }.toSet()
        assertEquals(manifest.keys, outputs)
        for ((name, data) in manifest) assertArrayEquals(name, data, File(dest, name).readBytes())
    }

    private fun identities(parts: List<File>) = parts.map(::directNamedIdentity)
    private fun original(parts: List<File>) = parts.map(File::readBytes)
    private fun assertSet(parts: List<File>, identity: List<DirectSourceIdentity>, bytes: List<ByteArray>) {
        assertEquals(identity, identities(parts))
        parts.forEachIndexed { i, part -> assertArrayEquals(part.name, bytes[i], part.readBytes()) }
    }

    @Test fun rawVolumesCanSplitTheStartHeaderAndNeverDeleteSourceParts() {
        assumeTrue(RustBridge.isLoaded())
        // A real stock 7z fixture split every 13 bytes: both the 32-byte
        // start header and final index span volume boundaries.
        val parts = split(fixture("mtime-filetime.7z"), 13)
        val source = parts.first()
        val before = original(parts)
        val ids = identities(parts)
        val dest = tmp.newFolder()
        val engine = LowSpaceZipEngine(tmp.newFolder())
        val wrongVolume = engine.run(parts[1], dest, true)
        assertEquals(LowSpaceFailure.MULTI_VOLUME, (wrongVolume as LowSpaceRunResult.Failed).failure)
        assertSet(parts, ids, before)
        val done = engine.run(source, dest, true)
        assertTrue(done.toString(), done is LowSpaceRunResult.Completed)
        assertFalse((done as LowSpaceRunResult.Completed).deletedEmptyZip)
        assertEquals(listOf(13L, 13L, 8L) + List(parts.size - 3) { 0L }, parts.map(File::length))
        assertEquals(ids, identities(parts))
        assertFiles(dest, listOf("future", "normal", "odd", "past").associate { "$it.txt" to "$it-proof".toByteArray() })
        assertEquals(LowSpaceFailure.EMPTY, engine.inspect(source, dest).failure)
    }

    @Test fun stockHiddenSolidRawVolumesMatchSingleArchiveAcrossCommittedPause() {
        assumeTrue(RustBridge.isLoaded())
        val parts = split(fixture("hidden-names.7z"), 4096)
        val source = parts.first()
        val before = original(parts)
        val ids = identities(parts)
        val dest = tmp.newFolder()
        val journal = tmp.newFolder()
        val engine = LowSpaceZipEngine(journal)
        val wrong = engine.run(source, dest, false, password = "wrong".toCharArray())
        assertEquals(LowSpaceFailure.WRONG_PASSWORD, (wrong as LowSpaceRunResult.Failed).failure)
        assertSet(parts, ids, before)
        assertTrue(dest.listFiles()!!.isEmpty())
        val plan = engine.inspect(source, dest, password = password.toCharArray())
        assertTrue(plan.toString(), plan.eligible)
        var pause = false
        val first = engine.run(source, dest, true, password = password.toCharArray(), onProgress = {
            if (it.phase == LowSpacePhase.SHRINKING) pause = true
        }, isCancelled = { pause })
        assertTrue(first.toString(), first is LowSpaceRunResult.Paused)
        assertEquals(ids, identities(parts))
        assertTrue(parts.any { it.length() == 0L })
        val remainder = parts.sumOf(File::length)
        assertTrue(remainder > 32 && remainder < before.sumOf { it.size.toLong() })
        assertFalse(before[0].copyOf(32).contentEquals(source.readBytes().copyOf(32)))
        val resumed = LowSpaceZipEngine(journal).resumePendingJob(
            expectedArchive = source, expectedDestination = dest, password = password.toCharArray()
        )
        assertTrue(resumed.toString(), resumed is LowSpaceRunResult.Completed)
        assertFalse((resumed as LowSpaceRunResult.Completed).deletedEmptyZip)
        assertEquals(ids, identities(parts))
        assertEquals(34L, parts.sumOf(File::length))
        assertTrue(parts.drop(1).all { it.length() == 0L })
        assertFiles(dest, hiddenManifest())
    }

    private data class CutSetup(
        val parts: List<File>, val originals: List<ByteArray>, val identities: List<DirectSourceIdentity>,
        val dest: File, val journal: File, val intent: CutIntent
    )

    /** A real encrypted-header archive with independent known plaintext.
     * Install exactly the already-verified output/trailer/source-vector
     * evidence normally written by the engine, then exercise crash windows
     * at actual byte/volume boundaries, without timing-dependent process kills. */
    private fun pendingCut(): CutSetup {
        val parts = split(fixture("hidden-names.7z"), 4096)
        val source = parts.first()
        val before = original(parts)
        val ids = identities(parts)
        val dest = tmp.newFolder()
        val journal = tmp.newFolder()
        val manifest = hiddenManifest()
        val pw = password.toByteArray()
        try {
            val intent = MoltSplitArchiveAccess.open(source, true).use { src ->
                val parsed = LowSpaceSevenZ.parse(src, LowSpaceLimits(), pw)
                assertEquals(70, parsed.entries.size)
                val remaining = 64
                val boundary = parsed.entries[remaining].memberStartOffset
                assertNotSame(parsed.entries[remaining - 1].sevenZ, parsed.entries[remaining].sevenZ)
                val trailer = LowSpaceSevenZ.trailer(parsed.entries.take(remaining), boundary, parsed.sevenZHeaderKdf, pw, {})
                val newSize = boundary + trailer.bytes.size
                assertTrue(newSize < src.length)
                val outputs = parsed.entries.drop(remaining).map { entry ->
                    val data = checkNotNull(manifest[entry.relativePath])
                    FileOutputStream(File(dest, entry.relativePath)).use { out -> out.write(data); out.fd.sync() }
                    CutOutput(entry.relativePath, false, data.size.toLong(), sha256Hex(data))
                }
                val oldBytes = LowSpaceZipFormat.readBytes(src, boundary, trailer.bytes.size)
                val suffix = LowSpaceZipFormat.readBytes(src, newSize, (src.length - newSize).toInt())
                CutIntent(
                    archivePath = source.absolutePath, destDir = dest.absolutePath, sourceId = src.identity,
                    deleteEmptyZip = false, boundary = boundary, oldSize = src.length, newSize = newSize,
                    oldFileSha = sha256Hex(oldBytes), newFileSha = sha256Hex(trailer.bytes), suffixSha = sha256Hex(suffix),
                    remainingEntries = remaining, filesDone = outputs.size, filesTotal = 70, reclaimedBytes = src.length - newSize,
                    patch = trailer.bytes, oldPatch = oldBytes, formatKind = LowSpaceFormatKind.SEVEN_Z, outputs = outputs,
                    prefix = trailer.prefix, oldPrefix = LowSpaceZipFormat.readBytes(src, 0, 32),
                    cumulativeOutputBytes = outputs.sumOf { it.length }, split = src.captureCut(src.length, newSize) {}
                )
            }
            LowSpaceZipJournal(journal).saveIntent(intent)
            return CutSetup(parts, before, ids, dest, journal, intent)
        } finally {
            pw.fill(0)
        }
    }

    @Test fun tornFirstVolumeHeaderAndPartialTailRetirementRecoverExactHiddenArchive() {
        assumeTrue(RustBridge.isLoaded())
        for (mode in listOf("torn-header", "trim-one")) {
            val setup = pendingCut()
            val first = setup.parts.first()
            val intent = setup.intent
            val cut = checkNotNull(intent.split)
            MoltSplitArchiveAccess.open(first, true, capacityOverride = cut.capacity).use { src ->
                src.writeFully(intent.boundary, intent.patch, 0, intent.patch.size)
                src.sync()
                if (mode == "torn-header") {
                    src.writeFully(0, intent.prefix, 0, 17)
                    src.sync()
                } else {
                    src.writeFully(0, intent.prefix, 0, intent.prefix.size)
                    src.sync()
                    var calls = 0
                    try {
                        src.truncateVerified(cut, intent.oldSize, intent.newSize) {
                            if (++calls == 2) throw IOException("physical interruption")
                        }
                        fail("Expected interruption between physical truncations")
                    } catch (e: IOException) {
                        assertEquals("physical interruption", e.message)
                    }
                    assertEquals(MoltSplitArchiveAccess.State.BETWEEN, src.state(cut, intent.oldSize, intent.newSize))
                }
            }
            val interrupted = original(setup.parts)
            val engine = LowSpaceZipEngine(setup.journal)
            val wrong = engine.resumePendingJob(expectedArchive = first, expectedDestination = setup.dest, password = "wrong".toCharArray())
            assertTrue(wrong.toString(), wrong is LowSpaceRunResult.Failed)
            assertSet(setup.parts, setup.identities, interrupted)
            if (mode == "trim-one") {
                val rollback = engine.rollbackPendingCut(first, setup.dest, password = password.toCharArray())
                assertTrue(rollback.toString(), rollback is LowSpaceRecoveryResult.Refused)
                assertSet(setup.parts, setup.identities, interrupted)
                val evidence = checkNotNull(intent.outputs).last()
                val out = File(setup.dest, evidence.relativePath)
                val verified = out.readBytes()
                out.delete()
                val missing = engine.resumePendingJob(expectedArchive = first, expectedDestination = setup.dest, password = password.toCharArray())
                assertTrue(missing.toString(), missing is LowSpaceRunResult.Failed)
                assertSet(setup.parts, setup.identities, interrupted)
                out.writeBytes(verified)
            }
            val done = engine.resumePendingJob(expectedArchive = first, expectedDestination = setup.dest, password = password.toCharArray())
            assertTrue("$mode $done", done is LowSpaceRunResult.Completed)
            assertFiles(setup.dest, hiddenManifest())
            assertEquals(setup.identities, identities(setup.parts))
            assertEquals(34L, setup.parts.sumOf(File::length))
            assertTrue(setup.parts.drop(1).all { it.length() == 0L })
        }
    }

    @Test fun reversibleTornPrefixCanRollbackEveryOriginalVolumeByteForByte() {
        assumeTrue(RustBridge.isLoaded())
        val setup = pendingCut()
        val intent = setup.intent
        val first = setup.parts.first()
        MoltSplitArchiveAccess.open(first, true).use { src ->
            src.writeFully(intent.boundary, intent.patch, 0, intent.patch.size)
            src.sync()
            src.writeFully(0, intent.prefix, 0, 19)
            src.sync()
        }
        val result = LowSpaceZipEngine(setup.journal).rollbackPendingCut(first, setup.dest, password = password.toCharArray())
        assertTrue(result.toString(), result is LowSpaceRecoveryResult.RolledBack)
        assertSet(setup.parts, setup.identities, setup.originals)
    }
}
