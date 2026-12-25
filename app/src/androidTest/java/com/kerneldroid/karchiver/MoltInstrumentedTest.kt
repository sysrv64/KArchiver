package com.kerneldroid.karchiver

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kerneldroid.karchiver.data.RustBridge
import com.kerneldroid.karchiver.data.lowspace.LowSpaceFailure
import com.kerneldroid.karchiver.data.lowspace.LowSpaceRunResult
import com.kerneldroid.karchiver.data.lowspace.LowSpaceZipEngine
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files
import java.util.Random

@RunWith(AndroidJUnit4::class)
class MoltInstrumentedTest {
    @Test fun extractsAppCreatedArchivesOnAndroid() {
        assertTrue(RustBridge.isLoaded())
        val context = ApplicationProvider.getApplicationContext<Context>()
        val base = context.createDeviceProtectedStorageContext().cacheDir
        val root = Files.createTempDirectory(base.toPath(), "molt-").toFile()
        val password = "βета 🔑".toCharArray()
        val key = "βета 🔑".toByteArray()
        try {
            val input = File(root, "sample.bin")
            val bytes = ByteArray(96 * 1024).also(Random(36)::nextBytes)
            input.writeBytes(bytes)
            val engine = LowSpaceZipEngine(File(root, "journal"))
            val encrypted = listOf("zip", "rar", "7z")
            val formats = encrypted + listOf("tar", "tar.gz", "tar.bz2", "tar.xz", "tar.zst", "tar.lz4")
            for ((index, ext) in formats.withIndex()) {
                val archive = File(root, "archive.$ext")
                val dest = File(root, "out-$index").apply { mkdir() }
                val paths = arrayOf(input.absolutePath)
                val code = if (ext in encrypted) {
                    RustBridge.compressWithPasswordOptions(5010L + index, paths, archive.absolutePath, 3, key, false)
                } else {
                    RustBridge.compress(5010L + index, paths, archive.absolutePath, 3)
                }
                assertEquals(ext, RustBridge.CODE_OK, code)
                val plan = engine.inspect(archive, dest)
                assertTrue("$ext $plan", plan.eligible)
                assertEquals(ext, ext in encrypted, plan.requiresPassword)
                if (plan.requiresPassword) {
                    val original = archive.readBytes()
                    val failed = engine.run(archive, dest, password = "wrong".toCharArray())
                    assertEquals(ext, LowSpaceFailure.WRONG_PASSWORD, (failed as LowSpaceRunResult.Failed).failure)
                    assertArrayEquals(ext, original, archive.readBytes())
                    assertTrue(ext, dest.listFiles()!!.isEmpty())
                }
                val result = engine.run(archive, dest, password = if (plan.requiresPassword) password else null)
                assertTrue("$ext $result", result is LowSpaceRunResult.Completed)
                assertArrayEquals(ext, bytes, File(dest, input.name).readBytes())
                assertFalse(ext, archive.exists())
            }
        } finally {
            password.fill('\u0000')
            key.fill(0)
            root.deleteRecursively()
        }
    }
    /** The native RAR writer attaches password metadata even to empty directory records. */
    @Test fun extractsEncryptedRarWithNestedDirectoriesOnAndroid() {
        assertTrue(RustBridge.isLoaded())
        val context = ApplicationProvider.getApplicationContext<Context>()
        val base = context.createDeviceProtectedStorageContext().cacheDir
        val root = Files.createTempDirectory(base.toPath(), "molt-rar-tree-").toFile()
        val password = "molt-βeta".toCharArray()
        val key = "molt-βeta".toByteArray()
        try {
            val tree = File(root, "tree").apply { mkdir() }
            val bytes = ByteArray(32_768).also(Random(71)::nextBytes)
            File(tree, "nested/βета.bin").apply { parentFile!!.mkdirs(); writeBytes(bytes) }
            assertTrue(File(tree, "empty-dir").mkdir())
            File(tree, "nested/empty.bin").writeBytes(ByteArray(0))
            val archive = File(root, "tree.rar")
            assertEquals(RustBridge.CODE_OK, RustBridge.compressWithPasswordOptions(
                5510L, arrayOf(tree.absolutePath), archive.absolutePath, 3, key, false
            ))
            val output = File(root, "output").apply { mkdir() }
            val engine = LowSpaceZipEngine(File(root, "journal"))
            val plan = engine.inspect(archive, output)
            assertTrue(plan.toString(), plan.eligible)
            assertTrue(plan.requiresPassword)
            val original = archive.readBytes()
            val wrong = engine.run(archive, output, password = "wrong".toCharArray())
            assertEquals(LowSpaceFailure.WRONG_PASSWORD, (wrong as LowSpaceRunResult.Failed).failure)
            assertArrayEquals(original, archive.readBytes())
            assertTrue(output.listFiles()!!.isEmpty())
            assertTrue(engine.run(archive, output, password = password) is LowSpaceRunResult.Completed)
            assertArrayEquals(bytes, File(output, "tree/nested/βета.bin").readBytes())
            assertTrue(File(output, "tree/empty-dir").isDirectory)
            assertEquals(0L, File(output, "tree/nested/empty.bin").length())
            assertTrue(File(output, "tree/nested/empty.bin").isFile)
            assertFalse(archive.exists())
            assertNull(engine.loadPendingJob())
        } finally {
            password.fill('\u0000')
            key.fill(0)
            root.deleteRecursively()
        }
    }

}
