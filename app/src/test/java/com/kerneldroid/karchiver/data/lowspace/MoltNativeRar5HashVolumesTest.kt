package com.kerneldroid.karchiver.data.lowspace

import com.kerneldroid.karchiver.data.RustBridge
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.zip.CRC32

class MoltNativeRar5HashVolumesTest {
    @get:Rule val tmp = TemporaryFolder()
    private val capacity = 16384

    private fun payload(i: Int): ByteArray {
        val random = (0 until 196).flatMap { j ->
            MessageDigest.getInstance("SHA-256").digest("Molt native compressed volume $i:$j".toByteArray()).asIterable()
        }.toByteArray()
        return random + "Native RAR5 split compressed member proof.\n".repeat(100).toByteArray().copyOf(8192 - random.size)
    }

    private fun name(i: Int) = "item-${i.toString().padStart(2, '0')}.bin"

    /** Real vendor RAR 7.30 native volume sets, -htb -s- -qo- -v16384b,
     * independently compressed (-m3) and regular Store (-m0). */
    private fun parts(resource: String, width: Int): List<File> {
        val bytes = checkNotNull(javaClass.getResourceAsStream("/molt/$resource")).use { it.readBytes() }
        val root = tmp.newFolder()
        return (bytes.indices step capacity).mapIndexed { i, offset ->
            File(root, "archive.part${(i + 1).toString().padStart(width, '0')}.rar").apply {
                writeBytes(bytes.copyOfRange(offset, minOf(bytes.size, offset + capacity)))
            }
        }
    }

    private fun parse(parts: List<File>) = MoltSplitArchiveAccess.open(parts.first(), false).use {
        MoltRar5Volumes.parse(it, capacity.toLong(), LowSpaceLimits())
    }

    @Test fun stockHashOnlyCompressedFragmentsAndWholeFilesAreVerifiedAndResumable() {
        assumeTrue(RustBridge.isLoaded())
        val parts = parts("native-rar5-hash-compressed.bin", 2)
        val originalIds = parts.map(::directNamedIdentity)
        val parsed = parse(parts)
        assertEquals(70, parsed.entries.size)
        assertTrue(parsed.entries.all { it.crc32 == null && it.rar5Encoded })
        assertEquals(26, parsed.entries.sumOf { e -> e.rarStoredParts!!.count { it.packedHash != null } })
        val dest = tmp.newFolder()
        val journal = tmp.newFolder()
        val engine = LowSpaceZipEngine(journal)
        var pause = false
        val first = engine.run(parts.first(), dest, true, onProgress = {
            if (it.phase == LowSpacePhase.SHRINKING) pause = true
        }, isCancelled = { pause })
        assertTrue(first.toString(), first is LowSpaceRunResult.Paused)
        assertEquals(64, (first as LowSpaceRunResult.Paused).filesDone)
        assertEquals(6, engine.inspect(parts.first(), dest).fileCount)
        val result = LowSpaceZipEngine(journal).resumePendingJob(expectedArchive = parts.first(), expectedDestination = dest)
        assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
        assertEquals(originalIds, parts.map(::directNamedIdentity))
        assertTrue(parts.drop(1).all { it.length() == 0L })
        assertEquals(70, dest.listFiles()!!.size)
        repeat(70) { i -> assertArrayEquals(name(i), payload(i), File(dest, name(i)).readBytes()) }
    }

    @Test fun stockHashOnlyStoreIncludesEmptyFileAndDirectory() {
        assumeTrue(RustBridge.isLoaded())
        val parts = parts("native-rar5-hash-store.bin", 1)
        val parsed = parse(parts)
        assertEquals(12, parsed.entries.count { !it.isDirectory })
        assertEquals(1, parsed.entries.count { it.isDirectory })
        assertTrue(parsed.entries.filterNot { it.isDirectory }.all { it.crc32 == null && it.rar5Encoded })
        val dest = tmp.newFolder()
        val ids = parts.map(::directNamedIdentity)
        val result = LowSpaceZipEngine(tmp.newFolder()).run(parts.first(), dest, true)
        assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
        assertEquals(ids, parts.map(::directNamedIdentity))
        assertTrue(parts.drop(1).all { it.length() == 0L })
        assertEquals(0L, File(dest, "empty.bin").length())
        assertTrue(File(dest, "empty.bin").isFile)
        assertTrue(File(dest, "dir").isDirectory)
        assertArrayEquals(payload(10), File(dest, "dir/${name(10)}").readBytes())
        repeat(10) { i -> assertArrayEquals(name(i), payload(i), File(dest, name(i)).readBytes()) }
    }

    private fun refuseUnchanged(parts: List<File>, detail: String? = null) {
        val bytes = parts.map(File::readBytes)
        val ids = parts.map(::directNamedIdentity)
        val dest = tmp.newFolder()
        val result = LowSpaceZipEngine(tmp.newFolder()).run(parts.first(), dest, false)
        assertEquals(result.toString(), LowSpaceFailure.VERIFY_FAILED, (result as LowSpaceRunResult.Failed).failure)
        if (detail != null) assertTrue(result.detail.orEmpty().contains(detail))
        assertTrue(dest.walkTopDown().none(File::isFile))
        assertEquals(ids, parts.map(::directNamedIdentity))
        parts.forEachIndexed { i, part -> assertArrayEquals(part.name, bytes[i], part.readBytes()) }
    }

    @Test fun corruptedNonfinalPackedHashRefusesBeforeAnyPublication() {
        assumeTrue(RustBridge.isLoaded())
        val parts = parts("native-rar5-hash-compressed.bin", 2)
        val fragment = parse(parts).entries.last { e ->
            e.rarStoredParts!!.any { it.packedHash != null && it.length > 0 }
        }.rarStoredParts!!.first { it.packedHash != null && it.length > 0 }
        RandomAccessFile(parts[(fragment.offset / capacity).toInt()], "rw").use {
            val offset = fragment.offset % capacity
            it.seek(offset); val byte = it.read(); it.seek(offset); it.write(byte xor 0x40)
        }
        refuseUnchanged(parts, "packed BLAKE2sp")
    }

    @Test fun modifiedFinalWholeHashWithValidHeaderCrcStillRefuses() {
        assumeTrue(RustBridge.isLoaded())
        val parts = parts("native-rar5-hash-compressed.bin", 2)
        val entry = parse(parts).entries.last { it.rarStoredParts!!.size == 1 }
        RandomAccessFile(parts[(entry.memberStartOffset / capacity).toInt()], "rw").use { io ->
            val offset = entry.memberStartOffset % capacity
            val header = ByteArray((entry.dataOffset - entry.memberStartOffset).toInt())
            io.seek(offset); io.readFully(header)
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
            vint(); assertEquals(2, vint())
            val flags = vint()
            if (flags and 1 != 0) vint()
            if (flags and 2 != 0) vint()
            val fileFlags = vint()
            vint(); vint()
            if (fileFlags and 2 != 0) at += 4
            assertEquals(0, fileFlags and 4)
            vint(); vint(); val nameBytes = vint(); at += nameBytes
            var changed = false
            while (at < header.size) {
                val length = vint(); val stop = at + length
                if (vint() == 2) {
                    assertEquals(0, vint())
                    assertEquals(32, stop - at)
                    header[at] = (header[at].toInt() xor 0x20).toByte()
                    changed = true
                }
                at = stop
            }
            assertTrue(changed)
            val crc = CRC32().apply { update(header, 4, header.size - 4) }.value
            for (i in 0..3) header[i] = (crc ushr (8 * i)).toByte()
            io.seek(offset); io.write(header)
        }
        // Physical bytes and compressed decoding are unchanged; the normal
        // member reader must reach EOF and reject only the final digest.
        refuseUnchanged(parts)
    }
}
