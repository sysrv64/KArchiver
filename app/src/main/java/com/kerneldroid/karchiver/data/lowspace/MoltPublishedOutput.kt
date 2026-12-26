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
