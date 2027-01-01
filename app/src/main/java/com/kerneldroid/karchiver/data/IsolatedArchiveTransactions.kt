package com.kerneldroid.karchiver.data

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import androidx.annotation.RequiresApi
import com.kerneldroid.karchiver.data.archive.TaskManager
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
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

private const val RESERVE = 16L * 1024 * 1024
// Match the native extraction publisher. Release scratch from the tail in
// bounded windows, including when the replacement is a single large file.
private const val COPY_WINDOW = 4L * 1024 * 1024

private fun checkPublicationSpace(parent: File, scratch: ParcelFileDescriptor) {
    val size = scratch.statSize
    if (size < 0) changedSource()
    val available = availableStorageBytes(parent) - RESERVE
    if (available >= size) return
    val sameStore = Os.stat(parent.absolutePath).st_dev == Os.fstat(scratch.fileDescriptor).st_dev ||
        IsolatedZipInspector.sharesCacheVolume(parent)
    if (!sameStore || available < minOf(size, COPY_WINDOW)) {
        throw IOException("Insufficient space for archive output")
    }
}

/** No published file or parent directory is ever writable by the worker. */
private suspend fun <T> withScratch(block: suspend (ParcelFileDescriptor, Long) -> T): T {
    val cache = IsolatedZipInspector.cacheDir()
    val available = availableStorageBytes(cache) - RESERVE - COPY_WINDOW
    if (available <= 0) throw IOException("No space for isolated archive transaction")
    val path = File.createTempFile("archive-worker-", ".tmp", cache)
    try {
        return ParcelFileDescriptor.open(path, ParcelFileDescriptor.MODE_READ_WRITE).use { fd ->
            Os.remove(path.absolutePath)
            block(fd, available.coerceAtMost(1L shl 40))
        }
    } finally {
        path.delete()
    }
}

private suspend fun checkTask(taskId: Long) {
    currentCoroutineContext().ensureActive()
    if (taskId > 0 && TaskManager.isCancelled(taskId)) throw CancellationException("Cancelled")
}

/** Remote tasks have no local native progress counter. Observe only scratch extent. */
internal suspend fun <T> workerTask(taskId: Long, scratch: ParcelFileDescriptor? = null, block: suspend () -> T): T {
    checkTask(taskId)
    if (taskId <= 0) return block()
    return coroutineScope {
        val slot = TaskManager.registerLiveProgress(taskId)
        val work = async { block() }
        val monitor = launch {
            while (work.isActive) {
                if (TaskManager.isCancelled(taskId)) {
                    work.cancel()
                    break
                }
                if (scratch != null) slot.done.set(scratch.statSize.coerceAtLeast(0))
                delay(150)
            }
        }
        try {
            work.await().also { checkTask(taskId) }
        } finally {
            monitor.cancel()
            TaskManager.clearLiveProgress(taskId)
        }
    }
}

@RequiresApi(29)
internal suspend fun FileSystemRepository.extractIsolated(
    archive: File, dest: File, password: CharArray?, elevated: ElevatedFS?, mode: String,
    selection: List<String>?, taskId: Long, relaxed: Boolean, replace: Set<String>
) {
    val selected = selection.orEmpty().toList()
    if (selected.size > ArchiveInspectionPolicy.MAX_ENTRIES) limit()
    val request = JSONObject().put("op", "extract").put("names", JSONArray(selected))
        .put("relaxed", relaxed).toString()
    withScratch { scratch, available ->
        val limit = if (relaxed) available else minOf(available, ArchiveInspectionPolicy.MAX_TRANSACTION_BYTES)
        val (manifest, sources) = withIsolatedInputs(archive, elevated, mode, ArchiveInspectionPolicy.MAX_TRANSACTION_BYTES) { inputs, files ->
            // Acquisition can itself consume private storage on the root staging route.
            val afterStaging = minOf(limit, availableStorageBytes(IsolatedZipInspector.cacheDir()) - RESERVE - COPY_WINDOW)
            if (afterStaging <= 0) throw IOException("No space for isolated archive transaction")
            workerTask(taskId, scratch) {
                IsolatedZipInspector.extract(inputs, archive.name, password, request, scratch, afterStaging)
            } to files
        }
        checkTask(taskId)
        if (manifest.encrypted || scratch.statSize !in 0..limit) changedSource()
        val entries = manifest.entries
        val fields = LongArray(entries.size * 2)
        val names = Array(entries.size) { i ->
            val e = entries[i]
            if (e.mode != 0 || (e.isDir && e.size != 0L)) changedSource()
            fields[i * 2] = if (e.isDir) -1 else e.size
            fields[i * 2 + 1] = e.modified
            e.name
        }
        fun publish(dir: File) {
            val parent = generateSequence(dir.absoluteFile) { it.parentFile }.firstOrNull { it.exists() }
            if (parent == null) throw IOException("Cannot locate destination storage")
            checkPublicationSpace(parent, scratch)
            val code = RustBridge.publishIsolatedExtraction(
                taskId, scratch.fd, dir.absolutePath, sources.map { it.absolutePath }.toTypedArray(),
                names, fields, selected.toTypedArray(), replace.toTypedArray(), relaxed
            )
            if (code == RustBridge.CODE_CANCELLED) throw CancellationException("Cancelled")
            check(code == RustBridge.CODE_OK)
        }
        val direct = generateSequence(dest.absoluteFile) { it.parentFile }.firstOrNull { it.exists() }?.canWrite() == true
        if (!useSafFirst(dest) && direct) {
            publish(dest)
        } else {
            val bridge = safBridge?.takeIf { safAutoFallback && it.hasGrantFor(dest, safVolumes) }
            if (bridge == null) {
                if (useSafFirst(dest) || elevated == null || !canUseElevatedForPath(dest.absolutePath, true)) {
                    throw IOException("No authorized extraction destination")
                }
                requireCaps(dest, mode, elevatedUidFor(elevated))
            }
            val stage = Files.createTempDirectory(IsolatedZipInspector.cacheDir().toPath(), "isolated-out-").toFile()
            try {
                publish(stage)
                // A broker must never receive an archive self-overwrite, even
                // when its staging path has a different filesystem identity.
                val protected = sources.map { it.absoluteFile.normalize().path.lowercase() }.toSet()
                if (names.any { File(dest, it).absoluteFile.normalize().path.lowercase() in protected }) changedSource()
                val stop = transferCancellation { taskId > 0 && TaskManager.isCancelled(taskId) }
                TaskManager.withStaging(taskId) {
                    checkTransferActive(stop)
                    if (bridge != null) {
                        if (!bridge.copyStagedOut(stage, dest, safVolumes, stop, approvedReplacements = replace)) {
                            throw IOException("Cannot publish extraction")
                        }
                    } else {
                        publishElevated(stage, dest, checkNotNull(elevated), mode, replace, stop)
                    }
                }
            } finally {
                deleteSingle(stage)
            }
        }
    }
}

/** Never replace a whole existing directory with a selected subset. */
private suspend fun FileSystemRepository.publishElevated(
    stage: File, dest: File, engine: ElevatedFS, mode: String, replace: Set<String>, stop: () -> Boolean
) {
    val uid = elevatedUidFor(engine)
    Files.walk(stage.toPath()).use { paths ->
        for (path in paths.iterator()) {
            checkTransferActive(stop)
            val relative = stage.toPath().relativize(path)
            val target = File(dest, relative.toString())
            if (!canUseElevatedForPath(target.path, true)) throw IOException("Unauthorized extraction path")
            requireCaps(target, mode, uid)
            val existing = engine.stat(target.path)
            val directory = Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)
            if (existing != null && existing.isDirectory != directory) throw IOException("Extraction type conflict")
            if (directory) {
                if (existing != null) continue
                // Root accepts only a checked publication through its trusted-parent transport.
                if (engine === RootEngine) {
                    val empty = Files.createTempDirectory(stage.parentFile!!.toPath(), "isolated-dir-").toFile()
                    try {
                        if (!engine.copyInto(empty, target, replaceExisting = false)) throw IOException("Cannot create directory")
                    } finally {
                        empty.delete()
                    }
                } else if (!engine.mkdirs(target)) throw IOException("Cannot create directory")
            } else {
                val allowed = relative.getName(0).toString() in replace
                val ok = if (engine === RootEngine) engine.copyInto(path.toFile(), target, replaceExisting = allowed)
                    else (allowed || existing == null) && engine.copyInto(path.toFile(), target)
                if (!ok) throw IOException("Cannot publish extraction")
            }
        }
    }
}

private fun limit(): Nothing = throw IsolatedInspectionException(ArchiveInspectionStatus.LIMIT)

@RequiresApi(29)
private class EditInputs : AutoCloseable {
    val descriptors = ArrayList<ParcelFileDescriptor>()
    private val paths = ArrayList<File?>()
    private val stamps = ArrayList<android.system.StructStat>()

    fun add(file: File, anonymous: Boolean = false) {
        if (descriptors.size >= ArchiveInspectionPolicy.MAX_INPUTS) limit()
        val fd = openLocalInspectionSource(file) ?: throw IOException("Cannot open edit input")
        descriptors.add(fd)
        if (anonymous) Os.remove(file.absolutePath)
        val stamp = checkedSource(fd)
        if (stamps.any { it.st_dev == stamp.st_dev && it.st_ino == stamp.st_ino }) changedSource()
        paths.add(if (anonymous) null else file)
        stamps.add(stamp)
    }

    fun validate() {
        descriptors.forEachIndexed { i, fd ->
            if (!ZipInspectionDescriptor.unchanged(stamps[i], checkedSource(fd))) changedSource()
            paths[i]?.let {
                if (!ZipInspectionDescriptor.unchanged(stamps[i], Os.lstat(it.absolutePath))) changedSource()
            }
        }
    }

    suspend fun additions(sources: List<File>, destination: String, taskId: Long): JSONArray {
        val prefix = destination.replace('\\', '/').trim('/').let { if (it.isEmpty()) "" else "$it/" }
        val names = JSONArray()
        var bytes = 0
        for (source in sources) {
            val root = source.absoluteFile
            Files.walk(root.toPath()).use { tree ->
                for (path in tree.iterator()) {
                    checkTask(taskId)
                    val relative = root.parentFile?.toPath()?.relativize(path)?.toString() ?: changedSource()
                    val directory = Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)
                    val name = prefix + relative + if (directory) "/" else ""
                    bytes += name.toByteArray().size
                    if (bytes > ArchiveInspectionPolicy.MAX_NAME_BYTES || names.length() >= ArchiveInspectionPolicy.MAX_ENTRIES) limit()
                    if (!directory) add(path.toFile())
                    names.put(name)
                }
            }
        }
        return names
    }

    override fun close() = descriptors.forEach(::closeQuietly)
}

// The worker queue serializes individual calls only. Keep a second edit
// from pinning the old archive between the rewrite, verification and rename.
private val editLock = Mutex()

@RequiresApi(29)
internal suspend fun editArchiveIsolated(
    archive: File, password: CharArray?, taskId: Long, request: JSONObject,
    sources: List<File> = emptyList(), destination: String = "", content: ByteArray? = null
): Unit = editLock.withLock {
    check(isolatedArchiveInspectionEnabled())
    checkTask(taskId)
    if (!archive.isFile || !archive.canWrite()) throw IOException("Editing requires a writable local file")
    if (IsolatedArchiveSourcePolicy.explicitSplit(archive.name) || IsolatedVolumes.local(archive).size != 1 ||
        isRarArchive(archive)) throw IsolatedInspectionException(ArchiveInspectionStatus.UNSUPPORTED)
    val parent = archive.absoluteFile.parentFile ?: changedSource()
    EditInputs().use { inputs ->
        inputs.add(archive)
        if (content != null) {
            if (content.size > 2 * 1024 * 1024) limit()
            val text = File.createTempFile("archive-text-", ".tmp", IsolatedZipInspector.cacheDir())
            try {
                text.writeBytes(content)
                inputs.add(text, anonymous = true)
            } finally {
                text.delete()
            }
        }
        if (sources.isNotEmpty()) request.put("names", inputs.additions(sources, destination, taskId))
        withScratch { scratch, available ->
            val notice = workerTask(taskId, scratch) {
                IsolatedZipInspector.edit(inputs.descriptors, archive.name, password, request.toString(),
                    scratch, minOf(available, ArchiveInspectionPolicy.MAX_TRANSACTION_BYTES))
            }
            inputs.validate()
            checkPublicationSpace(parent, scratch)
            val pending = File(parent, ".karchiver-edit-${UUID.randomUUID()}.tmp")
            val out = Os.open(pending.absolutePath,
                OsConstants.O_WRONLY or OsConstants.O_CREAT or OsConstants.O_EXCL or
                    OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC, 384)
            var committed = false
            try {
                val size = scratch.statSize
                val buffer = ByteArray(256 * 1024)
                var end = size
                try {
                    while (end > 0) {
                        val start = (end - COPY_WINDOW).coerceAtLeast(0)
                        var pos = start
                        while (pos < end) {
                            checkTask(taskId)
                            val n = Os.pread(scratch.fileDescriptor, buffer, 0, minOf(buffer.size.toLong(), end - pos).toInt(), pos)
                            if (n <= 0) changedSource()
                            var offset = 0
                            while (offset < n) {
                                val written = Os.pwrite(out, buffer, offset, n - offset, pos + offset)
                                if (written <= 0) throw IOException("Cannot write replacement archive")
                                offset += written
                            }
                            pos += n
                        }
                        Os.ftruncate(scratch.fileDescriptor, start)
                        end = start
                    }
                    Os.fsync(out)
                } finally {
                    buffer.fill(0)
                }
                val candidate = Os.fstat(out)
                if (candidate.st_size != size) changedSource()
                // A successful writer cannot certify its own bytes. A fresh
                // read-only worker checks the finished archive before rename.
                val verified = openLocalInspectionSource(pending)?.use { fd ->
                    if (!ZipInspectionDescriptor.unchanged(candidate, checkedSource(fd))) changedSource()
                    workerTask(taskId) {
                        parseIsolatedTestReport(IsolatedZipInspector.verifyDescriptor(fd, archive.name, password)).ok
                    }
                }
                if (verified != true || !ZipInspectionDescriptor.unchanged(candidate, Os.lstat(pending.absolutePath))) changedSource()
                checkTask(taskId)
                if (IsolatedVolumes.local(archive).size != 1) changedSource()
                inputs.validate()
                Os.rename(pending.absolutePath, archive.absolutePath)
                committed = true
                RustBridge.recordIsolatedEditNotice(taskId, notice)
            } finally {
                if (!committed) bestEffort {
                    val named = Os.lstat(pending.absolutePath)
                    val opened = Os.fstat(out)
                    if (named.st_dev == opened.st_dev && named.st_ino == opened.st_ino) Os.remove(pending.absolutePath)
                }
                bestEffort { Os.close(out) }
            }
        }
    }
}
