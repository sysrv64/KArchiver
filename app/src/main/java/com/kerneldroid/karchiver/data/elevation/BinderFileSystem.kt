package com.kerneldroid.karchiver.data.elevation

import com.kerneldroid.karchiver.data.bestEffort
import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import com.kerneldroid.karchiver.data.log.KLog
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku

internal data class Broker(val binder: IBinder, val uid: Int, val sessionId: Long? = null) {
    fun sameSessionAs(other: Broker?): Boolean =
        other != null && binder === other.binder && uid == other.uid && sessionId == other.sessionId
}

/** Each bind owns its callbacks. A late reply cannot install or clear another service. */
internal class FsConnection : ServiceConnection {
    private val ready = CompletableDeferred<IBinder?>()
    @Volatile private var lost = false

    override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
        ready.complete(binder)
    }

    override fun onServiceDisconnected(name: ComponentName?) {
        lost = true
        ready.complete(null)
    }

    override fun onBindingDied(name: ComponentName?) = onServiceDisconnected(name)
    override fun onNullBinding(name: ComponentName?) = onServiceDisconnected(name)

    suspend fun awaitBinder(): IBinder? = ready.await()?.takeIf { isLive(it) }
    fun isLive(binder: IBinder): Boolean = !lost && binder.isBinderAlive
}

internal class BinderFileSystem(
    private val tag: String,
    private val suffix: String,
    private val authorize: suspend () -> Broker?,
    private val bind: (Shizuku.UserServiceArgs, ServiceConnection) -> Unit,
    private val unbind: (Shizuku.UserServiceArgs, ServiceConnection) -> Unit
) : ElevatedFS {
    private data class Binding(
        val owner: Broker,
        val args: Shizuku.UserServiceArgs,
        val connection: FsConnection,
        val service: IPrivilegedFS
    )

    @Volatile private var component: ComponentName? = null

    fun attachContext(context: Context) {
        component = ComponentName(context, PrivilegedFSService::class.java)
    }

    private val mutex = Mutex()
    @Volatile private var active: Binding? = null

    // A replacement manager can have the same UID while the old Binder is still alive.
    // Nightzuku can also replace its session without changing the manager Binder.
    fun isCurrent(service: IBinder, owner: Broker): Boolean {
        val current = active ?: return false
        return current.owner.sameSessionAs(owner) && current.service.asBinder() === service &&
            current.connection.isLive(service) && current.owner.binder.isBinderAlive
    }

    suspend fun disconnect() = withContext(Dispatchers.IO) {
        mutex.withLock { releaseLocked() }
    }

    // Death notifications can be queued behind a new connection on the main thread.
    suspend fun dropDeadBroker() = mutex.withLock {
        if (active?.owner?.binder?.isBinderAlive == false) releaseLocked()
    }

    private fun releaseLocked() {
        val previous = active ?: return
        active = null
        bestEffort { unbind(previous.args, previous.connection) }
    }

    private suspend fun acquire(expected: Broker?): Binding? = mutex.withLock {
        val owner = authorize() ?: run {
            releaseLocked()
            return@withLock null
        }
        if (expected != null && !expected.sameSessionAs(owner)) return@withLock null
        val name = component ?: return@withLock null
        active?.let {
            if (isCurrent(it.service.asBinder(), owner)) return@withLock it
        }
        releaseLocked()
        val args = Shizuku.UserServiceArgs(name)
            .daemon(false)
            .tag(tag)
            .version(PrivilegedFSService.VERSION)
            .processNameSuffix(suffix)
        val connection = FsConnection()
        try {
            bind(args, connection)
            val binder = withTimeoutOrNull(8_000L) { connection.awaitBinder() } ?: return@withLock null
            val service = IPrivilegedFS.Stub.asInterface(binder) ?: return@withLock null
            // The manager can restart or change UID while the UserService is starting.
            // An ownerless legacy constructor also returns an unauthorized UID,
            // so it is never cached as an active binding.
            if (service.serviceUid() != owner.uid || !owner.sameSessionAs(authorize()) || !connection.isLive(binder)) {
                return@withLock null
            }
            Binding(owner, args, connection, service).also { active = it }
        } finally {
            if (active?.connection !== connection) bestEffort { unbind(args, connection) }
        }
    }

    // A failed reply does not tell us whether the service already committed a write.
    suspend fun <T> call(
        name: String,
        readOnly: Boolean = false,
        expectedOwner: Broker? = null,
        block: (IPrivilegedFS) -> T,
    ): T? {
        try {
            var owner: Broker? = expectedOwner
            for (attempt in fsAttempts(readOnly)) {
                val binding = acquire(owner) ?: return null
                owner = binding.owner
                try {
                    return block(binding.service)
                } catch (e: RemoteException) {
                    mutex.withLock { if (active === binding) releaseLocked() }
                    KLog.w(tag, "$name lost service on attempt $attempt")
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            KLog.e(tag, "$name failed (${e.javaClass.simpleName})")
        }
        return null
    }

    suspend fun spaceBudget(path: String, appUid: Int, actor: String): ElevatedSpaceBudget? {
        val owner = authorize() ?: return null
        if (!spaceDirectoryAllowed(path, appUid, owner.uid) || !canUseElevatedForPath(path, write = true)) return null
        val snapshot = call("observeSpaceDirectory", readOnly = true, expectedOwner = owner) { service ->
            val binder = service.asBinder()
            val values = service.observeSpaceDirectory(path, owner.uid) ?: return@call null
            if (!isCurrent(binder, owner)) null
            else decodeSpaceBudget("$actor:${owner.uid}", owner to binder, values)
        }
        return snapshot?.takeIf { owner.sameSessionAs(authorize()) && canUseElevatedForPath(path, write = true) }
    }

    override suspend fun listFiles(dir: File): List<File>? =
        list(dir, namesOnly = true) { name -> if (validChildName(name)) File(dir, name) else null }

    override suspend fun listDetailed(dir: File): List<ElevatedEntry>? =
        list(dir, namesOnly = false) { decodeEntry(dir, it) }

    override suspend fun listForMeasurement(dir: File): List<ElevatedEntry>? {
        if (!canUseElevatedForPath(dir.absolutePath, write = false)) return null
        return list(dir, namesOnly = false, measurement = true) { decodeEntry(dir, it) }
    }

    private suspend fun <T : Any> list(
        dir: File, namesOnly: Boolean, measurement: Boolean = false, decode: (String) -> T?
    ): List<T>? =
        withContext(Dispatchers.IO) {
            val job = currentCoroutineContext()
            call(if (measurement) "openMeasurementDirectory" else "openDirectory", readOnly = true) { service ->
                val cursor = (if (measurement) service.openMeasurementDirectory(dir.absolutePath)
                    else service.openDirectory(dir.absolutePath, namesOnly)) ?: return@call null
                val result = ArrayList<T>()
                do {
                    job.ensureActive()
                    val page = cursor.nextPage() ?: return@call null
                    if (measurement && (page.size > PrivilegedFSService.PAGE_SIZE ||
                            page.size > MAX_MEASUREMENT_CHILDREN - result.size)) return@call null
                    for (raw in page) result.add(decode(raw) ?: return@call null)
                } while (page.size == PrivilegedFSService.PAGE_SIZE)
                result
            }
        }

    override suspend fun stat(path: String): ElevatedEntry? = withContext(Dispatchers.IO) {
        val file = File(path).absoluteFile
        val parent = file.parentFile ?: return@withContext null
        call("stat", readOnly = true) { service ->
            service.statPath(file.path)?.let { decodeEntry(parent, it) }?.takeIf { it.file == file }
        }
    }

    override suspend fun deleteRecursively(targets: List<File>): Boolean = withContext(Dispatchers.IO) {
        targets.isEmpty() || call("deleteRecursively") { it.deleteAll(targets.map(File::getAbsolutePath)) == 0 } == true
    }

    override suspend fun mkdirs(dir: File): Boolean = withContext(Dispatchers.IO) {
        call("mkdirs") { it.makeDirs(dir.absolutePath) == 0 } == true
    }

    override suspend fun chmod(path: File, mode: Int): Boolean = withContext(Dispatchers.IO) {
        mode >= 0 && call("chmod") { it.setMode(path.absolutePath, mode) == 0 } == true
    }

    override suspend fun rename(src: File, dst: File): Boolean = withContext(Dispatchers.IO) {
        call("rename") { it.renamePath(src.absolutePath, dst.absolutePath) == 0 } == true
    }

    override suspend fun replaceFile(src: File, dst: File): Boolean = withContext(Dispatchers.IO) {
        call("replaceFile") { it.replacePath(src.absolutePath, dst.absolutePath) == 0 } == true
    }

    override suspend fun copyInto(src: File, dst: File): Boolean = withContext(Dispatchers.IO) {
        copyWithFdFallback(src, dst) { s, d ->
            call("copyInto") { it.copyPath(s.absolutePath, d.absolutePath) == 0 } == true
        }
    }

    override suspend fun setLastModified(path: File, millis: Long): Boolean = withContext(Dispatchers.IO) {
        millis >= 0 && call("setLastModified") { it.setLastModified(path.absolutePath, millis) == 0 } == true
    }

    override suspend fun openReadFd(path: String) = open(path, PrivilegedFSService.OPEN_MODE_READ)
    override suspend fun openPreviewFd(path: String) = open(path, PrivilegedFSService.OPEN_MODE_PREVIEW_READ)
    override suspend fun openWriteFd(path: String) = open(path, PrivilegedFSService.OPEN_MODE_WRITE_TRUNCATE)
    override suspend fun openCreateExclusiveFd(path: String) = open(path, PrivilegedFSService.OPEN_MODE_CREATE_EXCLUSIVE)

    private suspend fun open(path: String, mode: Int): ParcelFileDescriptor? {
        var opened: ParcelFileDescriptor? = null
        try {
            return withContext(Dispatchers.IO) {
                call("openFile", readOnly = mode == PrivilegedFSService.OPEN_MODE_READ ||
                    mode == PrivilegedFSService.OPEN_MODE_PREVIEW_READ) {
                    validateFd(it.openFile(path, mode)).also { fd -> opened = fd }
                }
            }
        } catch (e: CancellationException) {
            bestEffort { opened?.close() }
            throw e
        }
    }
}

// Only the list of names is frozen. Metadata is read lazily for each requested page.
internal class DirectoryListing(
    private val names: Array<String>,
    private val pageSize: Int,
    sortNames: Boolean = true,
    private val encode: (String) -> String?
) {
    private var offset = 0

    init {
        if (sortNames) names.sort()
    }

    @Synchronized
    fun nextPage(): List<String>? {
        val page = ArrayList<String>(minOf(pageSize, names.size - offset))
        while (offset < names.size && page.size < pageSize) {
            val row = encode(names[offset]) ?: return null
            page.add(row)
            offset++
        }
        return page
    }
}

internal fun validateFd(pfd: ParcelFileDescriptor?): ParcelFileDescriptor? {
    if (pfd == null || pfd.fd > 0) return pfd
    bestEffort { pfd.close() }
    return null
}

private fun validChildName(name: String): Boolean =
    name.isNotEmpty() && name != "." && name != ".." && '/' !in name && '\u0000' !in name

internal fun decodeEntry(dir: File, encoded: String): ElevatedEntry? {
    val parts = encoded.split('\u0000')
    if (parts.size !in 5..6) return null
    val link = when (parts.getOrNull(5)) {
        null, "?" -> null
        "0" -> false
        "1" -> true
        else -> return null
    }
    val name = parts[0]
    if (!validChildName(name)) return null
    if (parts[1] != "0" && parts[1] != "1") return null
    return ElevatedEntry(
        file = File(dir, name),
        isDirectory = parts[1] == "1",
        size = parts[2].toLongOrNull() ?: return null,
        modified = parts[3].toLongOrNull() ?: return null,
        mode = parts[4].toIntOrNull() ?: return null,
        symbolicLink = link
    )
}
