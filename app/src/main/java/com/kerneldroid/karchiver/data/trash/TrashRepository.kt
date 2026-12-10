package com.kerneldroid.karchiver.data.trash

import android.content.Context
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.CopyItem
import com.kerneldroid.karchiver.data.FileItem
import com.kerneldroid.karchiver.data.MediaScanHelper
import com.kerneldroid.karchiver.data.SettingsRepository
import com.kerneldroid.karchiver.data.deleteSingle
import com.kerneldroid.karchiver.data.elevation.ElevatedFS
import com.kerneldroid.karchiver.data.elevation.canUseElevatedForPath
import com.kerneldroid.karchiver.data.log.KLog
import com.kerneldroid.karchiver.data.storage.AppVolume
import com.kerneldroid.karchiver.data.storage.SafBridge
import com.kerneldroid.karchiver.data.storage.SafGrants
import com.kerneldroid.karchiver.data.storage.loadAppVolumes
import com.kerneldroid.karchiver.data.uniqueName
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

data class TrashReport(
    val trashed: List<TrashEntry>,
    val failed: List<String>
) {
    val isComplete: Boolean get() = failed.isEmpty()
}

class TrashRepository private constructor(
    private val appContext: Context,
    private val db: TrashDatabase
) {

    private val dao = db.trashDao()
    private val settingsRepo = SettingsRepository(appContext)
    private val safGrants = SafGrants(appContext)
    private val safBridge = SafBridge(appContext, safGrants)

    private suspend fun isSafEnabled(): Boolean =
        runCatching { settingsRepo.settings.first().safAutoFallback }.getOrDefault(true)

    val entries: Flow<List<TrashEntry>> = dao.observeAll()

    suspend fun trash(files: List<File>, elevated: ElevatedFS? = null): TrashReport = withContext(Dispatchers.IO) {
        val trashed = ArrayList<TrashEntry>()
        val failed = ArrayList<String>()
        val volumes = runCatching { loadAppVolumes(appContext) }.getOrDefault(emptyList())
        val roots = volumes.map { it.root }
        val fallback = File(appContext.filesDir, "trash")
        for (file in files) {
            val entry = runCatching { trashOne(file, roots, volumes, fallback, elevated) }.getOrNull()
            if (entry == null) failed.add(file.name.ifEmpty { file.absolutePath }) else trashed.add(entry)
        }
        TrashReport(trashed, failed)
    }

    private fun elevatedForWrite(elevated: ElevatedFS?, vararg paths: File): ElevatedFS? {
        if (elevated == null) return null
        return if (paths.all { canUseElevatedForPath(it.absolutePath, write = true) }) elevated else null
    }

    private fun elevatedForRead(elevated: ElevatedFS?, path: File): ElevatedFS? {
        if (elevated == null) return null
        return if (canUseElevatedForPath(path.absolutePath, write = false)) elevated else null
    }

    private fun existsNoFollow(file: File): Boolean =
        runCatching { Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS) }.getOrElse { file.exists() }

    private fun isSymlink(file: File): Boolean =
        runCatching { Files.isSymbolicLink(file.toPath()) }.getOrDefault(false)

    private suspend fun safStatOf(file: File, volumes: List<AppVolume>): FileItem? {
        if (!isSafEnabled()) return null
        val parent = file.parentFile ?: return null
        val name = file.name
        if (name.isEmpty()) return null
        return runCatching {
            safBridge.itemsFor(parent, volumes)?.firstOrNull { it.name == name }
        }.getOrNull()
    }

    private suspend fun ensureDir(dir: File, elevated: ElevatedFS?, volumes: List<AppVolume>): Boolean {
        if (dir.isDirectory) return true
        if (dir.mkdirs() || dir.isDirectory) return true
        if (elevatedForWrite(elevated, dir)?.mkdirs(dir) == true) return true
        val parent = dir.parentFile
        if (isSafEnabled() && parent != null && dir.name.isNotEmpty() && safBridge.makeDir(parent, dir.name, volumes)) {
            return true
        }
        return false
    }

    private suspend fun trashOne(
        file: File,
        volumeRoots: List<File>,
        volumes: List<AppVolume>,
        fallback: File,
        elevated: ElevatedFS?
    ): TrashEntry {
        val localExists = existsNoFollow(file)
        val elevatedStat = if (!localExists) {
            elevatedForWrite(elevated, file)?.stat(file.absolutePath)
        } else {
            null
        }
        val safStat = if (!localExists && elevatedStat == null) {
            safStatOf(file, volumes)
        } else {
            null
        }
        if (!localExists && elevatedStat == null && safStat == null) {
            error(appContext.getString(R.string.data_trash_not_accessible))
        }
        val id = UUID.randomUUID().toString()
        val root = trashRootFor(file, volumeRoots, fallback)
        val entryDir = File(root, id)
        if (!ensureDir(entryDir, elevated, volumes)) {
            error(appContext.getString(R.string.data_trash_could_not_create))
        }
        val marker = File(root, ".nomedia")
        if (!marker.exists()) {
            val createdMarker = runCatching { marker.createNewFile() }.getOrDefault(false)
            if (!createdMarker) {
                runCatching { safBridge.createFile(root, ".nomedia", volumes) }
            }
        }
        val name = file.name.ifEmpty { id }
        val dest = File(entryDir, name)
        if (!relocate(file, dest, elevated, volumes)) {
            val cleaned = existsNoFollow(entryDir) && deleteSingle(entryDir)
            if (!cleaned) {
                val removedElevated = elevatedForWrite(elevated, entryDir)?.deleteRecursively(listOf(entryDir)) == true
                if (!removedElevated) {
                    runCatching { safBridge.deleteTargets(listOf(entryDir), volumes) }
                }
            }
            error(appContext.getString(R.string.data_trash_could_not_move))
        }
        val destVisible = existsNoFollow(dest)
        val destIsLink = destVisible && isSymlink(dest)
        val isDir = when {
            destVisible -> !destIsLink && dest.isDirectory
            elevatedStat != null -> elevatedStat.isDirectory
            safStat != null -> safStat.isDirectory
            else -> false
        }
        val size = when {
            isDir || destIsLink -> 0L
            destVisible -> dest.length()
            elevatedStat != null -> elevatedStat.size
            safStat != null -> safStat.size
            else -> 0L
        }
        val entry = TrashEntry(
            id = id,
            originalPath = file.absolutePath,
            storedPath = dest.absolutePath,
            name = name,
            isDirectory = isDir,
            size = size,
            deletedAt = System.currentTimeMillis()
        )
        try {
            dao.insert(entry)
        } catch (t: Throwable) {
            runCatching {
                relocate(dest, file, elevated, volumes)
                removeEntryDir(entry, elevated, volumes)
            }
            throw t
        }
        MediaScanHelper.scanPaths(
            appContext,
            listOfNotNull(file.absolutePath, file.parentFile?.absolutePath)
        )
        return entry
    }

    suspend fun existsInTrash(entry: TrashEntry, elevated: ElevatedFS? = null): Boolean = withContext(Dispatchers.IO) {
        val volumes = runCatching { loadAppVolumes(appContext) }.getOrDefault(emptyList())
        val stored = File(entry.storedPath)
        existsNoFollow(stored) ||
            elevatedForRead(elevated, stored)?.stat(stored.absolutePath) != null ||
            safStatOf(stored, volumes) != null
    }

    suspend fun restore(entry: TrashEntry, elevated: ElevatedFS? = null): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val volumes = runCatching { loadAppVolumes(appContext) }.getOrDefault(emptyList())
            val stored = File(entry.storedPath)
            val storedExists = existsNoFollow(stored) ||
                elevatedForWrite(elevated, stored)?.stat(stored.absolutePath) != null ||
                safStatOf(stored, volumes) != null
            if (!storedExists) error(appContext.getString(R.string.data_trash_item_missing))
            val original = File(entry.originalPath)
            val parent = original.parentFile ?: error(appContext.getString(R.string.data_trash_cannot_restore_location))
            if (!parent.exists()) {
                val made = ensureDir(parent, elevated, volumes)
                if (!made && !parent.exists() && elevatedForWrite(elevated, parent)?.stat(parent.absolutePath) == null) {
                    error(appContext.getString(R.string.data_trash_cannot_create_folder))
                }
            }
            val originalExists = existsNoFollow(original) ||
                elevatedForRead(elevated, original)?.stat(original.absolutePath) != null ||
                safStatOf(original, volumes) != null
            val dest = if (originalExists) {
                File(parent, uniqueName(entry.name, namesIn(parent, elevated, volumes)))
            } else {
                original
            }
            if (!relocate(stored, dest, elevated, volumes)) error(appContext.getString(R.string.data_trash_could_not_restore))
            if (existsNoFollow(stored)) error(appContext.getString(R.string.data_trash_could_not_restore))
            removeEntryDir(entry, elevated, volumes)
            dao.remove(entry.id)
            MediaScanHelper.scanTree(appContext, dest)
            dest
        }
    }

    suspend fun deletePermanently(entry: TrashEntry, elevated: ElevatedFS? = null): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val volumes = runCatching { loadAppVolumes(appContext) }.getOrDefault(emptyList())
            val stored = File(entry.storedPath)
            val storedExists = existsNoFollow(stored) ||
                elevatedForWrite(elevated, stored)?.stat(stored.absolutePath) != null ||
                safStatOf(stored, volumes) != null
            if (storedExists) {
                val deleted = existsNoFollow(stored) && deleteSingle(stored)
                val stillThere = existsNoFollow(stored) ||
                    elevatedForWrite(elevated, stored)?.stat(stored.absolutePath) != null ||
                    safStatOf(stored, volumes) != null
                if (!deleted && stillThere) {
                    val removedElevated = elevatedForWrite(elevated, stored)?.deleteRecursively(listOf(stored)) == true
                    if (!removedElevated && !safBridge.deleteTargets(listOf(stored), volumes)) {
                        error(appContext.getString(R.string.data_trash_could_not_delete))
                    }
                }
            }
            removeEntryDir(entry, elevated, volumes)
            dao.remove(entry.id)
        }
    }

    suspend fun empty(elevated: ElevatedFS? = null): Result<Int> = withContext(Dispatchers.IO) {
        val all = dao.allOnce()
        var deleted = 0
        val failures = ArrayList<String>()
        for (entry in all) {
            deletePermanently(entry, elevated).fold(
                onSuccess = { deleted++ },
                onFailure = { failures.add(entry.name) }
            )
        }
        if (failures.isEmpty()) {
            Result.success(deleted)
        } else {
            Result.failure(Exception(appContext.getString(R.string.data_trash_could_not_delete_list, failures.joinToString(", "))))
        }
    }

    private suspend fun relocate(
        src: File,
        dst: File,
        elevated: ElevatedFS?,
        volumes: List<AppVolume>
    ): Boolean {
        dst.parentFile?.let { parent ->
            if (!ensureDir(parent, elevated, volumes)) {
                return false
            }
        }
        if (src.renameTo(dst)) return true
        val writeElevated = elevatedForWrite(elevated, src, dst)
        if (writeElevated != null && relocateViaElevated(writeElevated, src, dst)) return true
        val localCopied = try {
            if (isSymlink(src)) {
                KLog.w(TAG, "relocate refuses to follow symlink ${src.name} across filesystems")
                false
            } else if (!src.canRead()) {
                false
            } else if (src.isDirectory) {
                val part = File(dst.parentFile, ".${dst.name}.karchiver-part")
                deleteSingle(part)
                val copiedPart = com.kerneldroid.karchiver.data.isLinkFreeTree(src) && copyRecursively(src, part)
                if (!copiedPart) {
                    deleteSingle(part)
                    false
                } else if (!part.renameTo(dst)) {
                    KLog.w(TAG, "relocate failed to rename staged dir to ${dst.name}")
                    deleteSingle(part)
                    false
                } else {
                    true
                }
            } else {
                transactionalCopy(src, dst)
                true
            }
        } catch (e: Exception) {
            KLog.w(TAG, "relocate copy failed for ${src.name}: ${e.message}")
            false
        }
        if (localCopied) {
            val removed = deleteSingle(src)
            if (removed) return true
            if (safBridge.deleteTargets(listOf(src), volumes)) return true
            deleteSingle(dst)
            runCatching {
                val part = File(dst.parentFile, ".${dst.name}.karchiver-part")
                deleteSingle(part)
            }
            return false
        }
        return relocateViaSaf(src, dst, volumes)
    }

    private suspend fun relocateViaSaf(src: File, dst: File, volumes: List<AppVolume>): Boolean {
        if (!isSafEnabled()) return false
        val dstParent = dst.parentFile ?: return false
        val dstHasSaf = safBridge.hasGrantFor(dstParent, volumes)
        val srcHasSaf = safBridge.hasGrantFor(src, volumes)
        if (!dstHasSaf && !srcHasSaf) return false
        if (src.exists() && src.canRead() && dstHasSaf) {
            return safBridge.copyInTree(listOf(CopyItem(src, dst.name)), dstParent, move = true, volumes = volumes)
        }
        if (!srcHasSaf) return false
        val stageDir = File(appContext.cacheDir, "saf-trash-" + UUID.randomUUID())
        return try {
            val staged = safBridge.stageInTree(src, volumes, stageDir) ?: return false
            val placed = if (dstHasSaf) {
                safBridge.copyInTree(listOf(CopyItem(staged, dst.name)), dstParent, move = false, volumes = volumes)
            } else if (dstParent.canWrite()) {
                runCatching {
                    if (staged.isDirectory) {
                        copyRecursively(staged, dst)
                    } else {
                        transactionalCopy(staged, dst)
                        true
                    }
                }.getOrDefault(false)
            } else {
                false
            }
            if (!placed) return false
            if (!safBridge.deleteTargets(listOf(src), volumes)) {
                runCatching {
                    if (dstHasSaf) safBridge.deleteTargets(listOf(dst), volumes) else deleteSingle(dst)
                }
                return false
            }
            true
        } catch (e: Exception) {
            KLog.w(TAG, "relocateViaSaf failed for ${src.name}: ${e.message}")
            false
        } finally {
            deleteSingle(stageDir)
        }
    }

    private fun copyRecursively(src: File, dst: File): Boolean =
        copyTrashRecursively(src, dst) { msg -> KLog.w(TAG, msg) }

    private fun transactionalCopy(src: File, dst: File) {
        val part = File(dst.parentFile, ".${dst.name}.karchiver-part")
        try {
            Files.copy(src.toPath(), part.toPath(), StandardCopyOption.REPLACE_EXISTING)
            Files.move(part.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } finally {
            runCatching { if (part.exists()) part.delete() }
        }
    }

    private suspend fun namesIn(parent: File, elevated: ElevatedFS?, volumes: List<AppVolume>): Set<String> {
        val listed = parent.list()
        if (listed != null) return listed.toHashSet()
        elevatedForRead(elevated, parent)?.listFiles(parent)?.let { return it.mapTo(HashSet()) { f -> f.name } }
        return safBridge.itemsFor(parent, volumes)?.mapTo(HashSet()) { it.name } ?: emptySet()
    }

    private suspend fun removeEntryDir(entry: TrashEntry, elevated: ElevatedFS? = null, volumes: List<AppVolume> = emptyList()) {
        val dir = File(entry.storedPath).parentFile ?: return
        if (dir.name != entry.id) return
        val removed = runCatching { if (dir.list()?.isEmpty() == true) dir.delete() else false }.getOrDefault(false)
        if (!removed) {
            val remaining = elevatedForRead(elevated, dir)?.listFiles(dir)
            if (remaining != null && remaining.isEmpty()) {
                if (elevatedForWrite(elevated, dir)?.deleteRecursively(listOf(dir)) == true) return
            }
            val safRemaining = safBridge.itemsFor(dir, volumes)
            if (safRemaining != null && safRemaining.isEmpty()) {
                runCatching { safBridge.deleteTargets(listOf(dir), volumes) }
            }
        }
    }

    companion object {

        private const val TAG = "TrashRepository"

        @Volatile
        private var instance: TrashRepository? = null

        fun get(context: Context): TrashRepository =
            instance ?: synchronized(this) {
                instance ?: TrashRepository(context.applicationContext, TrashDatabase.get(context))
                    .also { instance = it }
            }
    }
}

internal suspend fun relocateViaElevated(elevated: ElevatedFS, src: File, dst: File): Boolean {
    if (elevated.rename(src, dst)) return true
    if (com.kerneldroid.karchiver.data.existsLocalNoFollow(src) && !com.kerneldroid.karchiver.data.isLinkFreeTree(src)) return false
    if (elevated.copyInto(src, dst)) {
        if (elevated.deleteRecursively(listOf(src))) return true
        runCatching { elevated.deleteRecursively(listOf(dst)) }
    }
    return false
}

internal fun copyTrashRecursively(src: File, dst: File, onWarn: (String) -> Unit = {}): Boolean {
    val isLink = runCatching { Files.isSymbolicLink(src.toPath()) }.getOrDefault(false)
    if (isLink) {
        onWarn("copyRecursively skipped symlink: ${src.name}")
        return true
    }
    if (src.isDirectory) {
        if (!dst.exists() && !dst.mkdirs() && !dst.isDirectory) {
            onWarn("copyRecursively failed to create dir: ${dst.name}")
            return false
        }
        val children = src.listFiles() ?: run {
            onWarn("copyRecursively failed to list dir: ${src.name}")
            return false
        }
        for (child in children) {
            if (!copyTrashRecursively(child, File(dst, child.name), onWarn)) return false
        }
        return true
    }
    return try {
        Files.copy(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING)
        true
    } catch (e: Exception) {
        onWarn("copyRecursively failed for ${src.name}: ${e.message}")
        false
    }
}
