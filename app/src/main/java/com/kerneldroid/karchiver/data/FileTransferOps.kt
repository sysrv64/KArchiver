package com.kerneldroid.karchiver.data

import com.kerneldroid.karchiver.data.archive.TaskManager
import com.kerneldroid.karchiver.data.elevation.ElevatedFS
import com.kerneldroid.karchiver.data.elevation.RootEngine
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class TransferSourceChangedException(file: File) :
    IOException("Source changed during transfer: ${file.name}")

internal fun checkTransferActive(isCancelled: () -> Boolean) {
    if (isCancelled()) throw CancellationException("Cancelled")
}

fun transactionalCopy(
    src: File,
    dst: File,
    isCancelled: () -> Boolean = { false },
    onBytesCopied: (Long) -> Unit = {},
    preserveNestedLinks: Boolean = false,
    replaceExisting: Boolean = true
) {
    checkTransferActive(isCancelled)
    val parent = dst.absoluteFile.parentFile ?: error("No parent directory")
    if (src.isDirectory && !Files.isSymbolicLink(src.toPath())) {
        val from = File(canonicalPathSafe(src)).toPath()
        require(!File(canonicalPathSafe(parent)).toPath().startsWith(from)) {
            "Cannot copy a directory into itself: ${src.name}"
        }
    }
    parent.mkdirs()
    // Never append to the destination name: it may already occupy NAME_MAX.
    val part = File(parent, ".${UUID.randomUUID()}.karchiver-part")
    try {
        copyTreeToPart(src, part, isCancelled, onBytesCopied, preserveNestedLinks)
        checkTransferActive(isCancelled)
        publishSibling(part, dst, replaceExisting)
    } finally {
        if (existsLocalNoFollow(part)) deleteSingle(part)
    }
}

internal fun publishSibling(part: File, dst: File, replaceExisting: Boolean) {
    val staged = part.toPath()
    val target = dst.toPath()
    if (!replaceExisting || !existsLocalNoFollow(dst)) {
        // Deliberately no ATOMIC_MOVE here: providers may ignore the absence of
        // REPLACE_EXISTING with that option. Do not clobber a late arrival.
        Files.move(staged, target)
        return
    }
    if (!Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS) &&
        !Files.isDirectory(staged, LinkOption.NOFOLLOW_LINKS)
    ) {
        try {
            Files.move(staged, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            return
        } catch (_: AtomicMoveNotSupportedException) {
            // Preserve the old payload on stores without atomic replacement.
        }
    }
    val backup = File(dst.absoluteFile.parentFile, ".${UUID.randomUUID()}.karchiver-bak")
    Files.move(target, backup.toPath())
    try {
        Files.move(staged, target)
    } catch (failure: Throwable) {
        // If rollback is also impossible, leave the backup intact.
        runCatching { Files.move(backup.toPath(), target) }.exceptionOrNull()?.let(failure::addSuppressed)
        throw failure
    }
    deleteSingle(backup)
}

internal fun checkSourceUnchanged(path: Path, before: BasicFileAttributes) {
    val after = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    if (before.lastModifiedTime() != after.lastModifiedTime() || before.size() != after.size() ||
        before.fileKey() != after.fileKey()
    ) throw TransferSourceChangedException(path.toFile())
}

private fun copyTreeToPart(
    src: File,
    target: File,
    isCancelled: () -> Boolean,
    onBytesCopied: (Long) -> Unit,
    preserveNestedLinks: Boolean
) {
    val buffer = ByteArray(COPY_BUFFER_SIZE)
    val root = src.toPath()
    val staged = target.toPath()
    val dirAttrs = ArrayDeque<BasicFileAttributes>()
    // Walk iteratively and create each child exclusively. If two names alias
    // on the receiving volume, neither may silently replace the other.
    Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
        private fun output(path: Path) = if (path == root) staged else staged.resolve(root.relativize(path))

        override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
            checkTransferActive(isCancelled)
            Files.createDirectory(output(dir))
            dirAttrs.addLast(attrs)
            return FileVisitResult.CONTINUE
        }

        override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
            if (exc != null) throw exc
            checkTransferActive(isCancelled)
            val attrs = dirAttrs.removeLast()
            checkSourceUnchanged(dir, attrs)
            runCatching { Files.setLastModifiedTime(output(dir), attrs.lastModifiedTime()) }
            return FileVisitResult.CONTINUE
        }

        override fun visitFile(path: Path, attrs: BasicFileAttributes): FileVisitResult {
            checkTransferActive(isCancelled)
            val out = output(path)
            if (attrs.isSymbolicLink) {
                if (path == root || preserveNestedLinks) Files.createSymbolicLink(out, Files.readSymbolicLink(path))
                return FileVisitResult.CONTINUE
            }
            Files.newInputStream(path).use { input ->
                Files.newOutputStream(out, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { stream ->
                    transferStream(
                        input, stream, isCancelled, attrs.size().takeIf { it > 0L }, buffer, onBytesCopied = onBytesCopied
                    )
                }
            }
            checkTransferActive(isCancelled)
            checkSourceUnchanged(path, attrs)
            // Timestamp support varies across Android volumes.
            runCatching { Files.setLastModifiedTime(out, attrs.lastModifiedTime()) }
            return FileVisitResult.CONTINUE
        }
    })
}

internal fun canonicalPathSafe(file: File): String =
    runCatching { file.canonicalPath }.getOrElse { file.absolutePath }

internal fun validateCopyPlan(
    plan: List<CopyItem>,
    destDir: File,
    move: Boolean = false
): List<CopyItem> {
    val filtered = ArrayList<CopyItem>(plan.size)
    val sources = HashSet<File>()
    val destinations = HashSet<File>()
    for (item in plan) {
        val dst = File(destDir, item.destName)
        val srcPath = File(canonicalPathSafe(item.source))
        val dstPath = File(canonicalPathSafe(dst))
        if (srcPath == dstPath) continue
        require(!dstPath.toPath().startsWith(srcPath.toPath())) {
            "Cannot copy or move a folder into itself: ${item.source.name}"
        }
        if (!item.replaceExisting && existsLocalNoFollow(dst)) throw FileAlreadyExistsException(dst.path)
        if (!sources.add(srcPath) && move) error("Repeated move source: ${item.source.name}")
        require(destinations.add(dstPath)) { "Duplicate transfer target: ${dst.name}" }
        filtered.add(item)
    }
    // Search selections can span several directories. Check every source
    // ancestor before starting any write, without a quadratic pair scan.
    for (source in sources) {
        var path: File? = source
        while (path != null) {
            require(path !in destinations) { "Cannot replace a selected source or its parent: ${source.name}" }
            require(!move || path == source || path !in sources) {
                "Cannot move a folder together with its contents: ${source.name}"
            }
            path = path.parentFile
        }
    }
    return filtered
}

internal fun existsLocalNoFollow(file: File): Boolean =
    runCatching { Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS) }.getOrElse { file.exists() }

// SAF cannot represent symbolic links. Never delete a source after a lossy move.
internal fun isLinkFreeTree(file: File): Boolean = runCatching {
    if (!existsLocalNoFollow(file)) return false
    var linkFree = true
    Files.walkFileTree(file.toPath(), object : SimpleFileVisitor<Path>() {
        override fun visitFile(path: Path, attrs: BasicFileAttributes): FileVisitResult {
            if (attrs.isSymbolicLink) {
                linkFree = false
                return FileVisitResult.TERMINATE
            }
            return FileVisitResult.CONTINUE
        }
    })
    linkFree
}.getOrDefault(false)

internal fun deleteSingle(file: File): Boolean {
    return runCatching {
        val root = file.toPath()
        if (Files.notExists(root, LinkOption.NOFOLLOW_LINKS)) return true
        Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
            override fun visitFile(path: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.deleteIfExists(path)
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                if (exc != null) throw exc
                Files.deleteIfExists(dir)
                return FileVisitResult.CONTINUE
            }
        })
        true
    }.getOrDefault(false)
}

internal fun nativeDelete(sources: List<File>) {
    val failed = sources.filterNot(::deleteSingle)
    if (failed.isNotEmpty()) error("Delete failed")
}

internal fun computeFileBytes(root: File, isCancelled: () -> Boolean = { false }): Long {
    if (isCancelled()) throw CancellationException("Cancelled")
    if (runCatching { Files.isSymbolicLink(root.toPath()) }.getOrDefault(false)) return 0L
    if (!root.isDirectory) return root.length().coerceAtLeast(0L)
    var total = 0L
    val stack = ArrayDeque<File>()
    stack.add(root)
    while (stack.isNotEmpty()) {
        if (isCancelled()) throw CancellationException("Cancelled")
        val dir = stack.removeLast()
        val kids = dir.listFiles() ?: continue
        for (kid in kids) {
            if (isCancelled()) throw CancellationException("Cancelled")
            if (runCatching { Files.isSymbolicLink(kid.toPath()) }.getOrDefault(false)) continue
            if (kid.isDirectory) stack.add(kid) else total += kid.length().coerceAtLeast(0L)
        }
    }
    return total
}

internal fun computePlanTotalBytes(plan: List<CopyItem>, isCancelled: () -> Boolean = { false }): Long {
    var total = 0L
    for (item in plan) {
        total += computeFileBytes(item.source, isCancelled)
    }
    return total
}

internal fun tryAtomicMove(src: File, dst: File, replaceExisting: Boolean = true): Boolean {
    val parent = dst.absoluteFile.parentFile ?: return false
    parent.mkdirs()
    if (!replaceExisting && existsLocalNoFollow(dst)) throw FileAlreadyExistsException(dst.path)
    return try {
        if (replaceExisting) {
            Files.move(src.toPath(), dst.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } else {
            // Do not let Files.move turn a cross-volume move into an
            // uncancellable copy followed by deletion of the source.
            val fromParent = src.absoluteFile.parentFile ?: return false
            if (Files.getFileStore(fromParent.toPath()) != Files.getFileStore(parent.toPath())) return false
            Files.move(src.toPath(), dst.toPath())
        }
        true
    } catch (e: FileAlreadyExistsException) {
        if (!replaceExisting) throw e
        false
    } catch (_: Exception) {
        false
    }
}

internal fun nativeCopy(
    plan: List<CopyItem>,
    destDir: File,
    isCancelled: () -> Boolean = { false },
    onBytesCopied: (Long) -> Unit = {}
) {
    destDir.mkdirs()
    plan.forEach { item ->
        if (isCancelled()) throw CancellationException("Cancelled")
        val dst = File(destDir, item.destName)
        transactionalCopy(
            src = item.source,
            dst = dst,
            isCancelled = isCancelled,
            onBytesCopied = onBytesCopied,
            replaceExisting = item.replaceExisting
        )
    }
}

/** External sharing must honor the same selected document provider as browsing.
 * A granted-but-failing preferred SAF route must not silently read another facade. */
internal suspend fun stageOpenThroughAuthorizedRoute(
    preferSaf: Boolean,
    localReadable: Boolean,
    copyLocal: suspend () -> Boolean,
    copySaf: suspend () -> Boolean,
    copyElevated: suspend () -> Boolean
): Boolean = when {
    preferSaf -> copySaf()
    localReadable -> copyLocal()
    copySaf() -> true
    else -> copyElevated()
}

internal fun stagePfd(
    pfd: android.os.ParcelFileDescriptor,
    dir: File,
    name: String,
    isCancelled: () -> Boolean = { false },
    maxBytes: Long = Long.MAX_VALUE
): File? {
    val out = File(dir, name)
    var created = false
    var handedOff = false
    return try {
        checkTransferActive(isCancelled)
        val size = pfd.statSize.takeIf { it >= 0 }
        handedOff = true
        android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input ->
            Files.newOutputStream(out.toPath(), StandardOpenOption.CREATE_NEW).use { output ->
                created = true
                transferStream(input, output, isCancelled, expectedBytes = size, maxBytes = maxBytes)
            }
        }
        out
    } catch (e: Exception) {
        if (created) runCatching { out.delete() }
        e.rethrowIfTransferAborted()
        null
    } finally {
        if (!handedOff) closeQuietly(pfd)
    }
}

internal fun closeQuietly(pfd: android.os.ParcelFileDescriptor) {
    try {
        pfd.close()
    } catch (_: Exception) {
    }
}

internal suspend fun FileSystemRepository.useSafFirst(dir: File): Boolean {
    if (!safAutoFallback) return false
    val bridge = safBridge ?: return false
    return try {
        bridge.safFirstReady(dir, safVolumes, safPreferredVolumes)
    } catch (e: Exception) {
        e.rethrowIfTransferAborted()
        false
    }
}

internal suspend fun FileSystemRepository.safItemsFor(
    dir: File, requireFileSizes: Boolean = false, maxEntries: Int = Int.MAX_VALUE
): List<FileItem>? {
    if (!safAutoFallback) return null
    val bridge = safBridge ?: return null
    return try {
        bridge.itemsFor(dir, safVolumes, requireFileSizes, maxEntries)
    } catch (e: Exception) {
        e.rethrowIfTransferAborted()
        null
    }
}

internal suspend fun FileSystemRepository.trySafDelete(files: List<File>): Boolean {
    if (!safAutoFallback) return false
    val bridge = safBridge ?: return false
    return try {
        bridge.deleteTargets(files, safVolumes)
    } catch (e: Exception) {
        e.rethrowIfTransferAborted()
        false
    }
}

internal suspend fun FileSystemRepository.trySafRename(file: File, newName: String): Boolean {
    if (!safAutoFallback) return false
    val bridge = safBridge ?: return false
    return try {
        bridge.rename(file, newName, safVolumes)
    } catch (e: Exception) {
        e.rethrowIfTransferAborted()
        false
    }
}

internal suspend fun FileSystemRepository.trySafMakeDir(parent: File, name: String): Boolean {
    if (!safAutoFallback) return false
    val bridge = safBridge ?: return false
    return try {
        bridge.makeDir(parent, name, safVolumes)
    } catch (e: Exception) {
        e.rethrowIfTransferAborted()
        false
    }
}

internal suspend fun FileSystemRepository.trySafCreateFile(parent: File, name: String): Boolean {
    if (!safAutoFallback) return false
    val bridge = safBridge ?: return false
    return try {
        bridge.createFile(parent, name, safVolumes)
    } catch (e: Exception) {
        e.rethrowIfTransferAborted()
        false
    }
}

internal suspend fun FileSystemRepository.trySafCopy(
    plan: List<CopyItem>,
    destDir: File,
    move: Boolean,
    isCancelled: () -> Boolean
): Boolean {
    if (!safAutoFallback) return false
    val bridge = safBridge ?: return false
    return try {
        bridge.copyInTree(plan, destDir, move, safVolumes, isCancelled)
    } catch (e: Exception) {
        e.rethrowIfTransferAborted()
        false
    }
}

internal suspend fun FileSystemRepository.trySafSourceCopyOrMove(
    plan: List<CopyItem>,
    destDir: File,
    move: Boolean,
    isCancelled: () -> Boolean = { false }
): Boolean {
    if (!safAutoFallback) return false
    val bridge = safBridge ?: return false
    val tmp = tempDir ?: return false
    val destWritable = runCatching {
        destDir.canWrite() || (!destDir.exists() && destDir.parentFile?.canWrite() == true)
    }.getOrDefault(false)
    if (!destWritable) return false
    if (plan.none { bridge.needsStaging(it.source) }) return false
    if (!plan.all { !bridge.needsStaging(it.source) || bridge.hasGrantFor(it.source, safVolumes) }) return false
    tmp.mkdirs()
    val stageRoot = File(tmp, "saf-src-" + System.nanoTime()).apply { mkdirs() }
    val copiedSources = ArrayList<File>(plan.size)
    return try {
        destDir.mkdirs()
        for (item in plan) {
            if (isCancelled()) throw CancellationException("Cancelled")
            val effective = if (bridge.needsStaging(item.source)) {
                bridge.stageInTree(item.source, safVolumes, stageRoot, isCancelled) ?: return false
            } else {
                item.source
            }
            try {
                transactionalCopy(
                    src = effective,
                    dst = File(destDir, item.destName),
                    isCancelled = isCancelled,
                    preserveNestedLinks = move,
                    replaceExisting = item.replaceExisting
                )
            } finally {
                if (effective != item.source) {
                    runCatching { deleteSingle(effective) }
                }
            }
            copiedSources.add(item.source)
        }
        if (move) {
            for (src in copiedSources) {
                checkTransferActive(isCancelled)
                val removed = existsLocalNoFollow(src) && deleteSingle(src)
                if (!removed && !bridge.deleteTargets(listOf(src), safVolumes)) {
                    return false
                }
            }
        }
        true
    } catch (e: Exception) {
        e.rethrowIfTransferAborted()
        false
    } finally {
        runCatching { deleteSingle(stageRoot) }
    }
}

/** The existing broker copy/rename operations can replace a target. A failed stat
 * is not an exclusive-create primitive. A create-only copy into a locally writable
 * destination can instead stage protected bytes privately, then use the existing
 * local non-replacing publisher. Do not delete remote sources using this fallback. */
private suspend fun FileSystemRepository.tryElevatedCreateOnlyToLocal(
    plan: List<CopyItem>,
    destDir: File,
    elevated: ElevatedFS,
    isCancelled: () -> Boolean
): Boolean {
    val cache = tempDir ?: return false
    val localDestination = destDir.isDirectory && destDir.canWrite()
    if (!localDestination || (!cache.isDirectory && !cache.mkdirs())) return false
    // Validate every known collision before staging any bytes.
    validateCopyPlan(plan, destDir)
    val stageRoot = Files.createTempDirectory(cache.toPath(), "elevated-create-").toFile()
    return try {
        for ((index, item) in plan.withIndex()) {
            checkTransferActive(isCancelled)
            val stage = File(stageRoot, index.toString())
            val source = if (item.source.canRead()) item.source else {
                if (!canUseElevatedForPath(item.source.absolutePath, write = false)) return false
                if (!elevated.copyInto(item.source, stage) || !existsLocalNoFollow(stage)) return false
                stage
            }
            try {
                transactionalCopy(source, File(destDir, item.destName), isCancelled = isCancelled,
                    replaceExisting = item.replaceExisting)
            } finally {
                if (source == stage) deleteSingle(stage)
            }
        }
        true
    } finally {
        deleteSingle(stageRoot)
    }
}

internal suspend fun FileSystemRepository.tryElevatedCopyOrMove(
    plan: List<CopyItem>,
    destDir: File,
    move: Boolean,
    elevated: ElevatedFS?,
    isCancelled: () -> Boolean = { false }
): Boolean {
    if (elevated == null) return false
    if (!canUseElevatedForPath(destDir.absolutePath, write = true)) return false
    if (move && !plan.all { canUseElevatedForPath(it.source.absolutePath, write = true) }) return false
    if (!move && !plan.all { it.source.canRead() || canUseElevatedForPath(it.source.absolutePath, write = false) }) return false
    if (plan.any { !it.replaceExisting }) {
        // Never pass a create-only request to a replace-capable privileged backend.
        // The caller may still complete through its existing SAF fallback.
        if (move) return false
        return tryElevatedCreateOnlyToLocal(plan, destDir, elevated, isCancelled)
    }
    // Root copy creates directories only after validating the trusted parent chain.
    if (elevated !== RootEngine) elevated.mkdirs(destDir)
    for (item in plan) {
        if (isCancelled()) throw CancellationException("Cancelled")
        val dst = File(destDir, item.destName)
        val dstExists = dst.exists() || runCatching { elevated.stat(dst.absolutePath) }.getOrNull() != null
        if (!item.replaceExisting && dstExists) throw FileAlreadyExistsException(dst.path)
        if (move && !dstExists && elevated.rename(item.source, dst)) {
            continue
        }
        if (move && existsLocalNoFollow(item.source) && !isLinkFreeTree(item.source)) return false
        if (!elevated.copyInto(item.source, dst)) {
            return false
        }
        checkTransferActive(isCancelled)
        if (move && !elevated.deleteRecursively(listOf(item.source))) {
            return false
        }
    }
    return true
}

private inline fun <T> withTransferStaging(taskId: Long, block: () -> T): T =
    if (taskId > 0L) TaskManager.withStaging(taskId, block) else block()

internal suspend fun FileSystemRepository.tryElevatedDelete(
    files: List<File>,
    elevated: ElevatedFS?
): Boolean {
    if (elevated == null || files.isEmpty()) return false
    if (!files.all { canUseElevatedForPath(it.absolutePath, write = true) }) return false
    return elevated.deleteRecursively(files)
}

internal suspend fun FileSystemRepository.copyImpl(
    sources: List<File>,
    destDir: File,
    policy: ConflictPolicy,
    existingNames: Set<String>?,
    elevated: ElevatedFS?,
    isCancelled: () -> Boolean,
    onProgress: (done: Long, total: Long) -> Unit,
    taskId: Long = 0L
): Result<Unit> = withContext(Dispatchers.IO) {
    val present = existingNames ?: listNames(destDir, elevated)
    val rawPlan = buildCopyPlan(sources, present, policy, destDir)
    val plan = try {
        validateCopyPlan(rawPlan, destDir)
    } catch (e: Exception) {
        return@withContext Result.failure(e)
    }
    if (plan.isEmpty()) return@withContext Result.success(Unit)
    val totalBytes = try {
        computePlanTotalBytes(plan, isCancelled)
    } catch (e: CancellationException) {
        return@withContext Result.failure(e)
    }
    var doneBytes = 0L
    onProgress(0L, totalBytes)
    runCatching {
        if (isCancelled()) throw CancellationException("Cancelled")
        if (useSafFirst(destDir) && withTransferStaging(taskId) { trySafCopy(plan, destDir, move = false, isCancelled = isCancelled) }) {
            onProgress(totalBytes, totalBytes)
            return@runCatching
        }
        nativeCopy(plan, destDir, isCancelled = isCancelled) { delta ->
            doneBytes += delta
            onProgress(doneBytes, totalBytes)
        }
    }.recoverCatching { e ->
        e.rethrowIfTransferAborted()
        if (withTransferStaging(taskId) {
                tryElevatedCopyOrMove(plan, destDir, move = false, elevated = elevated, isCancelled = isCancelled)
            }
        ) {
            onProgress(totalBytes, totalBytes)
            return@recoverCatching
        }
        if (!withTransferStaging(taskId) {
                trySafCopy(plan, destDir, move = false, isCancelled = isCancelled) ||
                    trySafSourceCopyOrMove(plan, destDir, move = false, isCancelled = isCancelled)
            }
        ) throw e
        onProgress(totalBytes, totalBytes)
    }
}

internal suspend fun FileSystemRepository.cutImpl(
    sources: List<File>,
    destDir: File,
    policy: ConflictPolicy,
    existingNames: Set<String>?,
    elevated: ElevatedFS?,
    isCancelled: () -> Boolean,
    onProgress: (done: Long, total: Long) -> Unit,
    taskId: Long = 0L
): Result<Unit> = withContext(Dispatchers.IO) {
    val present = existingNames ?: listNames(destDir, elevated)
    val rawPlan = buildCopyPlan(sources, present, policy, destDir)
    val plan = try {
        validateCopyPlan(rawPlan, destDir, move = true)
    } catch (e: Exception) {
        return@withContext Result.failure(e)
    }
    if (plan.isEmpty()) return@withContext Result.success(Unit)
    val totalBytes = try {
        computePlanTotalBytes(plan, isCancelled)
    } catch (e: CancellationException) {
        return@withContext Result.failure(e)
    }
    var doneBytes = 0L
    onProgress(0L, totalBytes)
    val pending = ArrayList<CopyItem>(plan)
    val copiedPendingDelete = ArrayList<File>()
    runCatching {
        if (isCancelled()) throw CancellationException("Cancelled")
        if (useSafFirst(destDir) && withTransferStaging(taskId) { trySafCopy(pending, destDir, move = true, isCancelled = isCancelled) }) {
            pending.clear()
            onProgress(totalBytes, totalBytes)
            return@runCatching
        }
        val notMoved = ArrayList<CopyItem>()
        for (item in pending) {
            if (isCancelled()) throw CancellationException("Cancelled")
            val itemBytes = computeFileBytes(item.source, isCancelled)
            val dst = File(destDir, item.destName)
            if (!tryAtomicMove(item.source, dst, item.replaceExisting)) {
                notMoved.add(item)
            } else {
                doneBytes += itemBytes
                onProgress(doneBytes, totalBytes)
            }
        }
        pending.clear()
        pending.addAll(notMoved)
        if (pending.isNotEmpty()) {
            destDir.mkdirs()
            val iter = pending.iterator()
            while (iter.hasNext()) {
                val item = iter.next()
                if (isCancelled()) throw CancellationException("Cancelled")
                val dst = File(destDir, item.destName)
                transactionalCopy(
                    src = item.source,
                    dst = dst,
                    isCancelled = isCancelled,
                    onBytesCopied = { delta ->
                        doneBytes += delta
                        onProgress(doneBytes, totalBytes)
                    },
                    preserveNestedLinks = true,
                    replaceExisting = item.replaceExisting
                )
                iter.remove()
                checkTransferActive(isCancelled)
                if (existsLocalNoFollow(item.source) && !deleteSingle(item.source)) {
                    copiedPendingDelete.add(item.source)
                }
            }
            if (copiedPendingDelete.isNotEmpty()) {
                val remainingSources = copiedPendingDelete.toList()
                val deleted = withTransferStaging(taskId) {
                    trySafDelete(remainingSources) || tryElevatedDelete(remainingSources, elevated)
                }
                if (!deleted) error("Delete failed")
                copiedPendingDelete.clear()
            }
        }
    }.recoverCatching { e ->
        e.rethrowIfTransferAborted()
        if (copiedPendingDelete.isNotEmpty()) {
            val remainingSources = copiedPendingDelete.toList()
            val deleted = withTransferStaging(taskId) {
                trySafDelete(remainingSources) || tryElevatedDelete(remainingSources, elevated)
            }
            if (deleted) copiedPendingDelete.clear()
        }
        if (pending.isEmpty()) {
            if (copiedPendingDelete.isEmpty()) return@recoverCatching
            throw e
        }
        if (withTransferStaging(taskId) {
                tryElevatedCopyOrMove(pending, destDir, move = true, elevated = elevated, isCancelled = isCancelled)
            }
        ) {
            if (copiedPendingDelete.isNotEmpty()) throw e
            onProgress(totalBytes, totalBytes)
            return@recoverCatching
        }
        if (!withTransferStaging(taskId) {
                trySafCopy(pending, destDir, move = true, isCancelled = isCancelled) ||
                    trySafSourceCopyOrMove(pending, destDir, move = true, isCancelled = isCancelled)
            }
        ) throw e
        if (copiedPendingDelete.isNotEmpty()) throw e
        onProgress(totalBytes, totalBytes)
    }
}

internal suspend fun FileSystemRepository.copyExactImpl(
    src: File,
    dst: File,
    elevated: ElevatedFS?
): Result<Unit> = withContext(Dispatchers.IO) {
    val isCancelled = transferCancellation()
    val parent = dst.parentFile ?: return@withContext Result.failure(IllegalArgumentException("No parent directory"))
    val plan = try {
        validateCopyPlan(listOf(CopyItem(src, dst.name)), parent)
    } catch (e: Exception) {
        return@withContext Result.failure(e)
    }
    if (plan.isEmpty()) return@withContext Result.success(Unit)
    runCatching {
        if (useSafFirst(parent) && trySafCopy(plan, parent, move = false, isCancelled = isCancelled)) return@runCatching
        nativeCopy(plan, parent, isCancelled = isCancelled)
    }.recoverCatching { e ->
        e.rethrowIfTransferAborted()
        if (tryElevatedCopyOrMove(plan, parent, move = false, elevated = elevated, isCancelled = isCancelled)) return@recoverCatching
        if (!trySafCopy(plan, parent, move = false, isCancelled = isCancelled) && !trySafSourceCopyOrMove(plan, parent, move = false, isCancelled = isCancelled)) throw e
    }
}

internal suspend fun FileSystemRepository.moveExactImpl(
    src: File,
    dst: File,
    elevated: ElevatedFS?
): Result<Unit> = withContext(Dispatchers.IO) {
    val isCancelled = transferCancellation()
    val parent = dst.parentFile ?: return@withContext Result.failure(IllegalArgumentException("No parent directory"))
    val plan = try {
        validateCopyPlan(listOf(CopyItem(src, dst.name)), parent)
    } catch (e: Exception) {
        return@withContext Result.failure(e)
    }
    if (plan.isEmpty()) return@withContext Result.success(Unit)
    var moved = false
    runCatching {
        if (useSafFirst(parent) && trySafCopy(plan, parent, move = true, isCancelled = isCancelled)) {
            moved = true
            return@runCatching
        }
        if (!tryAtomicMove(src, dst)) {
            transactionalCopy(src, dst, isCancelled, preserveNestedLinks = true)
            checkTransferActive(isCancelled)
            nativeDelete(listOf(src))
        }
        moved = true
    }.recoverCatching { e ->
        e.rethrowIfTransferAborted()
        if (moved) return@recoverCatching
        if (tryElevatedCopyOrMove(plan, parent, move = true, elevated = elevated, isCancelled = isCancelled)) return@recoverCatching
        if (!trySafCopy(plan, parent, move = true, isCancelled = isCancelled) && !trySafSourceCopyOrMove(plan, parent, move = true, isCancelled = isCancelled)) throw e
    }
}
