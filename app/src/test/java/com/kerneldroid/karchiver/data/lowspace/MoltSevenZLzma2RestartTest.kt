package com.kerneldroid.karchiver.data.lowspace

import java.io.File
import java.io.IOException
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MoltSevenZLzma2RestartTest {
    @get:Rule val tmp = TemporaryFolder()
    private val hashes = listOf(
        "0c0f9ea0370508e50463a76724318054dc1ff3b6de3b6ab4098eb3a616508b67",
        "21a324591a672b9fc09a60200b8d5f2f588920e08cd765ba9398ea123985fa54",
        "3bab20a6ca07805d5f48a26d48f17ece569205fe0a719507b079a3efca8a19d1"
    )
    private fun fixture(aligned: Boolean = true) = requireNotNull(javaClass.getResourceAsStream(
        "/molt/lzma2-${if (aligned) "aligned" else "continuous"}.7z")).use { it.readBytes() }
    private fun source(bytes: ByteArray) = object : RandomAccessSource {
        override val length = bytes.size.toLong()
        override fun close() = Unit
        override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
            bytes.copyInto(buffer, dstOffset, offset.toInt(), offset.toInt()+count)
        }
    }

    private fun outputs(dest: File) {
        assertEquals(3,dest.listFiles()!!.size)
        hashes.forEachIndexed { i, expected ->
            assertEquals(expected,sha256Hex(File(dest,"member$i.bin").readBytes()))
        }
    }

    @Test fun verifiedResetAndWideCarryProfilesProject() {
        assumeTrue("native decoder unavailable",LowSpaceRustBridge.isAvailable())
        val bytes = fixture()
        val layout = LowSpaceSevenZ.parse(source(bytes),LowSpaceLimits())
        val projected = MoltSevenZLzma2Restart.project(source(bytes),layout,LowSpaceLimits()) {}
        assertEquals(3,projected.entries.size)
        assertTrue(projected.entries.all {
            it.substream==0 && it.sevenZ?.lzma2Restart==true && it.sevenZ.restartPackedSha!=null
        })
        assertEquals(layout.entries.first().memberEndOffset-1,projected.entries.last().memberEndOffset)
        assertEquals(sha256Hex(bytes),MoltSevenZBrotliRestart.bindSource(source(bytes),projected) {})
        val terminal = projected.entries.last().memberEndOffset.toInt()
        val altered = bytes.clone().apply { this[terminal] = 3 }
        val failure = assertThrows(LowSpaceException::class.java) {
            MoltSevenZBrotliRestart.bindSource(source(altered),projected) {}
        }
        assertEquals(LowSpaceFailure.SOURCE_CHANGED,failure.failure)
        val other = fixture(false)
        val unaligned = LowSpaceSevenZ.parse(source(other),LowSpaceLimits())
        val widened = MoltSevenZLzma2Restart.project(source(other),unaligned,LowSpaceLimits()) {}
        assertEquals(listOf(4296, 8664, 1), widened.entries.filter { it.substream == 0 }
            .map { it.sevenZ!!.lzma2Replay!!.tail.size })
        assertEquals(sha256Hex(other), MoltSevenZBrotliRestart.bindSource(source(other), widened) {})
    }

    @Test fun pauseAndResumeSolidPrefixWithRealEndMarker() {
        assumeTrue("native decoder unavailable",LowSpaceRustBridge.isAvailable())
        val bytes = fixture()
        val archive = tmp.newFile("molt.7z").apply { writeBytes(bytes) }
        val dest = tmp.newFolder()
        val journal = tmp.newFolder()
        val engine = LowSpaceZipEngine(journal)
        engine.availableSpaceCeiling = 30L shl 20
        var pause = false
        val first = engine.run(archive,dest,false,onProgress = {
            if(it.phase==LowSpacePhase.SHRINKING) pause = true
        },isCancelled = { pause })
        assertTrue(first.toString(),first is LowSpaceRunResult.Paused)
        assertEquals(1,(first as LowSpaceRunResult.Paused).filesDone)
        assertTrue(archive.length()<bytes.size)
        val remainder = archive.readBytes()
        val layout = LowSpaceSevenZ.parse(source(remainder),LowSpaceLimits())
        assertEquals(2,layout.entries.size)
        assertSame(layout.entries.first().sevenZ,layout.entries.last().sevenZ)
        assertEquals(0.toByte(),remainder[layout.entries.first().memberEndOffset.toInt()-1])
        val fresh = LowSpaceZipEngine(journal)
        fresh.availableSpaceCeiling = 30L shl 20
        val job = requireNotNull(fresh.loadPendingJob())
        assertEquals(MoltRecoveryStage.COMMITTED_REMAINDER,job.recoveryStage)
        val done = fresh.resumePendingJob(expectedArchive=archive,expectedDestination=dest,
            expectedGeneration=job.journalGeneration)
        assertTrue(done.toString(),done is LowSpaceRunResult.Completed)
        outputs(dest)
        assertEquals(34L,archive.length())
        assertNull(fresh.loadPendingJob())
    }

    internal class TornAccess(override val archive: File, dest: File, original: ByteArray) : LowSpaceArchiveAccess {
        override val inode=834L
        override val device=(Files.getAttribute(dest.toPath(),"unix:dev") as Number).toLong()
        override val identity="test:$device:$inode"
        var bytes=original.clone()
        var interrupt=true
        var truncates=0
        override val length get()=bytes.size.toLong()
        override fun verifyNamedSource()=true
        override fun close()=Unit
        override fun sync()=Unit
        override fun readFully(offset:Long,buffer:ByteArray,dstOffset:Int,count:Int) {
            bytes.copyInto(buffer,dstOffset,offset.toInt(),offset.toInt()+count)
        }
        override fun writeFully(offset:Long,buffer:ByteArray,srcOffset:Int,count:Int) {
            if (offset==0L && interrupt) {
                interrupt=false
                buffer.copyInto(bytes,0,srcOffset,srcOffset+14)
                throw IOException("simulated torn start header")
            }
            buffer.copyInto(bytes,offset.toInt(),srcOffset,srcOffset+count)
        }
        override fun truncate(newLength:Long) { truncates++; bytes=bytes.copyOf(newLength.toInt()) }
    }

    @Test fun reversibleMarkerAndHeaderTransitionCanRollbackOrReplay() {
        assumeTrue("native decoder unavailable",LowSpaceRustBridge.isAvailable())
        for (rollback in listOf(true,false)) {
            val bytes=fixture()
            val dest=tmp.newFolder()
            val journal=tmp.newFolder()
            val archive=File(tmp.root,"missing/aligned.7z")
            val access=TornAccess(archive,dest,bytes)
            val engine=LowSpaceZipEngine(journal,archiveAccess=access)
            engine.availableSpaceCeiling=30L shl 20
            val failed=engine.run(archive,dest,false)
            assertTrue(failed.toString(),failed is LowSpaceRunResult.Failed)
            assertEquals(0,access.truncates)
            assertEquals(bytes.size.toLong(),access.length)
            val job=checkNotNull(engine.loadPendingJob())
            assertEquals(MoltRecoveryStage.CUT_INTENT,job.recoveryStage)
            assertTrue(job.toString(),job.remainingEntries in 1..2)
            if(rollback) {
                assertEquals(LowSpaceRecoveryResult.RolledBack,engine.rollbackPendingCut(archive,dest,
                    expectedGeneration=job.journalGeneration))
                assertArrayEquals(bytes,access.bytes)
            } else {
                val future=engine.resumePendingJob(expectedArchive=archive,expectedDestination=dest,
                    expectedGeneration=job.journalGeneration)
                assertTrue(future.toString(),future is LowSpaceRunResult.Completed)
                outputs(dest)
                assertEquals(34L,access.length)
            }
        }
    }
}
