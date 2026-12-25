package com.kerneldroid.karchiver.data.lowspace

import java.io.File
import java.io.IOException
import java.nio.channels.Channels
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MoltStagingTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun existingFileHardLinkAndSymlinkAreNeverTruncated() {
        val dir = tmp.newFolder()
        val victim = tmp.newFile("archive.zip").apply { writeText("keep the original") }
        val regular = File(dir, ".karchiver-regular.kpart").apply { writeText("existing") }
        val hard = File(dir, ".karchiver-hard.kpart")
        val symbolic = File(dir, ".karchiver-symbolic.kpart")
        Files.createLink(hard.toPath(), victim.toPath())
        Files.createSymbolicLink(symbolic.toPath(), victim.toPath())
        for (existing in listOf(regular, hard, symbolic)) {
            val failure = runCatching {
                createMoltStagingFile(dir, existing.name).second.use {
                    Channels.newOutputStream(it).write("unexpected".toByteArray())
                }
            }.exceptionOrNull()
            assertTrue("Expected exclusive create to refuse ${existing.name}", failure is IOException)
            assertEquals("keep the original", victim.readText())
        }
        assertEquals("existing", regular.readText())
        assertTrue(Files.isSymbolicLink(symbolic.toPath()))
        assertTrue(Files.isSameFile(hard.toPath(), victim.toPath()))
    }

    @Test fun replacingTheTemporaryNameDoesNotRedirectWritesFromItsPinnedChannel() {
        val dir = tmp.newFolder()
        val victim = tmp.newFile("selected.zip").apply { writeText("keep the archive") }
        val moved = File(dir, "original.staging")
        val payload = "decoded archive bytes"
        val (file, channel) = createMoltStagingFile(dir)
        channel.use {
            Files.move(file.toPath(), moved.toPath())
            Files.createSymbolicLink(file.toPath(), victim.toPath())
            Channels.newOutputStream(it).write(payload.toByteArray())
            it.force(true)
        }
        assertEquals(payload, moved.readText())
        assertEquals("keep the archive", victim.readText())
        assertTrue(Files.isSymbolicLink(file.toPath()))
    }
}
