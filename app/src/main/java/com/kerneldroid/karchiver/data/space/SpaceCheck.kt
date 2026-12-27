package com.kerneldroid.karchiver.data.space

import android.os.Build
import android.os.Environment
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.kerneldroid.karchiver.data.RustBridge
import java.io.File
import java.nio.file.Files
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

internal data class LocalVolume(val id: String, val root: File)

/** Only mode bits, never a password. No saved-state, log or persistent cache. */
internal data class SpaceCheckRequest(
    val archive: File,
    val destination: File,
    val volumes: List<LocalVolume>,
    val providerVolumes: Set<String> = emptySet(),
    val excludedRoots: List<File> = emptyList(),
    val enabled: Boolean = true,
    val hasPassword: Boolean = false,
    val deleteAfter: Boolean = false,
    val filtered: Boolean = false,
    val relaxedLimits: Boolean = false,
    val elevated: Boolean = false,
    val activeWork: Boolean = false
) {
    fun eligible(): Boolean = enabled && !hasPassword && !deleteAfter && !filtered &&
        !relaxedLimits && !elevated && !activeWork && archive.name.length > 4 &&
        archive.name.endsWith(".zip", ignoreCase = true)
}

internal sealed interface SpaceCheckResult {
    enum class Reason { UNSUPPORTED, TARGET, STALE }
    data class Unavailable(val reason: Reason = Reason.UNSUPPORTED) : SpaceCheckResult
    class Estimate(
        val required: Long,
        val reserve: Long,
        val available: Long,
        val shortfall: Long,
        /** Reads the current budget only while file and directory identity still match. */
        val currentAvailable: suspend () -> Long?
    ) : SpaceCheckResult
}

internal data class SpaceStamp(
    val device: Long,
    val inode: Long,
    val bytes: Long,
    val modifiedSeconds: Long,
    val modifiedNanos: Long,
    val changedSeconds: Long,
    val changedNanos: Long,
    val directory: Boolean
)

internal data class SpaceBudget(val available: Long, val block: Long)

/** f_bavail is in units of f_frsize, not necessarily f_bsize. Charge output
 * allocation at the larger reported unit without multiplying free space by it. */
internal fun checkedSpaceBudget(availableBlocks: Long, fragment: Long, transfer: Long, readOnly: Boolean): SpaceBudget {
    fun valid(unit: Long) = unit in 1..1_048_576 && unit and (unit - 1) == 0L
    require(!readOnly && availableBlocks >= 0 && valid(fragment) && valid(transfer))
    return SpaceBudget(Math.multiplyExact(availableBlocks, fragment), maxOf(fragment, transfer))
}

/** Deliberately no copy, create, write, delete, service, or extraction operation. */
internal interface SpaceProbe {
    /** null is only a confirmed missing leaf. Fail on all other errors. */
    fun stamp(path: File): SpaceStamp?
    fun mounted(root: File): Boolean
    fun budget(path: File): SpaceBudget
    fun nativeListing(archive: File): String
}

internal object AndroidSpaceProbe : SpaceProbe {
    override fun stamp(path: File): SpaceStamp? {
        // API 26 lacks high-resolution ctime. The ordinary extractor still works there.
        if (Build.VERSION.SDK_INT < 27) error("Timestamp precision unavailable")
        val s = try {
            Os.lstat(path.absolutePath)
        } catch (e: ErrnoException) {
            if (e.errno == OsConstants.ENOENT) return null
            throw e
        }
        require(OsConstants.S_ISREG(s.st_mode) || OsConstants.S_ISDIR(s.st_mode))
        return SpaceStamp(
            s.st_dev, s.st_ino, s.st_size, s.st_mtim.tv_sec, s.st_mtim.tv_nsec,
            s.st_ctim.tv_sec, s.st_ctim.tv_nsec, OsConstants.S_ISDIR(s.st_mode)
        )
    }

    override fun mounted(root: File): Boolean =
        Environment.getExternalStorageState(root) == Environment.MEDIA_MOUNTED

    override fun budget(path: File): SpaceBudget {
        val fs = Os.statvfs(path.absolutePath)
        require(fs.f_bavail <= fs.f_bfree && fs.f_bfree <= fs.f_blocks)
        return checkedSpaceBudget(fs.f_bavail, fs.f_frsize, fs.f_bsize,
            fs.f_flag and OsConstants.ST_RDONLY.toLong() != 0L)
    }

    override fun nativeListing(archive: File): String {
        require(RustBridge.isLoaded())
        // Never call repository.previewArchive here: its fallback can copy a whole archive.
        return RustBridge.listArchiveDetailed(archive.absolutePath)
    }
}

private const val MIB = 1_048_576L
internal const val SPACE_RESERVE = 64 * MIB
internal const val SPACE_FIXED_COST = MIB
private const val MAX_SIBLINGS = 100_000

private class CannotCheckTarget : Exception()

// JNI directory listing may still be finishing after the UI that requested it
// was dismissed. Keep at most one complete scan in memory. Cancelled waiters
// drop out of the queue without opening their ZIP; light refreshes are independent.
private val scanPermit = Semaphore(1)

private fun localVolume(request: SpaceCheckRequest, file: File): LocalVolume {
    require(file.isAbsolute && file.absoluteFile == file.canonicalFile)
    val path = file.toPath()
    require(request.excludedRoots.none { path.startsWith(it.toPath()) || path.startsWith(it.canonicalFile.toPath()) })
    val matches = request.volumes.filter { path.startsWith(it.root.toPath()) }
    val volume = matches.maxByOrNull { it.root.path.length } ?: error("Unrecognized volume")
    require(matches.count { it.root == volume.root } == 1)
    require(volume.id.isNotBlank() && volume.id !in request.providerVolumes && volume.root == volume.root.canonicalFile)
    val relative = volume.root.toPath().relativize(path)
    require(relative.toString().isNotEmpty() && !relative.getName(0).toString().equals("Android", true))
    return volume
}

private fun requireSingleZip(archive: File, checkActive: () -> Unit) {
    val zip = archive.name.lowercase(Locale.ROOT)
    val prefixes = listOf(zip.dropLast(2), "$zip.")
    var found = false
    Files.newDirectoryStream(requireNotNull(archive.parentFile).toPath()).use { siblings ->
        var count = 0
        for (entry in siblings) {
            checkActive()
            require(++count <= MAX_SIBLINGS)
            val name = entry.fileName.toString().lowercase(Locale.ROOT)
            if (name == zip) {
                require(!found && entry.toFile() == archive)
                found = true
            }
            for (start in prefixes) {
                if (name.length > start.length && name.startsWith(start)) {
                    require(!name.substring(start.length).all { it in '0'..'9' })
                }
            }
        }
    }
    require(found)
}

// A device number alone can be reused after remount. Root mtime and size
// deliberately do NOT participate: unrelated top-level writes may change them.
private data class RootIdentity(val device: Long, val inode: Long)

private fun SpaceProbe.rootIdentity(root: File): RootIdentity {
    val stamp = requireNotNull(stamp(root))
    require(stamp.directory && stamp.inode != 0L)
    return RootIdentity(stamp.device, stamp.inode)
}

private data class SpaceSnapshot(
    val sourceRoot: RootIdentity,
    val targetRoot: RootIdentity,
    val source: SpaceStamp,
    val sourceParent: SpaceStamp,
    val target: SpaceStamp?,
    val parent: SpaceStamp,
    val budgetPath: File,
    val volume: LocalVolume
)

/** Validate an empty local directory, or a single missing leaf under a readable parent. */
private fun capture(
    request: SpaceCheckRequest,
    probe: SpaceProbe,
    checkActive: () -> Unit,
    full: Boolean
): SpaceSnapshot {
    checkActive()
    val input = request.archive
    val out = request.destination
    val from = localVolume(request, input)
    val to = localVolume(request, out)
    require(probe.mounted(from.root) && probe.mounted(to.root))
    val source = requireNotNull(probe.stamp(input))
    val sourceParent = requireNotNull(probe.stamp(requireNotNull(input.parentFile)))
    require(!source.directory && source.bytes > 0 && source.inode != 0L && input.canRead())
    require(sourceParent.directory && sourceParent.inode != 0L && sourceParent.device == source.device)
    val sourceRoot = probe.rootIdentity(from.root)
    val targetRoot = if (to.root == from.root) sourceRoot else probe.rootIdentity(to.root)
    require(sourceRoot.device == source.device)
    if (full) requireSingleZip(input, checkActive)
    if (input.toPath().startsWith(out.toPath()) || !portableOutputLeaf(out.name)) throw CannotCheckTarget()
    val parentFile = out.parentFile ?: throw CannotCheckTarget()
    val parent = probe.stamp(parentFile) ?: throw CannotCheckTarget()
    val target = probe.stamp(out)
    val selected = if (target == null) parentFile else out
    if (!parent.directory || parent.inode == 0L || !selected.canWrite() || !selected.canRead() ||
        !selected.canExecute() || (target != null && (!target.directory || target.inode == 0L)) ||
        parent.device != targetRoot.device || (target != null && target.device != parent.device)
    ) throw CannotCheckTarget()
    if (target != null) {
        Files.newDirectoryStream(out.toPath()).use {
            if (it.iterator().hasNext()) throw CannotCheckTarget()
        }
    } else if (full) {
        // Plain exists() is false for both missing and inaccessible paths.
        val key = portablePathKey(out.name)
        Files.newDirectoryStream(parentFile.toPath()).use { paths ->
            var count = 0
            for (path in paths) {
                checkActive()
                if (++count > MAX_SIBLINGS || portablePathKey(path.fileName.toString()) == key) throw CannotCheckTarget()
            }
        }
    }
    return SpaceSnapshot(sourceRoot, targetRoot, source, sourceParent, target, parent, selected, to)
}

private suspend fun <T> attempt(orElse: (Exception) -> T, work: suspend () -> T): T =
    try {
        work()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        orElse(e)
    } catch (_: LinkageError) {
        orElse(IllegalStateException("Native reader unavailable"))
    }

internal suspend fun inspectLocalArchive(request: SpaceCheckRequest): SpaceCheckResult =
    inspectLocalArchive(request, AndroidSpaceProbe)

internal suspend fun inspectLocalArchive(
    request: SpaceCheckRequest,
    probe: SpaceProbe
): SpaceCheckResult {
    if (!request.eligible()) return SpaceCheckResult.Unavailable()
    return scanPermit.withPermit {
        withContext(Dispatchers.IO) { inspectSerially(request, probe) }
    }
}

private suspend fun inspectSerially(request: SpaceCheckRequest, probe: SpaceProbe): SpaceCheckResult {
    val caller = currentCoroutineContext()
    val check = { caller.ensureActive() }
    return attempt<SpaceCheckResult>({ error ->
        SpaceCheckResult.Unavailable(if (error is CannotCheckTarget) SpaceCheckResult.Reason.TARGET
            else SpaceCheckResult.Reason.UNSUPPORTED)
    }) {
        val before = capture(request, probe, check, full = true)
        val structural = verifiedZipRecords(request.archive, before.source.bytes, check)
        val nodes = bridgeNodes(structural, request.destination, before.target == null, check)
        check()
        if (before != capture(request, probe, check, full = false)) {
            return@attempt SpaceCheckResult.Unavailable(SpaceCheckResult.Reason.STALE)
        }
        val json = probe.nativeListing(request.archive)
        check()
        verifyNativeListing(json, structural, check)
        val after = capture(request, probe, check, full = true)
        if (before != after) return@attempt SpaceCheckResult.Unavailable(SpaceCheckResult.Reason.STALE)
        val budget = probe.budget(after.budgetPath)
        // Normal local ZIP extracts each file via one temporary sibling and rename.
        // The archive already exists; it neither costs new space nor grants credit.
        val volume = BridgePlanner.Volume(
            after.volume.id, budget.available, budget.block, budget.block, SPACE_FIXED_COST, SPACE_RESERVE,
            BridgePlanner.Stage.DIRECT
        )
        val quote = BridgePlanner.plan(nodes, true, true, volume, null, false).primaryAll
            ?: return@attempt SpaceCheckResult.Unavailable()
        check()
        if (after != capture(request, probe, check, full = false)) {
            return@attempt SpaceCheckResult.Unavailable(SpaceCheckResult.Reason.STALE)
        }
        SpaceCheckResult.Estimate(quote.required, quote.reserve, budget.available, quote.shortfall) {
            withContext(Dispatchers.IO) {
                val refresh = currentCoroutineContext()
                attempt<Long?>({ null }) refreshBudget@{
                    val verify = { refresh.ensureActive() }
                    val now = capture(request, probe, verify, full = false)
                    if (now != after) return@refreshBudget null
                    val fresh = probe.budget(now.budgetPath)
                    if (fresh.block != budget.block || fresh.available < 0L ||
                        now != capture(request, probe, verify, full = false)
                    ) null else fresh.available
                }
            }
        }
    }
}
