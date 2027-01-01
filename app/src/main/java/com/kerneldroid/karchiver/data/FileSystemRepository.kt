package com.kerneldroid.karchiver.data

import android.system.Os
import com.kerneldroid.karchiver.data.elevation.ElevatedFS
import com.kerneldroid.karchiver.data.elevation.ElevatedPolicy
import com.kerneldroid.karchiver.data.elevation.ElevatedScopes
import com.kerneldroid.karchiver.data.elevation.elevatedUidFor
import com.kerneldroid.karchiver.data.elevation.isAndroidDataOrObbPath
import com.kerneldroid.karchiver.data.elevation.isAndroidSystemPath
import com.kerneldroid.karchiver.data.elevation.preferredActiveEngine
import com.kerneldroid.karchiver.data.elevation.protectedPreviewPath
import com.kerneldroid.karchiver.data.storage.AppVolume
import com.kerneldroid.karchiver.data.storage.SafBridge
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

class MutationNotAppliedException(message: String) : java.io.IOException(message)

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
        val sorted = (raw ?: emptyList()).sortedWith(comparator)
        DirectoryListingResult(items = sorted, accessIssue = accessIssue)
    }

    private suspend fun existsAny(file: File, elevated: ElevatedFS?): Boolean {
        if (existsLocalNoFollow(file)) return true
        if (elevated != null && canUseElevatedForPath(file.absolutePath, write = false)) {
            if (runCatchingCancellable { elevated.stat(file.absolutePath) }.getOrNull() != null) return true
        }
        return false
    }

    suspend fun delete(files: List<File>, elevated: ElevatedFS? = null): Result<Unit> = withContext(Dispatchers.IO) {
        runCatchingCancellable {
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
        runCatchingCancellable {
            performRenameBatch(pairs) { file, exactName ->
                renameExact(file, exactName, elevated).getOrThrow()
            }
        }
    }

    suspend fun createDirectory(parent: File, name: String, elevated: ElevatedFS? = null): Result<Unit> = withContext(Dispatchers.IO) {
        val dir = File(parent, name)
        if (dir.exists()) return@withContext Result.failure(java.nio.file.FileAlreadyExistsException(dir.absolutePath))
        runCatchingCancellable {
            if (useSafFirst(parent)) {
                if (safItemsFor(parent)?.any { it.name == name } == true) {
                    throw java.nio.file.FileAlreadyExistsException(dir.absolutePath)
                }
                if (trySafMakeDir(parent, name)) return@runCatchingCancellable
            }
            if (!dir.mkdirs()) error("Could not create directory")
        }.recoverCatching { e ->
            if (e is java.nio.file.FileAlreadyExistsException || dir.exists()) {
                throw java.nio.file.FileAlreadyExistsException(dir.absolutePath)
            }
            if (elevated != null && canUseElevatedForPath(dir.absolutePath, write = true)) {
                if (runCatchingCancellable { elevated.stat(dir.absolutePath) }.getOrNull() != null) {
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
        runCatchingCancellable {
            require(mode in 0..0x1FF) { "Invalid permission mode" }
            check(!hasEmulatedPermissions(path)) { "Android manages these permissions" }
            val changed = elevated != null && canUseElevatedForPath(path.absolutePath, write = true) &&
                elevated.chmod(path, mode)
            val nioPath = path.toPath()
            val requested = PosixFilePermissions.fromString(octalToSymbolicString(mode))
            if (!changed) Files.setPosixFilePermissions(nioPath, requested)
            val actual = runCatchingCancellable { Files.getPosixFilePermissions(nioPath) }.getOrElse {
                if (!changed) throw it
                null
            }
            if (actual != null && actual != requested) {
                throw MutationNotAppliedException("Permission mode did not change")
            }
        }
    }

    suspend fun renameFile(file: File, newName: String, elevated: ElevatedFS? = null): Result<File> =
        renameExact(file, newName.trim(), elevated)

    /** Undo and recovery use recorded names, not user-input normalization. */
    internal suspend fun renameExact(
        file: File, name: String, elevated: ElevatedFS? = null
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatchingCancellable {
            require(name.isNotEmpty() && name != "." && name != "..") { "Invalid name" }
            require('/' !in name && '\u0000' !in name) { "Invalid path component" }
            val parent = file.parentFile ?: error("Cannot rename root")
            val target = File(parent, name)
            if (target.absolutePath == file.absolutePath) return@runCatchingCancellable file
            val isCaseOnly = file.name.equals(name, ignoreCase = true) && file.name != name
            if (existsAny(target, elevated)) {
                val sameUnderlying = if (!isCaseOnly) {
                    false
                } else if (existsLocalNoFollow(target)) {
                    isSameUnderlyingFile(file, target)
                } else if (elevated != null && canUseElevatedForPath(parent.absolutePath, write = false)) {
                    runCatchingCancellable { elevated.listFiles(parent)?.none { it.name == name } == true }.getOrDefault(false)
                } else {
                    false
                }
                if (!sameUnderlying) throw java.nio.file.FileAlreadyExistsException(target.absolutePath)
            }
            if (isCaseOnly) {
                val tmp = uniqueRenameTempSibling(parent)
                if (twoPhaseRename(file, target, tmp) { from, to -> moveToVacantSibling(from, to) }) {
                    if (!existsAny(target, elevated)) throw MutationNotAppliedException("The file name did not change after the operation")
                    return@runCatchingCancellable target
                }
                if (elevated != null &&
                    canUseElevatedForPath(file.absolutePath, write = true) &&
                    canUseElevatedForPath(target.absolutePath, write = true) &&
                    twoPhaseRename(file, target, tmp) { from, to -> elevated.rename(from, to) }
                ) {
                    if (!existsAny(target, elevated)) throw MutationNotAppliedException("The file name did not change after the operation")
                    return@runCatchingCancellable target
                }
                if (trySafRename(file, name)) {
                    return@runCatchingCancellable target
                }
                error("Rename failed")
            }
            if (moveToVacantSibling(file, target)) {
                if (!existsAny(target, elevated)) throw MutationNotAppliedException("The file name did not change after the operation")
                return@runCatchingCancellable target
            }
            if (elevated != null &&
                canUseElevatedForPath(file.absolutePath, write = true) &&
                canUseElevatedForPath(target.absolutePath, write = true) &&
                elevated.rename(file, target)
            ) {
                if (!existsAny(target, elevated)) throw MutationNotAppliedException("The file name did not change after the operation")
                return@runCatchingCancellable target
            }
            if (trySafRename(file, name)) return@runCatchingCancellable target
            error("Rename failed")
        }
    }

    private fun isSameUnderlyingFile(a: File, b: File): Boolean {
        return runCatchingCancellable { Files.isSameFile(a.toPath(), b.toPath()) }.getOrElse {
            runCatchingCancellable { a.canonicalFile == b.canonicalFile }.getOrDefault(false)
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
        val caller = currentCoroutineContext()
        caller.ensureActive()
        return withContext(NonCancellable) {
            if (!mover(source, temp)) return@withContext false
            try {
                caller.ensureActive()
                if (mover(temp, target)) return@withContext true
            } catch (failure: Throwable) {
                runCatchingCancellable { check(mover(temp, source)) { "Could not restore original name" } }
                    .exceptionOrNull()?.takeIf { it !== failure }?.let(failure::addSuppressed)
                throw failure
            }
            check(mover(temp, source)) { "Could not restore original name" }
            false
        }
    }

    suspend fun setLastModified(file: File, millis: Long, elevated: ElevatedFS? = null): Result<Unit> = withContext(Dispatchers.IO) {
        runCatchingCancellable {
            require(millis >= 0L) { "Invalid timestamp" }
            val path = file.absolutePath
            val needsElevated = (isAndroidDataOrObbPath(path) && !isOwnAppExternalDataPath(path)) || isAndroidSystemPath(path)
            var acceptedButUnverified = false
            if (!needsElevated) {
                val nioAttempt = runCatchingCancellable {
                    Files.setLastModifiedTime(file.toPath(), java.nio.file.attribute.FileTime.fromMillis(millis))
                    mtimeMatches(file, millis)
                }
                if (nioAttempt.getOrDefault(false)) return@runCatchingCancellable
                if (nioAttempt.isSuccess) acceptedButUnverified = true
                if (file.setLastModified(millis)) {
                    if (mtimeMatches(file, millis)) return@runCatchingCancellable
                    acceptedButUnverified = true
                }
            }
            if (elevated != null && canUseElevatedForPath(path, write = true) && elevated.setLastModified(file, millis)) {
                val elevatedActual = runCatchingCancellable { elevated.stat(path)?.modified }.getOrNull()
                if (elevatedActual == null || kotlin.math.abs(elevatedActual - millis) <= 2_000L) {
                    return@runCatchingCancellable
                }
                throw MutationNotAppliedException("The storage accepted the request, but the value did not change")
            }
            if (acceptedButUnverified) {
                throw MutationNotAppliedException("The storage accepted the request, but the value did not change")
            }
            error("Cannot change date here")
        }
    }

    private fun mtimeMatches(file: File, expectedMillis: Long): Boolean {
        val actual = runCatchingCancellable { Files.getLastModifiedTime(file.toPath()).toMillis() }.getOrNull()
            ?: return false
        return kotlin.math.abs(actual - expectedMillis) <= 2_000L
    }

    private fun hasEmulatedPermissions(file: File): Boolean {
        val path = runCatchingCancellable { file.canonicalPath }.getOrDefault(file.absolutePath)
        return path == StoragePathAliases.LEGACY_EXTERNAL || path.startsWith("${StoragePathAliases.LEGACY_EXTERNAL}/") ||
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
        val localSize = if (isDir) localFolderPropertySize(file) else null
        var sizeBytes = if (isDir) localSize?.displayBytes else runCatchingCancellable {
            Files.readAttributes(file.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java,
                java.nio.file.LinkOption.NOFOLLOW_LINKS)
                .takeIf { it.isRegularFile }?.size()
        }.getOrNull()
        var modified = file.lastModified()
        var symbolic: String? = null
        var octal: Int? = null
        runCatchingCancellable {
            val attrs = Files.readAttributes(file.toPath(), java.nio.file.attribute.PosixFileAttributes::class.java)
            symbolic = PosixFilePermissions.toString(attrs.permissions())
            octal = posixToOctal(attrs.permissions())
        }
        val allowElevatedRead = elevated && canUseElevatedForPath(file.absolutePath, write = false)
        if (allowElevatedRead && (octal == null || (!file.exists() && modified == 0L))) {
            val engine: ElevatedFS = elevatedFs ?: preferredActiveEngine()
            val entry = runCatchingCancellable { engine.stat(file.absolutePath) }.getOrNull()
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
        val ownsFile = runCatchingCancellable { Os.stat(file.absolutePath).st_uid == Os.getuid() }.getOrDefault(false)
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
            sizePartial = isDir && localSize?.complete == false,
        )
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
        runCatchingCancellable {
            if (useSafFirst(parent)) {
                if (safItemsFor(parent)?.any { it.name == name } == true) {
                    throw java.nio.file.FileAlreadyExistsException(target.absolutePath)
                }
                if (trySafCreateFile(parent, name)) return@runCatchingCancellable
            }
            if (!target.createNewFile()) error("Could not create file")
        }.recoverCatching { e ->
            if (e is java.nio.file.FileAlreadyExistsException || target.exists()) {
                throw java.nio.file.FileAlreadyExistsException(target.absolutePath)
            }
            if (elevated != null && canUseElevatedForPath(target.absolutePath, write = true)) {
                if (runCatchingCancellable { elevated.stat(target.absolutePath) }.getOrNull() != null) {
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
            if (safItemsFor(parent)?.any { it.name == name } == true) {
                throw java.nio.file.FileAlreadyExistsException(target.absolutePath)
            }
            if (!trySafCreateFile(parent, name)) throw e
        }
    }

    suspend fun listNames(dir: File, elevated: ElevatedFS? = null): Set<String> = withContext(Dispatchers.IO) {
        // A document tree may be browseable even if the app UID cannot stat its facade.
        runCatchingCancellable {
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
        runCatchingCancellable {
            val cache = tempDir ?: error("No cache directory")
            // A receiving app may open its FileProvider URI after the next handoff.
            // Each explicit request has an independent, private backing file.
            val cancelled = transferCancellation()
            val request = ShareStaging.createRequest(cache)
            val dest = File(request, file.name.takeUnless { it.isEmpty() || it == "." || it == ".." } ?: "file")
            val maxBytes = (availableStorageBytes(request) - 16L * 1024L * 1024L).coerceAtLeast(0L)
            var ready = false
            try {
                val copied = stageOpenThroughAuthorizedRoute(
                    preferSaf = useSafFirst(file),
                    localReadable = file.canRead(),
                    copyLocal = {
                        val path = file.toPath()
                        val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                        if (!attrs.isRegularFile) error("Only regular files may be shared")
                        Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { input ->
                            Files.newOutputStream(dest.toPath(), StandardOpenOption.CREATE_NEW).use { output ->
                                transferStream(input, output, cancelled, expectedBytes = attrs.size(), maxBytes = maxBytes)
                            }
                        }
                        val after = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                        if (!after.isRegularFile || attrs.fileKey() != after.fileKey() || attrs.size() != after.size() ||
                            attrs.lastModifiedTime() != after.lastModifiedTime()
                        ) error("Source changed while preparing share")
                        true
                    },
                    copySaf = {
                        val pfd = if (safAutoFallback) safBridge?.openReadFdFor(file, safVolumes) else null
                        if (pfd == null) false else stagePfd(pfd, request, dest.name, cancelled, maxBytes) != null
                    },
                    copyElevated = {
                        val engine = elevated?.takeIf { canUseElevatedForPath(file.absolutePath, write = false) }
                        when {
                            engine == null -> false
                            engine is com.kerneldroid.karchiver.data.elevation.RootEngine -> {
                                // A policy/size rejection is final for this route; do not retry
                                // through an unbounded shell copy or a different descriptor.
                                engine.stageFileForAppRead(file, dest, maxBytes)
                            }
                            else -> {
                                val pfd = if (protectedPreviewPath(file.absolutePath, android.os.Process.myUid())) {
                                    engine.openPreviewFd(file.absolutePath)
                                } else {
                                    engine.openReadFd(file.absolutePath)
                                }
                                if (pfd == null) false
                                else if (!runCatching { android.system.OsConstants.S_ISREG(Os.fstat(pfd.fileDescriptor).st_mode) }.getOrDefault(false)) {
                                    closeQuietly(pfd)
                                    false
                                } else stagePfd(pfd, request, dest.name, cancelled, maxBytes) != null
                            }
                        }
                    }
                )
                if (!copied || !Files.isRegularFile(dest.toPath(), LinkOption.NOFOLLOW_LINKS) ||
                    !dest.canRead() || dest.length() > maxBytes
                ) error("Could not read file through its authorized storage route")
                checkTransferActive(cancelled)
                ready = true
                dest
            } finally {
                if (!ready) deleteSingle(request)
            }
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
    ): Result<Unit> = copyImpl(sources, destDir, policy, existingNames, elevated, transferCancellation(isCancelled), onProgress, taskId)

    suspend fun cut(
        sources: List<File>,
        destDir: File,
        policy: ConflictPolicy = ConflictPolicy.REPLACE,
        existingNames: Set<String>? = null,
        elevated: ElevatedFS? = null,
        isCancelled: () -> Boolean = { false },
        onProgress: (done: Long, total: Long) -> Unit = { _, _ -> },
        taskId: Long = 0L
    ): Result<Unit> = cutImpl(sources, destDir, policy, existingNames, elevated, transferCancellation(isCancelled), onProgress, taskId)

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
        passwordChars: CharArray? = null,
        approvedReplacements: Set<String> = emptySet()
    ): Result<Unit> = extractImpl(
        archive, destDir, password, elevated, elevationMode, onlyNames, taskId, relaxLimits, passwordChars, approvedReplacements
    )

    suspend fun previewArchive(
        archive: File,
        password: String? = null,
        elevated: ElevatedFS? = null,
        elevationMode: String = "off",
        passwordChars: CharArray? = null
    ): Result<PreviewListing> = withBorrowedPassword(password, passwordChars) {
        previewArchiveImpl(archive, it, elevated, elevationMode)
    }

    /** Advisory conflict scan. Only the user's approved names may be
     * replaced when the owner validates the actual extraction manifest. */
    internal suspend fun previewArchiveForConflict(
        archive: File,
        elevated: ElevatedFS?,
        elevationMode: String,
        passwordChars: CharArray?
    ): Result<PreviewListing> = withBorrowedPassword(null, passwordChars) {
        previewArchiveImpl(archive, it, elevated, elevationMode)
    }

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
        taskId: Long = 0L,
        passwordChars: CharArray? = null
    ): Result<TestReport> = withBorrowedPassword(password, passwordChars) {
        testArchiveImpl(archive, it, elevated, elevationMode, taskId)
    }

    suspend fun deleteArchiveEntries(
        archive: File,
        names: List<String>,
        password: String? = null,
        taskId: Long = 0L,
        passwordChars: CharArray? = null
    ): Result<Unit> = withBorrowedPassword(password, passwordChars) {
        deleteArchiveEntriesImpl(archive, names, it, taskId)
    }

    suspend fun renameArchiveEntry(
        archive: File,
        from: String,
        to: String,
        password: String? = null,
        taskId: Long = 0L,
        passwordChars: CharArray? = null
    ): Result<Unit> = withBorrowedPassword(password, passwordChars) {
        renameArchiveEntryImpl(archive, from, to, it, taskId)
    }

    suspend fun addFilesToArchive(
        archive: File,
        sources: List<File>,
        destDir: String,
        password: String? = null,
        taskId: Long = 0L,
        passwordChars: CharArray? = null
    ): Result<Unit> = withBorrowedPassword(password, passwordChars) {
        addFilesToArchiveImpl(archive, sources, destDir, it, taskId)
    }

    suspend fun setArchiveEntryMeta(
        archive: File,
        entryName: String,
        modifiedMillis: Long,
        mode: Int,
        password: String? = null,
        taskId: Long = 0L,
        passwordChars: CharArray? = null
    ): Result<Unit> = withBorrowedPassword(password, passwordChars) {
        setArchiveEntryMetaImpl(archive, entryName, modifiedMillis, mode, it, taskId)
    }
}
