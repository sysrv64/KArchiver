package com.kerneldroid.karchiver.data.elevation

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

class RootStagePolicyTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun rootStageOutputMustBelongToCurrentUsersPrivateCache() {
        val pkg = "com.kerneldroid.karchiver"
        assertTrue(isPrivateRootStageDirectory("/data/data/$pkg/cache/share", pkg, 10_123))
        assertTrue(isPrivateRootStageDirectory("/data/user/10/$pkg/cache/staging", pkg, 1_010_123))
        assertFalse(isPrivateRootStageDirectory("/data/user/0/$pkg/cache/staging", pkg, 1_010_123))
        assertFalse(isPrivateRootStageDirectory("/data/data/$pkg/cache-other", pkg, 10_123))
        assertFalse(isPrivateRootStageDirectory("/data/data/$pkg/cache/../files", pkg, 10_123))
        assertFalse(isPrivateRootStageDirectory("/storage/emulated/0/Android/data/$pkg/cache", pkg, 10_123))
        assertFalse(isPrivateRootStageDirectory("/data/user/0/$pkg/cache", pkg, 0))
    }

    // Exercise the transport contract on app-owned synthetic files as an
    // ordinary host user. No elevated shell or Android storage is used.
    private fun runLocalStage(source: File, target: File, limit: Long, before: String = ""): Int {
        assumeTrue(File("/bin/sh").canExecute() && File("/proc/self/fd").isDirectory)
        val process = ProcessBuilder("/bin/sh", "-c", before + rootStageCopyCommand(
            source.absolutePath, target.absolutePath, limit
        )).redirectErrorStream(true).start()
        try {
            assertTrue(process.waitFor(5, TimeUnit.SECONDS))
            return process.exitValue()
        } finally {
            process.destroyForcibly()
        }
    }

    @Test
    fun rootStageCopiesOnlyExactBoundedOrdinaryFile() {
        val source = tempFolder.newFile("sample's archive")
        val destination = tempFolder.newFile("private staging")
        val payload = byteArrayOf(0, 1, 2, -1)
        source.writeBytes(payload)
        assertEquals(0, runLocalStage(source, destination, payload.size.toLong()))
        assertArrayEquals(payload, destination.readBytes())
        destination.writeBytes(byteArrayOf())
        assertTrue(runLocalStage(source, destination, 3) != 0)
        assertEquals(0L, destination.length())
        source.writeBytes(byteArrayOf())
        assertEquals(0, runLocalStage(source, destination, 0))
        assertEquals(0L, destination.length())
    }

    @Test
    fun rootStageRefusesUnknownLengthAndSymbolicPath() {
        val source = tempFolder.newFile("ordinary").apply { writeText("fixture") }
        val destination = tempFolder.newFile("staging")
        // Simulate an unsuccessful metadata lookup without invoking a real root shell.
        assertTrue(runLocalStage(source, destination, 100, "stat() { return 1; }; ") != 0)
        assertEquals(0L, destination.length())
        val link = File(tempFolder.root, "symbolic")
        try {
            Files.createSymbolicLink(link.toPath(), source.toPath())
        } catch (_: UnsupportedOperationException) {
            assumeTrue(false)
        }
        assertTrue(runLocalStage(link, destination, 100) != 0)
        assertEquals(0L, destination.length())
    }

}
