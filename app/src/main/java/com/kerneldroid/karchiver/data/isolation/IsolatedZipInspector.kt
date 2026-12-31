package com.kerneldroid.karchiver.data.isolation

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import com.kerneldroid.karchiver.data.PreviewListing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.BufferedInputStream
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.util.UUID
import kotlin.coroutines.CoroutineContext

internal class IsolatedInspectionException : SecurityException("Isolated ZIP inspection failed; no unsafe retry")

/** The app passes only a read-only descriptor for an already accessible local archive. */
internal object IsolatedZipInspector {
    private const val TIMEOUT_MS = 30_000L
    private val operation = Mutex()

    @Volatile
    private var appContext: Context? = null

    fun attach(context: Context) {
        if (Build.VERSION.SDK_INT >= 29 && !Process.isIsolated()) {
            appContext = context.applicationContext
        }
    }

    /** Null denotes only an unselected format/route, not a failed isolated worker. */
    suspend fun tryInspect(file: File): PreviewListing? {
        if (Build.VERSION.SDK_INT < 29) return null
        val context = appContext ?: return null
        if (!file.extension.equals("zip", ignoreCase = true)) return null
        return operation.withLock {
            withContext(Dispatchers.IO) {
                val source = openCandidate(file) ?: return@withContext null
                source.use { fd ->
                    val before = try {
                        ZipInspectionDescriptor.readOnlyRegular(fd)?.takeIf {
                            ZipInspectionDescriptor.admitted(fd.fileDescriptor, it)
                        }
                    } catch (_: Exception) { null } ?: return@withContext null
                    currentCoroutineContext().ensureActive()
                    val listing = inspectSelected(context, fd)
                    val after = try { ZipInspectionDescriptor.readOnlyRegular(fd) } catch (_: Exception) { null }
                    if (after == null || !ZipInspectionDescriptor.unchanged(before, after)) {
                        throw IsolatedInspectionException()
                    }
                    listing
                }
            }
        }
    }

    @android.annotation.TargetApi(29)
    private suspend fun openCandidate(file: File): ParcelFileDescriptor? {
        try {
            val parent = file.parentFile ?: return null
            // Preserve path-based split ZIP discovery. An unreadable sibling directory
            // is not eligible for the first isolated route.
            Files.newDirectoryStream(parent.toPath()).use { children ->
                var count = 0
                for (child in children) {
                    currentCoroutineContext().ensureActive()
                    if (++count > 100_000 ||
                        ClassicZipInspectionPolicy.isClassicSibling(file.name, child.fileName.toString())
                    ) return null
                }
            }
            val fd = Os.open(file.absolutePath,
                OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK or OsConstants.O_CLOEXEC, 0)
            try {
                return ParcelFileDescriptor.dup(fd)
            } finally {
                Os.close(fd)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return null
        }
    }

    @android.annotation.TargetApi(29)
    private suspend fun inspectSelected(context: Context, archive: ParcelFileDescriptor): PreviewListing {
        val deadline = SystemClock.elapsedRealtime() + TIMEOUT_MS
        val service = CompletableDeferred<IIsolatedZipInspection>()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                val endpoint = IIsolatedZipInspection.Stub.asInterface(binder)
                if (endpoint == null) service.completeExceptionally(IsolatedInspectionException())
                else service.complete(endpoint)
            }
            override fun onServiceDisconnected(name: ComponentName?) {
                service.completeExceptionally(IsolatedInspectionException())
            }
            override fun onBindingDied(name: ComponentName?) {
                service.completeExceptionally(IsolatedInspectionException())
            }
            override fun onNullBinding(name: ComponentName?) {
                service.completeExceptionally(IsolatedInspectionException())
            }
        }

        var bound = false
        var endpoint: IIsolatedZipInspection? = null
        var completed = false
        try {
            return withTimeout(TIMEOUT_MS) {
                bound = context.bindIsolatedService(
                    Intent(context, IsolatedZipInspectionService::class.java),
                    Context.BIND_AUTO_CREATE,
                    "zip_" + UUID.randomUUID().toString().replace("-", ""),
                    context.mainExecutor,
                    connection
                )
                if (!bound) throw IsolatedInspectionException()
                val worker = service.await()
                endpoint = worker
                val pipe = ParcelFileDescriptor.createPipe()
                val reader = pipe[0]
                val writer = pipe[1]
                reader.use {
                    writer.use {
                        worker.inspect(archive, writer)
                    }
                    val stream = DeadlinePipeInputStream(reader.fileDescriptor, deadline, currentCoroutineContext())
                    val reply = ZipInspectionWire.read(BufferedInputStream(stream))
                    if (reply.workerUid == Process.myUid() ||
                        (Build.VERSION.SDK_INT >= 34 && !Process.isIsolatedUid(reply.workerUid))
                    ) throw IsolatedInspectionException()
                    completed = true
                    reply.listing
                }
            }
        } catch (cancelled: CancellationException) {
            // Timeout is a failed selected route, not a reason to retry in the main process.
            if (cancelled is kotlinx.coroutines.TimeoutCancellationException &&
                currentCoroutineContext().isActiveForInspection()) throw IsolatedInspectionException()
            throw cancelled
        } catch (_: Exception) {
            throw IsolatedInspectionException()
        } finally {
            if (!completed) runCatching { endpoint?.cancel() }
            if (bound) runCatching { context.unbindService(connection) }
        }
    }

    private fun CoroutineContext.isActiveForInspection(): Boolean =
        this[kotlinx.coroutines.Job]?.isActive != false
}

/** A pipe read has an end-to-end time budget and observes cancellation even if the parser hangs. */
private class DeadlinePipeInputStream(
    private val fd: FileDescriptor,
    private val deadline: Long,
    private val context: CoroutineContext
) : InputStream() {
    private val one = ByteArray(1)

    override fun read(): Int = if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 255

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val poll = StructPollfd().apply {
            fd = this@DeadlinePipeInputStream.fd
            events = OsConstants.POLLIN.toShort()
        }
        while (true) {
            context.ensureActive()
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0) throw IOException("Inspection response timed out")
            try {
                if (Os.poll(arrayOf(poll), minOf(remaining, 200L).toInt()) == 0) continue
                val n = Os.read(fd, buffer, offset, length)
                return if (n == 0) -1 else n
            } catch (error: ErrnoException) {
                if (error.errno != OsConstants.EINTR) throw IOException("Inspection response unavailable")
            }
        }
    }
}
