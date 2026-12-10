package com.kerneldroid.karchiver.data.elevation

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.DeadObjectException
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import com.kerneldroid.karchiver.data.log.KLog
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kerneldroid.nightzuku.api.NightClient
import kerneldroid.nightzuku.api.NightProtocol
import kerneldroid.nightzuku.api.NightProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku

object NightzukuEngine : ElevatedFS {

    sealed interface NightzukuStatus {
        data object NotInstalled : NightzukuStatus
        data object NotRunning : NightzukuStatus
        data object PermissionRequired : NightzukuStatus
        data object Ready : NightzukuStatus
        data object Unavailable : NightzukuStatus
    }

    private const val TAG = "NightzukuEngine"
    private const val PERMISSION_REQUEST_CODE = 9918
    private const val BIND_TIMEOUT_MS = 8_000L
    private const val PAGE_SIZE = PrivilegedFSService.PAGE_SIZE
    private const val USER_SERVICE_TAG = "karchiver-nightzuku-fs-v1"
    private const val USER_SERVICE_PROCESS_TAG = "nightzuku-fs"
    private const val ACTION_REQUEST_BINDER = "kerneldroid.nightzuku.intent.action.REQUEST_BINDER"
    private const val SUCCESS = 0

    private val _status = MutableStateFlow<NightzukuStatus>(NightzukuStatus.NotRunning)
    val status: StateFlow<NightzukuStatus> = _status.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val bindMutex = Mutex()
    private val listenersRegistered = AtomicBoolean(false)

    @Volatile private var appContext: Context? = null
    @Volatile private var cachedService: IPrivilegedFS? = null
    @Volatile private var activeArgs: Shizuku.UserServiceArgs? = null
    @Volatile private var activeConnection: ServiceConnection? = null

    fun attachContext(context: Context) {
        appContext = context.applicationContext
    }

    fun init(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        ensureListenersRegistered()
        scope.launch(Dispatchers.IO) {
            runCatching { NightClient.connectFast(ctx) }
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
                            disconnect()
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
                    runCatching { NightClient.connectFast(ctx) }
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
                    if (!NightClient.pingBinder()) runCatching { NightClient.connectFast(it) }
                }
                if (!NightClient.pingBinder()) {
                    _status.value = probeStatus()
                    return@launch
                }
                if (NightClient.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                    _status.value = NightzukuStatus.Ready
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
            if (!ensureReady()) return@withContext null
            runCatching { NightClient.execAsync(cmd, timeoutMs = timeoutMs) }.getOrNull()
        }

    suspend fun disconnect() {
        bindMutex.withLock {
            cachedService = null
            unbindActiveLocked()
        }
    }

    private fun probeStatus(): NightzukuStatus = try {
        if (!NightClient.pingBinder()) {
            val ctx = appContext
            if (ctx != null && !isInstalled(ctx)) NightzukuStatus.NotInstalled else NightzukuStatus.NotRunning
        } else if (NightClient.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            NightzukuStatus.PermissionRequired
        } else {
            val uid = NightClient.getUid()
            if (uid == 0 || uid == 2000) NightzukuStatus.Ready else NightzukuStatus.Unavailable
        }
    } catch (_: Throwable) {
        KLog.e(TAG, "status probe failed")
        NightzukuStatus.Unavailable
    }

    private suspend fun ensureReady(): Boolean {
        ensureListenersRegistered()
        val result = withContext(Dispatchers.IO) {
            appContext?.let { ctx ->
                if (!NightClient.pingBinder()) runCatching { NightClient.connectFast(ctx) }
            }
            probeStatus()
        }
        _status.value = result
        return result == NightzukuStatus.Ready
    }

    private suspend fun <T> withServiceRetry(opName: String, block: (IPrivilegedFS) -> T): T? {
        if (!ensureReady()) return null
        repeat(2) { attempt ->
            val service = boundService() ?: return null
            try {
                return block(service)
            } catch (_: DeadObjectException) {
                KLog.w(TAG, "$opName dead binder (attempt ${attempt + 1}), rebinding")
                disconnect()
            } catch (e: RemoteException) {
                KLog.e(TAG, "$opName remote failure: ${e.message}")
                disconnect()
            } catch (e: Throwable) {
                KLog.e(TAG, "$opName failed: ${e.message}")
                return null
            }
        }
        return null
    }

    override suspend fun listFiles(dir: File): List<File>? = listDetailed(dir)?.map { it.file }

    override suspend fun listDetailed(dir: File): List<ElevatedEntry>? = withContext(Dispatchers.IO) {
        val raw = withServiceRetry("listDetailed") { service ->
            val collected = ArrayList<String>()
            var offset = 0
            while (true) {
                val page = service.listDirPaged(dir.absolutePath, offset, PAGE_SIZE) ?: return@withServiceRetry null
                if (page.isEmpty()) break
                collected.addAll(page)
                if (page.size < PAGE_SIZE) break
                offset += page.size
            }
            collected
        } ?: return@withContext null
        raw.mapNotNull { decodeEntry(dir, it) }
    }

    override suspend fun deleteRecursively(targets: List<File>): Boolean = withContext(Dispatchers.IO) {
        targets.isEmpty() || withServiceRetry("deleteRecursively") { it.deleteAll(targets.map(File::getAbsolutePath)) == SUCCESS } == true
    }

    override suspend fun mkdirs(dir: File): Boolean = withContext(Dispatchers.IO) {
        withServiceRetry("mkdirs") { it.makeDirs(dir.absolutePath) == SUCCESS } == true
    }

    override suspend fun chmod(path: File, mode: Int): Boolean = withContext(Dispatchers.IO) {
        mode >= 0 && withServiceRetry("chmod") { it.setMode(path.absolutePath, mode) == SUCCESS } == true
    }

    override suspend fun rename(src: File, dst: File): Boolean = withContext(Dispatchers.IO) {
        withServiceRetry("rename") { it.renamePath(src.absolutePath, dst.absolutePath) == SUCCESS } == true
    }

    override suspend fun replaceFile(src: File, dst: File): Boolean = withContext(Dispatchers.IO) {
        withServiceRetry("replaceFile") { it.replacePath(src.absolutePath, dst.absolutePath) == SUCCESS } == true
    }

    override suspend fun copyInto(src: File, dst: File): Boolean = withContext(Dispatchers.IO) {
        copyWithFdFallback(src, dst) { s, d ->
            withServiceRetry("copyInto") { it.copyPath(s.absolutePath, d.absolutePath) == SUCCESS } == true
        }
    }

    override suspend fun setLastModified(path: File, millis: Long): Boolean = withContext(Dispatchers.IO) {
        if (millis < 0L) return@withContext false
        if (withServiceRetry("setLastModified") { it.setLastModified(path.absolutePath, millis) == SUCCESS } == true) {
            return@withContext true
        }
        execTouch(path, millis)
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

    override suspend fun openReadFd(path: String): ParcelFileDescriptor? = withContext(Dispatchers.IO) {
        withServiceRetry("openReadFd") { validateFd(it.openFile(path, 0)) }
    }

    override suspend fun openWriteFd(path: String): ParcelFileDescriptor? = withContext(Dispatchers.IO) {
        withServiceRetry("openWriteFd") { validateFd(it.openFile(path, PrivilegedFSService.OPEN_MODE_WRITE_TRUNCATE)) }
    }

    override suspend fun openCreateExclusiveFd(path: String): ParcelFileDescriptor? = withContext(Dispatchers.IO) {
        withServiceRetry("openCreateExclusiveFd") {
            validateFd(it.openFile(path, PrivilegedFSService.OPEN_MODE_CREATE_EXCLUSIVE))
        }
    }

    private fun validateFd(pfd: ParcelFileDescriptor?): ParcelFileDescriptor? {
        if (pfd == null) return null
        if (pfd.fd <= 0) {
            runCatching { pfd.close() }
            return null
        }
        return pfd
    }

    private suspend fun boundService(): IPrivilegedFS? {
        cachedService?.takeIf { it.asBinder().isBinderAlive }?.let { return it }
        val context = appContext ?: return null
        return bindMutex.withLock {
            cachedService?.takeIf { it.asBinder().isBinderAlive }?.let { return@withLock it }
            cachedService = null
            unbindActiveLocked()
            bindLocked(context)
        }
    }

    private suspend fun bindLocked(context: Context): IPrivilegedFS? = withContext(Dispatchers.IO) {
        if (probeStatus() != NightzukuStatus.Ready) return@withContext null
        val ready = CompletableDeferred<IPrivilegedFS>()
        val args = Shizuku.UserServiceArgs(ComponentName(context, PrivilegedFSService::class.java))
            .daemon(false)
            .tag(USER_SERVICE_TAG)
            .version(PrivilegedFSService.VERSION)
            .processNameSuffix(USER_SERVICE_PROCESS_TAG)
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                if (binder != null && binder.isBinderAlive) {
                    val iface = IPrivilegedFS.Stub.asInterface(binder)
                    cachedService = iface
                    ready.complete(iface)
                } else {
                    ready.completeExceptionally(IllegalStateException("Nightzuku service binder missing"))
                }
            }
            override fun onServiceDisconnected(name: ComponentName?) {
                cachedService = null
                scope.launch { refresh() }
            }
            override fun onBindingDied(name: ComponentName?) {
                cachedService = null
                scope.launch { disconnect(); refresh() }
            }
            override fun onNullBinding(name: ComponentName?) {
                cachedService = null
                ready.completeExceptionally(IllegalStateException("Nightzuku service null binding"))
            }
        }
        activeArgs = args
        activeConnection = conn
        try {
            NightClient.bindUserService(args, conn)
        } catch (_: Throwable) {
            KLog.e(TAG, "user service bind failed")
            activeArgs = null
            activeConnection = null
            _status.value = NightzukuStatus.Unavailable
            return@withContext null
        }
        val bound = withTimeoutOrNull(BIND_TIMEOUT_MS) { runCatching { ready.await() }.getOrNull() }
        if (bound == null) {
            unbindActiveLocked()
            cachedService = null
            _status.value = probeStatus()
            return@withContext null
        }
        cachedService = bound
        _status.value = NightzukuStatus.Ready
        bound
    }

    private fun unbindActiveLocked() {
        val args = activeArgs
        val conn = activeConnection
        activeArgs = null
        activeConnection = null
        if (args != null && conn != null) {
            runCatching { NightClient.unbindUserService(args, conn, true) }
        }
    }

    private fun decodeEntry(dir: File, encoded: String): ElevatedEntry? {
        val parts = encoded.split('\u0000')
        if (parts.size < 5) return null
        val name = parts[0]
        if (name.isEmpty() || name.contains('/')) return null
        return ElevatedEntry(
            file = File(dir, name),
            isDirectory = parts[1] == "1",
            size = parts[2].toLongOrNull() ?: 0L,
            modified = parts[3].toLongOrNull() ?: 0L,
            mode = parts[4].toIntOrNull() ?: 0
        )
    }
}
