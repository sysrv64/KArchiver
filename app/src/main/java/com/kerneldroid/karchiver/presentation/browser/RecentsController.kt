package com.kerneldroid.karchiver.presentation.browser

import android.content.Context
import com.kerneldroid.karchiver.presentation.buildRecentRoots
import com.kerneldroid.karchiver.data.FileItem
import com.kerneldroid.karchiver.data.FileSystemRepository
import com.kerneldroid.karchiver.data.SortBy
import com.kerneldroid.karchiver.data.elevation.ElevatedFS
import com.kerneldroid.karchiver.data.search.scanRecents
import com.kerneldroid.karchiver.data.storage.AppVolume
import com.kerneldroid.karchiver.data.storage.loadAppVolumes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

internal class RecentsController(
    private val scope: CoroutineScope,
    private val repo: FileSystemRepository,
    private val rootDir: File
) {
    private val _recents = MutableStateFlow<List<FileItem>>(emptyList())
    val recents: StateFlow<List<FileItem>> = _recents

    private val _recentsScanning = MutableStateFlow(false)
    val recentsScanning: StateFlow<Boolean> = _recentsScanning

    private val _recentsScanned = MutableStateFlow(0)
    val recentsScanned: StateFlow<Int> = _recentsScanned

    private val _recentsCapped = MutableStateFlow(false)
    val recentsCapped: StateFlow<Boolean> = _recentsCapped

    private var recentsJob: Job? = null
    private var recentsLoaded = false
    private var lastHideHidden: Boolean? = null

    fun loadRecents(
        appContext: Context?,
        volumes: List<AppVolume>,
        elevationEngine: () -> ElevatedFS?,
        hideHidden: Boolean = false,
        force: Boolean = false
    ) {
        if (recentsLoaded && !force && lastHideHidden == hideHidden && _recents.value.isNotEmpty()) return
        val ctx = appContext ?: return
        lastHideHidden = hideHidden
        recentsJob?.cancel()
        recentsJob = scope.launch {
            val roots = volumes
                .ifEmpty { runCatching { loadAppVolumes(ctx) }.getOrDefault(emptyList()) }
                .map { it.root }
                .ifEmpty { listOf(rootDir) }
            _recentsScanning.value = true
            _recentsScanned.value = 0
            _recentsCapped.value = false
            try {
                val result = withContext(Dispatchers.IO) {
                    scanRecents(
                        roots = buildRecentRoots(roots),
                        listDir = { dir ->
                            repo.listDir(
                                dir,
                                SortBy.DATE,
                                ascending = false,
                                foldersFirst = false,
                                elevated = elevationEngine()
                            )
                        },
                        hideHidden = hideHidden,
                        onProgress = { _recentsScanned.value = it },
                        onBatch = { items -> _recents.value = items }
                    )
                }
                _recents.value = result.items
                _recentsCapped.value = result.capped
                recentsLoaded = true
            } finally {
                _recentsScanning.value = false
            }
        }
    }
}
