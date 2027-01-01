package com.kerneldroid.karchiver.data.isolation

import android.annotation.TargetApi
import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SharedMemory
import android.system.OsConstants
import com.kerneldroid.karchiver.data.RustBridge
import com.kerneldroid.karchiver.data.search.SiftBridge
import java.util.concurrent.atomic.AtomicBoolean

/** One short-lived private worker with an isolated UID; no path-based parser API. */
class IsolatedZipInspectionService : Service() {
    private val used = AtomicBoolean(false)
    private val watchdog = Handler(Looper.getMainLooper())
    private val terminate = Runnable {
        if (isolated()) Process.killProcess(Process.myPid())
    }

    private fun isolated(): Boolean = Build.VERSION.SDK_INT >= 29 && Process.isIsolated()

    private fun ownerCalling(): Boolean = isolated() && Binder.getCallingUid() == applicationInfo.uid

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
            if (archive == null || nameHint == null || password == null || callback == null ||
                !ArchiveInspectionPolicy.acceptsNameHint(nameHint) ||
                password.size > ArchiveInspectionPolicy.MAX_PASSWORD_BYTES ||
                !used.compareAndSet(false, true)
            ) {
                runCatching { archive?.close() }
                password?.fill(0)
                runCatching { callback?.onResult(ArchiveInspectionStatus.INVALID.code, null) }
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
                runCatching { callback.onResult(failure.status.code, null) }
                return
            }
            try {
                Thread({
                    try {
                        archive.use { runInspection(it, nameHint, password, request, callback) }
                    } catch (_: Exception) {
                        sendFailure(callback)
                    } catch (_: LinkageError) {
                        sendFailure(callback)
                    } catch (_: VirtualMachineError) {
                        sendFailure(callback)
                    } finally {
                        password.fill(0)
                    }
                }, "isolated-archive-inspection").start()
            } catch (_: Exception) {
                runCatching { archive.close() }
                password.fill(0)
                sendFailure(callback)
            }
        }

        override fun cancel() {
            if (ownerCalling()) Process.killProcess(Process.myPid())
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
            callback.onResult(ArchiveInspectionStatus.INVALID.code, null)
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
                callback.onResult(ArchiveInspectionStatus.INVALID.code, null)
            } else if (result == 0 && operation.acceptsLength(result)) {
                callback.onResult(0, null)
            } else if (result > 0 && operation.acceptsLength(result)) {
                // Drop the writable mapping BEFORE reducing protection. Android
                // does not revoke rights on mappings already created.
                check(memory.setProtect(OsConstants.PROT_READ))
                callback.onResult(result, memory)
            } else {
                callback.onResult(
                    ArchiveInspectionStatus.fromCode(result)?.code ?: ArchiveInspectionStatus.FAILED.code,
                    null
                )
            }
        }
    }

    @TargetApi(29)
    private fun sendFailure(callback: IArchiveInspectionCallback) {
        runCatching { callback.onResult(ArchiveInspectionStatus.FAILED.code, null) }
    }

    override fun onBind(intent: Intent?): IBinder? {
        if (!isolated()) return null
        // Bound even when the client disappears before sending the first request.
        // Do not extend lifetime for new requests or an accepted callback.
        watchdog.postDelayed(terminate, ArchiveInspectionPolicy.TIMEOUT_MS)
        return endpoint
    }

    override fun onDestroy() {
        super.onDestroy()
        watchdog.removeCallbacks(terminate)
        // Native parsing need not observe coroutine cancellation. Kill only the
        // isolated worker, never the application's main process.
        if (isolated()) Process.killProcess(Process.myPid())
    }
}
