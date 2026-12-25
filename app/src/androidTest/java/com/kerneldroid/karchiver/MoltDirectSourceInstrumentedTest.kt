package com.kerneldroid.karchiver

import android.content.Context
import android.system.Os
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kerneldroid.karchiver.data.lowspace.openDirectLowSpaceArchive
import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MoltDirectSourceInstrumentedTest {
    @Test fun directDescriptorIsPinnedAndCannotCreateOrFollowAReplacement() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "molt-direct-").toFile().canonicalFile
        try {
            val file = File(root, "selected.zip").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
            val missing = File(root, "absent.zip")
            assertTrue(runCatching { openDirectLowSpaceArchive(missing, true).close() }.isFailure)
            assertFalse(missing.exists())

            val moved = File(root, "moved.zip")
            openDirectLowSpaceArchive(file, true).use { access ->
                assertTrue(access.verifyNamedSource())
                assertTrue(file.renameTo(moved))
                file.writeBytes(byteArrayOf(5, 6, 7, 8))
                assertFalse(access.verifyNamedSource())
                val bytes = ByteArray(4)
                access.readFully(0, bytes)
                assertArrayEquals(byteArrayOf(1, 2, 3, 4), bytes)
            }
            assertArrayEquals(byteArrayOf(5, 6, 7, 8), file.readBytes())

            val link = File(root, "symlink.zip")
            Os.symlink(file.absolutePath, link.absolutePath)
            assertTrue(runCatching { openDirectLowSpaceArchive(link, true).close() }.isFailure)
            assertArrayEquals(byteArrayOf(5, 6, 7, 8), file.readBytes())
        } finally {
            root.deleteRecursively()
        }
    }
}
