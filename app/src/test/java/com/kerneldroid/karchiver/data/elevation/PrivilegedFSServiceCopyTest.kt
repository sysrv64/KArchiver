package com.kerneldroid.karchiver.data.elevation

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PrivilegedFSServiceCopyTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun copyPathTransactional_replacesDirectoryWithFileCleanly() {
        val parent = tmp.newFolder("file_over_dir")
        val srcFile = File(parent, "src.txt").apply { writeText("new-file-content") }
        val dstDir = File(parent, "target").apply {
            mkdirs()
            File(this, "old.txt").writeText("old-dir-content")
        }

        assertTrue(copyPathTransactional(srcFile, dstDir))
        assertTrue(dstDir.isFile)
        assertEquals("new-file-content", dstDir.readText())
        assertNoTempLeftovers(parent)
    }

    @Test
    fun copyPathTransactional_replacesFileWithDirectoryCleanly() {
        val parent = tmp.newFolder("dir_over_file")
        val srcDir = File(parent, "src_dir").apply {
            mkdirs()
            File(this, "nested").mkdirs()
            File(this, "nested/item.txt").writeText("inside-dir")
        }
        val dstFile = File(parent, "target").apply { writeText("old-single-file") }

        assertTrue(copyPathTransactional(srcDir, dstFile))
        assertTrue(dstFile.isDirectory)
        assertEquals("inside-dir", File(dstFile, "nested/item.txt").readText())
        assertNoTempLeftovers(parent)
    }

    @Test
    fun copyPathTransactional_replacesSymlinkWithoutModifyingTarget() {
        val parent = tmp.newFolder("sym_replace")
        val secretTarget = File(parent, "secret.txt").apply { writeText("DO-NOT-TOUCH") }
        val srcFile = File(parent, "payload.txt").apply { writeText("replacement") }
        val dstLink = File(parent, "dst_link")
        Files.createSymbolicLink(dstLink.toPath(), secretTarget.toPath())

        assertTrue(copyPathTransactional(srcFile, dstLink))
        assertFalse(
            "Destination must now be a regular file, not a symlink",
            Files.isSymbolicLink(dstLink.toPath())
        )
        assertEquals("replacement", dstLink.readText())
        assertEquals("Symlink target must remain untouched", "DO-NOT-TOUCH", secretTarget.readText())
        assertNoTempLeftovers(parent)
    }

    @Test
    fun copyRecursivelySafe_refusesToWriteThroughSymlinkDst() {
        val parent = tmp.newFolder("sym_direct_refuse")
        val secretTarget = File(parent, "secret.txt").apply { writeText("UNMODIFIED") }
        val srcFile = File(parent, "src.txt").apply { writeText("overwrite-attempt") }
        val dstLink = File(parent, "dst_link")
        Files.createSymbolicLink(dstLink.toPath(), secretTarget.toPath())

        assertFalse(copyRecursivelySafe(srcFile, dstLink))
        assertTrue(Files.isSymbolicLink(dstLink.toPath()))
        assertEquals("UNMODIFIED", secretTarget.readText())
    }

    @Test
    fun copyPathTransactional_rejectsRootSymlinkSrcAndPreservesNestedSymlinks() {
        val parent = tmp.newFolder("sym_src")
        val realFile = File(parent, "real.txt").apply { writeText("real") }
        val rootLink = File(parent, "root_link")
        Files.createSymbolicLink(rootLink.toPath(), realFile.toPath())

        val dstFromLink = File(parent, "dst_from_link")
        assertFalse(copyPathTransactional(rootLink, dstFromLink))
        assertFalse(Files.exists(dstFromLink.toPath(), LinkOption.NOFOLLOW_LINKS))

        val srcDir = File(parent, "dir_with_link").apply {
            mkdirs()
            File(this, "ok.txt").writeText("ok")
        }
        Files.createSymbolicLink(File(srcDir, "nested_link").toPath(), realFile.toPath())
        val dstDir = File(parent, "dst_dir")
        assertTrue(copyPathTransactional(srcDir, dstDir))
        assertEquals("ok", File(dstDir, "ok.txt").readText())
        val copiedLink = File(dstDir, "nested_link").toPath()
        assertTrue(Files.isSymbolicLink(copiedLink))
        assertEquals(realFile.toPath(), Files.readSymbolicLink(copiedLink))
        assertNoTempLeftovers(parent)
    }

    private fun assertNoTempLeftovers(dir: File) {
        val leftovers = dir.listFiles().orEmpty().filter {
            it.name.contains(".karchiver-pfs-part") || it.name.contains(".karchiver-pfs-bak")
        }
        assertTrue("Unexpected temp leftovers: $leftovers", leftovers.isEmpty())
    }
}
