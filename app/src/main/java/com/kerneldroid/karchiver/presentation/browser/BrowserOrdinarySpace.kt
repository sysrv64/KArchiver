package com.kerneldroid.karchiver.presentation.browser

import android.content.Context
import android.os.Build
import android.system.Os
import com.kerneldroid.karchiver.data.elevation.BrokerSpaceStamp
import com.kerneldroid.karchiver.data.elevation.OrdinarySpaceQuote
import com.kerneldroid.karchiver.data.elevation.RootEngine
import com.kerneldroid.karchiver.data.elevation.canUseElevatedForPath
import com.kerneldroid.karchiver.data.elevation.inspectOrdinarySpaceBudgets
import com.kerneldroid.karchiver.data.elevation.withSpaceCheckBrokerSource
import com.kerneldroid.karchiver.data.lowspace.LowSpaceZipEngine
import com.kerneldroid.karchiver.data.lowspace.NormalArchiveContents
import com.kerneldroid.karchiver.data.lowspace.directMoltNamedIdentity
import com.kerneldroid.karchiver.data.lowspace.parseMoltVolumeIdentity
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

// Native/frame surveys may keep running until their current read returns after cancellation.
internal val browserSpaceScanPermit = Semaphore(1)

internal enum class OrdinarySpaceRoute { DIRECT, ELEVATED, UNAVAILABLE }

/** Match the worker's route, not the Molt source actor or the setting alone. */
internal fun ordinarySpaceRoute(
    sourceDirect: Boolean,
    targetDirect: Boolean,
    sourceHasSafGrant: Boolean,
    targetHasSafGrant: Boolean,
    elevationMode: String,
    sourceElevationAllowed: Boolean,
    targetElevationAllowed: Boolean,
): OrdinarySpaceRoute = when {
    sourceDirect && targetDirect -> OrdinarySpaceRoute.DIRECT
    // SAF is tried before the elevated fallback. Do not budget that fallback
    // while an unreadable endpoint may use document-provider staging instead.
    (!sourceDirect && sourceHasSafGrant) || (!targetDirect && targetHasSafGrant) -> OrdinarySpaceRoute.UNAVAILABLE
    elevationMode !in setOf("shizuku", "nightzuku", "root") -> OrdinarySpaceRoute.UNAVAILABLE
    (!sourceDirect && !sourceElevationAllowed) || (!targetDirect && !targetElevationAllowed) -> OrdinarySpaceRoute.UNAVAILABLE
    else -> OrdinarySpaceRoute.ELEVATED
}

internal sealed interface BrowserOrdinarySpaceResult {
    data object Unavailable : BrowserOrdinarySpaceResult
    data object Stale : BrowserOrdinarySpaceResult
    data class Estimate(
        val quote: OrdinarySpaceQuote,
        val declaredBytes: Long? = null,
        val packedSourceBytes: Long? = null,
        val cacheScratchUnknown: Boolean = false,
        val sourceMode: String? = null,
        val refresh: suspend () -> OrdinarySpaceQuote?,
    ) : BrowserOrdinarySpaceResult
}

private data class ArchiveSpaceStamp(
    val path: File,
    val device: Long,
    val inode: Long,
    val size: Long,
    val modifiedSeconds: Long,
    val modifiedNanos: Long,
    val changedSeconds: Long,
    val changedNanos: Long,
)

private data class NamedArchiveSpaceSnapshot(
    val identity: String,
    val stamps: List<ArchiveSpaceStamp>,
    val packedBytes: Long?
)
private data class BrokerArchiveSpaceSnapshot(val stamp: BrokerSpaceStamp, val contents: NormalArchiveContents?)

private fun archiveSpaceStamp(path: File): ArchiveSpaceStamp {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O_MR1) error("Timestamp precision unavailable")
    val stat = Os.lstat(path.absolutePath)
    return ArchiveSpaceStamp(path, stat.st_dev, stat.st_ino, stat.st_size,
        stat.st_mtim.tv_sec, stat.st_mtim.tv_nsec, stat.st_ctim.tv_sec, stat.st_ctim.tv_nsec)
}

private fun namedArchiveSpaceSnapshot(archive: File, expected: String? = null): NamedArchiveSpaceSnapshot {
    val parent = requireNotNull(archive.parentFile)
    val anchorBefore = archiveSpaceStamp(parent)
    val identity = expected ?: directMoltNamedIdentity(archive, null)
    val group = parseMoltVolumeIdentity(identity)
    val files = group?.paths(archive) ?: listOf(archive)
    val parents = files.mapNotNull { it.parentFile }.distinct().map(::archiveSpaceStamp)
    val stamps = files.mapIndexed { index, file ->
        archiveSpaceStamp(file).also {
            require("${it.device}:${it.inode}" == (group?.partIdentity(index) ?: identity))
        }
    }
    require(anchorBefore == archiveSpaceStamp(parent) && parents.all { it == archiveSpaceStamp(it.path) })
    // Directory stamp rejects a new, removed or replaced sibling without
    // repeating a split-set discovery/ZIP footer read on each UI refresh.
    // These are the already verified named archive parts, not their containing
    // directories. No additional source access or copying is needed.
    val packedBytes = sumArchivePartSizes(stamps.map { it.size })
    return NamedArchiveSpaceSnapshot(identity, stamps + parents, packedBytes)
}

private fun NamedArchiveSpaceSnapshot.isCurrent(): Boolean = stamps.all {
    it == runCatching { archiveSpaceStamp(it.path) }.getOrNull()
}

/** The visible Molt quote binds all named parts, not just the selected anchor. */
internal fun directMoltSpaceLease(archive: File, identity: String): (() -> Boolean)? =
    runCatching {
        val snapshot = namedArchiveSpaceSnapshot(archive, expected = identity)
        snapshot::isCurrent
    }.getOrNull()

/**
 * Android can return the app's cache with a framework-owned /data/user/0 alias.
 * Resolve only that known ancestor. Never normalize a user-provided symlink or
 * open a different leaf while computing an estimate.
 */
internal fun resolveSpaceCacheAlias(file: File, frameworkCache: File): File? {
    val path = file.toPath()
    val cache = frameworkCache.toPath()
    if (!file.isAbsolute || path.normalize() != path || !cache.isAbsolute) return null
    val canonical = file.canonicalFile
    if (canonical == file) return file
    if (!path.startsWith(cache)) return null
    val expected = frameworkCache.canonicalFile.toPath().resolve(cache.relativize(path))
    return canonical.takeIf { it.toPath() == expected }
}

private fun OrdinarySpaceQuote.sameStorageAs(other: OrdinarySpaceQuote): Boolean =
    sharedUpperBound == other.sharedUpperBound &&
        destination.directory == other.destination.directory && destination.identity == other.destination.identity &&
        staging?.directory == other.staging?.directory && staging?.identity == other.staging?.identity

/**
 * Passive check only. No normalExtract/previewArchive fallback, input staging or
 * permission request. An unreadable source without a pinned broker descriptor
 * may still yield capacity rows, never an invented size/fit.
 */
internal suspend fun inspectBrowserOrdinarySpace(
    archive: File,
    destination: File,
    context: Context,
    stagingDirectory: File?,
    journalDirectory: File,
    mode: String,
    hasPossibleSafGrant: (File) -> Boolean,
    routeIsCurrent: () -> Boolean,
    password: CharArray,
): BrowserOrdinarySpaceResult = browserSpaceScanPermit.withPermit {
    withContext(Dispatchers.IO) inspect@{
        val caller = currentCoroutineContext()
        if (Build.VERSION.SDK_INT < 27 || !routeIsCurrent() ||
            !archive.isAbsolute || !destination.isAbsolute ||
            archive.toPath().normalize() != archive.toPath() || destination.toPath().normalize() != destination.toPath()
        ) return@inspect BrowserOrdinarySpaceResult.Unavailable

        fun readable() = archive.canRead()
        fun writable() = destination.canWrite() ||
            (!destination.exists() && destination.parentFile?.canWrite() == true)
        val sourceDirect = readable()
        val targetDirect = writable()
        // Only the framework's own cache alias is safe to resolve here. A
        // protected source still belongs to its selected actor.
        val directArchive = if (sourceDirect) {
            resolveSpaceCacheAlias(archive, context.cacheDir) ?: return@inspect BrowserOrdinarySpaceResult.Unavailable
        } else null
        if (targetDirect && destination != destination.canonicalFile) return@inspect BrowserOrdinarySpaceResult.Unavailable
        val requestedStage = stagingDirectory.takeUnless { sourceDirect && targetDirect }
        val directStage = requestedStage?.let { resolveSpaceCacheAlias(it, context.cacheDir) }
        if (ordinarySpaceRoute(
                sourceDirect, targetDirect, hasPossibleSafGrant(archive), hasPossibleSafGrant(destination), mode,
                canUseElevatedForPath(archive.absolutePath, write = false),
                canUseElevatedForPath(destination.absolutePath, write = true)
            ) == OrdinarySpaceRoute.UNAVAILABLE
        ) return@inspect BrowserOrdinarySpaceResult.Unavailable

        val initialNamed = directArchive?.let { namedArchiveSpaceSnapshot(it) }
        suspend fun budgets(contents: NormalArchiveContents?) = inspectOrdinarySpaceBudgets(
            destination = destination,
            stagingDirectory = directStage,
            elevationMode = mode,
            elevatedDestination = !targetDirect,
            stagedSource = !sourceDirect,
            contents = contents,
            context = context,
        )
        val before = budgets(null)
        val broker = if (!sourceDirect) withSpaceCheckBrokerSource(archive, mode) { source, stamp ->
            BrokerArchiveSpaceSnapshot(stamp, LowSpaceZipEngine(journalDirectory, archiveAccess = source)
                .inspectNormalContents(source.archive, { !caller.isActive }, password))
        } else null
        val rootSource = if (!sourceDirect && mode == "root" && broker == null) RootEngine.spaceSource(archive) else null
        val contents = if (directArchive != null && initialNamed != null) {
            LowSpaceZipEngine(journalDirectory, expectedDirectIdentity = initialNamed.identity)
                .inspectNormalContents(directArchive, { !caller.isActive }, password)
        } else broker?.contents

        suspend fun sourceIsCurrent(): Boolean {
            currentCoroutineContext().ensureActive()
            if (!routeIsCurrent() || sourceDirect != readable() || targetDirect != writable()) return false
            if (initialNamed != null &&
                (resolveSpaceCacheAlias(archive, context.cacheDir) != directArchive || !initialNamed.isCurrent())
            ) return false
            if (requestedStage?.let { resolveSpaceCacheAlias(it, context.cacheDir) } != directStage) return false
            val stamp = broker?.stamp
            if (stamp != null && withSpaceCheckBrokerSource(archive, mode) { _, observed ->
                    observed == stamp
                } != true
            ) return false
            if (rootSource != null && RootEngine.spaceSource(archive) != rootSource) return false
            return true
        }

        if (!sourceIsCurrent()) return@inspect BrowserOrdinarySpaceResult.Stale
        val checked = budgets(contents)
        if (!before.sameStorageAs(checked) || !sourceIsCurrent()) {
            return@inspect BrowserOrdinarySpaceResult.Stale
        }
        if (checked.destination.availableBytes == null && checked.staging?.availableBytes == null) {
            return@inspect BrowserOrdinarySpaceResult.Unavailable
        }
        BrowserOrdinarySpaceResult.Estimate(
            quote = checked,
            declaredBytes = contents?.totalBytes,
            // A successfully inspected authorized descriptor already supplied
            // the packed length. Reuse it only after the unchanged source checks
            // above; never infer it from an inaccessible path or partial split.
            packedSourceBytes = initialNamed?.packedBytes ?: contents?.packedBytes ?: rootSource?.length,
            cacheScratchUnknown = contents?.cacheScratchUnknown == true,
            sourceMode = mode.takeUnless { sourceDirect }
        ) {
            withContext(Dispatchers.IO) {
                if (!sourceIsCurrent()) null else budgets(contents).takeIf {
                    checked.sameStorageAs(it) && sourceIsCurrent()
                }
            }
        }
    }
}
