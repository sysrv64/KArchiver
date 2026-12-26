package com.kerneldroid.karchiver.data.lowspace

import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Random
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.CRC32
import java.util.zip.GZIPInputStream
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MoltDeflateBoundaryTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun tar(name: String, data: ByteArray): ByteArray {
        val header = ByteArray(512)
        name.toByteArray().copyInto(header)
        fun octal(n: Int, offset: Int, width: Int) {
            n.toString(8).padStart(width - 1, '0').toByteArray().copyInto(header, offset)
        }
        octal(420,100,8); octal(0,108,8); octal(0,116,8); octal(data.size,124,12)
        header.fill(32,148,156)
        header[156] = '0'.code.toByte()
        byteArrayOf(117,115,116,97,114,0,48,48).copyInto(header,257)
        octal(header.sumOf { it.toInt() and 255 },148,7)
        header[155] = 32
        return header + data + ByteArray((512-data.size%512)%512)
    }

    /** Fixed Huffman blocks, deliberately no Z_SYNC_FLUSH and no alignment.
     * Encode literal bytes (no back references) from RFC 1951 canonical codes. */
    private fun gzip(blocks: List<ByteArray>): Pair<ByteArray,List<Long>> {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(31,-117,8,0,0,0,0,0,0,3))
        var word = 0; var used = 0; var bit = 80L
        fun write(value: Int, width: Int) {
            for (i in 0 until width) {
                word = word or (((value ushr i) and 1) shl used)
                used++; bit++
                if (used == 8) { out.write(word); word=0; used=0 }
            }
        }
        fun huffman(symbol: Int) {
            val (code,width) = when(symbol) {
                in 0..143 -> (0x30+symbol) to 8
                in 144..255 -> (0x190+symbol-144) to 9
                in 256..279 -> (symbol-256) to 7
                else -> (0xc0+symbol-280) to 8
            }
            write(Integer.reverse(code) ushr (32-width),width)
        }
        val points = ArrayList<Long>()
        blocks.forEachIndexed { i, block ->
            write(if(i == blocks.lastIndex) 3 else 2,3)
            block.forEach { huffman(it.toInt() and 255) }
            huffman(256)
            if (i != blocks.lastIndex) points += bit
        }
        if (used != 0) out.write(word)
        val raw = blocks.reduce(ByteArray::plus)
        val crc = CRC32().apply { update(raw) }.value
        repeat(8) { i -> out.write(if (i < 4) (crc ushr (i*8)).toInt() else raw.size ushr ((i-4)*8)) }
        return out.toByteArray() to points
    }

    private data class Fixture(val payloads: List<ByteArray>, val tarBlocks: List<ByteArray>,
                               val original: ByteArray, val points: List<Long>)
    private fun fixture(): Fixture {
        val payloads = (0..2).map { i -> ByteArray(96*1024).also { Random(9051L+i).nextBytes(it) } }.toMutableList()
        // Deliberately force both natural boundaries to be inside a byte;
        // the second requires a two-byte stored-block header.
        for (i in 0..1) {
            for (n in 0..7) {
                val b = payloads[i]
                for (j in 0..7) b[j] = if (j < n) 200.toByte() else 1.toByte()
                val t = payloads.mapIndexed { k, value -> tar("member-$k",value) }
                val point = gzip(t+listOf(ByteArray(1024))).second[i]
                if (point % 8 == (if(i == 0) 3L else 7L)) break
            }
        }
        val blocks = payloads.mapIndexed { i,b -> tar("member-$i",b) }
        val (bytes,points) = gzip(blocks+listOf(ByteArray(1024)))
        assertEquals(3L, points[0]%8)
        assertEquals(7L, points[1]%8)
        return Fixture(payloads,blocks,bytes,points)
    }

    @Test fun naturalFixedBoundariesAndTwoByteMarkerShrink() {
        val f = fixture()
        val decoded = f.tarBlocks.reduce(ByteArray::plus)+ByteArray(1024)
        assertArrayEquals(decoded,GZIPInputStream(f.original.inputStream()).use { it.readBytes() })
        val source = object : RandomAccessSource {
            override val length = f.original.size.toLong()
            override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
                f.original.copyInto(buffer,dstOffset,offset.toInt(),offset.toInt()+count)
            }
            override fun close() = Unit
        }
        assertEquals(f.points, MoltDeflateBoundaries.scan(source,10,source.length-8,decoded.size.toLong()) {}.map { it.bit })
        assumeTrue(LowSpaceRustBridge.isAvailable())
        val archive = tmp.newFile("natural.tar.gz").apply { writeBytes(f.original) }
        val dest = tmp.newFolder(); val wal = tmp.newFolder()
        val engine = LowSpaceZipEngine(wal)
        val plan = engine.inspect(archive,dest)
        assertTrue(plan.toString(),plan.eligible)
        assertTrue(plan.toString(),plan.lowSpaceRequiredBytes < plan.normalRequiredBytes)
        val cancel = AtomicBoolean()
        engine.committedOutputObserver = { cancel.set(true) }
        val paused = engine.run(archive,dest,deleteEmptyZip=false,isCancelled=cancel::get)
        assertTrue(paused.toString(),paused is LowSpaceRunResult.Paused)
        assertEquals(setOf("member-2"),dest.list()!!.toSet())
        assertArrayEquals(f.payloads[2],File(dest,"member-2").readBytes())
        assertTrue(archive.length() < f.original.size - 80*1024)
        val remainder = archive.readBytes()
        assertArrayEquals(f.tarBlocks[0]+f.tarBlocks[1]+ByteArray(1024),
            GZIPInputStream(remainder.inputStream()).use { it.readBytes() })
        val marker = remainder.copyOfRange((f.points[1]/8).toInt(),remainder.size)
        assertEquals(MoltGzipProjection.markerSize+1,marker.size)
        assertTrue(MoltGzipProjection.validMarker(marker))
        val result = LowSpaceZipEngine(wal).resumePendingJob()
        assertTrue(result.toString(),result is LowSpaceRunResult.Completed)
        f.payloads.forEachIndexed { i,b -> assertArrayEquals(b,File(dest,"member-$i").readBytes()) }
        assertArrayEquals(MoltFrame.trailer(LowSpaceFormatKind.TAR_GZ),archive.readBytes())
    }

    @Test fun naturalBlockBeforeTarBoundaryCarriesTwentyKiB() {
        assumeTrue(LowSpaceRustBridge.isAvailable())
        val f = fixture()
        val carry = 20 * 1024
        val before = f.tarBlocks[1].size-carry
        val (original,points) = gzip(listOf(f.tarBlocks[0],f.tarBlocks[1].copyOf(before),
            f.tarBlocks[1].copyOfRange(before,f.tarBlocks[1].size)+f.tarBlocks[2]+ByteArray(1024)))
        val archive = tmp.newFile("carry-natural.tar.gz").apply { writeBytes(original) }
        val dest = tmp.newFolder(); val wal = tmp.newFolder()
        val engine = LowSpaceZipEngine(wal)
        val plan = engine.inspect(archive,dest)
        assertTrue(plan.toString(),plan.eligible)
        assertTrue(plan.toString(),plan.lowSpaceRequiredBytes < plan.normalRequiredBytes)
        val cancel=AtomicBoolean()
        engine.committedOutputObserver={cancel.set(true)}
        val halted=engine.run(archive,dest,deleteEmptyZip=false,isCancelled=cancel::get)
        assertTrue(halted.toString(),halted is LowSpaceRunResult.Paused)
        assertEquals(setOf("member-2"),dest.list()!!.toSet())
        val remainder=archive.readBytes()
        val marker=remainder.copyOfRange((points[1]/8).toInt(),remainder.size)
        assertTrue(marker.size in MoltGzipProjection.markerSize+carry..MoltGzipProjection.markerSize+carry+1)
        assertTrue(MoltGzipProjection.validMarker(marker))
        assertArrayEquals(f.tarBlocks[0]+f.tarBlocks[1]+ByteArray(1024),
            GZIPInputStream(remainder.inputStream()).use { it.readBytes() })
        val done=LowSpaceZipEngine(wal).resumePendingJob()
        assertTrue(done.toString(),done is LowSpaceRunResult.Completed)
        f.payloads.forEachIndexed { i,b -> assertArrayEquals(b,File(dest,"member-$i").readBytes()) }
    }

    @Test fun tornNaturalBlockMarkerRollbackAndReplay() {
        assumeTrue(LowSpaceRustBridge.isAvailable())
        assumeTrue(System.getProperty("os.name") == "Linux")
        val f = fixture()
        for (rollback in listOf(true,false)) {
            val dir = tmp.newFolder()
            val archive = File(dir,"natural.tar.gz").apply { writeBytes(f.original) }
            val dest = File(dir,"dest").apply { mkdir() }
            val wal = File(dir,"wal").apply { mkdir() }
            val child = ProcessBuilder(File(System.getProperty("java.home"),"bin/java").path,
                "-Xmx256m","-XX:ActiveProcessorCount=2",
                "-Djava.library.path="+System.getProperty("java.library.path"),
                "-cp",System.getProperty("java.class.path"),MoltGzipRestartCrashChild::class.java.name,
                archive.path,dest.path,wal.path,"torn").redirectErrorStream(true).start()
            if (!child.waitFor(90,TimeUnit.SECONDS)) { child.destroyForcibly(); fail("Child timed out") }
            assertEquals(child.inputStream.bufferedReader().use { it.readText() },73,child.exitValue())
            val engine = LowSpaceZipEngine(wal)
            val pending=checkNotNull(engine.loadPendingJob())
            assertEquals(2,pending.remainingEntries)
            if(rollback) {
                assertEquals(LowSpaceRecoveryResult.RolledBack,
                    engine.rollbackPendingCut(archive,dest,pending.journalGeneration))
                assertArrayEquals(f.original,archive.readBytes())
            }
            val result=if(rollback) engine.run(archive,dest,deleteEmptyZip=false) else engine.resumePendingJob()
            assertTrue(result.toString(),result is LowSpaceRunResult.Completed)
            f.payloads.forEachIndexed { i,b -> assertArrayEquals(b,File(dest,"member-$i").readBytes()) }
        }
    }
}
