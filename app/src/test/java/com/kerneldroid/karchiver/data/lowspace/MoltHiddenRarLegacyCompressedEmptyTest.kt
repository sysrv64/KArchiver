package com.kerneldroid.karchiver.data.lowspace

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class MoltHiddenRarLegacyCompressedEmptyTest {
    @get:Rule val tmp = TemporaryFolder()
    private fun source(bytes: ByteArray) = object : RandomAccessSource {
        override val length = bytes.size.toLong()
        override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) =
            bytes.copyInto(buffer, dstOffset, offset.toInt(), offset.toInt() + count).let { Unit }
        override fun close() = Unit
    }

    @Test fun exactEncryptedCompressedEmptyBlockAuthenticatesBeforeAnyOutput() {
        if (!LowSpaceRustBridge.isAvailable()) return
        val bytes = checkNotNull(javaClass.getResourceAsStream("/molt/hidden-rar4-empty16.rar")).use { it.readBytes() }
        val pw = "Molt-empty16-test".toCharArray()
        val password = "Molt-empty16-test".toByteArray()
        val layout = LowSpaceRarFormat.parse(source(bytes), LowSpaceLimits(), password = password)
        val empty = layout.entries.single { it.relativePath == "empty.txt" }
        assertTrue(empty.encrypted)
        assertEquals(0L, empty.size)
        assertEquals(16L, empty.memberEndOffset - empty.dataOffset)
        assertFalse(LowSpaceRarFormat.needsSeekableStream(empty))
        val archive = tmp.newFile("empty16.rar").apply { writeBytes(bytes) }
        val dest = tmp.newFolder()
        val journal = tmp.newFolder()
        val engine = LowSpaceZipEngine(journal)
        val damaged = bytes.clone().apply {
            val at = empty.dataOffset.toInt() + 15
            this[at] = (this[at].toInt() xor 1).toByte()
        }
        archive.writeBytes(damaged)
        val rejected = engine.run(archive, dest, false, password = pw)
        assertEquals(rejected.toString(), LowSpaceFailure.WRONG_PASSWORD, (rejected as LowSpaceRunResult.Failed).failure)
        assertArrayEquals(damaged, archive.readBytes())
        assertTrue(dest.listFiles()!!.isEmpty())
        assertNull(engine.loadPendingJob())
        archive.writeBytes(bytes)
        val done = engine.run(archive, dest, false, password = pw)
        assertTrue(done.toString(), done is LowSpaceRunResult.Completed)
        assertArrayEquals("Molt hidden compressed empty companion\n".toByteArray(), File(dest, "companion.txt").readBytes())
        assertTrue(File(dest, "empty.txt").isFile)
        assertEquals(0L, File(dest, "empty.txt").length())
        val remainder = LowSpaceRarFormat.parse(source(archive.readBytes()), LowSpaceLimits(), allowEmpty = true, password = password)
        assertTrue(remainder.entries.isEmpty())
        assertNotNull(remainder.rarHidden)
        assertNull(engine.loadPendingJob())
        pw.fill('\u0000')
        password.fill(0)
    }
}
