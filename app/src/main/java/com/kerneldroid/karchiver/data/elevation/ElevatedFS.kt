package com.kerneldroid.karchiver.data.elevation

import android.os.ParcelFileDescriptor
import java.io.File

data class ElevatedEntry(
    val file: File,
    val isDirectory: Boolean,
    val size: Long,
    val modified: Long,
    val mode: Int
)

data class ElevatedScopes(
    val androidData: Boolean = true,
    val systemPaths: Boolean = false,
    val writeAccess: Boolean = true
)

object ElevatedPolicy {
    @Volatile
    private var scopes: ElevatedScopes = ElevatedScopes()

    fun currentScopes(): ElevatedScopes = scopes

    fun update(newScopes: ElevatedScopes) {
        scopes = newScopes
    }
}

private val EXTERNAL_STORAGE_PREFIXES = listOf("/storage/", "/sdcard/", "/mnt/sdcard/")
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

fun isAndroidDataOrObbPath(path: String): Boolean {
    val norm = normalizeElevatedPath(path)
    val isExternal = norm == "/sdcard" || norm == "/mnt/sdcard" ||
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
    if (norm == "/sdcard" || norm == "/mnt/sdcard" ||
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
    suspend fun deleteRecursively(targets: List<File>): Boolean
    suspend fun mkdirs(dir: File): Boolean
    suspend fun chmod(path: File, mode: Int): Boolean
    suspend fun rename(src: File, dst: File): Boolean = false
    suspend fun setLastModified(path: File, millis: Long): Boolean = false
    suspend fun stat(path: String): ElevatedEntry? {
        val target = File(path)
        val parent = target.parentFile ?: return null
        val name = target.name
        if (name.isEmpty()) return null
        return listDetailed(parent)?.firstOrNull { it.file.name == name }
    }
    suspend fun openReadFd(path: String): ParcelFileDescriptor? = null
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
