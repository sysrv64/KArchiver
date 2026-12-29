package com.kerneldroid.karchiver.data.trash

import android.content.Context
import android.database.sqlite.SQLiteException
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.CopyItem
import com.kerneldroid.karchiver.data.FileItem
import com.kerneldroid.karchiver.data.MediaScanHelper
import com.kerneldroid.karchiver.data.SettingsRepository
import com.kerneldroid.karchiver.data.canonicalPathSafe
import com.kerneldroid.karchiver.data.deleteSingle
import com.kerneldroid.karchiver.data.existsLocalNoFollow
import com.kerneldroid.karchiver.data.isLinkFreeTree
import com.kerneldroid.karchiver.data.transactionalCopy
import com.kerneldroid.karchiver.data.tryAtomicMove
import com.kerneldroid.karchiver.data.elevation.ElevatedFS
import com.kerneldroid.karchiver.data.elevation.canUseElevatedForPath
import com.kerneldroid.karchiver.data.log.KLog
import com.kerneldroid.karchiver.data.lowspace.moltPrivateJournalDirectory
import com.kerneldroid.karchiver.data.lowspace.withMoltFileMutation
import com.kerneldroid.karchiver.data.storage.AppVolume
import com.kerneldroid.karchiver.data.storage.SafBridge
import com.kerneldroid.karchiver.data.storage.SafGrants
import com.kerneldroid.karchiver.data.storage.loadAppVolumes
import com.kerneldroid.karchiver.data.uniqueName
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

data class TrashReport(
    val trashed: List<TrashEntry>,
    val failed: List<String>
) {
    val isComplete: Boolean get() = failed.isEmpty()
}

private class SourceCleanupIncomplete : IOException("Could not remove the entire original")
private data class TrashPlacement(val entry: TrashEntry, val complete: Boolean)

class TrashRepository private constructor(
    private val appContext: Context,
    private val db: TrashDatabase
) {

    private val dao = db.trashDao()
    private val mutationLock = Mutex()

    private suspend fun <T> mutate(action: suspend () -> T): T =
        withContext(Dispatchers.IO) { mutationLock.withLock { action() } }
    private val settingsRepo = SettingsRepository(appContext)
    private val safGrants = SafGrants(appContext)
    private val safBridge = SafBridge(appContext, safGrants)

    private suspend fun isSafEnabled(): Boolean =
        runCatching { settingsRepo.settings.first().safAutoFallback }.getOrDefault(true)

    val entries: Flow<List<TrashEntry>> = dao.observeAll()

    suspend fun trash(files: List<File>, elevated: ElevatedFS? = null): TrashReport = mutate {
        val trashed = ArrayList<TrashEntry>()
        val failed = ArrayList<String>()
        val volumes = runCatching { loadAppVolumes(appContext) }.getOrDefault(emptyList())
        val roots = volumes.map { it.root }
        val fallback = privateTrashRoot(appContext.filesDir)
        for (file in files) {
            val placement = try {
                trashOne(file, roots, volumes, fallback, elevated)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (placement != null) trashed.add(placement.entry)
            if (placement?.complete != true) failed.add(file.name.ifEmpty { file.absolutePath })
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
    ): TrashPlacement {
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
        if (File(canonicalPathSafe(root)).toPath().startsWith(File(canonicalPathSafe(file)).toPath())) {
            error(appContext.getString(R.string.data_trash_could_not_move))
        }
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
        val complete = try {
            if (!relocate(file, dest, elevated, volumes)) {
                // Never recursively clean an uncertain recovery location.
                if (entryDir.isDirectory) entryDir.delete()
                error(appContext.getString(R.string.data_trash_could_not_move))
            }
            true
        } catch (_: SourceCleanupIncomplete) {
            // Register the intact copy in Trash even if some original children
            // could not be removed. Report a partial failure to the caller.
            false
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
            // Once the payload moved, its recovery record must not be lost
            // just because the browser screen left composition.
            withContext(NonCancellable) {
                dao.insert(entry)
                writeTrashMetadata(entryDir, entry)
            }
        } catch (t: Throwable) {
            if (complete) withContext(NonCancellable) {
                runCatching {
                    File(entryDir, TRASH_META_FILE_NAME).delete()
                    if (relocate(dest, file, elevated, volumes)) removeEntryDir(entry, elevated, volumes)
                }
            }
            throw t
        }
        MediaScanHelper.scanPaths(
            appContext,
            listOfNotNull(file.absolutePath, file.parentFile?.absolutePath)
        )
        return TrashPlacement(entry, complete)
    }

    suspend fun existsInTrash(entry: TrashEntry, elevated: ElevatedFS? = null): Boolean = withContext(Dispatchers.IO) {
        val volumes = runCatching { loadAppVolumes(appContext) }.getOrDefault(emptyList())
        val stored = File(entry.storedPath)
        existsNoFollow(stored) ||
            elevatedForRead(elevated, stored)?.stat(stored.absolutePath) != null ||
            safStatOf(stored, volumes) != null
    }

    suspend fun restore(entry: TrashEntry, elevated: ElevatedFS? = null): Result<File> {
        val stored = File(entry.storedPath)
        return withMoltFileMutation(appContext.moltPrivateJournalDirectory(), listOfNotNull(stored, stored.parentFile, File(entry.originalPath))) {
            mutate {
                runCatching {
                    val volumes = runCatching { loadAppVolumes(appContext) }.getOrDefault(emptyList())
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
                    val relocated = withMoltFileMutation(appContext.moltPrivateJournalDirectory(), listOf(dest)) {
                        Result.success(relocate(stored, dest, elevated, volumes))
                    }.getOrThrow()
                    if (!relocated) error(appContext.getString(R.string.data_trash_could_not_restore))
                    if (existsNoFollow(stored)) error(appContext.getString(R.string.data_trash_could_not_restore))
                    withContext(NonCancellable) {
                        dao.remove(entry.id)
                        removeEntryDir(entry, elevated, volumes)
                    }
                    MediaScanHelper.scanTree(appContext, dest)
                    dest
                }
            }
        }
    }

    suspend fun deletePermanently(entry: TrashEntry, elevated: ElevatedFS? = null): Result<Unit> {
        val stored = File(entry.storedPath)
        return withMoltFileMutation(appContext.moltPrivateJournalDirectory(), listOfNotNull(stored, stored.parentFile)) {
            mutate {
                runCatching {
                    val volumes = runCatching { loadAppVolumes(appContext) }.getOrDefault(emptyList())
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
                    withContext(NonCancellable) {
                        dao.remove(entry.id)
                        removeEntryDir(entry, elevated, volumes)
                    }
                }
            }
        }
    }

    suspend fun reconcileFromDisk(elevated: ElevatedFS? = null): Int = mutate {
        val volumes = runCatching { loadAppVolumes(appContext) }.getOrDefault(emptyList())
        val roots = ArrayList<Pair<File, File>>(volumes.size + 1)
        for (vol in volumes) {
            roots.add(vol.root to File(vol.root, TRASH_DIR_NAME))
        }
        val fallbackRoot = privateTrashRoot(appContext.filesDir)
        roots.add(appContext.filesDir to fallbackRoot)
        val existing = try {
            dao.allOnce()
        } catch (e: CancellationException) {
            throw e
        } catch (e: SQLiteException) {
            KLog.w(TAG, "reconcileFromDisk failed to read DAO", e)
            return@mutate 0
        } catch (e: IOException) {
            KLog.w(TAG, "reconcileFromDisk I/O failure", e)
            return@mutate 0
        }
        val existingIds = existing.mapTo(HashSet(existing.size)) { it.id }
        val existingPaths = existing.mapTo(HashSet(existing.size)) { it.storedPath }
        val scan = scanDiskTrashEntries(
            trashRoots = roots,
            existingIds = existingIds,
            existingStoredPaths = existingPaths
        )
        for (entry in scan.recovered) {
            try {
                withContext(NonCancellable) { dao.insert(entry) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: SQLiteException) {
                KLog.w(TAG, "reconcileFromDisk failed to insert recovered entry", e)
            }
        }
        for (staleDir in scan.staleEntryDirs) {
            // Best-effort metadata cleanup must not race an active cut.
            withMoltFileMutation(appContext.moltPrivateJournalDirectory(), listOf(staleDir)) {
                runCatching {
                    val meta = File(staleDir, TRASH_META_FILE_NAME)
                    if (meta.isFile) meta.delete()
                    if (staleDir.list()?.isEmpty() == true) {
                        if (!staleDir.delete()) {
                            elevatedForWrite(elevated, staleDir)?.deleteRecursively(listOf(staleDir))
                        }
                    }
                    Unit
                }
            }
        }
        scan.recovered.size
    }

    suspend fun restoreAll(entries: List<TrashEntry>, elevated: ElevatedFS? = null): Pair<Int, List<String>> {
        var restored = 0
        val failures = ArrayList<String>()
        for (entry in entries) {
            restore(entry, elevated).fold(
                onSuccess = { restored++ },
                onFailure = { failures.add(entry.name) }
            )
        }
        return restored to failures
    }

    suspend fun deletePermanentlyAll(entries: List<TrashEntry>, elevated: ElevatedFS? = null): Pair<Int, List<String>> {
        var deleted = 0
        val failures = ArrayList<String>()
        for (entry in entries) {
            deletePermanently(entry, elevated).fold(
                onSuccess = { deleted++ },
                onFailure = { failures.add(entry.name) }
            )
        }
        return deleted to failures
    }

    suspend fun empty(elevated: ElevatedFS? = null): Result<Int> = withContext(Dispatchers.IO) {
        reconcileFromDisk(elevated)
        val all = try {
            dao.allOnce()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (e is SQLiteException || e is IOException) {
                KLog.w(TAG, "empty failed to read DAO", e)
                return@withContext Result.failure(e)
            }
            throw e
        }
        val (deleted, failures) = deletePermanentlyAll(all, elevated)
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
        if (existsNoFollow(dst)) return false
        if (tryAtomicMove(src, dst, replaceExisting = false)) return true
        val writeElevated = elevatedForWrite(elevated, src, dst)
        if (writeElevated != null && relocateViaElevated(writeElevated, src, dst)) return true
        if (src.canRead() && !isSymlink(src)) {
            val copied = copyTrashRecursively(src, dst, replaceExisting = false, preserveLinks = true) {
                KLog.w(TAG, it)
            }
            if (copied) {
                if (deleteSingle(src)) return true
                if (isSafEnabled() && safBridge.deleteTargets(listOf(src), volumes)) return true
                if (!src.isFile) throw SourceCleanupIncomplete()
                deleteSingle(dst)
                return false
            }
        }
        return relocateViaSaf(src, dst, volumes)
    }

    private suspend fun relocateViaSaf(src: File, dst: File, volumes: List<AppVolume>): Boolean {
        if (!isSafEnabled()) return false
        val dstParent = dst.parentFile ?: return false
        val dstHasSaf = safBridge.hasGrantFor(dstParent, volumes)
        val srcHasSaf = safBridge.hasGrantFor(src, volumes)
        if (!dstHasSaf && !srcHasSaf) return false
        if (existsNoFollow(src) && !isLinkFreeTree(src)) return false
        val stageDir = File(appContext.cacheDir, "saf-trash-" + UUID.randomUUID())
        return try {
            val staged = safBridge.stageInTree(src, volumes, stageDir) ?: return false
            val placed = when {
                dstHasSaf -> safBridge.copyInTree(
                    listOf(CopyItem(staged, dst.name, replaceExisting = false)), dstParent, move = false, volumes = volumes
                )
                dstParent.canWrite() -> copyTrashRecursively(staged, dst, replaceExisting = false, preserveLinks = true)
                else -> false
            }
            if (!placed) return false
            if (existsNoFollow(src) && deleteSingle(src)) return true
            if (!safBridge.deleteTargets(listOf(src), volumes)) throw SourceCleanupIncomplete()
            true
        } catch (e: SourceCleanupIncomplete) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            KLog.w(TAG, "relocateViaSaf failed for ${src.name}: ${e.message}")
            false
        } finally {
            deleteSingle(stageDir)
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
        val meta = File(dir, TRASH_META_FILE_NAME)
        if (existsNoFollow(meta)) {
            if (!runCatching { meta.delete() }.getOrDefault(false)) {
                elevatedForWrite(elevated, meta)?.deleteRecursively(listOf(meta))
                if (existsNoFollow(meta)) runCatching { safBridge.deleteTargets(listOf(meta), volumes) }
            }
        }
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
    if (existsLocalNoFollow(dst) || elevated.stat(dst.absolutePath) != null) return false
    if (elevated.rename(src, dst)) return true
    if (existsLocalNoFollow(src) && !isLinkFreeTree(src)) return false
    if (!elevated.copyInto(src, dst)) return false
    if (elevated.deleteRecursively(listOf(src))) return true
    // A failed unlink of a still-present file is reversible. A recursive
    // delete can fail after removing some children, so retain that full copy.
    if (!src.isFile) throw SourceCleanupIncomplete()
    runCatching { elevated.deleteRecursively(listOf(dst)) }
    return false
}

internal fun copyTrashRecursively(
    src: File,
    dst: File,
    replaceExisting: Boolean = true,
    preserveLinks: Boolean = false,
    onWarn: (String) -> Unit = {}
): Boolean = try {
    transactionalCopy(src, dst, preserveNestedLinks = preserveLinks, replaceExisting = replaceExisting)
    true
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    onWarn("copy failed for ${src.name}: ${e.message}")
    false
}
