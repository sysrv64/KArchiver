package com.kerneldroid.karchiver.data.lowspace

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class MoltSfxZipTest {
    @get:Rule val tmp = TemporaryFolder()

    // Synthetic PE headers and one bounded raw section; never execute the prefix.
    private fun stub(): ByteArray {
        val bytes = ByteArray(1024)
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        b.putShort(0, 0x5a4d).putInt(60, 128)
        b.putInt(128, 0x00004550).putShort(132, 0x8664.toShort()).putShort(134, 1)
        b.putShort(148, 240).putShort(152, 0x020b)
        val section = 128 + 24 + 240
        b.putInt(section + 16, 512).putInt(section + 20, 512)
        "opaque executable prefix".toByteArray().copyInto(bytes, 512)
        return bytes
    }

    private fun payload(index: Int) = "member-data-$index".toByteArray()

    private fun prefixedZip(prefix: ByteArray, count: Int, absoluteOffsets: Boolean): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            repeat(count) { index ->
                zip.putNextEntry(ZipEntry("part-$index.txt"))
                zip.write(payload(index))
                zip.closeEntry()
            }
        }
        val raw = out.toByteArray()
        if (absoluteOffsets) {
            val b = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
            val eocd = raw.size - 22
            val cd = b.getInt(eocd + 16)
            var at = cd
            repeat(count) {
                assertEquals(0x02014b50, b.getInt(at))
                b.putInt(at + 42, b.getInt(at + 42) + prefix.size)
                at += 46 + (b.getShort(at + 28).toInt() and 0xffff) +
                    (b.getShort(at + 30).toInt() and 0xffff) + (b.getShort(at + 32).toInt() and 0xffff)
            }
            assertEquals(eocd, at)
            b.putInt(eocd + 16, cd + prefix.size)
        }
        return prefix + raw
    }

    private fun zip64Archive(prefix: ByteArray, count: Int, absoluteOffsets: Boolean): ByteArray {
        val classic = prefixedZip(prefix, count, absoluteOffsets)
        val end = classic.size - 22
        val b = ByteBuffer.wrap(classic).order(ByteOrder.LITTLE_ENDIAN)
        val cdSize = b.getInt(end + 12).toLong()
        val cdOffset = b.getInt(end + 16).toLong()
        val storedEnd = end.toLong() - if (absoluteOffsets) 0L else prefix.size.toLong()
        val zip64 = ByteBuffer.allocate(76).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0x06064b50).putLong(44L).putShort(45).putShort(45)
            .putInt(0).putInt(0).putLong(count.toLong()).putLong(count.toLong()).putLong(cdSize).putLong(cdOffset)
            .putInt(0x07064b50).putInt(0).putLong(storedEnd).putInt(1).array()
        b.putShort(end + 8, 0xffff.toShort()).putShort(end + 10, 0xffff.toShort())
        b.putInt(end + 12, -1).putInt(end + 16, -1)
        return classic.copyOfRange(0, end) + zip64 + classic.copyOfRange(end, classic.size)
    }

    private fun source(bytes: ByteArray) = object : RandomAccessSource {
        override val length = bytes.size.toLong()
        override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
            bytes.copyInto(buffer, dstOffset, offset.toInt(), offset.toInt() + count)
        }
        override fun close() = Unit
    }

    private fun distinctZip(name: String, size: Int): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            val data = ByteArray(size).also { java.util.Random(name.hashCode().toLong()).nextBytes(it) }
            zip.putNextEntry(ZipEntry(name).apply {
                method = ZipEntry.STORED
                this.size = data.size.toLong()
                crc = java.util.zip.CRC32().apply { update(data) }.value
            })
            zip.write(data)
            zip.closeEntry()
        }
        return out.toByteArray()
    }

    @Test fun refusesCompetingNonemptyZipIndexesInsidePeOverlayBeforeAnyCut() {
        val largeFirst = distinctZip("first.dat", 80 * 1024)
        val largeSecond = distinctZip("second.dat", 96 * 1024)
        val smallSecond = distinctZip("inside-comment", 64)
        val crossName = "window-crossing"
        val crossFirst = distinctZip(crossName, 65535 - (distinctZip(crossName, 0).size - 22))
        assertEquals(65535, crossFirst.size - 22)
        val commentOuter = prefixedZip(stub(), 1, false).also {
            ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putShort(it.size - 2, smallSecond.size.toShort())
        } + smallSecond
        val cases = listOf(
            largeFirst + largeSecond,
            largeFirst + largeFirst,
            stub() + largeFirst + largeSecond,
            stub() + largeFirst + ByteArray(19) + largeSecond,
            stub() + crossFirst + largeSecond,
            prefixedZip(stub() + largeFirst, 1, true),
            zip64Archive(stub(), 1, false) + largeSecond,
            zip64Archive(stub(), 1, true) + largeSecond,
            stub() + largeFirst + zip64Archive(byteArrayOf(), 1, false),
            commentOuter
        )
        for ((i, bytes) in cases.withIndex()) {
            val file = tmp.newFile("joined-$i.zip").apply { writeBytes(bytes) }
            val dest = tmp.newFolder()
            val journal = tmp.newFolder()
            val engine = LowSpaceZipEngine(journal)
            assertFalse("Joined index $i must not be eligible", engine.inspect(file, dest).eligible)
            assertTrue("Joined index $i must be refused", engine.run(file, dest) is LowSpaceRunResult.Failed)
            assertArrayEquals("Joined index $i source", bytes, file.readBytes())
            assertTrue(dest.listFiles()!!.isEmpty())
            assertEquals(LowSpacePendingStatus.None, engine.pendingJobStatus())
        }
    }

    @Test fun reversibleLegacyJoinedOverlayCutCanOnlyBeRolledBack() {
        val prefix = stub() + distinctZip("earlier.bin", 80 * 1024)
        val original = prefixedZip(prefix, 1, false)
        val archive = tmp.newFile("joined-old-wal.zip").apply { writeBytes(original) }
        val dest = tmp.newFolder()
        val output = File(dest, "part-0.txt").apply { writeBytes(payload(0)) }
        val journal = tmp.newFolder()
        // The older structural parser admitted the last ZIP with the earlier
        // archive treated as opaque prefix. Construct exactly its reversible cut.
        val parsed = LowSpaceZipFormat.parse(source(original))
        val patch = parsed.buildTrailer(0)
        val newSize = prefix.size + patch.size
        val before = original.copyOfRange(prefix.size, newSize)
        val intent = CutIntent(
            archive.canonicalPath, dest.canonicalPath, directNamedIdentity(archive.canonicalFile).toString(),
            false, prefix.size.toLong(), original.size.toLong(), newSize.toLong(), sha256Hex(before),
            sha256Hex(patch), sha256Hex(original.copyOfRange(newSize, original.size)),
            0, 1, 1, (original.size - newSize).toLong(), patch, before, LowSpaceFormatKind.ZIP,
            listOf(CutOutput(output.name, false, output.length(), sha256Hex(payload(0))))
        )
        LowSpaceZipJournal(journal).saveIntent(intent)
        RandomAccessFile(archive, "rw").use {
            it.seek(prefix.size.toLong())
            it.write(patch, 0, patch.size / 2)
            it.fd.sync()
        }
        val torn = archive.readBytes()
        val engine = LowSpaceZipEngine(journal)
        val failed = engine.resumePendingJob(expectedArchive = archive, expectedDestination = dest)
        assertTrue(failed.toString(), failed is LowSpaceRunResult.Failed)
        assertEquals(LowSpaceFailure.NON_CONTIGUOUS, (failed as LowSpaceRunResult.Failed).failure)
        assertArrayEquals(torn, archive.readBytes())
        assertEquals(LowSpaceRecoveryResult.RolledBack, engine.rollbackPendingCut(archive, dest))
        assertArrayEquals(original, archive.readBytes())
        assertArrayEquals(payload(0), output.readBytes())
        assertEquals(LowSpacePendingStatus.None, engine.pendingJobStatus())
    }

    @Test fun peOverlayProbeBudgetFailsClosedWithoutUnboundedCandidateReads() {
        val opaque = ByteArray(4096 * 2).apply {
            repeat(1025) { i -> ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN).putInt(i * 4, 0x06054b50) }
        }
        val original = prefixedZip(stub() + opaque, 1, false)
        val archive = tmp.newFile("probe-flood.exe").apply { writeBytes(original) }
        val dest = File(tmp.root, "probe-flood-output")
        val engine = LowSpaceZipEngine(tmp.newFolder())
        assertFalse(engine.inspect(archive, dest).eligible)
        assertTrue(engine.run(archive, dest) is LowSpaceRunResult.Failed)
        assertFalse(dest.exists())
        assertArrayEquals(original, archive.readBytes())
    }

    @Test fun peOverlayWithFalseOrEmptyEndRecordIsNotACompetingArchive() {
        val fakeEnd = ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN).putInt(0x06054b50).array()
        val fakeNonempty = fakeEnd.clone().also {
            ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN)
                .putShort(8, 1).putShort(10, 1).putInt(12, 46).putInt(16, 0)
        }
        val prefix = stub() + ByteArray(80) { 0x55 } + fakeEnd + fakeNonempty + byteArrayOf(1, 2, 3)
        val image = prefixedZip(prefix, 1, false)
        val archive = tmp.newFile("opaque-overlay.exe").apply { writeBytes(image) }
        val dest = tmp.newFolder()
        val engine = LowSpaceZipEngine(tmp.newFolder())
        assertTrue(engine.inspect(archive, dest).eligible)
        val result = engine.run(archive, dest)
        assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
        assertArrayEquals(prefix, archive.readBytes().copyOf(prefix.size))
        assertArrayEquals(payload(0), File(dest, "part-0.txt").readBytes())
    }

    @Test fun executableSelectionIsReadOnlyAndRequiresARealPeZipPayload() {
        val prefix = stub()
        val original = prefixedZip(prefix, 2, absoluteOffsets = false)
        val archive = tmp.newFile("payload.exe").apply { writeBytes(original) }
        val proof = probeMoltSfx(archive)
        assertNotNull(proof)
        assertEquals(archive.canonicalFile, proof!!.archive)
        assertEquals(directNamedIdentity(archive.canonicalFile).toString(), proof.sourceIdentity)
        assertArrayEquals(original, archive.readBytes())
        assertFalse(LowSpaceFormatDetector.supportsName(archive.name))
        assertNull(probeMoltSfx(archive, isCancelled = { true }))
        val symlink = File(tmp.root, "alias.exe")
        Files.createSymbolicLink(symlink.toPath(), archive.toPath())
        assertNull(probeMoltSfx(symlink))

        // The engine revalidates the profile; direct API calls cannot skip the probe guard.
        val dest = File(tmp.root, "sfx-output")
        val engine = LowSpaceZipEngine(tmp.newFolder(), expectedDirectIdentity = proof.sourceIdentity)
        val plan = engine.inspect(archive, dest)
        assertTrue(plan.eligible)
        assertTrue(plan.retainsArchiveMetadata)
        assertTrue(plan.hasExecutablePrefix)
        val result = engine.run(archive, dest, deleteEmptyZip = true)
        assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
        assertFalse((result as LowSpaceRunResult.Completed).deletedEmptyZip)
        assertTrue(archive.exists())
        assertArrayEquals(prefix, archive.readBytes().copyOf(prefix.size))
        repeat(2) { index -> assertArrayEquals(payload(index), File(dest, "part-$index.txt").readBytes()) }
    }

    @Test fun fakeExecutablesCannotBeInspectedOrCreateOutputPaths() {
        val fake = listOf(
            "ordinary executable".toByteArray(),
            stub(),
            prefixedZip(ByteArray(0), 1, absoluteOffsets = false),
            prefixedZip(ByteArray(1024) { 0x55 }, 1, absoluteOffsets = false),
            prefixedZip(stub().also { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(128 + 24 + 240 + 16, 2048) }, 1, absoluteOffsets = false)
        )
        for ((index, bytes) in fake.withIndex()) {
            val archive = tmp.newFile("fake-$index.exe").apply { writeBytes(bytes) }
            val dest = File(tmp.root, "fake-out-$index")
            assertNull(probeMoltSfx(archive))
            val engine = LowSpaceZipEngine(tmp.newFolder())
            assertFalse(engine.inspect(archive, dest).eligible)
            assertTrue(engine.run(archive, dest) is LowSpaceRunResult.Failed)
            assertFalse(dest.exists())
            assertArrayEquals(bytes, archive.readBytes())
        }
    }

    @Test fun changedExecutableIdentityNeverReusesTheReadOnlySelection() {
        val archive = tmp.newFile("selection.exe").apply { writeBytes(prefixedZip(stub(), 1, false)) }
        val proof = checkNotNull(probeMoltSfx(archive))
        val original = File(tmp.root, "old-selection.exe")
        Files.move(archive.toPath(), original.toPath())
        archive.writeBytes(prefixedZip(stub(), 2, false))
        val replacement = archive.readBytes()
        val dest = File(tmp.root, "changed-output")
        val engine = LowSpaceZipEngine(tmp.newFolder(), expectedDirectIdentity = proof.sourceIdentity)
        assertFalse(engine.inspect(archive, dest).eligible)
        assertTrue(engine.run(archive, dest) is LowSpaceRunResult.Failed)
        assertFalse(dest.exists())
        assertArrayEquals(replacement, archive.readBytes())
    }

    @Test fun declaredAuthenticodeSecurityDirectoryAndAmbiguousOptionalHeadersRefuseFreshCuts() {
        // Synthetic PE declarations only; no executable is run or signed here.
        for (is64 in listOf(false, true)) {
            val unsigned = stub()
            val optionalOffset = 128 + 24
            val directoryStart = if (is64) 112 else 96
            val countOffset = optionalOffset + directoryStart - 4
            val securityOffset = optionalOffset + directoryStart + 4 * 8
            ByteBuffer.wrap(unsigned).order(ByteOrder.LITTLE_ENDIAN)
                .putShort(optionalOffset, if (is64) 0x20b.toShort() else 0x10b.toShort())
                .putInt(countOffset, 16)
            val valid = tmp.newFile("unsigned-$is64.exe").apply {
                writeBytes(prefixedZip(unsigned, 1, absoluteOffsets = false))
            }
            assertNotNull(probeMoltSfx(valid))
            val invalid = listOf(
                unsigned.copyOf().also { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN)
                    .putInt(securityOffset, 800).putInt(securityOffset + 4, 32) },
                unsigned.copyOf().also { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN)
                    .putInt(securityOffset + 4, 32) },
                unsigned.copyOf().also { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN)
                    .putInt(countOffset, Int.MAX_VALUE) },
                unsigned.copyOf().also { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN)
                    .putInt(countOffset, 0).putInt(securityOffset, 800) }
            )
            for ((index, prefix) in invalid.withIndex()) for (ext in listOf("exe", "zip")) {
                val original = prefixedZip(prefix, 1, absoluteOffsets = false)
                val archive = tmp.newFile("signed-$is64-$index.$ext").apply { writeBytes(original) }
                val dest = File(tmp.root, "signed-out-$is64-$index-$ext")
                val engine = LowSpaceZipEngine(tmp.newFolder())
                assertNull(probeMoltSfx(archive))
                assertEquals(LowSpaceFailure.UNSUPPORTED_METHOD, engine.inspect(archive, dest).failure)
                val run = engine.run(archive, dest)
                assertTrue(run.toString(), run is LowSpaceRunResult.Failed)
                assertEquals(LowSpaceFailure.UNSUPPORTED_METHOD, (run as LowSpaceRunResult.Failed).failure)
                assertTrue(dest.listFiles().orEmpty().isEmpty())
                assertArrayEquals(original, archive.readBytes())
                assertEquals(LowSpacePendingStatus.None, engine.pendingJobStatus())
            }
        }
    }

    @Test fun preservesArchiveCommentsAndPrefixInBothSfxOffsetConventions() {
        val prefix = stub()
        val comment = "Archive metadata: словари/中文".toByteArray()
        val count = MoltBatchWindow.MAX_FILES + 1
        for (absolute in listOf(false, true)) for (zip64 in listOf(false, true)) {
            val base = if (zip64) zip64Archive(prefix, count, absolute) else prefixedZip(prefix, count, absolute)
            ByteBuffer.wrap(base).order(ByteOrder.LITTLE_ENDIAN).putShort(base.size - 2, comment.size.toShort())
            val archive = tmp.newFile("sfx-comment-$absolute-$zip64.zip").apply { writeBytes(base + comment) }
            val dest = tmp.newFolder()
            val engine = LowSpaceZipEngine(tmp.newFolder())
            var pause = false
            val result = engine.run(archive, dest, deleteEmptyZip = true, onProgress = {
                if (it.phase == LowSpacePhase.SHRINKING) pause = true
            }, isCancelled = { pause })
            assertTrue(result.toString(), result is LowSpaceRunResult.Paused)
            val retained = archive.readBytes()
            assertArrayEquals(prefix, retained.copyOf(prefix.size))
            val parsed = LowSpaceZipFormat.parse(source(retained))
            assertArrayEquals(comment, parsed.archiveComment)
            assertEquals(1, parsed.physicalEntries.size)
            assertEquals(zip64, parsed.usesZip64)
            val done = engine.resumePendingJob(expectedArchive = archive, expectedDestination = dest)
            assertTrue(done.toString(), done is LowSpaceRunResult.Completed)
            assertFalse((done as LowSpaceRunResult.Completed).deletedEmptyZip)
            val remainder = archive.readBytes()
            assertArrayEquals(prefix, remainder.copyOf(prefix.size))
            assertArrayEquals(comment, remainder.takeLast(comment.size).toByteArray())
            assertEquals((prefix.size + 22 + comment.size).toLong(), archive.length())
            ZipFile(archive).use { zip ->
                assertEquals(0, zip.size())
                assertEquals(comment.decodeToString(), zip.comment)
            }
            repeat(count) { index -> assertArrayEquals(payload(index), File(dest, "part-$index.txt").readBytes()) }
        }
    }

    @Test fun preservesTheExactPeStubAndBothZipOffsetConventionsAcrossCuts() {
        val prefix = stub()
        val count = MoltBatchWindow.MAX_FILES + 1
        for (absolute in listOf(false, true)) for (zip64 in listOf(false, true)) {
            val input = if (zip64) zip64Archive(prefix, count, absolute) else prefixedZip(prefix, count, absolute)
            val archive = tmp.newFile("sfx-$absolute-$zip64.zip").apply { writeBytes(input) }
            val dest = tmp.newFolder()
            val engine = LowSpaceZipEngine(tmp.newFolder())
            // JDK ZipFile cannot read an original prefixed ZIP64 with relative
            // locator offsets; the external Python zipfile oracle covers this
            // convention. For the other cases independently check in JDK.
            val jdkCompatible = !zip64 || absolute
            if (jdkCompatible) ZipFile(archive).use { assertEquals(count, it.size()) }
            val parsed = LowSpaceZipFormat.parse(source(archive.readBytes()))
            assertEquals(prefix.size.toLong(), parsed.leadingBytes)
            assertEquals(zip64, parsed.usesZip64)
            assertEquals(if (absolute) 0L else prefix.size.toLong(), parsed.offsetBase)
            val plan = engine.inspect(archive, dest)
            assertTrue(plan.toString(), plan.eligible)
            var pause = false
            val result = engine.run(archive, dest, onProgress = {
                if (it.phase == LowSpacePhase.SHRINKING) pause = true
            }, isCancelled = { pause })
            assertTrue(result.toString(), result is LowSpaceRunResult.Paused)
            assertArrayEquals(prefix, archive.readBytes().copyOf(prefix.size))
            val residual = LowSpaceZipFormat.parse(source(archive.readBytes()))
            assertEquals(zip64, residual.usesZip64)
            assertEquals(listOf("part-0.txt"), residual.physicalEntries.map { it.relativePath })
            assertEquals(parsed.offsetBase, residual.offsetBase)
            // The exact retained local record, including its descriptor, is never rewritten.
            val retainedEnd = parsed.physicalEntries[1].localOffset.toInt()
            assertArrayEquals(input.copyOf(retainedEnd), archive.readBytes().copyOf(retainedEnd))
            if (jdkCompatible) ZipFile(archive).use { zip ->
                assertEquals(1, zip.size())
                assertArrayEquals(payload(0), zip.getInputStream(zip.getEntry("part-0.txt")).readBytes())
            }
            val resumed = engine.resumePendingJob(expectedArchive = archive, expectedDestination = dest)
            assertTrue(resumed.toString(), resumed is LowSpaceRunResult.Completed)
            assertFalse((resumed as LowSpaceRunResult.Completed).deletedEmptyZip)
            assertArrayEquals(prefix, archive.readBytes().copyOf(prefix.size))
            assertEquals(prefix.size.toLong() + 22, archive.length())
            ZipFile(archive).use { assertEquals(0, it.size()) }
            assertEquals(LowSpaceFailure.EMPTY, engine.inspect(archive, dest).failure)
            repeat(count) { index -> assertArrayEquals(payload(index), File(dest, "part-$index.txt").readBytes()) }
        }
    }

    @Test fun recoversOrRollsBackAnInterruptedFinalSfxCutWithoutDiscardingItsStub() {
        for (absolute in listOf(false, true)) for (rollback in listOf(false, true)) for (zip64 in listOf(false, true)) {
            val prefix = stub()
            val comment = "Archive note: сохранение".toByteArray()
            val base = if (zip64) zip64Archive(prefix, 1, absolute) else prefixedZip(prefix, 1, absolute)
            ByteBuffer.wrap(base).order(ByteOrder.LITTLE_ENDIAN).putShort(base.size - 2, comment.size.toShort())
            val original = base + comment
            val archive = tmp.newFile("sfx-recovery-$absolute-$rollback-$zip64.zip").apply { writeBytes(original) }
            val dest = tmp.newFolder()
            val data = payload(0)
            val output = File(dest, "part-0.txt").apply { writeBytes(data) }
            val dir = tmp.newFolder()
            val parsed = LowSpaceZipFormat.parse(source(original))
            val patch = parsed.buildTrailer(0)
            val size = prefix.size + patch.size
            val beforePatch = original.copyOfRange(prefix.size, size)
            val id = "${Files.getAttribute(archive.toPath(), "unix:dev")}:${Files.getAttribute(archive.toPath(), "unix:ino")}"
            val intent = CutIntent(
                archive.canonicalPath, dest.canonicalPath, id, false, prefix.size.toLong(),
                original.size.toLong(), size.toLong(), sha256Hex(beforePatch), sha256Hex(patch),
                sha256Hex(original.copyOfRange(size, original.size)), 0, 1, 1,
                (original.size - size).toLong(), patch, beforePatch, LowSpaceFormatKind.ZIP,
                listOf(CutOutput(output.name, false, data.size.toLong(), sha256Hex(data)))
            )
            LowSpaceZipJournal(dir).saveIntent(intent)
            RandomAccessFile(archive, "rw").use { file ->
                file.seek(prefix.size.toLong())
                file.write(patch, 0, patch.size / 2)
            }
            val engine = LowSpaceZipEngine(dir)
            if (rollback) {
                assertEquals(LowSpaceRecoveryResult.RolledBack, engine.rollbackPendingCut(archive, dest))
                assertArrayEquals(original, archive.readBytes())
            } else {
                val recovered = engine.resumePendingJob(expectedArchive = archive, expectedDestination = dest)
                assertTrue(recovered.toString(), recovered is LowSpaceRunResult.Completed)
                assertFalse((recovered as LowSpaceRunResult.Completed).deletedEmptyZip)
                assertArrayEquals(prefix + patch, archive.readBytes())
                ZipFile(archive).use {
                    assertEquals(0, it.size())
                    assertEquals(comment.decodeToString(), it.comment)
                }
            }
            assertEquals(LowSpacePendingStatus.None, engine.pendingJobStatus())
            assertArrayEquals(data, output.readBytes())
        }
    }

    @Test fun refusesUnrecognizedOrOverlappingPrefixesWithoutChangingAnything() {
        val malformed = listOf(
            ByteArray(1024) { 0x55 },
            stub().also { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putInt(128 + 24 + 240 + 16, 2048) }
        )
        for ((index, prefix) in malformed.withIndex()) for (absolute in listOf(false, true)) {
            val original = prefixedZip(prefix, 1, absolute)
            val archive = tmp.newFile("bad-$index-$absolute.zip").apply { writeBytes(original) }
            val dest = tmp.newFolder()
            val engine = LowSpaceZipEngine(tmp.newFolder())
            assertFalse(engine.inspect(archive, dest).eligible)
            val result = engine.run(archive, dest)
            assertTrue(result.toString(), result is LowSpaceRunResult.Failed)
            assertArrayEquals(original, archive.readBytes())
            assertTrue(dest.listFiles()!!.isEmpty())
            assertEquals(LowSpacePendingStatus.None, engine.pendingJobStatus())
        }
    }
    @Test fun refusesAmbiguousPrefixedZip64OffsetBasesAndExtensibleEndRecords() {
        val prefix = stub()
        val relative = zip64Archive(prefix, 1, false)
        // Relative central directory with a locator pointing to a physical offset.
        val badBase = relative.copyOf().apply {
            val locator = size - 42
            ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN)
                .putLong(locator + 8, (locator - 56).toLong())
        }
        val absolute = zip64Archive(prefix, 1, true)
        val locator = absolute.size - 42
        val extensible = absolute.copyOf().apply {
            ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN).putLong(locator - 56 + 4, 48L)
        }.let { it.copyOfRange(0, locator) + ByteArray(4) + it.copyOfRange(locator, it.size) }
        val mismatchedClassic = relative.copyOf().apply {
            ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN).putInt(size - 22 + 16, 1)
        }
        for ((index, original) in listOf(badBase, extensible, mismatchedClassic).withIndex()) {
            val archive = tmp.newFile("bad-zip64-$index.zip").apply { writeBytes(original) }
            val dest = tmp.newFolder()
            val engine = LowSpaceZipEngine(tmp.newFolder())
            assertFalse(engine.inspect(archive, dest).eligible)
            assertTrue(engine.run(archive, dest) is LowSpaceRunResult.Failed)
            assertArrayEquals(original, archive.readBytes())
            assertTrue(dest.listFiles()!!.isEmpty())
            assertEquals(LowSpacePendingStatus.None, engine.pendingJobStatus())
        }
    }

    /** Single central-directory member with all four ZIP64 placeholder fields. */
    private fun zip64MemberDisk(prefix: ByteArray, disks: List<Int?>): ByteArray {
        val input = prefixedZip(prefix, 1, false)
        val oldEnd = input.size - 22
        val eocd = input.copyOfRange(oldEnd, input.size)
        val e = ByteBuffer.wrap(eocd).order(ByteOrder.LITTLE_ENDIAN)
        val cdOffset = e.getInt(16) + prefix.size
        val cd = input.copyOfRange(cdOffset, oldEnd)
        val b = ByteBuffer.wrap(cd).order(ByteOrder.LITTLE_ENDIAN)
        val packed = b.getInt(20).toLong()
        val raw = b.getInt(24).toLong()
        val local = b.getInt(42).toLong()
        val nameEnd = 46 + (b.getShort(28).toInt() and 0xffff)
        val extraSize = b.getShort(30).toInt() and 0xffff
        assertEquals(0, extraSize)
        val extra = ByteArrayOutputStream()
        for (disk in disks) {
            val length = if (disk == null) 24 else 28
            val field = ByteBuffer.allocate(4 + length).order(ByteOrder.LITTLE_ENDIAN)
                .putShort(1).putShort(length.toShort()).putLong(raw).putLong(packed).putLong(local)
            if (disk != null) field.putInt(disk)
            extra.write(field.array())
        }
        b.putInt(20, -1).putInt(24, -1).putInt(42, -1)
        b.putShort(30, extra.size().toShort()).putShort(34, 0xffff.toShort())
        val updated = cd.copyOfRange(0, nameEnd) + extra.toByteArray() + cd.copyOfRange(nameEnd, cd.size)
        e.putInt(12, updated.size)
        return input.copyOfRange(0, cdOffset) + updated + eocd
    }

    @Test fun acceptsOnlyZip64EntryDiskSentinelsThatExplicitlyResolveToDiskZero() {
        for ((index, prefix) in listOf(byteArrayOf(), stub()).withIndex()) {
            val file = tmp.newFile("disk-zero-$index.zip").apply { writeBytes(zip64MemberDisk(prefix, listOf(0))) }
            val dest = tmp.newFolder()
            val engine = LowSpaceZipEngine(tmp.newFolder())
            val plan = engine.inspect(file, dest)
            assertTrue(plan.toString(), plan.eligible)
            val result = engine.run(file, dest, deleteEmptyZip = false)
            assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
            assertArrayEquals(payload(0), File(dest, "part-0.txt").readBytes())
            assertArrayEquals(prefix, file.readBytes().copyOf(prefix.size))
            assertEquals(prefix.size.toLong() + 22, file.length())
        }
        for ((index, test) in listOf(
            listOf(1) to LowSpaceFailure.MULTI_VOLUME,
            listOf(null) to LowSpaceFailure.NOT_ZIP,
            listOf(0, 1) to LowSpaceFailure.NOT_ZIP
        ).withIndex()) {
            val (disks, failure) = test
            val original = zip64MemberDisk(stub(), disks)
            val file = tmp.newFile("invalid-disk-$index.zip").apply { writeBytes(original) }
            val dest = tmp.newFolder()
            val engine = LowSpaceZipEngine(tmp.newFolder())
            assertEquals(failure, engine.inspect(file, dest).failure)
            val result = engine.run(file, dest)
            assertTrue(result.toString(), result is LowSpaceRunResult.Failed)
            assertEquals(failure, (result as LowSpaceRunResult.Failed).failure)
            assertArrayEquals(original, file.readBytes())
            assertTrue(dest.listFiles()!!.isEmpty())
        }
        val malformed = zip64MemberDisk(stub(), listOf(0)).apply {
            val b = ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN)
            val end = size - 22
            val cd = end - b.getInt(end + 12)
            val nameSize = b.getShort(cd + 28).toInt() and 0xffff
            b.putShort(cd + 46 + nameSize + 2, 29) // declares more data than the extra field owns
        }
        val file = tmp.newFile("truncated-extra.zip").apply { writeBytes(malformed) }
        val dest = tmp.newFolder()
        val engine = LowSpaceZipEngine(tmp.newFolder())
        assertEquals(LowSpaceFailure.NOT_ZIP, engine.inspect(file, dest).failure)
        assertTrue(engine.run(file, dest) is LowSpaceRunResult.Failed)
        assertArrayEquals(malformed, file.readBytes())
        assertTrue(dest.listFiles()!!.isEmpty())
    }

}
