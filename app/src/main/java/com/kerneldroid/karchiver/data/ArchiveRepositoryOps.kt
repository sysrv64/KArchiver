package com.kerneldroid.karchiver.data

import com.kerneldroid.karchiver.data.archive.TaskManager
import com.kerneldroid.karchiver.data.elevation.ElevatedFS
import com.kerneldroid.karchiver.data.elevation.elevatedUidFor
import com.kerneldroid.karchiver.data.elevation.requireCaps
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val NATIVE_ENGINE_UNAVAILABLE = "Native archive engine (libkarchiver_rs) is unavailable"

internal fun isNonRetryableArchiveError(e: Throwable): Boolean {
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
        msg.contains("deflate64", ignoreCase = true) ||
        msg.contains("libkarchiver_rs", ignoreCase = true)
}

internal suspend fun FileSystemRepository.compressImpl(
    sources: List<File>,
    dest: File,
    format: CompressFormat,
    password: String?,
    taskId: Long,
    level: Int,
    encryptHeader: Boolean,
    splitSizeBytes: Long,
    elevated: ElevatedFS?,
    passwordChars: CharArray?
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
        if (result.isSuccess && destViaElevated && elevated != null) {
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
    } finally {
        for (dir in stagingDirs) {
            runCatching { dir.deleteRecursively() }
        }
    }
}

internal suspend fun FileSystemRepository.extractImpl(
    archive: File,
    destDir: File,
    password: String?,
    elevated: ElevatedFS?,
    elevationMode: String,
    onlyNames: List<String>?,
    taskId: Long,
    relaxLimits: Boolean,
    passwordChars: CharArray?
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

private suspend fun FileSystemRepository.tryPfdExtract(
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

private suspend fun FileSystemRepository.trySafExtract(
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
        throw IllegalStateException(NATIVE_ENGINE_UNAVAILABLE)
    }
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

private fun extractFilteredLocal(
    archive: File,
    names: List<String>,
    destDir: File,
    password: String?,
    taskId: Long = 0L,
    relaxLimits: Boolean = false,
    passwordChars: CharArray? = null
) {
    if (!RustBridge.isLoaded()) {
        throw IllegalStateException(NATIVE_ENGINE_UNAVAILABLE)
    }
    val hasPassword = (passwordChars != null && passwordChars.isNotEmpty()) || !password.isNullOrEmpty()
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
}

private suspend fun FileSystemRepository.extractElevated(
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
        if (!RustBridge.isLoaded()) throw IllegalStateException(NATIVE_ENGINE_UNAVAILABLE)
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
