package com.kerneldroid.karchiver.data.search

import com.kerneldroid.karchiver.data.FileSystemRepository
import com.kerneldroid.karchiver.data.trash.TRASH_DIR_NAME
import com.kerneldroid.karchiver.data.trash.privateTrashRoot
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeNoException
import org.junit.Test

class SiftTraversalTest {
    @Test fun prunesTrashAndRespectsHiddenSettingBeforeScanning() = runBlocking {
        val root = Files.createTempDirectory("sift-scope").toFile()
        val fallback = privateTrashRoot(File(root, "private"))
        try {
            val public = listOf("visible.txt", "Trash/visible.txt", "trash/visible.txt", "private/trash-notes/visible.txt")
            val hidden = listOf(".dot.txt", "folder/.hidden/visible.txt", ".karchiver-trash-notes/visible.txt")
            val removed = listOf("$TRASH_DIR_NAME/files/old.txt", "private/trash/files/old.txt")
            for (name in public + hidden + removed) {
                File(root, name).apply { parentFile!!.mkdirs(); writeText("unique needle") }
            }
            val sift = DeepSearch(FileSystemRepository()) { fallback }
            suspend fun hits(dir: File, hide: Boolean) =
                sift.run(dir, parseSearchQuery("content:needle"), SearchOptions(hideHidden = hide), null) {}
            assertEquals(public.toSet(), hits(root, true).items.map { it.name }.toSet())
            assertEquals((public + hidden).toSet(), hits(root, false).items.map { it.name }.toSet())
            // A starting point already inside trash cannot bypass the pruning in its parent.
            assertEquals(0, hits(File(root, "$TRASH_DIR_NAME/files"), false).scanned)
            assertEquals(0, hits(fallback, false).scanned)
        } finally { root.deleteRecursively() }
    }

    @Test fun visibleFileAliasesDoNotBypassTrashAndHiddenPolicy() = runBlocking {
        val root = Files.createTempDirectory("sift-alias").toFile()
        try {
            val hidden = File(root, ".hidden/secret.txt")
            val removed = File(root, "$TRASH_DIR_NAME/old.txt")
            listOf(hidden, removed).forEach { it.parentFile!!.mkdirs(); it.writeText("findme") }
            try {
                Files.createSymbolicLink(File(root, "s1.txt").toPath(), hidden.toPath())
                Files.createSymbolicLink(File(root, "s2.txt").toPath(), removed.toPath())
            } catch (e: UnsupportedOperationException) { assumeNoException(e) }
              catch (e: java.nio.file.FileSystemException) { assumeNoException(e) }
            val sift = DeepSearch(FileSystemRepository())
            suspend fun hits(hide: Boolean) =
                sift.run(root, parseSearchQuery("content:findme"), SearchOptions(hideHidden = hide), null) {}
                    .items.map { it.name }.toSet()
            assertEquals(emptySet<String>(), hits(true))
            assertEquals(setOf(".hidden/secret.txt", "s1.txt"), hits(false))
        } finally { root.deleteRecursively() }
    }

    @Test fun excludeElevatedSkipsElevatedBackendAndProtectedPaths() = runBlocking {
        val root = Files.createTempDirectory("sift-elevated").toFile()
        try {
            File(root, "normal.txt").writeText("needle")
            var elevatedCalls = 0
            val fakeElevated = object : com.kerneldroid.karchiver.data.elevation.ElevatedFS {
                override suspend fun listFiles(dir: File): List<File>? {
                    elevatedCalls++
                    return listOf(File(dir, "from-root.txt"))
                }
                override suspend fun deleteRecursively(targets: List<File>) = false
                override suspend fun mkdirs(dir: File) = false
                override suspend fun chmod(path: File, mode: Int) = false
            }
            val sift = DeepSearch(FileSystemRepository())
            val excluded = sift.run(
                root,
                parseSearchQuery("content:needle"),
                SearchOptions(excludeElevated = true),
                fakeElevated
            ) {}
            assertEquals(0, elevatedCalls)
            assertEquals(setOf("normal.txt"), excluded.items.map { it.name }.toSet())
            // Protected Android/data and system roots are pruned before listing when excluded.
            val protectedData = sift.run(
                File("/storage/emulated/0/Android/data/com.example.other"),
                parseSearchQuery("content:needle"),
                SearchOptions(excludeElevated = true),
                fakeElevated
            ) {}
            val systemRoot = sift.run(
                File("/system/etc"),
                parseSearchQuery("content:needle"),
                SearchOptions(excludeElevated = true),
                fakeElevated
            ) {}
            assertEquals(0, elevatedCalls)
            assertEquals(0, protectedData.scanned)
            assertEquals(0, systemRoot.scanned)
        } finally { root.deleteRecursively() }
    }

}
