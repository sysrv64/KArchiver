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
}
