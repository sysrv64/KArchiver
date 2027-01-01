package com.kerneldroid.karchiver.data.isolation

import android.annotation.TargetApi
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SharedMemory
import android.os.SystemClock
import android.system.OsConstants
import com.kerneldroid.karchiver.data.PreviewListing
import com.kerneldroid.karchiver.data.withWipedPasswordChars
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/** FD-only read operations. Route selection and descriptor acquisition belong to the caller. */
internal object IsolatedZipInspector {
    private val queue = ArchiveInspectionQueue()

    @Volatile
    private var appContext: Context? = null

    fun attach(context: Context) {
        if (Build.VERSION.SDK_INT >= 29 && !Process.isIsolated()) {
            appContext = context.applicationContext
        }
    }

    /**
     * Inspect an already authorized, seekable regular file through a borrowed
     * read-only descriptor. The caller retains ownership of [pfd] but must not
     * use its shared file offset concurrently with this request.
     * Once selected, any failure is terminal; never retry in the main process.
     */
    suspend fun inspectDescriptor(
        pfd: ParcelFileDescriptor,
        nameHint: String,
        password: CharArray?
    ): PreviewListing = inspect(pfd, nameHint, password, ArchiveInspectionOperation.catalog()) { snapshot, checkActive ->
        ArchiveInspectionWire.read(snapshot, checkActive)
    }

    suspend fun readEntryDescriptor(
        pfd: ParcelFileDescriptor,
        nameHint: String,
        entryName: String,
        maxBytes: Long,
        password: CharArray?
    ): ByteArray = inspect(pfd, nameHint, password, ArchiveInspectionOperation.read(entryName, maxBytes)) { snapshot, _ ->
        snapshot
    }

    suspend fun verifyDescriptor(
        pfd: ParcelFileDescriptor,
        nameHint: String,
        password: CharArray?
    ): String = inspect(pfd, nameHint, password, ArchiveInspectionOperation.verify()) { snapshot, _ ->
        ArchiveInspectionOperation.decodeVerification(snapshot)
    }

    /** Search uses the same pinned FD, queue and one-shot worker as other reads. */
    suspend fun siftDescriptor(
        pfd: ParcelFileDescriptor,
        nameHint: String,
        request: String
    ): String = inspect(pfd, nameHint, null, ArchiveInspectionOperation.sift(request)) { snapshot, _ ->
        ArchiveInspectionOperation.decodeSift(snapshot)
    }

    private suspend fun <T : Any> inspect(
        pfd: ParcelFileDescriptor,
        nameHint: String,
        password: CharArray?,
        operation: ArchiveInspectionOperation,
        decode: (ByteArray, () -> Unit) -> T
    ): T {
        if (Build.VERSION.SDK_INT < 29) throw IsolatedInspectionException(ArchiveInspectionStatus.UNSUPPORTED)
        val context = appContext ?: throw IsolatedInspectionException(ArchiveInspectionStatus.UNAVAILABLE)
        if (!ArchiveInspectionPolicy.acceptsNameHint(nameHint)) {
            throw IsolatedInspectionException(ArchiveInspectionStatus.INVALID)
        }
        if (!ArchiveInspectionPolicy.acceptsPasswordLength(password)) {
            throw IsolatedInspectionException(ArchiveInspectionStatus.LIMIT)
        }

        // At most one active worker and one waiting request; no encoded
        // credential or duplicated FD is held by the waiter. The timeout starts
        // here, not after acquiring the mutex.
        val deadline = SystemClock.elapsedRealtime() + ArchiveInspectionPolicy.TIMEOUT_MS
        try {
            return withTimeoutOrNull(ArchiveInspectionPolicy.TIMEOUT_MS) {
                queue.withRequest {
                    withContext(Dispatchers.IO) {
                        checkDeadline(deadline)
                        ParcelFileDescriptor.dup(pfd.fileDescriptor).use { source ->
                            val before = ZipInspectionDescriptor.readOnlyRegular(source)
                                ?: throw IsolatedInspectionException(ArchiveInspectionStatus.INVALID)
                            val listing = inspectSelected(context, source, nameHint, password, operation, deadline, decode)
                            val after = ZipInspectionDescriptor.readOnlyRegular(source)
                            val original = ZipInspectionDescriptor.readOnlyRegular(pfd)
                            if (after == null || original == null ||
                                !ZipInspectionDescriptor.unchanged(before, after) ||
                                !ZipInspectionDescriptor.unchanged(before, original)
                            ) throw IsolatedInspectionException(ArchiveInspectionStatus.INVALID)
                            checkDeadline(deadline)
                            listing
                        }
                    }
                }
            } ?: throw IsolatedInspectionException(ArchiveInspectionStatus.TIMEOUT)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (typed: IsolatedInspectionException) {
            throw typed
        } catch (_: Exception) {
            throw IsolatedInspectionException()
        }
    }

    private suspend fun checkDeadline(deadline: Long) {
        currentCoroutineContext().ensureActive()
        if (SystemClock.elapsedRealtime() >= deadline) throw IsolatedInspectionException(ArchiveInspectionStatus.TIMEOUT)
    }

    @TargetApi(29)
    private suspend fun <T : Any> inspectSelected(
        context: Context,
        archive: ParcelFileDescriptor,
        nameHint: String,
        password: CharArray?,
        operation: ArchiveInspectionOperation,
        deadline: Long,
        decode: (ByteArray, () -> Unit) -> T
    ): T {
        val exchange = ArchiveInspectionExchange<IIsolatedZipInspection>()

        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                val endpoint = IIsolatedZipInspection.Stub.asInterface(binder)
                if (endpoint == null) exchange.unavailable() else exchange.connected(endpoint)
            }
            override fun onServiceDisconnected(name: ComponentName?) = exchange.interrupted()
            override fun onBindingDied(name: ComponentName?) = exchange.interrupted()
            override fun onNullBinding(name: ComponentName?) = exchange.unavailable()
        }

        val callback = object : IArchiveInspectionCallback.Stub() {
            override fun onResult(result: Int, memory: SharedMemory?) {
                // The actual transaction sender is the authority, not a worker
                // supplied UID in the metadata. On pre-34 Android the public
                // UID classifier is unavailable; the explicitly isolated OS
                // service binding and private one-shot callback are the boundary.
                val uid = Binder.getCallingUid()
                if (uid <= 0 || uid == Process.myUid() ||
                    (Build.VERSION.SDK_INT >= 34 && !Process.isIsolatedUid(uid))
                ) {
                    runCatching { memory?.close() }
                    return
                }
                try {
                    if (!exchange.claimReply()) return
                    if (SystemClock.elapsedRealtime() >= deadline) {
                        throw IsolatedInspectionException(ArchiveInspectionStatus.TIMEOUT)
                    }
                    if (!operation.acceptsResponse(result, memory != null)) {
                        throw IsolatedInspectionException(ArchiveInspectionStatus.INVALID)
                    }
                    if (result < 0) {
                        throw IsolatedInspectionException(
                            ArchiveInspectionStatus.fromCode(result) ?: ArchiveInspectionStatus.FAILED
                        )
                    }
                    if (result == 0) {
                        exchange.reply(ByteArray(0))
                        return
                    }
                    if (memory == null || memory.size != operation.mappingCapacity) {
                        throw IsolatedInspectionException(ArchiveInspectionStatus.INVALID)
                    }

                    // Close this handle in this callback no matter who wins
                    // timeout/death/cancellation. No closable resource is ever
                    // stored in a deferred. Do not parse live worker memory.
                    check(memory.setProtect(OsConstants.PROT_READ))
                    val mapped = memory.map(OsConstants.PROT_READ, 0, result)
                    val snapshot = try {
                        ByteArray(result).also { mapped.get(it) }
                    } finally {
                        SharedMemory.unmap(mapped)
                    }
                    exchange.reply(snapshot)
                } catch (typed: IsolatedInspectionException) {
                    exchange.replyFailed(typed)
                } catch (_: OutOfMemoryError) {
                    exchange.replyFailed(IsolatedInspectionException(ArchiveInspectionStatus.LIMIT))
                } catch (_: Exception) {
                    exchange.replyFailed(IsolatedInspectionException())
                } finally {
                    runCatching { memory?.close() }
                }
            }
        }

        var bindingAttempted = false
        var endpoint: IIsolatedZipInspection? = null
        var remote: IBinder? = null
        val died = IBinder.DeathRecipient { exchange.interrupted() }
        var linked = false
        var completed = false
        try {
            checkDeadline(deadline)
            // Even an unsuccessful binding attempt may register a connection.
            bindingAttempted = true
            val bound = try {
                context.bindIsolatedService(
                    Intent(context, IsolatedZipInspectionService::class.java),
                    Context.BIND_AUTO_CREATE,
                    "archive_" + UUID.randomUUID().toString().replace("-", ""),
                    context.mainExecutor,
                    connection
                )
            } catch (_: RuntimeException) {
                throw IsolatedInspectionException(ArchiveInspectionStatus.UNAVAILABLE)
            }
            if (!bound) throw IsolatedInspectionException(ArchiveInspectionStatus.UNAVAILABLE)
            val worker = exchange.awaitConnection()
            checkDeadline(deadline)
            endpoint = worker
            val binder = worker.asBinder()
            remote = binder
            try {
                binder.linkToDeath(died, 0)
                linked = true
            } catch (_: android.os.RemoteException) {
                throw IsolatedInspectionException(ArchiveInspectionStatus.INTERRUPTED)
            }

            withWipedPasswordChars(password) { bytes ->
                if (!operation.acceptsPasswordBytes(bytes.size)) {
                    throw IsolatedInspectionException(ArchiveInspectionStatus.LIMIT)
                }
                try {
                    worker.inspect(archive, nameHint, bytes, operation.kind.code, operation.argument, operation.maxBytes, callback)
                } catch (_: android.os.RemoteException) {
                    throw IsolatedInspectionException(ArchiveInspectionStatus.INTERRUPTED)
                }
            }
            val snapshot = exchange.awaitReply()
            val request = currentCoroutineContext()
            fun checkRequest() {
                request.ensureActive()
                if (SystemClock.elapsedRealtime() >= deadline) throw IsolatedInspectionException(ArchiveInspectionStatus.TIMEOUT)
            }
            // The parser only receives the private immutable snapshot.
            val listing = decode(snapshot, ::checkRequest)
            checkRequest()
            completed = true
            return listing
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (typed: IsolatedInspectionException) {
            throw typed
        } catch (_: Exception) {
            throw IsolatedInspectionException()
        } finally {
            exchange.close()
            if (!completed) runCatching { endpoint?.cancel() }
            if (linked) runCatching { remote?.unlinkToDeath(died, 0) }
            if (bindingAttempted) runCatching { context.unbindService(connection) }
        }
    }
}
