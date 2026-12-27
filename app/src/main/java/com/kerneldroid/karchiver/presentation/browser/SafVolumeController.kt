package com.kerneldroid.karchiver.presentation.browser

import android.content.Context
import android.net.Uri
import com.kerneldroid.karchiver.data.FileSystemRepository
import com.kerneldroid.karchiver.data.storage.AppVolume
import com.kerneldroid.karchiver.data.storage.SafBridge
import com.kerneldroid.karchiver.data.storage.SafGrants
import com.kerneldroid.karchiver.data.storage.VolumeMonitor
import com.kerneldroid.karchiver.presentation.storage.deepestVolumeFor
import com.kerneldroid.karchiver.data.storage.loadAppVolumes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.File

internal class SafVolumeController(
    private val scope: CoroutineScope,
    private val repo: FileSystemRepository,
    private val rootDir: File
) {
    val volumes = MutableStateFlow<List<AppVolume>>(emptyList())

    private val _safGrants = MutableStateFlow<Map<String, Uri>>(emptyMap())
    val safGrants: StateFlow<Map<String, Uri>> = _safGrants

    private val _forcedSaf = MutableStateFlow<Set<String>>(emptySet())
    val forcedSaf: StateFlow<Set<String>> = _forcedSaf

    private val _safAutoFallback = MutableStateFlow(true)
    val safAutoFallback: StateFlow<Boolean> = _safAutoFallback

    val grantRequest = MutableStateFlow<AppVolume?>(null)

    private var volumeMonitor: VolumeMonitor? = null
    private var safHelper: SafGrants? = null
    private var grantsJob: kotlinx.coroutines.Job? = null
    private var forcedSafJob: kotlinx.coroutines.Job? = null
    private var readScopeChanged: (() -> Unit)? = null

    fun bind(
        ctx: Context,
        safAutoFallback: Boolean,
        currentDirProvider: () -> File,
        onCurrentDirMissing: (File) -> Unit,
        onReadGrantsChanged: () -> Unit
    ) {
        volumeMonitor?.stop()
        this.readScopeChanged = onReadGrantsChanged
        volumeMonitor = VolumeMonitor(ctx) { newVolumes ->
            scope.launch {
                val changed = repo.safVolumes != newVolumes
                volumes.value = newVolumes
                repo.safVolumes = newVolumes
                if (changed) onReadGrantsChanged()
                try {
                    val current = currentDirProvider()
                    val exists = withContext(Dispatchers.IO) { current.exists() }
                    if (!exists && currentDirProvider() == current) {
                        onCurrentDirMissing(deepestVolumeFor(current, newVolumes)?.root ?: rootDir)
                    }
                } catch (_: Exception) {
                }
            }
        }
        volumeMonitor?.start()
        val grants = SafGrants(ctx)
        safHelper = grants
        repo.safBridge = SafBridge(ctx, grants)
        repo.safAutoFallback = safAutoFallback
        _safAutoFallback.value = safAutoFallback
        grantsJob?.cancel()
        grantsJob = scope.launch {
            grants.grants.collect {
                if (_safGrants.value != it) {
                    _safGrants.value = it
                    onReadGrantsChanged()
                }
            }
        }
        forcedSafJob?.cancel()
        forcedSafJob = scope.launch {
            grants.forcedSaf.collect {
                val changed = repo.safPreferredVolumes != it
                _forcedSaf.value = it
                repo.safPreferredVolumes = it
                if (changed) onReadGrantsChanged()
            }
        }
    }

    fun refreshVolumes(ctx: Context?) {
        val context = ctx ?: return
        scope.launch {
            val loaded = loadAppVolumes(context)
            val changed = repo.safVolumes != loaded
            volumes.value = loaded
            repo.safVolumes = loaded
            if (changed) readScopeChanged?.invoke()
        }
    }

    fun currentVolumeRoot(currentDir: File): File =
        deepestVolumeFor(currentDir, volumes.value)?.root ?: rootDir

    fun forgetGrant(volumeId: String) {
        scope.launch { safHelper?.forget(volumeId) }
    }

    fun setForceSaf(volumeId: String, force: Boolean) {
        scope.launch { safHelper?.setForcedSaf(volumeId, force) }
    }

    fun syncSafPrefs(value: Boolean) {
        _safAutoFallback.value = value
        repo.safAutoFallback = value
    }

    suspend fun onTreeGranted(uri: Uri, volumeId: String, ctx: Context?) {
        safHelper?.takeGrant(volumeId, uri)
        if (grantRequest.value?.id == volumeId) grantRequest.value = null
        refreshVolumes(ctx)
    }

    fun dismissGrantRequest() {
        grantRequest.value = null
    }

    fun maybeRequestGrant(result: Result<Unit>, currentDir: File) {
        if (result.isSuccess) return
        val msg = result.exceptionOrNull()?.message.orEmpty()
        val denied = msg.contains("denied", ignoreCase = true) ||
            msg.contains("permission", ignoreCase = true) ||
            msg.contains("EACCES", ignoreCase = true) ||
            msg.contains("not allowed", ignoreCase = true) ||
            msg.contains("could not create", ignoreCase = true) ||
            msg.contains("failed", ignoreCase = true)
        if (!denied) return
        val volume = deepestVolumeFor(currentDir, volumes.value)
            ?.takeIf { it.isRemovable }
            ?: return
        if (_safGrants.value.containsKey(volume.id)) return
        grantRequest.value = volume
    }

    fun stop() {
        volumeMonitor?.stop()
        volumeMonitor = null
        readScopeChanged = null
    }
}
