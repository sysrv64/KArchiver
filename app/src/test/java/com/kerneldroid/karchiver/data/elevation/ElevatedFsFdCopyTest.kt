package com.kerneldroid.karchiver.data.elevation

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ElevatedFsFdCopyTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /**
     * Fake ElevatedFS backed by a separate root directory on disk, simulating a privileged
     * remote filesystem accessed via listDetailed/stat/mkdirs + FD stream hooks.
     */
    private class TempDirBackedElevatedFS(private val remoteRoot: File) : ElevatedFS {
        val createdDirs = mutableListOf<String>()

        private fun mapPath(virtualPath: String): File {
            val rel = virtualPath.trimStart('/')
            return File(remoteRoot, rel)
        }

        override suspend fun listFiles(dir: File): List<File>? = listDetailed(dir)?.map { it.file }

        override suspend fun listDetailed(dir: File): List<ElevatedEntry>? {
            val real = mapPath(dir.absolutePath)
            if (!real.isDirectory) return null
            return real.listFiles()?.map { child ->
                ElevatedEntry(
                    file = File(dir, child.name),
                    isDirectory = child.isDirectory,
                    size = if (child.isDirectory) 0L else child.length(),
                    modified = child.lastModified(),
                    mode = 0
                )
            }
        }

        override suspend fun stat(path: String): ElevatedEntry? {
            val real = mapPath(path)
            if (!real.exists()) return null
            return ElevatedEntry(
                file = File(path),
                isDirectory = real.isDirectory,
                size = if (real.isDirectory) 0L else real.length(),
                modified = real.lastModified(),
                mode = 0
            )
        }

        override suspend fun deleteRecursively(targets: List<File>): Boolean = false

        override suspend fun mkdirs(dir: File): Boolean {
            createdDirs.add(dir.absolutePath)
            val real = mapPath(dir.absolutePath)
            return real.isDirectory || real.mkdirs() || real.isDirectory
        }

        override suspend fun chmod(path: File, mode: Int): Boolean = false

        fun openRead(virtualPath: String): FileInputStream? {
            val real = mapPath(virtualPath)
            return if (real.isFile) FileInputStream(real) else null
        }

        fun openWrite(virtualPath: String): FileOutputStream? {
            val real = mapPath(virtualPath)
            real.parentFile?.mkdirs()
            return FileOutputStream(real)
        }

        fun realFile(virtualPath: String): File = mapPath(virtualPath)
    }

    @Test
    fun copyRemoteToLocal_streamsSingleLargeFileAndNestedDirectory() = runBlocking {
        val remoteBacking = tmp.newFolder("remote_backing")
        val fs = TempDirBackedElevatedFS(remoteBacking)

        // Populate remote single file (> 64 KiB to test multi-chunk streaming)
        val remoteFilePath = "/storage/emulated/0/Android/data/com.other.app/files/big.bin"
        val bigPayload = ByteArray(150_000) { (it % 251).toByte() }
        fs.realFile(remoteFilePath).apply {
            parentFile?.mkdirs()
            writeBytes(bigPayload)
        }

        val localSingleDst = File(tmp.newFolder("app_cache"), "big.bin")
        val okSingle = fs.copyRemoteToLocal(
            src = File(remoteFilePath),
            dst = localSingleDst,
            openRead = { fs.openRead(it) }
        )
        assertTrue(okSingle)
        assertArrayEquals(bigPayload, localSingleDst.readBytes())

        // Populate remote nested directory
        val remoteDirPath = "/storage/emulated/0/Android/data/com.other.app/files/bundle"
        fs.realFile("$remoteDirPath/top.txt").apply {
            parentFile?.mkdirs()
            writeText("top-level")
        }
        fs.realFile("$remoteDirPath/sub/deep/leaf.txt").apply {
            parentFile?.mkdirs()
            writeText("deep-leaf")
        }

        val localDirDst = File(tmp.newFolder("app_cache_dir"), "bundle")
        val okDir = fs.copyRemoteToLocal(
            src = File(remoteDirPath),
            dst = localDirDst,
            openRead = { fs.openRead(it) }
        )
        assertTrue(okDir)
        assertEquals("top-level", File(localDirDst, "top.txt").readText())
        assertEquals("deep-leaf", File(localDirDst, "sub/deep/leaf.txt").readText())
    }

    @Test
    fun copyLocalToRemote_streamsSingleFileNestedDirsAndSkipsSymlinks() = runBlocking {
        val remoteBacking = tmp.newFolder("remote_out")
        val fs = TempDirBackedElevatedFS(remoteBacking)

        val localSrcDir = tmp.newFolder("local_stage")
        val singleFile = File(localSrcDir, "archive.zip").apply {
            writeBytes(ByteArray(130_000) { ((it * 7) % 256).toByte() })
        }
        val remoteSingleDst = File("/storage/emulated/0/Android/data/com.other.app/files/archive.zip")
        val okSingle = fs.copyLocalToRemote(
            src = singleFile,
            dst = remoteSingleDst,
            openWrite = { fs.openWrite(it) }
        )
        assertTrue(okSingle)
        assertArrayEquals(singleFile.readBytes(), fs.realFile(remoteSingleDst.absolutePath).readBytes())

        // Nested local tree with a symlink inside
        val tree = File(localSrcDir, "extracted").apply { mkdirs() }
        val nested = File(tree, "a/b").apply { mkdirs() }
        val realTxt = File(tree, "readme.txt").apply { writeText("hello") }
        File(nested, "data.bin").apply { writeBytes(byteArrayOf(9, 8, 7, 6)) }
        val sym = File(tree, "link.txt")
        Files.createSymbolicLink(sym.toPath(), realTxt.toPath())

        val remoteTreeDst = File("/storage/emulated/0/Android/data/com.other.app/files/extracted")
        val okTree = fs.copyLocalToRemote(
            src = tree,
            dst = remoteTreeDst,
            openWrite = { fs.openWrite(it) }
        )
        assertTrue(okTree)
        assertEquals("hello", fs.realFile("${remoteTreeDst.absolutePath}/readme.txt").readText())
        assertArrayEquals(
            byteArrayOf(9, 8, 7, 6),
            fs.realFile("${remoteTreeDst.absolutePath}/a/b/data.bin").readBytes()
        )
        assertFalse(
            "Nested symlinks must be skipped during local->remote FD copy",
            fs.realFile("${remoteTreeDst.absolutePath}/link.txt").exists()
        )

        // Root symlink itself must fail
        val okRootLink = fs.copyLocalToRemote(
            src = sym,
            dst = File("/storage/emulated/0/Android/data/com.other.app/files/root_link.txt"),
            openWrite = { fs.openWrite(it) }
        )
        assertFalse(okRootLink)
    }

    @Test
    fun copyWithFdFallback_routesOwnAppDataToFdAndRemoteToRemoteToDirectCopy() = runBlocking {
        val pkg = "com.kerneldroid.karchiver"
        val remoteBacking = tmp.newFolder("routing_remote")
        val fs = TempDirBackedElevatedFS(remoteBacking)

        var directCopyCalls = 0
        val okDirect = fs.copyWithFdFallback(
            src = File("/storage/emulated/0/Android/data/com.other.app/a.txt"),
            dst = File("/storage/emulated/0/Download/a.txt"),
            packageName = pkg,
            openRead = { error("Should not stream for non-app-data paths") },
            openWrite = { error("Should not stream for non-app-data paths") },
            directCopy = { _, _ ->
                directCopyCalls++
                true
            }
        )
        assertTrue(okDirect)
        assertEquals(1, directCopyCalls)

        // Own app data as src should NOT invoke directCopy
        val okSrcOwn = fs.copyWithFdFallback(
            src = File("/data/user/0/$pkg/cache/nonexistent.bin"),
            dst = File("/storage/emulated/0/Android/data/com.other.app/out.bin"),
            packageName = pkg,
            openRead = { error("Should not call openRead when src is in own app data") },
            openWrite = { fs.openWrite(it) },
            directCopy = { _, _ ->
                directCopyCalls++
                true
            }
        )
        assertFalse("Missing local file should fail via FD path, not call directCopy", okSrcOwn)
        assertEquals(1, directCopyCalls)

        // Own app data as dst should NOT invoke directCopy
        val okDstOwn = fs.copyWithFdFallback(
            src = File("/storage/emulated/0/Android/data/com.other.app/missing.bin"),
            dst = File("/data/user/0/$pkg/cache/stage.bin"),
            packageName = pkg,
            openRead = { null },
            openWrite = { error("Should not call openWrite when dst is in own app data") },
            directCopy = { _, _ ->
                directCopyCalls++
                true
            }
        )
        assertFalse("Missing remote file should fail via FD path, not call directCopy", okDstOwn)
        assertEquals(1, directCopyCalls)
    }
}
