package com.kerneldroid.karchiver.data.elevation

import com.kerneldroid.karchiver.data.bestEffort
import com.kerneldroid.karchiver.data.StoragePathAliases
import android.os.ParcelFileDescriptor
import com.kerneldroid.karchiver.BuildConfig
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlinx.coroutines.CancellationException

data class ElevatedScopes(
    val androidData: Boolean = true,
    val systemPaths: Boolean = false,
    val writeAccess: Boolean = true,
    val excludeFromSearch: Boolean = false
)

object ElevatedPolicy {
    @Volatile
    private var scopes: ElevatedScopes = ElevatedScopes()

    fun currentScopes(): ElevatedScopes = scopes

    fun update(newScopes: ElevatedScopes) {
        scopes = newScopes
    }
}

private val EXTERNAL_STORAGE_PREFIXES = listOf("/storage/", "${StoragePathAliases.LEGACY_EXTERNAL}/", "${StoragePathAliases.MOUNTED_EXTERNAL}/")
private val ANDROID_SYSTEM_ROOTS = setOf(
    "/data", "/system", "/system_ext", "/vendor", "/product", "/odm", "/oem",
    "/apex", "/proc", "/sys", "/dev", "/etc", "/sbin", "/root", "/cache",
    "/metadata", "/mnt", "/acct", "/config", "/d", "/debug_ramdisk",
    "/linkerconfig", "/lost+found", "/postinstall"
)

internal fun normalizeElevatedPath(rawPath: String): String {
    val collapsed = rawPath.replace(Regex("/+"), "/")
    return if (collapsed.length > 1) collapsed.trimEnd('/') else collapsed
}

// Only a lost transport reply permits another attempt, never a normal negative result.
internal fun fsAttempts(readOnly: Boolean): IntRange = if (readOnly) 1..2 else 1..1

internal fun isDeletablePath(path: String): Boolean =
    path.startsWith('/') && path.any { it != '/' } &&
        path.split('/').none { it == "." || it == ".." } && '\u0000' !in path

fun isAndroidDataOrObbPath(path: String): Boolean {
    val norm = normalizeElevatedPath(path)
    val isExternal = norm == StoragePathAliases.LEGACY_EXTERNAL || norm == StoragePathAliases.MOUNTED_EXTERNAL ||
        EXTERNAL_STORAGE_PREFIXES.any { norm.startsWith(it) }
    if (!isExternal) return false
    val segments = norm.split('/').filter { it.isNotEmpty() }
    for (i in 0 until segments.size - 1) {
        if (segments[i].equals("Android", ignoreCase = true) &&
            (segments[i + 1].equals("data", ignoreCase = true) ||
                segments[i + 1].equals("obb", ignoreCase = true))
        ) {
            return true
        }
    }
    return false
}

fun isAndroidSystemPath(path: String): Boolean {
    val norm = normalizeElevatedPath(path)
    if (norm == "/") return true
    if (norm == StoragePathAliases.LEGACY_EXTERNAL || norm == StoragePathAliases.MOUNTED_EXTERNAL ||
        EXTERNAL_STORAGE_PREFIXES.any { norm.startsWith(it) }
    ) {
        return false
    }
    if (norm == "/storage") return true
    val firstSegment = "/" + norm.removePrefix("/").substringBefore('/')
    return firstSegment in ANDROID_SYSTEM_ROOTS
}

fun canUseElevatedForPath(
    path: String,
    write: Boolean,
    scopes: ElevatedScopes = ElevatedPolicy.currentScopes()
): Boolean {
    if (write && !scopes.writeAccess) return false
    if (isAndroidDataOrObbPath(path)) return scopes.androidData
    if (isAndroidSystemPath(path)) return scopes.systemPaths
    return true
}

interface ElevatedFS {
    suspend fun listFiles(dir: File): List<File>?
    suspend fun listDetailed(dir: File): List<ElevatedEntry>? {
        return listFiles(dir)?.map { file ->
            ElevatedEntry(
                file = file,
                isDirectory = file.isDirectory,
                size = if (file.isDirectory) 0 else file.length(),
                modified = file.lastModified(),
                mode = 0
            )
        }
    }
    /** A complete per-directory listing with authoritative no-follow metadata for sizing. */
    suspend fun listForMeasurement(dir: File): List<ElevatedEntry>? = null
    suspend fun deleteRecursively(targets: List<File>): Boolean
    suspend fun mkdirs(dir: File): Boolean
    suspend fun chmod(path: File, mode: Int): Boolean
    suspend fun rename(src: File, dst: File): Boolean = false
    suspend fun replaceFile(src: File, dst: File): Boolean = false
    suspend fun setLastModified(path: File, millis: Long): Boolean = false
    suspend fun stat(path: String): ElevatedEntry? {
        val target = File(path)
        val parent = target.parentFile ?: return null
        val name = target.name
        if (name.isEmpty()) return null
        return listDetailed(parent)?.firstOrNull { it.file.name == name }
    }
    suspend fun openReadFd(path: String): ParcelFileDescriptor? = null
    suspend fun openPreviewFd(path: String): ParcelFileDescriptor? = null
    suspend fun openWriteFd(path: String): ParcelFileDescriptor? = null
    suspend fun openCreateExclusiveFd(path: String): ParcelFileDescriptor? = null
    suspend fun createEmptyFileExclusive(path: File): Boolean = false
    suspend fun copyInto(src: File, dst: File): Boolean = false
}

fun elevationEngineFor(mode: String): ElevatedFS? = when (mode) {
    "shizuku" -> ShizukuEngine
    "nightzuku" -> NightzukuEngine
    "root" -> RootEngine
    else -> null
}

fun preferredActiveEngine(): ElevatedFS = when {
    RootEngine.status.value is RootStatus.Available -> RootEngine
    NightzukuEngine.status.value is NightzukuEngine.NightzukuStatus.Ready -> NightzukuEngine
    else -> ShizukuEngine
}

fun elevatedUidFor(eng: ElevatedFS?): Int? = when (eng) {
    is ShizukuEngine -> eng.shizukuUid()
    is NightzukuEngine -> eng.nightzukuUid()
    else -> null
}

private const val FD_COPY_BUFFER_SIZE = 65536
private const val MAX_FD_COPY_DEPTH = 64

internal suspend fun ElevatedFS.copyWithFdFallback(
    src: File,
    dst: File,
    packageName: String = BuildConfig.APPLICATION_ID,
    openRead: suspend (String) -> InputStream? = { path ->
        openReadFd(path)?.let { ParcelFileDescriptor.AutoCloseInputStream(it) }
    },
    openWrite: suspend (String) -> OutputStream? = { path ->
        openWriteFd(path)?.let { ParcelFileDescriptor.AutoCloseOutputStream(it) }
    },
    directCopy: suspend (File, File) -> Boolean
): Boolean {
    if (isSameOrDescendantPath(src, dst)) return false
    val srcInOwn = isOwnAppDataPathForPackage(src.absolutePath, packageName)
    val dstInOwn = isOwnAppDataPathForPackage(dst.absolutePath, packageName)
    return when {
        srcInOwn && dstInOwn -> copyPathTransactional(src, dst)
        dstInOwn -> copyRemoteToLocal(src, dst, openRead)
        srcInOwn -> copyLocalToRemote(src, dst, openWrite)
        else -> directCopy(src, dst)
    }
}

internal suspend fun ElevatedFS.copyRemoteToLocal(
    src: File,
    dst: File,
    openRead: suspend (String) -> InputStream? = { path ->
        openReadFd(path)?.let { ParcelFileDescriptor.AutoCloseInputStream(it) }
    }
): Boolean {
    val entry = stat(src.absolutePath)
    return if (entry != null) {
        if (entry.isDirectory) {
            copyRemoteDirToLocal(src, dst, depth = 0, openRead = openRead)
        } else {
            copyRemoteFileToLocal(src, dst, openRead = openRead)
        }
    } else {
        val children = listDetailed(src)
        if (children != null) {
            copyRemoteDirEntriesToLocal(children, dst, depth = 0, openRead = openRead)
        } else {
            copyRemoteFileToLocal(src, dst, openRead = openRead)
        }
    }
}

private suspend fun ElevatedFS.copyRemoteDirToLocal(
    srcDir: File,
    dstDir: File,
    depth: Int,
    openRead: suspend (String) -> InputStream?
): Boolean {
    if (depth > MAX_FD_COPY_DEPTH) return false
    val children = listDetailed(srcDir) ?: return false
    return copyRemoteDirEntriesToLocal(children, dstDir, depth, openRead)
}

private suspend fun ElevatedFS.copyRemoteDirEntriesToLocal(
    children: List<ElevatedEntry>,
    dstDir: File,
    depth: Int,
    openRead: suspend (String) -> InputStream?
): Boolean {
    if (depth > MAX_FD_COPY_DEPTH) return false
    if (runCatching { Files.isSymbolicLink(dstDir.toPath()) }.getOrDefault(false)) return false
    if (!dstDir.exists() && !dstDir.mkdirs() && !dstDir.isDirectory) return false
    if (!dstDir.isDirectory) return false
    for (child in children) {
        val name = child.file.name
        if (name.isEmpty() || name == "." || name == ".." || name.contains('/') || name.contains('\\')) {
            continue
        }
        val childDst = File(dstDir, name)
        val ok = if (child.isDirectory) {
            copyRemoteDirToLocal(child.file, childDst, depth + 1, openRead)
        } else {
            copyRemoteFileToLocal(child.file, childDst, openRead)
        }
        if (!ok) return false
    }
    return true
}

private suspend fun ElevatedFS.copyRemoteFileToLocal(
    srcFile: File,
    dstFile: File,
    openRead: suspend (String) -> InputStream?
): Boolean {
    if (runCatching { Files.isSymbolicLink(dstFile.toPath()) }.getOrDefault(false)) return false
    val parent = dstFile.parentFile ?: dstFile.absoluteFile.parentFile ?: return false
    if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) return false
    val input = openRead(srcFile.absolutePath) ?: return false
    val part = File(parent, ".${dstFile.name}.${UUID.randomUUID()}.karchiver-fd-part")
    var moved = false
    return try {
        input.use { ins ->
            FileOutputStream(part).use { out ->
                val buf = ByteArray(FD_COPY_BUFFER_SIZE)
                while (true) {
                    val n = ins.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                }
            }
        }
        moved = runCatching {
            Files.move(part.toPath(), dstFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
            true
        }.getOrElse {
            part.renameTo(dstFile)
        }
        moved
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        false
    } finally {
        if (!moved) {
            bestEffort {
                if (Files.exists(part.toPath(), LinkOption.NOFOLLOW_LINKS)) part.delete()
            }
        }
    }
}

internal suspend fun ElevatedFS.copyLocalToRemote(
    src: File,
    dst: File,
    openWrite: suspend (String) -> OutputStream? = { path ->
        openWriteFd(path)?.let { ParcelFileDescriptor.AutoCloseOutputStream(it) }
    }
): Boolean = copyLocalNodeToRemote(src, dst, isRoot = true, depth = 0, openWrite = openWrite)

private suspend fun ElevatedFS.copyLocalNodeToRemote(
    src: File,
    dst: File,
    isRoot: Boolean,
    depth: Int,
    openWrite: suspend (String) -> OutputStream?
): Boolean {
    if (depth > MAX_FD_COPY_DEPTH) return false
    val isLink = runCatching { Files.isSymbolicLink(src.toPath()) }.getOrDefault(false)
    if (isLink) return !isRoot
    if (!src.exists()) return false
    if (src.isDirectory) {
        if (!mkdirs(dst)) return false
        val children = src.listFiles() ?: return false
        for (child in children) {
            val name = child.name
            if (name.isEmpty() || name == "." || name == "..") continue
            if (!copyLocalNodeToRemote(child, File(dst, name), isRoot = false, depth = depth + 1, openWrite = openWrite)) {
                return false
            }
        }
        return true
    }
    dst.parentFile?.let { parent -> mkdirs(parent) }
    val output = openWrite(dst.absolutePath) ?: return false
    return try {
        output.use { out ->
            FileInputStream(src).use { ins ->
                val buf = ByteArray(FD_COPY_BUFFER_SIZE)
                while (true) {
                    val n = ins.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                }
            }
        }
        true
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        false
    }
}
