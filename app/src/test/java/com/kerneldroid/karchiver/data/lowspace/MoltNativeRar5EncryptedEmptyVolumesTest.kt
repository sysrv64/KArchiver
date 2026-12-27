package com.kerneldroid.karchiver.data.lowspace

import com.kerneldroid.karchiver.data.RustBridge
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.zip.CRC32

class MoltNativeRar5EncryptedEmptyVolumesTest {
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

    private enum class Profile(val file: String, val packedEmpty: Long) {
        STORE_CRC("m0-crc", 0), STORE_HASH("m0-blake", 0),
        COMPRESSED_CRC("m3-crc", 16), COMPRESSED_HASH("m3-blake", 16)
    }

    /** Genuine vendor RAR 7.30 fixtures: -p [-htb] -m0/-m3
     * -s- -qo- -v16384b. One empty file then ten nonempty files. */
    private fun parts(profile: Profile): List<File> {
        val raw = checkNotNull(javaClass.getResourceAsStream("/molt/native-rar5-empty-${profile.file}.bin"))
            .use { it.readBytes() }
        val folder = tmp.newFolder()
        return (raw.indices step capacity).mapIndexed { i, offset ->
            File(folder, "archive.part${i + 1}.rar").apply {
                writeBytes(raw.copyOfRange(offset, minOf(raw.size, offset + capacity)))
            }
        }
    }

    private fun parse(parts: List<File>) = MoltSplitArchiveAccess.open(parts.first(), false).use {
        MoltRar5Volumes.parse(it, capacity.toLong(), LowSpaceLimits())
    }

    private fun assertExact(parts: List<File>, ids: List<DirectSourceIdentity>, bytes: List<ByteArray>) {
        assertEquals(ids, parts.map(::directNamedIdentity))
        parts.forEachIndexed { i, part -> assertArrayEquals(part.name, bytes[i], part.readBytes()) }
    }

    @Test fun actualStockZeroOutputMustAuthenticateCurrentCredentialForAllFourProfiles() {
        assumeTrue(RustBridge.isLoaded())
        for (profile in Profile.entries) {
            val parts = parts(profile); val ids = parts.map(::directNamedIdentity); val before = parts.map(File::readBytes)
            val layout = parse(parts)
            // The zero-output encrypted member is the first global preflight
            // member. Thus an incorrect password cannot rely on another
            // nonempty member's verification to make this test pass.
            val empty = layout.entries.first()
            assertEquals("empty.bin", empty.relativePath)
            assertEquals(0L, empty.size)
            assertTrue(empty.encrypted && !empty.isDirectory)
            assertEquals(1, empty.rarStoredParts!!.size)
            assertEquals(profile.packedEmpty, empty.rarStoredParts!!.sumOf { it.length })
            // Isolate the empty record through the exact real native reader.
            MoltSplitArchiveAccess.open(parts.first(), false).use { source ->
                for (bad in listOf(null, "wrong".toByteArray())) {
                    try {
                        MoltRar5Volumes.stream(source, empty, ByteArray(65536), {}, { _, _, _ ->
                            fail("Empty output must have no payload")
                        }, bad)
                        fail("$profile: wrong credential accepted")
                    } catch (e: LowSpaceException) {
                        assertEquals(if (bad == null) LowSpaceFailure.PASSWORD_REQUIRED else LowSpaceFailure.WRONG_PASSWORD,
                            e.failure)
                    }
                }
            }
            val dest = tmp.newFolder()
            val engine = LowSpaceZipEngine(tmp.newFolder())
            for (bad in listOf(null, "wrong".toCharArray())) {
                val result = engine.run(parts.first(), dest, false, password = bad)
                assertTrue("$profile: $result", result is LowSpaceRunResult.Failed)
                assertExact(parts, ids, before)
                assertTrue(dest.walkTopDown().none(File::isFile))
            }
            val result = engine.run(parts.first(), dest, false, password = password())
            assertTrue("$profile: $result", result is LowSpaceRunResult.Completed)
            assertTrue(File(dest, "empty.bin").isFile)
            assertEquals(0L, File(dest, "empty.bin").length())
            repeat(10) { i -> assertArrayEquals(name(i), payload(i), File(dest, name(i)).readBytes()) }
            assertEquals(ids, parts.map(::directNamedIdentity))
            assertTrue(parts.drop(1).all { it.length() == 0L })
        }
    }

    @Test fun emptyRegularRejectsSentinelVerifierAndAlteredKeyedChecksum() {
        assumeTrue(RustBridge.isLoaded())
        for (profile in listOf(Profile.STORE_CRC, Profile.STORE_HASH)) for (sentinel in listOf(true, false)) {
            val parts = parts(profile); val entry = parse(parts).entries.first()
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
                var changed = false
                if (fileFlags and 4 != 0) {
                    if (!sentinel) {
                        header[at] = (header[at].toInt() xor 0x40).toByte()
                        changed = true
                    }
                    at += 4
                }
                vint(); vint(); val nameLength = vint(); at += nameLength
                while (at < header.size) {
                    val length = vint(); val stop = at + length; val type = vint()
                    if (type == 1 && sentinel) {
                        assertEquals(0, vint()); assertEquals(3, vint()); at++ // power
                        at += 32 // salt and IV
                        assertEquals(12, stop - at)
                        header.fill(0, at, at + 8)
                        MessageDigest.getInstance("SHA-256").digest(ByteArray(8)).copyInto(header, at + 8, 0, 4)
                        changed = true
                    }
                    if (type == 2 && !sentinel) {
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
            val ids = parts.map(::directNamedIdentity); val altered = parts.map(File::readBytes)
            val dest = tmp.newFolder()
            val result = LowSpaceZipEngine(tmp.newFolder()).run(parts.first(), dest, false, password = password())
            assertTrue("$profile sentinel=$sentinel $result", result is LowSpaceRunResult.Failed)
            assertExact(parts, ids, altered)
            assertTrue(dest.walkTopDown().none(File::isFile))
        }
    }

    @Test fun compressedEmptyCiphertextMustBeDecodedAndVerifiedEvenForZeroOutput() {
        assumeTrue(RustBridge.isLoaded())
        for (profile in listOf(Profile.COMPRESSED_CRC, Profile.COMPRESSED_HASH)) {
            val parts = parts(profile)
            val entry = parse(parts).entries.first()
            val fragment = entry.rarStoredParts!!.single()
            assertEquals(16L, fragment.length)
            // Leave header, verifier and keyed empty checksum intact.
            // A decoder must not simply authenticate the credential and
            // return zero bytes without validating compressed ciphertext.
            RandomAccessFile(parts[(fragment.offset / capacity).toInt()], "rw").use { io ->
                val offset = fragment.offset % capacity
                io.seek(offset); val b = io.read(); io.seek(offset); io.write(b xor 0x80)
            }
            val ids = parts.map(::directNamedIdentity); val altered = parts.map(File::readBytes)
            val dest = tmp.newFolder()
            val result = LowSpaceZipEngine(tmp.newFolder()).run(parts.first(), dest, false, password = password())
            assertTrue("$profile $result", result is LowSpaceRunResult.Failed)
            assertExact(parts, ids, altered)
            assertTrue(dest.walkTopDown().none(File::isFile))
        }
    }

    @Test fun encryptedEmptyOldSizeRedoRequiresCredentialAndRollbackRemainsByteExact() {
        assumeTrue(RustBridge.isLoaded())
        for (rollback in listOf(false, true)) {
            val parts = parts(Profile.STORE_HASH); val source = parts.first()
            val ids = parts.map(::directNamedIdentity); val original = parts.map(File::readBytes)
            val dest = tmp.newFolder(); val journal = tmp.newFolder()
            MoltSplitArchiveAccess.open(source, true).use { access ->
                val layout = MoltRar5Volumes.parse(access, capacity.toLong(), LowSpaceLimits())
                val boundary = layout.rarEmptyBoundary; val marker = MoltRar5Volumes.endHeader
                val oldSize = access.length; val newSize = boundary + marker.size
                val outputs = layout.entries.map { member ->
                    val data = if (member.size == 0L) byteArrayOf() else payload(member.relativePath.substring(5, 7).toInt())
                    FileOutputStream(File(dest, member.relativePath)).use { out -> out.write(data); out.fd.sync() }
                    CutOutput(member.relativePath, false, data.size.toLong(), sha256Hex(data))
                }
                val oldPatch = LowSpaceZipFormat.readBytes(access, boundary, marker.size)
                val suffix = LowSpaceZipFormat.readBytes(access, newSize, (oldSize - newSize).toInt())
                val intent = CutIntent(archivePath = source.absolutePath, destDir = dest.absolutePath, sourceId = access.identity,
                    deleteEmptyZip = false, boundary = boundary, oldSize = oldSize, newSize = newSize,
                    oldFileSha = sha256Hex(oldPatch), newFileSha = sha256Hex(marker), suffixSha = sha256Hex(suffix),
                    remainingEntries = 0, filesDone = outputs.size, filesTotal = outputs.size, reclaimedBytes = oldSize - newSize,
                    patch = marker, oldPatch = oldPatch, formatKind = LowSpaceFormatKind.RAR, outputs = outputs,
                    cumulativeOutputBytes = outputs.sumOf { it.length }, split = access.captureCut(oldSize, newSize) {})
                LowSpaceZipJournal(journal).saveIntent(intent)
                access.writeFully(boundary, marker, 0, 4); access.sync()
            }
            val torn = parts.map(File::readBytes)
            for (bad in listOf(null, "wrong".toCharArray())) {
                val result = LowSpaceZipEngine(journal).resumePendingJob(password = bad,
                    expectedArchive = source, expectedDestination = dest)
                assertTrue(result.toString(), result is LowSpaceRunResult.Failed)
                assertExact(parts, ids, torn)
            }
            if (rollback) {
                assertTrue(LowSpaceZipEngine(journal).rollbackPendingCut(source, dest) is LowSpaceRecoveryResult.RolledBack)
                assertExact(parts, ids, original)
            } else {
                val result = LowSpaceZipEngine(journal).resumePendingJob(password = password(),
                    expectedArchive = source, expectedDestination = dest)
                assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
                assertEquals(ids, parts.map(::directNamedIdentity))
                assertTrue(parts.drop(1).all { it.length() == 0L })
                assertTrue(File(dest, "empty.bin").isFile && File(dest, "empty.bin").length() == 0L)
            }
        }
    }
}
