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
import java.util.zip.ZipInputStream

class MoltClassicZipTest {
    @get:Rule val temp = TemporaryFolder()

    companion object {
        fun name(i: Int) = "entry-${i.toString().padStart(2, '0')}.dat"
        fun expected(i: Int) = ByteArray(8193 + i * 3) { (i * 31 + it * 17 + (it ushr 7) * 19).toByte() }
        val comment = "Molt genuine Info-ZIP split archive\r\nPreserve archive comment.".toByteArray()
        fun fixture(directory: File, resource: String = "classic-split-infozip-fixture.zip"): File {
            ZipInputStream(requireNotNull(MoltClassicZipTest::class.java.getResourceAsStream("/molt/$resource"))).use { outer ->
                while (true) {
                    val entry = outer.nextEntry ?: break
                    require(entry.name.matches(Regex("stock\\.(zip|z[0-9]{2})")))
                    File(directory, entry.name).outputStream().use { outer.copyTo(it) }
                }
            }
            return File(directory, "stock.zip").canonicalFile
        }
        fun parts(final: File) = MoltClassicZipAccess.discover(final)
        fun lengths(final: File) = parts(final).map(File::length)
        fun bytes(final: File) = parts(final).map(File::readBytes)
        fun verifyAll(dest: File) {
            repeat(72) { assertArrayEquals(name(it), expected(it), File(dest, name(it)).readBytes()) }
            assertEquals(72, dest.walkTopDown().count(File::isFile))
        }
        fun verifyUnchanged(before: List<ByteArray>, final: File) {
            assertEquals(before.size, parts(final).size)
            before.zip(parts(final)).forEach { (payload, file) -> assertArrayEquals(file.name, payload, file.readBytes()) }
        }

        /** Real output files and durable private WAL. The production
         * normalizer is used only to calculate the cut; expected content is
         * known independently from the fixture's original deterministic files. */
        internal fun prepare(final: File, dest: File, journal: File, retain: Int): CutIntent =
            MoltClassicZipAccess.open(final, writable = true).use { source ->
                val parsed = LowSpaceZipFormat.parse(source)
                val boundary = if (retain == 0) 0 else parsed.physicalEntries[retain].localOffset
                val replacement = parsed.buildTrailer(retain)
                val before = LowSpaceZipFormat.readBytes(source, boundary, replacement.size)
                val newSize = boundary + replacement.size
                val suffix = LowSpaceZipFormat.readBytes(source, newSize, (source.length - newSize).toInt())
                val outputs = parsed.physicalEntries.drop(retain).map { member ->
                    val index = member.relativePath.removePrefix("entry-").removeSuffix(".dat").toInt()
                    val payload = expected(index)
                    assertEquals(payload.size.toLong(), member.uncompressedSize)
                    File(dest, member.relativePath).outputStream().use {
                        it.write(payload)
                        it.fd.sync()
                    }
                    CutOutput(member.relativePath, false, payload.size.toLong(), sha256Hex(payload))
                }
                val physical = source.captureCut(boundary, source.length, HeapCutWindow(replacement)) {}
                val intent = CutIntent(
                    archivePath = final.path, destDir = dest.canonicalPath, sourceId = source.identity,
                    deleteEmptyZip = false, boundary = boundary, oldSize = source.length,
                    newSize = newSize, oldFileSha = sha256Hex(before), newFileSha = sha256Hex(replacement),
                    suffixSha = sha256Hex(suffix), remainingEntries = retain, filesDone = outputs.size,
                    filesTotal = 72, reclaimedBytes = source.length - newSize, patch = replacement,
                    oldPatch = before, outputs = outputs, cumulativeOutputBytes = outputs.sumOf { it.length },
                    classic = physical
                )
                val generation = LowSpaceZipJournal(journal).saveIntent(intent)
                LowSpaceZipJournal(journal).loadIntent()!!.use { loaded ->
                    assertEquals(generation, loaded.journalGeneration)
                    val decoded = requireNotNull(loaded.classic)
                    assertEquals(physical.parts, decoded.parts)
                    assertEquals(physical.finalOffset, decoded.finalOffset)
                    assertArrayEquals(physical.before, decoded.before)
                    assertArrayEquals(physical.replacement, decoded.replacement)
                }
                intent
            }

        internal fun tear(final: File, intent: CutIntent, afterParts: Int) {
            val classic = requireNotNull(intent.classic)
            MoltClassicZipAccess.open(final, true, intent.sourceId, classic, intent.boundary, intent.oldSize, intent.newSize).use { source ->
                var callbacks = 0
                assertThrows(IOException::class.java) {
                    source.applyVerified(classic, intent.boundary, intent.oldSize, intent.newSize) {
                        if (++callbacks > afterParts + 1) throw IOException("Crash after $afterParts physical truncations")
                    }
                }
                assertEquals(if (afterParts == 0) MoltClassicZipAccess.State.BEFORE else MoltClassicZipAccess.State.BETWEEN,
                    source.state(classic, intent.boundary, intent.oldSize, intent.newSize))
            }
        }
    }

    private fun newFixture() = fixture(temp.newFolder())
    private fun pending(engine: LowSpaceZipEngine) =
        (engine.pendingJobStatus() as LowSpacePendingStatus.Pending).job

    @Test fun actualInfoZipVolumesShrinkWithArchiveCommentAndStayReadable() {
        val final = newFixture()
        val identity = MoltClassicZipAccess.namedIdentity(final).toString()
        val before = lengths(final)
        val dest = temp.newFolder()
        val journal = temp.newFolder()
        val engine = LowSpaceZipEngine(journal, expectedDirectIdentity = identity)
        val plan = engine.inspect(final, dest)
        assertTrue(plan.toString(), plan.eligible)
        assertEquals(72, plan.fileCount)
        assertEquals(before.sum() - 4, plan.archiveSizeBytes)
        var pause = false
        val result = engine.run(final, dest, deleteEmptyZip = true,
            onProgress = { if (it.phase == LowSpacePhase.SHRINKING) pause = true }, isCancelled = { pause })
        assertTrue(result.toString(), result is LowSpaceRunResult.Paused)
        assertEquals(identity, MoltClassicZipAccess.namedIdentity(final).toString())
        val kept = lengths(final)
        assertTrue(kept.dropLast(1).drop(1).any { it == 0L })
        assertTrue(kept.last() > 22 && kept.sum() < before.sum())
        assertEquals(MoltRecoveryStage.COMMITTED_REMAINDER, pending(engine).recoveryStage)
        MoltClassicZipAccess.open(final, false).use {
            val parsed = LowSpaceZipFormat.parse(it)
            assertEquals(8, parsed.physicalEntries.size)
            assertArrayEquals(comment, parsed.archiveComment)
        }
        repeat(64) { i -> assertArrayEquals(expected(i + 8), File(dest, name(i + 8)).readBytes()) }

        val reopened = LowSpaceZipEngine(journal, expectedDirectIdentity = identity)
        val result2 = reopened.resumePendingJob(expectedArchive = final, expectedDestination = dest,
            expectedGeneration = pending(reopened).journalGeneration)
        assertTrue(result2.toString(), result2 is LowSpaceRunResult.Completed)
        val completed = result2 as LowSpaceRunResult.Completed
        assertFalse(completed.deletedEmptyZip)
        assertEquals(72, completed.filesExtracted)
        assertEquals(before.sum() - lengths(final).sum(), completed.bytesReclaimed)
        verifyAll(dest)
        assertEquals(listOf(4L) + List(before.size - 2) { 0L } + (22L + comment.size), lengths(final))
        assertEquals(identity, MoltClassicZipAccess.namedIdentity(final).toString())
        assertEquals(LowSpaceFailure.EMPTY, reopened.inspect(final, dest).failure)
        assertEquals(LowSpacePendingStatus.None, reopened.pendingJobStatus())
    }

    @Test fun everyInterruptedClassicPhysicalTransitionResumesExactRemainder() {
        // Includes zero completed truncates (complete new final directory,
        // pristine physical lengths), and every subsequent irreversible cut.
        var changes: Int? = null
        var afterParts = 0
        while (changes == null || afterParts < changes) {
            val final = newFixture()
            val dest = temp.newFolder()
            val journal = temp.newFolder()
            val intent = prepare(final, dest, journal, retain = 8)
            val classic = requireNotNull(intent.classic)
            if (changes == null) changes = classic.parts.count { it.oldLength != it.newLength }
            assertTrue(checkNotNull(changes) >= 5)
            tear(final, intent, afterParts)
            val snapshot = bytes(final)
            val engine = LowSpaceZipEngine(journal)
            assertTrue(engine.discardPendingJob(final) is LowSpaceDiscardResult.Refused)
            if (afterParts > 0) assertTrue(engine.rollbackPendingCut(final, dest) is LowSpaceRecoveryResult.Refused)
            verifyUnchanged(snapshot, final)
            val target = classic.parts.map { it.newLength }
            val resumed = engine.resumePendingJob(isCancelled = { lengths(final) == target },
                expectedArchive = final, expectedDestination = dest)
            assertTrue(resumed.toString(), resumed is LowSpaceRunResult.Paused)
            assertEquals(target, lengths(final))
            assertEquals(MoltRecoveryStage.COMMITTED_REMAINDER, pending(engine).recoveryStage)
            MoltClassicZipAccess.open(final, false).use {
                val parsed = LowSpaceZipFormat.parse(it)
                assertEquals(8, parsed.physicalEntries.size)
                assertArrayEquals(comment, parsed.archiveComment)
            }
            val completed = engine.resumePendingJob(expectedArchive = final, expectedDestination = dest)
            assertTrue(completed.toString(), completed is LowSpaceRunResult.Completed)
            verifyAll(dest)
            afterParts++
        }
    }

    @Test fun tornFinalWindowRollsBackPhysicalBytesAndUntouchedDiscardWorks() {
        val final = newFixture()
        val original = bytes(final)
        val dest = temp.newFolder()
        val journal = temp.newFolder()
        val engine = LowSpaceZipEngine(journal)
        prepare(final, dest, journal, retain = 45)
        assertTrue(engine.discardPendingJob(final) is LowSpaceDiscardResult.Discarded)
        verifyUnchanged(original, final)
        val intent = prepare(final, dest, journal, retain = 45)
        val cut = requireNotNull(intent.classic)
        RandomAccessFile(final, "rw").use {
            it.seek(cut.finalOffset)
            it.write(cut.replacement, 0, cut.replacement.size / 2)
            it.fd.sync()
        }
        assertTrue(engine.discardPendingJob(final) is LowSpaceDiscardResult.Refused)
        assertEquals(LowSpaceRecoveryResult.RolledBack, engine.rollbackPendingCut(final, dest))
        verifyUnchanged(original, final)
        assertEquals(LowSpacePendingStatus.None, engine.pendingJobStatus())
    }

    @Test fun cutWithinFinalDataKeepsOriginalDiskRelativeOffsets() {
        val final = newFixture()
        val dest = temp.newFolder()
        val journal = temp.newFolder()
        val intent = prepare(final, dest, journal, retain = 71)
        val cut = requireNotNull(intent.classic)
        assertTrue(cut.finalOffset > 0)
        assertEquals(cut.parts.dropLast(1).map { it.oldLength }, cut.parts.dropLast(1).map { it.newLength })
        val engine = LowSpaceZipEngine(journal)
        val target = cut.parts.map { it.newLength }
        val resumed = engine.resumePendingJob(isCancelled = { lengths(final) == target },
            expectedArchive = final, expectedDestination = dest)
        assertTrue(resumed.toString(), resumed is LowSpaceRunResult.Paused)
        MoltClassicZipAccess.open(final, false).use {
            val parsed = LowSpaceZipFormat.parse(it)
            assertEquals(71, parsed.physicalEntries.size)
            assertArrayEquals(comment, parsed.archiveComment)
        }
        val completed = engine.resumePendingJob(expectedArchive = final, expectedDestination = dest)
        assertTrue(completed.toString(), completed is LowSpaceRunResult.Completed)
        verifyAll(dest)
    }

    @Test fun replacedVolumeTamperedOutputAndUnexpectedDiscardBytesRefuse() {
        val final = newFixture()
        val dest = temp.newFolder()
        val journal = temp.newFolder()
        val intent = prepare(final, dest, journal, retain = 8)
        tear(final, intent, afterParts = 1)
        val cut = requireNotNull(intent.classic)
        val engine = LowSpaceZipEngine(journal)
        val stillOld = cut.parts.first { it.oldLength > it.newLength && File(it.path).length() == it.oldLength }
        val part = File(stillOld.path)
        RandomAccessFile(part, "rw").use {
            it.seek(stillOld.newLength)
            val old = it.readByte()
            it.seek(stillOld.newLength)
            it.writeByte(old.toInt() xor 1)
            val bad = bytes(final)
            val refused = engine.resumePendingJob(expectedArchive = final, expectedDestination = dest)
            assertTrue(refused.toString(), refused is LowSpaceRunResult.Failed)
            verifyUnchanged(bad, final)
            it.seek(stillOld.newLength)
            it.writeByte(old.toInt())
            it.fd.sync()
        }
        val proof = File(dest, name(71))
        val original = proof.readBytes()
        proof.writeBytes(original.also { it[0] = (it[0].toInt() xor 1).toByte() })
        val bad = bytes(final)
        assertTrue(engine.resumePendingJob(expectedArchive = final, expectedDestination = dest) is LowSpaceRunResult.Failed)
        verifyUnchanged(bad, final)
        proof.writeBytes(expected(71))
        val changed = parts(final)[2]
        val same = File(changed.parentFile, "replacement.tmp")
        same.writeBytes(changed.readBytes())
        Files.move(same.toPath(), changed.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        assertTrue(engine.resumePendingJob(expectedArchive = final, expectedDestination = dest) is LowSpaceRunResult.Failed)
        assertTrue(engine.pendingJobStatus() is LowSpacePendingStatus.Pending)
    }

    @Test fun invalidOrAmbiguousConventionalSetsRefuseWithoutOutputs() {
        val final = newFixture()
        val original = bytes(final)
        val dest = temp.newFolder()
        val engine = LowSpaceZipEngine(temp.newFolder())
        val impossible = LowSpaceZipEngine(temp.newFolder(), expectedDirectIdentity = directNamedIdentity(final).toString())
        assertFalse(impossible.inspect(final, dest).eligible)
        val conflicting = File(final.parentFile, "stock.z002")
        conflicting.writeBytes(byteArrayOf(1))
        assertFalse(engine.inspect(final, dest).eligible)
        conflicting.delete()
        val part = parts(final)[1]
        val moved = File(part.parentFile, "missing.bin")
        Files.move(part.toPath(), moved.toPath())
        assertFalse(engine.inspect(final, dest).eligible)
        Files.createSymbolicLink(part.toPath(), moved.toPath())
        assertFalse(engine.inspect(final, dest).eligible)
        Files.delete(part.toPath())
        Files.move(moved.toPath(), part.toPath())
        val finalBytes = final.readBytes()
        // A spanned central directory is not this profile.
        val end = finalBytes.size - 22 - comment.size
        finalBytes[end + 6] = 0
        finalBytes[end + 7] = 0
        final.writeBytes(finalBytes)
        assertFalse(engine.inspect(final, dest).eligible)
        assertTrue(engine.run(final, dest) is LowSpaceRunResult.Failed)
        assertTrue(dest.listFiles()!!.isEmpty())
        final.writeBytes(original.last())
        verifyUnchanged(original, final)

        // The EOCD now falsely claims a single-disk archive. Sibling names
        // prevent the engine from reinterpreting this as an ordinary ZIP.
        finalBytes[end + 4] = 0
        finalBytes[end + 5] = 0
        final.writeBytes(finalBytes)
        assertFalse(engine.inspect(final, dest).eligible)
        assertTrue(engine.run(final, dest) is LowSpaceRunResult.Failed)
        assertTrue(dest.listFiles()!!.isEmpty())
    }

    @Test fun traditionalEncryptedMembersCrossRealClassicVolumes() {
        val final = fixture(temp.newFolder(), "classic-split-protected-fixture.zip")
        val original = bytes(final)
        val dest = temp.newFolder()
        val journal = temp.newFolder()
        val engine = LowSpaceZipEngine(journal, expectedDirectIdentity = MoltClassicZipAccess.namedIdentity(final).toString())
        val plan = engine.inspect(final, dest)
        assertTrue(plan.toString(), plan.eligible && plan.requiresPassword)
        for (password in listOf(null, "incorrect".toCharArray())) {
            val result = engine.run(final, dest, password = password)
            assertTrue(result.toString(), result is LowSpaceRunResult.Failed)
            assertEquals(if (password == null) LowSpaceFailure.PASSWORD_REQUIRED else LowSpaceFailure.WRONG_PASSWORD,
                (result as LowSpaceRunResult.Failed).failure)
            verifyUnchanged(original, final)
            assertTrue(dest.listFiles()!!.isEmpty())
            assertEquals(LowSpacePendingStatus.None, engine.pendingJobStatus())
        }
        val result = engine.run(final, dest, password = "molt-classic-test".toCharArray())
        assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
        repeat(4) { i ->
            val data = ByteArray(50_000 + i * 17) { (i * 41 + it * 13 + (it ushr 6) * 29).toByte() }
            assertArrayEquals(data, File(dest, "secret-${i.toString().padStart(2, '0')}.dat").readBytes())
        }
        assertEquals(listOf(4L) + List(original.size - 2) { 0L } + 22L, lengths(final))
    }

    @Test fun outputNamedForAnySourceVolumeCannotBePublished() {
        val final = fixture(temp.newFolder(), "classic-split-alias-fixture.zip")
        val original = bytes(final)
        val result = LowSpaceZipEngine(temp.newFolder()).run(final, final.parentFile!!)
        assertTrue(result.toString(), result is LowSpaceRunResult.Failed)
        assertEquals(LowSpaceFailure.OVERWRITE_CONFLICT, (result as LowSpaceRunResult.Failed).failure)
        verifyUnchanged(original, final)
        assertEquals(parts(final).size, final.parentFile!!.listFiles()!!.size)
    }

    @Test fun prospectiveClassicVolumeNamesAndTheirDescendantsAreReserved() {
        val final = fixture(temp.newFolder(), "classic-split-prospective-fixture.zip")
        val original = bytes(final)
        val sourceDir = final.parentFile!!
        val engine = LowSpaceZipEngine(temp.newFolder())
        val refused = engine.run(final, sourceDir)
        assertTrue(refused.toString(), refused is LowSpaceRunResult.Failed)
        assertEquals(LowSpaceFailure.OVERWRITE_CONFLICT, (refused as LowSpaceRunResult.Failed).failure)
        assertFalse(File(sourceDir, "stock.z99").exists())
        assertFalse(File(sourceDir, "stock.z002").exists())
        verifyUnchanged(original, final)
        val other = temp.newFolder()
        val completed = engine.run(final, other)
        assertTrue(completed.toString(), completed is LowSpaceRunResult.Completed)
        assertArrayEquals(ByteArray(150_000) { (it * 7).toByte() }, File(other, "data-large.bin").readBytes())
        assertEquals("not a source volume", File(other, "stock.z99/new.txt").readText())
        assertEquals("not an admitted ordinal", File(other, "stock.z002").readText())
    }

    @Test fun archivedPartialClassicCutCannotBecomeCommittedBeforeEveryVolumeShrinks() {
        val final = newFixture()
        val dest = temp.newFolder()
        val journal = temp.newFolder()
        val intent = prepare(final, dest, journal, retain = 8)
        tear(final, intent, afterParts = 1)
        val torn = bytes(final)
        val engine = LowSpaceZipEngine(journal)
        assertEquals(LowSpaceDiscardResult.Discarded, engine.quarantinePendingJob())
        val backup = engine.listQuarantinedJobs().single()
        val activated = engine.activateQuarantinedJob(backup.id, final, dest,
            expectedGeneration = backup.job.journalGeneration)
        assertTrue(activated.toString(), activated is LowSpaceRecoveryResult.Activated)
        assertEquals(MoltRecoveryStage.CUT_INTENT, (activated as LowSpaceRecoveryResult.Activated).job.recoveryStage)
        verifyUnchanged(torn, final)
        val target = checkNotNull(intent.classic).parts.map { it.newLength }
        val resumed = engine.resumePendingJob(expectedArchive = final, expectedDestination = dest,
            isCancelled = { lengths(final) == target })
        assertTrue(resumed.toString(), resumed is LowSpaceRunResult.Paused)
        val committed = bytes(final)
        assertEquals(LowSpaceDiscardResult.Discarded, engine.quarantinePendingJob())
        val committedBackup = engine.listQuarantinedJobs().first { it.job.recoveryStage == MoltRecoveryStage.COMMITTED_REMAINDER }
        val restored = engine.activateQuarantinedJob(committedBackup.id, final, dest,
            expectedGeneration = committedBackup.job.journalGeneration)
        assertTrue(restored.toString(), restored is LowSpaceRecoveryResult.Activated)
        assertEquals(MoltRecoveryStage.COMMITTED_REMAINDER, (restored as LowSpaceRecoveryResult.Activated).job.recoveryStage)
        verifyUnchanged(committed, final)
        val completed = engine.resumePendingJob(expectedArchive = final, expectedDestination = dest)
        assertTrue(completed.toString(), completed is LowSpaceRunResult.Completed)
        verifyAll(dest)
    }

    @Test fun checksummedButInconsistentClassicVectorIsUnreadable() {
        val final = newFixture()
        val dest = temp.newFolder()
        val journal = temp.newFolder()
        prepare(final, dest, journal, retain = 8)
        val state = File(journal, "low-space-zip.state")
        val wire = state.readBytes()
        val properties = java.util.Properties().apply {
            load(java.io.ByteArrayInputStream(wire, 65, wire.size - 65))
        }
        properties.setProperty("classic.offset", "1")
        val payload = java.io.ByteArrayOutputStream().use {
            properties.store(it, null)
            it.toByteArray()
        }
        state.writeBytes((sha256Hex(payload) + "\n").toByteArray(Charsets.US_ASCII) + payload)
        val before = bytes(final)
        val engine = LowSpaceZipEngine(journal)
        assertTrue(engine.pendingJobStatus() is LowSpacePendingStatus.Unreadable)
        val refused = engine.resumePendingJob(expectedArchive = final, expectedDestination = dest)
        assertTrue(refused.toString(), refused is LowSpaceRunResult.Failed)
        assertEquals(LowSpaceFailure.JOURNAL_CORRUPT, (refused as LowSpaceRunResult.Failed).failure)
        verifyUnchanged(before, final)
    }

    @Test fun busyLaterVolumeCannotPublishOrMutateAnyPart() {
        val final = newFixture()
        val before = bytes(final)
        val dest = temp.newFolder()
        FileChannel.open(parts(final)[3].toPath(), StandardOpenOption.WRITE).use { channel ->
            channel.lock().use {
                val result = LowSpaceZipEngine(temp.newFolder()).run(final, dest)
                assertTrue(result.toString(), result is LowSpaceRunResult.Failed)
                assertEquals(LowSpaceFailure.JOB_PENDING, (result as LowSpaceRunResult.Failed).failure)
            }
        }
        verifyUnchanged(before, final)
        assertTrue(dest.listFiles()!!.isEmpty())
    }
}
