package com.kerneldroid.karchiver.data.trash

import android.content.Context
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.elevation.ElevatedFS
import com.kerneldroid.karchiver.data.elevation.canUseElevatedForPath
import com.kerneldroid.karchiver.data.log.KLog
import com.kerneldroid.karchiver.data.storage.loadAppVolumes
import com.kerneldroid.karchiver.data.uniqueName
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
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

    val entries: Flow<List<TrashEntry>> = dao.observeAll()

    suspend fun trash(files: List<File>, elevated: ElevatedFS? = null): TrashReport = withContext(Dispatchers.IO) {
        val trashed = ArrayList<TrashEntry>()
        val failed = ArrayList<String>()
        val roots = runCatching { loadAppVolumes(appContext).map { it.root } }.getOrDefault(emptyList())
        val fallback = File(appContext.filesDir, "trash")
        for (file in files) {
            val entry = runCatching { trashOne(file, roots, fallback, elevated) }.getOrNull()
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

    private suspend fun trashOne(
        file: File,
        volumeRoots: List<File>,
        fallback: File,
        elevated: ElevatedFS?
    ): TrashEntry {
        val elevatedStat = if (!file.exists()) {
            elevatedForWrite(elevated, file)?.stat(file.absolutePath)
        } else {
            null
        }
        if (!file.exists() && elevatedStat == null) {
            error(appContext.getString(R.string.data_trash_not_accessible))
        }
        val id = UUID.randomUUID().toString()
        val root = trashRootFor(file, volumeRoots, fallback)
        val entryDir = File(root, id)
        if (!entryDir.exists() && !entryDir.mkdirs()) {
            if (elevatedForWrite(elevated, entryDir)?.mkdirs(entryDir) != true) {
                error(appContext.getString(R.string.data_trash_could_not_create))
            }
        }
        val marker = File(root, ".nomedia")
        if (!marker.exists()) runCatching { marker.createNewFile() }
        val name = file.name.ifEmpty { id }
        val dest = File(entryDir, name)
        if (!relocate(file, dest, elevated)) {
            val cleaned = runCatching { entryDir.deleteRecursively() }.getOrDefault(false)
            if (!cleaned && entryDir.exists()) {
                elevatedForWrite(elevated, entryDir)?.deleteRecursively(listOf(entryDir))
            }
            error(appContext.getString(R.string.data_trash_could_not_move))
        }
        val destVisible = dest.exists()
        val isDir = if (destVisible) dest.isDirectory else (elevatedStat?.isDirectory ?: false)
        val size = when {
            isDir -> 0L
            destVisible -> dest.length()
            else -> elevatedStat?.size ?: 0L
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
        dao.insert(entry)
        return entry
    }

    suspend fun restore(entry: TrashEntry, elevated: ElevatedFS? = null): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val stored = File(entry.storedPath)
            val storedExists = stored.exists() || elevatedForWrite(elevated, stored)?.stat(stored.absolutePath) != null
            if (!storedExists) error(appContext.getString(R.string.data_trash_item_missing))
            val original = File(entry.originalPath)
            val parent = original.parentFile ?: error(appContext.getString(R.string.data_trash_cannot_restore_location))
            if (!parent.exists()) {
                val made = parent.mkdirs() || elevatedForWrite(elevated, parent)?.mkdirs(parent) == true
                if (!made && !parent.exists() && elevatedForWrite(elevated, parent)?.stat(parent.absolutePath) == null) {
                    error(appContext.getString(R.string.data_trash_cannot_create_folder))
                }
            }
            val originalExists = original.exists() || elevatedForRead(elevated, original)?.stat(original.absolutePath) != null
            val dest = if (originalExists) {
                File(parent, uniqueName(entry.name, namesIn(parent, elevated)))
            } else {
                original
            }
            if (!relocate(stored, dest, elevated)) error(appContext.getString(R.string.data_trash_could_not_restore))
            if (stored.exists()) error(appContext.getString(R.string.data_trash_could_not_restore))
            removeEntryDir(entry, elevated)
            dao.remove(entry.id)
            dest
        }
    }

    suspend fun deletePermanently(entry: TrashEntry, elevated: ElevatedFS? = null): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val stored = File(entry.storedPath)
            val storedExists = stored.exists() || elevatedForWrite(elevated, stored)?.stat(stored.absolutePath) != null
            if (storedExists) {
                val deleted = runCatching {
                    if (stored.isDirectory) stored.deleteRecursively() else stored.delete()
                }.getOrDefault(false)
                val stillThere = stored.exists() || elevatedForWrite(elevated, stored)?.stat(stored.absolutePath) != null
                if (!deleted && stillThere) {
                    if (elevatedForWrite(elevated, stored)?.deleteRecursively(listOf(stored)) != true) {
                        error(appContext.getString(R.string.data_trash_could_not_delete))
                    }
                }
            }
            removeEntryDir(entry, elevated)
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

    private suspend fun relocate(src: File, dst: File, elevated: ElevatedFS?): Boolean {
        dst.parentFile?.let { parent ->
            if (!parent.exists() && !parent.mkdirs() && elevatedForWrite(elevated, parent)?.mkdirs(parent) != true) {
                return false
            }
        }
        if (src.renameTo(dst)) return true
        val writeElevated = elevatedForWrite(elevated, src, dst)
        if (writeElevated != null && writeElevated.rename(src, dst)) return true
        val copied = try {
            if (Files.isSymbolicLink(src.toPath())) {
                KLog.w(TAG, "relocate refuses to follow symlink ${src.name} across filesystems")
                false
            } else if (src.isDirectory) {
                val part = File(dst.parentFile, ".${dst.name}.karchiver-part")
                runCatching { if (part.exists()) part.deleteRecursively() }
                val copiedPart = copyRecursively(src, part)
                if (!copiedPart) {
                    runCatching { part.deleteRecursively() }
                    false
                } else if (!part.renameTo(dst)) {
                    KLog.w(TAG, "relocate failed to rename staged dir to ${dst.name}")
                    runCatching { part.deleteRecursively() }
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
        if (!copied) return false
        val removed = runCatching {
            if (src.isDirectory) src.deleteRecursively() else src.delete()
        }.getOrDefault(false)
        if (!removed) {
            runCatching { dst.deleteRecursively() }
            runCatching {
                val part = File(dst.parentFile, ".${dst.name}.karchiver-part")
                if (part.exists()) part.deleteRecursively()
            }
            return false
        }
        return true
    }

    private fun copyRecursively(src: File, dst: File): Boolean {
        val isLink = runCatching { Files.isSymbolicLink(src.toPath()) }.getOrDefault(false)
        if (isLink) {
            KLog.w(TAG, "copyRecursively skipped symlink: ${src.name}")
            return true
        }
        if (src.isDirectory) {
            if (!dst.exists() && !dst.mkdirs() && !dst.isDirectory) {
                KLog.w(TAG, "copyRecursively failed to create dir: ${dst.name}")
                return false
            }
            val children = src.listFiles() ?: run {
                KLog.w(TAG, "copyRecursively failed to list dir: ${src.name}")
                return false
            }
            for (child in children) {
                if (!copyRecursively(child, File(dst, child.name))) return false
            }
            return true
        }
        return try {
            Files.copy(src.toPath(), dst.toPath(), StandardCopyOption.COPY_ATTRIBUTES)
            true
        } catch (e: Exception) {
            KLog.w(TAG, "copyRecursively failed for ${src.name}: ${e.message}")
            false
        }
    }

    private fun transactionalCopy(src: File, dst: File) {
        val part = File(dst.parentFile, ".${dst.name}.karchiver-part")
        try {
            Files.copy(src.toPath(), part.toPath(), StandardCopyOption.REPLACE_EXISTING)
            Files.move(part.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } finally {
            runCatching { if (part.exists()) part.delete() }
        }
    }

    private suspend fun namesIn(parent: File, elevated: ElevatedFS?): Set<String> {
        val listed = parent.list()
        if (listed != null) return listed.toHashSet()
        return elevatedForRead(elevated, parent)?.listFiles(parent)?.mapTo(HashSet()) { it.name } ?: emptySet()
    }

    private suspend fun removeEntryDir(entry: TrashEntry, elevated: ElevatedFS? = null) {
        val dir = File(entry.storedPath).parentFile ?: return
        if (dir.name != entry.id) return
        val removed = runCatching { if (dir.list()?.isEmpty() == true) dir.delete() else false }.getOrDefault(false)
        if (!removed && dir.exists()) {
            val remaining = elevatedForRead(elevated, dir)?.listFiles(dir)
            if (remaining != null && remaining.isEmpty()) {
                elevatedForWrite(elevated, dir)?.deleteRecursively(listOf(dir))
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
