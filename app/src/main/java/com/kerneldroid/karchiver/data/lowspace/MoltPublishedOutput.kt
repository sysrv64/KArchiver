package com.kerneldroid.karchiver.data.lowspace

import android.os.Build
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.FileTime
import java.time.Instant

/** A cheap final path fence, never a substitute for the published file's full digest. */
internal data class MoltPublishedOutput(
    private val device: Long,
    private val inode: Long,
    private val kindAndSize: Long, // -1 for directories: unrelated children are not part of the cut.
    private val modified: Instant?,
    private val changed: Instant?
) {
    companion object {
        /** Android shared storage may settle ctime on the first read after a
         * write (HatchZip #861/#882). Capture the fence after this read but
         * BEFORE the mandatory full output digest. Never settle after hashing. */
        fun beforeHash(file: File, directory: Boolean): MoltPublishedOutput =
            beforeHash(file, directory, Build.VERSION.SDK_INT > 0)

        internal fun beforeHash(
            file: File, directory: Boolean, settleFirstRead: Boolean,
            afterFirstReadForTest: () -> Unit = {}
        ): MoltPublishedOutput {
            val initial = read(file, directory)
            if (!settleFirstRead || directory) return initial
            fun mismatch(): Nothing = throw LowSpaceException(
                LowSpaceFailure.VERIFY_FAILED, "Published output changed during the initial read: ${file.name}"
            )
            try {
                val identity = DirectSourceIdentity(initial.device, initial.inode).toString()
                return openDirectLowSpaceArchive(file, writable = false, expectedIdentity = identity).use { opened ->
                    if (opened.length != initial.kindAndSize || !opened.verifyNamedSource()) mismatch()
                    if (initial.kindAndSize > 0L) opened.readFully(0L, ByteArray(1), 0, 1)
                    afterFirstReadForTest()
                    if (opened.length != initial.kindAndSize || !opened.verifyNamedSource()) mismatch()
                    val settled = read(file, directory = false)
                    // Only ctime may settle here. A stable identity, size and
                    // mtime are necessary; the subsequent full hash is still
                    // required to prove even a same-size, same-mtime edit.
                    if (initial.copy(changed = settled.changed) != settled) mismatch()
                    settled
                }
            } catch (e: LowSpaceException) {
                if (e.failure == LowSpaceFailure.VERIFY_FAILED) throw e
                throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED,
                    "Cannot pin published output before verification: ${file.name}", e)
            } catch (e: Exception) {
                throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED,
                    "Cannot read published output before verification: ${file.name}", e)
            }
        }

        fun read(file: File, directory: Boolean): MoltPublishedOutput {
            fun mismatch(): Nothing = throw LowSpaceException(
                LowSpaceFailure.VERIFY_FAILED, "Published output is no longer the verified type: ${file.name}"
            )
            try {
                if (Build.VERSION.SDK_INT > 0) {
                    val s = Os.lstat(file.path)
                    if (directory) {
                        if (!OsConstants.S_ISDIR(s.st_mode)) mismatch()
                        return MoltPublishedOutput(s.st_dev, s.st_ino, -1L, null, null)
                    }
                    if (!OsConstants.S_ISREG(s.st_mode)) mismatch()
                    if (Build.VERSION.SDK_INT >= 27) return MoltPublishedOutput(s.st_dev, s.st_ino, s.st_size,
                        Instant.ofEpochSecond(s.st_mtim.tv_sec, s.st_mtim.tv_nsec),
                        Instant.ofEpochSecond(s.st_ctim.tv_sec, s.st_ctim.tv_nsec))
                    return MoltPublishedOutput(s.st_dev, s.st_ino, s.st_size,
                        Instant.ofEpochSecond(s.st_mtime), Instant.ofEpochSecond(s.st_ctime))
                }
                val a = Files.readAttributes(file.toPath(),
                    "unix:dev,ino,size,isRegularFile,isDirectory,lastModifiedTime,ctime", LinkOption.NOFOLLOW_LINKS)
                val dev = (a.getValue("dev") as Number).toLong()
                val ino = (a.getValue("ino") as Number).toLong()
                if (directory) {
                    if (a["isDirectory"] != true) mismatch()
                    return MoltPublishedOutput(dev, ino, -1L, null, null)
                }
                if (a["isRegularFile"] != true) mismatch()
                return MoltPublishedOutput(dev, ino, (a.getValue("size") as Number).toLong(),
                    (a.getValue("lastModifiedTime") as FileTime).toInstant(), (a.getValue("ctime") as FileTime).toInstant())
            } catch (e: LowSpaceException) {
                throw e
            } catch (e: Exception) {
                throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "Cannot identify published output: ${file.name}", e)
            }
        }
    }
}
