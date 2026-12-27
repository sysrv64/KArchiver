package com.kerneldroid.karchiver.data.lowspace

import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.CRC32

class MoltRarEncryptedCopyReferenceTest {
    @get:Rule val tmp = TemporaryFolder()
    @Before fun requiresNative() { assumeTrue("native decoder unavailable", LowSpaceRustBridge.isAvailable()) }
    private val password = "fixture-copy".toCharArray()
    private val payload = ByteArray(10240) { it.toByte() }

    private fun fixture(compressed: Boolean) = checkNotNull(javaClass.getResourceAsStream(
        "/molt/rar5-encrypted-${if (compressed) "compressed" else "stored"}-copy.rar"
    )).use { it.readBytes() }

    private fun layout(archive: File) = openDirectLowSpaceArchive(archive, false).use {
        LowSpaceRar5.parse(it, LowSpaceLimits())
    }

    @Test fun encryptedStoredSourceUsesAuthenticatedIndependentOutput() = verifyCopies(false)
    @Test fun encryptedCompressedSourceUsesAuthenticatedIndependentOutput() = verifyCopies(true)

    private fun verifyCopies(compressed: Boolean) {
        val original = fixture(compressed)
        val archive = tmp.newFile("encrypted.rar").apply { writeBytes(original) }
        val destination = tmp.newFolder()
        val state = tmp.newFolder()
        val engine = LowSpaceZipEngine(state)
        val index = layout(archive)
        assertEquals(64, index.entries.count { it.rarCopySource?.verifier != null })
        val plan = engine.inspect(archive, destination)
        assertTrue(plan.toString(), plan.eligible && plan.requiresPassword)
        for ((bad, failure) in listOf(null to LowSpaceFailure.PASSWORD_REQUIRED,
            "wrong".toCharArray() to LowSpaceFailure.WRONG_PASSWORD)) {
            val denied = engine.run(archive, destination, false, password = bad)
            assertEquals(denied.toString(), failure, (denied as LowSpaceRunResult.Failed).failure)
            assertArrayEquals(original, archive.readBytes())
            assertTrue(destination.listFiles()!!.isEmpty())
            assertNull(engine.loadPendingJob())
        }
        var pause = false
        val paused = engine.run(archive, destination, false, password = password, onProgress = {
            if (it.phase == LowSpacePhase.SHRINKING) pause = true
        }, isCancelled = { pause })
        assertTrue(paused.toString(), paused is LowSpaceRunResult.Paused)
        assertEquals(63, (paused as LowSpaceRunResult.Paused).filesDone)
        assertTrue(layout(archive).entries.any { it.rarCopySource?.verifier != null })
        val remaining = archive.readBytes()
        val published = destination.walkTopDown().filter { it.isFile }.associate { it.relativeTo(destination).path to it.readBytes().toList() }
        for ((bad, failure) in listOf(null to LowSpaceFailure.PASSWORD_REQUIRED,
            "wrong".toCharArray() to LowSpaceFailure.WRONG_PASSWORD)) {
            val denied = engine.resumePendingJob(expectedArchive = archive, expectedDestination = destination, password = bad)
            assertEquals(denied.toString(), failure, (denied as LowSpaceRunResult.Failed).failure)
            assertArrayEquals(remaining, archive.readBytes())
            assertEquals(published, destination.walkTopDown().filter { it.isFile }.associate {
                it.relativeTo(destination).path to it.readBytes().toList()
            })
        }
        val done = LowSpaceZipEngine(state).resumePendingJob(expectedArchive = archive,
            expectedDestination = destination, password = password)
        assertTrue(done.toString(), done is LowSpaceRunResult.Completed)
        assertEquals(65, destination.walkTopDown().count(File::isFile))
        repeat(65) { assertArrayEquals(payload, File(destination, "many/file-${it.toString().padStart(3, '0')}.bin").readBytes()) }
    }

    @Test fun damagedOriginalCiphertextCannotPublishReferences() {
        val bytes = fixture(true)
        val archive = tmp.newFile("damaged-source.rar").apply { writeBytes(bytes) }
        val source = checkNotNull(layout(archive).entries.first { it.rarCopySource?.verifier != null }.rarCopySource)
        bytes[source.dataOffset.toInt()] = (bytes[source.dataOffset.toInt()].toInt() xor 1).toByte()
        archive.writeBytes(bytes)
        val destination = tmp.newFolder()
        val engine = LowSpaceZipEngine(tmp.newFolder())
        val denied = engine.run(archive, destination, false, password = password)
        assertTrue(denied.toString(), denied is LowSpaceRunResult.Failed)
        assertArrayEquals(bytes, archive.readBytes())
        assertTrue(destination.listFiles()!!.isEmpty())
        assertNull(engine.loadPendingJob())
    }

    @Test fun damagedReferenceMacIsNotSubstitutedByValidTargetPassword() {
        val original = fixture(true)
        val archive = tmp.newFile("damaged.rar").apply { writeBytes(original) }
        val entry = layout(archive).entries.first { it.rarCopySource?.verifier != null }
        val bytes = original.clone()
        var at = entry.memberStartOffset.toInt() + 4
        fun number(): Long {
            var n = 0L; var shift = 0
            do {
                val b = bytes[at++].toInt() and 255
                n = n or ((b.toLong() and 127) shl shift)
                shift += 7
                if (b < 128) return n
            } while (shift < 63)
            error("Invalid fixture")
        }
        number() // header size
        assertEquals(2L, number())
        val headerFlags = number()
        if (headerFlags and 1 != 0L) number()
        if (headerFlags and 2 != 0L) number()
        val fileFlags = number()
        number(); number() // logical size, attributes
        if (fileFlags and 2 != 0L) at += 4
        assertTrue(fileFlags and 4 != 0L)
        bytes[at] = (bytes[at].toInt() xor 1).toByte()
        val start = entry.memberStartOffset.toInt()
        val crc = CRC32().apply { update(bytes, start + 4, entry.dataOffset.toInt() - start - 4) }.value
        repeat(4) { bytes[start + it] = (crc ushr (it * 8)).toByte() }
        archive.writeBytes(bytes)
        val destination = tmp.newFolder()
        val engine = LowSpaceZipEngine(tmp.newFolder())
        assertTrue(engine.inspect(archive, destination).eligible)
        val denied = engine.run(archive, destination, false, password = password)
        assertEquals(denied.toString(), LowSpaceFailure.WRONG_PASSWORD, (denied as LowSpaceRunResult.Failed).failure)
        assertArrayEquals(bytes, archive.readBytes())
        assertTrue(destination.listFiles()!!.isEmpty())
        assertNull(engine.loadPendingJob())
    }
}
