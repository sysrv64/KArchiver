package com.kerneldroid.karchiver.data.lowspace

import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files

class MoltRarEncryptedEmptyTest {
    @get:Rule val tmp = TemporaryFolder()

    private val password = "fixture-key"
    private fun fixture(stored: Boolean = false) = checkNotNull(javaClass.getResourceAsStream(
        if (stored) "/molt/rar4-encrypted-empty-store.rar" else "/molt/rar4-encrypted-empty.rar"
    )).use { it.readBytes() }

    @Test fun requiresTheExactEncryptedEmptyCompressedStreamBeforePublishingAnEmptyFile() {
        assumeTrue(LowSpaceRustBridge.isAvailable())
        val original = fixture()
        val archive = tmp.newFile("empty.rar").apply { writeBytes(original) }
        val dest = tmp.newFolder()
        val engine = LowSpaceZipEngine(tmp.newFolder())
        val plan = engine.inspect(archive, dest)
        assertTrue(plan.toString(), plan.eligible && plan.requiresPassword)
        assertEquals(1, plan.fileCount)
        assertEquals(0L, plan.totalUncompressedBytes)
        for ((entered, failure) in listOf(null to LowSpaceFailure.PASSWORD_REQUIRED, "wrong" to LowSpaceFailure.WRONG_PASSWORD)) {
            val refused = engine.run(archive, dest, false, password = entered?.toCharArray())
            assertEquals(refused.toString(), failure, (refused as LowSpaceRunResult.Failed).failure)
            assertArrayEquals(original, archive.readBytes())
            assertTrue(dest.listFiles()!!.isEmpty())
            assertNull(engine.loadPendingJob())
        }
        // Only the AES payload changes; header CRC and geometry remain valid.
        val damaged = original.clone().apply { this[size - 8] = (this[size - 8].toInt() xor 1).toByte() }
        archive.writeBytes(damaged)
        val corrupt = engine.run(archive, dest, false, password = password.toCharArray())
        assertTrue(corrupt.toString(), corrupt is LowSpaceRunResult.Failed)
        assertArrayEquals(damaged, archive.readBytes())
        assertTrue(dest.listFiles()!!.isEmpty())
        assertNull(engine.loadPendingJob())

        val stored = fixture(stored = true)
        archive.writeBytes(stored)
        assertFalse(engine.inspect(archive, dest).eligible)
        assertTrue(engine.run(archive, dest, false, password = password.toCharArray()) is LowSpaceRunResult.Failed)
        assertArrayEquals(stored, archive.readBytes())
        assertTrue(dest.listFiles()!!.isEmpty())

        archive.writeBytes(original)
        val done = engine.run(archive, dest, false, password = password.toCharArray())
        assertTrue(done.toString(), done is LowSpaceRunResult.Completed)
        val empty = File(dest, "empty.txt")
        assertTrue(empty.isFile && empty.length() == 0L)
        assertArrayEquals(original.copyOf(20) + LowSpaceRarFormat.endHeader, archive.readBytes())
        assertNull(engine.loadPendingJob())
    }

    @Test fun interruptedVisibleFinalCutCannotBeRedoneWithoutTheAuthenticatedEmptyFileKey() {
        assumeTrue(LowSpaceRustBridge.isAvailable())
        val original = fixture()
        for (rollback in listOf(false, true)) {
            val dest = tmp.newFolder()
            val archive = File(tmp.root, "missing/empty.rar")
            val access = object : LowSpaceArchiveAccess {
                override val archive = archive
                override val inode = 963L
                override val device = (Files.getAttribute(dest.toPath(), "unix:dev") as Number).toLong()
                override val identity = "test:$device:$inode"
                var bytes = original.clone()
                var tear = true
                var writes = 0
                override val length get() = bytes.size.toLong()
                override fun verifyNamedSource() = true
                override fun close() = Unit
                override fun sync() = Unit
                override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
                    bytes.copyInto(buffer, dstOffset, offset.toInt(), offset.toInt() + count)
                }
                override fun writeFully(offset: Long, buffer: ByteArray, srcOffset: Int, count: Int) {
                    writes++
                    if (tear) {
                        tear = false
                        buffer.copyInto(bytes, offset.toInt(), srcOffset, srcOffset + minOf(3, count))
                        throw IOException("torn visible RAR4 end header")
                    }
                    buffer.copyInto(bytes, offset.toInt(), srcOffset, srcOffset + count)
                }
                override fun truncate(newLength: Long) {
                    writes++
                    bytes = bytes.copyOf(newLength.toInt())
                }
            }
            val journal = tmp.newFolder()
            val engine = LowSpaceZipEngine(journal, archiveAccess = access)
            val failed = engine.run(archive, dest, false, password = password.toCharArray())
            assertTrue(failed.toString(), failed is LowSpaceRunResult.Failed)
            assertFalse(access.tear)
            val tornBytes = access.bytes.clone()
            val writes = access.writes
            val resumed = LowSpaceZipEngine(journal, archiveAccess = access)
            assertEquals(0, resumed.loadPendingJob()?.remainingEntries)
            for ((entered, expected) in listOf(null to LowSpaceFailure.PASSWORD_REQUIRED, "wrong" to LowSpaceFailure.WRONG_PASSWORD)) {
                val refusal = resumed.resumePendingJob(expectedArchive = archive, expectedDestination = dest,
                    password = entered?.toCharArray())
                assertEquals(refusal.toString(), expected, (refusal as LowSpaceRunResult.Failed).failure)
                assertEquals(writes, access.writes)
                assertArrayEquals(tornBytes, access.bytes)
                assertNotNull(resumed.loadPendingJob())
            }
            val done = if (rollback) {
                // Visible RAR rollback is byte restoration, not decryption.
                assertEquals(LowSpaceRecoveryResult.RolledBack, resumed.rollbackPendingCut(archive, dest))
                assertArrayEquals(original, access.bytes)
                resumed.run(archive, dest, false, password = password.toCharArray())
            } else resumed.resumePendingJob(expectedArchive = archive, expectedDestination = dest,
                password = password.toCharArray())
            assertTrue(done.toString(), done is LowSpaceRunResult.Completed)
            val empty = File(dest, "empty.txt")
            assertTrue(empty.isFile && empty.length() == 0L)
            assertArrayEquals(original.copyOf(20) + LowSpaceRarFormat.endHeader, access.bytes)
        }
    }
}
