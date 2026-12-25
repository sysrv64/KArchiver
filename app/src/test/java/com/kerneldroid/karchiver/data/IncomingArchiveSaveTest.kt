package com.kerneldroid.karchiver.data

import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class IncomingArchiveSaveTest {
    @get:Rule val temp = TemporaryFolder()
    private val volume by lazy { temp.newFolder("storage") }
    private val cache by lazy { temp.newFolder("incoming") }
    private val archive by lazy {
        File(cache, "open-123/пример.zip").apply {
            check(parentFile!!.mkdir())
            ZipOutputStream(outputStream()).use {
                it.putNextEntry(ZipEntry("test.bin"))
                it.write(ByteArray(180000).also { bytes -> java.util.Random(7).nextBytes(bytes) })
                it.closeEntry()
            }
        }
    }

    private fun prepare(file: File = archive, dest: File = volume) =
        prepareIncomingSave(file, dest, cache, listOf(volume))

    private fun transfer(save: IncomingArchiveSave, cancelled: () -> Boolean = { false }) {
        val plan = buildCopyPlan(listOf(save.source), save.existingNames, save.policy, save.directory)
        assertFalse(plan.single().replaceExisting)
        nativeCopy(validateCopyPlan(plan, save.directory), save.directory, cancelled)
    }

    @Test fun disabledByDefault() {
        assertFalse(AppSettings().saveIncomingArchives)
    }

    @Test fun cachedZipIsCopiedByteForByteAndSourceRemains() {
        val data = archive.readBytes()
        val save = prepare()
        transfer(save)
        assertEquals(archive.name, save.output.name)
        assertArrayEquals(data, save.output.readBytes())
        assertArrayEquals(data, archive.readBytes())
    }

    @Test fun sameFolderKeepsBothAndSkipsTakenSuffixes() {
        val original = archive.copyTo(File(volume, archive.name))
        val existing = File(volume, "пример (1).zip").apply { writeText("existing") }
        val save = prepare(original)
        transfer(save)
        assertEquals("пример (2).zip", save.output.name)
        assertEquals("existing", existing.readText())
        assertArrayEquals(original.readBytes(), save.output.readBytes())
    }

    @Test fun lateCollisionDoesNotReplaceDestination() {
        val save = prepare()
        save.output.writeText("other")
        assertTrue(runCatching { transfer(save) }.isFailure)
        assertEquals("other", save.output.readText())
    }

    @Test fun privateFilesSymlinksAndUnapprovedDestinationsAreRejected() {
        val secret = temp.newFile("private.zip")
        val link = File(volume, "link.zip")
        Files.createSymbolicLink(link.toPath(), secret.toPath())
        assertTrue(runCatching { prepare(link) }.isFailure)
        assertTrue(runCatching { prepare(secret) }.isFailure)
        assertTrue(runCatching { prepare(dest = cache) }.isFailure)
        assertTrue(runCatching { prepare(dest = temp.newFolder("storage-other")) }.isFailure)
        assertTrue(runCatching { prepare(volume) }.isFailure)
    }

    @Test fun cancellationCleansPartialFile() {
        val save = prepare()
        var checks = 0
        assertTrue(runCatching { transfer(save) { ++checks > 6 } }.isFailure)
        assertTrue(archive.isFile)
        assertTrue(volume.list()!!.isEmpty())
    }
}
