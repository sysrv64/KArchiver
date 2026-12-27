package com.kerneldroid.karchiver

import android.content.Context
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kerneldroid.karchiver.data.lowspace.AndroidLowSpaceArchiveAccess
import com.kerneldroid.karchiver.data.lowspace.LowSpaceRunResult
import com.kerneldroid.karchiver.data.lowspace.LowSpaceZipEngine
import com.kerneldroid.karchiver.data.lowspace.openDirectLowSpaceArchive
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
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

    // The same read-only inspection and write route works on API 28/29,
    // where evaluating Os.fcntlInt at all would fail (added in API 30).
    @Test fun directArchiveInspectionAndExtractionUseOwnedDescriptorModes() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "molt-direct-mode-").toFile().canonicalFile
        try {
            val payload = byteArrayOf(1, 2, 3, 4)
            val archive = File(root, "archive.zip")
            ZipOutputStream(archive.outputStream()).use {
                it.putNextEntry(ZipEntry("member"))
                it.write(payload)
                it.closeEntry()
            }
            val dest = File(root, "out").apply { mkdir() }
            val input = archive.readBytes()
            val engine = LowSpaceZipEngine(File(root, "journal"))
            val plan = engine.inspect(archive, dest)
            assertTrue(plan.toString(), plan.eligible)
            assertArrayEquals(input, archive.readBytes())
            assertTrue(dest.listFiles()!!.isEmpty())

            openDirectLowSpaceArchive(archive, false).use { access ->
                assertFalse(access.writable)
                assertTrue(runCatching { access.truncate(0) }.exceptionOrNull() is IllegalStateException)
            }

            val result = engine.run(archive, dest, deleteEmptyZip = false)
            assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
            assertArrayEquals(payload, File(dest, "member").readBytes())
            ZipFile(archive).use { assertEquals(0, it.size()) }
            assertNull(engine.loadPendingJob())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun brokerDescriptorStillRequiresApi30AndAnActualNonAppendReadWriteMode() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "molt-broker-mode-").toFile().canonicalFile
        try {
            val original = byteArrayOf(1, 2, 3, 4)
            val archive = File(root, "archive.zip").apply { writeBytes(original) }
            val st = Os.lstat(archive.absolutePath)
            fun verifyRejection(flags: Int, writable: Boolean) {
                val fd = Os.open(archive.absolutePath, flags, 0)
                val pfd = try {
                    ParcelFileDescriptor.dup(fd)
                } finally {
                    Os.close(fd)
                }
                pfd.use {
                    val result = runCatching {
                        AndroidLowSpaceArchiveAccess.fromBroker(
                            archive, pfd, "nightzuku:2000", st.st_dev, st.st_ino, writable
                        ) { true }
                    }
                    assertTrue(result.toString(), result.exceptionOrNull() is IOException)
                }
            }

            verifyRejection(OsConstants.O_RDONLY, writable = true)
            verifyRejection(OsConstants.O_RDWR or OsConstants.O_APPEND, writable = true)
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                verifyRejection(OsConstants.O_RDONLY, writable = false)
                verifyRejection(OsConstants.O_RDWR, writable = true)
            }
            assertArrayEquals(original, archive.readBytes())
        } finally {
            root.deleteRecursively()
        }
    }

}
