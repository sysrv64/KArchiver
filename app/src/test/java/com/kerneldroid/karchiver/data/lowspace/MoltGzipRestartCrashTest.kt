package com.kerneldroid.karchiver.data.lowspace

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.Random
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Real child-JVM exits around the first independently framed cut. */
class MoltGzipRestartCrashTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun frame(index: Int, data: ByteArray, last: Boolean): ByteArray {
        val header = ByteArray(512)
        "record-$index.dat".toByteArray().copyInto(header)
        fun octal(value: Int, at: Int, width: Int) {
            value.toString(8).padStart(width - 1, '0').toByteArray().copyInto(header, at)
        }
        octal(420, 100, 8); octal(0, 108, 8); octal(0, 116, 8)
        octal(data.size, 124, 12); octal(0, 136, 12)
        header.fill(32, 148, 156)
        header[156] = '0'.code.toByte()
        byteArrayOf(117, 115, 116, 97, 114, 0, 48, 48).copyInto(header, 257)
        octal(header.sumOf { it.toInt() and 255 }, 148, 7)
        header[155] = 32
        return ByteArrayOutputStream().apply {
            GZIPOutputStream(this).use { gz ->
                gz.write(header); gz.write(data)
                gz.write(ByteArray((512 - data.size % 512) % 512))
                if (last) gz.write(ByteArray(1024))
            }
        }.toByteArray()
    }

    @Test fun haltBeforeDuringAndAfterTruncateRecoversIndependentFrame() {
        assumeTrue(LowSpaceRustBridge.isAvailable())
        assumeTrue(System.getProperty("os.name") == "Linux")
        val payloads = (0..2).map { i -> ByteArray(256 * 1024).also { Random(201L + i).nextBytes(it) } }
        val frames = payloads.mapIndexed { i, data -> frame(i, data, i == payloads.lastIndex) }
        fun unpack(frame: ByteArray) = java.util.zip.GZIPInputStream(frame.inputStream()).use { it.readBytes() }
        val single = ByteArrayOutputStream().apply {
            GZIPOutputStream(this, 65536, true).use { gz ->
                frames.forEachIndexed { i, part ->
                    gz.write(unpack(part))
                    if (i < frames.lastIndex) gz.flush()
                }
            }
        }.toByteArray()
        val marker = checkNotNull(MoltFrame.trailer(LowSpaceFormatKind.TAR_GZ))
        for (singleMember in listOf(false, true)) {
            val original = if (singleMember) single else frames.reduce(ByteArray::plus)
            for ((mode, rollback) in listOf(
                "before-write" to true, "torn" to true, "torn" to false,
                "synced" to false, "after-truncate" to false
            )) {
                val dir = tmp.newFolder()
                val archive = File(dir, "fixture.tar.gz").apply { writeBytes(original) }
                val dest = File(dir, "output").apply { mkdir() }
                val journal = File(dir, "wal").apply { mkdir() }
                val child = ProcessBuilder(
                    File(System.getProperty("java.home"), "bin/java").path,
                    "-Xmx256m", "-XX:ActiveProcessorCount=2",
                    "-Djava.library.path=" + System.getProperty("java.library.path"),
                    "-cp", System.getProperty("java.class.path"), MoltGzipRestartCrashChild::class.java.name,
                    archive.path, dest.path, journal.path, mode
                ).redirectErrorStream(true).start()
                if (!child.waitFor(90, TimeUnit.SECONDS)) {
                    child.destroyForcibly()
                    fail("Timed out at $mode")
                }
                val output = child.inputStream.bufferedReader().use { it.readText() }
                assertEquals("$mode: $output", 73, child.exitValue())
                val engine = LowSpaceZipEngine(journal)
                val pending = checkNotNull(engine.loadPendingJob())
                assertEquals(MoltRecoveryStage.CUT_INTENT, pending.recoveryStage)
                assertEquals(2, pending.remainingEntries)
                assertArrayEquals(payloads[2], File(dest, "record-2.dat").readBytes())
                assertEquals(setOf("record-2.dat"), dest.list()!!.toSet())
                if (mode == "before-write") assertArrayEquals(original, archive.readBytes())
                if (mode == "after-truncate") {
                    if (singleMember) {
                        assertArrayEquals(unpack(frames[0]) + unpack(frames[1]) + ByteArray(1024), unpack(archive.readBytes()))
                    } else assertArrayEquals(frames[0] + frames[1] + marker, archive.readBytes())
                }
                if (rollback) {
                    assertEquals(LowSpaceRecoveryResult.RolledBack,
                        engine.rollbackPendingCut(archive, dest, pending.journalGeneration))
                    assertArrayEquals(original, archive.readBytes())
                }
                val result = if (rollback) engine.run(archive, dest, deleteEmptyZip = false)
                    else engine.resumePendingJob(expectedArchive = archive, expectedDestination = dest,
                        expectedGeneration = pending.journalGeneration)
                assertTrue("$mode: $result", result is LowSpaceRunResult.Completed)
                payloads.forEachIndexed { i, data -> assertArrayEquals(data, File(dest, "record-$i.dat").readBytes()) }
                assertArrayEquals(marker, archive.readBytes())
                assertNull(engine.loadPendingJob())
            }
        }
    }
}

object MoltGzipRestartCrashChild {
    @JvmStatic fun main(args: Array<String>) {
        val archiveFile = File(args[0]).canonicalFile
        val mode = args[3]
        val raf = RandomAccessFile(archiveFile, "rw")
        val access = object : LowSpaceArchiveAccess {
            override val archive = archiveFile
            override val device = (Files.getAttribute(archive.toPath(), "unix:dev") as Number).toLong()
            override val inode = (Files.getAttribute(archive.toPath(), "unix:ino") as Number).toLong()
            override val identity = "$device:$inode"
            override val length get() = raf.length()
            private var truncated = false
            override fun verifyNamedSource() =
                (Files.getAttribute(archive.toPath(), "unix:dev") as Number).toLong() == device &&
                    (Files.getAttribute(archive.toPath(), "unix:ino") as Number).toLong() == inode
            override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
                raf.seek(offset); raf.readFully(buffer, dstOffset, count)
            }
            override fun writeFully(offset: Long, buffer: ByteArray, srcOffset: Int, count: Int) {
                if (mode == "before-write") Runtime.getRuntime().halt(73)
                raf.seek(offset)
                if (mode == "torn-size" && offset == 0L) {
                    // Write only the low two bytes of this fixture's 4-byte FCS.
                    raf.write(buffer, srcOffset, minOf(8, count)); raf.fd.sync()
                    Runtime.getRuntime().halt(73)
                }
                if (mode == "torn") {
                    raf.write(buffer, srcOffset, maxOf(1, count / 2)); raf.fd.sync()
                    Runtime.getRuntime().halt(73)
                }
                raf.write(buffer, srcOffset, count)
            }
            override fun truncate(newLength: Long) { raf.setLength(newLength); truncated = true }
            override fun sync() {
                raf.fd.sync()
                if ((mode == "synced" && !truncated) || (mode == "after-truncate" && truncated))
                    Runtime.getRuntime().halt(73)
            }
            override fun close() = raf.close()
        }
        access.use {
            val result = LowSpaceZipEngine(File(args[2]), archiveAccess = it)
                .run(archiveFile, File(args[1]), deleteEmptyZip = false)
            error("Expected crash, got $result")
        }
    }
}
