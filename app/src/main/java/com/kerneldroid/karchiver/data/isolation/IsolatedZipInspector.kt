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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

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
     * read-only descriptor. The caller retains ownership of [pfd] and keeps
     * it open until the operation returns. Native positional reads preserve its
     * cursor, but the source is not an immutable snapshot of file contents.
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
        val ownership = ArchiveInspectionSnapshot()
        try {
            val result = withTimeoutOrNull(ArchiveInspectionPolicy.TIMEOUT_MS) {
                queue.withRequest { turn ->
                    withContext(Dispatchers.IO) {
                        checkDeadline(deadline)
                        ParcelFileDescriptor.dup(pfd.fileDescriptor).use { source ->
                            val before = ZipInspectionDescriptor.readOnlyRegular(source)
                                ?: throw IsolatedInspectionException(ArchiveInspectionStatus.INVALID)
                            val snapshot = requestSnapshot(
                                context, source, nameHint, password, operation, deadline, turn, ownership
                            )
                            // The remote retirement request and unbind precede local parsing.
                            // No worker is needed to validate the private snapshot.
                            val request = currentCoroutineContext()
                            fun checkRequest() {
                                request.ensureActive()
                                if (SystemClock.elapsedRealtime() >= deadline) {
                                    throw IsolatedInspectionException(ArchiveInspectionStatus.TIMEOUT)
                                }
                            }
                            checkRequest()
                            val listing = try {
                                decode(snapshot, ::checkRequest)
                            } finally {
                                // Clear copied reports on IO before the queue advances; a raw
                                // entry stays leased through source validation and dispatch.
                                if (operation.kind != ArchiveInspectionOperation.Kind.READ_ENTRY) ownership.close()
                            }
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
            return ownership.releaseResult(result)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (typed: IsolatedInspectionException) {
            throw typed
        } catch (_: Exception) {
            throw IsolatedInspectionException()
        } finally {
            ownership.close()
        }
    }

    private suspend fun checkDeadline(deadline: Long) {
        currentCoroutineContext().ensureActive()
        if (SystemClock.elapsedRealtime() >= deadline) throw IsolatedInspectionException(ArchiveInspectionStatus.TIMEOUT)
    }

    /**
     * Keep the death recipient strongly reachable after unbind until the next admission
     * observes kernel-reported Binder death. Detach the exchange at request exit so
     * the fence retains neither the response bytes nor any archive authority.
     */
    private class WorkerDeath(binder: IBinder, interrupted: () -> Unit) : IBinder.DeathRecipient {
        private val endpoint = AtomicReference<IBinder?>(binder)
        private val notify = AtomicReference<(() -> Unit)?>(interrupted)
        private val dead = CompletableDeferred<Unit>()

        override fun binderDied() {
            endpoint.set(null)
            dead.complete(Unit)
            notify.getAndSet(null)?.invoke()
        }

        fun detachRequest() { notify.set(null) }

        suspend fun awaitDeath() {
            if (endpoint.get()?.isBinderAlive == true) dead.await()
        }
    }

    @TargetApi(29)
    private suspend fun requestSnapshot(
        context: Context,
        archive: ParcelFileDescriptor,
        nameHint: String,
        password: CharArray?,
        operation: ArchiveInspectionOperation,
        deadline: Long,
        turn: ArchiveInspectionQueue.Turn,
        ownership: ArchiveInspectionSnapshot
    ): ByteArray {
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
                var claimed = false
                var copying: ByteArray? = null
                try {
                    claimed = exchange.claimReply()
                    if (!claimed) return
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
                    // retained by the response channel. Do not parse live worker memory.
                    check(memory.setProtect(OsConstants.PROT_READ))
                    val mapped = memory.map(OsConstants.PROT_READ, 0, result)
                    val snapshot = try {
                        ByteArray(result).also {
                            copying = it
                            mapped.get(it)
                        }
                    } finally {
                        SharedMemory.unmap(mapped)
                    }
                    copying = null
                    exchange.reply(snapshot)
                } catch (typed: IsolatedInspectionException) {
                    exchange.replyFailed(typed)
                } catch (_: OutOfMemoryError) {
                    exchange.replyFailed(IsolatedInspectionException(ArchiveInspectionStatus.LIMIT))
                } catch (_: Exception) {
                    exchange.replyFailed(IsolatedInspectionException())
                } finally {
                    try {
                        copying?.fill(0)
                        runCatching { memory?.close() }
                    } finally {
                        if (claimed) exchange.copyFence.finishCopy()
                    }
                }
            }
        }

        var bindingAttempted = false
        var endpoint: IIsolatedZipInspection? = null
        var death: WorkerDeath? = null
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
            val observer = WorkerDeath(binder, exchange::interrupted)
            death = observer
            try {
                binder.linkToDeath(observer, 0)
                // Retain only the resource-free drain, not the exchange or callback.
                val copyFence = exchange.copyFence
                turn.track {
                    observer.awaitDeath()
                    copyFence.awaitDrain()
                }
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
            return ownership.own(exchange.awaitReply())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (typed: IsolatedInspectionException) {
            throw typed
        } catch (_: Exception) {
            throw IsolatedInspectionException()
        } finally {
            death?.detachRequest()
            exchange.close()
            // The one-way cancel asks even a successful one-shot worker to retire.
            // Neither this send nor unbinding substitutes for a death observation.
            runCatching { endpoint?.cancel() }
            if (bindingAttempted) runCatching { context.unbindService(connection) }
        }
    }
}
