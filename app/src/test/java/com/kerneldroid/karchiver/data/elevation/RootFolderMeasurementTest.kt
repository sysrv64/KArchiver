package com.kerneldroid.karchiver.data.elevation

import java.io.File
import java.nio.file.Files
import java.util.Base64
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RootFolderMeasurementTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun realBatchCommandReadsDotfilesUnicodeNewlinesAndLinksWithoutFollowing() {
        org.junit.Assume.assumeTrue("Unix host shell required", File("/bin/sh").canExecute())
        val dir = tmp.newFolder("it's measured").canonicalFile
        val name = ".файл\nwith ' spaces"
        File(dir, name).writeBytes(ByteArray(17))
        val sub = File(dir, "sub").apply { mkdir() }
        Files.createSymbolicLink(File(dir, "cycle").toPath(), sub.toPath())
        val command = requireNotNull(rootFolderMeasurementCommand(dir))
        val process = ProcessBuilder("sh", "-c", command).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        assertEquals(0, process.waitFor())
        val entries = requireNotNull(decodeRootFolderMeasurement(dir, output)).associateBy { it.file.name }
        assertEquals(setOf(name, "sub", "cycle"), entries.keys)
        assertEquals(17L, entries.getValue(name).size)
        assertTrue(entries.getValue("sub").isDirectory)
        assertEquals(true, entries.getValue("cycle").symbolicLink)
        assertFalse(entries.getValue("cycle").isDirectory)
    }

    @Test fun refusesTruncationMissingStatAmbiguousNamesAndMalformedTrailer() {
        val dir = tmp.root
        for (bad in listOf("", "./one\u0000\u0000END", "./../x\u0000\u000081a4 1\n\u0000END",
            "./x\u0000\u000081a4 -10\n\u0000END", "./x\u0000\u000081a4 10\n\u0000")) {
            val encoded = Base64.getEncoder().encodeToString(bad.toByteArray())
            assertNull(decodeRootFolderMeasurement(dir, encoded))
        }
        assertEquals(emptyList<ElevatedEntry>(), decodeRootFolderMeasurement(dir, "RU5E"))
        assertNull(rootFolderMeasurementCommand(File("/a/../b")))
    }
}
