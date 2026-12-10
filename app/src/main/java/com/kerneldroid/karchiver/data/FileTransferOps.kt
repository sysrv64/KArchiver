package com.kerneldroid.karchiver.data

import com.kerneldroid.karchiver.data.archive.TaskManager
import com.kerneldroid.karchiver.data.elevation.ElevatedFS
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val COPY_BUFFER_SIZE = 64 * 1024

fun transactionalCopy(
    src: File,
    dst: File,
    isCancelled: () -> Boolean = { false },
    onBytesCopied: (Long) -> Unit = {},
    preserveNestedLinks: Boolean = false
) {
    if (isCancelled()) throw CancellationException("Cancelled")
    val parent = dst.parentFile ?: dst.absoluteFile.parentFile
    parent?.mkdirs()
    val part = File(parent, ".${dst.name}.${UUID.randomUUID()}.karchiver-part")
    val buf = ByteArray(COPY_BUFFER_SIZE)
    try {
        val srcIsSymlink = runCatching { Files.isSymbolicLink(src.toPath()) }.getOrDefault(false)
        if (srcIsSymlink) {
            val linkTarget = Files.readSymbolicLink(src.toPath())
            Files.createSymbolicLink(part.toPath(), linkTarget)
        } else {
            copyTreeToPart(src, part, buf, isCancelled, onBytesCopied, preserveNestedLinks)
        }
        if (isCancelled()) throw CancellationException("Cancelled")

        val dstPath = dst.toPath()
        val partPath = part.toPath()
        val dstExists = Files.exists(dstPath, LinkOption.NOFOLLOW_LINKS)
        val dstIsDir = dstExists && !Files.isSymbolicLink(dstPath) && dst.isDirectory
        val partIsDir = !Files.isSymbolicLink(partPath) && part.isDirectory

        if (!dstExists) {
            moveAtomicOrThrow(part, dst)
        } else if (!dstIsDir && !partIsDir) {
            Files.move(partPath, dstPath, StandardCopyOption.REPLACE_EXISTING)
        } else {
            val bak = File(parent, ".${dst.name}.${UUID.randomUUID()}.karchiver-bak")
            moveAtomicOrThrow(dst, bak)
            try {
                moveAtomicOrThrow(part, dst)
            } catch (t: Throwable) {
                runCatching { moveAtomicOrThrow(bak, dst) }
                throw t
            }
            deleteSingle(bak)
        }
    } finally {
        runCatching {
            if (Files.exists(part.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                deleteSingle(part)
            }
        }
    }
}

private fun copyTreeToPart(
    src: File,
    target: File,
    buf: ByteArray,
    isCancelled: () -> Boolean,
    onBytesCopied: (Long) -> Unit,
    preserveNestedLinks: Boolean
) {
    if (isCancelled()) throw CancellationException("Cancelled")
    if (runCatching { Files.isSymbolicLink(src.toPath()) }.getOrDefault(false)) {
        if (preserveNestedLinks) Files.createSymbolicLink(target.toPath(), Files.readSymbolicLink(src.toPath()))
        return
    }
    if (src.isDirectory) {
        if (!target.mkdirs() && !target.isDirectory) {
            error("Failed to create directory: ${target.name}")
        }
        val children = src.listFiles() ?: error("Failed to list directory: ${src.name}")
        for (child in children) {
            if (isCancelled()) throw CancellationException("Cancelled")
            copyTreeToPart(child, File(target, child.name), buf, isCancelled, onBytesCopied, preserveNestedLinks)
        }
    } else {
        target.parentFile?.mkdirs()
        src.inputStream().use { input ->
            target.outputStream().use { output ->
                while (true) {
                    if (isCancelled()) throw CancellationException("Cancelled")
                    val n = input.read(buf)
                    if (n < 0) break
                    if (n > 0) {
                        output.write(buf, 0, n)
                        onBytesCopied(n.toLong())
                    }
                }
            }
        }
    }
}

private fun moveAtomicOrThrow(from: File, to: File) {
    if (!from.renameTo(to)) {
        Files.move(from.toPath(), to.toPath())
    }
}

internal fun canonicalPathSafe(file: File): String =
    runCatching { file.canonicalPath }.getOrElse { file.absolutePath }

internal fun isDescendantOrSameDir(sourceDir: File, dest: File): Boolean {
    if (!sourceDir.isDirectory) return false
    val srcCanon = canonicalPathSafe(sourceDir)
    val dstCanon = canonicalPathSafe(dest)
    return dstCanon == srcCanon || dstCanon.startsWith(srcCanon + File.separator)
}

internal fun validateCopyPlan(plan: List<CopyItem>, destDir: File): List<CopyItem> {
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

internal fun tryAtomicMove(src: File, dst: File): Boolean {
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
            onBytesCopied = onBytesCopied
        )
    }
}

internal fun stagePfd(pfd: android.os.ParcelFileDescriptor, dir: File, name: String): File? = try {
    dir.mkdirs()
    val out = File(dir, name)
    java.io.FileInputStream(pfd.fileDescriptor).use { input ->
        out.outputStream().use { output -> input.copyTo(output) }
    }
    out
} catch (_: Exception) {
    null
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
    } catch (_: Exception) {
        false
    }
}

internal suspend fun FileSystemRepository.safItemsFor(dir: File): List<FileItem>? {
    if (!safAutoFallback) return null
    val bridge = safBridge ?: return null
    return try {
        bridge.itemsFor(dir, safVolumes)
    } catch (_: Exception) {
        null
    }
}

internal suspend fun FileSystemRepository.trySafDelete(files: List<File>): Boolean {
    if (!safAutoFallback) return false
    val bridge = safBridge ?: return false
    return try {
        bridge.deleteTargets(files, safVolumes)
    } catch (_: Exception) {
        false
    }
}

internal suspend fun FileSystemRepository.trySafRename(file: File, newName: String): Boolean {
    if (!safAutoFallback) return false
    val bridge = safBridge ?: return false
    return try {
        bridge.rename(file, newName, safVolumes)
    } catch (_: Exception) {
        false
    }
}

internal suspend fun FileSystemRepository.trySafMakeDir(parent: File, name: String): Boolean {
    if (!safAutoFallback) return false
    val bridge = safBridge ?: return false
    return try {
        bridge.makeDir(parent, name, safVolumes)
    } catch (_: Exception) {
        false
    }
}

internal suspend fun FileSystemRepository.trySafCreateFile(parent: File, name: String): Boolean {
    if (!safAutoFallback) return false
    val bridge = safBridge ?: return false
    return try {
        bridge.createFile(parent, name, safVolumes)
    } catch (_: Exception) {
        false
    }
}

internal suspend fun FileSystemRepository.trySafCopy(plan: List<CopyItem>, destDir: File, move: Boolean): Boolean {
    if (!safAutoFallback) return false
    val bridge = safBridge ?: return false
    return try {
        bridge.copyInTree(plan, destDir, move, safVolumes)
    } catch (_: Exception) {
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
                bridge.stageInTree(item.source, safVolumes, stageRoot) ?: return false
            } else {
                item.source
            }
            try {
                transactionalCopy(
                    src = effective,
                    dst = File(destDir, item.destName),
                    isCancelled = isCancelled,
                    preserveNestedLinks = move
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
                val removed = existsLocalNoFollow(src) && deleteSingle(src)
                if (!removed && !bridge.deleteTargets(listOf(src), safVolumes)) {
                    return false
                }
            }
        }
        true
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    } finally {
        runCatching { deleteSingle(stageRoot) }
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
    elevated.mkdirs(destDir)
    for (item in plan) {
        if (isCancelled()) throw CancellationException("Cancelled")
        val dst = File(destDir, item.destName)
        val dstExists = dst.exists() || runCatching { elevated.stat(dst.absolutePath) }.getOrNull() != null
        if (move && !dstExists && elevated.rename(item.source, dst)) {
            continue
        }
        if (move && existsLocalNoFollow(item.source) && !isLinkFreeTree(item.source)) return false
        if (!elevated.copyInto(item.source, dst)) {
            return false
        }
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
    val rawPlan = buildCopyPlan(sources, present, policy)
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
        if (useSafFirst(destDir) && withTransferStaging(taskId) { trySafCopy(plan, destDir, move = false) }) {
            onProgress(totalBytes, totalBytes)
            return@runCatching
        }
        nativeCopy(plan, destDir, isCancelled = isCancelled) { delta ->
            doneBytes += delta
            onProgress(doneBytes, totalBytes)
        }
    }.recoverCatching { e ->
        if (e is CancellationException) throw e
        if (withTransferStaging(taskId) {
                tryElevatedCopyOrMove(plan, destDir, move = false, elevated = elevated, isCancelled = isCancelled)
            }
        ) {
            onProgress(totalBytes, totalBytes)
            return@recoverCatching
        }
        if (!withTransferStaging(taskId) {
                trySafCopy(plan, destDir, move = false) ||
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
    val rawPlan = buildCopyPlan(sources, present, policy)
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
    val pending = ArrayList<CopyItem>(plan)
    val copiedPendingDelete = ArrayList<File>()
    runCatching {
        if (isCancelled()) throw CancellationException("Cancelled")
        if (useSafFirst(destDir) && withTransferStaging(taskId) { trySafCopy(pending, destDir, move = true) }) {
            pending.clear()
            onProgress(totalBytes, totalBytes)
            return@runCatching
        }
        val notMoved = ArrayList<CopyItem>()
        for (item in pending) {
            if (isCancelled()) throw CancellationException("Cancelled")
            val itemBytes = computeFileBytes(item.source, isCancelled)
            val dst = File(destDir, item.destName)
            if (!tryAtomicMove(item.source, dst)) {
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
                    preserveNestedLinks = true
                )
                iter.remove()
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
        if (e is CancellationException) throw e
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
                trySafCopy(pending, destDir, move = true) ||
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
        if (!trySafCopy(plan, parent, move = false) && !trySafSourceCopyOrMove(plan, parent, move = false)) throw e
    }
}

internal suspend fun FileSystemRepository.moveExactImpl(
    src: File,
    dst: File,
    elevated: ElevatedFS?
): Result<Unit> = withContext(Dispatchers.IO) {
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
            transactionalCopy(src, dst, preserveNestedLinks = true)
            nativeDelete(listOf(src))
        }
        moved = true
    }.recoverCatching { e ->
        if (moved) return@recoverCatching
        if (tryElevatedCopyOrMove(plan, parent, move = true, elevated = elevated)) return@recoverCatching
        if (!trySafCopy(plan, parent, move = true) && !trySafSourceCopyOrMove(plan, parent, move = true)) throw e
    }
}
