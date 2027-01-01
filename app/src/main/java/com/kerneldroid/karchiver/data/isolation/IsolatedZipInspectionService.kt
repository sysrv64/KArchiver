package com.kerneldroid.karchiver.data.isolation

import android.annotation.TargetApi
import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SharedMemory
import android.os.SystemClock
import android.system.OsConstants
import com.kerneldroid.karchiver.data.RustBridge
import com.kerneldroid.karchiver.data.search.SiftBridge
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** One short-lived private worker with an isolated UID; no path-based parser API. */
class IsolatedZipInspectionService : Service() {
    private val lifetime = ArchiveWorkerLifetime()
    // A stalled main looper must not extend native parser lifetime.
    private val watchdog = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "archive-inspection-deadline").apply { isDaemon = true }
    }

    private fun isolated(): Boolean = Build.VERSION.SDK_INT >= 29 && Process.isIsolated()

    private fun ownerCalling(): Boolean = isolated() && Binder.getCallingUid() == applicationInfo.uid

    private fun retireWorker() {
        lifetime.retire()
        if (isolated()) Process.killProcess(Process.myPid())
    }

    private val clientDied = IBinder.DeathRecipient { retireWorker() }

    private fun now(): Long = SystemClock.elapsedRealtime()

    @TargetApi(29)
    private val endpoint = object : IIsolatedZipInspection.Stub() {
        override fun inspect(
            archive: ParcelFileDescriptor?,
            nameHint: String?,
            password: ByteArray?,
            operation: Int,
            argument: String?,
            maxBytes: Long,
            callback: IArchiveInspectionCallback?
        ) {
            if (!ownerCalling()) {
                runCatching { archive?.close() }
                password?.fill(0)
                return
            }
            // Consume the one-shot admission before validating the request. A
            // rejected request cannot reset the worker or replace its callback.
            if (!lifetime.admit(now())) {
                runCatching { archive?.close() }
                password?.fill(0)
                return
            }
            if (archive == null || nameHint == null || password == null || callback == null ||
                !ArchiveInspectionPolicy.acceptsNameHint(nameHint) ||
                password.size > ArchiveInspectionPolicy.MAX_PASSWORD_BYTES
            ) {
                runCatching { archive?.close() }
                password?.fill(0)
                if (callback != null) reply(callback, ArchiveInspectionStatus.INVALID.code)
                else retireWorker()
                return
            }

            val request = try {
                ArchiveInspectionOperation.fromRequest(operation, argument, maxBytes).also {
                    if (!it.acceptsPasswordBytes(password.size)) {
                        throw IsolatedInspectionException(ArchiveInspectionStatus.INVALID)
                    }
                }
            } catch (failure: IsolatedInspectionException) {
                runCatching { archive.close() }
                password.fill(0)
                reply(callback, failure.status.code)
                return
            } catch (_: OutOfMemoryError) {
                runCatching { archive.close() }
                password.fill(0)
                reply(callback, ArchiveInspectionStatus.LIMIT.code)
                return
            }
            // The callback belongs to the initiating client. Losing its
            // process must retire the worker even if unbind is delayed.
            try {
                callback.asBinder().linkToDeath(clientDied, 0)
            } catch (_: Exception) {
                runCatching { archive.close() }
                password.fill(0)
                retireWorker()
                return
            }
            try {
                Thread({
                    try {
                        archive.use {
                            if (lifetime.canRun(now())) {
                                runInspection(it, nameHint, password, request, callback)
                            } else retireWorker()
                        }
                    } catch (_: Exception) {
                        sendFailure(callback)
                    } catch (_: LinkageError) {
                        sendFailure(callback)
                    } catch (_: OutOfMemoryError) {
                        reply(callback, ArchiveInspectionStatus.LIMIT.code)
                    } catch (_: VirtualMachineError) {
                        retireWorker()
                    } finally {
                        password.fill(0)
                    }
                }, "isolated-archive-inspection").start()
            } catch (_: Exception) {
                runCatching { archive.close() }
                password.fill(0)
                sendFailure(callback)
            } catch (_: OutOfMemoryError) {
                runCatching { archive.close() }
                password.fill(0)
                reply(callback, ArchiveInspectionStatus.LIMIT.code)
            }
        }

        override fun cancel() {
            if (ownerCalling()) retireWorker()
        }
    }

    @TargetApi(29)
    private fun runInspection(
        archive: ParcelFileDescriptor,
        nameHint: String,
        password: ByteArray,
        operation: ArchiveInspectionOperation,
        callback: IArchiveInspectionCallback
    ) {
        val before = ZipInspectionDescriptor.readOnlyRegular(archive)
        if (before == null) {
            password.fill(0)
            reply(callback, ArchiveInspectionStatus.INVALID.code)
            return
        }
        if (!RustBridge.isLoaded()) {
            password.fill(0)
            sendFailure(callback)
            return
        }
        // Shared memory is allocated once; the native serializer writes directly
        // to it. Untouched pages need not become resident. No JSON/JNI String
        // or duplicate full-result byte array is created in the worker.
        SharedMemory.create("archive-inspection", operation.mappingCapacity).use { memory ->
            check(memory.setProtect(OsConstants.PROT_READ or OsConstants.PROT_WRITE))
            val mapping = memory.mapReadWrite()
            val result = try {
                when (operation.kind) {
                    ArchiveInspectionOperation.Kind.CATALOG ->
                        RustBridge.inspectArchiveFd(archive.fd, nameHint, password, mapping)
                    ArchiveInspectionOperation.Kind.SIFT ->
                        SiftBridge.siftScanIsolated(archive.fd, nameHint, operation.siftRequest, mapping)
                    else -> RustBridge.inspectArchiveOperationFd(
                        archive.fd, nameHint, password, operation.kind.code,
                        operation.entryName, operation.nativeResultLimit, mapping
                    )
                }
            } finally {
                password.fill(0)
                SharedMemory.unmap(mapping)
            }
            val after = ZipInspectionDescriptor.readOnlyRegular(archive)
            if (after == null || !ZipInspectionDescriptor.unchanged(before, after)) {
                reply(callback, ArchiveInspectionStatus.INVALID.code)
            } else if (result == 0 && operation.acceptsLength(result)) {
                reply(callback, 0)
            } else if (result > 0 && operation.acceptsLength(result)) {
                // Drop the writable mapping BEFORE reducing protection. Android
                // does not revoke rights on mappings already created.
                check(memory.setProtect(OsConstants.PROT_READ))
                reply(callback, result, memory)
            } else {
                reply(
                    callback,
                    ArchiveInspectionStatus.fromCode(result)?.code ?: ArchiveInspectionStatus.FAILED.code
                )
            }
        }
    }

    @TargetApi(29)
    private fun reply(callback: IArchiveInspectionCallback, result: Int, memory: SharedMemory? = null) {
        // Exactly one terminal reply, including failure. IPC exceptions cannot
        // cause a second response or extend the parser's lifetime.
        if (!lifetime.claimResponse(now())) return
        try {
            callback.onResult(result, memory)
        } catch (_: Exception) {
            retireWorker()
        }
    }

    @TargetApi(29)
    private fun sendFailure(callback: IArchiveInspectionCallback) {
        reply(callback, ArchiveInspectionStatus.FAILED.code)
    }

    override fun onBind(intent: Intent?): IBinder? {
        if (!isolated()) return null
        // Bound even when the client disappears before sending the first request.
        // Do not extend lifetime for new bindings, requests or accepted callbacks.
        if (lifetime.bind(now())) {
            try {
                watchdog.schedule({ retireWorker() }, ArchiveInspectionPolicy.TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (_: RuntimeException) {
                retireWorker()
                return null
            }
        }
        return endpoint
    }

    override fun onDestroy() {
        super.onDestroy()
        watchdog.shutdownNow()
        // Native parsing need not observe coroutine cancellation. Kill only the
        // isolated worker, never the application's main process.
        if (isolated()) retireWorker()
    }
}
