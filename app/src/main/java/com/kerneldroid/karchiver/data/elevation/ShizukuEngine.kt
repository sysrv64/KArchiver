package com.kerneldroid.karchiver.data.elevation

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.DeadObjectException
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.system.Os
import android.system.OsConstants
import com.kerneldroid.karchiver.data.log.KLog
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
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

object ShizukuEngine : ElevatedFS {

    sealed interface ShizukuStatus {
        data object NoBinder : ShizukuStatus
        data object PermissionRequired : ShizukuStatus
        data object Ready : ShizukuStatus
        data object Unavailable : ShizukuStatus
    }

    private const val TAG = "ShizukuEngine"
    private const val PERMISSION_REQUEST_CODE = 9917
    private const val BIND_TIMEOUT_MS = 8_000L
    private const val PAGE_SIZE = PrivilegedFSService.PAGE_SIZE
    private const val USER_SERVICE_TAG = "karchiver-privileged-fs-v3"
    private const val USER_SERVICE_PROCESS_TAG = "privileged-fs"
    private const val SUCCESS = 0
    private const val SHELL_UID = 2000
    private const val ROOT_UID = 0

    private val _status = MutableStateFlow<ShizukuStatus>(ShizukuStatus.NoBinder)
    val status: StateFlow<ShizukuStatus> = _status.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val bindMutex = Mutex()
    private val listenersRegistered = AtomicBoolean(false)

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var cachedService: IPrivilegedFS? = null

    @Volatile
    private var activeArgs: Shizuku.UserServiceArgs? = null

    @Volatile
    private var activeConnection: ServiceConnection? = null

    fun attachContext(context: Context) {
        appContext = context.applicationContext
    }

    fun init(context: Context) {
        appContext = context.applicationContext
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
                            bindMutex.withLock {
                                cachedService = null
                                unbindActiveLocked()
                            }
                            _status.value = ShizukuStatus.NoBinder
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
        _status.value = withContext(Dispatchers.IO) { probeStatus() }
    }

    suspend fun preflight(): ShizukuStatus {
        val result = withContext(Dispatchers.IO) { preflightStatus() }
        _status.value = result
        return result
    }

    fun statusNow(): ShizukuStatus {
        val result = probeStatus()
        _status.value = result
        return result
    }

    suspend fun disconnect() {
        bindMutex.withLock {
            cachedService = null
            unbindActiveLocked()
        }
    }

    private fun probeStatus(): ShizukuStatus {
        return try {
            if (!Shizuku.pingBinder()) return ShizukuStatus.NoBinder
            if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                return ShizukuStatus.PermissionRequired
            }
            ShizukuStatus.Ready
        } catch (_: Throwable) {
            KLog.e(TAG, "status probe failed")
            ShizukuStatus.Unavailable
        }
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

    private suspend fun ensureReady(): Boolean {
        ensureListenersRegistered()
        val result = withContext(Dispatchers.IO) { preflightStatus() }
        _status.value = result
        return result == ShizukuStatus.Ready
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
                    _status.value = ShizukuStatus.Ready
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
     * Executes an IPC call against the bound privileged service, automatically
     * rebinding and retrying once if the remote process died mid-transaction.
     */
    private suspend fun <T> withServiceRetry(opName: String, block: (IPrivilegedFS) -> T): T? {
        if (!ensureReady()) return null
        repeat(2) { attempt ->
            val service = boundService() ?: return null
            try {
                return block(service)
            } catch (e: DeadObjectException) {
                KLog.w(TAG, "$opName dead binder (attempt ${attempt + 1}), rebinding")
                dropAndUnbind()
            } catch (e: RemoteException) {
                KLog.e(TAG, "$opName remote failure (attempt ${attempt + 1}): ${e.message}")
                dropAndUnbind()
            } catch (e: Throwable) {
                KLog.e(TAG, "$opName failed: ${e.message}")
                return null
            }
        }
        return null
    }

    override suspend fun listFiles(dir: File): List<File>? {
        return listDetailed(dir)?.map { it.file }
    }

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
        if (targets.isEmpty()) return@withContext true
        val paths = targets.map { it.absolutePath }
        withServiceRetry("deleteRecursively") { service ->
            service.deleteAll(paths) == SUCCESS
        } == true
    }

    override suspend fun mkdirs(dir: File): Boolean = withContext(Dispatchers.IO) {
        withServiceRetry("mkdirs") { service ->
            service.makeDirs(dir.absolutePath) == SUCCESS
        } == true
    }

    override suspend fun chmod(path: File, mode: Int): Boolean = withContext(Dispatchers.IO) {
        if (mode < 0) return@withContext false
        withServiceRetry("chmod") { service ->
            service.setMode(path.absolutePath, mode) == SUCCESS
        } == true
    }

    override suspend fun rename(src: File, dst: File): Boolean = withContext(Dispatchers.IO) {
        withServiceRetry("rename") { service ->
            service.renamePath(src.absolutePath, dst.absolutePath) == SUCCESS
        } == true
    }

    override suspend fun replaceFile(src: File, dst: File): Boolean = withContext(Dispatchers.IO) {
        withServiceRetry("replaceFile") { service ->
            service.replacePath(src.absolutePath, dst.absolutePath) == SUCCESS
        } == true
    }

    override suspend fun copyInto(src: File, dst: File): Boolean = withContext(Dispatchers.IO) {
        copyWithFdFallback(src, dst) { s, d ->
            withServiceRetry("copyInto") { service ->
                service.copyPath(s.absolutePath, d.absolutePath) == SUCCESS
            } == true
        }
    }

    override suspend fun setLastModified(path: File, millis: Long): Boolean = withContext(Dispatchers.IO) {
        if (millis < 0L) return@withContext false
        withServiceRetry("setLastModified") { service ->
            service.setLastModified(path.absolutePath, millis) == SUCCESS
        } == true
    }

    override suspend fun openReadFd(path: String): ParcelFileDescriptor? = withContext(Dispatchers.IO) {
        withServiceRetry("openReadFd") { service ->
            validateFd(service.openFile(path, 0))
        }
    }

    override suspend fun openWriteFd(path: String): ParcelFileDescriptor? = withContext(Dispatchers.IO) {
        withServiceRetry("openWriteFd") { service ->
            validateFd(service.openFile(path, PrivilegedFSService.OPEN_MODE_WRITE_TRUNCATE))
        }
    }

    override suspend fun openCreateExclusiveFd(path: String): ParcelFileDescriptor? = withContext(Dispatchers.IO) {
        withServiceRetry("openCreateExclusiveFd") { service ->
            validateFd(service.openFile(path, PrivilegedFSService.OPEN_MODE_CREATE_EXCLUSIVE))
        }
    }

    /**
     * Uses only the already-authorized Shizuku server. A returned session stays
     * bound to the original Binder and UID; a lost broker is never swapped in
     * behind a caller that's holding or resuming a write transaction.
     */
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
                val uid = shizukuUid() ?: return@withContext null
                if (uid != ROOT_UID && uid != SHELL_UID) return@withContext null
                val actor = "shizuku:$uid"
                if (requiredActorId != null && actor != requiredActorId) return@withContext null
                opened = withServiceRetry("openLowSpaceSource") { service ->
                    val descriptor = validateFd(service.openLowSpaceSource(path, uid, writable))
                        ?: return@withServiceRetry null
                    var taken = false
                    try {
                        val st = Os.fstat(descriptor.fileDescriptor)
                        if (!OsConstants.S_ISREG(st.st_mode) || st.st_nlink != 1L) return@withServiceRetry null
                        val binder = service.asBinder()
                        val session = PrivilegedLowSpaceSource(
                            archive = File(path), descriptor = descriptor, actorId = actor,
                            device = st.st_dev, inode = st.st_ino, writable = writable
                        ) {
                            runCatching {
                                if (cachedService?.asBinder() !== binder || !binder.isBinderAlive ||
                                    !Shizuku.pingBinder() ||
                                    Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED ||
                                    Shizuku.getUid() != uid ||
                                    !canUseElevatedForPath(path, write = writable)
                                ) return@runCatching false
                                val named = service.openLowSpaceSource(path, uid, false)
                                    ?: return@runCatching false
                                named.use {
                                    val current = Os.fstat(it.fileDescriptor)
                                    OsConstants.S_ISREG(current.st_mode) && current.st_nlink == 1L &&
                                        current.st_dev == st.st_dev && current.st_ino == st.st_ino
                                }
                            }.getOrDefault(false)
                        }
                        taken = true
                        session
                    } finally {
                        if (!taken) runCatching { descriptor.close() }
                    }
                }
                opened
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            runCatching { opened?.close() }
            throw e
        }
    }

    private fun validateFd(pfd: ParcelFileDescriptor?): ParcelFileDescriptor? {
        if (pfd == null) return null
        if (pfd.fd <= 0) {
            try {
                pfd.close()
            } catch (e: Exception) {
                com.kerneldroid.karchiver.data.log.KLog.w("ShizukuEngine", "Failed to close invalid ParcelFileDescriptor", e)
            }
            return null
        }
        return pfd
    }

    private suspend fun boundService(): IPrivilegedFS? {
        cachedService?.let { cached ->
            if (cached.asBinder().isBinderAlive) return cached
            cachedService = null
        }
        val context = appContext ?: return null
        return bindMutex.withLock {
            cachedService?.let { cached ->
                if (cached.asBinder().isBinderAlive) return@withLock cached
            }
            cachedService = null
            unbindActiveLocked()
            bindLocked(context)
        }
    }

    private suspend fun dropAndUnbind() {
        bindMutex.withLock {
            cachedService = null
            unbindActiveLocked()
        }
    }

    private suspend fun bindLocked(context: Context): IPrivilegedFS? = withContext(Dispatchers.IO) {
        try {
            if (!Shizuku.pingBinder()) {
                _status.value = ShizukuStatus.NoBinder
                return@withContext null
            }
            if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                _status.value = ShizukuStatus.PermissionRequired
                return@withContext null
            }
        } catch (_: Throwable) {
            KLog.e(TAG, "user service pre-bind check failed")
            _status.value = ShizukuStatus.Unavailable
            return@withContext null
        }
        val ready = CompletableDeferred<IPrivilegedFS>()
        val component = ComponentName(context, PrivilegedFSService::class.java)
        val args = Shizuku.UserServiceArgs(component)
            .daemon(false)
            .tag(USER_SERVICE_TAG)
            .version(PrivilegedFSService.VERSION)
            .processNameSuffix(USER_SERVICE_PROCESS_TAG)
        val connection =
            object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                    if (binder != null && binder.isBinderAlive) {
                        val iface = IPrivilegedFS.Stub.asInterface(binder)
                        cachedService = iface
                        ready.complete(iface)
                    } else {
                        ready.completeExceptionally(IllegalStateException("Privileged service binder missing"))
                    }
                }

                override fun onServiceDisconnected(name: ComponentName?) {
                    cachedService = null
                    scope.launch { refresh() }
                }

                override fun onBindingDied(name: ComponentName?) {
                    cachedService = null
                    scope.launch {
                        dropAndUnbind()
                        _status.value = ShizukuStatus.NoBinder
                        refresh()
                    }
                }

                override fun onNullBinding(name: ComponentName?) {
                    cachedService = null
                    ready.completeExceptionally(IllegalStateException("Privileged service null binding"))
                }
            }
        activeArgs = args
        activeConnection = connection
        try {
            Shizuku.bindUserService(args, connection)
        } catch (_: Throwable) {
            KLog.e(TAG, "user service bind failed")
            activeArgs = null
            activeConnection = null
            _status.value = ShizukuStatus.Unavailable
            return@withContext null
        }
        val bound =
            withTimeoutOrNull(BIND_TIMEOUT_MS) {
                try {
                    ready.await()
                } catch (_: Throwable) {
                    KLog.e(TAG, "user service bind await failed")
                    null
                }
            }
        if (bound == null) {
            unbindActiveLocked()
            cachedService = null
            _status.value = probeStatus()
            return@withContext null
        }
        cachedService = bound
        _status.value = ShizukuStatus.Ready
        bound
    }

    private fun unbindActiveLocked() {
        val args = activeArgs
        val connection = activeConnection
        activeArgs = null
        activeConnection = null
        if (args == null || connection == null) return
        try {
            Shizuku.unbindUserService(args, connection, true)
        } catch (_: Throwable) {
            KLog.e(TAG, "user service unbind failed")
        }
    }

    private fun decodeEntry(dir: File, encoded: String): ElevatedEntry? {
        val parts = encoded.split('\u0000')
        if (parts.size < 5) return null
        val name = parts[0]
        if (name.isEmpty() || name.contains('/')) return null
        val isDir = parts[1] == "1"
        return ElevatedEntry(
            file = File(dir, name),
            isDirectory = isDir,
            size = parts[2].toLongOrNull() ?: 0L,
            modified = parts[3].toLongOrNull() ?: 0L,
            mode = parts[4].toIntOrNull() ?: 0
        )
    }
}
