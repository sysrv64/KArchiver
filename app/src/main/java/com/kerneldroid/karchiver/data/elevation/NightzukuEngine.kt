package com.kerneldroid.karchiver.data.elevation

import com.kerneldroid.karchiver.data.bestEffort
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.system.Os
import android.system.OsConstants
import com.kerneldroid.karchiver.data.log.KLog
import java.io.File
import kotlinx.coroutines.CancellationException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kerneldroid.nightzuku.api.NightClient
import kerneldroid.nightzuku.api.NightProtocol
import kerneldroid.nightzuku.api.NightProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val nightzukuFs = BinderFileSystem(
    tag = "karchiver-nightzuku-fs-v1",
    suffix = "nightzuku-fs",
    authorize = { NightzukuEngine.authorizedBroker() },
    bind = { args, conn -> check(NightClient.bindUserService(args, conn) == NightProtocol.USER_SERVICE_RESULT_BOUND) },
    unbind = { args, conn -> NightClient.unbindUserService(args, conn, true) }
)

object NightzukuEngine : ElevatedFS by nightzukuFs {

    sealed interface NightzukuStatus {
        data object NotInstalled : NightzukuStatus
        data object NotRunning : NightzukuStatus
        data object PermissionRequired : NightzukuStatus
        data object UserServiceDisabled : NightzukuStatus
        data object Ready : NightzukuStatus
        data object Unavailable : NightzukuStatus
    }

    private const val TAG = "NightzukuEngine"
    private const val PERMISSION_REQUEST_CODE = 9918
    private const val ACTION_REQUEST_BINDER = "kerneldroid.nightzuku.intent.action.REQUEST_BINDER"

    private val _status = MutableStateFlow<NightzukuStatus>(NightzukuStatus.NotRunning)
    val status: StateFlow<NightzukuStatus> = _status.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val listenersRegistered = AtomicBoolean(false)

    @Volatile private var appContext: Context? = null

    fun attachContext(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        nightzukuFs.attachContext(ctx)
    }

    fun init(context: Context) {
        attachContext(context)
        ensureListenersRegistered()
        scope.launch(Dispatchers.IO) {
            refresh()
        }
    }

    private fun ensureListenersRegistered() {
        if (listenersRegistered.compareAndSet(false, true)) {
            try {
                NightClient.addBinderReceivedListenerSticky(
                    NightClient.OnBinderReceivedListener { scope.launch { refresh() } }
                )
                NightClient.addBinderDeadListener(
                    NightClient.OnBinderDeadListener {
                        scope.launch {
                            nightzukuFs.dropDeadBroker()
                            _status.value = probeStatus()
                        }
                    }
                )
                NightClient.addPermissionResultListener(
                    NightClient.OnPermissionResultListener { requestCode, _, _ ->
                        if (requestCode == PERMISSION_REQUEST_CODE) scope.launch { refresh() }
                    }
                )
                NightClient.addDiagnosticsListener(
                    NightClient.OnDiagnosticsListener {
                        scope.launch { _status.value = probeStatus() }
                    }
                )
            } catch (_: Throwable) {
                listenersRegistered.set(false)
                KLog.e(TAG, "listener registration failed")
                _status.value = NightzukuStatus.Unavailable
            }
        }
    }

    /**
     * Checks whether Nightzuku (standard OR stealth build with randomized package name)
     * is present on the device. Never gate [NightClient.pingBinder] behind this check.
     */
    fun isInstalled(context: Context): Boolean {
        if (runCatching { NightClient.pingBinder() }.getOrDefault(false)) return true
        val pm = context.packageManager
        val managerAuthority = NightProvider.MANAGER_APPLICATION_ID + NightProtocol.PROVIDER_SUFFIX
        if (runCatching { pm.resolveContentProvider(managerAuthority, 0) != null }.getOrDefault(false)) {
            return true
        }
        val requestIntent = Intent(ACTION_REQUEST_BINDER)
        if (runCatching { pm.queryBroadcastReceivers(requestIntent, 0).isNotEmpty() }.getOrDefault(false)) {
            return true
        }
        if (runCatching { pm.queryIntentActivities(requestIntent, 0).isNotEmpty() }.getOrDefault(false)) {
            return true
        }
        return runCatching {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(NightProvider.MANAGER_APPLICATION_ID, 0)
            true
        }.getOrDefault(false)
    }

    suspend fun refresh() {
        ensureListenersRegistered()
        _status.value = withContext(Dispatchers.IO) {
            appContext?.let { ctx ->
                if (!NightClient.pingBinder()) {
                    bestEffort { NightClient.connectFast(ctx) }
                }
            }
            probeStatus()
        }
    }

    fun requestPermission(activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed) return
        ensureListenersRegistered()
        scope.launch(Dispatchers.IO) {
            try {
                appContext?.let {
                    if (!NightClient.pingBinder()) bestEffort { NightClient.connectFast(it) }
                }
                if (!NightClient.pingBinder()) {
                    _status.value = probeStatus()
                    return@launch
                }
                if (NightClient.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                    _status.value = probeStatus()
                    return@launch
                }
                _status.value = NightzukuStatus.PermissionRequired
                if (!activity.isFinishing && !activity.isDestroyed) {
                    NightClient.requestPermission(PERMISSION_REQUEST_CODE)
                }
            } catch (_: Throwable) {
                KLog.e(TAG, "permission request failed")
                _status.value = NightzukuStatus.Unavailable
            }
        }
    }

    fun nightzukuUid(): Int? = try {
        if (!NightClient.pingBinder()) null else NightClient.getUid().takeIf { it >= 0 }
    } catch (_: Throwable) {
        null
    }

    suspend fun exec(cmd: Array<String>, timeoutMs: Long = 15_000L): NightClient.ExecResult? =
        withContext(Dispatchers.IO) {
            if (!ensureReady() || !NightClient.hasCapability(NightProtocol.CAP_SHELL_EXEC)) return@withContext null
            runCatching { NightClient.execAsync(cmd, timeoutMs = timeoutMs) }.getOrNull()
        }

    suspend fun disconnect() = nightzukuFs.disconnect()

    internal suspend fun authorizedBroker(): Broker? {
        if (!ensureReady()) return null
        return currentBroker()
    }

    private fun currentBroker(): Broker? {
        val session = NightClient.getSession() ?: return null
        if (!session.permissionGranted || (session.serverUid != 0 && session.serverUid != 2000) ||
            session.capabilities and NightProtocol.CAP_USER_SERVICE == 0 || !session.binder.pingBinder()
        ) return null
        return Broker(session.binder, session.serverUid, session.sessionId)
    }

    private fun probeStatus(): NightzukuStatus = try {
        if (!NightClient.pingBinder()) {
            val ctx = appContext
            if (ctx != null && !isInstalled(ctx)) NightzukuStatus.NotInstalled else NightzukuStatus.NotRunning
        } else if (NightClient.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            NightzukuStatus.PermissionRequired
        } else {
            val uid = NightClient.getUid()
            when {
                uid != 0 && uid != 2000 -> NightzukuStatus.Unavailable
                !NightClient.hasCapability(NightProtocol.CAP_USER_SERVICE) -> NightzukuStatus.UserServiceDisabled
                else -> NightzukuStatus.Ready
            }
        }
    } catch (_: Throwable) {
        KLog.e(TAG, "status probe failed")
        NightzukuStatus.Unavailable
    }

    private suspend fun ensureReady(): Boolean {
        ensureListenersRegistered()
        val result = withContext(Dispatchers.IO) {
            appContext?.let { ctx ->
                if (!NightClient.pingBinder()) bestEffort { NightClient.connectFast(ctx) }
            }
            probeStatus()
        }
        _status.value = result
        return result == NightzukuStatus.Ready
    }

    override suspend fun setLastModified(path: File, millis: Long): Boolean = withContext(Dispatchers.IO) {
        if (millis < 0L) return@withContext false
        val result = nightzukuFs.call("setLastModified") { it.setLastModified(path.absolutePath, millis) }
            ?: return@withContext false
        result == 0 || execTouch(path, millis)
    }

    private suspend fun execTouch(path: File, millis: Long): Boolean {
        val absPath = path.absolutePath
        val epochSec = millis / 1000L
        val stamp = SimpleDateFormat("yyyyMMddHHmm.ss", Locale.US).format(Date(millis))
        val attempts = listOf(
            arrayOf("touch", "-m", "-d", "@$epochSec", "--", absPath),
            arrayOf("touch", "-m", "-t", stamp, "--", absPath),
            arrayOf("touch", "-d", "@$epochSec", absPath),
            arrayOf("touch", "-t", stamp, absPath)
        )
        for (cmd in attempts) {
            val res = exec(cmd, timeoutMs = 8_000L) ?: return false
            if (!res.timedOut && res.exitCode == 0) return true
        }
        return false
    }

    internal suspend fun spaceBudget(path: String): ElevatedSpaceBudget? {
        val uid = appContext?.applicationInfo?.uid ?: return null
        return nightzukuFs.spaceBudget(path, uid, "nightzuku")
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
                val actor = "nightzuku:$uid"
                if (requiredActorId != null && actor != requiredActorId) return@withContext null
                opened = nightzukuFs.call("openLowSpaceSource", expectedOwner = owner) { service ->
                    val binder = service.asBinder()
                    fun authorized() = owner.sameSessionAs(currentBroker()) &&
                        nightzukuFs.isCurrent(binder, owner) && canUseElevatedForPath(path, write = writable)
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
        } catch (e: CancellationException) {
            bestEffort { opened?.close() }
            throw e
        } catch (_: Exception) {
            bestEffort { opened?.close() }
            return null
        }
    }
}
