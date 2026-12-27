package com.kerneldroid.karchiver.data.lowspace

import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.zip.CRC32

class MoltRar5EmptyPasswordTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun vint(number: Int): ByteArray {
        var n = number
        return buildList<Byte> {
            do {
                val group = n and 127
                n = n ushr 7
                add((if (n == 0) group else 128 or group).toByte())
            } while (n != 0)
        }.toByteArray()
    }
    private fun header(data: ByteArray): ByteArray = (vint(data.size) + data).let {
        val crc = CRC32().apply { update(it) }.value
        ByteArray(4) { index -> (crc ushr (8 * index)).toByte() } + it
    }

    private fun unauthenticated(check: ByteArray?, packed: Int, method: Int = 0): ByteArray {
        val signature = byteArrayOf(82, 97, 114, 33, 26, 7, 1, 0)
        val encryption = byteArrayOf(1, 0, if (check == null) 0 else 1, 15) +
            ByteArray(32) { it.toByte() } + (check ?: byteArrayOf())
        val extra = vint(encryption.size) + encryption
        val name = "empty.txt".toByteArray()
        val record = byteArrayOf(2, 3) + vint(extra.size) + vint(packed) +
            byteArrayOf(4, 0, 32) + ByteArray(4) + vint(method shl 7) + byteArrayOf(0) +
            vint(name.size) + name + extra
        return signature + header(byteArrayOf(1, 0, 0)) + header(record) + ByteArray(packed) +
            LowSpaceRar5.endHeader
    }

    @Test fun refusesAnEmptyMemberWithNoPasswordEvidenceBeforeAnyPublication() {
        assumeTrue(LowSpaceRustBridge.isAvailable())
        val sentinel = ByteArray(8)
        val validSentinel = sentinel + sha256Digest().digest(sentinel).copyOf(4)
        val invalidNonzero = ByteArray(12).apply { this[0] = 1 }
        // Prior behavior accepted arbitrary passwords because no payload
        // data and an unkeyed CRC of zero can match for every key.
        for (check in listOf(null, validSentinel, invalidNonzero)) {
            for ((packed, method) in listOf(0 to 0, 16 to 0, 16 to 2)) {
                val bytes = unauthenticated(check, packed, method)
                val archive = File(tmp.root, "no-proof.rar").apply { writeBytes(bytes) }
                val dest = tmp.newFolder()
                val engine = LowSpaceZipEngine(tmp.newFolder())
                val plan = engine.inspect(archive, dest)
                assertEquals(plan.toString(), LowSpaceFailure.UNSUPPORTED_ENCRYPTION, plan.failure)
                val result = engine.run(archive, dest, false, password = "any-key".toCharArray())
                assertTrue(result.toString(), result is LowSpaceRunResult.Failed)
                assertEquals(LowSpaceFailure.UNSUPPORTED_ENCRYPTION, (result as LowSpaceRunResult.Failed).failure)
                assertArrayEquals(bytes, archive.readBytes())
                assertTrue(dest.listFiles()!!.isEmpty())
                assertNull(engine.loadPendingJob())
            }
        }
    }

    @Test fun olderUnauthenticatedReversibleCutCanOnlyBeRolledBackExactly() {
        assumeTrue(LowSpaceRustBridge.isAvailable())
        val original = unauthenticated(null, 0)
        val archive = tmp.newFile("legacy-no-proof.rar").apply { writeBytes(original) }
        val destination = tmp.newFolder()
        val published = File(destination, "empty.txt").apply { writeBytes(byteArrayOf()) }
        val journal = tmp.newFolder()
        val patch = LowSpaceRar5.endHeader
        val boundary = 16
        val newSize = boundary + patch.size
        val oldPatch = original.copyOfRange(boundary, newSize)
        val sourceId = "${Files.getAttribute(archive.toPath(), "unix:dev")}:${Files.getAttribute(archive.toPath(), "unix:ino")}"
        LowSpaceZipJournal(journal).saveIntent(CutIntent(
            archivePath = archive.canonicalPath, destDir = destination.canonicalPath,
            sourceId = sourceId, deleteEmptyZip = false,
            boundary = boundary.toLong(), oldSize = original.size.toLong(), newSize = newSize.toLong(),
            oldFileSha = sha256Hex(oldPatch), newFileSha = sha256Hex(patch),
            suffixSha = sha256Hex(original.copyOfRange(newSize, original.size)), remainingEntries = 0,
            filesDone = 1, filesTotal = 1, reclaimedBytes = (original.size - newSize).toLong(),
            patch = patch, oldPatch = oldPatch, formatKind = LowSpaceFormatKind.RAR,
            outputs = listOf(CutOutput("empty.txt", false, 0L, sha256Hex(byteArrayOf()))),
            cumulativeOutputBytes = 0L
        ))
        RandomAccessFile(archive, "rw").use {
            it.seek(boundary.toLong())
            it.write(patch, 0, 3)
        }
        val torn = archive.readBytes()
        val engine = LowSpaceZipEngine(journal)
        val refusal = engine.resumePendingJob(expectedArchive = archive, expectedDestination = destination,
            password = "any-key".toCharArray())
        assertEquals(refusal.toString(), LowSpaceFailure.UNSUPPORTED_ENCRYPTION,
            (refusal as LowSpaceRunResult.Failed).failure)
        assertArrayEquals(torn, archive.readBytes())
        assertNotNull(engine.loadPendingJob())
        // The known original bytes can be restored without authenticating a
        // record that never had meaningful password evidence.
        assertEquals(LowSpaceRecoveryResult.RolledBack, engine.rollbackPendingCut(archive, destination))
        assertArrayEquals(original, archive.readBytes())
        assertTrue(published.isFile && published.length() == 0L)
        assertNull(engine.loadPendingJob())
    }

    @Test fun realKdfVerifierAndKeyedChecksumProfilesStillAuthenticateAnEmptyRegularFile() {
        assumeTrue(LowSpaceRustBridge.isAvailable())
        // Stock RAR7.30 fixtures -m0/-m2 -pfixture-key. Additional fixtures
        // have their optional password verifier record or MAC flag removed,
        // with exact record size/CRC and remaining verifier/MAC preserved;
        // each was independently tested by the stock RAR reader.
        for (profile in listOf("store", "compressed", "check-only", "crc-mac-only", "hash-mac-only")) {
            val bytes = checkNotNull(javaClass.getResourceAsStream(
                "/molt/rar5-encrypted-empty-$profile.rar"
            )).use { it.readBytes() }
            val archive = File(tmp.root, "$profile.rar").apply { writeBytes(bytes) }
            val dest = tmp.newFolder()
            val engine = LowSpaceZipEngine(tmp.newFolder())
            val plan = engine.inspect(archive, dest)
            assertTrue(plan.toString(), plan.eligible && plan.requiresPassword)
            assertEquals(1, plan.fileCount)
            for ((key, expected) in listOf(null to LowSpaceFailure.PASSWORD_REQUIRED, "wrong" to LowSpaceFailure.WRONG_PASSWORD)) {
                val result = engine.run(archive, dest, false, password = key?.toCharArray())
                assertEquals(result.toString(), expected, (result as LowSpaceRunResult.Failed).failure)
                assertArrayEquals(bytes, archive.readBytes())
                assertTrue(dest.listFiles()!!.isEmpty())
                assertNull(engine.loadPendingJob())
            }
            val result = engine.run(archive, dest, false, password = "fixture-key".toCharArray())
            assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
            val empty = File(dest, "empty.txt")
            assertTrue(empty.isFile && empty.length() == 0L)
            assertNull(engine.loadPendingJob())
        }
    }
}
