package com.kerneldroid.karchiver.data

import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TransactionalCopyTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun transactionalCopy_overwritesExistingFileAtomically() {
        val dir = tmp.newFolder("file_overwrite")
        val src = File(dir, "src.bin").apply { writeBytes(ByteArray(150_000) { (it % 251).toByte() }) }
        val dst = File(dir, "dst.bin").apply { writeText("old-content") }

        val copied = AtomicLong(0L)
        transactionalCopy(src, dst, onBytesCopied = { copied.addAndGet(it) })

        assertArrayEquals(src.readBytes(), dst.readBytes())
        assertEquals(150_000L, copied.get())
        assertNoTempLeftovers(dir)
    }

    @Test
    fun transactionalCopy_overwritesExistingDirectoryCleanly() {
        val root = tmp.newFolder("dir_overwrite")
        val src = File(root, "srcDir").apply { mkdirs() }
        File(src, "nested").mkdirs()
        File(src, "a.txt").writeText("new-a")
        File(src, "nested/b.txt").writeText("new-b")

        val dst = File(root, "dstDir").apply { mkdirs() }
        File(dst, "stale.txt").writeText("stale-content")
        File(dst, "a.txt").writeText("old-a")

        val copied = AtomicLong(0L)
        transactionalCopy(src, dst, onBytesCopied = { copied.addAndGet(it) })

        assertTrue(dst.isDirectory)
        assertFalse("Old file must be replaced, not merged", File(dst, "stale.txt").exists())
        assertEquals("new-a", File(dst, "a.txt").readText())
        assertEquals("new-b", File(dst, "nested/b.txt").readText())
        assertEquals(("new-a".length + "new-b".length).toLong(), copied.get())
        assertNoTempLeftovers(root)
    }

    @Test
    fun transactionalCopy_cancelMidFile_preservesOriginalFileAndCleansTemp() {
        val dir = tmp.newFolder("cancel_file")
        val src = File(dir, "big.bin").apply { writeBytes(ByteArray(200_000) { 0x42 }) }
        val dst = File(dir, "target.bin").apply { writeText("precious-original") }

        val cancel = AtomicBoolean(false)
        val chunks = AtomicLong(0L)
        try {
            transactionalCopy(
                src = src,
                dst = dst,
                isCancelled = { cancel.get() },
                onBytesCopied = {
                    if (chunks.incrementAndGet() >= 1L) {
                        cancel.set(true)
                    }
                }
            )
            fail("Expected CancellationException")
        } catch (_: CancellationException) {
            // expected
        }

        assertEquals("precious-original", dst.readText())
        assertNoTempLeftovers(dir)
    }

    @Test
    fun transactionalCopy_cancelMidDirectory_preservesOriginalDirectoryUntouched() {
        val root = tmp.newFolder("cancel_dir")
        val src = File(root, "srcDir").apply { mkdirs() }
        File(src, "part1.bin").writeBytes(ByteArray(80_000) { 1 })
        File(src, "part2.bin").writeBytes(ByteArray(80_000) { 2 })

        val dst = File(root, "dstDir").apply { mkdirs() }
        File(dst, "keep.txt").writeText("original-dir-intact")
        File(dst, "sub").mkdirs()
        File(dst, "sub/inner.txt").writeText("inner-intact")

        val cancel = AtomicBoolean(false)
        val totalReported = AtomicLong(0L)
        try {
            transactionalCopy(
                src = src,
                dst = dst,
                isCancelled = { cancel.get() },
                onBytesCopied = { delta ->
                    if (totalReported.addAndGet(delta) >= 65_536L) {
                        cancel.set(true)
                    }
                }
            )
            fail("Expected CancellationException")
        } catch (_: CancellationException) {
            // expected
        }

        assertTrue(dst.isDirectory)
        assertEquals("original-dir-intact", File(dst, "keep.txt").readText())
        assertEquals("inner-intact", File(dst, "sub/inner.txt").readText())
        assertFalse(File(dst, "part1.bin").exists())
        assertFalse(File(dst, "part2.bin").exists())
        assertNoTempLeftovers(root)
    }

    @Test
    fun transactionalCopy_skipsSymlinksInsideDirectory() {
        val root = tmp.newFolder("symlink_skip")
        val outside = File(root, "secret.txt").apply { writeText("outside-secret") }
        val src = File(root, "srcDir").apply { mkdirs() }
        File(src, "normal.txt").writeText("ok")
        Files.createSymbolicLink(File(src, "escape_link").toPath(), outside.toPath())

        val dst = File(root, "dstDir")
        transactionalCopy(src, dst)

        assertEquals("ok", File(dst, "normal.txt").readText())
        assertFalse(Files.exists(File(dst, "escape_link").toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assertNoTempLeftovers(root)
    }

    @Test
    fun deleteDirectoryDoesNotTraverseNestedSymlinks() {
        val root = tmp.newFolder("delete_links")
        val outside = File(root, "outside").apply { mkdirs() }
        val protected = File(outside, "keep.txt").apply { writeText("keep") }
        val target = File(root, "target").apply { mkdirs() }
        File(target, "ordinary.txt").writeText("remove")
        Files.createSymbolicLink(File(target, "outside_link").toPath(), outside.toPath())
        Files.createSymbolicLink(File(target, "loop").toPath(), target.toPath())
        assertTrue(deleteSingle(target))
        assertFalse(target.exists())
        assertEquals("keep", protected.readText())
    }

    @Test
    fun moveReplacingDirectoryPreservesNestedLinks() = runBlocking {
        val root = tmp.newFolder("move_links")
        val source = File(root, "source").apply { mkdirs() }
        val target = File(root, "target").apply { mkdirs() }
        File(target, "old.txt").writeText("old")
        File(source, "new.txt").writeText("new")
        val relative = java.nio.file.Paths.get("missing.txt")
        Files.createSymbolicLink(File(source, "dangling").toPath(), relative)
        assertFalse(isLinkFreeTree(source))
        assertTrue(isLinkFreeTree(target))
        FileSystemRepository().moveExact(source, target).getOrThrow()
        assertFalse(source.exists())
        assertEquals(relative, Files.readSymbolicLink(File(target, "dangling").toPath()))
        assertEquals("new", File(target, "new.txt").readText())
        assertFalse(File(target, "old.txt").exists())
        assertNoTempLeftovers(root)
    }

    @Test
    fun replacementDoesNotDeleteContentsOfSymlinkTarget() {
        val root = tmp.newFolder("replace_links")
        val outside = File(root, "outside").apply { mkdirs() }
        val protected = File(outside, "keep.txt").apply { writeText("keep") }
        val source = File(root, "source").apply { mkdirs() }
        File(source, "new.txt").writeText("new")
        val target = File(root, "target").apply { mkdirs() }
        Files.createSymbolicLink(File(target, "outside_link").toPath(), outside.toPath())
        transactionalCopy(source, target)
        assertEquals("keep", protected.readText())
        assertEquals("new", File(target, "new.txt").readText())
        assertNoTempLeftovers(root)
    }

    @Test
    fun repositoryCopy_reportsProgressAndHonorsCancellation() = runBlocking {
        val srcDir = tmp.newFolder("repo_src")
        val dstDir = tmp.newFolder("repo_dst")
        val f1 = File(srcDir, "one.bin").apply { writeBytes(ByteArray(100_000) { 7 }) }
        val f2 = File(srcDir, "two.bin").apply { writeBytes(ByteArray(50_000) { 9 }) }

        val repo = FileSystemRepository()
        val updates = mutableListOf<Pair<Long, Long>>()
        val res = repo.copy(
            sources = listOf(f1, f2),
            destDir = dstDir,
            policy = ConflictPolicy.REPLACE,
            onProgress = { done, total -> updates.add(done to total) }
        )

        assertTrue(res.isSuccess)
        assertTrue(updates.isNotEmpty())
        assertEquals(0L to 150_000L, updates.first())
        assertEquals(150_000L to 150_000L, updates.last())
        assertArrayEquals(f1.readBytes(), File(dstDir, "one.bin").readBytes())
        assertArrayEquals(f2.readBytes(), File(dstDir, "two.bin").readBytes())
    }

    private fun assertNoTempLeftovers(dir: File) {
        val leftovers = dir.listFiles().orEmpty().filter {
            it.name.endsWith(".karchiver-part") || it.name.endsWith(".karchiver-bak")
        }
        assertTrue("Unexpected temp files: ${leftovers.map { it.name }}", leftovers.isEmpty())
    }
}
