package com.kerneldroid.karchiver.data.lowspace

import java.io.File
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

class MoltZipDotPrefixTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun currentDirectoryPrefixesSurviveCutsAndResumeWithUnchangedRetainedNames() {
        val zip = tmp.newFile("assets.zip")
        val dest = tmp.newFolder("output")
        val journal = tmp.newFolder("journal")
        val count = MoltBatchWindow.MAX_FILES + 8
        val names = (0 until count).map { "././textures/asset-$it.bin" }
        ZipOutputStream(zip.outputStream().buffered()).use { out ->
            for (dirname in listOf("./", "./textures/")) {
                out.putNextEntry(ZipEntry(dirname))
                out.closeEntry()
            }
            names.forEachIndexed { i, name ->
                out.putNextEntry(ZipEntry(name))
                out.write("asset-$i".toByteArray())
                out.closeEntry()
            }
        }
        val engine = LowSpaceZipEngine(journal)
        assertTrue(engine.inspect(zip, dest).eligible)
        var pause = false
        val result = engine.run(zip, dest, false, onProgress = {
            if (it.phase == LowSpacePhase.SHRINKING) pause = true
        }, isCancelled = { pause })
        assertTrue(result.toString(), result is LowSpaceRunResult.Paused)
        val done = (result as LowSpaceRunResult.Paused).filesDone
        assertTrue(done in 1 until count)
        ZipFile(zip).use { retained ->
            assertEquals(listOf("./", "./textures/") + names.take(count - done),
                retained.entries().asSequence().map { it.name }.toList())
        }
        val final = LowSpaceZipEngine(journal).resumePendingJob(expectedArchive = zip, expectedDestination = dest)
        assertTrue(final.toString(), final is LowSpaceRunResult.Completed)
        assertEquals(count, (final as LowSpaceRunResult.Completed).filesExtracted)
        names.forEachIndexed { i, _ -> assertEquals("asset-$i", File(dest, "textures/asset-$i.bin").readText()) }
        ZipFile(zip).use { assertEquals(0, it.size()) }
    }

    @Test fun normalizedOutputPathsStillUseTheSameGuardsBeforeAnyWrite() {
        for ((names, expected) in listOf(
            listOf("./textures/icon", "textures/icon") to LowSpaceFailure.DUPLICATE_PATH,
            listOf("./textures", "./textures/icon") to LowSpaceFailure.DUPLICATE_PATH,
            listOf("./../outside") to LowSpaceFailure.UNSAFE_PATH,
            listOf(".//absolute") to LowSpaceFailure.UNSAFE_PATH,
            listOf("./C:/drive") to LowSpaceFailure.UNSAFE_PATH,
            listOf("./CON.txt") to LowSpaceFailure.UNSAFE_PATH,
            listOf(".") to LowSpaceFailure.UNSAFE_PATH
        )) {
            val zip = tmp.newFile()
            val dest = tmp.newFolder()
            ZipOutputStream(zip.outputStream()).use { out ->
                names.forEach {
                    out.putNextEntry(ZipEntry(it))
                    out.write(1)
                    out.closeEntry()
                }
            }
            val bytes = zip.readBytes()
            val engine = LowSpaceZipEngine(tmp.newFolder())
            assertFalse(engine.inspect(zip, dest).eligible)
            val rejected = engine.run(zip, dest, false)
            assertEquals(expected, (rejected as LowSpaceRunResult.Failed).failure)
            assertArrayEquals(bytes, zip.readBytes())
            assertTrue(dest.listFiles()!!.isEmpty())
        }
    }
}
