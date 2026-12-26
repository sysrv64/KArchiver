package com.kerneldroid.karchiver.data.lowspace

import com.kerneldroid.karchiver.data.RustBridge
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.zip.CRC32

class MoltRarRecoveryTest {
    @get:Rule val tmp = TemporaryFolder()
    private val signature = byteArrayOf(82, 97, 114, 33, 26, 7, 1, 0)
    private val end = byteArrayOf(25, -78, 58, 53, 3, 5, 0, 0)
    private fun vint(value: Int): ByteArray =
        if (value < 128) byteArrayOf(value.toByte()) else byteArrayOf((128 or (value and 127)).toByte()) + vint(value ushr 7)
    private fun crc(bytes: ByteArray) = CRC32().apply { update(bytes) }.value.let { c ->
        ByteArray(4) { (c ushr (8 * it)).toByte() }
    }
    private fun header(fields: ByteArray): ByteArray = (vint(fields.size) + fields).let { crc(it) + it }

    private fun main(boundary: Int): ByteArray {
        val offset = boundary - signature.size
        return signature + header(byteArrayOf(1, 5, 7, 8, 6, 1, 2,
            (128 or (offset and 127)).toByte(), (128 or ((offset ushr 7) and 127)).toByte(),
            (128 or ((offset ushr 14) and 127)).toByte(), (offset ushr 21).toByte()))
    }

    private fun member(name: String, payload: ByteArray): ByteArray = header(
        byteArrayOf(2,2) + vint(payload.size) + byteArrayOf(4) + vint(payload.size) + byteArrayOf(32) +
            crc(payload) + byteArrayOf(0,0) + vint(name.length) + name.toByteArray()
    ) + payload

    private fun comment(bytes: ByteArray): ByteArray = header(
        byteArrayOf(3,2) + vint(bytes.size) + byteArrayOf(4) + vint(bytes.size) + byteArrayOf(0) +
            crc(bytes) + byteArrayOf(0,0,3,67,77,84)
    ) + bytes

    private fun rrService(payload: ByteArray, percent: Int): ByteArray = header(
        byteArrayOf(3,7,3) + vint(payload.size) + byteArrayOf(4) + vint(payload.size) +
            byteArrayOf(0) + crc(payload) + byteArrayOf(0,0,2,82,82,2,7,percent.toByte())
    ) + payload + end

    private fun bytesFor(i: Int) = ByteArray(503 + i) { ((it * 31 + i) % 251).toByte() }
    private data class Fixture(val full: ByteArray, val prefix: ByteArray, val serviceBytes: ByteArray, val parity: ByteArray)
    private fun fixture(files: Int = 3, metadata: Boolean = true): Fixture {
        val cmt = if (metadata) comment("keep recovery property".toByteArray()) else byteArrayOf()
        val body = (0 until files).fold(cmt) { all, index ->
            all + member("nested/file-$index", bytesFor(index))
        }
        val prefix = main(main(24).size + body.size) + body
        val parity = checkNotNull(RustBridge.lowspaceBuildRar5Recovery(prefix, 10))
        val rr = rrService(parity,10)
        return Fixture(prefix + rr, prefix, rr, parity)
    }

    private fun sourceLayout(bytes: ByteArray, allowEmpty: Boolean = false): StoredArchive =
        LowSpaceRar5.parse(object : RandomAccessSource {
            override val length = bytes.size.toLong()
            override fun close() = Unit
            override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
                assertTrue("Unbounded RR read", count <= 65536)
                bytes.copyInto(buffer, dstOffset, offset.toInt(), offset.toInt() + count)
            }
        }, LowSpaceLimits(), allowEmpty = allowEmpty)

    @Test fun regeneratesRecoveryAfterEachCutAndProtectsRemainingMetadata() {
        assumeTrue(LowSpaceRustBridge.isAvailable())
        val original = fixture(130)
        val archive = tmp.newFile().apply { writeBytes(original.full) }
        val dest = tmp.newFolder()
        val journal = tmp.newFolder()
        val e = LowSpaceZipEngine(journal)
        assertEquals(130,e.inspect(archive,dest).fileCount)
        var stop = false
        val paused = e.run(archive,dest,true,onProgress={
            if (it.phase == LowSpacePhase.SHRINKING) stop = true
        },isCancelled={stop})
        assertTrue(paused.toString(),paused is LowSpaceRunResult.Paused)
        val remaining = sourceLayout(archive.readBytes())
        assertTrue(remaining.entries.size in 1 until 130)
        assertEquals(10,remaining.rarRecovery?.percent)
        assertEquals(130 - remaining.entries.size, dest.walkTopDown().count(File::isFile))
        val completed = LowSpaceZipEngine(journal).resumePendingJob(expectedArchive = archive, expectedDestination = dest)
        assertTrue(completed.toString(),completed is LowSpaceRunResult.Completed)
        assertFalse((completed as LowSpaceRunResult.Completed).deletedEmptyZip)
        repeat(130) { assertArrayEquals(bytesFor(it),File(dest,"nested/file-$it").readBytes()) }
        val empty = sourceLayout(archive.readBytes(),true)
        assertTrue(empty.entries.isEmpty())
        assertTrue(empty.rarUserMetadata)
        assertEquals(10,empty.rarRecovery?.percent)
    }

    @Test fun groupsTinyMembersWhenParityGeometryWouldOtherwiseGrowTheArchive() {
        assumeTrue(LowSpaceRustBridge.isAvailable())
        // A boundary just below 1 KiB uses one ~1 KiB parity shard.
        // The next tiny record crosses into two data shards, shrinking
        // that same protection to ~512 bytes. Those two entries must
        // therefore be extracted together when going backwards.
        val leading = comment("keep".toByteArray())
        val firstSize = (800..1000).first { size ->
            main(24).size + leading.size + member("a",ByteArray(size)).size in 1018..1023
        }
        val first = ByteArray(firstSize) { it.toByte() }
        val b = byteArrayOf(42)
        val c = ByteArray(1000) { (it * 7).toByte() }
        val body = leading + member("a",first) + member("b",b) + member("c",c)
        val prefix = main(main(24).size + body.size) + body
        val data = prefix + rrService(checkNotNull(RustBridge.lowspaceBuildRar5Recovery(prefix,10)),10)
        val layout = sourceLayout(data)
        assertTrue(layout.rarRecovery!!.groups.any { it.end - it.start > 1 })
        assertTrue(layout.rarRecovery.groups.all { it.reclaimed > 0 })
        val source = tmp.newFile().apply { writeBytes(data) }
        val dest = tmp.newFolder()
        val e = LowSpaceZipEngine(tmp.newFolder())
        assertTrue(e.inspect(source,dest).eligible)
        val done = e.run(source,dest,true)
        assertTrue(done.toString(),done is LowSpaceRunResult.Completed)
        assertArrayEquals(first,File(dest,"a").readBytes())
        assertArrayEquals(b,File(dest,"b").readBytes())
        assertArrayEquals(c,File(dest,"c").readBytes())
        assertEquals(10,sourceLayout(source.readBytes(),true).rarRecovery?.percent)
    }

    @Test fun rejectsWrongParityAndProtectedSourceMutationBeforeAnyPublication() {
        assumeTrue(LowSpaceRustBridge.isAvailable())
        val f = fixture(32)
        val badParity = f.parity.clone().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() }
        val changed = f.prefix.clone().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() }
        val cases = listOf(
            f.prefix + rrService(badParity,10), // Valid enclosing service CRC; damaged recovery shard.
            changed + f.serviceBytes,
            f.prefix + rrService(f.parity,20), // Mismatched recovery percentage.
            f.prefix + rrService(f.parity,21), // Beyond supported profile.
            f.full.copyOf(f.full.size-1)
        )
        val archive = tmp.newFile()
        val dest = tmp.newFolder()
        val e = LowSpaceZipEngine(tmp.newFolder())
        for ((n,bad) in cases.withIndex()) {
            archive.writeBytes(bad)
            assertFalse("case $n",e.inspect(archive,dest).eligible)
            assertTrue(e.run(archive,dest) is LowSpaceRunResult.Failed)
            assertArrayEquals(bad,archive.readBytes())
            assertTrue(dest.listFiles()!!.isEmpty())
        }
    }

    @Test fun rollForwardOrRollbackAfterPartialRecoveryTrailerAndLocatorWrites() {
        assumeTrue(LowSpaceRustBridge.isAvailable())
        for (phase in listOf("trailer","prefix","before-truncate","after-truncate")) {
            for (action in listOf("resume","rollback","tamper")) {
                val f = fixture()
                val source = File(tmp.root, "$phase-$action")
                val dest = tmp.newFolder()
                val journal = tmp.newFolder()
                val ctx = "$phase/$action"
                val access = object : LowSpaceArchiveAccess {
                    var bytes = f.full.clone()
                    var interrupted = false
                    override val archive = source
                    override val inode = 42L
                    override val device = (Files.getAttribute(dest.toPath(),"unix:dev") as Number).toLong()
                    override val identity = "rr-test:$device:$inode"
                    override val length get() = bytes.size.toLong()
                    override fun sync() = Unit
                    override fun verifyNamedSource() = true
                    override fun close() = Unit
                    fun stop(): Nothing { interrupted = true; throw IOException("Injected $ctx") }
                    override fun truncate(newLength: Long) {
                        if (!interrupted && phase == "before-truncate") stop()
                        bytes = bytes.copyOf(newLength.toInt())
                        if (!interrupted && phase == "after-truncate") stop()
                    }
                    override fun readFully(offset:Long, buffer:ByteArray,dstOffset:Int,count:Int) {
                        bytes.copyInto(buffer,dstOffset,offset.toInt(),offset.toInt()+count)
                    }
                    override fun writeFully(offset:Long, buffer:ByteArray,srcOffset:Int,count:Int) {
                        val fail = !interrupted && ((phase=="trailer" && offset!=0L) || (phase=="prefix" && offset==0L))
                        val n = if (fail) minOf(count,if(offset==0L) 12 else 3) else count
                        buffer.copyInto(bytes,offset.toInt(),srcOffset,srcOffset+n)
                        if (fail) stop()
                    }
                }
                val e = LowSpaceZipEngine(journal,archiveAccess=access)
                val failed = e.run(source,dest,true)
                assertTrue("$ctx: $failed",failed is LowSpaceRunResult.Failed && access.interrupted)
                val restarted = LowSpaceZipEngine(journal,archiveAccess=access)
                assertNotNull(ctx,restarted.loadPendingJob())
                when (action) {
                    "resume" -> {
                        val done = restarted.resumePendingJob(expectedArchive=source,expectedDestination=dest)
                        assertTrue("$ctx: $done",done is LowSpaceRunResult.Completed)
                        val remainder = sourceLayout(access.bytes,true)
                        assertTrue(remainder.entries.isEmpty())
                        assertEquals(10,remainder.rarRecovery?.percent)
                    }
                    "rollback" -> {
                        val before = access.bytes.clone()
                        val r = restarted.rollbackPendingCut(source,dest)
                        if (phase == "after-truncate") {
                            assertFalse(ctx,r == LowSpaceRecoveryResult.RolledBack)
                            assertArrayEquals(before,access.bytes)
                        } else {
                            assertEquals(ctx,LowSpaceRecoveryResult.RolledBack,r)
                            assertArrayEquals(ctx,f.full,access.bytes) // Original parity exact.
                        }
                    }
                    else -> {
                        val pos = main(24).size + 5 // Retained archive comment header
                        access.bytes[pos] = (access.bytes[pos].toInt() xor 1).toByte()
                        val before = access.bytes.clone()
                        assertTrue(ctx,restarted.resumePendingJob(expectedArchive=source,expectedDestination=dest) is LowSpaceRunResult.Failed)
                        assertArrayEquals(ctx,before,access.bytes)
                    }
                }
                repeat(3) { assertArrayEquals(ctx,bytesFor(it),File(dest,"nested/file-$it").readBytes()) }
            }
        }
    }
}
