package com.kerneldroid.karchiver.data.isolation

import com.kerneldroid.karchiver.data.bestEffort
import androidx.annotation.ChecksSdkIntAtLeast
import androidx.annotation.RequiresApi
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
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** One short-lived private worker with an isolated UID; no path-based parser API. */
class IsolatedZipInspectionService : Service() {
    private lateinit var lifetime: ArchiveWorkerLifetime
    private var transactionBinding = false
    // A stalled main looper must not extend native parser lifetime.
    private val watchdog = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "archive-inspection-deadline").apply { isDaemon = true }
    }

    @ChecksSdkIntAtLeast(api = 29)
    private fun isolated(): Boolean = Build.VERSION.SDK_INT >= 29 && Process.isIsolated()

    private fun ownerCalling(): Boolean = isolated() && Binder.getCallingUid() == applicationInfo.uid

    private fun retireWorker() {
        if (::lifetime.isInitialized) lifetime.retire()
        if (isolated()) Process.killProcess(Process.myPid())
    }

    private val clientDied = IBinder.DeathRecipient { retireWorker() }

    private fun now(): Long = SystemClock.elapsedRealtime()

    @RequiresApi(29)
    private val endpoint = object : IIsolatedZipInspection.Stub() {
        override fun inspect(
            inputs: Array<out ParcelFileDescriptor?>?,
            scratch: ParcelFileDescriptor?,
            nameHint: String?,
            password: ByteArray?,
            operation: Int,
            argument: String?,
            maxBytes: Long,
            callback: IArchiveInspectionCallback?
        ) {
            fun release() {
                inputs?.forEach { bestEffort { it?.close() } }
                bestEffort { scratch?.close() }
                password?.fill(0)
            }
            if (!ownerCalling() || !lifetime.admit(now())) {
                release()
                return
            }
            if (inputs == null || inputs.size !in 1..ArchiveInspectionPolicy.MAX_INPUTS ||
                inputs.any { it == null } || nameHint == null || password == null || callback == null ||
                !ArchiveInspectionPolicy.acceptsNameHint(nameHint) || password.size > ArchiveInspectionPolicy.MAX_PASSWORD_BYTES
            ) {
                release()
                if (callback != null) reply(callback, ArchiveInspectionStatus.INVALID.code) else retireWorker()
                return
            }
            try {
                val request = ArchiveInspectionOperation.fromRequest(operation, argument, maxBytes)
                if (!request.acceptsPasswordBytes(password.size) ||
                    request.transaction != (scratch != null) || request.longRunning != transactionBinding) {
                    throw IsolatedInspectionException(ArchiveInspectionStatus.INVALID)
                }
                callback.asBinder().linkToDeath(clientDied, 0)
                Thread({
                    try {
                        if (lifetime.canRun(now())) {
                            runInspection(inputs.map { checkNotNull(it) }, scratch, nameHint, password, request, callback)
                        } else retireWorker()
                    } catch (_: Exception) {
                        sendFailure(callback)
                    } catch (_: LinkageError) {
                        sendFailure(callback)
                    } catch (_: OutOfMemoryError) {
                        reply(callback, ArchiveInspectionStatus.LIMIT.code)
                    } catch (_: VirtualMachineError) {
                        retireWorker()
                    } finally {
                        release()
                    }
                }, "isolated-archive-inspection").start()
            } catch (e: IsolatedInspectionException) {
                release()
                reply(callback, e.status.code)
            } catch (_: Exception) {
                release()
                sendFailure(callback)
            } catch (_: OutOfMemoryError) {
                release()
                reply(callback, ArchiveInspectionStatus.LIMIT.code)
            }
        }

        override fun cancel() {
            if (ownerCalling()) retireWorker()
        }
    }

    @RequiresApi(29)
    private fun runInspection(
        inputs: List<ParcelFileDescriptor>,
        scratch: ParcelFileDescriptor?,
        nameHint: String,
        password: ByteArray,
        operation: ArchiveInspectionOperation,
        callback: IArchiveInspectionCallback
    ) {
        val before = inputs.map { ZipInspectionDescriptor.readOnlyRegular(it) }
        if (before.any { it == null }) {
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
                RustBridge.runArchiveWorker(
                    IntArray(inputs.size) { inputs[it].fd }, nameHint, password,
                    operation.kind.code, operation.argument, operation.nativeResultLimit, scratch?.fd ?: -1, mapping
                )
            } finally {
                password.fill(0)
                SharedMemory.unmap(mapping)
            }
            if (inputs.indices.any { i ->
                    val after = ZipInspectionDescriptor.readOnlyRegular(inputs[i])
                    after == null || !ZipInspectionDescriptor.unchanged(checkNotNull(before[i]), after)
                }) {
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

    @RequiresApi(29)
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

    @RequiresApi(29)
    private fun sendFailure(callback: IArchiveInspectionCallback) {
        reply(callback, ArchiveInspectionStatus.FAILED.code)
    }

    override fun onBind(intent: Intent?): IBinder? {
        if (!isolated()) return null
        // Bound even when the client disappears before sending the first request.
        // Do not extend lifetime for new bindings, requests or accepted callbacks.
        val transaction = intent?.action == ArchiveInspectionPolicy.TRANSACTION_ACTION
        val timeout = if (transaction) ArchiveInspectionPolicy.TRANSACTION_TIMEOUT_MS else ArchiveInspectionPolicy.TIMEOUT_MS
        if (!::lifetime.isInitialized) {
            transactionBinding = transaction
            lifetime = ArchiveWorkerLifetime(timeout)
        }
        if (lifetime.bind(now())) {
            try {
                watchdog.schedule({ retireWorker() }, timeout, TimeUnit.MILLISECONDS)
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
