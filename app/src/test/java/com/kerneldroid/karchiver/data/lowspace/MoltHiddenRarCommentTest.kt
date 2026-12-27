package com.kerneldroid.karchiver.data.lowspace

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class MoltHiddenRarCommentTest {
    @get:Rule val tmp = TemporaryFolder()
    private val password = "Molt-comment-test"
    private fun fixture(version: Int) = checkNotNull(javaClass.getResourceAsStream("/molt/hidden-rar$version-comment.rar")).use { it.readBytes() }
    private fun source(bytes: ByteArray) = object : RandomAccessSource {
        override val length = bytes.size.toLong()
        override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) =
            bytes.copyInto(buffer, dstOffset, offset.toInt(), offset.toInt() + count).let { Unit }
        override fun close() = Unit
    }
    private fun ByteArray.containsText(value: String) = value.toByteArray().let { pattern ->
        (0..size - pattern.size).any { at -> pattern.indices.all { i -> this[at + i] == pattern[i] } }
    }
    private fun verifyOutputs(dest: File) {
        assertArrayEquals("hello\n".toByteArray(), File(dest, "file.txt").readBytes())
        assertTrue(File(dest, "empty.txt").isFile)
        assertEquals(0L, File(dest, "empty.txt").length())
        assertTrue(File(dest, "empty-dir").isDirectory)
        assertEquals(setOf("file.txt", "empty.txt", "empty-dir"), dest.list()!!.toSet())
    }

    @Test fun stockEncryptedCommentsRemainCiphertextAndPreventEmptyContainerDeletion() {
        if (!LowSpaceRustBridge.isAvailable()) return
        for (version in listOf(4, 5)) {
            val original = fixture(version)
            val archive = tmp.newFile("comment$version.rar").apply { writeBytes(original) }
            val dest = tmp.newFolder()
            val journal = tmp.newFolder()
            val pw = password.toCharArray()
            val layout = LowSpaceRarFormat.parse(source(original), LowSpaceLimits(), password = password.toByteArray())
            assertTrue(layout.rarUserMetadata)
            assertTrue(layout.rarEmptyBoundary > 20)
            assertNotNull(layout.rarHidden)
            val engine = LowSpaceZipEngine(journal)
            val wrong = engine.run(archive, dest, true, password = "wrong".toCharArray())
            assertEquals(LowSpaceFailure.WRONG_PASSWORD, (wrong as LowSpaceRunResult.Failed).failure)
            assertArrayEquals(original, archive.readBytes())
            val damaged = original.clone().apply {
                val at = layout.rarEmptyBoundary.toInt() - 1
                this[at] = (this[at].toInt() xor 1).toByte()
            }
            archive.writeBytes(damaged)
            val rejected = engine.run(archive, dest, true, password = pw)
            assertTrue(rejected.toString(), rejected is LowSpaceRunResult.Failed)
            assertArrayEquals(damaged, archive.readBytes())
            assertTrue(dest.listFiles()!!.isEmpty())
            assertNull(engine.loadPendingJob())
            archive.writeBytes(original)
            val done = engine.run(archive, dest, true, password = pw)
            assertTrue(done.toString(), done is LowSpaceRunResult.Completed)
            assertFalse((done as LowSpaceRunResult.Completed).deletedEmptyZip)
            assertTrue(archive.isFile)
            verifyOutputs(dest)
            val retained = archive.readBytes()
            val remainder = LowSpaceRarFormat.parse(source(retained), LowSpaceLimits(), allowEmpty = true,
                password = password.toByteArray())
            assertTrue(remainder.entries.isEmpty())
            assertTrue(remainder.rarUserMetadata)
            assertEquals(layout.rarEmptyBoundary, remainder.rarEmptyBoundary)
            val boundary = layout.rarEmptyBoundary.toInt()
            assertArrayEquals(original.copyOf(boundary), retained.copyOf(boundary))
            assertFalse(retained.containsText("private comment only for test"))
            assertFalse(layout.rarHidden!!.originalEnd.contentEquals(remainder.rarHidden!!.originalEnd))
            assertEquals(LowSpaceFailure.PASSWORD_REQUIRED, engine.inspect(archive, dest).failure)
            assertNull(engine.loadPendingJob())
            pw.fill('\u0000')
        }
    }

    @Test fun interruptedCommentOnlyRemainderNeverExposesPlaintextAndNeedsPassword() {
        if (!LowSpaceRustBridge.isAvailable()) return
        for ((version, rollback) in listOf(4 to true, 5 to false)) {
            val original = fixture(version)
            val dest = tmp.newFolder()
            val archive = File(tmp.root, "missing/comment$version.rar")
            val access = object : LowSpaceArchiveAccess {
                override val archive = archive
                override val inode = 970L + version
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
                        buffer.copyInto(bytes, offset.toInt(), srcOffset, srcOffset + minOf(12, count))
                        throw java.io.IOException("torn encrypted comment-only ENDARC")
                    }
                    buffer.copyInto(bytes, offset.toInt(), srcOffset, srcOffset + count)
                }
                override fun truncate(newLength: Long) { writes++; bytes = bytes.copyOf(newLength.toInt()) }
            }
            val journal = tmp.newFolder()
            val pw = password.toCharArray()
            val failed = LowSpaceZipEngine(journal, archiveAccess = access).run(archive, dest, true, password = pw)
            assertTrue(failed.toString(), failed is LowSpaceRunResult.Failed)
            assertFalse(access.tear)
            val engine = LowSpaceZipEngine(journal, archiveAccess = access)
            assertEquals(0, engine.loadPendingJob()?.remainingEntries)
            for (file in journal.walkTopDown().filter { it.isFile }) {
                val raw = file.readBytes()
                assertFalse(raw.containsText("private comment only for test"))
                assertFalse(raw.containsText(password))
            }
            val interrupted = access.bytes.clone()
            val writes = access.writes
            for ((entered, why) in listOf(null to LowSpaceFailure.PASSWORD_REQUIRED, "wrong" to LowSpaceFailure.WRONG_PASSWORD)) {
                val refused = if (rollback) {
                    (engine.rollbackPendingCut(archive, dest, password = entered?.toCharArray()) as LowSpaceRecoveryResult.Refused).failure
                } else {
                    (engine.resumePendingJob(expectedArchive = archive, expectedDestination = dest,
                        password = entered?.toCharArray()) as LowSpaceRunResult.Failed).failure
                }
                assertEquals(why, refused)
                assertEquals(writes, access.writes)
                assertArrayEquals(interrupted, access.bytes)
            }
            val result = if (rollback) {
                assertEquals(LowSpaceRecoveryResult.RolledBack, engine.rollbackPendingCut(archive, dest, password = pw))
                assertArrayEquals(original, access.bytes)
                engine.run(archive, dest, true, password = pw)
            } else engine.resumePendingJob(expectedArchive = archive, expectedDestination = dest, password = pw)
            assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
            verifyOutputs(dest)
            val retained = LowSpaceRarFormat.parse(source(access.bytes), LowSpaceLimits(), allowEmpty = true,
                password = password.toByteArray())
            assertTrue(retained.entries.isEmpty())
            assertTrue(retained.rarUserMetadata)
            assertFalse(access.bytes.containsText("private comment only for test"))
            assertNull(engine.loadPendingJob())
            pw.fill('\u0000')
        }
    }
}
