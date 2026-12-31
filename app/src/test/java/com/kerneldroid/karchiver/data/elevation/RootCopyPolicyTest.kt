package com.kerneldroid.karchiver.data.elevation

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RootCopyPolicyTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun list(dir: File): List<ElevatedEntry>? = dir.listFiles()?.map { child ->
        val attrs = Files.readAttributes(child.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        ElevatedEntry(child, attrs.isDirectory, attrs.size(), 0L, 0, attrs.isSymbolicLink)
    }

    // Synthetic app-owned fixtures only: no privileged transport or real Android data.
    private suspend fun stage(src: File, dst: File, limit: Long): Boolean {
        if (!Files.isRegularFile(src.toPath(), LinkOption.NOFOLLOW_LINKS) || src.length() > limit) return false
        Files.copy(src.toPath(), dst.toPath())
        return true
    }

    @Test fun completeRemoteTreePreservesNestedAndEmptyFiles() = runBlocking {
        val source = temporary.newFolder("source")
        val nested = File(source, "nested").apply { mkdir() }
        File(nested, "sample").writeBytes(byteArrayOf(0, 1, 2, 3))
        File(source, "empty").createNewFile()
        File(source, "empty-dir").mkdir()
        val staged = File(temporary.root, "staged")
        assertTrue(stageRootCopyTree(source, staged, ::list, ::stage))
        assertArrayEquals(File(nested, "sample").readBytes(), File(staged, "nested/sample").readBytes())
        assertTrue(File(staged, "empty").isFile)
        assertEquals(0L, File(staged, "empty").length())
        assertTrue(File(staged, "empty-dir").isDirectory)
        assertTrue(isOrdinaryRootCopyTree(staged))
    }

    @Test fun symbolicOrUnknownChildrenAreNotSilentlySkipped() = runBlocking {
        val source = temporary.newFolder("source")
        val original = File(source, "original").apply { writeText("original") }
        Files.createSymbolicLink(File(source, "link").toPath(), original.toPath())
        assertFalse(stageRootCopyTree(source, File(temporary.root, "linked"), ::list, ::stage))
        assertFalse(isOrdinaryRootCopyTree(source))
        val unknown = listOf(ElevatedEntry(original, false, original.length(), 0, 0, null))
        assertFalse(stageRootCopyTree(source, File(temporary.root, "unknown"), { unknown }, ::stage))
        assertEquals("original", original.readText())
    }

    @Test fun failedAndChangedListingsCannotPublishCompleteTree() = runBlocking {
        val source = temporary.newFolder("source")
        File(source, "payload").writeText("original")
        var reads = 0
        assertFalse(stageRootCopyTree(source, File(temporary.root, "changed"), {
            if (++reads == 1) list(it) else emptyList()
        }, ::stage))
        assertFalse(stageRootCopyTree(source, File(temporary.root, "limited"), ::list, ::stage, maxEntries = 0))
        assertFalse(stageRootCopyTree(source, File(temporary.root, "failed"), ::list, { _, _, _ -> false }))
        assertEquals("original", File(source, "payload").readText())
    }

    @Test fun everyPrivilegedDestinationChildMustSatisfyScopePolicy() {
        val source = temporary.newFolder("source")
        File(source, "Android/data/pkg").mkdirs()
        File(source, "Android/data/pkg/file").writeText("data")
        val dest = File("/storage/emulated/0")
        assertFalse(rootCopyDestinationTreeAllowed(source, dest) { !it.contains("/Android/data") })
        assertTrue(rootCopyDestinationTreeAllowed(source, dest) { true })
    }

    @Test fun localWritableAncestorRequiresNoRootPublisher() {
        val source = temporary.newFolder("public")
        val dest = File(source, "new/subfolder/output")
        assertTrue(canPublishRootCopyLocally(dest))
        val file = File(source, "file").apply { writeText("not a directory") }
        assertFalse(canPublishRootCopyLocally(File(file, "output")))
    }

    @Test fun rootOnlyPublisherHasStableIdentityAndNeverUsesCopyFallback() {
        val src = File("/data/user/0/test/cache/root-copy-123/payload")
        val dst = File("/data/local/karchiver/output")
        val temp = ".karchiver-root-copy-12345678-1234-1234-1234-123456789abc"
        val command = requireNotNull(rootTrustedPublishCommand(src, dst, temp, 12, 456, 10123, "test"))
        assertTrue(command.contains("12 456 10123"))
        assertTrue(command.contains("stat -c '%u %a'"))
        assertTrue(command.contains("mkdir -m 700"))
        assertTrue(command.contains("cp -RP"))
        assertTrue(command.contains("mv -T"))
        assertFalse(command.contains("chown"))
        assertFalse(command.contains("chmod"))
        assertFalse(command.contains("cat --"))
        assertFalse(command.contains("cp -f"))
        assertFalse(command.contains("rm -rf -- '${dst.path}'"))
        if (File("/bin/sh").canExecute()) {
            // Syntax validation only; do not execute the privileged command.
            assertEquals(0, ProcessBuilder("/bin/sh", "-n", "-c", command).start().waitFor())
        }
        assertNull(rootTrustedPublishCommand(src, dst, "arbitrary", 12, 456, 10123, "test"))
        assertNull(rootTrustedPublishCommand(src, dst, temp, 12, 456, 0, "test"))
        assertNull(rootTrustedPublishCommand(src, dst, temp, 12, 456, 10123, "other"))
        val exclusive = requireNotNull(rootTrustedPublishCommand(src, dst, temp, 12, 456, 10123, "test", false))
        assertTrue(exclusive.contains("mv -n -T"))
        assertTrue(exclusive.contains("[ ! -e"))
        if (File("/bin/sh").canExecute()) {
            assertEquals(0, ProcessBuilder("/bin/sh", "-n", "-c", exclusive).start().waitFor())
        }
    }
}
