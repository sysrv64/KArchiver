package com.kerneldroid.karchiver.data.lowspace

import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MoltCommittedMediaCollectorTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun onlyStillIdenticalExplicitPublicOutputsAreReturnedWithoutWalkingTheirTree() {
        val volume = tmp.newFolder().canonicalFile
        fun file(path: String) = File(volume, path).apply { parentFile!!.mkdirs(); writeText(path) }
        val public = file("Photos/one.jpg")
        val other = file("Photos/other.jpg")
        val changed = file("Photos/changed.jpg")
        val replaced = file("Photos/replaced.jpg")
        val privateData = file("Android/data/app/private.jpg")
        val privateObb = file("Android/obb/app/private.jpg")
        val androidMedia = file("Android/media/app/public.jpg")
        val hidden = file("Photos/.hidden/private.jpg")
        val outside = tmp.newFile("outside.jpg").canonicalFile
        val symlink = File(volume, "linked.jpg")
        Files.createSymbolicLink(symlink.toPath(), outside.toPath())
        val collector = MoltCommittedMediaCollector(listOf(volume, privateData.parentFile!!))
        collector.record(listOf(public, public, changed, replaced, privateData, privateObb, androidMedia, hidden, outside,
            symlink, public.parentFile!!))
        changed.appendText("new data")
        val old = File(replaced.parentFile, "original-replaced")
        val bytes = replaced.readBytes()
        val mtime = Files.getLastModifiedTime(replaced.toPath())
        Files.move(replaced.toPath(), old.toPath())
        replaced.writeBytes(bytes)
        Files.setLastModifiedTime(replaced.toPath(), mtime)
        assertEquals(listOf(public.path, androidMedia.path), collector.pathsForScan())
        assertFalse(other.path in collector.pathsForScan())
        val bounded = MoltCommittedMediaCollector(listOf(volume), limit = 1)
        bounded.record(listOf(public, public, androidMedia))
        assertEquals(listOf(public.path), bounded.pathsForScan())
    }

    @Test fun noMediaAncestorSuppressesCommittedFilesEvenWhenMarkerAppearsAfterCommit() {
        val volume = tmp.newFolder().canonicalFile
        val visible = File(volume, "visible.jpg").apply { writeText("visible") }
        val privateDir = File(volume, "NoScan").apply { mkdir() }
        val nested = File(privateDir, "deep").apply { mkdir() }
        val excluded = File(nested, "photo.jpg").apply { writeText("excluded") }
        val marker = File(privateDir, ".nomedia").apply { createNewFile() }
        val collector = MoltCommittedMediaCollector(listOf(volume))
        collector.record(listOf(visible, excluded))
        assertEquals(listOf(visible.path), collector.pathsForScan())
        assertTrue(marker.delete())
        collector.record(listOf(excluded))
        assertEquals(listOf(visible.path, excluded.path), collector.pathsForScan())
        assertTrue(marker.createNewFile())
        assertEquals(listOf(visible.path), collector.pathsForScan())
        File(volume, ".nomedia").createNewFile()
        assertTrue(collector.pathsForScan().isEmpty())
    }

    @Test fun commitObserverReceivesExactPublishedFilesAfterDurableCutEvenIfItThrows() {
        val source = tmp.newFile("archive.zip").canonicalFile
        ZipOutputStream(source.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("nested/")); zip.closeEntry()
            zip.putNextEntry(ZipEntry("nested/one.jpg")); zip.write(byteArrayOf(1, 2, 3)); zip.closeEntry()
            zip.putNextEntry(ZipEntry("two.txt")); zip.write(byteArrayOf(4, 5)); zip.closeEntry()
        }
        val originalSize = source.length()
        val destination = tmp.newFolder().canonicalFile
        val unrelated = File(destination, "unrelated.txt").apply { writeText("leave alone") }
        val journalDir = tmp.newFolder()
        val engine = LowSpaceZipEngine(journalDir)
        val paths = mutableListOf<File>()
        val stages = mutableListOf<MoltRecoveryStage?>()
        val sizes = mutableListOf<Long>()
        engine.committedOutputObserver = { committed ->
            paths.addAll(committed)
            stages += LowSpaceZipJournal(journalDir).committedRecord()?.job?.recoveryStage
            sizes += source.length()
            throw IllegalStateException("Failure in a best-effort observer")
        }
        val result = engine.run(source, destination, deleteEmptyZip = false)
        assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
        assertEquals(setOf(File(destination, "nested/one.jpg"), File(destination, "two.txt")), paths.toSet())
        assertEquals(2, paths.size)
        assertTrue(stages.isNotEmpty() && stages.all { it == MoltRecoveryStage.COMMITTED_REMAINDER })
        assertTrue(sizes.all { it < originalSize })
        assertArrayEquals(byteArrayOf(1, 2, 3), File(destination, "nested/one.jpg").readBytes())
        assertArrayEquals(byteArrayOf(4, 5), File(destination, "two.txt").readBytes())
        assertEquals("leave alone", unrelated.readText())
    }

    @Test fun preflightFailureDoesNotNotifyAndPauseNotifiesOnlyTheDurablePrefixOfWork() {
        val source = tmp.newFile("batch.zip").canonicalFile
        ZipOutputStream(source.outputStream()).use { zip ->
            repeat(MoltBatchWindow.MAX_FILES + 3) { index ->
                zip.putNextEntry(ZipEntry("file-$index.txt"))
                zip.write("payload-$index".toByteArray()); zip.closeEntry()
            }
        }
        val destination = tmp.newFolder().canonicalFile
        val conflict = File(destination, "file-0.txt").apply { writeText("conflict") }
        val journalDir = tmp.newFolder()
        val engine = LowSpaceZipEngine(journalDir)
        val paths = mutableListOf<File>()
        engine.committedOutputObserver = { paths.addAll(it) }
        val before = source.readBytes()
        val failed = engine.run(source, destination)
        assertTrue(failed.toString(), failed is LowSpaceRunResult.Failed)
        assertTrue(paths.isEmpty())
        assertArrayEquals(before, source.readBytes())
        assertTrue(conflict.delete())
        var pause = false
        val paused = engine.run(source, destination, onProgress = {
            if (it.phase == LowSpacePhase.SHRINKING) pause = true
        }, isCancelled = { pause })
        assertTrue(paused.toString(), paused is LowSpaceRunResult.Paused)
        assertTrue(paths.isNotEmpty() && paths.size < MoltBatchWindow.MAX_FILES + 3)
        assertEquals(destination.listFiles()!!.toSet(), paths.toSet())
        assertTrue(paths.all { it.isFile && !it.name.startsWith(".karchiver-") })
        val saved = checkNotNull(engine.loadPendingJob())
        assertEquals(MoltRecoveryStage.COMMITTED_REMAINDER, saved.recoveryStage)
        val lastCommitted = paths.toSet()
        paths.clear()
        val resumed = engine.resumePendingJob(expectedArchive = source, expectedDestination = destination,
            expectedGeneration = saved.journalGeneration)
        assertTrue(resumed.toString(), resumed is LowSpaceRunResult.Completed)
        assertTrue(paths.containsAll(lastCommitted))
        assertEquals(destination.listFiles()!!.toSet(), paths.toSet())
        assertEquals(paths.toSet().size, paths.size)
    }
}
