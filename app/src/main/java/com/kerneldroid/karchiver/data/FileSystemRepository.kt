package com.kerneldroid.karchiver.data

import android.system.Os
import com.kerneldroid.karchiver.data.elevation.ElevatedFS
import com.kerneldroid.karchiver.data.elevation.ElevatedPolicy
import com.kerneldroid.karchiver.data.elevation.ElevatedScopes
import com.kerneldroid.karchiver.data.elevation.elevatedUidFor
import com.kerneldroid.karchiver.data.elevation.isAndroidDataOrObbPath
import com.kerneldroid.karchiver.data.elevation.isAndroidSystemPath
import com.kerneldroid.karchiver.data.elevation.preferredActiveEngine
import com.kerneldroid.karchiver.data.storage.AppVolume
import com.kerneldroid.karchiver.data.storage.SafBridge
import com.kerneldroid.karchiver.data.trash.TRASH_DIR_NAME
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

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

    private suspend fun existsAny(file: File, elevated: ElevatedFS?): Boolean {
        if (existsLocalNoFollow(file)) return true
        if (elevated != null && canUseElevatedForPath(file.absolutePath, write = false)) {
            if (runCatching { elevated.stat(file.absolutePath) }.getOrNull() != null) return true
        }
        return false
    }

    suspend fun delete(files: List<File>, elevated: ElevatedFS? = null): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            for (file in files) {
                if (Files.isSymbolicLink(file.toPath())) {
                    if (!deleteSingle(file)) error("Delete failed: ${file.name}")
                    continue
                }
                if (useSafFirst(file) && trySafDelete(listOf(file))) continue
                if (existsLocalNoFollow(file) && deleteSingle(file)) continue
                val elevatedExists = existsAny(file, elevated)
                if (elevatedExists && elevated != null && canUseElevatedForPath(file.absolutePath, write = true) &&
                    elevated.deleteRecursively(listOf(file))) continue
                val safEntries = file.parentFile?.let { safItemsFor(it) }
                if (safEntries?.any { it.name == file.name } == true) {
                    if (!trySafDelete(listOf(file))) error("Delete failed: ${file.name}")
                    continue
                }
                if (elevatedExists || !Files.notExists(file.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    if (!trySafDelete(listOf(file))) error("Delete failed: ${file.name}")
                }
            }
        }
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
            val changed = elevated != null && canUseElevatedForPath(path.absolutePath, write = true) &&
                elevated.chmod(path, mode)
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
        runCatching { mover(temp, source) }
        return false
    }

    suspend fun setLastModified(file: File, millis: Long, elevated: ElevatedFS? = null): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            require(millis >= 0L) { "Invalid timestamp" }
            val path = file.absolutePath
            val needsElevated = (isAndroidDataOrObbPath(path) && !isOwnAppExternalDataPath(path)) || isAndroidSystemPath(path)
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
            symbolic = PosixFilePermissions.toString(attrs.permissions())
            octal = posixToOctal(attrs.permissions())
        }
        val allowElevatedRead = elevated && canUseElevatedForPath(file.absolutePath, write = false)
        if (allowElevatedRead && (octal == null || (!file.exists() && modified == 0L))) {
            val engine: ElevatedFS = elevatedFs ?: preferredActiveEngine()
            val entry = runCatching { engine.stat(file.absolutePath) }.getOrNull()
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
            if (existing != null && existing.size > 40) existing.forEach { deleteSingle(it) }
            val dest = File(staging, file.name.ifEmpty { "file" })
            if (dest.exists() && !dest.delete()) error("Could not stage file")
            if (file.canRead()) {
                file.inputStream().use { input -> dest.outputStream().use { input.copyTo(it) } }
                return@runCatching dest
            }
            val engine = elevated?.takeIf { canUseElevatedForPath(file.absolutePath, write = false) }
                ?: error("Needs elevated access")
            var copied = if (engine is com.kerneldroid.karchiver.data.elevation.RootEngine) {
                engine.stageFileForAppRead(file, dest) && dest.exists() && dest.canRead()
            } else {
                engine.copyInto(file, dest) && dest.exists() && dest.canRead()
            }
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

    suspend fun copy(
        sources: List<File>,
        destDir: File,
        policy: ConflictPolicy = ConflictPolicy.REPLACE,
        existingNames: Set<String>? = null,
        elevated: ElevatedFS? = null,
        isCancelled: () -> Boolean = { false },
        onProgress: (done: Long, total: Long) -> Unit = { _, _ -> },
        taskId: Long = 0L
    ): Result<Unit> = copyImpl(sources, destDir, policy, existingNames, elevated, isCancelled, onProgress, taskId)

    suspend fun cut(
        sources: List<File>,
        destDir: File,
        policy: ConflictPolicy = ConflictPolicy.REPLACE,
        existingNames: Set<String>? = null,
        elevated: ElevatedFS? = null,
        isCancelled: () -> Boolean = { false },
        onProgress: (done: Long, total: Long) -> Unit = { _, _ -> },
        taskId: Long = 0L
    ): Result<Unit> = cutImpl(sources, destDir, policy, existingNames, elevated, isCancelled, onProgress, taskId)

    suspend fun copyExact(src: File, dst: File, elevated: ElevatedFS? = null): Result<Unit> =
        copyExactImpl(src, dst, elevated)

    suspend fun moveExact(src: File, dst: File, elevated: ElevatedFS? = null): Result<Unit> =
        moveExactImpl(src, dst, elevated)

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
    ): Result<Unit> = compressImpl(
        sources, dest, format, password, taskId, level, encryptHeader, splitSizeBytes, elevated, passwordChars
    )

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
    ): Result<Unit> = extractImpl(
        archive, destDir, password, elevated, elevationMode, onlyNames, taskId, relaxLimits, passwordChars
    )

    suspend fun previewArchive(
        archive: File,
        password: String? = null,
        elevated: ElevatedFS? = null,
        elevationMode: String = "off"
    ): Result<PreviewListing> = previewArchiveImpl(archive, password, elevated, elevationMode)

    suspend fun searchArchiveContent(
        archive: File,
        needle: String,
        caseSensitive: Boolean,
        maxBytes: Long,
        elevated: ElevatedFS? = null
    ): Result<List<ArchiveContentMatch>> = searchArchiveContentImpl(archive, needle, caseSensitive, maxBytes, elevated)

    suspend fun testArchive(
        archive: File,
        password: String? = null,
        elevated: ElevatedFS? = null,
        elevationMode: String = "off",
        taskId: Long = 0L
    ): Result<TestReport> = testArchiveImpl(archive, password, elevated, elevationMode, taskId)

    suspend fun deleteArchiveEntries(
        archive: File,
        names: List<String>,
        password: String?,
        taskId: Long = 0L
    ): Result<Unit> = deleteArchiveEntriesImpl(archive, names, password, taskId)

    suspend fun renameArchiveEntry(
        archive: File,
        from: String,
        to: String,
        password: String?,
        taskId: Long = 0L
    ): Result<Unit> = renameArchiveEntryImpl(archive, from, to, password, taskId)

    suspend fun addFilesToArchive(
        archive: File,
        sources: List<File>,
        destDir: String,
        password: String?,
        taskId: Long = 0L
    ): Result<Unit> = addFilesToArchiveImpl(archive, sources, destDir, password, taskId)

    suspend fun setArchiveEntryMeta(
        archive: File,
        entryName: String,
        modifiedMillis: Long,
        mode: Int,
        password: String? = null,
        taskId: Long = 0L
    ): Result<Unit> = setArchiveEntryMetaImpl(archive, entryName, modifiedMillis, mode, password, taskId)
}
