package com.kerneldroid.karchiver.data.elevation

import android.content.Context
import android.os.Binder
import com.kerneldroid.karchiver.data.bestEffort
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.FileTime
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.math.abs

// Shizuku v13 and Nightzuku supply the owning application's Context.
// Keep the legacy constructor for reflective loaders, but without that
// identity the service cannot authorize any filesystem operation.
class PrivilegedFSService @JvmOverloads constructor(owner: Context? = null) : IPrivilegedFS.Stub() {
    private val ownerUid = owner?.applicationInfo?.uid

    companion object {
        // Rebind so the manager cannot reuse a service with legacy authorization.
        const val VERSION: Int = 14
        const val SERVICE_UID_UNAUTHORIZED = -1

        const val OPEN_MODE_READ = 0
        const val OPEN_MODE_WRITE_TRUNCATE = 1
        const val OPEN_MODE_CREATE_EXCLUSIVE = 2
        const val OPEN_MODE_PREVIEW_READ = 3
        const val PAGE_SIZE = 200

        private const val FAILURE = 1
        private const val SUCCESS = 0
        private const val FIELD_SEPARATOR = '\u0000'
        private const val PERMISSION_MASK = 0xFFF
        private const val CREATE_FILE_MODE = 0x1A4 // 0644
        private const val MAX_CACHED_SNAPSHOTS = 8
        private const val TAG = "PrivilegedFS"
        private const val SNAPSHOT_TTL_MS = 10_000L
    }

    private data class DirSnapshot(
        val entries: List<String>,
        val createdAtMs: Long
    )

    private val snapshotLock = Any()
    private val snapshotCache = object : LinkedHashMap<String, DirSnapshot>(MAX_CACHED_SNAPSHOTS, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, DirSnapshot>?): Boolean {
            return size > MAX_CACHED_SNAPSHOTS
        }
    }

    private fun isAuthorizedCaller(): Boolean =
        PrivilegedFsCallerPolicy.allowsOwner(ownerUid, Binder.getCallingUid())

    override fun destroy() {
        if (!PrivilegedFsCallerPolicy.allowsDestroy(ownerUid, Binder.getCallingUid(), Os.getuid())) return
        try {
            System.exit(0)
        } catch (e: Exception) {
            android.util.Log.w(TAG, "destroy() System.exit failed", e)
        }
    }

    // The client's existing broker-UID handshake detects an unbound owner
    // before admitting this service into its active connection.
    override fun serviceUid(): Int = if (isAuthorizedCaller()) Os.getuid() else SERVICE_UID_UNAUTHORIZED

    override fun observeSpaceDirectory(path: String?, expectedUid: Int): LongArray? {
        val uid = ownerUid ?: return null
        if (path == null || !isAuthorizedCaller() || Os.getuid() != expectedUid ||
            !spaceDirectoryAllowed(path, uid, expectedUid)
        ) return null
        return observeBrokerDirectory(path)
    }

    override fun statPath(path: String?): String? {
        if (!isAuthorizedCaller()) return null
        if (path == null || !path.startsWith('/')) return null
        return encodeEntry(File(path), requireStat = true)
    }

    override fun openDirectory(path: String?, namesOnly: Boolean): IDirectoryCursor? {
        if (!isAuthorizedCaller()) return null
        if (path == null || !path.startsWith('/')) return null
        val dir = File(path)
        return openCursor(dir) { name ->
            if (namesOnly) name else encodeEntry(File(dir, name))
        }
    }

    override fun openMeasurementDirectory(path: String?): IDirectoryCursor? {
        if (!isAuthorizedCaller()) return null
        if (path == null || !path.startsWith('/')) return null
        val dir = File(path)
        // The privileged namespace validates identity and bounds names before allocating
        // a cursor. A directory with a changing or oversized name set is not complete.
        val snapshot = MeasurementDirectorySnapshot.read(dir) ?: return null
        return openCursor(dir, snapshot.names, sortNames = false, stillValid = { snapshot.current(dir) }) { name ->
            val stat = try { Os.lstat(File(dir, name).path) } catch (_: Exception) { null }
            if (stat == null) {
                listOf(name, "0", "-1", "0", "0", "?").joinToString(FIELD_SEPARATOR.toString())
            } else {
                val isDir = OsConstants.S_ISDIR(stat.st_mode)
                val link = OsConstants.S_ISLNK(stat.st_mode)
                listOf(name, if (isDir) "1" else "0",
                    if (OsConstants.S_ISREG(stat.st_mode)) stat.st_size.toString() else "0",
                    "0", (stat.st_mode and PERMISSION_MASK).toString(), if (link) "1" else "0"
                ).joinToString(FIELD_SEPARATOR.toString())
            }
        }
    }

    private fun openCursor(
        dir: File,
        suppliedNames: Array<String>? = null,
        sortNames: Boolean = true,
        stillValid: () -> Boolean = { true },
        encode: (String) -> String?
    ): IDirectoryCursor? {
        if (!isAuthorizedCaller()) return null
        val names = suppliedNames ?: dir.list() ?: return null
        val cursor = DirectoryListing(names, PAGE_SIZE, sortNames, encode)
        return object : IDirectoryCursor.Stub() {
            override fun nextPage(): List<String>? =
                if (isAuthorizedCaller() && stillValid())
                    cursor.nextPage()?.takeIf { stillValid() } else null
        }
    }

    override fun listDir(path: String?): List<String>? {
        if (!isAuthorizedCaller()) return null
        return listDirPaged(path, 0, Int.MAX_VALUE)
    }

    override fun listDirPaged(path: String?, offset: Int, limit: Int): List<String>? {
        if (!isAuthorizedCaller()) return null
        try {
            if (path.isNullOrEmpty() || offset < 0 || limit <= 0) return null
            val key = normalizeElevatedPath(path)
            val entries = getOrBuildSnapshot(key, path, forceRefresh = offset == 0) ?: return null
            if (offset >= entries.size) {
                evictSnapshot(key)
                return emptyList()
            }
            val end = (offset.toLong() + limit.toLong()).coerceAtMost(entries.size.toLong()).toInt()
            val out = ArrayList<String>(end - offset)
            for (i in offset until end) {
                out.add(entries[i])
            }
            return out
        } catch (e: Exception) {
            android.util.Log.w(TAG, "listDirPaged failed for $path", e)
            return null
        }
    }

    private fun getOrBuildSnapshot(key: String, rawPath: String, forceRefresh: Boolean): List<String>? {
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            synchronized(snapshotLock) {
                val cached = snapshotCache[key]
                if (cached != null && now - cached.createdAtMs <= SNAPSHOT_TTL_MS) {
                    return cached.entries
                }
            }
        }
        val dir = File(rawPath)
        if (!dir.isDirectory) return null
        val children = dir.listFiles() ?: return null
        children.sortWith(compareBy { it.name })
        val encoded = ArrayList<String>(children.size)
        for (child in children) {
            encodeEntry(child)?.let { encoded.add(it) }
        }
        synchronized(snapshotLock) {
            snapshotCache[key] = DirSnapshot(encoded, now)
        }
        return encoded
    }

    private fun evictSnapshot(key: String) {
        synchronized(snapshotLock) {
            snapshotCache.remove(key)
        }
    }

    private fun invalidateSnapshotsFor(path: String?) {
        if (path.isNullOrEmpty()) return
        val norm = normalizeElevatedPath(path)
        val parent = File(norm).parent?.let { normalizeElevatedPath(it) }
        synchronized(snapshotLock) {
            snapshotCache.remove(norm)
            if (parent != null) snapshotCache.remove(parent)
        }
    }

    override fun deleteAll(paths: List<String>?): Int {
        if (!isAuthorizedCaller()) return FAILURE
        try {
            if (paths == null || paths.any { !isDeletablePath(it) }) return FAILURE
            for (raw in paths) {
                if (!removeRecursively(File(raw))) return FAILURE
                invalidateSnapshotsFor(raw)
            }
            return SUCCESS
        } catch (_: Throwable) {
            return FAILURE
        }
    }

    override fun makeDirs(path: String?): Int {
        if (!isAuthorizedCaller()) return FAILURE
        try {
            if (path.isNullOrEmpty()) return FAILURE
            val dir = File(path)
            if (dir.isDirectory) return SUCCESS
            if (dir.mkdirs()) {
                invalidateSnapshotsFor(path)
                return SUCCESS
            }
            return if (dir.isDirectory) SUCCESS else FAILURE
        } catch (_: Throwable) {
            return FAILURE
        }
    }

    override fun setMode(path: String?, mode: Int): Int {
        if (!isAuthorizedCaller()) return FAILURE
        try {
            if (path.isNullOrEmpty() || mode < 0) return FAILURE
            Os.chmod(path, mode and PERMISSION_MASK)
            return SUCCESS
        } catch (_: Throwable) {
            return FAILURE
        }
    }

    override fun openLowSpaceSource(path: String?, expectedUid: Int, writable: Boolean): ParcelFileDescriptor? {
        val uid = ownerUid ?: return null
        if (path == null || !isAuthorizedCaller() ||
            (expectedUid != 2000 && expectedUid != 0) || Os.getuid() != expectedUid
        ) return null
        return openPinnedLowSpaceSource(path, uid, writable)
    }

    override fun openFile(path: String?, mode: Int): ParcelFileDescriptor? {
        if (!isAuthorizedCaller()) return null
        try {
            if (path.isNullOrEmpty()) return null
            val file = File(path)
            if (!file.isAbsolute) return null
            if (mode == OPEN_MODE_PREVIEW_READ) {
                val uid = ownerUid ?: return null
                if (!protectedPreviewPath(path, uid) || file.canonicalFile != file) return null
                // Resolve each component through an already pinned directory. A symlink
                // in a parent cannot redirect this passive preview into a different scope.
                val flags = OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK
                val names = path.removePrefix("/").split('/')
                var directory = ParcelFileDescriptor.open(File("/"), ParcelFileDescriptor.MODE_READ_ONLY)
                try {
                    for (name in names.dropLast(1)) {
                        val fd = Os.open("/proc/self/fd/${directory.fd}/$name", flags, 0)
                        val child = try {
                            if (!OsConstants.S_ISDIR(Os.fstat(fd).st_mode)) return null
                            ParcelFileDescriptor.dup(fd)
                        } finally { Os.close(fd) }
                        val previous = directory
                        directory = child
                        previous.close()
                    }
                    val fd = Os.open("/proc/self/fd/${directory.fd}/${names.last()}", flags, 0)
                    try {
                        if (!OsConstants.S_ISREG(Os.fstat(fd).st_mode)) return null
                        return ParcelFileDescriptor.dup(fd)
                    } finally { Os.close(fd) }
                } finally { directory.close() }
            }
            if (mode == OPEN_MODE_WRITE_TRUNCATE || mode == OPEN_MODE_CREATE_EXCLUSIVE) {
                file.parentFile?.let { parent ->
                    if (!parent.exists()) parent.mkdirs()
                }
            }
            if (mode == OPEN_MODE_CREATE_EXCLUSIVE) {
                if (file.exists()) return null
                val rawFd = Os.open(
                    path,
                    OsConstants.O_RDWR or OsConstants.O_CREAT or OsConstants.O_EXCL,
                    CREATE_FILE_MODE
                )
                try {
                    val pfd = ParcelFileDescriptor.dup(rawFd)
                    if (pfd.fd <= 0) {
                        try {
                            pfd.close()
                        } catch (e: Exception) {
                            android.util.Log.w(TAG, "Failed to close invalid duplicated PFD", e)
                        }
                        return null
                    }
                    invalidateSnapshotsFor(path)
                    return pfd
                } finally {
                    try {
                        Os.close(rawFd)
                    } catch (e: Exception) {
                        android.util.Log.w(TAG, "Failed to close raw fd for $path", e)
                    }
                }
            }
            val modeFlags = when (mode) {
                OPEN_MODE_READ -> ParcelFileDescriptor.MODE_READ_ONLY
                OPEN_MODE_WRITE_TRUNCATE -> ParcelFileDescriptor.MODE_READ_WRITE or
                    ParcelFileDescriptor.MODE_CREATE or
                    ParcelFileDescriptor.MODE_TRUNCATE
                else -> return null
            }
            val pfd = ParcelFileDescriptor.open(file, modeFlags)
            if (pfd.fd <= 0) {
                try {
                    pfd.close()
                } catch (e: Exception) {
                    android.util.Log.w(TAG, "Failed to close invalid opened PFD for $path", e)
                }
                return null
            }
            if (mode == OPEN_MODE_WRITE_TRUNCATE) {
                invalidateSnapshotsFor(path)
            }
            return pfd
        } catch (e: Exception) {
            android.util.Log.w(TAG, "openFile failed for $path", e)
            return null
        }
    }

    override fun renamePath(src: String?, dst: String?): Int {
        if (!isAuthorizedCaller()) return FAILURE
        try {
            if (src.isNullOrEmpty() || dst.isNullOrEmpty()) return FAILURE
            val srcFile = File(src)
            val dstFile = File(dst)
            if (!srcFile.isAbsolute || !dstFile.isAbsolute) return FAILURE
            if (Files.exists(dstFile.toPath(), LinkOption.NOFOLLOW_LINKS) || dstFile.exists()) return FAILURE
            dstFile.parentFile?.let { parent ->
                if (!parent.exists()) parent.mkdirs()
            }
            if (srcFile.renameTo(dstFile)) {
                invalidateSnapshotsFor(src)
                invalidateSnapshotsFor(dst)
                return SUCCESS
            }
            try {
                Os.rename(src, dst)
                invalidateSnapshotsFor(src)
                invalidateSnapshotsFor(dst)
                return SUCCESS
            } catch (e: Exception) {
                android.util.Log.w(TAG, "Os.rename failed for $src -> $dst; falling back to copy", e)
            }
            if (isSameOrDescendant(srcFile, dstFile)) return FAILURE
            if (!copyRecursively(srcFile, dstFile)) {
                // Copy failed before completing; remove any partial destination created by us.
                bestEffort { removeRecursively(dstFile) }
                return FAILURE
            }
            if (!removeRecursively(srcFile)) {
                // Do not delete dstFile when source removal failed mid-way: dstFile is the intact copy.
                android.util.Log.w(TAG, "Cross-FS move copied $src -> $dst but failed to remove source completely")
                invalidateSnapshotsFor(src)
                invalidateSnapshotsFor(dst)
                return FAILURE
            }
            invalidateSnapshotsFor(src)
            invalidateSnapshotsFor(dst)
            return SUCCESS
        } catch (e: Exception) {
            android.util.Log.w(TAG, "renamePath failed for $src -> $dst", e)
            return FAILURE
        }
    }

    override fun replacePath(src: String?, dst: String?): Int {
        if (!isAuthorizedCaller()) return FAILURE
        try {
            if (src.isNullOrEmpty() || dst.isNullOrEmpty()) return FAILURE
            val srcFile = File(src)
            val dstFile = File(dst)
            if (!srcFile.isAbsolute || !dstFile.isAbsolute) return FAILURE
            val srcStat = try { Os.lstat(src) } catch (e: Exception) {
                android.util.Log.w(TAG, "lstat failed for source $src", e)
                return FAILURE
            }
            if (!OsConstants.S_ISREG(srcStat.st_mode)) {
                return FAILURE
            }
            val dstStat = try { Os.lstat(dst) } catch (_: Exception) { null }
            if (dstStat != null && !OsConstants.S_ISREG(dstStat.st_mode)) {
                return FAILURE
            }
            dstFile.parentFile?.let { parent ->
                if (!parent.exists()) parent.mkdirs()
            }
            Os.rename(src, dst)
            invalidateSnapshotsFor(src)
            invalidateSnapshotsFor(dst)
            return SUCCESS
        } catch (e: Exception) {
            android.util.Log.w(TAG, "replacePath failed for $src -> $dst", e)
            return FAILURE
        }
    }

    override fun copyPath(src: String?, dst: String?): Int {
        if (!isAuthorizedCaller()) return FAILURE
        try {
            if (src.isNullOrEmpty() || dst.isNullOrEmpty()) return FAILURE
            val srcFile = File(src)
            val dstFile = File(dst)
            if (!srcFile.isAbsolute || !dstFile.isAbsolute) return FAILURE
            val ok = copyPathTransactional(srcFile, dstFile)
            if (ok) invalidateSnapshotsFor(dst)
            return if (ok) SUCCESS else FAILURE
        } catch (e: Exception) {
            android.util.Log.w(TAG, "copyPath failed for $src -> $dst", e)
            return FAILURE
        }
    }

    override fun setLastModified(path: String?, millis: Long): Int {
        if (!isAuthorizedCaller()) return FAILURE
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
        } catch (e: Exception) {
            android.util.Log.w(TAG, "setLastModified failed for $path", e)
            return FAILURE
        }
    }

    private fun tryDirectMtime(file: File, millis: Long): Boolean {
        try {
            Files.setLastModifiedTime(file.toPath(), FileTime.fromMillis(millis))
            if (mtimeMatches(file, millis)) return true
        } catch (e: Exception) {
            android.util.Log.w(TAG, "Files.setLastModifiedTime failed for ${file.absolutePath}", e)
        }
        try {
            if (file.setLastModified(millis) && mtimeMatches(file, millis)) return true
        } catch (e: Exception) {
            android.util.Log.w(TAG, "File.setLastModified failed for ${file.absolutePath}", e)
        }
        return false
    }

    private fun runTouch(targetPath: String, verifyFile: File, millis: Long): Boolean {
        val epochSec = millis / 1000L
        val stamp = SimpleDateFormat("yyyyMMddHHmm.ss", Locale.US).format(Date(millis))
        val commands = listOf(
            listOf("touch", "-m", "-d", "@$epochSec", "--", targetPath),
            listOf("touch", "-m", "-t", stamp, "--", targetPath),
            listOf("touch", "-d", "@$epochSec", "--", targetPath),
            listOf("touch", "-t", stamp, "--", targetPath)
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
        } catch (e: Exception) {
            android.util.Log.w(TAG, "Command failed: ${cmd.firstOrNull()}", e)
            FAILURE
        } finally {
            try {
                proc?.destroy()
            } catch (e: Exception) {
                android.util.Log.w(TAG, "Failed to destroy subprocess", e)
            }
        }
    }

    private fun mtimeMatches(file: File, expectedMillis: Long): Boolean {
        val actual = file.lastModified()
        return actual > 0L && abs(actual - expectedMillis) <= 2_000L
    }

    private fun isSameOrDescendant(src: File, dst: File): Boolean = isSameOrDescendantPath(src, dst)

    private fun copyRecursively(src: File, dst: File, isRoot: Boolean = true): Boolean =
        copyRecursivelySafe(src, dst, isRoot)

    private fun encodeEntry(file: File, requireStat: Boolean = false): String? {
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
            if (st == null && requireStat) return null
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

    private fun removeRecursively(file: File): Boolean = removeRecursivelyNoFollow(file)
}

private const val PFS_COPY_BUFFER_SIZE = 65536

internal fun copyPathTransactional(srcFile: File, dstFile: File): Boolean {
    if (isSameOrDescendantPath(srcFile, dstFile)) return false
    val srcExists = runCatching { Files.exists(srcFile.toPath(), LinkOption.NOFOLLOW_LINKS) }
        .getOrElse { srcFile.exists() }
    if (!srcExists) return false
    if (runCatching { Files.isSymbolicLink(srcFile.toPath()) }.getOrDefault(false)) return false
    val parent = dstFile.parentFile ?: dstFile.absoluteFile.parentFile ?: return false
    if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) return false

    val part = File(parent, ".${dstFile.name}.${UUID.randomUUID()}.karchiver-pfs-part")
    var committed = false
    return try {
        if (!copyRecursivelySafe(srcFile, part, isRoot = true)) return false
        val dstExists = runCatching { Files.exists(dstFile.toPath(), LinkOption.NOFOLLOW_LINKS) }
            .getOrElse { dstFile.exists() }
        if (!dstExists) {
            if (movePfsEntry(part, dstFile)) {
                committed = true
                true
            } else {
                false
            }
        } else {
            val bak = File(parent, ".${dstFile.name}.${UUID.randomUUID()}.karchiver-pfs-bak")
            if (!movePfsEntry(dstFile, bak)) return false
            if (movePfsEntry(part, dstFile)) {
                committed = true
                removeRecursivelyNoFollow(bak)
                true
            } else {
                movePfsEntry(bak, dstFile)
                false
            }
        }
    } catch (_: Throwable) {
        false
    } finally {
        if (!committed) {
            removeRecursivelyNoFollow(part)
        }
    }
}

private fun movePfsEntry(from: File, to: File): Boolean {
    if (from.renameTo(to)) return true
    return runCatching {
        Files.move(from.toPath(), to.toPath())
        true
    }.getOrDefault(false)
}

internal fun copyRecursivelySafe(src: File, dst: File, isRoot: Boolean = true): Boolean {
    val srcIsLink = try {
        Files.isSymbolicLink(src.toPath())
    } catch (_: Throwable) {
        false
    }
    if (srcIsLink) {
        if (isRoot) return false
        return try {
            dst.parentFile?.let { parent ->
                if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) return false
            }
            val linkTarget = Files.readSymbolicLink(src.toPath())
            Files.createSymbolicLink(dst.toPath(), linkTarget)
            true
        } catch (_: Throwable) {
            false
        }
    }
    val dstIsLink = try {
        Files.isSymbolicLink(dst.toPath())
    } catch (_: Throwable) {
        false
    }
    if (dstIsLink) return false
    if (src.isDirectory) {
        if (isSameOrDescendantPath(src, dst)) return false
        if (!dst.exists() && !dst.mkdirs() && !dst.isDirectory) return false
        if (!dst.isDirectory) return false
        val children = src.listFiles() ?: return false
        for (child in children) {
            if (!copyRecursivelySafe(child, File(dst, child.name), isRoot = false)) return false
        }
        return true
    }
    dst.parentFile?.let { parent ->
        if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) return false
    }
    if (runCatching { Files.isSymbolicLink(dst.toPath()) }.getOrDefault(false)) return false
    val buf = ByteArray(PFS_COPY_BUFFER_SIZE)
    FileInputStream(src).use { ins ->
        FileOutputStream(dst).use { out ->
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
            }
        }
    }
    return true
}

internal fun removeRecursivelyNoFollow(file: File): Boolean {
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
                if (!removeRecursivelyNoFollow(child)) return false
            }
        }
        return file.delete() || (!file.exists() && !link)
    } catch (_: Throwable) {
        return false
    }
}
