package com.kerneldroid.karchiver.data

import android.annotation.TargetApi
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import com.kerneldroid.karchiver.BuildConfig
import com.kerneldroid.karchiver.data.elevation.ElevatedFS
import com.kerneldroid.karchiver.data.elevation.RootEngine
import com.kerneldroid.karchiver.data.elevation.elevatedUidFor
import com.kerneldroid.karchiver.data.elevation.requireCaps
import com.kerneldroid.karchiver.data.isolation.ArchiveInspectionStatus
import com.kerneldroid.karchiver.data.isolation.IsolatedInspectionException
import com.kerneldroid.karchiver.data.isolation.IsolatedZipInspector
import java.io.File
import java.io.IOException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal fun isolatedArchiveInspectionEnabled(): Boolean =
    BuildConfig.ISOLATED_ZIP_INSPECTION && Build.VERSION.SDK_INT >= 29

/** A worker result is advisory, not authorization to overwrite output or cut
 * an archive. Existing operation-owned validation stays in the transaction. */
internal enum class ArchiveInspectionPurpose {
    DISPLAY, EXTRACTION_CONFLICT;
    fun useIsolation(enabled: Boolean): Boolean = enabled && this == DISPLAY
}

/** Some formats resolve several physical files in the normal dispatcher.
 * A one-descriptor request must never report a partial catalog as complete. */
internal object IsolatedArchiveSourcePolicy {
    private val rarPart = Regex("""(?i).+\.part[0-9]+\.rar""")
    private val numberedPart = Regex("""(?i).+\.[0-9]{3,}""")

    fun explicitSplit(name: String): Boolean =
        FormatRegistry.isSplitArchiveName(name) || rarPart.matches(name) ||
            (numberedPart.matches(name) && name.substringAfterLast('.').any { it != '0' })

    fun classicFirstParts(archive: String): List<String> {
        if (!archive.endsWith(".zip", ignoreCase = true) || archive.length <= 4) return emptyList()
        val stem = archive.dropLast(4)
        return listOf("$stem.z01", "$stem.Z01", "$stem.z001", "$stem.Z001")
    }
}

private fun unsupportedSplit(): Nothing =
    throw IsolatedInspectionException(ArchiveInspectionStatus.UNSUPPORTED)

/** Only acquisition failures can select another already-authorized storage route.
 * No parser, password, resource-limit, worker-death or source-change exception
 * may fall through to an in-process parser or a second broker. */
@TargetApi(29)
internal suspend fun FileSystemRepository.inspectArchiveThroughAuthorizedRoute(
    archive: File,
    password: CharArray?,
    elevated: ElevatedFS?,
    elevationMode: String,
): PreviewListing {
    check(Build.VERSION.SDK_INT >= 29)
    if (IsolatedArchiveSourcePolicy.explicitSplit(archive.name)) unsupportedSplit()

    suspend fun inspect(pfd: ParcelFileDescriptor): PreviewListing = pfd.use {
        // The worker deliberately does not spool virtual documents, pipes, or
        // device nodes into its memory or filesystem. A provider must supply
        // an actual ordinary, read-only seekable descriptor.
        if (!OsConstants.S_ISREG(Os.fstat(it.fileDescriptor).st_mode)) {
            throw IsolatedInspectionException(ArchiveInspectionStatus.UNSUPPORTED)
        }
        IsolatedZipInspector.inspectDescriptor(it, archive.name, password)
    }

    suspend fun fromSaf(): ParcelFileDescriptor? {
        if (!safAutoFallback) return null
        val result = safBridge?.openReadFdFor(archive, safVolumes)
        currentCoroutineContext().ensureActiveOrClose(result)
        return result
    }

    // Do not silently override a preferred SAF route with a root or direct path.
    if (useSafFirst(archive)) {
        return inspect(fromSaf() ?: throw IOException("Archive is unavailable through the authorized storage provider"))
    }

    openLocalInspectionSource(archive)?.let { pfd ->
        pfd.use {
            // Fixed companion probes avoid scanning huge directories in the
            // UI path. The worker independently validates single-volume ZIP.
            rejectKnownClassicCompanions(archive)
            return inspectOwnedLocal(pfd, archive.name, password)
        }
    }

    fromSaf()?.let { return inspect(it) }

    val engine = elevated ?: throw IOException("Cannot read archive through an authorized storage route")
    if (!canUseElevatedForPath(archive.absolutePath, write = false)) {
        throw SecurityException("Elevated read access is disabled for this path")
    }
    requireCaps(archive, elevationMode, elevatedUidFor(engine))
    val pfd = engine.openReadFd(archive.absolutePath)
    currentCoroutineContext().ensureActiveOrClose(pfd)
    if (pfd != null) return inspect(pfd)

    // The existing bounded private staging route is necessary for a root
    // shell without an FD transport. No archive parser runs in the app.
    if (engine !== RootEngine) throw IOException("Cannot obtain a read-only archive descriptor")
    val cache = tempDir ?: throw IOException("Private archive staging is unavailable")
    return withArchiveInputSlot(cache, archive.name) { staged ->
        if (!stageElevatedArchiveInput(engine, archive, staged)) {
            throw IOException("Cannot stage archive through its authorized storage route")
        }
        currentCoroutineContext().ensureActive()
        val source = openLocalInspectionSource(staged)
            ?: throw IOException("Cannot open privately staged archive")
        source.use { inspectOwnedLocal(it, archive.name, password) }
    }
}

private fun kotlin.coroutines.CoroutineContext.ensureActiveOrClose(pfd: ParcelFileDescriptor?) {
    try {
        ensureActive()
    } catch (e: kotlinx.coroutines.CancellationException) {
        pfd?.let(::closeQuietly)
        throw e
    }
}

@TargetApi(29)
private suspend fun inspectOwnedLocal(pfd: ParcelFileDescriptor, name: String, password: CharArray?): PreviewListing =
    IsolatedZipInspector.inspectDescriptor(pfd, name, password)

private fun sameInspectionSource(a: StructStat, b: StructStat): Boolean =
    a.st_dev == b.st_dev && a.st_ino == b.st_ino

@TargetApi(29)
private fun openLocalInspectionSource(file: File): ParcelFileDescriptor? {
    val named = try {
        Os.lstat(file.absolutePath)
    } catch (_: ErrnoException) {
        return null
    }
    if (!OsConstants.S_ISREG(named.st_mode)) {
        throw IsolatedInspectionException(ArchiveInspectionStatus.UNSUPPORTED)
    }
    val fd = try {
        Os.open(file.absolutePath,
            OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK or OsConstants.O_CLOEXEC, 0)
    } catch (e: ErrnoException) {
        if (e.errno == OsConstants.ELOOP) throw SecurityException("Archive source changed before isolation")
        return null
    }
    try {
        val opened = Os.fstat(fd)
        val after = try { Os.lstat(file.absolutePath) } catch (_: ErrnoException) {
            throw SecurityException("Archive source changed before isolation")
        }
        if (!OsConstants.S_ISREG(opened.st_mode) ||
            !sameInspectionSource(named, opened) || !sameInspectionSource(opened, after)) {
            throw SecurityException("Archive source changed before isolation")
        }
        return ParcelFileDescriptor.dup(fd)
    } finally {
        Os.close(fd)
    }
}

private suspend fun rejectKnownClassicCompanions(archive: File) {
    val parent = archive.parentFile ?: return
    // This bounded precheck only improves the error for a known first part.
    // Missing/inaccessible names never enable a fallback. The native reader
    // independently validates single-volume structure and refuses split data.
    for (name in IsolatedArchiveSourcePolicy.classicFirstParts(archive.name)) {
        currentCoroutineContext().ensureActive()
        if (java.nio.file.Files.exists(File(parent, name).toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            unsupportedSplit()
        }
    }
}
