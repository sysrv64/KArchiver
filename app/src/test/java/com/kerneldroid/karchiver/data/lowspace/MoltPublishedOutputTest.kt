package com.kerneldroid.karchiver.data.lowspace

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermission
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MoltPublishedOutputTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun ctimeOnlyChange(file: File) {
        // Model the observed Android first-read ctime settlement on a real
        // Unix filesystem, without changing the file's inode, mtime or bytes.
        val permissions = Files.getPosixFilePermissions(file.toPath())
        Thread.sleep(10)
        val toggled = permissions.toMutableSet().apply {
            if (!remove(PosixFilePermission.OWNER_EXECUTE)) add(PosixFilePermission.OWNER_EXECUTE)
        }
        Files.setPosixFilePermissions(file.toPath(), toggled)
        Files.setPosixFilePermissions(file.toPath(), permissions)
    }

    @Test fun ctimeMaySettleBeforeHashButNotAfterTheFenceWasCaptured() {
        val content = byteArrayOf(9, 8, 7, 6)
        val file = tmp.newFile("published").canonicalFile.apply { writeBytes(content) }
        val old = MoltPublishedOutput.read(file, false)
        val settled = MoltPublishedOutput.beforeHash(file, false, settleFirstRead = true) { ctimeOnlyChange(file) }
        assertNotEquals(old, settled)
        assertEquals(settled, MoltPublishedOutput.read(file, false))
        assertArrayEquals(content, file.readBytes())
        ctimeOnlyChange(file)
        assertNotEquals(settled, MoltPublishedOutput.read(file, false))
    }

    @Test fun firstReadCannotSettleReplacementInodeOrDifferentSizeOrMtime() {
        val file = tmp.newFile("published").canonicalFile.apply { writeText("first") }
        fun rejected(change: () -> Unit) {
            val error = assertThrows(LowSpaceException::class.java) {
                MoltPublishedOutput.beforeHash(file, false, settleFirstRead = true, afterFirstReadForTest = change)
            }
            assertEquals(LowSpaceFailure.VERIFY_FAILED, error.failure)
        }
        rejected { file.appendText(" larger") }
        rejected { Files.setLastModifiedTime(file.toPath(), FileTime.fromMillis(file.lastModified() - 10_000L)) }
        rejected {
            val previous = File(file.parentFile, "old-output")
            val bytes = file.readBytes()
            val time = Files.getLastModifiedTime(file.toPath())
            Files.move(file.toPath(), previous.toPath())
            file.writeBytes(bytes)
            Files.setLastModifiedTime(file.toPath(), time)
        }
    }

    @Test fun directoriesAndNonAndroidReadsKeepTheirOriginalFence() {
        val folder = tmp.newFolder().canonicalFile
        val file = tmp.newFile("file").canonicalFile.apply { writeText("bytes") }
        assertEquals(MoltPublishedOutput.read(folder, true),
            MoltPublishedOutput.beforeHash(folder, true, settleFirstRead = true) { error("Do not read a directory as a file") })
        assertEquals(MoltPublishedOutput.read(file, false),
            MoltPublishedOutput.beforeHash(file, false, settleFirstRead = false) { error("Do not add work to other platforms") })
    }
}
