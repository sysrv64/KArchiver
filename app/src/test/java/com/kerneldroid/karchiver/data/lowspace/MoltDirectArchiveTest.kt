package com.kerneldroid.karchiver.data.lowspace

import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MoltDirectArchiveTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun zip(file: File, contents: String): File {
        ZipOutputStream(file.outputStream()).use { out ->
            out.putNextEntry(ZipEntry("file.txt"))
            out.write(contents.toByteArray())
            out.closeEntry()
        }
        return file
    }

    @Test fun missingNameSymlinkAndDirectoryAreNeverOpenedForWriting() {
        val source = tmp.newFile("real.zip").apply { writeText("keep original") }
        val missing = File(tmp.root, "missing.zip")
        val symlink = File(tmp.root, "alias.zip")
        Files.createSymbolicLink(symlink.toPath(), source.toPath())
        for (file in listOf(missing, symlink, tmp.newFolder("dir.zip"))) {
            val failure = runCatching { openDirectLowSpaceArchive(file.canonicalParentName(), writable = true).close() }
                .exceptionOrNull()
            assertNotNull(file.name, failure)
            assertFalse(missing.exists())
            assertEquals("keep original", source.readText())
        }
    }

    // Canonicalize the parent for the test without resolving the leaf we are checking.
    private fun File.canonicalParentName() = File(checkNotNull(parentFile).canonicalFile, name)

    @Test fun hardLinkedArchiveIsRejectedByBothInspectionAndRun() {
        val source = zip(tmp.newFile("shared.zip"), "do not shrink")
        val alias = File(tmp.root, "shared-alias.zip")
        Files.createLink(alias.toPath(), source.toPath())
        val original = source.readBytes()
        val destination = File(tmp.root, "not-created")
        val engine = LowSpaceZipEngine(tmp.newFolder())
        assertFalse(engine.inspect(source, destination).eligible)
        val refused = engine.run(source, destination)
        assertTrue(refused.toString(), refused is LowSpaceRunResult.Failed)
        assertArrayEquals(original, source.readBytes())
        assertArrayEquals(original, alias.readBytes())
        assertFalse(destination.exists())
        assertEquals(LowSpacePendingStatus.None, engine.pendingJobStatus())
    }

    @Test fun directPlanRefusesReplacementAtSamePath() {
        val source = zip(tmp.newFile("planned.zip"), "original selection")
        val identity = directNamedIdentity(source.canonicalFile).toString()
        val engine = LowSpaceZipEngine(tmp.newFolder(), expectedDirectIdentity = identity)
        val dest = File(tmp.root, "out")
        assertTrue(engine.inspect(source, dest).eligible)
        Files.move(source.toPath(), File(tmp.root, "old.zip").toPath())
        zip(source, "unselected replacement")
        val replacement = source.readBytes()
        val refused = engine.run(source, dest)
        assertEquals(LowSpaceFailure.SOURCE_CHANGED, (refused as LowSpaceRunResult.Failed).failure)
        assertArrayEquals(replacement, source.readBytes())
        assertFalse(dest.exists())
    }

    @Test fun newHardlinkAtShrinkingBoundaryPreventsArchiveWrites() {
        val source = zip(tmp.newFile("link-later.zip"), "unchanged original")
        val alias = File(tmp.root, "late-alias.zip")
        val original = source.readBytes()
        val dest = tmp.newFolder("out")
        val engine = LowSpaceZipEngine(tmp.newFolder())
        val refused = engine.run(source, dest, onProgress = {
            if (it.phase == LowSpacePhase.SHRINKING) Files.createLink(alias.toPath(), source.toPath())
        })
        assertEquals(LowSpaceFailure.SOURCE_CHANGED, (refused as LowSpaceRunResult.Failed).failure)
        assertArrayEquals(original, source.readBytes())
        assertArrayEquals(original, alias.readBytes())
        assertEquals("unchanged original", File(dest, "file.txt").readText())
        assertEquals(LowSpacePendingStatus.None, engine.pendingJobStatus())
    }
}
