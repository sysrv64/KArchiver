package com.kerneldroid.karchiver.data.lowspace

import com.kerneldroid.karchiver.data.RustBridge
import com.kerneldroid.karchiver.presentation.browser.MoltRecoveryIssue
import com.kerneldroid.karchiver.presentation.browser.recordedMoltDestinationIssue
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class MoltExplicitVolumesTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun payload(index: Int): ByteArray = ByteArray(8192) { (index * 7 + it).toByte() }

    private fun zipBytes(count: Int): ByteArray = ByteArrayOutputStream().apply {
        ZipOutputStream(this).use { zip ->
            repeat(count) { i ->
                val data = payload(i)
                val e = ZipEntry("entry-$i.bin")
                e.method = ZipEntry.STORED
                e.size = data.size.toLong()
                e.compressedSize = e.size
                e.crc = CRC32().apply { update(data) }.value
                zip.putNextEntry(e)
                zip.write(data)
                zip.closeEntry()
            }
        }
    }.toByteArray()

    private fun split(bytes: ByteArray, otherDir: File? = null): List<File> {
        val capacity = 128 * 1024
        return bytes.indices.step(capacity).mapIndexed { i, offset ->
            val dir = if (otherDir != null && i > 0) otherDir else tmp.newFolder("part-${i + 1}")
            File(dir, "set.zip." + (i + 1).toString().padStart(3, '0')).also {
                it.writeBytes(bytes.copyOfRange(offset, minOf(bytes.size, offset + capacity)))
            }
        }
    }

    private fun engine(journal: File, parts: List<File>): LowSpaceZipEngine {
        val identity = directMoltNamedIdentity(parts.first(), null, parts)
        val lengths = checkNotNull(parseMoltVolumeIdentity(identity)).namedPhysicalLengths(parts.first())
        return LowSpaceZipEngine(journal, expectedDirectIdentity = identity, explicitVolumePaths = parts,
            expectedVolumeLengths = lengths)
    }

    private fun assertOutput(dest: File, count: Int) {
        repeat(count) { i -> assertArrayEquals(payload(i), File(dest, "entry-$i.bin").readBytes()) }
    }

    private fun assertPlaceholders(parts: List<File>) {
        assertTrue(parts.first().isFile)
        assertTrue(parts.drop(1).all { it.isFile && it.length() == 0L })
    }

    @Test fun exactDirectoryVectorCompletesWithoutDiscoveringOutsideChosenPaths() {
        val count = 70
        val parts = split(zipBytes(count))
        // Same numeric name in a selected directory is not a guessed part.
        val unrelated = File(parts.first().parentFile, parts[1].name)
        unrelated.writeText("do not touch")
        val dest = tmp.newFolder("out")
        val journal = tmp.newFolder("journal")
        val e = engine(journal, parts)
        val plan = e.inspect(parts.first(), dest)
        assertTrue(plan.toString(), plan.eligible)
        assertTrue(plan.fitsLowSpace)
        val result = e.run(parts.first(), dest)
        assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
        assertOutput(dest, count)
        assertPlaceholders(parts)
        assertEquals("do not touch", unrelated.readText())
        assertEquals(null, e.loadPendingJob())
    }

    @Test fun exactMapRefusesWrongNameAndIncompleteSetBeforeAnyMutation() {
        val parts = split(zipBytes(70))
        val dest = tmp.newFolder("out")
        val journal = tmp.newFolder("journal")
        val before = parts.map(File::readBytes)
        val wronglyOrdered = parts.toMutableList().also { java.util.Collections.swap(it, 1, 2) }
        for (map in listOf(wronglyOrdered, parts.dropLast(1))) {
            val e = LowSpaceZipEngine(journal, explicitVolumePaths = map)
            val result = e.run(parts.first(), dest)
            assertTrue(result.toString(), result is LowSpaceRunResult.Failed)
            assertTrue(dest.listFiles()!!.isEmpty())
            parts.zip(before).forEach { (file, bytes) -> assertArrayEquals(bytes, file.readBytes()) }
        }
    }

    @Test fun exactLengthSnapshotAndMissingPhysicalPartRefuseBeforeOutput() {
        val parts = split(zipBytes(70))
        val dest = tmp.newFolder("out")
        val journal = tmp.newFolder("journal")
        val e = engine(journal, parts)
        val victim = parts[1]
        val before = parts.map(File::readBytes)
        victim.appendBytes(byteArrayOf(0))
        val changed = e.run(parts.first(), dest)
        assertTrue(changed.toString(), changed is LowSpaceRunResult.Failed)
        assertTrue(dest.listFiles()!!.isEmpty())
        victim.writeBytes(before[1])
        val parked = File(victim.parentFile, "removed")
        Files.move(victim.toPath(), parked.toPath())
        val missing = e.run(parts.first(), dest)
        assertTrue(missing.toString(), missing is LowSpaceRunResult.Failed)
        assertTrue(dest.listFiles()!!.isEmpty())
        Files.move(parked.toPath(), victim.toPath())
        parts.zip(before).forEach { (file, bytes) -> assertArrayEquals(bytes, file.readBytes()) }
    }

    @Test fun insufficientDestinationSpaceRefusesBeforeAnyCut() {
        val parts = split(zipBytes(70))
        val dest = tmp.newFolder("out")
        val journal = tmp.newFolder("journal")
        val before = parts.map(File::readBytes)
        val e = engine(journal, parts)
        e.availableSpaceCeiling = 0
        val result = e.run(parts.first(), dest)
        assertTrue(result.toString(), result is LowSpaceRunResult.Failed)
        assertEquals(LowSpaceFailure.INSUFFICIENT_SPACE, (result as LowSpaceRunResult.Failed).failure)
        assertTrue(dest.listFiles()!!.isEmpty())
        parts.zip(before).forEach { (file, bytes) -> assertArrayEquals(bytes, file.readBytes()) }
        assertEquals(null, e.loadPendingJob())
    }

    @Test fun recoveryAndMutationGuardsProtectEveryMappedDirectory() {
        val parts = split(zipBytes(70))
        val dest = tmp.newFolder("out")
        val journal = tmp.newFolder("journal")
        val identity = directMoltNamedIdentity(parts.first(), null, parts)
        val vector = checkNotNull(parseMoltVolumeIdentity(identity))
        assertEquals(parts, vector.paths(parts.first()))
        assertEquals(parts.map(File::length), vector.namedPhysicalLengths(parts.first()))
        val visited = ArrayList<File>()
        assertTrue(recordedDirectSourceReadable(parts.first(), identity) { visited += it; true })
        assertEquals(parts, visited)
        assertFalse(recordedDirectSourceReadable(parts.first(), identity) { it != parts.last() })
        val e = engine(journal, parts)
        var paused = false
        val result = e.run(parts.first(), dest, onProgress = {
            if (it.phase == LowSpacePhase.SHRINKING) paused = true
        }, isCancelled = { paused })
        assertTrue(result.toString(), result is LowSpaceRunResult.Paused)
        val status = LowSpaceZipEngine(journal).pendingConflictStatus()
        for (part in parts) {
            assertFalse(moltMutationMayTouch(status, listOf(part), journal))
            assertFalse(moltMutationMayTouch(status, listOf(checkNotNull(part.parentFile)), journal))
            assertFalse(moltMutationMayTouch(status, listOf(File(part.parentFile, "set.zip.093")), journal))
            assertFalse(ordinaryArchiveMayExtract(part, status))
        }
        assertTrue(moltMutationMayTouch(status, listOf(File(tmp.newFolder("unrelated"), "set.zip.093")), journal))
    }

    @Test fun selectedDirectoryIdentityCannotBeReplacedEvenWithSamePartInode() {
        val parts = split(zipBytes(70))
        val dest = tmp.newFolder("out")
        val journal = tmp.newFolder("journal")
        val e = engine(journal, parts)
        val target = parts[1]
        val originalFileId = directNamedIdentity(target)
        val before = parts.map(File::readBytes)
        val parent = checkNotNull(target.parentFile)
        val moved = File(parent.parentFile, "moved-parent")
        Files.move(parent.toPath(), moved.toPath())
        assertTrue(parent.mkdir())
        Files.move(File(moved, target.name).toPath(), target.toPath())
        assertEquals(originalFileId, directNamedIdentity(target))
        val result = e.run(parts.first(), dest)
        assertTrue(result.toString(), result is LowSpaceRunResult.Failed)
        assertTrue(dest.listFiles()!!.isEmpty())
        parts.zip(before).forEach { (file, bytes) -> assertArrayEquals(bytes, file.readBytes()) }
    }

    @Test fun explicitMapRollbackRestoresOriginalWindowsBeforeAnyPhysicalTruncation() {
        val parts = split(zipBytes(70))
        val dest = tmp.newFolder("out")
        val journal = tmp.newFolder("journal")
        val originals = parts.map(File::readBytes)
        val sourceId = directMoltNamedIdentity(parts.first(), null, parts)
        val retained = 8
        MoltSplitArchiveAccess.openMapped(parts.first(), true, sourceId, null, parts, null) {}.use { source ->
            val parsed = LowSpaceZipFormat.parse(source)
            val boundary = parsed.physicalEntries[retained].localOffset
            val patch = parsed.buildTrailer(retained)
            val newSize = boundary + patch.size
            val before = LowSpaceZipFormat.readBytes(source, boundary, patch.size)
            val suffix = LowSpaceZipFormat.readBytes(source, newSize, (source.length - newSize).toInt())
            val outputs = parsed.physicalEntries.drop(retained).map { member ->
                val index = member.relativePath.removePrefix("entry-").removeSuffix(".bin").toInt()
                val data = payload(index)
                File(dest, member.relativePath).outputStream().use { it.write(data); it.fd.sync() }
                CutOutput(member.relativePath, false, data.size.toLong(), sha256Hex(data))
            }
            val intent = CutIntent(
                archivePath = parts.first().path, destDir = dest.path, sourceId = sourceId,
                deleteEmptyZip = false, boundary = boundary, oldSize = source.length, newSize = newSize,
                oldFileSha = sha256Hex(before), newFileSha = sha256Hex(patch), suffixSha = sha256Hex(suffix),
                remainingEntries = retained, filesDone = outputs.size, filesTotal = 70,
                reclaimedBytes = source.length - newSize, patch = patch, oldPatch = before,
                outputs = outputs, cumulativeOutputBytes = outputs.sumOf { it.length },
                split = source.captureCut(source.length, newSize) {}
            )
            LowSpaceZipJournal(journal).saveIntent(intent)
            source.writeFully(boundary, patch, 0, patch.size)
            source.sync() // Intent and partially applied trailer, all original tails remain.
        }
        val recovered = LowSpaceZipEngine(journal)
        val rollback = recovered.rollbackPendingCut(parts.first(), dest)
        assertTrue(rollback.toString(), rollback == LowSpaceRecoveryResult.RolledBack)
        parts.zip(originals).forEach { (part, data) -> assertArrayEquals(data, part.readBytes()) }
        assertEquals(null, recovered.loadPendingJob())
    }

    @Test fun syncedPhysicalCutInterruptionUsesAuthenticatedMapOnRestart() {
        val count = 70
        val parts = split(zipBytes(count))
        val dest = tmp.newFolder("out")
        val journal = tmp.newFolder("journal")
        val e = engine(journal, parts)
        var calls = 0
        e.afterSplitPartSyncObserver = { if (++calls == 1) throw IOException("interrupted after synced physical cut") }
        val stopped = e.run(parts.first(), dest)
        assertTrue(stopped.toString(), stopped is LowSpaceRunResult.Failed)
        assertEquals(1, calls)
        val recovered = LowSpaceZipEngine(journal) // no picker mapping or constructor-selected identity
        val job = recovered.loadPendingJob()
        assertNotNull(job)
        assertTrue(job!!.sourceIdentity!!.startsWith("split-v2:"))
        val record = LowSpaceZipJournal(journal).pendingRecord()!!
        val cut = record.split!!
        assertTrue(cut.parts.any { it.oldLength > it.newLength && File(it.path).length() == it.newLength })
        val surviving = cut.parts.first { it.oldLength > it.newLength && File(it.path).length() == it.oldLength }
        // No rollback once one physical part was discarded.
        val refusedRollback = recovered.rollbackPendingCut(parts.first(), dest)
        assertTrue(refusedRollback.toString(), refusedRollback is LowSpaceRecoveryResult.Refused)
        val victim = File(surviving.path)
        val offset = surviving.oldLength - 1
        val original = RandomAccessFile(victim, "rw").use { f ->
            f.seek(offset)
            val b = f.read()
            f.seek(offset)
            f.write(b xor 1)
            b
        }
        val sizes = parts.map(File::length)
        val tampered = recovered.resumePendingJob()
        assertTrue(tampered.toString(), tampered is LowSpaceRunResult.Failed)
        assertEquals(sizes, parts.map(File::length))
        RandomAccessFile(victim, "rw").use { f -> f.seek(offset); f.write(original) }
        val result = recovered.resumePendingJob()
        assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
        assertOutput(dest, count)
        assertPlaceholders(parts)
        assertEquals(null, recovered.loadPendingJob())
    }

    @Test fun separatelyMountedVolumeNeverCreditsItsReclaimedBytesToDestination() {
        val shm = File("/dev/shm")
        assumeTrue(shm.isDirectory && shm.canWrite())
        val other = Files.createTempDirectory(shm.toPath(), "molt-explicit-test-").toFile()
        try {
            val count = 70
            val parts = split(zipBytes(count), other)
            assumeTrue(directNamedIdentity(parts.first()).device != directNamedIdentity(parts.last()).device)
            val dest = tmp.newFolder("out")
            val journal = tmp.newFolder("journal")
            val e = engine(journal, parts)
            val plan = e.inspect(parts.first(), dest, availableBytesOverride = 0)
            assertTrue(plan.toString(), plan.eligible)
            assertFalse(plan.fitsLowSpace)
            // A proved dense anchor member may contribute, but no other
            // device can ever fund the forecast.
            assertTrue(plan.savedPeakBytes in 0L..parts.first().length())
            val result = e.run(parts.first(), dest)
            assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
            assertOutput(dest, count)
            assertPlaceholders(parts)
        } finally {
            other.deleteRecursively()
        }
    }

    @Test fun dottedZipOnNonAnchorDeviceResumesOnlyUnderTheRecordedDirectory() {
        val shm = File("/dev/shm")
        assumeTrue(shm.isDirectory && shm.canWrite())
        val other = Files.createTempDirectory(shm.toPath(), "molt-mapped-wal-").toFile()
        try {
            val parts = split(zipBytes(70), other)
            assumeTrue(directNamedIdentity(parts.first()).device != directNamedIdentity(parts.last()).device)
            val journal = tmp.newFolder("mapped-journal")
            val out = File(other, "new/output") // fresh destination does not exist
            val engine = engine(journal, parts)
            val plan = engine.inspect(parts.first(), out)
            assertTrue(plan.toString(), plan.eligible)
            // If the OS exposes a third device, it cannot be funded by either selected one.
            val third = File("/proc")
            if (third.isDirectory && (Files.getAttribute(third.toPath(), "unix:dev") as Number).toLong() !in
                parts.map { directNamedIdentity(it).device }) {
                assertEquals(LowSpaceFailure.DIFFERENT_VOLUME, engine.inspect(parts.first(), third).failure)
            }
            engine.afterSplitPartSyncObserver = { throw IOException("stop between physical cuts") }
            assertTrue(engine.run(parts.first(), out) is LowSpaceRunResult.Failed)
            val recovery = LowSpaceZipEngine(journal)
            val job = checkNotNull(recovery.loadPendingJob())
            assertEquals(MoltRecoveryStage.CUT_INTENT, job.recoveryStage)
            assertEquals(MoltSplitArchiveAccess.directoryIdentity(out).toString(), job.mappedOutputId)
            assertNull(recordedMoltDestinationIssue(job))
            val state = File(journal, "low-space-zip.state")
            val originalState = state.readBytes()
            val raw = originalState.copyOfRange(65, originalState.size)
            val props = java.util.Properties().apply { load(raw.inputStream()) }
            assertEquals("7", props.getProperty("version"))
            val before = parts.map { sha256Hex(it.readBytes()) }
            fun refused() {
                val r = recovery.resumePendingJob(expectedArchive = parts.first(), expectedDestination = out)
                assertTrue(r.toString(), r is LowSpaceRunResult.Failed)
                assertEquals(before, parts.map { sha256Hex(it.readBytes()) })
            }
            // Legacy WALs did not bind a non-anchor destination. A valid
            // legacy checksum is not authority to adopt today's mounted disk.
            props.setProperty("version", "6")
            props.remove("mappedOutput")
            val legacy = ByteArrayOutputStream().apply { props.store(this, null) }.toByteArray()
            state.writeBytes((sha256Hex(legacy) + "\n").toByteArray() + legacy)
            refused()
            state.writeBytes(originalState)
            // Even exact output bytes on the same device in a substituted
            // directory cannot retire the next physical part.
            val saved = File(other, "saved-output")
            Files.move(out.toPath(), saved.toPath())
            assertTrue(saved.copyRecursively(out))
            assertEquals(MoltRecoveryIssue.DIFFERENT_VOLUME, recordedMoltDestinationIssue(job))
            refused()
            assertArrayEquals(originalState, state.readBytes())
            check(out.deleteRecursively())
            Files.move(saved.toPath(), out.toPath())
            val result = recovery.resumePendingJob()
            assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
            assertOutput(out, 70)
            assertPlaceholders(parts)
        } finally {
            other.deleteRecursively()
        }
    }

    private fun onNonAnchorDevice(check: (File) -> Unit) {
        val shm = File("/dev/shm")
        assumeTrue(shm.isDirectory && shm.canWrite())
        val other = Files.createTempDirectory(shm.toPath(), "molt-mapped-vendor-").toFile()
        try {
            assumeTrue(MoltSplitArchiveAccess.directoryIdentity(tmp.root.canonicalFile).device !=
                MoltSplitArchiveAccess.directoryIdentity(other).device)
            check(other)
        } finally {
            other.deleteRecursively()
        }
    }

    @Test fun finalCleanupRetainsTheMappedJournalIfOutputIsSubstitutedAfterTheLastCut() = onNonAnchorDevice { other ->
        val parts = split(zipBytes(24), other)
        val out = File(other, "out")
        val original = File(other, "original")
        val journal = tmp.newFolder("final-mapped-wal")
        val interrupted = engine(journal, parts).run(parts.first(), out, onProgress = { progress ->
            if (progress.phase == LowSpacePhase.CLEANING && !original.exists()) {
                Files.move(out.toPath(), original.toPath())
                assertTrue(original.copyRecursively(out))
            }
        })
        assertTrue(interrupted.toString(), interrupted is LowSpaceRunResult.Failed)
        assertEquals(LowSpaceFailure.DIFFERENT_VOLUME, (interrupted as LowSpaceRunResult.Failed).failure)
        val recovery = LowSpaceZipEngine(journal)
        val job = checkNotNull(recovery.loadPendingJob())
        assertEquals(0, job.remainingEntries)
        assertEquals(MoltRecoveryStage.COMMITTED_REMAINDER, job.recoveryStage)
        assertPlaceholders(parts)
        assertEquals(22L, parts.first().length())
        check(out.deleteRecursively())
        Files.move(original.toPath(), out.toPath())
        val done = recovery.resumePendingJob()
        assertTrue(done.toString(), done is LowSpaceRunResult.Completed)
        assertOutput(out, 24)
        assertNull(recovery.loadPendingJob())
    }

    @Test fun realSevenZFixtureAcrossExplicitDirectoriesPreservesOutputBytes() = vendorSevenZ(null)

    @Test fun realSevenZFixtureWritesToANonAnchorDevice() = onNonAnchorDevice(::vendorSevenZ)

    private fun vendorSevenZ(other: File?) {
        assumeTrue(RustBridge.isLoaded())
        val raw = checkNotNull(javaClass.getResourceAsStream("/molt/mtime-filetime.7z")).use { it.readBytes() }
        // Both the start header and final index span source directories.
        val parts = (raw.indices step 13).mapIndexed { i, offset ->
            File(if (other != null && i % 2 != 0) other else tmp.newFolder("seven-$i"), "protected.7z." + (i + 1).toString().padStart(3, '0')).also {
                it.writeBytes(raw.copyOfRange(offset, minOf(raw.size, offset + 13)))
            }
        }
        val dest = if (other == null) tmp.newFolder("out") else File(other, "out")
        val journal = tmp.newFolder("journal")
        val e = engine(journal, parts)
        val result = e.run(parts.first(), dest)
        assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
        listOf("future", "normal", "odd", "past").forEach {
            assertArrayEquals("$it-proof".toByteArray(), File(dest, "$it.txt").readBytes())
        }
        assertEquals(listOf(13L, 13L, 8L) + List(parts.size - 3) { 0L }, parts.map(File::length))
    }

    @Test fun realVendorRar5MultipartFixtureAcrossExplicitDirectoriesAndResume() = vendorRar(null)

    @Test fun realVendorRar5ResumesOnANonAnchorDevice() = onNonAnchorDevice(::vendorRar)

    private fun vendorRar(other: File?) {
        val raw = checkNotNull(javaClass.getResourceAsStream("/molt/native-rar5-store-volumes.bin")).use { it.readBytes() }
        // Existing vendor-created volume fixture; no re-encoding or guessing.
        val parts = (raw.indices step 4096).mapIndexed { i, offset ->
            File(if (other != null && i % 2 != 0) other else tmp.newFolder("rar-$i"), "archive.part" + (i + 1).toString().padStart(2, '0') + ".rar").also {
                it.writeBytes(raw.copyOfRange(offset, minOf(raw.size, offset + 4096)))
            }
        }
        val dest = if (other == null) tmp.newFolder("out") else File(other, "out")
        val journal = tmp.newFolder("journal")
        val e = engine(journal, parts)
        assertTrue(e.inspect(parts.first(), dest).eligible)
        var pause = false
        val result = e.run(parts.first(), dest, onProgress = {
            if (it.phase == LowSpacePhase.SHRINKING) pause = true
        }, isCancelled = { pause })
        assertTrue(result.toString(), result is LowSpaceRunResult.Paused)
        val recovered = LowSpaceZipEngine(journal).resumePendingJob()
        assertTrue(recovered.toString(), recovered is LowSpaceRunResult.Completed)
        repeat(70) { i ->
            val expected = (0 until 64).flatMap { j ->
                MessageDigest.getInstance("SHA-256").digest("Molt native RAR volume $i:$j".toByteArray()).asIterable()
            }.toByteArray()
            assertArrayEquals(expected, File(dest, "item-" + i.toString().padStart(2, '0') + ".bin").readBytes())
        }
        assertPlaceholders(parts)
    }

    @Test fun genuineClassicZipAcrossMountedDevicesKeepsAnchorAccountingAndResumes() = mixedClassicZip(false)

    @Test fun genuineClassicZipCanResumeOnTheDeviceOfANumberedPart() = mixedClassicZip(true)

    private fun mixedClassicZip(nonAnchor: Boolean) {
        val shm = File("/dev/shm")
        assumeTrue(shm.isDirectory && shm.canWrite())
        val other = Files.createTempDirectory(shm.toPath(), "molt-classic-mount-").toFile()
        try {
            val root = tmp.newFolder("vendor-fixture")
            val anchor = MoltClassicZipTest.fixture(root)
            val originalParts = MoltClassicZipAccess.discover(anchor)
            assumeTrue(directNamedIdentity(anchor).device != directNamedIdentity(File(other, "probe").also { it.createNewFile() }).device)
            val parts = originalParts.dropLast(1).map { source ->
                File(other, source.name).also { source.copyTo(it); check(source.delete()) }
            } + anchor
            val id = directMoltNamedIdentity(anchor, null, parts)
            val vector = checkNotNull(parseMoltVolumeIdentity(id))
            val dest = if (nonAnchor) File(other, "out") else tmp.newFolder("out")
            val journal = tmp.newFolder("journal")
            val e = LowSpaceZipEngine(journal, expectedDirectIdentity = id, explicitVolumePaths = parts,
                expectedVolumeLengths = vector.namedPhysicalLengths(anchor))
            val plan = e.inspect(anchor, dest)
            assertTrue(plan.toString(), plan.eligible)
            val bound = parts.filter { directNamedIdentity(it).device == directNamedIdentity(if (nonAnchor) parts.first() else anchor).device }
                .sumOf(File::length)
            assertTrue(plan.savedPeakBytes in 0L..bound)
            var pause = false
            val stopped = e.run(anchor, dest, onProgress = {
                if (it.phase == LowSpacePhase.SHRINKING) pause = true
            }, isCancelled = { pause })
            assertTrue(stopped.toString(), stopped is LowSpaceRunResult.Paused)
            val completed = LowSpaceZipEngine(journal).resumePendingJob()
            assertTrue(completed.toString(), completed is LowSpaceRunResult.Completed)
            MoltClassicZipTest.verifyAll(dest)
            assertTrue(parts.all(File::isFile))
            assertEquals(4L, parts.first().length())
            assertTrue(parts.drop(1).dropLast(1).all { it.length() == 0L })
        } finally {
            other.deleteRecursively()
        }
    }

    @Test fun explicitClassicSelectionRejectsSymlinkAnchorEvenWithoutSiblings() {
        val parts = classicParts()
        val anchor = parts.last()
        val alias = File(tmp.newFolder("alias"), anchor.name)
        Files.createSymbolicLink(alias.toPath(), anchor.toPath())
        val before = parts.map { it.readBytes() }
        val destination = tmp.newFolder("destination")
        val engine = LowSpaceZipEngine(tmp.newFolder("journal"), explicitVolumePaths = parts)
        val plan = engine.inspect(alias, destination)
        assertFalse(plan.toString(), plan.eligible)
        assertEquals(LowSpaceFailure.SOURCE_CHANGED, plan.failure)
        parts.forEachIndexed { i, part -> assertArrayEquals(before[i], part.readBytes()) }
        assertTrue(destination.listFiles().orEmpty().isEmpty())
    }

    private fun classicParts(): List<File> {
        val raw = zipBytes(3)
        val b = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        val eocd = raw.size - 22
        val cd = b.getInt(eocd + 16)
        val firstEnd = 30 + b.getShort(26) + b.getShort(28) + payload(0).size
        var at = cd
        repeat(3) { i ->
            val offset = b.getInt(at + 42)
            val disk = if (i == 0) 0 else 1
            b.putShort(at + 34, disk.toShort())
            b.putInt(at + 42, if (disk == 0) offset + 4 else offset - firstEnd)
            at += 46 + b.getShort(at + 28) + b.getShort(at + 30) + b.getShort(at + 32)
        }
        assertEquals(eocd, at)
        b.putShort(eocd + 4, 2)
        b.putShort(eocd + 6, 2)
        b.putShort(eocd + 8, 3)
        b.putInt(eocd + 16, 0)
        return listOf(
            "classic.z01" to (byteArrayOf(0x50, 0x4b, 0x07, 0x08) + raw.copyOfRange(0, firstEnd)),
            "classic.z02" to raw.copyOfRange(firstEnd, cd),
            "classic.zip" to raw.copyOfRange(cd, raw.size)
        ).mapIndexed { i, (name, data) ->
            File(tmp.newFolder("classic-$i"), name).also { it.writeBytes(data) }
        }
    }

    @Test fun explicitConventionalZipUsesDiskRelativeRecordsAcrossDirectories() {
        val parts = classicParts()
        val anchor = parts.last()
        val dest = tmp.newFolder("out")
        val journal = tmp.newFolder("journal")
        val identity = MoltClassicZipAccess.explicitIdentity(anchor, parts).toString()
        val e = LowSpaceZipEngine(journal, expectedDirectIdentity = identity, explicitVolumePaths = parts,
            expectedVolumeLengths = checkNotNull(parseMoltVolumeIdentity(identity)).namedPhysicalLengths(anchor))
        val plan = e.inspect(anchor, dest)
        assertTrue(plan.toString(), plan.eligible)
        val result = e.run(anchor, dest)
        assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
        assertOutput(dest, 3)
        assertTrue(parts.all(File::isFile))
        assertEquals(4L, parts.first().length()) // Mandatory split marker remains.
        assertEquals(0L, parts[1].length())
        assertEquals(22L, parts.last().length())
    }
}


/** Standalone host harness: the first JVM halts immediately after a synced
 * physical source-volume truncation. A separate JVM resumes from only the
 * private WAL. This is intentionally not a Gradle subprocess dependency. */
object MoltExplicitVolumeCrashRunner {
    private const val COUNT = 70
    private const val CAPACITY = 128 * 1024
    private fun bytes(index: Int) = ByteArray(8192) { (index * 7 + it).toByte() }

    @JvmStatic fun main(args: Array<String>) {
        require(args.size >= 2)
        val root = File(args[1]).canonicalFile
        val journal = File(root, "journal")
        when (args[0]) {
            "cut", "cut-mapped" -> {
                require(args.size == 3)
                val other = File(args[2]).canonicalFile
                check(root.isDirectory && other.isDirectory && root.listFiles()!!.isEmpty() && other.listFiles()!!.isEmpty())
                val dest = File(if (args[0] == "cut-mapped") other else root, "out")
                check(journal.mkdir() && dest.mkdir())
                val firstDir = File(root, "first").also { check(it.mkdir()) }
                val raw = ByteArrayOutputStream().apply {
                    ZipOutputStream(this).use { zip ->
                        repeat(COUNT) { i ->
                            val data = bytes(i)
                            val entry = ZipEntry("entry-$i.bin")
                            entry.method = ZipEntry.STORED
                            entry.size = data.size.toLong()
                            entry.compressedSize = entry.size
                            entry.crc = CRC32().apply { update(data) }.value
                            zip.putNextEntry(entry)
                            zip.write(data)
                            zip.closeEntry()
                        }
                    }
                }.toByteArray()
                val parts = raw.indices.step(CAPACITY).mapIndexed { index, offset ->
                    File(if (index == 0) firstDir else other, "set.zip." + (index + 1).toString().padStart(3, '0')).also {
                        it.writeBytes(raw.copyOfRange(offset, minOf(raw.size, offset + CAPACITY)))
                    }
                }
                check(directNamedIdentity(parts.first()).device != directNamedIdentity(parts.last()).device)
                val id = directMoltNamedIdentity(parts.first(), null, parts)
                val lengths = checkNotNull(parseMoltVolumeIdentity(id)).namedPhysicalLengths(parts.first())
                val engine = LowSpaceZipEngine(journal, expectedDirectIdentity = id, explicitVolumePaths = parts,
                    expectedVolumeLengths = lengths)
                check(engine.inspect(parts.first(), dest).eligible)
                engine.afterSplitPartSyncObserver = { Runtime.getRuntime().halt(81) }
                error("Expected process halt, got " + engine.run(parts.first(), dest))
            }
            "recover" -> {
                val engine = LowSpaceZipEngine(journal)
                val pending = checkNotNull(engine.loadPendingJob())
                val dest = File(pending.destDir)
                if (dest.parentFile != root) check(pending.mappedOutputId == MoltSplitArchiveAccess.directoryIdentity(dest).toString())
                val vector = checkNotNull(parseMoltVolumeIdentity(checkNotNull(pending.sourceIdentity)))
                val parts = vector.paths(File(pending.archivePath))
                check(vector.devices.size > 1)
                val cut = checkNotNull(LowSpaceZipJournal(journal).pendingRecord()?.split)
                check(cut.parts.any { it.oldLength > it.newLength && File(it.path).length() == it.newLength })
                check(cut.parts.any { it.oldLength > it.newLength && File(it.path).length() == it.oldLength })
                val result = engine.resumePendingJob()
                check(result is LowSpaceRunResult.Completed) { result }
                check(engine.loadPendingJob() == null)
                check(parts.first().length() == 22L && parts.drop(1).all { it.isFile && it.length() == 0L })
                repeat(COUNT) { i -> check(File(dest, "entry-$i.bin").readBytes().contentEquals(bytes(i))) }
                println("Recovered $COUNT outputs across ${vector.devices.size} devices, ${parts.size - 1} empty placeholders")
            }
            else -> error("Unknown command")
        }
    }
}
