package com.kerneldroid.karchiver.data.lowspace

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

/** Stock 7-Zip Swap2/Swap4 filters across odd-sized member boundaries. */
class LowSpaceSevenZSwapTest {
    @get:Rule val tmp = TemporaryFolder()
    private fun fixture(name: String) = checkNotNull(javaClass.getResourceAsStream("/molt/$name.7z")).use { it.readBytes() }
    private fun source(bytes: ByteArray) = object : RandomAccessSource {
        override val length = bytes.size.toLong()
        override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
            bytes.copyInto(buffer, dstOffset, offset.toInt(), offset.toInt() + count)
        }
        override fun close() = Unit
    }
    private fun verify(dest: File) {
        assertArrayEquals(byteArrayOf(0, 1, 2, 3, 4, 5, 6), File(dest, "tiny.bin").readBytes())
        val digest = sha256Digest()
        File(dest, "probe.bin").inputStream().use { input ->
            val buffer = ByteArray(65536)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        assertEquals("b38026571d0d413a26ebafc1ebd5f40d0cfafe50a6eeca5758a49c10e8002d49", digest.digest().toHex())
    }

    @Test fun stockSwap2AndEncryptedSwap4DecodeOddTailExactly() {
        org.junit.Assume.assumeTrue("native decoder unavailable", LowSpaceRustBridge.isAvailable())
        for (profile in listOf("swap2", "swap4")) {
            val encrypted = profile == "swap4"
            val bytes = fixture(profile)
            val archive = tmp.newFile().apply { writeBytes(bytes) }
            val dest = tmp.newFolder()
            val engine = LowSpaceZipEngine(tmp.newFolder())
            val password = if (encrypted) "molt-swap-test".toCharArray() else null
            val layout = LowSpaceSevenZ.parse(source(bytes), LowSpaceLimits(),
                if (encrypted) "molt-swap-test".toByteArray() else null)
            assertEquals(2, layout.entries.size)
            assertTrue(layout.entries.all { it.sevenZ?.streamFilters?.single()?.toInt() == if (encrypted) -10 else -9 })
            assertEquals(8 * 1024 * 1024L + 3L, layout.entries.first().size)
            if (encrypted) {
                for ((secret, expected) in listOf(null to LowSpaceFailure.PASSWORD_REQUIRED, "wrong" to LowSpaceFailure.WRONG_PASSWORD)) {
                    val bad = engine.run(archive, dest, false, password = secret?.toCharArray())
                    assertEquals(expected, (bad as LowSpaceRunResult.Failed).failure)
                    assertArrayEquals(bytes, archive.readBytes())
                    assertTrue(dest.listFiles()!!.isEmpty())
                    assertNull(engine.loadPendingJob())
                }
            }
            val plan = engine.inspect(archive, dest, password = password)
            assertTrue(plan.toString(), plan.eligible)
            val done = engine.run(archive, dest, false, password = password)
            assertTrue(done.toString(), done is LowSpaceRunResult.Completed)
            verify(dest)
            assertEquals(34L, archive.length())
            assertNull(engine.loadPendingJob())
        }
    }

    @Test fun swapFilteredOriginalSizeTornCutCanRollbackOrReplay() {
        org.junit.Assume.assumeTrue("native decoder unavailable", LowSpaceRustBridge.isAvailable())
        val original = fixture("swap2")
        for (rollback in listOf(true, false)) {
            val dest = tmp.newFolder()
            val journal = tmp.newFolder()
            val archive = File(tmp.root, "missing/swap2.7z")
            val access = object : LowSpaceArchiveAccess {
                override val archive = archive
                override val inode = 626L
                override val device = (Files.getAttribute(dest.toPath(), "unix:dev") as Number).toLong()
                override val identity = "test:$device:$inode"
                var bytes = original.clone()
                var interrupt = true
                override val length get() = bytes.size.toLong()
                override fun verifyNamedSource() = true
                override fun close() = Unit
                override fun sync() = Unit
                override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
                    bytes.copyInto(buffer, dstOffset, offset.toInt(), offset.toInt() + count)
                }
                override fun writeFully(offset: Long, buffer: ByteArray, srcOffset: Int, count: Int) {
                    if (offset == 0L && interrupt) {
                        interrupt = false
                        buffer.copyInto(bytes, 0, srcOffset, srcOffset + 14)
                        throw java.io.IOException("simulated torn Swap2 header")
                    }
                    buffer.copyInto(bytes, offset.toInt(), srcOffset, srcOffset + count)
                }
                override fun truncate(newLength: Long) { bytes = bytes.copyOf(newLength.toInt()) }
            }
            val first = LowSpaceZipEngine(journal, archiveAccess = access).run(archive, dest, false)
            assertTrue(first.toString(), first is LowSpaceRunResult.Failed)
            assertEquals(original.size.toLong(), access.length)
            assertFalse(original.contentEquals(access.bytes))
            val engine = LowSpaceZipEngine(journal, archiveAccess = access)
            val pending = checkNotNull(engine.loadPendingJob())
            val done = if (rollback) {
                assertEquals(LowSpaceRecoveryResult.RolledBack, engine.rollbackPendingCut(
                    archive, dest, expectedGeneration = pending.journalGeneration))
                assertArrayEquals(original, access.bytes)
                engine.run(archive, dest, false)
            } else {
                engine.resumePendingJob(expectedArchive = archive, expectedDestination = dest,
                    expectedGeneration = pending.journalGeneration)
            }
            assertTrue(done.toString(), done is LowSpaceRunResult.Completed)
            verify(dest)
            assertEquals(34L, access.length)
            assertNull(engine.loadPendingJob())
        }
    }

    @Test fun corruptedSwapFilteredPayloadLeavesOriginalUntouched() {
        org.junit.Assume.assumeTrue("native decoder unavailable", LowSpaceRustBridge.isAvailable())
        val original = fixture("swap2")
        val layout = LowSpaceSevenZ.parse(source(original), LowSpaceLimits())
        val offset = (layout.entries.first().dataOffset + 11).toInt()
        original[offset] = (original[offset].toInt() xor 0x80).toByte()
        val archive = tmp.newFile().apply { writeBytes(original) }
        val dest = tmp.newFolder()
        val engine = LowSpaceZipEngine(tmp.newFolder())
        val failed = engine.run(archive, dest, false)
        assertTrue(failed.toString(), failed is LowSpaceRunResult.Failed)
        assertArrayEquals(original, archive.readBytes())
        assertTrue(dest.listFiles()!!.isEmpty())
        assertNull(engine.loadPendingJob())
    }
}
