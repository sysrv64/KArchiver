package com.kerneldroid.karchiver.data.lowspace

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.zip.CRC32

class MoltLegacyRarRecoveryTest {
    @get:Rule val tmp = TemporaryFolder()
    private val sig = byteArrayOf(82,97,114,33,26,7,0)
    private val end = LowSpaceRarFormat.endHeader
    private fun crc(b: ByteArray) = CRC32().apply { update(b) }.value
    private fun word(n: Long, count: Int) = ByteArray(count) { (n ushr (8 * it)).toByte() }
    private fun ByteArray.checkedHeader(): ByteArray = word(crc(copyOfRange(2,size)),2) + copyOfRange(2,size)
    private fun payload(i: Int) = ByteArray(611+i) { ((it*31+i)%251).toByte() }

    private fun main(flags: Int = 0x40): ByteArray = sig +
        (byteArrayOf(0,0,0x73) + word(flags.toLong(),2) + word(13,2) + ByteArray(6)).checkedHeader()

    private fun header(name: String, data: ByteArray, type: Int = 0x74, flags: Int = 0x8000, method: Int = 0x30): ByteArray =
        (byteArrayOf(0,0,type.toByte()) + word(flags.toLong(),2) + word((32+name.length).toLong(),2) +
            word(data.size.toLong(),4) + word(data.size.toLong(),4) + byteArrayOf(2) + word(crc(data),4) +
            ByteArray(4) + byteArrayOf(29,method.toByte()) + word(name.length.toLong(),2) +
            word((if (type == 0x74) 32 else 0).toLong(),4) + name.toByteArray()).checkedHeader()

    /** Independent tiny oracle: transpose padded sectors by their parity
     * residue rather than implementing the production batched range reader. */
    private fun parity(prefix: ByteArray, rows: Int): ByteArray {
        val sectors = prefix.toList().chunked(512).map { it.toByteArray().copyOf(512) }
        val table = sectors.flatMap { word(crc(it) xor 0xffffffffL,2).toList() }.toByteArray()
        val residue = (0 until rows).flatMap { row ->
            (0 until 512).map { col ->
                sectors.filterIndexed { index,_ -> index % rows == row }
                    .fold(0) { v, sector -> v xor (sector[col].toInt() and 255) }.toByte()
            }
        }.toByteArray()
        return table + residue
    }

    private fun service(prefix: ByteArray, rows: Int, classic: Boolean = false, withEnd: Boolean = true,
                        mutate: ((ByteArray) -> Unit)? = null): ByteArray {
        val data = parity(prefix,rows).also { mutate?.invoke(it) }
        val sectors = ((prefix.size+511)/512).toLong()
        val block = if (classic) {
            byteArrayOf(0,0,0x78) + word(0xc000,2) + word(26,2) + word(data.size.toLong(),4) +
                byteArrayOf(20) + word(rows.toLong(),2) + word(sectors,4) + "Protect!".toByteArray()
        } else {
            header("RR",data,type=0x7a,flags=0xc000) +
                "Protect+".toByteArray() + word(rows.toLong(),4) + word(sectors,8)
        }
        block[5] = block.size.toByte()
        block[6] = (block.size ushr 8).toByte()
        return block.checkedHeader() + data + if (withEnd) end else byteArrayOf()
    }

    private fun fixture(files: Int = 3, rows: Int = 11, classic: Boolean = false,
                        withEnd: Boolean = true): Triple<ByteArray,ByteArray,Int> {
        val comment = "preserve archive metadata".toByteArray()
        val leading = main() + header("CMT",comment,type=0x7a) + comment
        val prefix = (0 until files).fold(leading) { bytes,i ->
            val data = payload(i)
            bytes + header("dir/file-$i",data) + data
        }
        return Triple(prefix + service(prefix,rows,classic,withEnd),prefix,leading.size)
    }

    private fun layout(bytes: ByteArray, allowEmpty: Boolean = false) = LowSpaceRarFormat.parse(object : RandomAccessSource {
        override val length = bytes.size.toLong()
        override fun readFully(offset: Long, buffer: ByteArray,dstOffset: Int,count: Int) {
            assertTrue("Unbounded recovery read: $count",count <= 65536)
            bytes.copyInto(buffer,dstOffset,offset.toInt(),offset.toInt()+count)
        }
        override fun close() = Unit
    },LowSpaceLimits(),allowEmpty=allowEmpty)

    @Test fun renewsUsefulRecoveryRowsAcrossMultipleCutsAndKeepsArchiveComment() {
        val (original,_,leading) = fixture(130)
        val archive = tmp.newFile().apply { writeBytes(original) }
        val dest = tmp.newFolder()
        val journal = tmp.newFolder()
        val engine = LowSpaceZipEngine(journal)
        assertTrue(engine.inspect(archive,dest).eligible)
        assertEquals(11,layout(original).rarLegacyRecovery?.rows)
        var stop = false
        val paused = engine.run(archive,dest,true,onProgress={
            if (it.phase == LowSpacePhase.SHRINKING) stop=true
        },isCancelled={stop})
        assertTrue(paused.toString(),paused is LowSpaceRunResult.Paused)
        val retained = layout(archive.readBytes())
        assertTrue(retained.entries.size in 1 until 130)
        assertEquals(11,retained.rarLegacyRecovery?.rows)
        assertEquals(130-retained.entries.size,dest.walkTopDown().count(File::isFile))
        val done = LowSpaceZipEngine(journal).resumePendingJob(expectedArchive=archive,expectedDestination=dest)
        assertTrue(done.toString(),done is LowSpaceRunResult.Completed)
        assertFalse((done as LowSpaceRunResult.Completed).deletedEmptyZip)
        repeat(130) { assertArrayEquals(payload(it),File(dest,"dir/file-$it").readBytes()) }
        val empty = layout(archive.readBytes(),true)
        assertTrue(empty.entries.isEmpty())
        assertTrue(empty.rarUserMetadata)
        assertEquals(1,empty.rarLegacyRecovery?.rows)
        assertArrayEquals(original.copyOf(leading),archive.readBytes().copyOf(leading))
    }

    @Test fun verifiesClassicTerminalProtectRecordAndPreservesOriginalEndMarkerStyle() {
        for (hasEnd in listOf(false,true)) {
            val (original,_,leading) = fixture(70,classic=true,withEnd=hasEnd)
            val archive = tmp.newFile().apply { writeBytes(original) }
            val dest = tmp.newFolder()
            val journal = tmp.newFolder()
            val engine = LowSpaceZipEngine(journal)
            val profile = checkNotNull(layout(original).rarLegacyRecovery)
            assertTrue(profile.classic)
            assertEquals(hasEnd,profile.endMarker)
            assertTrue(engine.inspect(archive,dest).eligible)
            var pause = false
            val result = engine.run(archive,dest,true,onProgress={
                if (it.phase == LowSpacePhase.SHRINKING) pause=true
            },isCancelled={pause})
            assertTrue(result.toString(),result is LowSpaceRunResult.Paused)
            assertEquals(hasEnd,layout(archive.readBytes()).rarLegacyRecovery?.endMarker)
            val done = LowSpaceZipEngine(journal).resumePendingJob(expectedArchive=archive,expectedDestination=dest)
            assertTrue(done.toString(),done is LowSpaceRunResult.Completed)
            val empty = checkNotNull(layout(archive.readBytes(),true).rarLegacyRecovery)
            assertTrue(empty.classic)
            assertEquals(hasEnd,empty.endMarker)
            assertEquals(1,empty.rows)
            assertArrayEquals(original.copyOf(leading),archive.readBytes().copyOf(leading))
            repeat(70) { assertArrayEquals(payload(it),File(dest,"dir/file-$it").readBytes()) }
        }
    }

    @Test fun compressedProtectServiceNormalizesOnlyAfterExactParityVerification() {
        org.junit.Assume.assumeTrue(LowSpaceRustBridge.isAvailable())
        val (stored,prefix,leading) = fixture()
        // Independently compressed by RAR 6.24 (-ma4 -m3) from the
        // deterministic fixture's raw recovery table and XOR rows.
        val packed = ("081951508fd580d7a6b46a406424daa5324064812421204a64ae1213c025309289448f822d4b4ed8b634353abe06a20a3528" +
            "dafe3c07416874516a445d0513aef55ceea8b53d46c6c5475df838606619c3330cf1efb2bce7e68c32ee5799cf8387315b0e" +
            "80042c00041474bc06690603b09d20bc25d9b74fa9056d6513a05d7385b2453138fddc004f957a3777e394e35ab3f27a07bf" +
            "4fa7cbd556c2d07b7573bb47f5bd7e5cc8c889f33e78d73cfa963bda1abcbb97aa91b5be156ff1fc4cb3c43c0ae5e3b5b482" +
            "cd2c202a3c8e91faed85fc70b26907e087625a2e75f053e82e243bbef39658ff35bc54d252c9fbbbee307c931bddb97b58df" +
            "152ff3846449be88c9a0baaf96236d74145fba9b022c51c8bf6337c682e0e119121b7894e42ea195bb1ce9dac638ec756ff0" +
            "05bd233e0000a133e0000a133e0000a16140")
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val serviceHeader = stored.copyOfRange(prefix.size,prefix.size+54)
        word(packed.size.toLong(),4).copyInto(serviceHeader,7)
        serviceHeader[25] = 0x33
        val compressed = prefix + serviceHeader.checkedHeader() + packed + end
        val archive = tmp.newFile()
        val dest = tmp.newFolder()
        val engine = LowSpaceZipEngine(tmp.newFolder())
        val bad = compressed.clone().apply {
            val pos = prefix.size+54+20
            this[pos] = (this[pos].toInt() xor 0x40).toByte()
        }
        archive.writeBytes(bad)
        assertFalse(engine.inspect(archive,dest).eligible)
        assertTrue(engine.run(archive,dest) is LowSpaceRunResult.Failed)
        assertArrayEquals(bad,archive.readBytes())
        assertTrue(dest.listFiles()!!.isEmpty())
        archive.writeBytes(compressed)
        val before = checkNotNull(layout(compressed).rarLegacyRecovery)
        assertEquals(0x33,before.header[25].toInt())
        assertTrue(before.groups.any { it.end-it.start > 1 })
        assertTrue(before.groups.all { it.reclaimed > 0 })
        val done = engine.run(archive,dest,true)
        assertTrue(done.toString(),done is LowSpaceRunResult.Completed)
        assertFalse((done as LowSpaceRunResult.Completed).deletedEmptyZip)
        val retained = checkNotNull(layout(archive.readBytes(),true).rarLegacyRecovery)
        assertEquals(0x30,retained.header[25].toInt())
        assertEquals(1,retained.rows)
        assertArrayEquals(prefix.copyOf(leading),archive.readBytes().copyOf(leading))
        repeat(3) { assertArrayEquals(payload(it),File(dest,"dir/file-$it").readBytes()) }
    }

    @Test fun deletesVerifiedMetadataFreeRemainderWithSaturatedOriginalParity() {
        val data = "only member".toByteArray()
        val prefix = main() + header("single",data) + data
        val original = prefix + service(prefix,11) // More rows than protected sectors.
        val archive = tmp.newFile().apply { writeBytes(original) }
        val dest = tmp.newFolder()
        val engine = LowSpaceZipEngine(tmp.newFolder())
        assertEquals(11,layout(original).rarLegacyRecovery?.rows)
        val result = engine.run(archive,dest,true)
        assertTrue(result.toString(),result is LowSpaceRunResult.Completed)
        assertTrue((result as LowSpaceRunResult.Completed).deletedEmptyZip)
        assertFalse(archive.exists())
        assertArrayEquals(data,File(dest,"single").readBytes())
    }

    @Test fun rejectsDamagedSectorChecksumsAndParityEvenWithValidRecoveryHeaderCrc() {
        val (original,prefix,_) = fixture()
        val badMain = (main(0) + original.copyOfRange(20,original.size))
        val bad = listOf(
            prefix + service(prefix,11) { it[0] = (it[0].toInt() xor 1).toByte() },
            prefix + service(prefix,11) { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() },
            badMain, prefix+end, original.copyOf(original.size-1), // Protect+ cannot omit ENDARC.
            prefix + service(prefix,11,classic=true,withEnd=false) + byteArrayOf(1),
            (prefix + service(prefix,11,classic=true,withEnd=false)).let { it.copyOf(it.size-1) },
            prefix + service(prefix,11,classic=true,withEnd=false) { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
        )
        val archive = tmp.newFile()
        val dest = tmp.newFolder()
        val engine = LowSpaceZipEngine(tmp.newFolder())
        for (bytes in bad) {
            archive.writeBytes(bytes)
            assertFalse(engine.inspect(archive,dest).eligible)
            assertTrue(engine.run(archive,dest) is LowSpaceRunResult.Failed)
            assertArrayEquals(bytes,archive.readBytes())
            assertTrue(dest.listFiles()!!.isEmpty())
        }
    }

    @Test fun oldSizeRecoveryRestoresExactParityOrValidatesRetainedPrefixBeforeTruncate() {
        for (classic in listOf(false,true)) {
          for (phase in listOf("trailer","before-truncate","after-truncate")) {
            for (action in listOf("resume","rollback","tamper")) {
                val (original,_,leading) = fixture(classic=classic,withEnd=!classic)
                val archive = File(tmp.root,"$classic-$phase-$action")
                val dest = tmp.newFolder()
                val journal = tmp.newFolder()
                val access = object : LowSpaceArchiveAccess {
                    var bytes = original.clone()
                    var interrupted = false
                    override val archive = archive
                    override val device = (Files.getAttribute(dest.toPath(),"unix:dev") as Number).toLong()
                    override val inode = 123L
                    override val identity = "legacy-rr:$device:$inode"
                    override val length get() = bytes.size.toLong()
                    override fun verifyNamedSource() = true
                    override fun close() = Unit
                    override fun sync() = Unit
                    fun stop(): Nothing { interrupted = true; throw IOException("Injected $phase") }
                    override fun truncate(newLength: Long) {
                        if (!interrupted && phase == "before-truncate") stop()
                        bytes = bytes.copyOf(newLength.toInt())
                        if (!interrupted && phase == "after-truncate") stop()
                    }
                    override fun readFully(offset:Long,buffer:ByteArray,dstOffset:Int,count:Int) {
                        bytes.copyInto(buffer,dstOffset,offset.toInt(),offset.toInt()+count)
                    }
                    override fun writeFully(offset:Long,buffer:ByteArray,srcOffset:Int,count:Int) {
                        assertTrue("Legacy RR must not rewrite main header",offset >= leading)
                        val fail = !interrupted && phase == "trailer"
                        val n = if (fail) minOf(3,count) else count
                        buffer.copyInto(bytes,offset.toInt(),srcOffset,srcOffset+n)
                        if (fail) stop()
                    }
                }
                val engine = LowSpaceZipEngine(journal,archiveAccess=access)
                val failed = engine.run(archive,dest,true)
                assertTrue("$phase/$action: $failed",failed is LowSpaceRunResult.Failed && access.interrupted)
                val resumed = LowSpaceZipEngine(journal,archiveAccess=access)
                assertNotNull(resumed.loadPendingJob())
                when (action) {
                    "resume" -> {
                        val done = resumed.resumePendingJob(expectedArchive=archive,expectedDestination=dest)
                        assertTrue(done.toString(),done is LowSpaceRunResult.Completed)
                        assertEquals(1,layout(access.bytes,true).rarLegacyRecovery?.rows)
                    }
                    "rollback" -> {
                        val before = access.bytes.clone()
                        val result = resumed.rollbackPendingCut(archive,dest)
                        if (phase == "after-truncate") {
                            assertTrue(result is LowSpaceRecoveryResult.Refused)
                            assertArrayEquals(before,access.bytes)
                        } else {
                            assertEquals(LowSpaceRecoveryResult.RolledBack,result)
                            assertArrayEquals(original,access.bytes)
                        }
                    }
                    else -> {
                        // A retained comment byte is inside the protected prefix
                        // and outside the overwritten trailer window.
                        access.bytes[leading-1] = (access.bytes[leading-1].toInt() xor 1).toByte()
                        val before = access.bytes.clone()
                        assertTrue(resumed.resumePendingJob(expectedArchive=archive,expectedDestination=dest) is LowSpaceRunResult.Failed)
                        assertArrayEquals(before,access.bytes)
                    }
                }
                repeat(3) { assertArrayEquals(payload(it),File(dest,"dir/file-$it").readBytes()) }
            }
          }
        }
    }
}
