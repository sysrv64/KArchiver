package com.kerneldroid.karchiver.data

import android.system.Os
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import com.kerneldroid.karchiver.data.archive.TaskManager
import com.kerneldroid.karchiver.data.elevation.ElevatedFS
import com.kerneldroid.karchiver.data.elevation.isAndroidDataOrObbPath
import com.kerneldroid.karchiver.data.elevation.isAndroidSystemPath
import com.kerneldroid.karchiver.data.elevation.ElevatedPolicy
import com.kerneldroid.karchiver.data.elevation.ElevatedScopes
import com.kerneldroid.karchiver.data.elevation.elevatedUidFor
import com.kerneldroid.karchiver.data.elevation.preferredActiveEngine
import com.kerneldroid.karchiver.data.elevation.requireCaps
import com.kerneldroid.karchiver.data.storage.AppVolume
import com.kerneldroid.karchiver.data.storage.SafBridge
import com.kerneldroid.karchiver.data.trash.TRASH_DIR_NAME

data class FileItem(
    val file: File,
    val name: String = file.name,
    val isDirectory: Boolean = file.isDirectory,
    val extension: String = if (file.isDirectory) "" else file.extension.lowercase(),
    val size: Long = if (file.isDirectory) 0 else file.length(),
    val lastModified: Long = file.lastModified(),
    val snippet: String? = null
) {
    val format: FormatInfo = if (isDirectory) FormatInfo.DIRECTORY else FormatRegistry.forExtension(extension)
}

enum class SortBy { NAME, DATE, SIZE, TYPE }

fun isRarArchive(file: File): Boolean = file.extension.lowercase() in setOf("rar", "cbr")

enum class CompressFormat(val extension: String, val label: String, val supportsPassword: Boolean) {
    ZIP("zip", "ZIP", true),
    SEVEN_Z("7z", "7Z", true),
    TAR("tar", "TAR", false),
    TAR_GZ("tar.gz", "TAR.GZ", false),
    TAR_BZ2("tar.bz2", "TAR.BZ2", false),
    TAR_XZ("tar.xz", "TAR.XZ", false),
    TAR_ZST("tar.zst", "TAR.ZST", false),
    RAR("rar", "RAR", true)
}

private val KNOWN_ARCHIVE_SUFFIXES: List<String> = listOf(
    ".tar.gz", ".tar.bz2", ".tar.xz", ".tar.zst", ".tar.lz4",
    ".tar", ".tgz", ".tbz2", ".tbz", ".txz", ".tzst", ".tlz4",
    ".zip", ".cbz", ".7z", ".rar", ".cbr",
    ".gz", ".bz2", ".xz", ".zst", ".lz4"
).sortedByDescending { it.length }

fun nameWithoutArchiveExtension(name: String): String {
    val lower = name.lowercase()
    for (s in KNOWN_ARCHIVE_SUFFIXES) {
        if (lower.endsWith(s) && name.length > s.length) {
            return name.substring(0, name.length - s.length)
        }
    }
    val dot = name.lastIndexOf('.')
    return if (dot > 0 && dot < name.length - 1) name.substring(0, dot) else name
}

fun normalizeArchiveName(raw: String, format: CompressFormat): String {
    val trimmed = raw.trim().trimEnd('.', ' ', '\t')
    if (trimmed.isEmpty()) return "archive." + format.extension
    val lower = trimmed.lowercase()
    var base = trimmed
    var strippedKnown = false
    for (s in KNOWN_ARCHIVE_SUFFIXES) {
        if (lower.endsWith(s) && trimmed.length > s.length) {
            base = trimmed.substring(0, trimmed.length - s.length)
            strippedKnown = true
            break
        }
    }
    if (!strippedKnown) {
        val dot = base.lastIndexOf('.')
        if (dot > 0 && dot < base.length - 1) {
            val tail = base.substring(dot + 1)
            if (tail.length in 1..5 && tail.all { it.isLetterOrDigit() }) {
                base = base.substring(0, dot)
            }
        }
    }
    base = base.trim().trimEnd('.', ' ', '\t')
    if (base.isEmpty()) base = "archive"
    return base + "." + format.extension
}

data class PreviewEntry(
    val name: String,
    val size: Long,
    val isDir: Boolean,
    val encrypted: Boolean,
    val modified: Long = 0,
    val mode: Int = 0
)

data class PreviewListing(
    val entries: List<PreviewEntry>,
    val encrypted: Boolean
)

data class ArchiveContentMatch(
    val name: String,
    val line: Int,
    val snippet: String
)

data class TestFailure(
    val name: String,
    val reason: String
)

data class FileProperties(
    val name: String,
    val path: String,
    val isDir: Boolean,
    val sizeBytes: Long?,
    val modified: Long,
    val mime: String,
    val modeSymbolic: String?,
    val modeOctal: Int?,
    val canModify: Boolean,
    val elevated: Boolean,
    val canEditPermissions: Boolean = canModify,
    val permissionsManagedByAndroid: Boolean = false,
)

data class TestReport(
    val entries: Int,
    val totalSize: Long,
    val failures: List<TestFailure>,
    val passwordRequired: Boolean
) {
    val ok: Boolean get() = failures.isEmpty() && !passwordRequired
}

class FileSystemRepository {

    @Volatile var tempDir: File? = null
    @Volatile var safBridge: SafBridge? = null
    @Volatile var safVolumes: List<AppVolume> = emptyList()
    @Volatile var safAutoFallback: Boolean = true
    @Volatile var safPreferredVolumes: Set<String> = emptySet()
    @Volatile var elevatedScopes: ElevatedScopes? = null

    fun canUseElevatedForPath(path: String, write: Boolean): Boolean =
        com.kerneldroid.karchiver.data.elevation.canUseElevatedForPath(
            path = path,
            write = write,
            scopes = elevatedScopes ?: ElevatedPolicy.currentScopes()
        )

    private suspend fun useSafFirst(dir: File): Boolean {
        if (!safAutoFallback) return false
        val bridge = safBridge ?: return false
        return try {
            bridge.safFirstReady(dir, safVolumes, safPreferredVolumes)
        } catch (_: Exception) {
            false
        }
    }

    suspend fun listDir(
        path: File,
        sortBy: SortBy = SortBy.NAME,
        ascending: Boolean = true,
        foldersFirst: Boolean = true,
        elevated: ElevatedFS? = null,
        elevatedFirst: Boolean = false
    ): List<FileItem> = listDirWithStatus(
        path = path,
        sortBy = sortBy,
        ascending = ascending,
        foldersFirst = foldersFirst,
        elevated = elevated,
        elevatedFirst = elevatedFirst
    ).items

    suspend fun listDirWithStatus(
        path: File,
        sortBy: SortBy = SortBy.NAME,
        ascending: Boolean = true,
        foldersFirst: Boolean = true,
        elevated: ElevatedFS? = null,
        elevatedFirst: Boolean = false,
        elevationMode: String = "off"
    ): DirectoryListingResult = withContext(Dispatchers.IO) {
        val safFirst = useSafFirst(path)
        val scopes = elevatedScopes ?: ElevatedPolicy.currentScopes()
        val effectiveElevated = elevated?.takeIf { canUseElevatedForPath(path.absolutePath, write = false) }
        val isRestrictedAndroidDir = isAndroidDataOrObbPath(path.absolutePath) && !isOwnAppExternalDataPath(path.absolutePath)
        val preferElevated = effectiveElevated != null && (elevatedFirst || isRestrictedAndroidDir)
        var elevatedAttempted = false
        var elevatedSucceeded = false
        var safSucceeded = false
        val listed by lazy { path.listFiles() }

        val elevatedItems: suspend () -> List<FileItem>? = {
            if (effectiveElevated != null) {
                elevatedAttempted = true
                effectiveElevated.listDetailed(path)?.also { elevatedSucceeded = true }?.map { entry ->
                    FileItem(
                        file = entry.file,
                        name = entry.file.name,
                        isDirectory = entry.isDirectory,
                        size = if (entry.isDirectory) 0 else entry.size,
                        lastModified = entry.modified
                    )
                }
            } else {
                null
            }
        }
        val safItems: suspend () -> List<FileItem>? = {
            safItemsFor(path)?.also { safSucceeded = true }
        }

        val raw: List<FileItem>? = if (preferElevated) {
            elevatedItems()
                ?: (if (safFirst) safItems() else null)
                ?: listed?.map { FileItem(it) }
                ?: (if (!safFirst) safItems() else null)
        } else {
            val primary = (if (safFirst) safItems() else null)
                ?: listed?.map { FileItem(it) }
                ?: (if (!safFirst) safItems() else null)
            if (primary == null || (isRestrictedAndroidDir && primary.isEmpty() && !safSucceeded)) {
                elevatedItems() ?: primary
            } else {
                primary
            }
        }

        val ownPkg = com.kerneldroid.karchiver.BuildConfig.APPLICATION_ID
        val onlyOwnPackageVisible = raw != null &&
            (raw.isEmpty() || (raw.size == 1 && raw[0].name == ownPkg))
        val scopedStorageHiddenEmpty = onlyOwnPackageVisible &&
            !safSucceeded &&
            !elevatedSucceeded &&
            isAndroidDataOrObbPath(path.absolutePath) &&
            !isOwnAppExternalDataPath(path.absolutePath)

        val accessIssue = if (raw == null || scopedStorageHiddenEmpty) {
            val probe = probeDirectoryAccess(path)
            classifyDirectoryAccessIssue(
                path = path.absolutePath,
                probe = probe,
                elevationMode = elevationMode,
                scopes = scopes,
                elevatedUid = elevatedUidFor(elevated),
                hasAllFilesPermission = hasAllFilesPermissionSafe(),
                elevatedAttempted = elevatedAttempted
            )
        } else {
            null
        }

        val key: Comparator<FileItem> = when (sortBy) {
            SortBy.NAME -> compareBy { it.name.lowercase() }
            SortBy.DATE -> compareBy { it.lastModified }
            SortBy.SIZE -> compareBy { it.size }
            SortBy.TYPE -> compareBy { it.extension }
        }
        val direction = if (ascending) key else key.reversed()
        val comparator = if (foldersFirst) compareBy<FileItem> { !it.isDirectory }.then(direction) else direction
        val sorted = (raw ?: emptyList()).filter { it.name != TRASH_DIR_NAME }.sortedWith(comparator)
        DirectoryListingResult(items = sorted, accessIssue = accessIssue)
    }

    private fun existsLocalNoFollow(file: File): Boolean =
        runCatching { Files.exists(file.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS) }.getOrElse { file.exists() }

    private suspend fun existsAny(file: File, elevated: ElevatedFS?): Boolean {
        if (existsLocalNoFollow(file)) return true
        if (elevated != null && canUseElevatedForPath(file.absolutePath, write = false)) {
            if (runCatching { elevated.stat(file.absolutePath) }.getOrNull() != null) return true
        }
        return false
    }

    suspend fun delete(files: List<File>, elevated: ElevatedFS? = null): Result<Unit> = withContext(Dispatchers.IO) {
        val pendingSaf = ArrayList<File>()
        runCatching {
            val safTargets = files.filter { existsLocalNoFollow(it) && useSafFirst(it) }
            if (safTargets.isNotEmpty() && !trySafDelete(safTargets)) error("Delete failed")
            val rest = files.filter { it !in safTargets }
            val failed = ArrayList<File>()
            for (f in rest) {
                if (existsLocalNoFollow(f)) {
                    if (!deleteSingle(f)) failed.add(f)
                } else if (existsAny(f, elevated)) {
                    failed.add(f)
                }
            }
            if (failed.isEmpty()) return@runCatching
            pendingSaf.addAll(failed)
            if (elevated == null || !failed.all { canUseElevatedForPath(it.absolutePath, write = true) } || !elevated.deleteRecursively(failed)) {
                error("Delete failed")
            }
            pendingSaf.clear()
        }.recoverCatching { e ->
            val fallback = if (pendingSaf.isNotEmpty()) pendingSaf else files.filter { existsLocalNoFollow(it) }
            if (fallback.isEmpty()) return@recoverCatching
            if (!trySafDelete(fallback)) throw e
        }
    }

    private fun deleteSingle(file: File): Boolean {
        val isSymlink = runCatching { Files.isSymbolicLink(file.toPath()) }.getOrDefault(false)
        if (isSymlink) return runCatching { Files.deleteIfExists(file.toPath()) }.getOrDefault(false)
        return if (file.isDirectory) file.deleteRecursively() else file.delete()
    }

    suspend fun twoPhaseBatchRename(
        pairs: List<Pair<File, File>>,
        elevated: ElevatedFS? = null
    ): Result<List<Pair<File, File>>> = withContext(Dispatchers.IO) {
        if (pairs.isEmpty()) return@withContext Result.success(emptyList())
        runCatching {
            require(pairs.all { (src, dst) -> src.parentFile != null && src.parentFile == dst.parentFile }) {
                "twoPhaseBatchRename requires all pairs to stay within the same parent directory"
            }
            val staged = ArrayList<Triple<File, File, String>>(pairs.size)
            for ((src, dst) in pairs) {
                val tmpName = ".karchiver_batch_${UUID.randomUUID()}"
                val tmpFile = renameFile(src, tmpName, elevated).getOrElse { err ->
                    for ((orig, prevTmp, _) in staged.asReversed()) {
                        runCatching { renameFile(prevTmp, orig.name, elevated) }
                    }
                    throw err
                }
                staged.add(Triple(src, tmpFile, dst.name))
            }
            val done = ArrayList<Pair<File, File>>(staged.size)
            for (idx in staged.indices) {
                val (orig, tmpFile, targetName) = staged[idx]
                val finalFile = renameFile(tmpFile, targetName, elevated).getOrElse { err ->
                    val rollbackTemps = ArrayList<Pair<File, File>>(staged.size)
                    for ((prevOrig, prevFinal) in done) {
                        val rbTmp = ".karchiver_rb_${UUID.randomUUID()}"
                        val movedBack = runCatching { renameFile(prevFinal, rbTmp, elevated).getOrNull() }.getOrNull()
                        if (movedBack != null) rollbackTemps.add(prevOrig to movedBack)
                    }
                    for (rem in idx until staged.size) {
                        val (remOrig, remTmp, _) = staged[rem]
                        rollbackTemps.add(remOrig to remTmp)
                    }
                    for ((origFile, tempFile) in rollbackTemps) {
                        runCatching { renameFile(tempFile, origFile.name, elevated) }
                    }
                    throw err
                }
                done.add(orig to finalFile)
            }
            done
        }
    }

    suspend fun createDirectory(parent: File, name: String, elevated: ElevatedFS? = null): Result<Unit> = withContext(Dispatchers.IO) {
        val dir = File(parent, name)
        if (dir.exists()) return@withContext Result.failure(java.nio.file.FileAlreadyExistsException(dir.absolutePath))
        runCatching {
            if (useSafFirst(parent)) {
                if (safItemsFor(parent)?.any { it.name == name } == true) {
                    throw java.nio.file.FileAlreadyExistsException(dir.absolutePath)
                }
                if (trySafMakeDir(parent, name)) return@runCatching
            }
            if (!dir.mkdirs()) error("Could not create directory")
        }.recoverCatching { e ->
            if (e is java.nio.file.FileAlreadyExistsException || dir.exists()) {
                throw java.nio.file.FileAlreadyExistsException(dir.absolutePath)
            }
            if (elevated != null && canUseElevatedForPath(dir.absolutePath, write = true)) {
                if (runCatching { elevated.stat(dir.absolutePath) }.getOrNull() != null) {
                    throw java.nio.file.FileAlreadyExistsException(dir.absolutePath)
                }
                if (elevated.mkdirs(dir)) return@recoverCatching
            }
            if (safItemsFor(parent)?.any { it.name == name } == true) {
                throw java.nio.file.FileAlreadyExistsException(dir.absolutePath)
            }
            if (!trySafMakeDir(parent, name)) throw e
        }
    }

    suspend fun chmod(path: File, mode: Int, elevated: ElevatedFS? = null): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            require(mode in 0..0x1FF) { "Invalid permission mode" }
            check(!hasEmulatedPermissions(path)) { "Android manages these permissions" }
            val changed = elevated != null && canUseElevatedForPath(path.absolutePath, write = true)
                && elevated.chmod(path, mode)
            val nioPath = path.toPath()
            val requested = PosixFilePermissions.fromString(octalToSymbolicString(mode))
            if (!changed) Files.setPosixFilePermissions(nioPath, requested)
            val actual = runCatching { Files.getPosixFilePermissions(nioPath) }.getOrElse {
                if (!changed) throw it
                null
            }
            check(actual == null || actual == requested) { "Permission mode did not change" }
        }
    }

    suspend fun renameFile(file: File, newName: String, elevated: ElevatedFS? = null): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val trimmed = newName.trim()
            require(trimmed.isNotEmpty()) { "Name is empty" }
            require(!trimmed.contains('/')) { "Name cannot contain a slash" }
            val parent = file.parentFile ?: error("Cannot rename root")
            val target = File(parent, trimmed)
            if (target.absolutePath == file.absolutePath) return@runCatching file
            val isCaseOnly = file.name.equals(trimmed, ignoreCase = true) && file.name != trimmed
            if (existsAny(target, elevated)) {
                val sameUnderlying = if (!isCaseOnly) {
                    false
                } else if (existsLocalNoFollow(target)) {
                    isSameUnderlyingFile(file, target)
                } else if (elevated != null && canUseElevatedForPath(parent.absolutePath, write = false)) {
                    runCatching { elevated.listFiles(parent)?.none { it.name == trimmed } == true }.getOrDefault(false)
                } else {
                    false
                }
                if (!sameUnderlying) error("Already exists")
            }
            if (isCaseOnly) {
                val tmp = uniqueRenameTempSibling(parent)
                if (twoPhaseRename(file, target, tmp) { from, to -> from.renameTo(to) }) {
                    return@runCatching target
                }
                if (elevated != null &&
                    canUseElevatedForPath(file.absolutePath, write = true) &&
                    canUseElevatedForPath(target.absolutePath, write = true) &&
                    twoPhaseRename(file, target, tmp) { from, to -> elevated.rename(from, to) }
                ) {
                    return@runCatching target
                }
                if (trySafRename(file, trimmed)) return@runCatching target
                error("Rename failed")
            }
            if (file.renameTo(target)) return@runCatching target
            if (elevated != null &&
                canUseElevatedForPath(file.absolutePath, write = true) &&
                canUseElevatedForPath(target.absolutePath, write = true) &&
                elevated.rename(file, target)
            ) return@runCatching target
            if (trySafRename(file, trimmed)) return@runCatching target
            error("Rename failed")
        }
    }

    private fun isSameUnderlyingFile(a: File, b: File): Boolean {
        return runCatching { Files.isSameFile(a.toPath(), b.toPath()) }.getOrElse {
            runCatching { a.canonicalFile == b.canonicalFile }.getOrDefault(false)
        }
    }

    private fun uniqueRenameTempSibling(parent: File): File {
        repeat(16) {
            val candidate = File(parent, ".karchiver_rename_${UUID.randomUUID()}")
            if (!candidate.exists()) return candidate
        }
        return File(parent, ".karchiver_rename_${UUID.randomUUID()}_${System.nanoTime()}")
    }

    internal suspend fun twoPhaseRename(
        source: File,
        target: File,
        temp: File,
        mover: suspend (File, File) -> Boolean
    ): Boolean {
        if (!mover(source, temp)) return false
        if (mover(temp, target)) return true
        // Roll back to original name if step 2 fails
        runCatching { mover(temp, source) }
        return false
    }

    suspend fun setLastModified(file: File, millis: Long, elevated: ElevatedFS? = null): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            require(millis >= 0L) { "Invalid timestamp" }
            val path = file.absolutePath
            val needsElevated = isAndroidDataOrObbPath(path) || isAndroidSystemPath(path)
            if (!needsElevated) {
                val nioOk = runCatching {
                    Files.setLastModifiedTime(file.toPath(), java.nio.file.attribute.FileTime.fromMillis(millis))
                    mtimeMatches(file, millis)
                }.getOrDefault(false)
                if (nioOk) return@runCatching
                if (file.setLastModified(millis) && mtimeMatches(file, millis)) return@runCatching
            }
            if (elevated != null && canUseElevatedForPath(path, write = true) && elevated.setLastModified(file, millis)) {
                return@runCatching
            }
            error("Cannot change date here")
        }
    }

    private fun mtimeMatches(file: File, expectedMillis: Long): Boolean {
        val actual = runCatching { Files.getLastModifiedTime(file.toPath()).toMillis() }.getOrNull()
            ?: return false
        return kotlin.math.abs(actual - expectedMillis) <= 2_000L
    }

    private fun hasEmulatedPermissions(file: File): Boolean {
        val path = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
        return path == "/sdcard" || path.startsWith("/sdcard/") ||
            path == "/storage/emulated" || path.startsWith("/storage/emulated/") ||
            (path.startsWith("/storage/") && path != "/storage" && !path.startsWith("/storage/self")) ||
            (path.startsWith("/mnt/user/") && "/emulated/" in path)
    }

    suspend fun loadProperties(
        file: File,
        elevated: Boolean = false,
        elevatedFs: ElevatedFS? = null
    ): FileProperties = withContext(Dispatchers.IO) {
        var isDir = file.isDirectory
        var sizeBytes = if (isDir) dirSizeCapped(file) else file.length().takeIf { file.exists() }
        var modified = file.lastModified()
        var symbolic: String? = null
        var octal: Int? = null
        runCatching {
            val attrs = Files.readAttributes(file.toPath(), java.nio.file.attribute.PosixFileAttributes::class.java)
            symbolic = java.nio.file.attribute.PosixFilePermissions.toString(attrs.permissions())
            octal = posixToOctal(attrs.permissions())
        }
        val allowElevatedRead = elevated && canUseElevatedForPath(file.absolutePath, write = false)
        if (allowElevatedRead && (octal == null || (!file.exists() && modified == 0L))) {
            val parent = file.parentFile
            if (parent != null) {
                val engine: ElevatedFS = elevatedFs ?: preferredActiveEngine()
                val entry = runCatching { engine.listDetailed(parent)?.firstOrNull { it.file.name == file.name } }.getOrNull()
                if (entry != null) {
                    isDir = entry.isDirectory
                    if (!isDir && sizeBytes == null) sizeBytes = entry.size
                    if (modified <= 0L) modified = entry.modified
                    if (octal == null && entry.mode > 0) {
                        val parsedOctal = entry.mode and 0x1FF
                        octal = parsedOctal
                        symbolic = octalToSymbolicString(parsedOctal)
                    }
                }
            }
        }
        val canWriteElevated = elevated && canUseElevatedForPath(file.absolutePath, write = true)
        val ownsFile = runCatching { Os.stat(file.absolutePath).st_uid == Os.getuid() }.getOrDefault(false)
        val managedPermissions = hasEmulatedPermissions(file)
        FileProperties(
            name = file.name.ifEmpty { file.absolutePath },
            path = file.absolutePath,
            isDir = isDir,
            sizeBytes = sizeBytes,
            modified = modified,
            mime = if (isDir) "inode/directory" else FormatRegistry.forExtension(file.extension).mime,
            modeSymbolic = symbolic,
            modeOctal = octal,
            canModify = file.canWrite() || canWriteElevated,
            elevated = elevated,
            canEditPermissions = !managedPermissions && (ownsFile || canWriteElevated),
            permissionsManagedByAndroid = managedPermissions,
        )
    }

    private fun dirSizeCapped(root: File, maxEntries: Int = 50_000): Long? {
        var total = 0L
        var count = 0
        val stack = ArrayDeque<File>()
        stack.add(root)
        while (stack.isNotEmpty()) {
            val dir = stack.removeLast()
            val kids = dir.listFiles() ?: return null
            for (kid in kids) {
                if (++count > maxEntries) return null
                val isSymlink = runCatching { Files.isSymbolicLink(kid.toPath()) }.getOrDefault(false)
                if (isSymlink) continue
                if (kid.isDirectory) stack.add(kid) else total += kid.length()
            }
        }
        return total
    }

    private fun octalToSymbolicString(mode: Int): String {
        val bits = listOf(0x100 to 'r', 0x80 to 'w', 0x40 to 'x', 0x20 to 'r', 0x10 to 'w', 0x8 to 'x', 0x4 to 'r', 0x2 to 'w', 0x1 to 'x')
        return bits.joinToString("") { (mask, c) -> if (mode and mask != 0) c.toString() else "-" }
    }

    private fun posixToOctal(perms: Set<java.nio.file.attribute.PosixFilePermission>): Int {
        var mode = 0
        if (perms.contains(java.nio.file.attribute.PosixFilePermission.OWNER_READ)) mode += 0x100
        if (perms.contains(java.nio.file.attribute.PosixFilePermission.OWNER_WRITE)) mode += 0x80
        if (perms.contains(java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE)) mode += 0x40
        if (perms.contains(java.nio.file.attribute.PosixFilePermission.GROUP_READ)) mode += 0x20
        if (perms.contains(java.nio.file.attribute.PosixFilePermission.GROUP_WRITE)) mode += 0x10
        if (perms.contains(java.nio.file.attribute.PosixFilePermission.GROUP_EXECUTE)) mode += 0x8
        if (perms.contains(java.nio.file.attribute.PosixFilePermission.OTHERS_READ)) mode += 0x4
        if (perms.contains(java.nio.file.attribute.PosixFilePermission.OTHERS_WRITE)) mode += 0x2
        if (perms.contains(java.nio.file.attribute.PosixFilePermission.OTHERS_EXECUTE)) mode += 0x1
        return mode
    }

    suspend fun createFile(parent: File, name: String, elevated: ElevatedFS? = null): Result<Unit> = withContext(Dispatchers.IO) {
        val target = File(parent, name)
        if (target.exists()) return@withContext Result.failure(java.nio.file.FileAlreadyExistsException(target.absolutePath))
        runCatching {
            if (useSafFirst(parent) && trySafCreateFile(parent, name)) return@runCatching
            if (!target.createNewFile()) error("Could not create file")
        }.recoverCatching { e ->
            if (target.exists()) throw java.nio.file.FileAlreadyExistsException(target.absolutePath)
            if (elevated != null && canUseElevatedForPath(target.absolutePath, write = true)) {
                if (runCatching { elevated.stat(target.absolutePath) }.getOrNull() != null) {
                    throw java.nio.file.FileAlreadyExistsException(target.absolutePath)
                }
                val pfd = elevated.openCreateExclusiveFd(target.absolutePath)
                if (pfd != null) {
                    closeQuietly(pfd)
                    return@recoverCatching
                }
                if (elevated.createEmptyFileExclusive(target)) {
                    return@recoverCatching
                }
            }
            if (!trySafCreateFile(parent, name)) throw e
        }
    }

    suspend fun listNames(dir: File, elevated: ElevatedFS? = null): Set<String> = withContext(Dispatchers.IO) {
        if (!dir.isDirectory && elevated == null) return@withContext emptySet()
        runCatching {
            listDir(
                dir,
                SortBy.NAME,
                ascending = true,
                foldersFirst = true,
                elevated = elevated,
                elevatedFirst = elevated != null && !dir.isDirectory
            ).mapTo(HashSet()) { it.name }
        }.getOrDefault(emptySet())
    }


    suspend fun stageForOpen(file: File, elevated: ElevatedFS? = null): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val cache = tempDir ?: error("No cache directory")
            val staging = File(cache, "open").apply { mkdirs() }
            val existing = staging.listFiles()
            if (existing != null && existing.size > 40) existing.forEach { it.deleteRecursively() }
            val dest = File(staging, file.name.ifEmpty { "file" })
            if (dest.exists() && !dest.delete()) error("Could not stage file")
            if (file.canRead()) {
                file.inputStream().use { input -> dest.outputStream().use { input.copyTo(it) } }
                return@runCatching dest
            }
            val engine = elevated?.takeIf { canUseElevatedForPath(file.absolutePath, write = false) }
                ?: error("Needs elevated access")
            var copied = engine.copyInto(file, dest) && dest.exists()
            if (!copied) {
                val pfd = engine.openReadFd(file.absolutePath)
                if (pfd != null) {
                    android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input ->
                        dest.outputStream().use { input.copyTo(it) }
                    }
                    copied = dest.exists()
                }
            }
            if (!copied) error("Could not read file")
            dest
        }
    }

    private fun canonicalPathSafe(file: File): String =
        runCatching { file.canonicalPath }.getOrElse { file.absolutePath }

    private fun isDescendantOrSameDir(sourceDir: File, dest: File): Boolean {
        if (!sourceDir.isDirectory) return false
        val srcCanon = canonicalPathSafe(sourceDir)
        val dstCanon = canonicalPathSafe(dest)
        return dstCanon == srcCanon || dstCanon.startsWith(srcCanon + File.separator)
    }

    private fun validateCopyPlan(plan: List<CopyItem>, destDir: File): List<CopyItem> {
        val filtered = ArrayList<CopyItem>(plan.size)
        for (item in plan) {
            val dst = File(destDir, item.destName)
            if (canonicalPathSafe(item.source) == canonicalPathSafe(dst)) {
                continue
            }
            if (isDescendantOrSameDir(item.source, dst)) {
                throw IllegalArgumentException("Cannot copy or move a folder into itself: ${item.source.name}")
            }
            filtered.add(item)
        }
        return filtered
    }

    private fun tryAtomicMove(src: File, dst: File): Boolean {
        val parent = dst.parentFile ?: dst.absoluteFile.parentFile
        parent?.mkdirs()
        if (!dst.exists() && src.renameTo(dst)) return true
        return runCatching {
            val sameStore = parent != null && Files.getFileStore(src.toPath()) == Files.getFileStore(parent.toPath())
            if (!sameStore) return false
            if (dst.exists() && dst.isDirectory && dst.listFiles()?.isNotEmpty() == true) return false
            Files.move(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING)
            true
        }.getOrDefault(false)
    }

    private suspend fun tryElevatedCopyOrMove(
        plan: List<CopyItem>,
        destDir: File,
        move: Boolean,
        elevated: ElevatedFS?
    ): Boolean {
        if (elevated == null) return false
        if (!canUseElevatedForPath(destDir.absolutePath, write = true)) return false
        if (move && !plan.all { canUseElevatedForPath(it.source.absolutePath, write = true) }) return false
        if (!move && !plan.all { it.source.canRead() || canUseElevatedForPath(it.source.absolutePath, write = false) }) return false
        elevated.mkdirs(destDir)
        for (item in plan) {
            val dst = File(destDir, item.destName)
            val dstExists = dst.exists() || runCatching { elevated.stat(dst.absolutePath) }.getOrNull() != null
            if (move && !dstExists && elevated.rename(item.source, dst)) {
                continue
            }
            if (!elevated.copyInto(item.source, dst)) {
                return false
            }
            if (move && !elevated.deleteRecursively(listOf(item.source))) {
                return false
            }
        }
        return true
    }

    suspend fun copy(
        sources: List<File>,
        destDir: File,
        policy: ConflictPolicy = ConflictPolicy.REPLACE,
        existingNames: Set<String>? = null,
        elevated: ElevatedFS? = null
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val present = existingNames ?: listNames(destDir, elevated)
        val rawPlan = buildCopyPlan(sources, present, policy)
        val plan = try {
            validateCopyPlan(rawPlan, destDir)
        } catch (e: Exception) {
            return@withContext Result.failure(e)
        }
        if (plan.isEmpty()) return@withContext Result.success(Unit)
        runCatching {
            if (useSafFirst(destDir) && trySafCopy(plan, destDir, move = false)) return@runCatching
            nativeCopy(plan, destDir)
        }.recoverCatching { e ->
            if (tryElevatedCopyOrMove(plan, destDir, move = false, elevated = elevated)) return@recoverCatching
            if (!trySafCopy(plan, destDir, move = false)) throw e
        }
    }

    suspend fun cut(
        sources: List<File>,
        destDir: File,
        policy: ConflictPolicy = ConflictPolicy.REPLACE,
        existingNames: Set<String>? = null,
        elevated: ElevatedFS? = null
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val present = existingNames ?: listNames(destDir, elevated)
        val rawPlan = buildCopyPlan(sources, present, policy)
        val plan = try {
            validateCopyPlan(rawPlan, destDir)
        } catch (e: Exception) {
            return@withContext Result.failure(e)
        }
        if (plan.isEmpty()) return@withContext Result.success(Unit)
        val pending = ArrayList<CopyItem>(plan)
        runCatching {
            if (useSafFirst(destDir) && trySafCopy(pending, destDir, move = true)) {
                pending.clear()
                return@runCatching
            }
            val notMoved = ArrayList<CopyItem>()
            for (item in pending) {
                val dst = File(destDir, item.destName)
                if (!tryAtomicMove(item.source, dst)) {
                    notMoved.add(item)
                }
            }
            pending.clear()
            pending.addAll(notMoved)
            if (pending.isNotEmpty()) {
                nativeCopy(pending, destDir)
                val failedDeletes = ArrayList<CopyItem>()
                for (item in pending) {
                    if (existsLocalNoFollow(item.source) && !deleteSingle(item.source)) {
                        failedDeletes.add(item)
                    }
                }
                pending.clear()
                pending.addAll(failedDeletes)
                if (pending.isNotEmpty()) error("Delete failed")
            }
        }.recoverCatching { e ->
            if (pending.isEmpty()) return@recoverCatching
            if (tryElevatedCopyOrMove(pending, destDir, move = true, elevated = elevated)) return@recoverCatching
            if (!trySafCopy(pending, destDir, move = true)) throw e
        }
    }

    suspend fun copyExact(src: File, dst: File, elevated: ElevatedFS? = null): Result<Unit> = withContext(Dispatchers.IO) {
        val parent = dst.parentFile ?: return@withContext Result.failure(IllegalArgumentException("No parent directory"))
        val plan = try {
            validateCopyPlan(listOf(CopyItem(src, dst.name)), parent)
        } catch (e: Exception) {
            return@withContext Result.failure(e)
        }
        if (plan.isEmpty()) return@withContext Result.success(Unit)
        runCatching {
            if (useSafFirst(parent) && trySafCopy(plan, parent, move = false)) return@runCatching
            nativeCopy(plan, parent)
        }.recoverCatching { e ->
            if (tryElevatedCopyOrMove(plan, parent, move = false, elevated = elevated)) return@recoverCatching
            if (!trySafCopy(plan, parent, move = false)) throw e
        }
    }

    suspend fun moveExact(src: File, dst: File, elevated: ElevatedFS? = null): Result<Unit> = withContext(Dispatchers.IO) {
        val parent = dst.parentFile ?: return@withContext Result.failure(IllegalArgumentException("No parent directory"))
        val plan = try {
            validateCopyPlan(listOf(CopyItem(src, dst.name)), parent)
        } catch (e: Exception) {
            return@withContext Result.failure(e)
        }
        if (plan.isEmpty()) return@withContext Result.success(Unit)
        var moved = false
        runCatching {
            if (useSafFirst(parent) && trySafCopy(plan, parent, move = true)) {
                moved = true
                return@runCatching
            }
            if (!tryAtomicMove(src, dst)) {
                nativeCopy(plan, parent)
                nativeDelete(listOf(src))
            }
            moved = true
        }.recoverCatching { e ->
            if (moved) return@recoverCatching
            if (tryElevatedCopyOrMove(plan, parent, move = true, elevated = elevated)) return@recoverCatching
            if (!trySafCopy(plan, parent, move = true)) throw e
        }
    }

    private fun nativeCopy(plan: List<CopyItem>, destDir: File) {
        destDir.mkdirs()
        plan.forEach { item ->
            val dst = File(destDir, item.destName)
            if (item.source.isDirectory) {
                if (!item.source.copyRecursively(dst, overwrite = true)) error("Copy failed")
            } else {
                transactionalCopy(item.source, dst)
            }
        }
    }

    private fun transactionalCopy(src: File, dst: File) {
        val parent = dst.parentFile ?: dst.absoluteFile.parentFile
        parent?.mkdirs()
        val part = File(parent, ".${dst.name}.${UUID.randomUUID()}.karchiver-part")
        try {
            Files.copy(src.toPath(), part.toPath(), StandardCopyOption.REPLACE_EXISTING)
            Files.move(part.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } finally {
            try {
                if (part.exists()) part.delete()
            } catch (_: Exception) {
            }
        }
    }

    private fun nativeDelete(sources: List<File>) {
        val failed = sources.filter { it.exists() && !deleteSingle(it) }
        if (failed.isNotEmpty()) error("Delete failed")
    }

    private suspend fun safItemsFor(dir: File): List<FileItem>? {
        if (!safAutoFallback) return null
        val bridge = safBridge ?: return null
        return try {
            bridge.itemsFor(dir, safVolumes)
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun trySafDelete(files: List<File>): Boolean {
        if (!safAutoFallback) return false
        val bridge = safBridge ?: return false
        return try {
            bridge.deleteTargets(files, safVolumes)
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun trySafRename(file: File, newName: String): Boolean {
        if (!safAutoFallback) return false
        val bridge = safBridge ?: return false
        return try {
            bridge.rename(file, newName, safVolumes)
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun trySafMakeDir(parent: File, name: String): Boolean {
        if (!safAutoFallback) return false
        val bridge = safBridge ?: return false
        return try {
            bridge.makeDir(parent, name, safVolumes)
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun trySafCreateFile(parent: File, name: String): Boolean {
        if (!safAutoFallback) return false
        val bridge = safBridge ?: return false
        return try {
            bridge.createFile(parent, name, safVolumes)
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun trySafCopy(plan: List<CopyItem>, destDir: File, move: Boolean): Boolean {
        if (!safAutoFallback) return false
        val bridge = safBridge ?: return false
        return try {
            bridge.copyInTree(plan, destDir, move, safVolumes)
        } catch (_: Exception) {
            false
        }
    }

    suspend fun compress(
        sources: List<File>,
        dest: File,
        format: CompressFormat = CompressFormat.ZIP,
        password: String? = null,
        taskId: Long = 0L,
        level: Int = -1,
        encryptHeader: Boolean = true,
        splitSizeBytes: Long = 0L,
        elevated: ElevatedFS? = null,
        passwordChars: CharArray? = null
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val fixed = File(dest.parentFile, normalizeArchiveName(dest.name, format))
        val bridge = if (safAutoFallback) safBridge else null
        val tmp = tempDir
        val stagingDirs = ArrayList<File>(2)
        try {
        var elevatedStageDir: File? = null
        var safStageDir: File? = null
        var sourcesStagedByElevated = false
        var effectiveSources = sources
        var outFile = fixed
        var destViaSaf = false
        var destViaElevated = false
        if (elevated != null && tmp != null) {
            val needElevatedSrc = sources.any { !it.canRead() && canUseElevatedForPath(it.absolutePath, write = false) }
            if (needElevatedSrc) {
                tmp.mkdirs()
                val dir = File(tmp, "elevated-compress-" + System.nanoTime()).apply { mkdirs() }
                elevatedStageDir = dir
                stagingDirs.add(dir)
                val staged = ArrayList<File>(sources.size)
                var ok = true
                TaskManager.withStaging(taskId) {
                    for (srcFile in sources) {
                        if (srcFile.canRead()) {
                            staged.add(srcFile)
                        } else if (canUseElevatedForPath(srcFile.absolutePath, write = false)) {
                            val dstStage = File(dir, srcFile.name)
                            if (elevated.copyInto(srcFile, dstStage) && dstStage.exists()) {
                                staged.add(dstStage)
                            } else {
                                ok = false
                                break
                            }
                        } else {
                            ok = false
                            break
                        }
                    }
                }
                if (ok) {
                    effectiveSources = staged
                    sourcesStagedByElevated = true
                }
            }
            val destParent = fixed.parentFile
            if (destParent != null && !destParent.canWrite() && canUseElevatedForPath(fixed.absolutePath, write = true)) {
                val dir = elevatedStageDir ?: File(tmp, "elevated-compress-" + System.nanoTime()).apply {
                    tmp.mkdirs()
                    mkdirs()
                    elevatedStageDir = this
                    stagingDirs.add(this)
                }
                val outDir = File(dir, "out").apply { mkdirs() }
                outFile = File(outDir, fixed.name)
                destViaElevated = true
            }
        }
        if (bridge != null && tmp != null) {
            try {
                if (!sourcesStagedByElevated && sources.any { bridge.needsStaging(it) }) {
                    tmp.mkdirs()
                    val root = File(tmp, "saf-compress-" + System.nanoTime()).apply { mkdirs() }
                    safStageDir = root
                    stagingDirs.add(root)
                    val staged = ArrayList<File>(sources.size)
                    var stagedOk = true
                    TaskManager.withStaging(taskId) {
                        for (src in sources) {
                            if (!bridge.needsStaging(src)) {
                                staged.add(src)
                                continue
                            }
                            val one = bridge.stageInTree(src, safVolumes, root)
                            if (one == null) {
                                stagedOk = false
                                break
                            }
                            staged.add(one)
                        }
                    }
                    if (stagedOk) effectiveSources = staged
                }
                val destParent = fixed.parentFile
                if (!destViaElevated && destParent != null && !destParent.canWrite() && bridge.hasGrantFor(destParent, safVolumes)) {
                    val dir = safStageDir ?: File(tmp, "saf-compress-" + System.nanoTime()).apply {
                        tmp.mkdirs()
                        mkdirs()
                        safStageDir = this
                        stagingDirs.add(this)
                    }
                    val outDir = File(dir, "out").apply { mkdirs() }
                    outFile = File(outDir, fixed.name)
                    destViaSaf = true
                }
            } catch (_: Exception) {
                if (!sourcesStagedByElevated) effectiveSources = sources
                if (!destViaElevated) outFile = fixed
                destViaSaf = false
            }
        }
        val hasPassword = (passwordChars != null && passwordChars.isNotEmpty()) || !password.isNullOrEmpty()
        val result = runCatching {
            if (!RustBridge.isLoaded()) {
                if (hasPassword) error("Password protection requires the native engine")
                if (format != CompressFormat.ZIP) error("Native engine required for " + format.label)
                fallbackZip(effectiveSources, outFile)
            } else {
                val srcPaths = effectiveSources.map { it.absolutePath }.toTypedArray()
                val code = if (splitSizeBytes > 0L) {
                    withWipedPasswordSource(password, passwordChars) {
                        RustBridge.compressWithFullOptions(taskId, srcPaths, outFile.absolutePath, level, it, encryptHeader, splitSizeBytes)
                    }
                } else if (!hasPassword) {
                    RustBridge.compress(taskId, srcPaths, outFile.absolutePath, level)
                } else {
                    withWipedPasswordSource(password, passwordChars) {
                        RustBridge.compressWithPasswordOptions(taskId, srcPaths, outFile.absolutePath, level, it, encryptHeader)
                    }
                }
                if (code != RustBridge.CODE_OK) error("Rust compress failed code=$code")
            }
        }
        val producedFiles: List<File> = if (result.isSuccess && (destViaElevated || destViaSaf)) {
            if (outFile.exists()) {
                listOf(outFile)
            } else {
                val prefix = outFile.name + "."
                outFile.parentFile?.listFiles()
                    ?.filter { it.isFile && it.name.startsWith(prefix) }
                    ?.sortedBy { it.name }
                    .orEmpty()
            }
        } else {
            emptyList()
        }
        val final = if (result.isSuccess && destViaElevated && elevated != null) {
            val destParent = fixed.parentFile
            val pushed = if (producedFiles.isEmpty() || destParent == null) false else TaskManager.withStaging(taskId) {
                runCatching {
                    elevated.mkdirs(destParent)
                    producedFiles.all { f -> elevated.copyInto(f, File(destParent, f.name)) }
                }.getOrDefault(false)
            }
            if (pushed) Result.success(Unit) else Result.failure(Exception("Could not write file"))
        } else if (result.isSuccess && destViaSaf) {
            val destParent = fixed.parentFile
            val pushed = if (bridge == null || destParent == null || producedFiles.isEmpty()) false else TaskManager.withStaging(taskId) {
                try {
                    val items = producedFiles.map { f -> CopyItem(f, f.name) }
                    bridge.copyInTree(items, destParent, false, safVolumes)
                } catch (_: Exception) {
                    false
                }
            }
            if (pushed) Result.success(Unit) else Result.failure(Exception("Could not write file"))
        } else {
            result
        }
        final
        } finally {
            for (dir in stagingDirs) {
                runCatching { dir.deleteRecursively() }
            }
        }
    }

    private fun isNonRetryableArchiveError(e: Throwable): Boolean {
        if (e is CancellationException) return true
        val msg = e.message.orEmpty()
        return msg.contains("wrong password", ignoreCase = true) ||
            msg.contains("password required", ignoreCase = true) ||
            msg.contains("cancel", ignoreCase = true) ||
            msg.contains("code=${RustBridge.CODE_CANCELLED}", ignoreCase = true) ||
            msg.contains("limit", ignoreCase = true) ||
            msg.contains("ratio", ignoreCase = true) ||
            msg.contains("bomb", ignoreCase = true) ||
            msg.contains("security", ignoreCase = true) ||
            msg.contains("unsupported", ignoreCase = true) ||
            msg.contains("invalid archive", ignoreCase = true) ||
            msg.contains("corrupt", ignoreCase = true) ||
            msg.contains("crc", ignoreCase = true) ||
            msg.contains("hmac", ignoreCase = true) ||
            msg.contains("no space", ignoreCase = true) ||
            msg.contains("enospc", ignoreCase = true) ||
            msg.contains("deflate64", ignoreCase = true)
    }

    suspend fun extract(
        archive: File,
        destDir: File,
        password: String? = null,
        elevated: ElevatedFS? = null,
        elevationMode: String = "off",
        onlyNames: List<String>? = null,
        taskId: Long = 0L,
        relaxLimits: Boolean = false,
        passwordChars: CharArray? = null
    ): Result<Unit> = withContext(Dispatchers.IO) {
        if (onlyNames != null && onlyNames.isEmpty()) return@withContext Result.success(Unit)
        runCatching {
            normalExtract(archive, destDir, password, onlyNames, taskId, relaxLimits, passwordChars)
        }.recoverCatching { e ->
            if (isNonRetryableArchiveError(e)) throw e
            if (onlyNames == null && !relaxLimits && tryPfdExtract(archive, destDir, password, taskId, passwordChars)) return@recoverCatching
            if (trySafExtract(archive, destDir, password, onlyNames, taskId, relaxLimits, passwordChars)) return@recoverCatching
            val eng = elevated ?: throw e
            val needElevatedRead = !archive.canRead()
            val needElevatedWrite = !(destDir.canWrite() || (!destDir.exists() && destDir.parentFile?.canWrite() == true))
            if (!needElevatedRead && !needElevatedWrite) throw e
            extractElevated(archive, destDir, password, eng, elevationMode, onlyNames, taskId, relaxLimits, passwordChars).getOrThrow()
        }
    }

    private suspend fun tryPfdExtract(
        archive: File,
        destDir: File,
        password: String?,
        taskId: Long = 0L,
        passwordChars: CharArray? = null
    ): Boolean {
        if (!safAutoFallback) return false
        val bridge = safBridge ?: return false
        if (!RustBridge.isLoaded()) return false
        val destWritable = try { destDir.canWrite() } catch (_: Exception) { false }
        if (!destWritable) return false
        val archiveReadable = try { archive.canRead() } catch (_: Exception) { false }
        if (archiveReadable) return false
        val pfd = bridge.openReadFdFor(archive, safVolumes) ?: return false
        val hasPassword = (passwordChars != null && passwordChars.isNotEmpty()) || !password.isNullOrEmpty()
        return try {
            val code = if (!hasPassword) {
                RustBridge.extractFd(taskId, pfd.fd, destDir.absolutePath, archive.name)
            } else {
                withWipedPasswordSource(password, passwordChars) { RustBridge.extractWithPasswordFd(taskId, pfd.fd, destDir.absolutePath, it, archive.name) }
            }
            if (code == RustBridge.CODE_CANCELLED) throw CancellationException("Cancelled")
            code == RustBridge.CODE_OK
        } catch (e: Exception) {
            if (isNonRetryableArchiveError(e)) throw e
            false
        } finally {
            closeQuietly(pfd)
        }
    }

    private suspend fun trySafExtract(
        archive: File,
        destDir: File,
        password: String?,
        onlyNames: List<String>? = null,
        taskId: Long = 0L,
        relaxLimits: Boolean = false,
        passwordChars: CharArray? = null
    ): Boolean {
        if (!safAutoFallback) return false
        val bridge = safBridge ?: return false
        val tmp = tempDir ?: return false
        val archiveReadable = runCatching { archive.canRead() }.getOrDefault(false)
        val destWritable = runCatching { destDir.canWrite() || (!destDir.exists() && destDir.parentFile?.canWrite() == true) }.getOrDefault(false)
        if (archiveReadable && destWritable) return false
        if (!destWritable && !bridge.hasGrantFor(destDir, safVolumes)) return false
        if (!archiveReadable && !bridge.hasGrantFor(archive, safVolumes)) return false
        return try {
            tmp.mkdirs()
            val staging = File(tmp, "saf-extract-" + System.nanoTime())
            staging.mkdirs()
            if (!staging.isDirectory) return false
            try {
                val effective = TaskManager.withStaging(taskId) {
                    bridge.stageArchiveIn(archive, safVolumes, staging)
                } ?: archive
                if (destDir.canWrite()) {
                    try {
                        normalExtract(effective, destDir, password, onlyNames, taskId, relaxLimits, passwordChars)
                        true
                    } catch (e: Exception) {
                        if (isNonRetryableArchiveError(e)) throw e
                        false
                    }
                } else {
                    val work = File(staging, "out")
                    work.mkdirs()
                    if (!work.isDirectory) return false
                    try {
                        normalExtract(effective, work, password, onlyNames, taskId, relaxLimits, passwordChars)
                    } catch (e: Exception) {
                        if (isNonRetryableArchiveError(e)) throw e
                        return false
                    }
                    TaskManager.withStaging(taskId) {
                        bridge.copyStagedOut(work, destDir, safVolumes)
                    }
                }
            } finally {
                try {
                    staging.deleteRecursively()
                } catch (_: Exception) {
                }
            }
        } catch (e: Exception) {
            if (isNonRetryableArchiveError(e)) throw e
            false
        }
    }

    private fun normalExtract(
        archive: File,
        destDir: File,
        password: String?,
        onlyNames: List<String>? = null,
        taskId: Long = 0L,
        relaxLimits: Boolean = false,
        passwordChars: CharArray? = null
    ) {
        destDir.mkdirs()
        if (onlyNames != null) {
            extractFilteredLocal(archive, onlyNames, destDir, password, taskId, relaxLimits, passwordChars)
            return
        }
        val hasPassword = (passwordChars != null && passwordChars.isNotEmpty()) || !password.isNullOrEmpty()
        if (!RustBridge.isLoaded()) {
            if (hasPassword) error("Password protection requires the native engine")
            fallbackUnzip(archive, destDir)
        } else {
            val code = if (relaxLimits) {
                withWipedPasswordSource(password, passwordChars) {
                    RustBridge.extractWithLimits(archive.absolutePath, destDir.absolutePath, it, taskId, true)
                }
            } else if (!hasPassword) {
                RustBridge.extract(taskId, archive.absolutePath, destDir.absolutePath)
            } else {
                withWipedPasswordSource(password, passwordChars) { RustBridge.extractWithPassword(taskId, archive.absolutePath, destDir.absolutePath, it) }
            }
            if (code != RustBridge.CODE_OK) error("Rust extract failed code=$code")
        }
    }

    private suspend fun extractElevated(
        archive: File,
        destDir: File,
        password: String?,
        eng: ElevatedFS,
        mode: String,
        onlyNames: List<String>? = null,
        taskId: Long = 0L,
        relaxLimits: Boolean = false,
        passwordChars: CharArray? = null
    ): Result<Unit> {
        var stagedOut: File? = null
        try {
            val needElevatedRead = !archive.canRead()
            val destDirectlyWritable = destDir.canWrite() || (!destDir.exists() && destDir.parentFile?.canWrite() == true)
            if (needElevatedRead && !canUseElevatedForPath(archive.absolutePath, write = false)) {
                error("Elevated read access is disabled for this path")
            }
            if (!destDirectlyWritable && !canUseElevatedForPath(destDir.absolutePath, write = true)) {
                error("Elevated write access is disabled for this path")
            }
            if (needElevatedRead) {
                requireCaps(archive, mode, elevatedUidFor(eng))
            }
            if (!RustBridge.isLoaded()) error("Native engine required")
            val effectiveDest = if (destDirectlyWritable) {
                destDir
            } else {
                val tmp = tempDir ?: error("No temp dir")
                tmp.mkdirs()
                File(tmp, "elevated-out-" + UUID.randomUUID()).apply { mkdirs() }.also { stagedOut = it }
            }
            val hasPassword = (passwordChars != null && passwordChars.isNotEmpty()) || !password.isNullOrEmpty()
            if (!needElevatedRead) {
                normalExtract(archive, effectiveDest, password, onlyNames, taskId, relaxLimits, passwordChars)
            } else {
                var extractedViaFd = false
                val pfd = eng.openReadFd(archive.absolutePath)
                if (pfd != null) {
                    try {
                        if (onlyNames == null && !relaxLimits) {
                            val code = if (!hasPassword) {
                                RustBridge.extractFd(taskId, pfd.fd, effectiveDest.absolutePath, archive.name)
                            } else {
                                withWipedPasswordSource(password, passwordChars) { RustBridge.extractWithPasswordFd(taskId, pfd.fd, effectiveDest.absolutePath, it, archive.name) }
                            }
                            if (code != RustBridge.CODE_OK) error("Rust extract failed code=$code")
                            extractedViaFd = true
                        } else {
                            val staged = TaskManager.withStaging(taskId) {
                                stagePfd(pfd, tempDir ?: error("No temp dir"), "elevated-" + UUID.randomUUID() + "-" + archive.name)
                            }
                            if (staged != null) {
                                try {
                                    normalExtract(staged, effectiveDest, password, onlyNames, taskId, relaxLimits, passwordChars)
                                    extractedViaFd = true
                                } finally {
                                    runCatching { staged.delete() }
                                }
                            }
                        }
                    } catch (e: Exception) {
                        if (isNonRetryableArchiveError(e)) throw e
                    } finally {
                        closeQuietly(pfd)
                    }
                }
                if (!extractedViaFd) {
                    val tmp = tempDir ?: error("No temp dir")
                    tmp.mkdirs()
                    val staged = File(tmp, "elevated-" + UUID.randomUUID() + "-" + archive.name)
                    val copiedIn = TaskManager.withStaging(taskId) { eng.copyInto(archive, staged) }
                    if (!copiedIn) error("Cannot read file")
                    try {
                        normalExtract(staged, effectiveDest, password, onlyNames, taskId, relaxLimits, passwordChars)
                    } finally {
                        runCatching { staged.delete() }
                    }
                }
            }
            val outDir = stagedOut
            if (outDir != null) {
                TaskManager.withStaging(taskId) {
                    eng.mkdirs(destDir)
                    val kids = outDir.listFiles().orEmpty()
                    for (kid in kids) {
                        val target = File(destDir, kid.name)
                        if (!eng.copyInto(kid, target)) error("Could not copy extracted files to destination")
                    }
                }
            }
            return Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return Result.failure(e)
        } finally {
            runCatching { stagedOut?.deleteRecursively() }
        }
    }

    private fun stagePfd(pfd: android.os.ParcelFileDescriptor, dir: File, name: String): File? = try {
        dir.mkdirs()
        val out = File(dir, name)
        java.io.FileInputStream(pfd.fileDescriptor).use { input ->
            out.outputStream().use { output -> input.copyTo(output) }
        }
        out
    } catch (_: Exception) {
        null
    }

    private fun closeQuietly(pfd: android.os.ParcelFileDescriptor) {
        try {
            pfd.close()
        } catch (_: Exception) {
        }
    }

    suspend fun previewArchive(
        archive: File,
        password: String? = null,
        elevated: ElevatedFS? = null,
        elevationMode: String = "off"
    ): Result<PreviewListing> = withContext(Dispatchers.IO) {
        runCatching {
            normalPreview(archive, password)
        }.recoverCatching { e ->
            if (isNonRetryableArchiveError(e)) throw e
            tryPfdPreview(archive, password)?.let { return@recoverCatching it }
            val eng = elevated ?: throw e
            if (archive.canRead()) throw e
            previewElevated(archive, password, eng, elevationMode).getOrThrow()
        }
    }

    private suspend fun tryPfdPreview(archive: File, password: String?): PreviewListing? {
        if (!safAutoFallback) return null
        val bridge = safBridge ?: return null
        if (!RustBridge.isLoaded()) return null
        val archiveReadable = try { archive.canRead() } catch (_: Exception) { false }
        if (archiveReadable) return null
        val pfd = bridge.openReadFdFor(archive, safVolumes) ?: return null
        return try {
            val json = if (password.isNullOrEmpty()) {
                RustBridge.listArchiveDetailedFd(pfd.fd, archive.name)
            } else {
                withWipedPassword(password) { RustBridge.listArchiveDetailedWithPasswordFd(pfd.fd, it, archive.name) }
            }
            parsePreviewJson(json)
        } catch (e: Exception) {
            if (isNonRetryableArchiveError(e)) throw e
            null
        } finally {
            closeQuietly(pfd)
        }
    }

    private fun normalPreview(archive: File, password: String?): PreviewListing {
        if (!RustBridge.isLoaded()) {
            return fallbackPreview(archive)
        }
        val json = if (password.isNullOrEmpty()) {
            RustBridge.listArchiveDetailed(archive.absolutePath)
        } else {
            withWipedPassword(password) { RustBridge.listArchiveDetailedWithPassword(archive.absolutePath, it) }
        }
        return parsePreviewJson(json)
    }

    private suspend fun previewElevated(
        archive: File,
        password: String?,
        eng: ElevatedFS,
        mode: String
    ): Result<PreviewListing> {
        return try {
            if (!canUseElevatedForPath(archive.absolutePath, write = false)) {
                error("Elevated read access is disabled for this path")
            }
            requireCaps(archive, mode, elevatedUidFor(eng))
            if (!RustBridge.isLoaded()) error("Native engine required")
            val pfd = eng.openReadFd(archive.absolutePath)
            var fdOut: PreviewListing? = null
            if (pfd != null) {
                try {
                    val json = if (password.isNullOrEmpty()) {
                        RustBridge.listArchiveDetailedFd(pfd.fd, archive.name)
                    } else {
                        withWipedPassword(password) { RustBridge.listArchiveDetailedWithPasswordFd(pfd.fd, it, archive.name) }
                    }
                    fdOut = parsePreviewJson(json)
                } catch (e: Exception) {
                    if (isNonRetryableArchiveError(e)) throw e
                } finally {
                    closeQuietly(pfd)
                }
            }
            val out: PreviewListing = fdOut ?: run {
                val tmp = tempDir ?: error("No temp dir")
                tmp.mkdirs()
                val staged = File(tmp, "elevated-" + UUID.randomUUID() + "-" + archive.name)
                if (!eng.copyInto(archive, staged)) error("Cannot read file")
                try {
                    normalPreview(staged, password)
                } finally {
                    runCatching { staged.delete() }
                }
            }
            Result.success(out)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun searchArchiveContent(
        archive: File,
        needle: String,
        caseSensitive: Boolean,
        maxBytes: Long,
        elevated: ElevatedFS? = null
    ): Result<List<ArchiveContentMatch>> = withContext(Dispatchers.IO) {
        runCatching {
            normalSearchArchiveContent(archive, needle, caseSensitive, maxBytes)
        }.recoverCatching { e ->
            if (isNonRetryableArchiveError(e)) throw e
            tryPfdSearchArchiveContent(archive, needle, caseSensitive, maxBytes)?.let { return@recoverCatching it }
            val eng = elevated ?: throw e
            if (archive.canRead() || !canUseElevatedForPath(archive.absolutePath, write = false)) throw e
            if (!RustBridge.isLoaded()) throw e
            val pfd = eng.openReadFd(archive.absolutePath)
            if (pfd != null) {
                try {
                    return@recoverCatching parseSearchJson(
                        withWipedPassword("") { RustBridge.searchArchiveContentFd(pfd.fd, needle, caseSensitive, maxBytes, it, archive.name) }
                    )
                } catch (fdErr: Exception) {
                    if (isNonRetryableArchiveError(fdErr)) throw fdErr
                } finally {
                    closeQuietly(pfd)
                }
            }
            val tmp = tempDir ?: throw e
            tmp.mkdirs()
            val staged = File(tmp, "elevated-search-" + UUID.randomUUID() + "-" + archive.name)
            if (!eng.copyInto(archive, staged)) throw e
            try {
                normalSearchArchiveContent(staged, needle, caseSensitive, maxBytes)
            } finally {
                runCatching { staged.delete() }
            }
        }
    }

    private fun normalSearchArchiveContent(
        archive: File,
        needle: String,
        caseSensitive: Boolean,
        maxBytes: Long
    ): List<ArchiveContentMatch> {
        if (!RustBridge.isLoaded()) error("Native engine required")
        val json = withWipedPassword("") { RustBridge.searchArchiveContent(archive.absolutePath, needle, caseSensitive, maxBytes, it) }
        return parseSearchJson(json)
    }

    private suspend fun tryPfdSearchArchiveContent(
        archive: File,
        needle: String,
        caseSensitive: Boolean,
        maxBytes: Long
    ): List<ArchiveContentMatch>? {
        if (!safAutoFallback) return null
        val bridge = safBridge ?: return null
        if (!RustBridge.isLoaded()) return null
        val archiveReadable = try { archive.canRead() } catch (_: Exception) { false }
        if (archiveReadable) return null
        val pfd = bridge.openReadFdFor(archive, safVolumes) ?: return null
        return try {
            parseSearchJson(withWipedPassword("") { RustBridge.searchArchiveContentFd(pfd.fd, needle, caseSensitive, maxBytes, it, archive.name) })
        } catch (e: Exception) {
            if (isNonRetryableArchiveError(e)) throw e
            null
        } finally {
            closeQuietly(pfd)
        }
    }

    private fun parseSearchJson(json: String): List<ArchiveContentMatch> {
        val root = org.json.JSONObject(json)
        val array = root.optJSONArray("matches") ?: org.json.JSONArray()
        val matches = ArrayList<ArchiveContentMatch>(array.length())
        for (i in 0 until array.length()) {
            val o = array.getJSONObject(i)
            matches.add(
                ArchiveContentMatch(
                    name = o.optString("name", ""),
                    line = o.optInt("line", 0),
                    snippet = o.optString("snippet", "")
                )
            )
        }
        return matches
    }

    suspend fun testArchive(
        archive: File,
        password: String? = null,
        elevated: ElevatedFS? = null,
        elevationMode: String = "off",
        taskId: Long = 0L
    ): Result<TestReport> = withContext(Dispatchers.IO) {
        runCatching {
            normalTest(archive, password, taskId)
        }.recoverCatching { e ->
            if (isNonRetryableArchiveError(e)) throw e
            tryPfdTest(archive, password, taskId)?.let { return@recoverCatching it }
            val eng = elevated ?: throw e
            if (archive.canRead()) throw e
            testElevated(archive, password, eng, elevationMode, taskId).getOrThrow()
        }
    }

    private suspend fun tryPfdTest(archive: File, password: String?, taskId: Long = 0L): TestReport? {
        if (!safAutoFallback) return null
        val bridge = safBridge ?: return null
        if (!RustBridge.isLoaded()) return null
        val archiveReadable = try { archive.canRead() } catch (_: Exception) { false }
        if (archiveReadable) return null
        val pfd = bridge.openReadFdFor(archive, safVolumes) ?: return null
        return try {
            val json = if (password.isNullOrEmpty()) {
                RustBridge.testArchiveFd(taskId, pfd.fd, archive.name)
            } else {
                withWipedPassword(password) { RustBridge.testArchiveWithPasswordFd(taskId, pfd.fd, it, archive.name) }
            }
            parseTestJson(json)
        } catch (e: Exception) {
            if (isNonRetryableArchiveError(e)) throw e
            null
        } finally {
            closeQuietly(pfd)
        }
    }

    private fun normalTest(archive: File, password: String?, taskId: Long = 0L): TestReport {
        if (!RustBridge.isLoaded()) {
            return fallbackTest(archive)
        }
        val json = if (password.isNullOrEmpty()) {
            RustBridge.testArchive(taskId, archive.absolutePath)
        } else {
            withWipedPassword(password) { RustBridge.testArchiveWithPassword(taskId, archive.absolutePath, it) }
        }
        return parseTestJson(json)
    }

    private suspend fun testElevated(
        archive: File,
        password: String?,
        eng: ElevatedFS,
        mode: String,
        taskId: Long = 0L
    ): Result<TestReport> {
        return try {
            if (!canUseElevatedForPath(archive.absolutePath, write = false)) {
                error("Elevated read access is disabled for this path")
            }
            requireCaps(archive, mode, elevatedUidFor(eng))
            if (!RustBridge.isLoaded()) error("Native engine required")
            val pfd = eng.openReadFd(archive.absolutePath)
            var fdOut: TestReport? = null
            if (pfd != null) {
                try {
                    val json = if (password.isNullOrEmpty()) {
                        RustBridge.testArchiveFd(taskId, pfd.fd, archive.name)
                    } else {
                        withWipedPassword(password) { RustBridge.testArchiveWithPasswordFd(taskId, pfd.fd, it, archive.name) }
                    }
                    fdOut = parseTestJson(json)
                } catch (e: Exception) {
                    if (isNonRetryableArchiveError(e)) throw e
                } finally {
                    closeQuietly(pfd)
                }
            }
            val out: TestReport = fdOut ?: run {
                val tmp = tempDir ?: error("No temp dir")
                tmp.mkdirs()
                val staged = File(tmp, "elevated-" + UUID.randomUUID() + "-" + archive.name)
                if (!eng.copyInto(archive, staged)) error("Cannot read file")
                try {
                    normalTest(staged, password, taskId)
                } finally {
                    runCatching { staged.delete() }
                }
            }
            Result.success(out)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun parseTestJson(json: String): TestReport {
        val root = org.json.JSONObject(json)
        val array = root.optJSONArray("failures") ?: org.json.JSONArray()
        val failures = ArrayList<TestFailure>(array.length())
        for (i in 0 until array.length()) {
            val o = array.getJSONObject(i)
            failures.add(
                TestFailure(
                    name = o.optString("name", ""),
                    reason = o.optString("reason", "")
                )
            )
        }
        return TestReport(
            entries = root.optInt("entries", 0),
            totalSize = root.optLong("totalSize", 0L),
            failures = failures,
            passwordRequired = root.optBoolean("passwordRequired", false)
        )
    }

    private fun fallbackTest(archive: File): TestReport {
        NativeFallback.report()
        val zip = java.util.zip.ZipFile(archive)
        try {
            var total = 0L
            var count = 0
            val failures = ArrayList<TestFailure>()
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val e = entries.nextElement()
                count++
                if (e.isDirectory) continue
                try {
                    zip.getInputStream(e).use { ins ->
                        val buf = ByteArray(8192)
                        var n = ins.read(buf)
                        while (n >= 0) {
                            total += n
                            n = ins.read(buf)
                        }
                    }
                } catch (t: Throwable) {
                    failures.add(TestFailure(name = e.name, reason = t.message ?: "Read failed"))
                }
            }
            return TestReport(entries = count, totalSize = total, failures = failures, passwordRequired = false)
        } finally {
            zip.close()
        }
    }

    private fun parsePreviewJson(json: String): PreviewListing {
        val root = org.json.JSONObject(json)
        val encrypted = root.optBoolean("encrypted", false)
        val array = root.optJSONArray("entries") ?: org.json.JSONArray()
        val entries = ArrayList<PreviewEntry>(array.length())
        for (i in 0 until array.length()) {
            val o = array.getJSONObject(i)
            entries.add(
                PreviewEntry(
                    name = o.optString("name", ""),
                    size = o.optLong("size", 0L),
                    isDir = o.optBoolean("isDir", false),
                    encrypted = o.optBoolean("encrypted", false),
                    modified = o.optLong("modified", 0L),
                    mode = o.optInt("mode", 0)
                )
            )
        }
        return PreviewListing(entries = entries, encrypted = encrypted)
    }

    private fun fallbackPreview(archive: File): PreviewListing {
        NativeFallback.report()
        val zip = java.util.zip.ZipFile(archive)
        try {
            val entries = zip.entries().asSequence().map { e ->
                PreviewEntry(
                    name = e.name,
                    size = if (e.isDirectory) 0L else e.size.coerceAtLeast(0L),
                    isDir = e.isDirectory,
                    encrypted = false,
                    modified = e.time.coerceAtLeast(0L),
                    mode = 0
                )
            }.sortedBy { it.name }.toList()
            return PreviewListing(entries = entries, encrypted = false)
        } finally {
            zip.close()
        }
    }

    private fun fallbackZip(sources: List<File>, dest: File) {
        NativeFallback.report()
        val destCanon = canonicalPathSafe(dest)
        val parent = dest.parentFile ?: dest.absoluteFile.parentFile
        parent?.mkdirs()
        val part = File(parent, ".${dest.name}.${UUID.randomUUID()}.karchiver-part")
        try {
            java.util.zip.ZipOutputStream(part.outputStream().buffered()).use { zos ->
                fun add(file: File, base: String) {
                    if (runCatching { Files.isSymbolicLink(file.toPath()) }.getOrDefault(false)) return
                    if (canonicalPathSafe(file) == destCanon) return
                    val entryName = if (base.isEmpty()) file.name else "$base/${file.name}"
                    if (file.isDirectory) {
                        val dirEntry = java.util.zip.ZipEntry("$entryName/").apply {
                            time = file.lastModified()
                        }
                        zos.putNextEntry(dirEntry)
                        zos.closeEntry()
                        file.listFiles()?.forEach { add(it, entryName) }
                    } else if (file.isFile) {
                        val fileEntry = java.util.zip.ZipEntry(entryName).apply {
                            time = file.lastModified()
                        }
                        zos.putNextEntry(fileEntry)
                        file.inputStream().use { it.copyTo(zos) }
                        zos.closeEntry()
                    }
                }
                sources.forEach { add(it, "") }
            }
            Files.move(part.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } finally {
            runCatching { if (part.exists()) part.delete() }
        }
    }

    private fun rejectSymlinkAncestors(root: File, target: File) {
        val rootPath = root.canonicalFile.toPath()
        var cur: java.nio.file.Path? = target.toPath()
        while (cur != null && cur != rootPath) {
            if (Files.exists(cur, java.nio.file.LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(cur)) {
                error("Archive entry traverses a symbolic link")
            }
            cur = cur.parent
        }
    }

    private fun fallbackUnzip(zip: File, destDir: File) {
        NativeFallback.report()
        val maxEntries = 100_000
        val maxEntryBytes = 8L * 1024 * 1024 * 1024
        val maxTotalBytes = 64L * 1024 * 1024 * 1024
        val maxRatio = 100.0
        val ratioThresholdBytes = 1024L * 1024L
        val archiveSize = zip.length().coerceAtLeast(1L)
        var entryCount = 0
        var totalWritten = 0L
        val buf = ByteArray(65536)
        java.util.zip.ZipInputStream(zip.inputStream().buffered()).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                entryCount++
                if (entryCount > maxEntries) error("Archive limit exceeded: too many entries")
                val out = safeArchiveEntryTarget(destDir, entry.name)
                rejectSymlinkAncestors(destDir, out)
                if (entry.isDirectory) {
                    out.mkdirs()
                } else {
                    out.parentFile?.mkdirs()
                    rejectSymlinkAncestors(destDir, out)
                    var entryWritten = 0L
                    try {
                        out.outputStream().use { os ->
                            while (true) {
                                val n = zis.read(buf)
                                if (n < 0) break
                                entryWritten += n
                                totalWritten += n
                                if (entryWritten > maxEntryBytes || totalWritten > maxTotalBytes) {
                                    error("Archive limit exceeded: uncompressed size")
                                }
                                if (totalWritten > ratioThresholdBytes && totalWritten.toDouble() / archiveSize.toDouble() > maxRatio) {
                                    error("Archive limit exceeded: compression ratio")
                                }
                                os.write(buf, 0, n)
                            }
                        }
                    } catch (t: Throwable) {
                        runCatching { out.delete() }
                        throw t
                    }
                    val comp = entry.compressedSize
                    if (comp > 0L && entryWritten > ratioThresholdBytes && entryWritten.toDouble() / comp.toDouble() > maxRatio) {
                        out.delete()
                        error("Archive limit exceeded: compression ratio")
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
    }


    suspend fun deleteArchiveEntries(archive: File, names: List<String>, password: String?): Result<Unit> = withContext(Dispatchers.IO) {
        if (names.isEmpty()) return@withContext Result.success(Unit)
        runCatching {
            if (!archive.isFile || !archive.canWrite()) error("Editing requires a writable local file")
            if (isRarArchive(archive)) error("Editing RAR archives is not supported")
            if (password.isNullOrEmpty()) {
                RustBridge.deleteArchiveEntries(archive.absolutePath, names.toTypedArray())
            } else {
                withWipedPassword(password) { RustBridge.deleteArchiveEntriesWithPassword(archive.absolutePath, names.toTypedArray(), it) }
            }
        }
    }

    suspend fun renameArchiveEntry(archive: File, from: String, to: String, password: String?): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            if (!archive.isFile || !archive.canWrite()) error("Editing requires a writable local file")
            if (isRarArchive(archive)) error("Editing RAR archives is not supported")
            if (password.isNullOrEmpty()) {
                RustBridge.renameArchiveEntry(archive.absolutePath, from, to)
            } else {
                withWipedPassword(password) { RustBridge.renameArchiveEntryWithPassword(archive.absolutePath, from, to, it) }
            }
        }
    }

    suspend fun addFilesToArchive(archive: File, sources: List<File>, destDir: String, password: String?): Result<Unit> = withContext(Dispatchers.IO) {
        if (sources.isEmpty()) return@withContext Result.success(Unit)
        runCatching {
            if (!archive.isFile || !archive.canWrite()) error("Editing requires a writable local file")
            if (isRarArchive(archive)) error("Editing RAR archives is not supported")
            val srcPaths = sources.map { it.absolutePath }.toTypedArray()
            if (password.isNullOrEmpty()) {
                RustBridge.addFilesToArchive(archive.absolutePath, srcPaths, destDir)
            } else {
                withWipedPassword(password) { RustBridge.addFilesToArchiveWithPassword(archive.absolutePath, srcPaths, destDir, it) }
            }
        }
    }

    suspend fun setArchiveEntryMeta(
        archive: File,
        entryName: String,
        modifiedMillis: Long,
        mode: Int,
        password: String? = null
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            if (isRarArchive(archive)) error("Editing RAR archives is not supported")
            if (!archive.isFile || !archive.canWrite()) error("Editing requires a writable local file")
            withWipedPassword(password.orEmpty()) {
                RustBridge.setArchiveEntryMeta(archive.absolutePath, entryName, modifiedMillis, mode, it)
            }
        }.recoverCatching { e ->
            if (isNonRetryableArchiveError(e)) throw e
            if (trySafSetArchiveEntryMeta(archive, entryName, modifiedMillis, mode, password)) return@recoverCatching
            throw e
        }
    }

    private suspend fun trySafSetArchiveEntryMeta(
        archive: File,
        entryName: String,
        modifiedMillis: Long,
        mode: Int,
        password: String?
    ): Boolean {
        if (!safAutoFallback) return false
        val bridge = safBridge ?: return false
        val tmp = tempDir ?: return false
        val parent = archive.parentFile ?: return false
        if (!RustBridge.isLoaded()) return false
        val staging = File(tmp, "saf-meta-" + UUID.randomUUID()).apply { mkdirs() }
        return try {
            val staged = bridge.stageArchiveIn(archive, safVolumes, staging) ?: return false
            withWipedPassword(password.orEmpty()) {
                RustBridge.setArchiveEntryMeta(staged.absolutePath, entryName, modifiedMillis, mode, it)
            }
            bridge.copyInTree(listOf(CopyItem(staged, archive.name)), parent, false, safVolumes)
        } catch (e: Exception) {
            if (isNonRetryableArchiveError(e)) throw e
            false
        } finally {
            runCatching { staging.deleteRecursively() }
        }
    }

    private fun extractFilteredLocal(
        archive: File,
        names: List<String>,
        destDir: File,
        password: String?,
        taskId: Long = 0L,
        relaxLimits: Boolean = false,
        passwordChars: CharArray? = null
    ) {
        val hasPassword = (passwordChars != null && passwordChars.isNotEmpty()) || !password.isNullOrEmpty()
        if (RustBridge.isLoaded()) {
            val code = if (relaxLimits) {
                withWipedPasswordSource(password, passwordChars) {
                    RustBridge.extractFilteredWithLimits(taskId, archive.absolutePath, destDir.absolutePath, names.toTypedArray(), it, true)
                }
            } else if (!hasPassword) {
                RustBridge.extractFiltered(taskId, archive.absolutePath, destDir.absolutePath, names.toTypedArray())
            } else {
                withWipedPasswordSource(password, passwordChars) { RustBridge.extractFilteredWithPassword(taskId, archive.absolutePath, destDir.absolutePath, names.toTypedArray(), it) }
            }
            if (code != RustBridge.CODE_OK) error("Rust extract failed code=$code")
            return
        }
        if (hasPassword) error("Password protection requires the native engine")
        val base = tempDir?.takeIf { it.exists() || it.mkdirs() } ?: destDir.parentFile ?: File(System.getProperty("java.io.tmpdir") ?: "/tmp")
        base.mkdirs()
        val staging = File(base, "karchiver-entries-" + System.nanoTime())
        staging.mkdirs()
        try {
            fallbackUnzip(archive, staging)
            for (entryName in names) {
                val trimmed = entryName.trim().trimStart('/')
                if (trimmed.isEmpty()) error("Invalid entry path")
                if (trimmed.split("/").contains("..")) error("Invalid entry path")
                val src = File(staging, trimmed)
                if (!src.exists()) error("Entry not found: $trimmed")
                val dst = File(destDir, trimmed)
                if (src.isDirectory) {
                    if (!src.copyRecursively(dst, overwrite = true)) error("Copy failed")
                } else {
                    transactionalCopy(src, dst)
                }
            }
        } finally {
            try {
                staging.deleteRecursively()
            } catch (_: Exception) {
            }
        }
    }

}

object RustBridge {
    const val CODE_OK: Int = 0
    const val CODE_CANCELLED: Int = 2
    @Volatile private var loaded: Boolean? = null
    fun isLoaded(): Boolean {
        loaded?.let { return it }
        val result = try { System.loadLibrary("karchiver_rs"); true } catch (_: Throwable) { false }
        loaded = result
        return result
    }
    @JvmStatic external fun setLogFile(path: String)
    @JvmStatic external fun compress(taskId: Long, srcPaths: Array<String>, destPath: String, level: Int): Int
    @JvmStatic external fun compressWithPasswordOptions(taskId: Long, srcPaths: Array<String>, destPath: String, level: Int, password: ByteArray, encryptHeader: Boolean): Int
    @JvmStatic external fun compressWithFullOptions(taskId: Long, srcPaths: Array<String>, destPath: String, level: Int, password: ByteArray, encryptHeader: Boolean, splitSizeBytes: Long): Int
    @JvmStatic external fun extract(taskId: Long, archivePath: String, destDir: String): Int
    @JvmStatic external fun extractWithPassword(taskId: Long, archivePath: String, destDir: String, password: ByteArray): Int
    @JvmStatic external fun extractWithLimits(archivePath: String, destDir: String, password: ByteArray, taskId: Long, relaxLimits: Boolean): Int
    @JvmStatic external fun extractFiltered(taskId: Long, archivePath: String, destDir: String, names: Array<String>): Int
    @JvmStatic external fun extractFilteredWithPassword(taskId: Long, archivePath: String, destDir: String, names: Array<String>, password: ByteArray): Int
    @JvmStatic external fun extractFilteredWithLimits(taskId: Long, archivePath: String, destDir: String, names: Array<String>, password: ByteArray, relaxLimits: Boolean): Int
    @JvmStatic external fun listArchiveDetailed(archivePath: String): String
    @JvmStatic external fun listArchiveDetailedWithPassword(archivePath: String, password: ByteArray): String
    @JvmStatic external fun testArchive(taskId: Long, archivePath: String): String
    @JvmStatic external fun testArchiveWithPassword(taskId: Long, archivePath: String, password: ByteArray): String
    @JvmStatic external fun extractFd(taskId: Long, fd: Int, destDir: String, nameHint: String): Int
    @JvmStatic external fun extractWithPasswordFd(taskId: Long, fd: Int, destDir: String, password: ByteArray, nameHint: String): Int
    @JvmStatic external fun listArchiveDetailedFd(fd: Int, nameHint: String): String
    @JvmStatic external fun listArchiveDetailedWithPasswordFd(fd: Int, password: ByteArray, nameHint: String): String
    @JvmStatic external fun testArchiveFd(taskId: Long, fd: Int, nameHint: String): String
    @JvmStatic external fun testArchiveWithPasswordFd(taskId: Long, fd: Int, password: ByteArray, nameHint: String): String
    @JvmStatic external fun searchArchiveContent(archivePath: String, needle: String, caseSensitive: Boolean, maxBytes: Long, password: ByteArray): String
    @JvmStatic external fun searchArchiveContentFd(fd: Int, needle: String, caseSensitive: Boolean, maxBytes: Long, password: ByteArray, nameHint: String): String
    @JvmStatic external fun deleteArchiveEntries(archivePath: String, names: Array<String>)
    @JvmStatic external fun deleteArchiveEntriesWithPassword(archivePath: String, names: Array<String>, password: ByteArray)
    @JvmStatic external fun renameArchiveEntry(archivePath: String, from: String, to: String)
    @JvmStatic external fun renameArchiveEntryWithPassword(archivePath: String, from: String, to: String, password: ByteArray)
    @JvmStatic external fun addFilesToArchive(archivePath: String, srcPaths: Array<String>, destDir: String)
    @JvmStatic external fun addFilesToArchiveWithPassword(archivePath: String, srcPaths: Array<String>, destDir: String, password: ByteArray)
    @JvmStatic external fun setArchiveEntryMeta(archivePath: String, name: String, modifiedMillis: Long, mode: Int, password: ByteArray)
    @JvmStatic external fun getTaskProgress(taskId: Long): LongArray
    @JvmStatic external fun cancelTask(taskId: Long)
}

private inline fun <T> withWipedPassword(password: String, block: (ByteArray) -> T): T {
    val bytes = password.toByteArray(Charsets.UTF_8)
    try { return block(bytes) } finally { bytes.fill(0) }
}

private inline fun <T> withWipedPasswordSource(password: String?, passwordChars: CharArray?, block: (ByteArray) -> T): T {
    if (passwordChars != null) {
        val bb = Charsets.UTF_8.encode(java.nio.CharBuffer.wrap(passwordChars))
        val bytes = ByteArray(bb.remaining())
        bb.get(bytes)
        if (bb.hasArray()) bb.array().fill(0)
        try { return block(bytes) } finally { bytes.fill(0) }
    }
    return withWipedPassword(password.orEmpty(), block)
}

internal fun safeArchiveEntryTarget(root: File, rawName: String): File {
    require(rawName.isNotEmpty()) { "Archive entry has an empty name" }
    val normalized = rawName.replace('\\', '/')
    require(!normalized.contains('\u0000')) { "Archive entry name contains a NUL byte" }
    require(!normalized.startsWith("/")) { "Archive entry has an absolute path" }
    require(!(normalized.length >= 2 && normalized[0].isLetter() && normalized[1] == ':')) {
        "Archive entry name has a drive letter"
    }
    val parts = normalized.split('/').filter { it.isNotEmpty() && it != "." }
    require(parts.isNotEmpty()) { "Archive entry name resolves to nothing" }
    require(parts.none { it == ".." }) { "Archive entry escapes the destination" }
    val rootCanonical = root.canonicalFile
    val target = File(rootCanonical, parts.joinToString("/")).canonicalFile
    require(target.path.startsWith(rootCanonical.path + File.separator)) {
        "Archive entry escapes the destination"
    }
    return target
}
