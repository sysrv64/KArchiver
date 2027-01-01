package com.kerneldroid.karchiver.data.elevation

import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.system.Os
import android.system.OsConstants
import com.kerneldroid.karchiver.data.bestEffort
import com.kerneldroid.karchiver.data.log.KLog
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku

private val shizukuFs = BinderFileSystem(
    tag = "karchiver-privileged-fs-v3",
    suffix = "privileged-fs",
    authorize = { ShizukuEngine.authorizedBroker() },
    bind = { args, conn -> Shizuku.bindUserService(args, conn) },
    unbind = { args, conn -> Shizuku.unbindUserService(args, conn, true) }
)

object ShizukuEngine : ElevatedFS by shizukuFs {

    sealed interface ShizukuStatus {
        data object NoBinder : ShizukuStatus
        data object PermissionRequired : ShizukuStatus
        data object Ready : ShizukuStatus
        data object Unavailable : ShizukuStatus
    }

    private const val TAG = "ShizukuEngine"
    private const val PERMISSION_REQUEST_CODE = 9917
    private const val SHELL_UID = 2000
    private const val ROOT_UID = 0

    private val _status = MutableStateFlow<ShizukuStatus>(ShizukuStatus.NoBinder)
    val status: StateFlow<ShizukuStatus> = _status.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val listenersRegistered = AtomicBoolean(false)

    @Volatile private var appContext: Context? = null

    fun attachContext(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        shizukuFs.attachContext(ctx)
    }

    fun init(context: Context) {
        attachContext(context)
        ensureListenersRegistered()
        scope.launch { refresh() }
    }

    private fun ensureListenersRegistered() {
        if (listenersRegistered.compareAndSet(false, true)) {
            try {
                Shizuku.addBinderReceivedListenerSticky(
                    Shizuku.OnBinderReceivedListener {
                        scope.launch { refresh() }
                    }
                )
                Shizuku.addBinderDeadListener(
                    Shizuku.OnBinderDeadListener {
                        scope.launch {
                            shizukuFs.dropDeadBroker()
                            _status.value = preflightStatus()
                        }
                    }
                )
                Shizuku.addRequestPermissionResultListener(
                    Shizuku.OnRequestPermissionResultListener { requestCode, _ ->
                        if (requestCode == PERMISSION_REQUEST_CODE) {
                            scope.launch { refresh() }
                        }
                    }
                )
            } catch (_: Throwable) {
                listenersRegistered.set(false)
                KLog.e(TAG, "listener registration failed")
                _status.value = ShizukuStatus.Unavailable
            }
        }
    }

    suspend fun refresh() {
        ensureListenersRegistered()
        _status.value = withContext(Dispatchers.IO) { preflightStatus() }
    }

    suspend fun preflight(): ShizukuStatus {
        val result = withContext(Dispatchers.IO) { preflightStatus() }
        _status.value = result
        return result
    }

    fun statusNow(): ShizukuStatus {
        val result = preflightStatus()
        _status.value = result
        return result
    }

    suspend fun disconnect() = shizukuFs.disconnect()

    internal suspend fun authorizedBroker(): Broker? {
        ensureListenersRegistered()
        val binder = Shizuku.getBinder() ?: return null
        if (preflight() != ShizukuStatus.Ready) return null
        val uid = Shizuku.getUid()
        if ((uid != ROOT_UID && uid != SHELL_UID) || !Shizuku.pingBinder() || Shizuku.getBinder() !== binder) {
            return null
        }
        return Broker(binder, uid)
    }

    private fun preflightStatus(): ShizukuStatus {
        return try {
            if (!Shizuku.pingBinder()) return ShizukuStatus.NoBinder
            if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                return ShizukuStatus.PermissionRequired
            }
            val uid = try {
                Shizuku.getUid()
            } catch (_: Throwable) {
                KLog.e(TAG, "preflight uid probe failed")
                return ShizukuStatus.Unavailable
            }
            if (uid != ROOT_UID && uid != SHELL_UID) {
                KLog.e(TAG, "preflight unexpected uid=$uid")
                return ShizukuStatus.Unavailable
            }
            ShizukuStatus.Ready
        } catch (_: Throwable) {
            KLog.e(TAG, "preflight failed")
            ShizukuStatus.Unavailable
        }
    }

    fun requestPermission(activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed) return
        ensureListenersRegistered()
        scope.launch(Dispatchers.IO) {
            try {
                if (!Shizuku.pingBinder()) {
                    _status.value = ShizukuStatus.NoBinder
                    return@launch
                }
                if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                    _status.value = preflightStatus()
                    return@launch
                }
                _status.value = ShizukuStatus.PermissionRequired
                if (activity.isFinishing || activity.isDestroyed) return@launch
                Shizuku.requestPermission(PERMISSION_REQUEST_CODE)
            } catch (_: Throwable) {
                KLog.e(TAG, "permission request failed")
                _status.value = ShizukuStatus.Unavailable
            }
        }
    }

    fun shouldShowRationale(): Boolean {
        return try {
            Shizuku.pingBinder() && Shizuku.shouldShowRequestPermissionRationale()
        } catch (_: Throwable) {
            false
        }
    }

    fun shizukuUid(): Int? {
        return try {
            if (!Shizuku.pingBinder()) null else Shizuku.getUid()
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Uses only the already-authorized Shizuku server. A returned session stays
     * bound to the original Binder and UID; a lost broker is never swapped in
     * behind a caller that's holding or resuming a write transaction.
     */
    internal suspend fun spaceBudget(path: String): ElevatedSpaceBudget? {
        val uid = appContext?.applicationInfo?.uid ?: return null
        return shizukuFs.spaceBudget(path, uid, "shizuku")
    }

    internal suspend fun openLowSpaceSource(
        file: File,
        writable: Boolean,
        requiredActorId: String? = null
    ): PrivilegedLowSpaceSource? {
        var opened: PrivilegedLowSpaceSource? = null
        try {
            return withContext(Dispatchers.IO) {
                val ownerUid = appContext?.applicationInfo?.uid ?: return@withContext null
                val path = file.absolutePath
                if (lowSpaceSourceComponents(path, ownerUid) == null ||
                    !canUseElevatedForPath(path, write = writable)
                ) return@withContext null
                val owner = authorizedBroker() ?: return@withContext null
                val uid = owner.uid
                val actor = "shizuku:$uid"
                if (requiredActorId != null && actor != requiredActorId) return@withContext null
                opened = shizukuFs.call("openLowSpaceSource", expectedOwner = owner) { service ->
                    val binder = service.asBinder()
                    fun authorized() = shizukuFs.isCurrent(binder, owner) &&
                        Shizuku.getBinder() === owner.binder && Shizuku.pingBinder() &&
                        Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED &&
                        Shizuku.getUid() == uid && canUseElevatedForPath(path, write = writable)
                    if (!authorized()) return@call null
                    val descriptor = validateFd(service.openLowSpaceSource(path, uid, writable))
                        ?: return@call null
                    var taken = false
                    try {
                        val st = Os.fstat(descriptor.fileDescriptor)
                        if (!OsConstants.S_ISREG(st.st_mode) || st.st_nlink != 1L || !authorized()) return@call null
                        val session = PrivilegedLowSpaceSource(
                            archive = File(path), descriptor = descriptor, actorId = actor,
                            device = st.st_dev, inode = st.st_ino, writable = writable, serviceSession = owner to binder
                        ) {
                            runCatching {
                                if (!authorized()) return@runCatching false
                                val named = service.openLowSpaceSource(path, uid, false)
                                    ?: return@runCatching false
                                named.use {
                                    val current = Os.fstat(it.fileDescriptor)
                                    OsConstants.S_ISREG(current.st_mode) && current.st_nlink == 1L &&
                                        current.st_dev == st.st_dev && current.st_ino == st.st_ino && authorized()
                                }
                            }.getOrDefault(false)
                        }
                        taken = true
                        session
                    } finally {
                        if (!taken) bestEffort { descriptor.close() }
                    }
                }
                opened
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            bestEffort { opened?.close() }
            throw e
        } catch (_: Exception) {
            bestEffort { opened?.close() }
            return null
        }
    }
}
