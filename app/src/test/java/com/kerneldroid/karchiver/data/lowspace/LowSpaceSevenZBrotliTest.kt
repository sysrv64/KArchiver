package com.kerneldroid.karchiver.data.lowspace

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

/** 7-Zip ZS Brotli frames (including multiple frames per folder) and transactional recovery. */
class LowSpaceSevenZBrotliTest {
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
        assertArrayEquals(byteArrayOf(66, 114, 111, 116, 108, 105, 32, 77, 111, 108, 116, 0, -1), File(dest, "tiny.bin").readBytes())
        val digest = sha256Digest()
        File(dest, "probe.bin").inputStream().use { input ->
            val buffer = ByteArray(65536)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        assertEquals("bc7cc0c4423a9ffb68dea5352ef58f89850c30663a7e89349b8eefcc8c75c758", digest.digest().toHex())
    }

    @Test fun vendorBrotliIndependentAndEncryptedSolidDecodeExactly() {
        org.junit.Assume.assumeTrue("native decoder unavailable", LowSpaceRustBridge.isAvailable())
        for (profile in listOf("brotli-independent", "brotli-encrypted")) {
            val encrypted = profile == "brotli-encrypted"
            val bytes = fixture(profile)
            val archive = tmp.newFile().apply { writeBytes(bytes) }
            val dest = tmp.newFolder()
            val engine = LowSpaceZipEngine(tmp.newFolder())
            val password = if (encrypted) "molt-brotli-test".toCharArray() else null
            val layout = LowSpaceSevenZ.parse(source(bytes), LowSpaceLimits(),
                if (encrypted) "molt-brotli-test".toByteArray() else null)
            assertEquals(2, layout.entries.size)
            assertTrue(layout.entries.all { it.sevenZ?.streamCodec == -23 })
            assertEquals(129 * 65536L + 3L, layout.entries.first().size)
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

    @Test fun brotliOriginalSizeTornCutCanRollbackOrReplay() {
        org.junit.Assume.assumeTrue("native decoder unavailable", LowSpaceRustBridge.isAvailable())
        val original = fixture("brotli-independent")
        for (rollback in listOf(true, false)) {
            val dest = tmp.newFolder()
            val journal = tmp.newFolder()
            val archive = File(tmp.root, "missing/brotli.7z")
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
                        throw java.io.IOException("simulated torn Brotli header")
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

    @Test fun brotliPauseRetainsOnlyVerifiedSurvivorsAndResumes() {
        org.junit.Assume.assumeTrue("native decoder unavailable", LowSpaceRustBridge.isAvailable())
        val original = fixture("brotli-batch")
        val archive = tmp.newFile().apply { writeBytes(original) }
        val dest = tmp.newFolder()
        val journal = tmp.newFolder()
        var stop = false
        val engine = LowSpaceZipEngine(journal)
        val paused = engine.run(archive, dest, false, onProgress = {
            if (it.phase == LowSpacePhase.SHRINKING) stop = true
        }, isCancelled = { stop })
        assertTrue(paused.toString(), paused is LowSpaceRunResult.Paused)
        assertTrue(archive.length() < original.size)
        val pending = checkNotNull(engine.loadPendingJob())
        val done = LowSpaceZipEngine(journal).resumePendingJob(expectedArchive = archive,
            expectedDestination = dest, expectedGeneration = pending.journalGeneration)
        assertTrue(done.toString(), done is LowSpaceRunResult.Completed)
        verify(dest)
        repeat(64) { i ->
            assertArrayEquals(byteArrayOf(i.toByte()), File(dest, "extra-%02d.bin".format(i)).readBytes())
        }
        assertEquals(34L, archive.length())
    }

    @Test fun brotliCancellationDuringStagingDoesNotCut() {
        org.junit.Assume.assumeTrue("native decoder unavailable", LowSpaceRustBridge.isAvailable())
        val original = fixture("brotli-independent")
        val archive = tmp.newFile().apply { writeBytes(original) }
        val dest = tmp.newFolder()
        val engine = LowSpaceZipEngine(tmp.newFolder())
        var stop = false
        val result = engine.run(archive, dest, false, onProgress = {
            if (it.phase == LowSpacePhase.EXTRACTING && it.bytesDone >= 1024 * 1024) stop = true
        }, isCancelled = { stop })
        assertTrue("decoder staging not reached", stop)
        assertFalse(result.toString(), result is LowSpaceRunResult.Completed)
        assertArrayEquals(original, archive.readBytes())
        assertTrue(dest.listFiles()!!.isEmpty())
        assertNull(engine.loadPendingJob())
    }

    @Test fun corruptedBrotliFrameLeavesOriginalUntouched() {
        org.junit.Assume.assumeTrue("native decoder unavailable", LowSpaceRustBridge.isAvailable())
        val original = fixture("brotli-independent")
        val layout = LowSpaceSevenZ.parse(source(original), LowSpaceLimits())
        val offset = (layout.entries.last().dataOffset + 12).toInt()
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
