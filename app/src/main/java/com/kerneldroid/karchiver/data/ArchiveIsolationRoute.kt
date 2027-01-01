package com.kerneldroid.karchiver.data

import androidx.annotation.RequiresApi
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import androidx.annotation.ChecksSdkIntAtLeast
import com.kerneldroid.karchiver.BuildConfig
import com.kerneldroid.karchiver.data.elevation.ElevatedFS
import com.kerneldroid.karchiver.data.elevation.RootEngine
import com.kerneldroid.karchiver.data.elevation.elevatedUidFor
import com.kerneldroid.karchiver.data.elevation.requireCaps
import com.kerneldroid.karchiver.data.isolation.ArchiveInspectionPolicy
import com.kerneldroid.karchiver.data.isolation.ArchiveInspectionStatus
import com.kerneldroid.karchiver.data.isolation.IsolatedInspectionException
import com.kerneldroid.karchiver.data.isolation.IsolatedZipInspector
import com.kerneldroid.karchiver.data.isolation.ZipInspectionDescriptor
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

@ChecksSdkIntAtLeast(api = 29)
internal fun isolatedArchiveInspectionEnabled(): Boolean =
    BuildConfig.ISOLATED_ZIP_INSPECTION && Build.VERSION.SDK_INT >= 29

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
@RequiresApi(29)
internal suspend fun FileSystemRepository.inspectArchiveThroughAuthorizedRoute(
    archive: File,
    password: CharArray?,
    elevated: ElevatedFS?,
    elevationMode: String,
): PreviewListing = withAuthorizedIsolatedArchive(archive, elevated, elevationMode) { descriptor ->
    IsolatedZipInspector.inspectDescriptor(descriptor.first(), archive.name, password, descriptor.drop(1))
}

/** A read operation receives only an already-authorized regular descriptor.
 * Storage and parser lifetimes remain independent. */
@RequiresApi(29)
internal suspend fun FileSystemRepository.readArchiveMemberIsolated(
    archive: File,
    entryName: String,
    maxBytes: Long,
    password: CharArray?,
    elevated: ElevatedFS? = null,
    elevationMode: String = "off",
): ByteArray = withContext(Dispatchers.IO) {
    check(isolatedArchiveInspectionEnabled())
    withAuthorizedIsolatedArchive(archive, elevated, elevationMode, MAX_READ_STAGE_BYTES) { descriptor ->
        IsolatedZipInspector.readEntryDescriptor(descriptor.first(), archive.name, entryName, maxBytes, password, descriptor.drop(1))
    }
}

@RequiresApi(29)
internal suspend fun FileSystemRepository.verifyArchiveIsolated(
    archive: File,
    password: CharArray?,
    elevated: ElevatedFS?,
    elevationMode: String,
): TestReport {
    check(isolatedArchiveInspectionEnabled())
    return withAuthorizedIsolatedArchive(archive, elevated, elevationMode, ArchiveInspectionPolicy.MAX_TRANSACTION_BYTES) { descriptor ->
        parseIsolatedTestReport(IsolatedZipInspector.verifyDescriptor(descriptor.first(), archive.name, password, descriptor.drop(1)))
    }
}

/** Private handoff is a read operation. The app chooses the requested output
 * name and publishes only bytes from a bounded member response. The isolated
 * worker never sees a destination pathname or writable descriptor. */
@RequiresApi(29)
internal suspend fun FileSystemRepository.stageArchiveMembersIsolated(
    archive: File,
    members: List<IsolatedHandoffMember>,
    cache: File,
    request: File,
    password: CharArray?,
    elevated: ElevatedFS?,
    elevationMode: String,
): Unit = withContext(Dispatchers.IO) {
    check(isolatedArchiveInspectionEnabled())
    ShareStaging.requireEmptyRequest(cache, request)
    validateIsolatedHandoffMembers(members)
    var complete = false
    try {
        withTimeoutOrNull(90_000L) {
            withAuthorizedIsolatedArchive(archive, elevated, elevationMode, MAX_READ_STAGE_BYTES) { descriptor ->
                var remaining = MAX_ISOLATED_HANDOFF_BYTES
                for (member in members) {
                    currentCoroutineContext().ensureActive()
                    val bytes = IsolatedZipInspector.readEntryDescriptor(
                        descriptor.first(), archive.name, member.archiveName,
                        minOf(remaining, ArchiveInspectionPolicy.MAX_RESULT_BYTES.toLong()), password, descriptor.drop(1)
                    )
                    try {
                        currentCoroutineContext().ensureActive()
                        if (bytes.size.toLong() != member.expectedSize || bytes.size.toLong() > remaining) {
                            throw IsolatedInspectionException(ArchiveInspectionStatus.INVALID)
                        }
                        writeIsolatedHandoffMember(request, member.relativePath, bytes)
                        remaining -= bytes.size.toLong()
                    } finally {
                        bytes.fill(0)
                    }
                }
            }
            true
        } ?: throw IsolatedInspectionException(ArchiveInspectionStatus.TIMEOUT)
        complete = true
    } finally {
        // A password retry starts with the same empty, private request.
        // No URI is granted until the entire operation has returned success.
        if (!complete) withContext(NonCancellable + Dispatchers.IO) {
            request.listFiles()?.forEach { deleteSingle(it) }
        }
    }
}

/** A whole Sift query pins one source across its optional metadata and content
 * passes. Search never stages root-only files: preserve its FD-only access
 * contract and avoid multiplying disk use during a directory search. */
@RequiresApi(29)
internal suspend fun <T> FileSystemRepository.withIsolatedSiftSource(
    archive: File,
    elevated: ElevatedFS?,
    elevationMode: String,
    block: suspend (List<ParcelFileDescriptor>) -> T
): T = withContext(Dispatchers.IO) {
    check(isolatedArchiveInspectionEnabled())
    withAuthorizedIsolatedArchive(archive, elevated, elevationMode, allowRootStage = false, operation = block)
}

private const val MAX_READ_STAGE_BYTES = 4L * 1024 * 1024 * 1024

@RequiresApi(29)
internal suspend fun <T> FileSystemRepository.withAuthorizedIsolatedArchive(
    archive: File,
    elevated: ElevatedFS?,
    elevationMode: String,
    maxStageBytes: Long = Long.MAX_VALUE,
    allowRootStage: Boolean = true,
    operation: suspend (List<ParcelFileDescriptor>) -> T,
): T = withIsolatedInputs(archive, elevated, elevationMode, maxStageBytes, allowRootStage) { inputs, _ ->
    operation(inputs)
}

/** Hold the complete set through all passes, including a multi-member handoff.
 * Recheck both pinned identities and local names before returning any result. */
@RequiresApi(29)
internal suspend fun <T> FileSystemRepository.withIsolatedInputs(
    archive: File,
    elevated: ElevatedFS?,
    elevationMode: String,
    maxStageBytes: Long,
    allowRootStage: Boolean = true,
    operation: suspend (List<ParcelFileDescriptor>, List<File>) -> T,
): T {
    check(isolatedArchiveInspectionEnabled())
    val split = IsolatedArchiveSourcePolicy.explicitSplit(archive.name)
    val parent = archive.absoluteFile.parentFile ?: unsupportedSplit()
    val saf = useSafFirst(archive) || (!archive.canRead() && safAutoFallback && safBridge?.hasGrantFor(archive, safVolumes) == true)
    val local = !saf && archive.canRead()
    val probes = IsolatedVolumes.probes(archive.name)
    val files = when {
        local -> IsolatedVolumes.local(archive)
        !split && (probes.isEmpty() || (!saf && elevated == null)) -> listOf(archive)
        else -> {
            val names = if (saf) safBridge?.itemsFor(parent, safVolumes)?.map { it.name }
                else {
                    if (elevated == null || !canUseElevatedForPath(archive.absolutePath, false)) unsupportedSplit()
                    requireCaps(archive, elevationMode, elevatedUidFor(elevated))
                    elevated.listFiles(parent)?.map { it.name }
                }
            currentCoroutineContext().ensureActive()
            if (!split && names?.any { name -> probes.any { name.equals(it, true) } } != true) {
                listOf(archive)
            } else {
                val context = currentCoroutineContext()
                val siblings = names?.asSequence()?.onEach { context.ensureActive() } ?: unsupportedSplit()
                IsolatedVolumes.resolve(archive.name, siblings).map { File(parent, it) }
            }
        }
    }
    if (files.size == 1) {
        return withAuthorizedSingle(archive, elevated, elevationMode, maxStageBytes, allowRootStage) { fd ->
            val before = checkedSource(fd)
            val result = operation(listOf(fd), files)
            if (!ZipInspectionDescriptor.unchanged(before, checkedSource(fd))) changedSource()
            result
        }
    }
    val inputs = ArrayList<ParcelFileDescriptor>()
    try {
        for (file in files) {
            currentCoroutineContext().ensureActive()
            val fd = when {
                local -> openLocalInspectionSource(file)
                saf -> safBridge?.openReadFdFor(file, safVolumes)
                else -> {
                    val engine = elevated ?: unsupportedSplit()
                    if (!canUseElevatedForPath(file.absolutePath, false)) unsupportedSplit()
                    requireCaps(file, elevationMode, elevatedUidFor(engine))
                    engine.openReadFd(file.absolutePath)
                }
            } ?: unsupportedSplit()
            inputs.add(fd)
        }
        val before = inputs.map(::checkedSource)
        if (before.map { it.st_dev to it.st_ino }.toSet().size != files.size) changedSource()
        val result = operation(inputs, files)
        currentCoroutineContext().ensureActive()
        inputs.forEachIndexed { i, fd ->
            if (!ZipInspectionDescriptor.unchanged(before[i], checkedSource(fd)) ||
                (local && !ZipInspectionDescriptor.unchanged(before[i], Os.lstat(files[i].absolutePath)))) changedSource()
        }
        if (local && IsolatedVolumes.local(archive) != files) changedSource()
        return result
    } finally {
        inputs.forEach(::closeQuietly)
    }
}

@RequiresApi(29)
internal fun checkedSource(fd: ParcelFileDescriptor): StructStat =
    ZipInspectionDescriptor.readOnlyRegular(fd) ?: throw IsolatedInspectionException(ArchiveInspectionStatus.UNSUPPORTED)

internal fun changedSource(): Nothing = throw IsolatedInspectionException(ArchiveInspectionStatus.INVALID)

@RequiresApi(29)
private suspend fun <T> FileSystemRepository.withAuthorizedSingle(
    archive: File,
    elevated: ElevatedFS?,
    elevationMode: String,
    maxStageBytes: Long = Long.MAX_VALUE,
    allowRootStage: Boolean = true,
    operation: suspend (ParcelFileDescriptor) -> T,
): T {
    if (IsolatedArchiveSourcePolicy.explicitSplit(archive.name)) unsupportedSplit()

    suspend fun inspect(pfd: ParcelFileDescriptor): T = pfd.use {
        // The worker deliberately does not spool virtual documents, pipes, or
        // device nodes into its memory or filesystem. A provider must supply
        // an actual ordinary, read-only seekable descriptor.
        if (!OsConstants.S_ISREG(Os.fstat(it.fileDescriptor).st_mode)) {
            throw IsolatedInspectionException(ArchiveInspectionStatus.UNSUPPORTED)
        }
        operation(it)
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
            if (IsolatedVolumes.local(archive).size != 1) changedSource()
            val result = operation(pfd)
            currentCoroutineContext().ensureActive()
            // A result from the pinned FD must not be displayed against a
            // different file that now occupies the original local name.
            val named = try { Os.lstat(archive.absolutePath) } catch (_: ErrnoException) {
                throw IsolatedInspectionException(ArchiveInspectionStatus.INVALID)
            }
            val opened = Os.fstat(pfd.fileDescriptor)
            if (!OsConstants.S_ISREG(named.st_mode) || !sameInspectionSource(named, opened) ||
                IsolatedVolumes.local(archive).size != 1) {
                throw IsolatedInspectionException(ArchiveInspectionStatus.INVALID)
            }
            return result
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
    if (!allowRootStage) throw IsolatedInspectionException(ArchiveInspectionStatus.UNSUPPORTED)
    if (engine !== RootEngine) throw IOException("Cannot obtain a read-only archive descriptor")
    val cache = tempDir ?: throw IOException("Private archive staging is unavailable")
    return withArchiveInputSlot(cache, archive.name) { staged ->
        val copied = if (maxStageBytes == Long.MAX_VALUE) {
            stageElevatedArchiveInput(engine, archive, staged)
        } else {
            // Respect the existing private staging route and its free-space
            // reserve, with a stricter cap for member reading/verification.
            val parent = staged.parentFile ?: throw IOException("Private staging directory unavailable")
            val available = (availableStorageBytes(parent) - 16L * 1024L * 1024L).coerceAtLeast(0L)
            RootEngine.stageFileForAppRead(archive, staged, minOf(available, maxStageBytes))
        }
        if (!copied) throw IOException("Cannot stage archive through its authorized storage route")
        currentCoroutineContext().ensureActive()
        val source = openLocalInspectionSource(staged)
            ?: throw IOException("Cannot open privately staged archive")
        source.use { operation(it) }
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

private fun sameInspectionSource(a: StructStat, b: StructStat): Boolean =
    a.st_dev == b.st_dev && a.st_ino == b.st_ino

@RequiresApi(29)
internal fun openLocalInspectionSource(file: File): ParcelFileDescriptor? {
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
