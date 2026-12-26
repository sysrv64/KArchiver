package com.kerneldroid.karchiver.data.lowspace

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.nio.file.StandardCopyOption
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import java.util.zip.ZipEntry

class MoltSplitZipTest {
    @get:Rule val tmp = TemporaryFolder()

    private val capacity = 8192L
    private fun name(index: Int) = "entry-${index.toString().padStart(2, '0')}.dat"
    private fun expected(index: Int) = ByteArray(1001 + index) { (index * 31 + it * 17).toByte() }
    private fun newFixture(): File {
        val dir = tmp.newFolder()
        ZipInputStream(requireNotNull(javaClass.getResourceAsStream("/molt/raw-split-zip-7z-fixture.zip"))).use { outer ->
            while (true) {
                val entry = outer.nextEntry ?: break
                require(entry.name.matches(Regex("stock\\.zip\\.[0-9]{3}")))
                File(dir, entry.name).outputStream().use { outer.copyTo(it) }
            }
        }
        return File(dir, "stock.zip.001").canonicalFile
    }

    private fun parts(first: File) = MoltSplitArchiveAccess.discover(first)
    private fun sizes(first: File) = parts(first).map(File::length)
    private fun allBytes(first: File) = parts(first).map(File::readBytes)
    private fun verifyAll(dest: File) {
        for (i in 0 until 72) assertArrayEquals(name(i), expected(i), File(dest, name(i)).readBytes())
        assertEquals(72, dest.walkTopDown().count(File::isFile))
    }
    private fun unchanged(expected: List<ByteArray>, parts: List<File>) {
        assertEquals(expected.size, parts.size)
        expected.zip(parts).forEach { (bytes, file) -> assertArrayEquals(file.name, bytes, file.readBytes()) }
    }

    @Test fun actual7ZipRawVolumesShrinkAcrossMembersWithoutUnlinkingAndResume() {
        val first = newFixture()
        val originalId = MoltSplitArchiveAccess.namedIdentity(first).toString()
        val originalSizes = sizes(first)
        val dest = tmp.newFolder()
        val journal = tmp.newFolder()
        var engine = LowSpaceZipEngine(journal, expectedDirectIdentity = originalId)
        val plan = engine.inspect(first, dest)
        assertTrue(plan.toString(), plan.eligible)
        assertEquals(72, plan.fileCount)
        assertEquals(originalSizes.sum(), plan.archiveSizeBytes)
        var pause = false
        val result = engine.run(first, dest, deleteEmptyZip = true, onProgress = {
            if (it.phase == LowSpacePhase.SHRINKING) pause = true
        }, isCancelled = { pause })
        assertTrue(result.toString(), result is LowSpaceRunResult.Paused)
        assertEquals(originalId, MoltSplitArchiveAccess.namedIdentity(first).toString())
        assertTrue("A whole trailing volume should have been reclaimed", sizes(first).drop(1).any { it == 0L })
        assertTrue(sizes(first).sum() < originalSizes.sum())
        val remaining = engine.inspect(first, dest)
        assertTrue(remaining.toString(), remaining.eligible)
        assertEquals(8, remaining.fileCount)
        for (i in 0 until 8) assertFalse(File(dest, name(i)).exists())
        for (i in 8 until 72) assertArrayEquals(expected(i), File(dest, name(i)).readBytes())

        // Re-open the same named and pinned vector after the first batch.
        // The committed WAL retains its original capacity even if the first
        // physical volume itself later becomes shorter.
        engine = LowSpaceZipEngine(journal, expectedDirectIdentity = originalId)
        val pending = (engine.pendingJobStatus() as LowSpacePendingStatus.Pending).job
        val completed = engine.resumePendingJob(expectedArchive = first, expectedDestination = dest,
            expectedGeneration = pending.journalGeneration)
        assertTrue(completed.toString(), completed is LowSpaceRunResult.Completed)
        assertFalse((completed as LowSpaceRunResult.Completed).deletedEmptyZip)
        assertEquals(72, completed.filesExtracted)
        verifyAll(dest)
        assertEquals(originalId, MoltSplitArchiveAccess.namedIdentity(first).toString())
        assertEquals(listOf(22L) + List(originalSizes.size - 1) { 0L }, sizes(first))
        assertEquals(LowSpaceFailure.EMPTY, engine.inspect(first, dest).failure)
        assertEquals(LowSpacePendingStatus.None, engine.pendingJobStatus())
    }

    private data class Cut(
        val source: File, val dest: File, val journal: File,
        val original: List<ByteArray>, val intent: CutIntent
    )

    /** Real archive bytes and real durable WAL, deliberately stopping the
     * physical truncation between two pinned files (not a simulated length
     * counter). No test-only production fault hook is needed. */
    private fun prepareCut(writeTrailer: Boolean = true, retain: Int = 8): Cut {
        val first = newFixture()
        val original = allBytes(first)
        val dest = tmp.newFolder().canonicalFile
        val journal = tmp.newFolder()
        val intent = MoltSplitArchiveAccess.open(first, writable = true).use { source ->
            val parsed = LowSpaceZipFormat.parse(source)
            val bound = parsed.physicalEntries[retain].localOffset
            val patch = parsed.buildTrailer(retain)
            val newSize = bound + patch.size
            val before = LowSpaceZipFormat.readBytes(source, bound, patch.size)
            val suffix = LowSpaceZipFormat.readBytes(source, newSize, (source.length - newSize).toInt())
            val outputs = parsed.physicalEntries.drop(retain).map { member ->
                val index = member.relativePath.removePrefix("entry-").removeSuffix(".dat").toInt()
                val payload = expected(index)
                assertEquals(member.relativePath, name(index))
                File(dest, member.relativePath).outputStream().use {
                    it.write(payload)
                    it.fd.sync()
                }
                CutOutput(member.relativePath, false, payload.size.toLong(), sha256Hex(payload))
            }
            val split = source.captureCut(source.length, newSize) {}
            val cut = CutIntent(
                archivePath = first.path, destDir = dest.path, sourceId = source.identity,
                deleteEmptyZip = false, boundary = bound, oldSize = source.length, newSize = newSize,
                oldFileSha = sha256Hex(before), newFileSha = sha256Hex(patch), suffixSha = sha256Hex(suffix),
                remainingEntries = retain, filesDone = outputs.size, filesTotal = 72,
                reclaimedBytes = source.length - newSize, patch = patch, oldPatch = before, outputs = outputs,
                cumulativeOutputBytes = outputs.sumOf { it.length }, split = split
            )
            val generation = LowSpaceZipJournal(journal).saveIntent(cut)
            val reopened = checkNotNull(LowSpaceZipJournal(journal).loadIntent())
            assertEquals(generation, reopened.journalGeneration)
            assertEquals(split, reopened.split)
            if (writeTrailer) {
                source.writeFully(bound, patch, 0, patch.size)
                source.sync()
            }
            cut
        }
        return Cut(first, dest, journal, original, intent)
    }

    private fun tearPhysicalTruncation(fixture: Cut, afterParts: Int) {
        val intent = fixture.intent
        val cut = checkNotNull(intent.split)
        MoltSplitArchiveAccess.open(fixture.source, true, intent.sourceId, cut.capacity).use { source ->
            var ready = 0
            assertThrows(IOException::class.java) {
                source.truncateVerified(cut, intent.oldSize, intent.newSize) {
                    if (++ready > afterParts) throw IOException("interrupted after $afterParts volume truncations")
                }
            }
            assertEquals(MoltSplitArchiveAccess.State.BETWEEN, source.state(cut, intent.oldSize, intent.newSize))
            assertTrue(source.length in (intent.newSize + 1) until intent.oldSize)
            // Partial proof checks surviving per-part bytes, but cannot
            // claim a digest of the original entire discarded suffix.
            assertNull(source.verifySurvivingSuffix(cut, intent.oldSize, intent.newSize))
        }
    }

    @Test fun protectedPayloadAndHeadersMayCrossRawVolumeBoundaries() {
        val aes = requireNotNull(javaClass.getResourceAsStream("/molt/aes-metadata.zip")).use { it.readBytes() }
        // Same real Info-ZIP two-entry traditional encryption fixture used
        // by LowSpaceZipEngineTest; independently tested after raw splitting
        // by stock 7-Zip 26.06. Both have public synthetic test passwords.
        val crypto = (
            "504b03040a00090000000000215c86a610361100000005000000030000006f6e6507f5b1729538f7233f8b5cfce4" +
            "7ee4c815504b070886a610361100000005000000504b03040a00090000000000215c4311773a1100000005000000" +
            "0300000074776f79f8a3388ab5929e3dd9211258b0335bef504b07084311773a1100000005000000504b01021e03" +
            "0a00090000000000215c86a610361100000005000000030000000000000000000000a481000000006f6e65504b01" +
            "021e030a00090000000000215c4311773a1100000005000000030000000000000000000000a4814200000074776f" +
            "504b0506000000000200020062000000840000000000"
        ).chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        for ((case, data) in listOf(aes, crypto).withIndex()) {
            val directory = tmp.newFolder()
            val cap = if (case == 0) 29 else 37
            data.asList().chunked(cap).forEachIndexed { index, part ->
                File(directory, "secret.zip.${(index + 1).toString().padStart(3, '0')}").writeBytes(part.toByteArray())
            }
            val first = File(directory, "secret.zip.001").canonicalFile
            val before = allBytes(first)
            val identity = MoltSplitArchiveAccess.namedIdentity(first)
            val dest = tmp.newFolder()
            val engine = LowSpaceZipEngine(tmp.newFolder(), expectedDirectIdentity = identity.toString())
            val plan = engine.inspect(first, dest)
            assertTrue(plan.toString(), plan.eligible && plan.requiresPassword)
            for (password in listOf(null, "invalid".toCharArray())) {
                val denied = engine.run(first, dest, password = password)
                assertTrue(denied.toString(), denied is LowSpaceRunResult.Failed)
                assertEquals(if (password == null) LowSpaceFailure.PASSWORD_REQUIRED else LowSpaceFailure.WRONG_PASSWORD,
                    (denied as LowSpaceRunResult.Failed).failure)
                unchanged(before, parts(first))
                assertTrue(dest.listFiles()!!.isEmpty())
                assertEquals(LowSpacePendingStatus.None, engine.pendingJobStatus())
            }
            val completed = engine.run(first, dest,
                password = (if (case == 0) "Molt-metadata-test" else "molt-test").toCharArray())
            assertTrue(completed.toString(), completed is LowSpaceRunResult.Completed)
            assertEquals(identity, MoltSplitArchiveAccess.namedIdentity(first))
            assertEquals(listOf(22L) + List(before.size - 1) { 0L }, sizes(first))
            if (case == 0) {
                assertEquals("Molt AES metadata fixture\n", File(dest, "payload.txt").readText())
            } else {
                assertEquals("hello", File(dest, "one").readText())
                assertEquals("world", File(dest, "two").readText())
            }
        }
    }

    @Test fun aggregateAndPhysicalDiscardDigestsCoverTheSameOrderedLargeSuffix() {
        val dir = tmp.newFolder()
        val cap = 1024 * 1024
        val payload = ByteArray(cap)
        // A bounded synthetic byte stream, not a giant decoded archive.
        // Nine real positioned files test the exact hash domains without
        // flattening the full source into another file or buffer.
        repeat(9) { part ->
            payload.indices.forEach { i -> payload[i] = (part * 53 + i * 17 + (i ushr 13)).toByte() }
            File(dir, "hash.zip.${(part + 1).toString().padStart(3, '0')}").outputStream().use {
                it.write(payload, 0, if (part == 8) 12345 else cap)
            }
        }
        val first = File(dir, "hash.zip.001").canonicalFile
        MoltSplitArchiveAccess.open(first, writable = false).use { source ->
            val oldSize = source.length
            val newSize = cap * 2L + 123L
            val whole = sha256Digest()
            whole.update(LowSpaceZipFormat.readBytes(source, 0, newSize.toInt()))
            val evidence = source.captureEvidence(oldSize, newSize, whole) {}
            val independent = sha256Digest()
            val expectedWhole = sha256Digest()
            var discarded = 0L
            for (part in evidence.cut.parts) {
                val original = File(part.path).readBytes()
                expectedWhole.update(original)
                val bytes = original.copyOfRange(part.newLength.toInt(), part.oldLength.toInt())
                independent.update(bytes)
                discarded += bytes.size
                assertEquals(sha256Hex(bytes), part.discardSha)
            }
            assertEquals(oldSize - newSize, discarded)
            assertEquals(independent.digest().toHex(), evidence.suffixSha)
            assertEquals(expectedWhole.digest().toHex(), whole.digest().toHex())
            assertEquals(evidence.suffixSha, source.verifySurvivingSuffix(evidence.cut, oldSize, newSize))
        }
    }

    @Test fun recoveryAfterEveryPossiblePhysicalTruncateReopensExactVector() {
        // A distinct real WAL and part set for each possible crash boundary.
        // The synthetic stock split fixture requires many separate tail
        // truncations to remove 64 entries; test every intermediate state.
        val probe = prepareCut()
        val changes = checkNotNull(probe.intent.split).parts.count { it.oldLength != it.newLength }
        assertTrue(changes >= 5)
        for (afterParts in 1 until changes) {
            val fixture = if (afterParts == 1) probe else prepareCut()
            val intent = fixture.intent
            tearPhysicalTruncation(fixture, afterParts)
            val interrupted = allBytes(fixture.source)
            val engine = LowSpaceZipEngine(fixture.journal)
            assertTrue(engine.rollbackPendingCut(fixture.source, fixture.dest) is LowSpaceRecoveryResult.Refused)
            assertTrue(engine.discardPendingJob(fixture.source) is LowSpaceDiscardResult.Refused)
            unchanged(interrupted, parts(fixture.source))
            // Stop again only after the exact new vector is reached, so the
            // recovered remainder itself is exercised before another cut.
            val targetSizes = checkNotNull(intent.split).parts.map { it.newLength }
            val recovered = engine.resumePendingJob(
                expectedArchive = fixture.source, expectedDestination = fixture.dest,
                isCancelled = { sizes(fixture.source) == targetSizes }
            )
            assertTrue("after=$afterParts: $recovered", recovered is LowSpaceRunResult.Paused)
            assertEquals(targetSizes, sizes(fixture.source))
            val remainder = engine.inspect(fixture.source, fixture.dest)
            assertTrue(remainder.toString(), remainder.eligible)
            assertEquals(8, remainder.fileCount)
            MoltSplitArchiveAccess.open(fixture.source, false, intent.sourceId, capacity).use { source ->
                val parsed = LowSpaceZipFormat.parse(source)
                assertEquals(8, parsed.physicalEntries.size)
                for ((i, member) in parsed.physicalEntries.withIndex()) {
                    assertEquals(name(i), member.relativePath)
                    assertArrayEquals(expected(i), LowSpaceZipFormat.readBytes(source,
                        member.dataOffset, member.packedSize.toInt()))
                }
            }
            val result = engine.resumePendingJob(expectedArchive = fixture.source, expectedDestination = fixture.dest)
            assertTrue("after=$afterParts: $result", result is LowSpaceRunResult.Completed)
            verifyAll(fixture.dest)
            assertEquals(intent.sourceId, MoltSplitArchiveAccess.namedIdentity(fixture.source).toString())
            assertEquals(listOf(22L) + List(checkNotNull(intent.split).parts.size - 1) { 0L }, sizes(fixture.source))
        }
    }

    @Test fun recoveryAfterFinalPhysicalTruncateBeforeCommitSync() {
        val fixture = prepareCut()
        val intent = fixture.intent
        // Simulate the complete final size transition visible on disk, but
        // the process stops before its final sync, postcondition and WAL clear.
        for (proof in checkNotNull(intent.split).parts.asReversed()) {
            if (proof.oldLength != proof.newLength) {
                RandomAccessFile(File(proof.path), "rw").use { it.setLength(proof.newLength) }
            }
        }
        val engine = LowSpaceZipEngine(fixture.journal)
        assertTrue(engine.discardPendingJob(fixture.source) is LowSpaceDiscardResult.Refused)
        assertTrue(engine.rollbackPendingCut(fixture.source, fixture.dest) is LowSpaceRecoveryResult.Refused)
        val result = engine.resumePendingJob(expectedArchive = fixture.source, expectedDestination = fixture.dest)
        assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
        verifyAll(fixture.dest)
        assertEquals(LowSpacePendingStatus.None, engine.pendingJobStatus())
    }

    @Test fun tornCutRefusesEditedSurvivingSuffixAndReplacedZeroVolumeAndOutputs() {
        val fixture = prepareCut()
        tearPhysicalTruncation(fixture, 2)
        val intent = fixture.intent
        val split = checkNotNull(intent.split)
        val engine = LowSpaceZipEngine(fixture.journal)
        val survivor = split.parts.first { it.oldLength > it.newLength && File(it.path).length() == it.oldLength }
        val victim = File(survivor.path)
        val offset = survivor.oldLength - 1
        val old = RandomAccessFile(victim, "rw").use {
            it.seek(offset); val value = it.read(); it.seek(offset); it.write(value xor 1); value
        }
        val edited = allBytes(fixture.source)
        val declined = engine.resumePendingJob(expectedArchive = fixture.source, expectedDestination = fixture.dest)
        assertTrue(declined.toString(), declined is LowSpaceRunResult.Failed)
        assertEquals(LowSpaceFailure.SOURCE_CHANGED, (declined as LowSpaceRunResult.Failed).failure)
        unchanged(edited, parts(fixture.source))
        RandomAccessFile(victim, "rw").use { it.seek(offset); it.write(old) }

        // Restoring the byte is insufficient when a volume's inode changed.
        val retired = File(split.parts.last().path)
        assertEquals(0L, retired.length())
        val backup = File(retired.parentFile, "retired-volume-backup")
        Files.move(retired.toPath(), backup.toPath(), StandardCopyOption.ATOMIC_MOVE)
        assertTrue(retired.createNewFile())
        val substituted = allBytes(fixture.source)
        val replaced = engine.resumePendingJob(expectedArchive = fixture.source, expectedDestination = fixture.dest)
        assertTrue(replaced.toString(), replaced is LowSpaceRunResult.Failed)
        assertEquals(LowSpaceFailure.SOURCE_CHANGED, (replaced as LowSpaceRunResult.Failed).failure)
        unchanged(substituted, parts(fixture.source))
        Files.delete(retired.toPath())
        Files.move(backup.toPath(), retired.toPath(), StandardCopyOption.ATOMIC_MOVE)

        val published = File(fixture.dest, name(8))
        published.writeBytes(ByteArray(expected(8).size) { 0 })
        val beforeOutputFailure = allBytes(fixture.source)
        val badOutput = engine.resumePendingJob(expectedArchive = fixture.source, expectedDestination = fixture.dest)
        assertTrue(badOutput.toString(), badOutput is LowSpaceRunResult.Failed)
        assertEquals(LowSpaceFailure.VERIFY_FAILED, (badOutput as LowSpaceRunResult.Failed).failure)
        unchanged(beforeOutputFailure, parts(fixture.source))
        published.writeBytes(expected(8))
        val completed = engine.resumePendingJob(expectedArchive = fixture.source, expectedDestination = fixture.dest)
        assertTrue(completed.toString(), completed is LowSpaceRunResult.Completed)
        verifyAll(fixture.dest)
    }

    @Test fun partialCrossVolumeTrailerBeforeAnyVolumeShortensCanRollbackExactOriginal() {
        val fixture = prepareCut(writeTrailer = false, retain = 30)
        val intent = fixture.intent
        val across = (capacity - intent.boundary % capacity + 13L).toInt()
        assertTrue(across < intent.patch.size)
        MoltSplitArchiveAccess.open(fixture.source, true, intent.sourceId, capacity).use { source ->
            source.writeFully(intent.boundary, intent.patch, 0, across)
            source.sync()
            assertEquals(intent.oldSize, source.length)
        }
        val engine = LowSpaceZipEngine(fixture.journal)
        val result = engine.rollbackPendingCut(fixture.source, fixture.dest)
        assertEquals(LowSpaceRecoveryResult.RolledBack, result)
        unchanged(fixture.original, parts(fixture.source))
        assertEquals(intent.sourceId, MoltSplitArchiveAccess.namedIdentity(fixture.source).toString())
        assertEquals(LowSpacePendingStatus.None, engine.pendingJobStatus())
    }

    @Test fun partialCrossVolumeTrailerCanResumeAndDiscardUntouchedCutIsNonDestructive() {
        val fixture = prepareCut(writeTrailer = false, retain = 30)
        val intent = fixture.intent
        val engine = LowSpaceZipEngine(fixture.journal)
        val across = (capacity - intent.boundary % capacity + 13L).toInt()
        assertTrue(across < intent.patch.size)
        MoltSplitArchiveAccess.open(fixture.source, true, intent.sourceId, capacity).use { source ->
            source.writeFully(intent.boundary, intent.patch, 0, across)
            source.sync()
        }
        assertTrue(engine.discardPendingJob(fixture.source) is LowSpaceDiscardResult.Refused)
        val completion = engine.resumePendingJob(expectedArchive = fixture.source, expectedDestination = fixture.dest)
        assertTrue(completion.toString(), completion is LowSpaceRunResult.Completed)
        verifyAll(fixture.dest)

        val untouched = prepareCut(writeTrailer = false)
        val another = LowSpaceZipEngine(untouched.journal)
        assertEquals(LowSpaceDiscardResult.Discarded, another.discardPendingJob(untouched.source))
        unchanged(untouched.original, parts(untouched.source))
        assertEquals(64, untouched.dest.listFiles()!!.size)
        val newRun = another.run(untouched.source, untouched.dest)
        assertTrue(newRun.toString(), newRun is LowSpaceRunResult.Completed)
        verifyAll(untouched.dest)
    }

    @Test fun malformedVolumeSetsAndWrongSelectionFailClosedBeforePublication() {
        fun refuse(first: File, selected: File = first, expectedIdentity: String? = null) {
            val existing = first.parentFile!!.listFiles()!!.filter { it.isFile }.associateWith { it.readBytes() }
            val dest = tmp.newFolder()
            val journal = tmp.newFolder()
            val engine = LowSpaceZipEngine(journal, expectedDirectIdentity = expectedIdentity)
            val plan = engine.inspect(selected, dest)
            assertFalse(plan.toString(), plan.eligible)
            assertTrue(engine.run(selected, dest) is LowSpaceRunResult.Failed)
            for ((file, bytes) in existing) assertArrayEquals(bytes, file.readBytes())
            assertTrue(dest.listFiles()!!.isEmpty())
            assertEquals(LowSpacePendingStatus.None, engine.pendingJobStatus())
        }
        val gap = newFixture()
        assertTrue(File(gap.parentFile, "stock.zip.003").delete())
        refuse(gap)
        val short = newFixture()
        RandomAccessFile(File(short.parentFile, "stock.zip.003"), "rw").use { it.setLength(capacity - 1) }
        refuse(short)
        val ambiguous = newFixture()
        File(ambiguous.parentFile, "stock.zip.0003").writeBytes(byteArrayOf())
        refuse(ambiguous)
        val firstOnly = newFixture()
        refuse(firstOnly, expectedIdentity = directNamedIdentity(firstOnly).toString())
        val extra = newFixture()
        val expected = MoltSplitArchiveAccess.namedIdentity(extra).toString()
        File(extra.parentFile, "stock.zip.011").writeBytes(byteArrayOf())
        refuse(extra, expectedIdentity = expected)
        val wrong = newFixture()
        refuse(wrong, File(wrong.parentFile, "stock.zip.002"))
        val hardlinked = newFixture()
        val hardTarget = File(hardlinked.parentFile, "stock.zip.003")
        Files.createLink(File(hardlinked.parentFile, "unrelated-hardlink").toPath(), hardTarget.toPath())
        refuse(hardlinked)
        val linked = newFixture()
        val original = File(linked.parentFile, "stock.zip.003")
        val elsewhere = tmp.newFile("other-part").apply { writeBytes(original.readBytes()) }
        Files.delete(original.toPath())
        Files.createSymbolicLink(original.toPath(), elsewhere.toPath())
        refuse(linked)
    }

    @Test fun exactSiblingCensusIsBoundedEvenWithUnrelatedNames() {
        val first = newFixture()
        val original = allBytes(first)
        assertEquals(10, MoltSplitArchiveAccess.discover(first, maxDirectoryEntries = 10).size)
        val limited = assertThrows(LowSpaceException::class.java) {
            MoltSplitArchiveAccess.discover(first, maxDirectoryEntries = 9)
        }
        assertEquals(LowSpaceFailure.RATIO_LIMIT_EXCEEDED, limited.failure)
        File(first.parentFile, "unrelated").writeText("not part of the archive")
        val busy = assertThrows(LowSpaceException::class.java) {
            MoltSplitArchiveAccess.discover(first, maxDirectoryEntries = 10)
        }
        assertEquals(LowSpaceFailure.RATIO_LIMIT_EXCEEDED, busy.failure)
        assertEquals(10, MoltSplitArchiveAccess.discover(first, maxDirectoryEntries = 11).size)
        unchanged(original, parts(first))
        // Inode changes cannot make a recorded sibling name an output.
        assertTrue(MoltSplitArchiveAccess.containsRecordedName(first, File(first.parentFile, "stock.zip.002"), 10))
        assertFalse(MoltSplitArchiveAccess.containsRecordedName(first, File(first.parentFile, "stock.zip.011"), 10))
        assertFalse(MoltSplitArchiveAccess.containsRecordedName(first, File(first.parentFile, "unrelated"), 10))
    }

    @Test fun laterVolumeAdvisoryLockRefusesWholeSetBeforeStaging() {
        val source = newFixture()
        val before = allBytes(source)
        val dest = tmp.newFolder()
        val journal = tmp.newFolder()
        val engine = LowSpaceZipEngine(journal)
        val later = File(source.parentFile, "stock.zip.006")
        FileChannel.open(later.toPath(), StandardOpenOption.READ, StandardOpenOption.WRITE).use { channel ->
            checkNotNull(channel.tryLock()).use {
                val result = engine.run(source, dest)
                assertTrue(result.toString(), result is LowSpaceRunResult.Failed)
                assertEquals(LowSpaceFailure.JOB_PENDING, (result as LowSpaceRunResult.Failed).failure)
                unchanged(before, parts(source))
                assertTrue(dest.listFiles()!!.isEmpty())
                assertEquals(LowSpacePendingStatus.None, engine.pendingJobStatus())
            }
        }
        // All earlier acquired locks must have been released on refusal.
        val completed = engine.run(source, dest)
        assertTrue(completed.toString(), completed is LowSpaceRunResult.Completed)
        verifyAll(dest)
    }

    @Test fun splitSiblingCannotBecomeAnOutputAndBrokeredSinglePartIsRefused() {
        val dir = tmp.newFolder()
        val blob = java.io.ByteArrayOutputStream().apply {
            ZipOutputStream(this).use { z ->
                for (name in listOf("stock.zip.002", "other")) {
                    z.putNextEntry(ZipEntry(name))
                    z.write(ByteArray(2048) { it.toByte() })
                    z.closeEntry()
                }
            }
        }.toByteArray()
        // Small exact raw segments ensure the output name is one of the
        // existing pinned archive volumes.
        val cap = 256
        blob.asList().chunked(cap).forEachIndexed { index, bytes ->
            File(dir, "stock.zip.${(index + 1).toString().padStart(3, '0')}").writeBytes(bytes.toByteArray())
        }
        val first = File(dir, "stock.zip.001").canonicalFile
        val before = allBytes(first)
        val engine = LowSpaceZipEngine(tmp.newFolder())
        assertTrue(engine.inspect(first, dir).eligible)
        val collision = engine.run(first, dir)
        assertTrue(collision.toString(), collision is LowSpaceRunResult.Failed)
        assertEquals(LowSpaceFailure.OVERWRITE_CONFLICT, (collision as LowSpaceRunResult.Failed).failure)
        unchanged(before, parts(first))
        assertFalse(File(dir, "other").exists())
        openDirectLowSpaceArchive(first, writable = true).use { single ->
            val provider = LowSpaceZipEngine(tmp.newFolder(), archiveAccess = single)
            val dest = tmp.newFolder()
            assertFalse(provider.inspect(first, dest).eligible)
            assertTrue(provider.run(first, dest) is LowSpaceRunResult.Failed)
            unchanged(before, parts(first))
        }
    }
}
