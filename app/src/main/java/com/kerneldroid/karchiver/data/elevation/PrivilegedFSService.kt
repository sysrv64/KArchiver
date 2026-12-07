package com.kerneldroid.karchiver.data.elevation

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.abs

class PrivilegedFSService : IPrivilegedFS.Stub() {

    companion object {
        const val VERSION: Int = 4

        private const val FAILURE = 1
        private const val SUCCESS = 0
        private const val FIELD_SEPARATOR = '\u0000'
        private const val PERMISSION_MASK = 0xFFF
        private const val COPY_BUFFER_SIZE = 65536
    }

    override fun destroy() {
        try {
            System.exit(0)
        } catch (_: Throwable) {
        }
    }

    override fun listDir(path: String?): List<String>? {
        return listDirPaged(path, 0, Int.MAX_VALUE)
    }

    override fun listDirPaged(path: String?, offset: Int, limit: Int): List<String>? {
        try {
            if (path.isNullOrEmpty() || offset < 0 || limit <= 0) return null
            val dir = File(path)
            if (!dir.isDirectory) return null
            val children = dir.listFiles() ?: return null
            if (offset >= children.size) return emptyList()
            val end = (offset.toLong() + limit.toLong()).coerceAtMost(children.size.toLong()).toInt()
            val out = ArrayList<String>(end - offset)
            for (i in offset until end) {
                encodeEntry(children[i])?.let { out.add(it) }
            }
            return out
        } catch (_: Throwable) {
            return null
        }
    }

    override fun deleteAll(paths: List<String>?): Int {
        try {
            if (paths == null) return FAILURE
            for (raw in paths) {
                if (raw.isNullOrEmpty()) return FAILURE
                if (!removeRecursively(File(raw))) return FAILURE
            }
            return SUCCESS
        } catch (_: Throwable) {
            return FAILURE
        }
    }

    override fun makeDirs(path: String?): Int {
        try {
            if (path.isNullOrEmpty()) return FAILURE
            val dir = File(path)
            if (dir.isDirectory) return SUCCESS
            if (dir.mkdirs()) return SUCCESS
            return if (dir.isDirectory) SUCCESS else FAILURE
        } catch (_: Throwable) {
            return FAILURE
        }
    }

    override fun setMode(path: String?, mode: Int): Int {
        try {
            if (path.isNullOrEmpty() || mode < 0) return FAILURE
            Os.chmod(path, mode and PERMISSION_MASK)
            return SUCCESS
        } catch (_: Throwable) {
            return FAILURE
        }
    }

    override fun openFile(path: String?, mode: Int): ParcelFileDescriptor? {
        try {
            if (path.isNullOrEmpty()) return null
            val file = File(path)
            if (!file.isAbsolute) return null
            if (mode == 1) {
                file.parentFile?.let { parent ->
                    if (!parent.exists()) parent.mkdirs()
                }
            }
            val modeFlags = when (mode) {
                0 -> ParcelFileDescriptor.MODE_READ_ONLY
                1 -> ParcelFileDescriptor.MODE_READ_WRITE or
                    ParcelFileDescriptor.MODE_CREATE or
                    ParcelFileDescriptor.MODE_TRUNCATE
                else -> return null
            }
            val pfd = ParcelFileDescriptor.open(file, modeFlags)
            if (pfd.fd <= 0) {
                try {
                    pfd.close()
                } catch (_: Throwable) {
                }
                return null
            }
            return pfd
        } catch (_: Throwable) {
            return null
        }
    }

    override fun renamePath(src: String?, dst: String?): Int {
        try {
            if (src.isNullOrEmpty() || dst.isNullOrEmpty()) return FAILURE
            val srcFile = File(src)
            val dstFile = File(dst)
            if (!srcFile.isAbsolute || !dstFile.isAbsolute) return FAILURE
            dstFile.parentFile?.let { parent ->
                if (!parent.exists()) parent.mkdirs()
            }
            if (srcFile.renameTo(dstFile)) return SUCCESS
            try {
                Os.rename(src, dst)
                return SUCCESS
            } catch (_: Throwable) {
            }
            if (copyRecursively(srcFile, dstFile) && removeRecursively(srcFile)) {
                return SUCCESS
            }
            return FAILURE
        } catch (_: Throwable) {
            return FAILURE
        }
    }

    override fun copyPath(src: String?, dst: String?): Int {
        try {
            if (src.isNullOrEmpty() || dst.isNullOrEmpty()) return FAILURE
            val srcFile = File(src)
            val dstFile = File(dst)
            if (!srcFile.isAbsolute || !dstFile.isAbsolute) return FAILURE
            return if (copyRecursively(srcFile, dstFile)) SUCCESS else FAILURE
        } catch (_: Throwable) {
            return FAILURE
        }
    }

    override fun setLastModified(path: String?, millis: Long): Int {
        try {
            if (path.isNullOrEmpty() || millis < 0L) return FAILURE
            val file = File(path)
            if (!file.isAbsolute || !file.exists()) return FAILURE
            if (tryDirectMtime(file, millis)) return SUCCESS
            if (runTouch(path, file, millis)) return SUCCESS
            if (path.startsWith("/storage/emulated/") && runCatching { Os.getuid() == 0 }.getOrDefault(false)) {
                val lowerPath = "/data/media/" + path.removePrefix("/storage/emulated/")
                val lowerFile = File(lowerPath)
                if (lowerFile.exists()) {
                    if (tryDirectMtime(lowerFile, millis) && mtimeMatches(file, millis)) return SUCCESS
                    if (runTouch(lowerPath, lowerFile, millis) && mtimeMatches(file, millis)) return SUCCESS
                }
            }
            return FAILURE
        } catch (_: Throwable) {
            return FAILURE
        }
    }

    private fun tryDirectMtime(file: File, millis: Long): Boolean {
        try {
            Files.setLastModifiedTime(file.toPath(), FileTime.fromMillis(millis))
            if (mtimeMatches(file, millis)) return true
        } catch (_: Throwable) {
        }
        try {
            if (file.setLastModified(millis) && mtimeMatches(file, millis)) return true
        } catch (_: Throwable) {
        }
        return false
    }

    private fun runTouch(targetPath: String, verifyFile: File, millis: Long): Boolean {
        val epochSec = millis / 1000L
        val stamp = SimpleDateFormat("yyyyMMddHHmm.ss", Locale.US).format(Date(millis))
        val commands = listOf(
            listOf("touch", "-m", "-d", "@$epochSec", "--", targetPath),
            listOf("touch", "-m", "-t", stamp, "--", targetPath),
            listOf("touch", "-d", "@$epochSec", targetPath),
            listOf("touch", "-t", stamp, targetPath)
        )
        for (cmd in commands) {
            val exit = runCommandExitCode(cmd)
            if (exit == 0 && mtimeMatches(verifyFile, millis)) return true
        }
        return false
    }

    private fun runCommandExitCode(cmd: List<String>): Int {
        var proc: Process? = null
        return try {
            proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
            val finished = proc.waitFor(5L, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                return FAILURE
            }
            proc.exitValue()
        } catch (_: Throwable) {
            FAILURE
        } finally {
            try {
                proc?.destroy()
            } catch (_: Throwable) {
            }
        }
    }

    private fun mtimeMatches(file: File, expectedMillis: Long): Boolean {
        val actual = file.lastModified()
        return actual > 0L && abs(actual - expectedMillis) <= 2_000L
    }

    private fun copyRecursively(src: File, dst: File): Boolean {
        val isLink = try {
            Files.isSymbolicLink(src.toPath())
        } catch (_: Throwable) {
            false
        }
        if (isLink) return false
        if (src.isDirectory) {
            if (!dst.exists() && !dst.mkdirs() && !dst.isDirectory) return false
            val children = src.listFiles() ?: return false
            for (child in children) {
                if (!copyRecursively(child, File(dst, child.name))) return false
            }
            return true
        }
        dst.parentFile?.let { parent ->
            if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) return false
        }
        val buf = ByteArray(COPY_BUFFER_SIZE)
        FileInputStream(src).use { ins ->
            FileOutputStream(dst).use { out ->
                while (true) {
                    val n = ins.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                }
                out.fd.sync()
            }
        }
        return true
    }

    private fun encodeEntry(file: File): String? {
        try {
            val name = file.name
            if (name.isEmpty()) return null
            val st = try {
                Os.stat(file.absolutePath)
            } catch (_: Throwable) {
                try {
                    Os.lstat(file.absolutePath)
                } catch (_: Throwable) {
                    null
                }
            }
            val isDir = if (st != null) OsConstants.S_ISDIR(st.st_mode) else file.isDirectory
            val dirFlag = if (isDir) "1" else "0"
            val size = if (isDir) 0L else (st?.st_size ?: file.length())
            val mtime = if (st != null) st.st_mtime * 1000L else file.lastModified()
            val mode = if (st != null) st.st_mode and PERMISSION_MASK else 0
            return name + FIELD_SEPARATOR + dirFlag + FIELD_SEPARATOR + size +
                FIELD_SEPARATOR + mtime + FIELD_SEPARATOR + mode
        } catch (_: Throwable) {
            return null
        }
    }

    private fun removeRecursively(file: File): Boolean {
        try {
            val link = try {
                Files.isSymbolicLink(file.toPath())
            } catch (_: Throwable) {
                false
            }
            if (!file.exists() && !link) return true
            if (file.isDirectory && !link) {
                val children = file.listFiles() ?: return false
                for (child in children) {
                    if (!removeRecursively(child)) return false
                }
            }
            return file.delete() || (!file.exists() && !link)
        } catch (_: Throwable) {
            return false
        }
    }
}
