package com.kerneldroid.karchiver.data.isolation

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.Process
import com.kerneldroid.karchiver.data.RustBridge
import com.kerneldroid.karchiver.data.parsePreviewJson
import java.io.BufferedOutputStream
import java.util.concurrent.atomic.AtomicBoolean

/** One short-lived private worker, with an isolated Android UID and no path-based API. */
class IsolatedZipInspectionService : Service() {
    private val used = AtomicBoolean(false)
    private val watchdog = Handler(Looper.getMainLooper())
    private val terminate = Runnable {
        if (isolated()) Process.killProcess(Process.myPid())
    }

    private fun isolated(): Boolean = Build.VERSION.SDK_INT >= 29 && Process.isIsolated()

    private fun ownerCalling(): Boolean = isolated() && Binder.getCallingUid() == applicationInfo.uid

    private val endpoint = object : IIsolatedZipInspection.Stub() {
        override fun inspect(archive: ParcelFileDescriptor?, resultPipe: ParcelFileDescriptor?) {
            if (!ownerCalling() || archive == null || resultPipe == null || !used.compareAndSet(false, true)) {
                runCatching { archive?.close() }
                runCatching { resultPipe?.close() }
                return
            }
            // The Binder transaction has transferred descriptor ownership. Do not retain
            // either descriptor on the service's main or Binder thread.
            watchdog.postDelayed(terminate, 30_000L)
            try {
                Thread({
                    try {
                        archive.use { source ->
                            resultPipe.use resultUse@ { result ->
                                try {
                                    val before = ZipInspectionDescriptor.readOnlyRegular(source.fileDescriptor)
                                        ?: return@resultUse
                                    if (!ZipInspectionDescriptor.writeOnlyPipe(result.fileDescriptor) ||
                                        !ZipInspectionDescriptor.admitted(source.fileDescriptor, before) ||
                                        !RustBridge.isLoaded()) return@resultUse
                                    val json = RustBridge.inspectSingleZipFd(source.fd)
                                    // Native result is created only in this process; the main app never
                                    // parses an unconstrained response from a worker.
                                    if (json.length > ClassicZipInspectionPolicy.MAX_RESULT_BYTES) return@resultUse
                                    val listing = parsePreviewJson(json)
                                    val after = ZipInspectionDescriptor.readOnlyRegular(source.fileDescriptor)
                                        ?: return@resultUse
                                    if (!ZipInspectionDescriptor.unchanged(before, after)) return@resultUse
                                    BufferedOutputStream(ParcelFileDescriptor.AutoCloseOutputStream(result)).use {
                                        ZipInspectionWire.write(it, Process.myUid(), listing)
                                    }
                                } catch (_: Exception) {
                                    // Closing the pipe signals an incomplete/failed request. Never
                                    // disclose parser errors, paths, or contents through IPC.
                                }
                            }
                        }
                    } finally {
                        watchdog.removeCallbacks(terminate)
                    }
                }, "isolated-zip-inspection").start()
            } catch (_: Exception) {
                watchdog.removeCallbacks(terminate)
                runCatching { archive.close() }
                runCatching { resultPipe.close() }
            }
        }

        override fun cancel() {
            if (ownerCalling()) Process.killProcess(Process.myPid())
        }
    }

    override fun onBind(intent: Intent?): IBinder? = endpoint.takeIf { isolated() }

    override fun onDestroy() {
        super.onDestroy()
        watchdog.removeCallbacks(terminate)
        // A native parser need not observe coroutine cancellation. Only this explicitly
        // isolated worker, never the application process, is terminated on unbind.
        if (isolated()) Process.killProcess(Process.myPid())
    }
}
