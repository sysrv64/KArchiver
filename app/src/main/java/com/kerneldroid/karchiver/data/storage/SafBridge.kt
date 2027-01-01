package com.kerneldroid.karchiver.data.storage

import com.kerneldroid.karchiver.data.bestEffort
import android.content.Context
import android.net.Uri
import com.kerneldroid.karchiver.data.CopyItem
import com.kerneldroid.karchiver.data.FileItem
import com.kerneldroid.karchiver.data.checkTransferActive
import com.kerneldroid.karchiver.data.deleteSingle
import com.kerneldroid.karchiver.data.rethrowIfTransferAborted
import com.kerneldroid.karchiver.data.existsLocalNoFollow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files

class SafBridge(private val context: Context, private val grants: SafGrants) {

    private val appContext = context.applicationContext

    fun needsStaging(file: File): Boolean {
        return try { !file.canRead() } catch (_: Exception) { true }
    }

    suspend fun hasGrantFor(dir: File, volumes: List<AppVolume>): Boolean {
        return try { bindingFor(dir, volumes) != null } catch (_: Exception) { false }
    }

    suspend fun safFirstReady(dir: File, volumes: List<AppVolume>, preferred: Set<String>): Boolean {
        if (preferred.isEmpty()) return false
        return try {
            val id = grants.volumeIdFor(dir, volumes) ?: return false
            if (id !in preferred) return false
            hasGrantFor(dir, volumes)
        } catch (_: Exception) {
            false
        }
    }

    suspend fun itemsFor(dir: File, volumes: List<AppVolume>): List<FileItem>? =
        itemsFor(dir, volumes, requireFileSizes = false)

    internal suspend fun itemsFor(
        dir: File, volumes: List<AppVolume>, requireFileSizes: Boolean, maxEntries: Int = Int.MAX_VALUE
    ): List<FileItem>? =
        withContext(Dispatchers.IO) {
            try {
                val binding = bindingFor(dir, volumes) ?: return@withContext null
                val entries = SafFs.listEntries(appContext, binding.second, binding.third, requireFileSizes, maxEntries)
                    ?: return@withContext null
                entries.map { entry ->
                    FileItem(
                        file = File(dir, entry.name),
                        name = entry.name,
                        isDirectory = entry.isDir,
                        extension = if (entry.isDir) "" else entry.name.substringAfterLast('.', "").lowercase(),
                        size = if (entry.isDir) 0L else entry.size,
                        lastModified = entry.modified
                    )
                }
            } catch (_: Exception) {
                null
            }
        }

    suspend fun deleteTargets(files: List<File>, volumes: List<AppVolume>): Boolean =
        withContext(Dispatchers.IO) {
            try {
                for (file in files) {
                    val binding = bindingFor(file, volumes, forWrite = true) ?: return@withContext false
                    if (binding.third.isEmpty()) return@withContext false
                    if (!SafFs.deleteRecursively(appContext, binding.second, binding.third)) {
                        return@withContext false
                    }
                }
                true
            } catch (_: Exception) {
                false
            }
        }

    suspend fun makeDir(parent: File, name: String, volumes: List<AppVolume>): Boolean =
        withContext(Dispatchers.IO) {
            try {
                val trimmed = name.trim()
                if (trimmed.isEmpty() || trimmed.contains('/')) return@withContext false
                val binding = bindingFor(parent, volumes, forWrite = true) ?: return@withContext false
                val rel = if (binding.third.isEmpty()) trimmed else binding.third + "/" + trimmed
                SafFs.makeDirs(appContext, binding.second, rel)
            } catch (_: Exception) {
                false
            }
        }

    suspend fun createFile(parent: File, name: String, volumes: List<AppVolume>): Boolean =
        withContext(Dispatchers.IO) {
            try {
                val trimmed = name.trim()
                if (trimmed.isEmpty() || trimmed.contains('/')) return@withContext false
                val binding = bindingFor(parent, volumes, forWrite = true) ?: return@withContext false
                SafFs.createFile(appContext, binding.second, binding.third, trimmed)
            } catch (_: Exception) {
                false
            }
        }

    suspend fun rename(file: File, newName: String, volumes: List<AppVolume>): Boolean =
        withContext(Dispatchers.IO) {
            try {
                if (!SafFs.isSafeDocumentName(newName)) return@withContext false
                val binding = bindingFor(file, volumes, forWrite = true) ?: return@withContext false
                if (binding.third.isEmpty()) return@withContext false
                SafFs.rename(appContext, binding.second, binding.third, newName)
            } catch (_: Exception) {
                false
            }
        }

    suspend fun copyInTree(
        items: List<CopyItem>,
        destDir: File,
        move: Boolean,
        volumes: List<AppVolume>,
        isCancelled: () -> Boolean = { false }
    ): Boolean = withContext(Dispatchers.IO) {
        var stagingDir: File? = null
        try {
            val binding = bindingFor(destDir, volumes, forWrite = true) ?: return@withContext false
            // A top-level link is an actual requested item, not a skippable child.
            if (items.any { Files.isSymbolicLink(it.source.toPath()) }) return@withContext false
            if (move && items.any { existsLocalNoFollow(it.source) && !com.kerneldroid.karchiver.data.isLinkFreeTree(it.source) }) {
                return@withContext false
            }
            for (item in items) {
                checkTransferActive(isCancelled)
                val effectiveSource = if (item.source.canRead()) {
                    item.source
                } else {
                    val dir = stagingDir ?: File(appContext.cacheDir, "saf-copy-${System.nanoTime()}").apply {
                        mkdirs()
                        stagingDir = this
                    }
                    stageInTree(item.source, volumes, dir, isCancelled) ?: return@withContext false
                }
                try {
                    if (!effectiveSource.exists()) return@withContext false
                    val copied = SafFs.copyIn(
                        appContext, binding.second, binding.third, effectiveSource,
                        item.destName, item.replaceExisting, isCancelled
                    )
                    if (!copied) return@withContext false
                } finally {
                    if (effectiveSource != item.source) {
                        bestEffort { deleteSingle(effectiveSource) }
                    }
                }
            }
            if (move) {
                for (item in items) {
                    checkTransferActive(isCancelled)
                    val src = item.source
                    val removed = existsLocalNoFollow(src) && deleteSingle(src)
                    if (!removed) {
                        if (!deleteTargets(listOf(src), volumes)) return@withContext false
                    }
                }
            }
            true
        } catch (e: Exception) {
            e.rethrowIfTransferAborted()
            false
        } finally {
            stagingDir?.let { bestEffort { deleteSingle(it) } }
        }
    }

    suspend fun stageInTree(
        src: File,
        volumes: List<AppVolume>,
        staging: File,
        isCancelled: () -> Boolean = { false }
    ): File? =
        withContext(Dispatchers.IO) {
            try {
                checkTransferActive(isCancelled)
                if (src.canRead()) return@withContext src
                val binding = bindingFor(src, volumes) ?: return@withContext null
                if (binding.third.isEmpty()) return@withContext null
                staging.mkdirs()
                if (!staging.isDirectory) return@withContext null
                val dst = uniqueFile(staging, src.name.ifEmpty { "staged" })
                if (!SafFs.copyOut(appContext, binding.second, binding.third, dst, isCancelled)) {
                    try { deleteSingle(dst) } catch (_: Exception) {
                    }
                    return@withContext null
                }
                dst
            } catch (e: Exception) {
                e.rethrowIfTransferAborted()
                null
            }
        }

    suspend fun stageArchiveIn(
        archive: File, volumes: List<AppVolume>, staging: File, isCancelled: () -> Boolean = { false }
    ): File? {
        return try {
            stageInTree(archive, volumes, staging, isCancelled)
        } catch (e: Exception) {
            e.rethrowIfTransferAborted()
            null
        }
    }

    suspend fun copyStagedOut(
        stagedDir: File,
        destDir: File,
        volumes: List<AppVolume>,
        isCancelled: () -> Boolean = { false },
        replaceExisting: Boolean = true,
        approvedReplacements: Set<String>? = null
    ): Boolean =
        withContext(Dispatchers.IO) {
            try {
                checkTransferActive(isCancelled)
                if (!stagedDir.isDirectory || !stagedDir.canRead()) return@withContext false
                val binding = bindingFor(destDir, volumes, forWrite = true) ?: return@withContext false
                val kids = stagedDir.listFiles() ?: return@withContext false
                for (kid in kids) {
                    checkTransferActive(isCancelled)
                    val copied = SafFs.copyIn(
                        appContext, binding.second, binding.third, kid,
                        replaceExisting = approvedReplacements?.contains(kid.name) ?: replaceExisting,
                        isCancelled = isCancelled, mergeDirectories = true
                    )
                    if (!copied) return@withContext false
                }
                true
            } catch (e: Exception) {
                e.rethrowIfTransferAborted()
                false
            }
        }

    suspend fun openReadFdFor(file: File, volumes: List<AppVolume>): android.os.ParcelFileDescriptor? =
        withContext(Dispatchers.IO) {
            try {
                val binding = bindingFor(file, volumes) ?: return@withContext null
                if (binding.third.isEmpty()) return@withContext null
                SafFs.openReadPfd(appContext, binding.second, binding.third)
            } catch (_: Exception) {
                null
            }
        }

    private suspend fun bindingFor(
        file: File,
        volumes: List<AppVolume>,
        forWrite: Boolean = false
    ): Triple<AppVolume, Uri, String>? {
        return try {
            val binding = grants.bindingForFile(file, volumes, forWrite = forWrite) ?: return null
            val base = binding.baseDir
            val rel = relativeTo(file, base) ?: return null
            Triple(binding.volume, binding.treeUri, rel)
        } catch (_: Exception) {
            null
        }
    }

    private fun relativeTo(file: File, base: File): String? {
        return try {
            val root = try { base.canonicalPath } catch (_: Exception) { base.absolutePath }
            val target = try { file.canonicalPath } catch (_: Exception) { file.absolutePath }
            val clean = root.trimEnd('/')
            if (target == clean) "" else if (target.startsWith(clean + "/")) {
                target.substring(clean.length + 1)
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun uniqueFile(dir: File, name: String): File {
        var candidate = File(dir, name)
        if (!candidate.exists()) return candidate
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var counter = 1
        while (candidate.exists() && counter < 9999) {
            counter++
            candidate = File(dir, base + "-" + counter + ext)
        }
        return candidate
    }
}
