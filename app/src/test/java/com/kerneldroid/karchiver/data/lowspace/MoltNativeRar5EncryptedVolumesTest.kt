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
import java.io.RandomAccessFile
import java.util.zip.CRC32
import java.security.MessageDigest

class MoltNativeRar5EncryptedVolumesTest {
    @get:Rule val tmp = TemporaryFolder()
    private val capacity = 16384
    private fun password() = "molt-test".toCharArray()

    private fun name(i: Int) = "item-${i.toString().padStart(2, '0')}.bin"
    private fun payload(i: Int): ByteArray {
        val random = (0 until 196).flatMap { j ->
            MessageDigest.getInstance("SHA-256").digest("Molt native compressed volume $i:$j".toByteArray()).asIterable()
        }.toByteArray()
        return random + "Native RAR5 split compressed member proof.\n".repeat(100).toByteArray().copyOf(8192 - random.size)
    }

    /** Actual vendor RAR 7.30, visible -p with -s- -qo- -v16384b,
     * independently compressed (-m3) and padded Store (-m0). */
    private fun parts(store: Boolean = false): List<File> {
        val kind = if (store) "store" else "compressed"
        val bytes = checkNotNull(javaClass.getResourceAsStream("/molt/native-rar5-encrypted-$kind-volumes.bin")).use {
            it.readBytes()
        }
        val folder = tmp.newFolder()
        return (bytes.indices step capacity).mapIndexed { i, offset ->
            val suffix = (i + 1).toString().padStart(if (store) 1 else 2, '0')
            File(folder, "archive.part$suffix.rar").apply {
                writeBytes(bytes.copyOfRange(offset, minOf(bytes.size, offset + capacity)))
            }
        }
    }

    private fun assertExact(parts: List<File>, ids: List<DirectSourceIdentity>, expected: List<ByteArray>) {
        assertEquals(ids, parts.map(::directNamedIdentity))
        parts.forEachIndexed { i, part -> assertArrayEquals(part.name, expected[i], part.readBytes()) }
    }

    @Test fun actualEncryptedNativeCompressedSetRequiresCredentialAndResumesExactly() {
        assumeTrue(RustBridge.isLoaded())
        val parts = parts()
        val source = parts.first()
        val identity = parts.map(::directNamedIdentity)
        val before = parts.map(File::readBytes)
        val dest = tmp.newFolder()
        val journal = tmp.newFolder()
        val engine = LowSpaceZipEngine(journal)
        val plan = engine.inspect(source, dest)
        assertTrue(plan.toString(), plan.eligible && plan.requiresPassword && plan.fileCount == 70)
        for (bad in listOf(null, "wrong".toCharArray())) {
            val result = engine.run(source, dest, false, password = bad)
            assertTrue(result.toString(), result is LowSpaceRunResult.Failed)
            assertEquals(if (bad == null) LowSpaceFailure.PASSWORD_REQUIRED else LowSpaceFailure.WRONG_PASSWORD,
                (result as LowSpaceRunResult.Failed).failure)
            assertExact(parts, identity, before)
            assertTrue(dest.walkTopDown().none(File::isFile))
        }
        var pause = false
        val first = engine.run(source, dest, false, password = password(), onProgress = {
            if (it.phase == LowSpacePhase.SHRINKING) pause = true
        }, isCancelled = { pause })
        assertTrue(first.toString(), first is LowSpaceRunResult.Paused)
        assertEquals(64, (first as LowSpaceRunResult.Paused).filesDone)
        assertEquals(6, engine.inspect(source, dest).fileCount)
        val remaining = parts.map(File::readBytes)
        val wrong = LowSpaceZipEngine(journal).resumePendingJob(
            password = "wrong".toCharArray(), expectedArchive = source, expectedDestination = dest)
        assertTrue(wrong.toString(), wrong is LowSpaceRunResult.Failed)
        assertExact(parts, identity, remaining)
        val done = LowSpaceZipEngine(journal).resumePendingJob(
            password = password(), expectedArchive = source, expectedDestination = dest)
        assertTrue(done.toString(), done is LowSpaceRunResult.Completed)
        assertEquals(identity, parts.map(::directNamedIdentity))
        assertTrue(parts.drop(1).all { it.length() == 0L })
        repeat(70) { i -> assertArrayEquals(name(i), payload(i), File(dest, name(i)).readBytes()) }
    }

    @Test fun actualEncryptedStoreIncludesUnalignedPlaintextAndArbitraryPhysicalSplit() {
        assumeTrue(RustBridge.isLoaded())
        val parts = parts(store = true)
        val dest = tmp.newFolder()
        val engine = LowSpaceZipEngine(tmp.newFolder())
        val parsed = MoltSplitArchiveAccess.open(parts.first(), false).use {
            MoltRar5Volumes.parse(it, capacity.toLong(), LowSpaceLimits())
        }
        assertEquals(10, parsed.entries.size)
        assertTrue(parsed.entries.all { it.encrypted })
        assertTrue(parsed.entries.any { it.rarStoredParts!!.size > 1 })
        assertEquals(8195L, parsed.entries.first().size)
        val result = engine.run(parts.first(), dest, false, password = password())
        assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
        repeat(10) { i ->
            assertArrayEquals(name(i), payload(i) + if (i == 0) "xyz".toByteArray() else byteArrayOf(),
                File(dest, name(i)).readBytes())
        }
        assertTrue(parts.drop(1).all { it.length() == 0L })
    }

    @Test fun damagedCiphertextAndInconsistentSplitEncryptionRejectBeforeAnyOutput() {
        assumeTrue(RustBridge.isLoaded())
        for (metadata in listOf(false, true)) {
            val parts = parts()
            val source = parts.first()
            val entry = MoltSplitArchiveAccess.open(source, false).use {
                MoltRar5Volumes.parse(it, capacity.toLong(), LowSpaceLimits()).entries.last { e ->
                    e.rarStoredParts!!.any { fragment -> fragment.packedCrc != null && fragment.length > 0L }
                }
            }
            val part = entry.rarStoredParts!!.first()
            val offset = if (metadata) entry.memberStartOffset else part.offset
            RandomAccessFile(parts[(offset / capacity).toInt()], "rw").use { io ->
                val physical = offset % capacity
                io.seek(physical)
                if (!metadata) {
                    val value = io.read(); io.seek(physical); io.write(value xor 0x20)
                } else {
                    // Change a salt byte in one split record and recompute
                    // its correct header CRC. The other fragment's exact
                    // encryption metadata must independently reject it.
                    val header = ByteArray((entry.dataOffset - entry.memberStartOffset).toInt())
                    io.readFully(header)
                    var at = 4
                    fun vint(): Int {
                        var value = 0
                        for (shift in 0..28 step 7) {
                            val byte = header[at++].toInt() and 255
                            value = value or ((byte and 127) shl shift)
                            if (byte < 128) return value
                        }
                        error("fixture vint")
                    }
                    vint(); assertEquals(2, vint())
                    val flags = vint()
                    if (flags and 1 != 0) vint()
                    if (flags and 2 != 0) vint()
                    val fileFlags = vint()
                    vint(); vint()
                    if (fileFlags and 2 != 0) at += 4
                    if (fileFlags and 4 != 0) at += 4
                    vint(); vint(); val nameBytes = vint(); at += nameBytes
                    var changed = false
                    while (at < header.size) {
                        val length = vint(); val stop = at + length
                        if (vint() == 1) {
                            assertEquals(0, vint()); assertEquals(1, vint()); at++ // power
                            header[at] = (header[at].toInt() xor 0x40).toByte()
                            changed = true
                        }
                        at = stop
                    }
                    assertTrue(changed)
                    val crc = CRC32().apply { update(header, 4, header.size - 4) }.value
                    repeat(4) { i -> header[i] = (crc ushr (8 * i)).toByte() }
                    io.seek(physical); io.write(header)
                }
            }
            val altered = parts.map(File::readBytes)
            val ids = parts.map(::directNamedIdentity)
            val dest = tmp.newFolder()
            val result = LowSpaceZipEngine(tmp.newFolder()).run(source, dest, false, password = password())
            assertTrue(result.toString(), result is LowSpaceRunResult.Failed)
            assertEquals(if (metadata) LowSpaceFailure.BAD_FORMAT else LowSpaceFailure.VERIFY_FAILED,
                (result as LowSpaceRunResult.Failed).failure)
            assertExact(parts, ids, altered)
            assertTrue(dest.walkTopDown().none(File::isFile))
        }
    }

    @Test fun alteredFinalKeyedChecksumIsNotAcceptedWithCorrectPassword() {
        assumeTrue(RustBridge.isLoaded())
        val parts = parts()
        val source = parts.first()
        val entry = MoltSplitArchiveAccess.open(source, false).use {
            MoltRar5Volumes.parse(it, capacity.toLong(), LowSpaceLimits()).entries.last { member ->
                member.rarStoredParts!!.size == 1
            }
        }
        RandomAccessFile(parts[(entry.memberStartOffset / capacity).toInt()], "rw").use { io ->
            val physical = entry.memberStartOffset % capacity
            val header = ByteArray((entry.dataOffset - entry.memberStartOffset).toInt())
            io.seek(physical); io.readFully(header)
            var at = 4
            fun vint(): Int {
                var value = 0
                for (shift in 0..28 step 7) {
                    val byte = header[at++].toInt() and 255
                    value = value or ((byte and 127) shl shift)
                    if (byte < 128) return value
                }
                error("fixture vint")
            }
            vint(); assertEquals(2, vint()); val flags = vint()
            if (flags and 1 != 0) vint()
            if (flags and 2 != 0) vint()
            val fileFlags = vint(); vint(); vint()
            if (fileFlags and 2 != 0) at += 4
            assertEquals(4, fileFlags and 4)
            // Preserve ciphertext, salt, IV, password check and structure;
            // only the final keyed checksum is wrong.
            header[at] = (header[at].toInt() xor 0x40).toByte()
            val crc = CRC32().apply { update(header, 4, header.size - 4) }.value
            repeat(4) { i -> header[i] = (crc ushr (8 * i)).toByte() }
            io.seek(physical); io.write(header)
        }
        val altered = parts.map(File::readBytes)
        val ids = parts.map(::directNamedIdentity)
        val dest = tmp.newFolder()
        val result = LowSpaceZipEngine(tmp.newFolder()).run(source, dest, false, password = password())
        assertTrue(result.toString(), result is LowSpaceRunResult.Failed)
        assertTrue(result.toString(), (result as LowSpaceRunResult.Failed).failure in
            setOf(LowSpaceFailure.VERIFY_FAILED, LowSpaceFailure.WRONG_PASSWORD))
        assertExact(parts, ids, altered)
        assertTrue(dest.walkTopDown().none(File::isFile))
    }

    @Test fun tornAndPartiallyRetiredEncryptedCutRequiresRealCredentialBeforeFurtherMutation() {
        assumeTrue(RustBridge.isLoaded())
        for (partial in listOf(false, true)) {
            val parts = parts()
            val ids = parts.map(::directNamedIdentity)
            val source = parts.first()
            val dest = tmp.newFolder()
            val journal = tmp.newFolder()
            MoltSplitArchiveAccess.open(source, true).use { access ->
                val layout = MoltRar5Volumes.parse(access, capacity.toLong(), LowSpaceLimits())
                val remaining = 40
                val boundary = layout.entries[remaining].memberStartOffset
                val marker = MoltRar5Volumes.endHeader
                val oldSize = access.length
                val newSize = boundary + marker.size
                val outputs = layout.entries.drop(remaining).map { member ->
                    val data = payload(member.relativePath.substring(5, 7).toInt())
                    FileOutputStream(File(dest, member.relativePath)).use { out -> out.write(data); out.fd.sync() }
                    CutOutput(member.relativePath, false, data.size.toLong(), sha256Hex(data))
                }
                val oldPatch = LowSpaceZipFormat.readBytes(access, boundary, marker.size)
                val suffix = LowSpaceZipFormat.readBytes(access, newSize, (oldSize - newSize).toInt())
                val cut = access.captureCut(oldSize, newSize) {}
                val intent = CutIntent(archivePath = source.absolutePath, destDir = dest.absolutePath, sourceId = access.identity,
                    deleteEmptyZip = false, boundary = boundary, oldSize = oldSize, newSize = newSize,
                    oldFileSha = sha256Hex(oldPatch), newFileSha = sha256Hex(marker), suffixSha = sha256Hex(suffix),
                    remainingEntries = remaining, filesDone = outputs.size, filesTotal = 70, reclaimedBytes = oldSize - newSize,
                    patch = marker, oldPatch = oldPatch, formatKind = LowSpaceFormatKind.RAR, outputs = outputs,
                    cumulativeOutputBytes = outputs.sumOf { it.length }, split = cut)
                LowSpaceZipJournal(journal).saveIntent(intent)
                access.writeFully(boundary, marker, 0, if (partial) marker.size else 4)
                access.sync()
                if (partial) {
                    var calls = 0
                    try {
                        access.truncateVerified(cut, oldSize, newSize) {
                            if (++calls == 2) throw IOException("interrupted volume retirement")
                        }
                        fail("Expected interrupted physical retirement")
                    } catch (e: IOException) { assertEquals("interrupted volume retirement", e.message) }
                }
            }
            val interrupted = parts.map(File::readBytes)
            for (bad in listOf(null, "wrong".toCharArray())) {
                val result = LowSpaceZipEngine(journal).resumePendingJob(
                    password = bad, expectedArchive = source, expectedDestination = dest)
                assertTrue(result.toString(), result is LowSpaceRunResult.Failed)
                assertExact(parts, ids, interrupted)
            }
            val done = LowSpaceZipEngine(journal).resumePendingJob(
                password = password(), expectedArchive = source, expectedDestination = dest)
            assertTrue(done.toString(), done is LowSpaceRunResult.Completed)
            assertEquals(ids, parts.map(::directNamedIdentity))
            assertTrue(parts.drop(1).all { it.length() == 0L })
            repeat(70) { i -> assertArrayEquals(name(i), payload(i), File(dest, name(i)).readBytes()) }
        }
    }
}
