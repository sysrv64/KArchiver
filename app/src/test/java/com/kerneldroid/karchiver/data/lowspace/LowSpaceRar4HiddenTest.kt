package com.kerneldroid.karchiver.data.lowspace

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class LowSpaceRar4HiddenTest {
    @get:Rule val tmp = TemporaryFolder()
    private val password = "Molt-RAR4-hidden-test"
    private fun fixture(small: Boolean = false) = checkNotNull(javaClass.getResourceAsStream(
        if (small) "/molt/hidden-rar4-small.rar" else "/molt/hidden-rar4.rar")).use { it.readBytes() }
    private fun source(bytes: ByteArray) = object : RandomAccessSource {
        override val length = bytes.size.toLong()
        override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
            bytes.copyInto(buffer, dstOffset, offset.toInt(), offset.toInt() + count)
        }
        override fun close() = Unit
    }
    private fun expected(i: Int) = ("Molt encrypted RAR4 member " + i.toString().padStart(2, '0') + "\n").repeat(37).toByteArray()
    private fun name(i: Int) = "legacy-" + i.toString().padStart(2, '0') + ".txt"
    private fun checkOutputs(dest: File, count: Int) {
        repeat(count) { assertArrayEquals(name(it), expected(it), File(dest, name(it)).readBytes()) }
    }
    private fun ByteArray.hasBytes(pattern: ByteArray): Boolean = (0..size - pattern.size).any { offset ->
        pattern.indices.all { j -> this[offset + j] == pattern[j] }
    }

    @Test fun legacyEncryptedHeadersRequirePasswordAndRetainEncryptionAcrossCuts() {
        if (!LowSpaceRustBridge.isAvailable()) return
        val original = fixture()
        val archive = tmp.newFile("hidden4.rar").apply { writeBytes(original) }
        val dest = tmp.newFolder()
        val journal = tmp.newFolder()
        val engine = LowSpaceZipEngine(journal)
        for ((entered, failure) in listOf(null to LowSpaceFailure.PASSWORD_REQUIRED, "wrong" to LowSpaceFailure.WRONG_PASSWORD)) {
            val result = engine.run(archive, dest, false, password = entered?.toCharArray())
            assertEquals(result.toString(), failure, (result as LowSpaceRunResult.Failed).failure)
            assertArrayEquals(original, archive.readBytes())
            assertTrue(dest.listFiles()!!.isEmpty())
            assertNull(engine.loadPendingJob())
        }
        val pw = password.toCharArray()
        var pause = false
        val paused = engine.run(archive, dest, false, password = pw, onProgress = {
            if (it.phase == LowSpacePhase.SHRINKING) pause = true
        }, isCancelled = { pause })
        assertTrue(paused.toString(), paused is LowSpaceRunResult.Paused)
        assertNotNull(engine.loadPendingJob())
        val retained = archive.readBytes()
        val layout = LowSpaceRarFormat.parse(source(retained), LowSpaceLimits(), password = password.toByteArray())
        assertNotNull(layout.rarHidden)
        assertFalse(layout.rar5)
        assertEquals(1, layout.entries.size)
        val boundary = layout.entries.last().memberEndOffset.toInt()
        assertArrayEquals(original.copyOf(boundary), retained.copyOf(boundary))
        assertFalse(original.takeLast(24).toByteArray().contentEquals(retained.takeLast(24).toByteArray()))
        val kept = layout.entries.single().relativePath
        assertFalse(File(dest, kept).exists())
        assertFalse(retained.hasBytes(kept.toByteArray()))
        for (file in journal.walkTopDown().filter { it.isFile }) {
            val raw = file.readBytes()
            for (charset in listOf(Charsets.UTF_8, Charsets.UTF_16LE, Charsets.UTF_16BE)) {
                assertFalse(raw.hasBytes(kept.toByteArray(charset)))
                assertFalse(raw.hasBytes(password.toByteArray(charset)))
            }
        }
        for ((entered, why) in listOf(null to LowSpaceFailure.PASSWORD_REQUIRED, "wrong" to LowSpaceFailure.WRONG_PASSWORD)) {
            val rejected = LowSpaceZipEngine(journal).resumePendingJob(expectedArchive = archive, expectedDestination = dest,
                password = entered?.toCharArray())
            assertEquals(rejected.toString(), why, (rejected as LowSpaceRunResult.Failed).failure)
            assertArrayEquals(retained, archive.readBytes())
        }
        val done = LowSpaceZipEngine(journal).resumePendingJob(expectedArchive = archive, expectedDestination = dest, password = pw)
        assertTrue(done.toString(), done is LowSpaceRunResult.Completed)
        checkOutputs(dest, 65)
        val empty = LowSpaceRarFormat.parse(source(archive.readBytes()), LowSpaceLimits(), allowEmpty = true, password = password.toByteArray())
        assertTrue(empty.entries.isEmpty())
        assertNotNull(empty.rarHidden)
        assertEquals(LowSpaceFailure.PASSWORD_REQUIRED, engine.inspect(archive, dest).failure)
        assertNull(engine.loadPendingJob())
        pw.fill('\u0000')
    }

    @Test fun interruptedLegacyEncryptedFinalCutAuthenticatesBeforeRedoOrRollback() {
        if (!LowSpaceRustBridge.isAvailable()) return
        val original = fixture(small = true)
        val pw = password.toCharArray()
        val damaged = original.clone().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() }
        val checkArchive = tmp.newFile("damaged.rar").apply { writeBytes(damaged) }
        val checkDest = tmp.newFolder()
        val corrupt = LowSpaceZipEngine(tmp.newFolder()).run(checkArchive, checkDest, false, password = pw)
        assertTrue(corrupt is LowSpaceRunResult.Failed)
        assertArrayEquals(damaged, checkArchive.readBytes())
        assertTrue(checkDest.listFiles()!!.isEmpty())
        for (rollback in listOf(false, true)) {
            val dest = tmp.newFolder()
            val archive = File(tmp.root, "missing/legacy.rar")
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
                override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) =
                    bytes.copyInto(buffer, dstOffset, offset.toInt(), offset.toInt() + count).let { Unit }
                override fun writeFully(offset: Long, buffer: ByteArray, srcOffset: Int, count: Int) {
                    writes++
                    if (tear) {
                        tear = false
                        buffer.copyInto(bytes, offset.toInt(), srcOffset, srcOffset + minOf(13, count))
                        throw java.io.IOException("torn encrypted RAR4 end")
                    }
                    buffer.copyInto(bytes, offset.toInt(), srcOffset, srcOffset + count)
                }
                override fun truncate(newLength: Long) {
                    writes++
                    bytes = bytes.copyOf(newLength.toInt())
                }
            }
            val journal = tmp.newFolder()
            val failed = LowSpaceZipEngine(journal, archiveAccess = access).run(archive, dest, false, password = pw)
            assertTrue(failed.toString(), failed is LowSpaceRunResult.Failed)
            assertFalse(access.tear)
            val bytes = access.bytes.clone()
            val writes = access.writes
            val engine = LowSpaceZipEngine(journal, archiveAccess = access)
            assertEquals(0, engine.loadPendingJob()?.remainingEntries)
            for ((entered, why) in listOf(null to LowSpaceFailure.PASSWORD_REQUIRED, "wrong" to LowSpaceFailure.WRONG_PASSWORD)) {
                val rejected = if (rollback) {
                    (engine.rollbackPendingCut(archive, dest, password = entered?.toCharArray()) as LowSpaceRecoveryResult.Refused).failure
                } else {
                    (engine.resumePendingJob(expectedArchive = archive, expectedDestination = dest,
                        password = entered?.toCharArray()) as LowSpaceRunResult.Failed).failure
                }
                assertEquals(why, rejected)
                assertEquals(writes, access.writes)
                assertArrayEquals(bytes, access.bytes)
            }
            val done = if (rollback) {
                assertEquals(LowSpaceRecoveryResult.RolledBack, engine.rollbackPendingCut(archive, dest, password = pw))
                assertArrayEquals(original, access.bytes)
                engine.run(archive, dest, false, password = pw)
            } else engine.resumePendingJob(expectedArchive = archive, expectedDestination = dest, password = pw)
            assertTrue(done.toString(), done is LowSpaceRunResult.Completed)
            checkOutputs(dest, 3)
            assertNull(engine.loadPendingJob())
        }
        pw.fill('\u0000')
    }
}
