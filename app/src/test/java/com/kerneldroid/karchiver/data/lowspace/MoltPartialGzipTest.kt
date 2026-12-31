package com.kerneldroid.karchiver.data.lowspace

import java.io.File
import java.io.RandomAccessFile
import java.util.Random
import java.util.zip.GZIPOutputStream
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MoltPartialGzipTest {
    @get:Rule val tmp = TemporaryFolder()
    @Test fun reverseRangesStayHiddenAndResumeExactFile() {
        assumeTrue(LowSpaceRustBridge.isAvailable())
        assumeTrue(System.getProperty("os.name")=="Linux")
        val archive=tmp.newFile("huge.bin.gz")
        val payloads=(0..2).map { i -> ByteArray(8*1024*1024).also { Random(41L+i).nextBytes(it) } }
        val frameFiles=payloads.mapIndexed { i,data ->
            tmp.newFile("member-$i").apply { GZIPOutputStream(outputStream()).use { it.write(data) } }
        }
        archive.outputStream().use { out -> frameFiles.forEach { it.inputStream().use { input -> input.copyTo(out) } } }
        val sourceSize=archive.length()
        val dest=tmp.newFolder().canonicalFile
        val journal=tmp.newFolder().canonicalFile
        val engine=LowSpaceZipEngine(journal)
        engine.availableSpaceCeiling=26L*1024*1024
        val plan=engine.inspect(archive,dest)
        assertTrue(plan.toString(),plan.eligible && plan.fitsLowSpace && !plan.fitsNormally)
        val paused=engine.run(archive,dest,deleteEmptyZip=false,isCancelled={archive.length()<sourceSize})
        assertTrue(paused.toString(),paused is LowSpaceRunResult.Paused)
        assertFalse(File(dest,"huge.bin").exists())
        val pending=checkNotNull(engine.loadPendingJob())
        assertTrue(pending.partialOutput)
        assertEquals(LowSpaceFormatKind.GZIP, pending.formatKind)
        assertEquals("MLTPART1\n", File(journal, "low-space-zip.state").inputStream().use {
            String(it.readNBytes(9), Charsets.US_ASCII)
        })
        val stage=File(checkNotNull(pending.partialOutputPath))
        assertEquals(payloads.sumOf { it.size }.toLong()+MoltStageLedger.MARKER_BYTES,stage.length())
        assertTrue(archive.length()<sourceSize)
        val old=archive.readBytes()
        RandomAccessFile(stage,"rw").use { raf -> raf.seek(payloads[0].size.toLong()+payloads[1].size); val v=raf.read(); raf.seek(payloads[0].size.toLong()+payloads[1].size); raf.write(v xor 1); raf.fd.sync() }
        val failed=LowSpaceZipEngine(journal).resumePendingJob()
        assertEquals(failed.toString(),LowSpaceFailure.VERIFY_FAILED,(failed as LowSpaceRunResult.Failed).failure)
        assertArrayEquals(old,archive.readBytes()); assertFalse(File(dest,"huge.bin").exists())
        assertTrue(engine.discardPendingJob(archive,pending.journalGeneration) is LowSpaceDiscardResult.Refused)
        assertTrue(engine.quarantinePendingJob() is LowSpaceDiscardResult.Refused)
        RandomAccessFile(stage,"rw").use { raf -> val at=payloads[0].size.toLong()+payloads[1].size; raf.seek(at); val v=raf.read(); raf.seek(at); raf.write(v xor 1); raf.fd.sync() }
        val resumed=LowSpaceZipEngine(journal).apply { availableSpaceCeiling=26L*1024*1024 }.resumePendingJob()
        assertTrue(resumed.toString(),resumed is LowSpaceRunResult.Completed)
        File(dest,"huge.bin").inputStream().use { input ->
            for(data in payloads) assertArrayEquals(data,input.readNBytes(data.size))
            assertEquals(-1,input.read())
        }
        assertArrayEquals(MoltFrame.trailer(LowSpaceFormatKind.GZIP),archive.readBytes())
        assertEquals(listOf("huge.bin"),dest.list()!!.toList())
        assertNull(engine.loadPendingJob())
    }
}

/** Child process exits at actual production WAL and physical cut boundaries. */
object MoltPartialGzipCrashChild {
    @JvmStatic fun main(args:Array<String>) {
        val archive=File(args[0]); val dest=File(args[1]); val wal=File(args[2]); val mode=args[3]
        val firstLength=archive.length()
        val marker=checkNotNull(MoltFrame.trailer(LowSpaceFormatKind.GZIP))
        val engine=LowSpaceZipEngine(wal).apply { availableSpaceCeiling=20L*1024*1024 }
        engine.committedOutputObserver={if(mode=="published") Runtime.getRuntime().halt(73)}
        val result=engine.run(archive,dest,deleteEmptyZip=(mode=="deleted"),onProgress={
            if(mode=="before-cut" && it.phase==LowSpacePhase.SHRINKING) Runtime.getRuntime().halt(73)
        },isCancelled={
            if(mode=="after-cut" && archive.length()<firstLength) Runtime.getRuntime().halt(73)
            if(mode=="deleted" && !archive.exists()) Runtime.getRuntime().halt(73)
            if(mode=="post-rename" && File(dest,"big.bin").exists()) Runtime.getRuntime().halt(73)
            if(mode=="marker" && File(dest,"big.bin").exists() && archive.length()>marker.size) {
                val head=RandomAccessFile(archive,"r").use { f -> ByteArray(marker.size).also { f.readFully(it) } }
                if(head.contentEquals(marker)) Runtime.getRuntime().halt(73)
            }
            false
        })
        error("Expected process halt: $result")
    }
}

class MoltPartialGzipCrashTest {
    @get:Rule val tmp=TemporaryFolder()
    @Test fun crashesAndCorruptPresenceNeverDiscardRetiredRanges() {
        assumeTrue(LowSpaceRustBridge.isAvailable())
        assumeTrue(System.getProperty("os.name")=="Linux")
        val raw=(0..2).map { i -> ByteArray(2*1024*1024).also { Random(71L+i).nextBytes(it) } }
        val original=java.io.ByteArrayOutputStream().apply {
            raw.forEach { data ->
                val frame=java.io.ByteArrayOutputStream().apply { GZIPOutputStream(this).use { it.write(data) } }.toByteArray()
                write(frame)
            }
        }.toByteArray()
        for(mode in listOf("before-cut","after-cut","post-rename","published","marker","deleted")) {
            val dir=tmp.newFolder()
            val archive=File(dir,"big.bin.gz").apply { writeBytes(original) }
            val dest=File(dir,"output").apply { mkdir() }; val wal=File(dir,"wal").apply { mkdir() }
            val child=ProcessBuilder(File(System.getProperty("java.home"),"bin/java").path,
                "-Xmx256m","-XX:ActiveProcessorCount=2","-Djava.library.path="+System.getProperty("java.library.path"),
                "-cp",System.getProperty("java.class.path"),MoltPartialGzipCrashChild::class.java.name,
                archive.path,dest.path,wal.path,mode).redirectErrorStream(true).start()
            if(!child.waitFor(90,java.util.concurrent.TimeUnit.SECONDS)){child.destroyForcibly();fail("Timeout: $mode")}
            val output=child.inputStream.bufferedReader().use { it.readText() }
            assertEquals("$mode: $output",73,child.exitValue())
            val engine=LowSpaceZipEngine(wal).apply { availableSpaceCeiling=20L*1024*1024 }
            val pending=checkNotNull(engine.loadPendingJob())
            assertTrue(pending.partialOutput)
            if(mode=="post-rename") {
                assertEquals(MoltPartialJournal.Phase.PUBLISH, MoltPartialJournal(wal).read().phase)
                assertTrue(File(dest,"big.bin").isFile)
                assertFalse(File(checkNotNull(pending.partialOutputPath)).exists())
                assertTrue(archive.length() > checkNotNull(MoltFrame.trailer(LowSpaceFormatKind.GZIP)).size)
            }
            if(mode=="before-cut") {
                assertArrayEquals(original,archive.readBytes())
                assertEquals(LowSpaceRecoveryResult.RolledBack,engine.rollbackPendingCut(archive,dest,pending.journalGeneration))
            }
            if(mode=="after-cut") {
                assertFalse(File(dest,"big.bin").exists())
                val state = File(wal, "low-space-zip.state")
                val saved = state.readBytes()
                state.writeBytes(byteArrayOf(1, 2, 3))
                assertCorruptPartialQuarantinePreservesBytes(engine, pending, archive, dest, wal, saved)
            }
            val result=engine.resumePendingJob(expectedArchive=archive,expectedDestination=dest)
            assertTrue("$mode: $result",result is LowSpaceRunResult.Completed)
            assertArrayEquals(raw.reduce(ByteArray::plus),File(dest,"big.bin").readBytes())
            if(mode=="deleted") assertFalse(archive.exists())
            else assertArrayEquals(MoltFrame.trailer(LowSpaceFormatKind.GZIP),archive.readBytes())
            assertNull(engine.loadPendingJob())
            assertFalse(File(wal,MoltPartialJournal.PRESENCE).exists())
        }
    }
}


/**
 * The explicit quarantine opt-out was introduced in 5e6b5b6. It must preserve
 * raw private evidence and every source/stage byte, while ordinary operations
 * remain refused before quarantine. Restore the previously saved *fixture*
 * journal to exercise real resume; this is not an application recovery API.
 */
internal fun assertCorruptPartialQuarantinePreservesBytes(
    engine: LowSpaceZipEngine,
    pending: PendingLowSpaceJob,
    archive: File,
    destination: File,
    wal: File,
    validState: ByteArray
) {
    val state = File(wal, "low-space-zip.state")
    val presence = File(wal, MoltPartialJournal.PRESENCE)
    val damagedState = state.readBytes()
    val savedPresence = presence.readBytes()
    val sourceBefore = archive.readBytes()
    val stage = File(checkNotNull(pending.partialOutputPath))
    val stageBefore = stage.readBytes()

    assertTrue(engine.pendingJobStatus() is LowSpacePendingStatus.Unreadable)
    assertTrue(engine.run(archive, destination) is LowSpaceRunResult.Failed)
    assertEquals(LowSpaceDiscardResult.Discarded, engine.quarantinePendingJob())
    assertEquals(LowSpacePendingStatus.None, engine.pendingJobStatus())

    val backup = wal.listFiles()!!.single { it.isDirectory && it.name.startsWith("low-space-quarantine-") }
    assertArrayEquals(damagedState, File(backup, state.name).readBytes())
    assertArrayEquals(savedPresence, File(backup, presence.name).readBytes())
    assertArrayEquals(sourceBefore, archive.readBytes())
    assertArrayEquals(stageBefore, stage.readBytes())
    assertFalse(File(pending.partialTargetPath ?: error("Missing output target")).exists())

    // The fixture knows the valid record; restore those exact private bytes
    // instead of pretending that the damaged backup is automatically resumable.
    state.writeBytes(validState)
    presence.writeBytes(savedPresence)
}
