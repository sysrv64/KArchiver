package com.kerneldroid.karchiver.data.lowspace

import com.kerneldroid.karchiver.data.RustBridge
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.CRC32
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class MoltHiddenRarCompatibilityTest {
    @get:Rule val tmp = TemporaryFolder()
    private val password = "Molt-empty-test"
    private fun bytes(name: String) = checkNotNull(javaClass.getResourceAsStream("/molt/$name")).use { it.readBytes() }
    private fun source(bytes: ByteArray) = object : RandomAccessSource {
        override val length = bytes.size.toLong()
        override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
            bytes.copyInto(buffer, dstOffset, offset.toInt(), offset.toInt() + count)
        }
        override fun close() = Unit
    }

    @Test fun officialProtectedLegacyAndModernEmptyFilesAreRealOutputs() {
        if (!LowSpaceRustBridge.isAvailable()) return
        for (version in listOf(4, 5)) {
            val original = bytes("hidden-rar$version-empty.rar")
            val archive = tmp.newFile("empty$version.rar").apply { writeBytes(original) }
            val dest = tmp.newFolder()
            val journal = tmp.newFolder()
            val engine = LowSpaceZipEngine(journal)
            val pw = password.toCharArray()
            val plan = engine.inspect(archive, dest, password = pw)
            assertTrue(plan.toString(), plan.eligible)
            assertTrue(plan.requiresPassword)
            assertEquals(2, plan.fileCount)
            assertEquals(1, plan.dirCount)
            val wrong = engine.run(archive, dest, false, password = "wrong".toCharArray())
            assertEquals(LowSpaceFailure.WRONG_PASSWORD, (wrong as LowSpaceRunResult.Failed).failure)
            assertArrayEquals(original, archive.readBytes())
            assertTrue(dest.listFiles()!!.isEmpty())
            val done = engine.run(archive, dest, false, password = pw)
            assertTrue(done.toString(), done is LowSpaceRunResult.Completed)
            assertArrayEquals("hello\n".toByteArray(), File(dest, "file.txt").readBytes())
            assertTrue(File(dest, "empty.txt").isFile)
            assertEquals(0L, File(dest, "empty.txt").length())
            assertTrue(File(dest, "empty-dir").isDirectory)
            val empty = LowSpaceRarFormat.parse(source(archive.readBytes()), LowSpaceLimits(), allowEmpty = true,
                password = password.toByteArray())
            assertTrue(empty.entries.isEmpty())
            assertNotNull(empty.rarHidden)
            assertNull(engine.loadPendingJob())
            pw.fill('\u0000')
        }
    }

    /** Deliberately create a valid outer encrypted header/CRC whose file
     * password MAC is wrong. This test-only rewrite must be rejected even
     * though the archive-wide password still opens the names. */
    private fun wrongDirectoryMac(original: ByteArray, entry: StoredMember, password: ByteArray): ByteArray {
        fun number(bytes: ByteArray, cursor: IntArray): Long {
            var result = 0L
            for (shift in 0..56 step 7) {
                val b = bytes[cursor[0]++].toInt() and 255
                result = result or ((b and 127).toLong() shl shift)
                if (b < 128) return result
            }
            error("unexpected test fixture vint")
        }
        val crypt = intArrayOf(12)
        number(original, crypt) // header size
        assertEquals(4L, number(original, crypt))
        assertEquals(0L, number(original, crypt)) // generic flags
        assertEquals(0L, number(original, crypt)) // encryption version
        assertEquals(1L, number(original, crypt)) // password verifier present
        val cycles = original[crypt[0]++].toInt() and 255
        val salt = original.copyOfRange(crypt[0], crypt[0] + 16)
        val check = original.copyOfRange(crypt[0] + 16, crypt[0] + 28)
        val key = checkNotNull(RustBridge.lowspaceRar5HeaderKey(salt, check, cycles, password))
        val start = entry.memberStartOffset.toInt()
        val end = entry.dataOffset.toInt()
        val iv = original.copyOfRange(start, start + 16)
        fun cipher(mode: Int) = Cipher.getInstance("AES/CBC/NoPadding").apply {
            init(mode, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        }
        val plain = cipher(Cipher.DECRYPT_MODE).doFinal(original, start + 16, end - start - 16)
        try {
            val p = intArrayOf(4)
            val n = number(plain, p)
            val logicalEnd = p[0] + n.toInt()
            assertEquals(2L, number(plain, p))
            val flags = number(plain, p)
            if (flags and 1L != 0L) number(plain, p)
            if (flags and 2L != 0L) number(plain, p)
            val fileFlags = number(plain, p)
            number(plain, p) // unpacked size
            number(plain, p) // attributes
            if (fileFlags and 2L != 0L) p[0] += 4
            assertTrue(fileFlags and 4L != 0L)
            plain[p[0]] = (plain[p[0]].toInt() xor 1).toByte()
            val crc = CRC32().apply { update(plain, 4, logicalEnd - 4) }.value
            repeat(4) { plain[it] = (crc ushr (8 * it)).toByte() }
            return original.clone().also { cipher(Cipher.ENCRYPT_MODE).doFinal(plain).copyInto(it, start + 16) }
        } finally {
            key.fill(0)
            plain.fill(0)
        }
    }

    @Test fun ownWriterProtectedDirectoryPasswordVerifiersAndCreatorRecordAreSupported() {
        if (!LowSpaceRustBridge.isAvailable()) return
        val input = tmp.newFolder("input")
        File(input, "empty-dir").mkdir()
        val payload = "native writer hidden payload\n".toByteArray()
        File(input, "file.txt").writeBytes(payload)
        val archive = File(tmp.root, "native-writer.rar")
        val passwordBytes = password.toByteArray()
        assertEquals(RustBridge.CODE_OK, RustBridge.compressWithPasswordOptions(723091L, arrayOf(input.path), archive.path,
            3, passwordBytes, true))
        val original = archive.readBytes()
        val layout = LowSpaceRarFormat.parse(source(original), LowSpaceLimits(), password = passwordBytes)
        assertTrue(layout.entries.count { it.isDirectory && it.encrypted } >= 2)
        val dest = tmp.newFolder()
        val journal = tmp.newFolder()
        val engine = LowSpaceZipEngine(journal)
        val damaged = wrongDirectoryMac(original, layout.entries.first { it.isDirectory && it.encrypted }, passwordBytes)
        archive.writeBytes(damaged)
        assertTrue(engine.inspect(archive, dest, password = password.toCharArray()).eligible)
        val rejected = engine.run(archive, dest, false, password = password.toCharArray())
        assertEquals(rejected.toString(), LowSpaceFailure.WRONG_PASSWORD, (rejected as LowSpaceRunResult.Failed).failure)
        assertArrayEquals(damaged, archive.readBytes())
        assertTrue(dest.listFiles()!!.isEmpty())
        assertNull(engine.loadPendingJob())
        archive.writeBytes(original)
        val done = engine.run(archive, dest, false, password = password.toCharArray())
        assertTrue(done.toString(), done is LowSpaceRunResult.Completed)
        assertArrayEquals(payload, File(dest, "input/file.txt").readBytes())
        assertTrue(File(dest, "input/empty-dir").isDirectory)
        val empty = LowSpaceRarFormat.parse(source(archive.readBytes()), LowSpaceLimits(), allowEmpty = true, password = passwordBytes)
        assertTrue(empty.entries.isEmpty())
        assertNotNull(empty.rarHidden)
        assertNull(engine.loadPendingJob())
        passwordBytes.fill(0)
    }
}
