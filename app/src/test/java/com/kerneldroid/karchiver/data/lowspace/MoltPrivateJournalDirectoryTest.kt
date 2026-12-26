package com.kerneldroid.karchiver.data.lowspace

import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MoltPrivateJournalDirectoryTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun platformAncestorAliasCanStageAndResumeTheSamePrivateJob() {
        val data = tmp.newFolder("data").canonicalFile
        val realParent = File(data, "data").apply { check(mkdir()) }
        val realApp = File(realParent, "pkg").apply { check(mkdir()) }
        val realJournal = File(realApp, "no_backup").apply { check(mkdir()) }
        val users = File(data, "user").apply { check(mkdir()) }
        Files.createSymbolicLink(File(users, "0").toPath(), realParent.toPath())
        val app = File(users, "0/pkg")
        val reported = File(app, "no_backup")
        val zip = tmp.newFile("game.zip")
        val dest = tmp.newFolder("output")
        val contents = (0 until 31).associate { "part-$it.bin" to "asset-$it".toByteArray() }
        ZipOutputStream(zip.outputStream().buffered()).use { out ->
            contents.forEach { (name, bytes) ->
                out.putNextEntry(ZipEntry(name))
                out.write(bytes)
                out.closeEntry()
            }
        }
        val original = zip.readBytes()
        var progress: LowSpaceProgress? = null
        // Raw user-supplied directory aliases are not granted the framework exception.
        val raw = LowSpaceZipEngine(reported)
        assertTrue(raw.inspect(zip, dest).eligible)
        val refused = raw.run(zip, dest, false, onProgress = { progress = it })
        assertTrue(refused.toString(), refused is LowSpaceRunResult.Failed)
        assertEquals(LowSpacePhase.FAILED, progress?.phase)
        assertEquals(31, progress?.filesTotal)
        assertEquals(0, progress?.filesDone)
        assertEquals(0L, progress?.reclaimedBytes)
        assertArrayEquals(original, zip.readBytes())
        assertTrue(dest.listFiles()!!.isEmpty())

        val anchor = resolveMoltPrivateJournalDirectory(app, reported)
        assertEquals(realJournal, anchor)
        class Crash : Error()
        try {
            LowSpaceZipEngine(anchor).run(zip, dest, false, onProgress = {
                if (it.phase == LowSpacePhase.CLEANING) throw Crash()
            })
            throw AssertionError("did not reach durable committed-remainder checkpoint")
        } catch (_: Crash) { }
        // No migration. Either spelling sees the very same existing WAL.
        val pending = LowSpaceZipEngine(reported).pendingJobStatus()
        assertTrue(pending.toString(), pending is LowSpacePendingStatus.Pending)
        val result = LowSpaceZipEngine(realJournal).resumePendingJob(
            expectedArchive = zip, expectedDestination = dest,
            expectedGeneration = (pending as LowSpacePendingStatus.Pending).job.journalGeneration
        )
        assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
        assertEquals(31, (result as LowSpaceRunResult.Completed).filesExtracted)
        contents.forEach { (name, bytes) -> assertArrayEquals(bytes, File(dest, name).readBytes()) }
        ZipFile(zip).use { assertEquals(0, it.size()) }
        assertEquals(LowSpacePendingStatus.None, LowSpaceZipEngine(anchor).pendingJobStatus())
    }

    @Test fun neverAdoptLinksAtOrInsideTheApplicationDirectory() {
        val parent = tmp.newFolder("real").canonicalFile
        val app = File(parent, "pkg").apply { check(mkdir()) }
        val user = File(tmp.root, "framework-alias")
        Files.createSymbolicLink(user.toPath(), parent.toPath())
        val aliasApp = File(user, "pkg")
        val reported = File(aliasApp, "no_backup")
        val other = tmp.newFolder("elsewhere").canonicalFile
        Files.createSymbolicLink(File(app, "no_backup").toPath(), other.toPath())
        assertEquals(reported, resolveMoltPrivateJournalDirectory(aliasApp, reported))
        assertEquals(other, resolveMoltPrivateJournalDirectory(aliasApp, other))
        Files.createSymbolicLink(File(parent, "package-link").toPath(), app.toPath())
        val linkedApp = File(user, "package-link")
        val linkedJournal = File(linkedApp, "no_backup")
        assertEquals(linkedJournal, resolveMoltPrivateJournalDirectory(linkedApp, linkedJournal))
        assertFalse(File(other, MoltStageLedger.DIRECTORY).exists())
    }
}
