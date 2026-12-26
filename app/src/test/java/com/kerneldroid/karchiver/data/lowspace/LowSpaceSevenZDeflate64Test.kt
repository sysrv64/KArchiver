package com.kerneldroid.karchiver.data.lowspace

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.util.Locale

/** Stock 7-Zip 26.06 uses the same Enhanced Deflate bitstream in 7z as
 * ZIP method 9, but different method metadata and folder topology. */
class LowSpaceSevenZDeflate64Test {
    @get:Rule val tmp = TemporaryFolder()
    private val password = "molt-Deflate64-密碼"

    private fun fixture(name: String) = checkNotNull(javaClass.getResourceAsStream("/molt/deflate64-$name.7z")).use { it.readBytes() }
    private fun source(bytes: ByteArray) = object : RandomAccessSource {
        override val length = bytes.size.toLong()
        override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
            bytes.copyInto(buffer, dstOffset, offset.toInt(), offset.toInt() + count)
        }
        override fun close() = Unit
    }
    private fun smallName(i: Int) = String.format(Locale.ROOT, "a-%02d.txt", i)
    private fun checkSmall(dest: File, i: Int) {
        assertEquals(String.format(Locale.ROOT, "PPMd7 retained member %02d\n", i), File(dest, smallName(i)).readText())
    }
    private fun checkLarge(dest: File, name: String, expected: String) {
        val file = File(dest, name)
        val digest = sha256Digest()
        file.inputStream().use { input ->
            val buffer = ByteArray(65536)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        assertEquals(name, expected, digest.digest().toHex())
    }
    private fun checkX(dest: File) = checkLarge(dest, "x-large.txt", "4967fdf876f35b6594eebc000b150f99be09df19a2b5545d8c523c998d6d989b")
    private fun checkZ(dest: File) = checkLarge(dest, "z-large.txt", "ee70005fa57daa2c4ba8b1b3ae36be5b0a9b2576dc73e5f01bd390aa3b473ce9")

    private fun refuseCredentials(engine: LowSpaceZipEngine, archive: File, dest: File, original: ByteArray) {
        for ((secret, expected) in listOf(null to LowSpaceFailure.PASSWORD_REQUIRED, "wrong" to LowSpaceFailure.WRONG_PASSWORD)) {
            val bad = engine.run(archive, dest, false, password = secret?.toCharArray())
            assertEquals(bad.toString(), expected, (bad as LowSpaceRunResult.Failed).failure)
            assertArrayEquals(original, archive.readBytes())
            assertTrue(dest.listFiles()!!.isEmpty())
            assertNull(engine.loadPendingJob())
        }
    }

    @Test fun stockSolidDeflate64StreamsAndRetainsProtectedRemainder() {
        if (!LowSpaceRustBridge.isAvailable()) return
        for (profile in listOf("solid", "hidden")) {
            val hidden = profile == "hidden"
            val original = fixture(profile)
            val archive = tmp.newFile().apply { writeBytes(original) }
            val dest = tmp.newFolder()
            val journal = tmp.newFolder()
            val engine = LowSpaceZipEngine(journal)
            val pw = if (hidden) password.toCharArray() else null
            val parsed = LowSpaceSevenZ.parse(source(original), LowSpaceLimits(), if (hidden) password.toByteArray() else null)
            assertEquals(66, parsed.entries.size)
            val group = parsed.entries.takeLast(2)
            assertEquals(-15, group.first().sevenZ?.streamCodec)
            assertSame(group.first().sevenZ, group.last().sevenZ)
            assertTrue(group.sumOf { it.size } > 16 * 1024 * 1024)
            if (hidden) refuseCredentials(engine, archive, dest, original)
            val plan = engine.inspect(archive, dest, password = pw)
            assertTrue(plan.toString(), plan.eligible)
            var stop = false
            val paused = engine.run(archive, dest, false, password = pw,
                onProgress = { if (it.phase == LowSpacePhase.SHRINKING) stop = true },
                isCancelled = { stop })
            assertTrue(paused.toString(), paused is LowSpaceRunResult.Paused)
            assertTrue(archive.length() < original.size)
            checkX(dest); checkZ(dest)
            val retained = archive.readBytes()
            val pending = checkNotNull(engine.loadPendingJob())
            if (hidden) {
                val bad = LowSpaceZipEngine(journal).resumePendingJob(expectedArchive = archive,
                    expectedDestination = dest, expectedGeneration = pending.journalGeneration,
                    password = "wrong".toCharArray())
                assertEquals(LowSpaceFailure.WRONG_PASSWORD, (bad as LowSpaceRunResult.Failed).failure)
                assertArrayEquals(retained, archive.readBytes())
            }
            val done = LowSpaceZipEngine(journal).resumePendingJob(expectedArchive = archive,
                expectedDestination = dest, expectedGeneration = pending.journalGeneration, password = pw)
            assertTrue(done.toString(), done is LowSpaceRunResult.Completed)
            assertEquals(66, dest.listFiles()!!.size)
            repeat(64) { checkSmall(dest, it) }
            checkX(dest); checkZ(dest)
            assertEquals(34L, archive.length())
            assertNull(engine.loadPendingJob())
            pw?.fill('\u0000')
        }
    }

    @Test fun independentDeflate64AndVisibleEncryptedDeflate64AreVerified() {
        if (!LowSpaceRustBridge.isAvailable()) return
        for (profile in listOf("independent", "visible-aes")) {
            val encrypted = profile == "visible-aes"
            val original = fixture(profile)
            val archive = tmp.newFile().apply { writeBytes(original) }
            val journal = tmp.newFolder()
            val engine = LowSpaceZipEngine(journal)
            val dest = tmp.newFolder()
            val layout = LowSpaceSevenZ.parse(source(original), LowSpaceLimits())
            assertNull(layout.sevenZHeaderKdf)
            val large = layout.entries.last()
            assertTrue(large.size > 8 * 1024 * 1024)
            assertEquals(encrypted, large.encrypted)
            assertEquals(-15, large.sevenZ?.streamCodec)
            assertTrue(large.sevenZ!!.sizes.isEmpty())
            if (encrypted) refuseCredentials(engine, archive, dest, original)
            val done = engine.run(archive, dest, false, password = if (encrypted) password.toCharArray() else null)
            assertTrue(done.toString(), done is LowSpaceRunResult.Completed)
            checkSmall(dest, 0); checkX(dest)
            assertEquals(34L, archive.length())
        }
    }

    @Test fun stockEncryptedBcj2Deflate64BranchesUseStrictDecoder() {
        if (!LowSpaceRustBridge.isAvailable()) return
        val original = fixture("bcj2")
        val archive = tmp.newFile().apply { writeBytes(original) }
        val engine = LowSpaceZipEngine(tmp.newFolder())
        val dest = tmp.newFolder()
        val entry = LowSpaceSevenZ.parse(source(original), LowSpaceLimits()).entries.single()
        val folder = checkNotNull(entry.sevenZ)
        assertEquals(-21, folder.streamCodec)
        assertEquals(4, folder.bcj2Aes.count { it != null })
        assertTrue(folder.bcj2Plan.asList().chunked(5).any { it[3] == -15L })
        refuseCredentials(engine, archive, dest, original)
        val done = engine.run(archive, dest, false, password = password.toCharArray())
        assertTrue(done.toString(), done is LowSpaceRunResult.Completed)
        checkLarge(dest, entry.relativePath, "8da486362fc6302ecaee7de33f03385f3ffcbea3f6ff61b840786350add6b6dc")
        assertEquals(34L, archive.length())
    }

    @Test fun deflate64TornOriginalSizeCutRollsBackOrReplaysOnlyVerifiedBytes() {
        if (!LowSpaceRustBridge.isAvailable()) return
        val original = fixture("independent")
        for (rollback in listOf(true, false)) {
            val archive = File(tmp.root, "missing/deflate64.7z")
            val dest = tmp.newFolder()
            val journal = tmp.newFolder()
            val access = object : LowSpaceArchiveAccess {
                override val archive = archive
                override val inode = 624L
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
                        throw java.io.IOException("interrupted Deflate64 archive header")
                    }
                    buffer.copyInto(bytes, offset.toInt(), srcOffset, srcOffset + count)
                }
                override fun truncate(newLength: Long) { bytes = bytes.copyOf(newLength.toInt()) }
            }
            val initial = LowSpaceZipEngine(journal, archiveAccess = access).run(archive, dest, false)
            assertTrue(initial.toString(), initial is LowSpaceRunResult.Failed)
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
            checkSmall(dest, 0); checkX(dest)
            assertEquals(34L, access.length)
            assertNull(engine.loadPendingJob())
        }
    }

    @Test fun corruptedDeflate64NeverPublishesOrShrinks() {
        if (!LowSpaceRustBridge.isAvailable()) return
        val original = fixture("solid")
        val layout = LowSpaceSevenZ.parse(source(original), LowSpaceLimits())
        val last = layout.entries.last()
        val offset = (last.dataOffset + 11).toInt()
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
