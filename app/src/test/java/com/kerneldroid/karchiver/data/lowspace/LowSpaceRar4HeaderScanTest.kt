package com.kerneldroid.karchiver.data.lowspace

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class LowSpaceRar4HeaderScanTest {
    @get:Rule val tmp = TemporaryFolder()
    private val password = "Molt-RAR4-hidden-test"
    private fun fixture(name: String) = checkNotNull(javaClass.getResourceAsStream("/molt/$name")).use { it.readBytes() }
    private fun source(bytes: ByteArray) = object : RandomAccessSource {
        override val length = bytes.size.toLong()
        override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) =
            bytes.copyInto(buffer, dstOffset, offset.toInt(), offset.toInt() + count).let { Unit }
        override fun close() = Unit
    }
    private fun name(i: Int) = "legacy-" + i.toString().padStart(2, '0') + ".txt"
    private fun expected(i: Int) = ("Molt encrypted RAR4 member " + i.toString().padStart(2, '0') + "\n").repeat(37).toByteArray()

    @Test fun nativeHeaderScanPropagatesCancellationWithoutTreatingItAsWrongPassword() {
        if (!LowSpaceRustBridge.isAvailable()) return
        var calls = 0
        val bytes = fixture("hidden-rar4-large-index.rar")
        try {
            LowSpaceRar4HeaderScan.open(source(bytes), password.toByteArray(), 1024 * 1024L) {
                if (++calls >= 3) throw LowSpaceException(LowSpaceFailure.CANCELLED, "test cancellation")
            }.close()
            fail("native scanner ignored cancellation")
        } catch (e: LowSpaceException) {
            assertEquals(LowSpaceFailure.CANCELLED, e.failure)
            assertEquals(3, calls)
        }
    }

    @Test fun genuine321MemberIndexRestartsEveryCbcHeaderWithOnlyOneStockSaltDerivation() {
        if (!LowSpaceRustBridge.isAvailable()) return
        val bytes = fixture("hidden-rar4-large-index.rar")
        val passwordBytes = password.toByteArray()
        var physicalRead = 0L
        val measured = object : RandomAccessSource by source(bytes) {
            override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
                physicalRead += count
                bytes.copyInto(buffer, dstOffset, offset.toInt(), offset.toInt() + count)
            }
        }
        var headerBytes = 0L
        LowSpaceRar4HeaderScan.open(measured, passwordBytes, 1024 * 1024L) {}.use { scan ->
            assertEquals(322, scan.count)
            assertEquals(1, scan.misses)
            repeat(scan.count) {
                val record = checkNotNull(scan.next())
                headerBytes += record.raw.size
                assertArrayEquals(bytes.copyOfRange(record.physical.toInt(), record.physical.toInt() + record.raw.size), record.raw)
                assertEquals(if (it == scan.count - 1) 0x7b else 0x74, record.plain[2].toInt() and 255)
                record.plain.fill(0)
            }
            assertTrue(scan.exhausted())
        }
        // No repeated 64 KiB windows, payload reads or header rereads.
        assertEquals(headerBytes, physicalRead)
        assertTrue(physicalRead < bytes.size)
        val original = LowSpaceRarFormat.parse(source(bytes), LowSpaceLimits(), password = passwordBytes)
        assertEquals(321, original.entries.size)
        val archive = tmp.newFile("large-index.rar").apply { writeBytes(bytes) }
        val dest = tmp.newFolder()
        val journal = tmp.newFolder()
        val pw = password.toCharArray()
        val plan = LowSpaceZipEngine(journal).inspect(archive, dest, password = pw)
        assertTrue(plan.toString(), plan.eligible)
        assertEquals(321, plan.fileCount)
        var pause = false
        val engine = LowSpaceZipEngine(journal)
        val result = engine.run(archive, dest, false, password = pw, onProgress = {
            if (it.phase == LowSpacePhase.SHRINKING) pause = true
        }, isCancelled = { pause })
        assertTrue(result.toString(), result is LowSpaceRunResult.Paused)
        assertNotNull(engine.loadPendingJob())
        val remaining = LowSpaceRarFormat.parse(source(archive.readBytes()), LowSpaceLimits(), password = passwordBytes)
        assertEquals(257, remaining.entries.size)
        val kept = remaining.entries.map { it.relativePath }.toSet()
        repeat(321) { i ->
            val file = File(dest, name(i))
            if (name(i) in kept) assertFalse(file.exists()) else assertArrayEquals(expected(i), file.readBytes())
        }
        val boundary = remaining.entries.last().memberEndOffset.toInt()
        assertArrayEquals(bytes.copyOf(boundary), archive.readBytes().copyOf(boundary))
        assertFalse(original.rarHidden!!.originalEnd.contentEquals(remaining.rarHidden!!.originalEnd))
        pw.fill('\u0000')
        passwordBytes.fill(0)
    }

    @Test fun stockLegacySolidHiddenResumeMaintainsEncryptedDependencyHistory() {
        if (!LowSpaceRustBridge.isAvailable()) return
        val bytes = fixture("hidden-rar4-solid.rar")
        val passwordBytes = password.toByteArray()
        val original = LowSpaceRarFormat.parse(source(bytes), LowSpaceLimits(), password = passwordBytes)
        assertTrue(original.entries.any { it.rarReplayIndex > 0 })
        val archive = tmp.newFile("legacy-solid.rar").apply { writeBytes(bytes) }
        val dest = tmp.newFolder()
        val journal = tmp.newFolder()
        val pw = password.toCharArray()
        var pause = false
        val engine = LowSpaceZipEngine(journal)
        val result = engine.run(archive, dest, false, password = pw, onProgress = {
            if (it.phase == LowSpacePhase.SHRINKING) pause = true
        }, isCancelled = { pause })
        assertTrue(result.toString(), result is LowSpaceRunResult.Paused)
        val remainder = LowSpaceRarFormat.parse(source(archive.readBytes()), LowSpaceLimits(), password = passwordBytes)
        assertEquals(1, remainder.entries.size)
        val boundary = remainder.entries.last().memberEndOffset.toInt()
        assertArrayEquals(bytes.copyOf(boundary), archive.readBytes().copyOf(boundary))
        val done = LowSpaceZipEngine(journal).resumePendingJob(expectedArchive = archive, expectedDestination = dest, password = pw)
        assertTrue(done.toString(), done is LowSpaceRunResult.Completed)
        repeat(65) { assertArrayEquals(expected(it), File(dest, name(it)).readBytes()) }
        assertNull(engine.loadPendingJob())
        pw.fill('\u0000')
        passwordBytes.fill(0)
    }
}
