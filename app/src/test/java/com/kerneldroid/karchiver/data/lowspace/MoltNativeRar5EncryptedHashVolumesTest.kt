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
import java.security.MessageDigest
import java.util.zip.CRC32

class MoltNativeRar5EncryptedHashVolumesTest {
    @get:Rule val tmp = TemporaryFolder()
    private val capacity = 16384
    private fun password() = "molt-test".toCharArray()
    private fun name(i: Int) = "item-${i.toString().padStart(2, '0')}.bin"

    private fun payload(i: Int, store: Boolean): ByteArray {
        val random = (0 until 196).flatMap { j ->
            MessageDigest.getInstance("SHA-256").digest("Molt native compressed volume $i:$j".toByteArray()).asIterable()
        }.toByteArray()
        val data = random + "Native RAR5 split compressed member proof.\n".repeat(100).toByteArray().copyOf(8192 - random.size)
        return if (store && i == 0) data + "xyz".toByteArray() else data
    }

    /** Actual vendor RAR 7.30, -p -htb -s- -qo- -v16384b:
     * independently compressed (-m3) and padded Store (-m0). */
    private fun parts(store: Boolean = false): List<File> {
        val kind = if (store) "store" else "compressed"
        val raw = checkNotNull(javaClass.getResourceAsStream("/molt/native-rar5-encrypted-hash-$kind-volumes.bin"))
            .use { it.readBytes() }
        val directory = tmp.newFolder()
        return (raw.indices step capacity).mapIndexed { i, offset ->
            val suffix = (i + 1).toString().padStart(if (store) 1 else 2, '0')
            File(directory, "archive.part$suffix.rar").apply {
                writeBytes(raw.copyOfRange(offset, minOf(raw.size, offset + capacity)))
            }
        }
    }

    private fun assertExact(parts: List<File>, ids: List<DirectSourceIdentity>, bytes: List<ByteArray>) {
        assertEquals(ids, parts.map(::directNamedIdentity))
        parts.forEachIndexed { i, part -> assertArrayEquals(part.name, bytes[i], part.readBytes()) }
    }

    private fun parse(parts: List<File>) = MoltSplitArchiveAccess.open(parts.first(), false).use {
        MoltRar5Volumes.parse(it, capacity.toLong(), LowSpaceLimits())
    }

    @Test fun actualEncryptedHashCompressedSetRequiresPasswordAndResumes() {
        assumeTrue(RustBridge.isLoaded())
        val parts = parts()
        val layout = parse(parts)
        assertEquals(70, layout.entries.size)
        assertTrue(layout.entries.all { it.encrypted && it.crc32 == null })
        assertTrue(layout.entries.any { e -> e.rarStoredParts!!.any { it.packedHash != null } })
        val ids = parts.map(::directNamedIdentity); val original = parts.map(File::readBytes)
        val dest = tmp.newFolder(); val journal = tmp.newFolder()
        val engine = LowSpaceZipEngine(journal)
        val plan = engine.inspect(parts.first(), dest)
        assertTrue(plan.toString(), plan.eligible && plan.requiresPassword)
        for (bad in listOf(null, "wrong".toCharArray())) {
            val result = engine.run(parts.first(), dest, false, password = bad)
            assertTrue(result.toString(), result is LowSpaceRunResult.Failed)
            assertEquals(if (bad == null) LowSpaceFailure.PASSWORD_REQUIRED else LowSpaceFailure.WRONG_PASSWORD,
                (result as LowSpaceRunResult.Failed).failure)
            assertExact(parts, ids, original)
            assertTrue(dest.walkTopDown().none(File::isFile))
        }
        var pause = false
        val first = engine.run(parts.first(), dest, false, password = password(), onProgress = {
            if (it.phase == LowSpacePhase.SHRINKING) pause = true
        }, isCancelled = { pause })
        assertTrue(first.toString(), first is LowSpaceRunResult.Paused)
        assertEquals(64, (first as LowSpaceRunResult.Paused).filesDone)
        assertEquals(6, engine.inspect(parts.first(), dest).fileCount)
        val remaining = parts.map(File::readBytes)
        val wrong = LowSpaceZipEngine(journal).resumePendingJob(password = "wrong".toCharArray(),
            expectedArchive = parts.first(), expectedDestination = dest)
        assertTrue(wrong.toString(), wrong is LowSpaceRunResult.Failed)
        assertExact(parts, ids, remaining)
        val done = LowSpaceZipEngine(journal).resumePendingJob(password = password(),
            expectedArchive = parts.first(), expectedDestination = dest)
        assertTrue(done.toString(), done is LowSpaceRunResult.Completed)
        assertEquals(ids, parts.map(::directNamedIdentity))
        assertTrue(parts.drop(1).all { it.length() == 0L })
        repeat(70) { i -> assertArrayEquals(name(i), payload(i, false), File(dest, name(i)).readBytes()) }
    }

    @Test fun encryptedHashStorePreservesUnalignedPlaintextExactly() {
        assumeTrue(RustBridge.isLoaded())
        val parts = parts(true)
        val layout = parse(parts)
        assertEquals(10, layout.entries.size)
        assertTrue(layout.entries.all { it.encrypted && it.crc32 == null })
        assertTrue(layout.entries.any { it.rarStoredParts!!.size > 1 })
        assertEquals(8195L, layout.entries.first().size)
        val dest = tmp.newFolder()
        val result = LowSpaceZipEngine(tmp.newFolder()).run(parts.first(), dest, false, password = password())
        assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
        assertTrue(parts.drop(1).all { it.length() == 0L })
        repeat(10) { i -> assertArrayEquals(name(i), payload(i, true), File(dest, name(i)).readBytes()) }
    }

    private enum class Alteration { PACKED_CIPHERTEXT, SPLIT_SALT, FINAL_KEYED_HASH }

    @Test fun encryptedHashProfileRejectsPackedAndKeyedHashCorruptionAndInconsistentSalt() {
        assumeTrue(RustBridge.isLoaded())
        for (alteration in Alteration.entries) {
            val parts = parts(true)
            val members = parse(parts).entries
            val entry = if (alteration == Alteration.FINAL_KEYED_HASH)
                members.last { it.rarStoredParts!!.size == 1 }
            else members.last { member -> member.rarStoredParts!!.any { it.packedHash != null && it.length > 0 } }
            val part = entry.rarStoredParts!!.first()
            val offset = if (alteration == Alteration.PACKED_CIPHERTEXT) part.offset else entry.memberStartOffset
            RandomAccessFile(parts[(offset / capacity).toInt()], "rw").use { io ->
                val physical = offset % capacity
                io.seek(physical)
                if (alteration == Alteration.PACKED_CIPHERTEXT) {
                    val value = io.read(); io.seek(physical); io.write(value xor 0x20)
                } else {
                    val header = ByteArray((entry.dataOffset - entry.memberStartOffset).toInt())
                    io.readFully(header)
                    var at = 4
                    fun vint(): Int {
                        var result = 0
                        for (shift in 0..28 step 7) {
                            val byte = header[at++].toInt() and 255
                            result = result or ((byte and 127) shl shift)
                            if (byte < 128) return result
                        }
                        error("fixture vint")
                    }
                    vint(); assertEquals(2, vint()); val flags = vint()
                    if (flags and 1 != 0) vint()
                    if (flags and 2 != 0) vint()
                    val fileFlags = vint(); vint(); vint()
                    if (fileFlags and 2 != 0) at += 4
                    assertEquals(0, fileFlags and 4)
                    vint(); vint(); val nameLength = vint(); at += nameLength
                    var changed = false
                    while (at < header.size) {
                        val length = vint(); val stop = at + length
                        val type = vint()
                        if (type == 1 && alteration == Alteration.SPLIT_SALT) {
                            assertEquals(0, vint()); assertEquals(1, vint()); at++ // power
                            header[at] = (header[at].toInt() xor 0x20).toByte()
                            changed = true
                        }
                        if (type == 2 && alteration == Alteration.FINAL_KEYED_HASH) {
                            assertEquals(0, vint()); assertEquals(32, stop - at)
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
            val altered = parts.map(File::readBytes); val ids = parts.map(::directNamedIdentity)
            val dest = tmp.newFolder()
            val result = LowSpaceZipEngine(tmp.newFolder()).run(parts.first(), dest, false, password = password())
            assertTrue("$alteration: $result", result is LowSpaceRunResult.Failed)
            val expected = when (alteration) {
                Alteration.PACKED_CIPHERTEXT -> setOf(LowSpaceFailure.VERIFY_FAILED)
                Alteration.SPLIT_SALT -> setOf(LowSpaceFailure.BAD_FORMAT)
                Alteration.FINAL_KEYED_HASH -> setOf(LowSpaceFailure.VERIFY_FAILED, LowSpaceFailure.WRONG_PASSWORD)
            }
            assertTrue("$alteration: $result", (result as LowSpaceRunResult.Failed).failure in expected)
            assertExact(parts, ids, altered)
            assertTrue(dest.walkTopDown().none(File::isFile))
        }
    }

    @Test fun interruptedEncryptedHashCutRequiresCurrentPasswordAndRecovers() {
        assumeTrue(RustBridge.isLoaded())
        // The small padded Store corpus exercises genuine hash-only
        // ciphertext fragments with bounded test KDF work.
        for (partial in listOf(false, true)) {
            val parts = parts(true); val source = parts.first(); val ids = parts.map(::directNamedIdentity)
            val dest = tmp.newFolder(); val journal = tmp.newFolder()
            MoltSplitArchiveAccess.open(source, true).use { access ->
                val layout = MoltRar5Volumes.parse(access, capacity.toLong(), LowSpaceLimits())
                val remaining = 5
                val boundary = layout.entries[remaining].memberStartOffset
                val marker = MoltRar5Volumes.endHeader
                val oldSize = access.length; val newSize = boundary + marker.size
                val outputs = layout.entries.drop(remaining).map { member ->
                    val data = payload(member.relativePath.substring(5, 7).toInt(), true)
                    FileOutputStream(File(dest, member.relativePath)).use { out -> out.write(data); out.fd.sync() }
                    CutOutput(member.relativePath, false, data.size.toLong(), sha256Hex(data))
                }
                val oldPatch = LowSpaceZipFormat.readBytes(access, boundary, marker.size)
                val suffix = LowSpaceZipFormat.readBytes(access, newSize, (oldSize - newSize).toInt())
                val cut = access.captureCut(oldSize, newSize) {}
                val intent = CutIntent(archivePath = source.absolutePath, destDir = dest.absolutePath, sourceId = access.identity,
                    deleteEmptyZip = false, boundary = boundary, oldSize = oldSize, newSize = newSize,
                    oldFileSha = sha256Hex(oldPatch), newFileSha = sha256Hex(marker), suffixSha = sha256Hex(suffix),
                    remainingEntries = remaining, filesDone = outputs.size, filesTotal = 10, reclaimedBytes = oldSize - newSize,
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
                val result = LowSpaceZipEngine(journal).resumePendingJob(password = bad,
                    expectedArchive = source, expectedDestination = dest)
                assertTrue(result.toString(), result is LowSpaceRunResult.Failed)
                assertExact(parts, ids, interrupted)
            }
            val done = LowSpaceZipEngine(journal).resumePendingJob(password = password(),
                expectedArchive = source, expectedDestination = dest)
            assertTrue(done.toString(), done is LowSpaceRunResult.Completed)
            assertEquals(ids, parts.map(::directNamedIdentity))
            assertTrue(parts.drop(1).all { it.length() == 0L })
            repeat(10) { i -> assertArrayEquals(name(i), payload(i, true), File(dest, name(i)).readBytes()) }
        }
    }
}
