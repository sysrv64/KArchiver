package com.kerneldroid.karchiver.presentation.browser

import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.FileSystemRepository
import com.kerneldroid.karchiver.data.elevation.elevationEngineFor
import com.kerneldroid.karchiver.data.PreviewListing
import com.kerneldroid.karchiver.presentation.components.PasswordErrorKind
import com.kerneldroid.karchiver.presentation.components.classifyPasswordError
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.File

data class ExplorerRow(
    val path: String,
    val displayName: String,
    val isDir: Boolean,
    val size: Long,
    val modified: Long = 0L,
    val mode: Int = 0
)

data class ExplorerUiState(
    val insidePath: String = "",
    val rows: List<ExplorerRow> = emptyList(),
    val selected: Set<String> = emptySet(),
    val isLoading: Boolean = false,
    @StringRes val error: Int? = null,
    @StringRes val passwordPromptError: Int? = null,
    val archiveName: String = ""
)

class ArchiveExplorerViewModel(
    private val archive: File,
    initialPassword: String = "",
    private val repo: FileSystemRepository = FileSystemRepository(),
    private val elevationMode: String = "off",
    tempDir: File? = null
) : ViewModel() {

    private val _state = MutableStateFlow(ExplorerUiState(archiveName = archive.name, isLoading = true))
    val state: StateFlow<ExplorerUiState> = _state
    val uiState: StateFlow<ExplorerUiState> = _state

    private var currentPassword: String = initialPassword
    private var cachedListing: PreviewListing? = null

    init {
        if (tempDir != null && repo.tempDir == null) {
            repo.tempDir = tempDir
        }
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            doLoad()
        }
    }

    fun openDir(path: String) {
        val normalized = normalizeInside(path)
        if (normalized == _state.value.insidePath) return
        val rows = buildRows(normalized, cachedListing)
        _state.value = _state.value.copy(insidePath = normalized, rows = rows, selected = emptySet())
    }

    fun navigateUp(): Boolean {
        val current = _state.value.insidePath
        if (current.isEmpty()) return false
        val trimmed = current.trimEnd('/')
        val idx = trimmed.lastIndexOf('/')
        val parent = if (idx < 0) "" else trimmed.substring(0, idx + 1)
        val rows = buildRows(parent, cachedListing)
        _state.value = _state.value.copy(insidePath = parent, rows = rows, selected = emptySet())
        return true
    }

    fun toggleSelect(path: String) {
        val current = _state.value.selected
        val updated = if (current.contains(path)) current - path else current + path
        _state.value = _state.value.copy(selected = updated)
    }

    fun clearSelection() {
        if (_state.value.selected.isEmpty()) return
        _state.value = _state.value.copy(selected = emptySet())
    }

    fun dismissError() {
        if (_state.value.error == null) return
        _state.value = _state.value.copy(error = null)
    }

    fun dismissPasswordPrompt() {
        if (_state.value.passwordPromptError == null) return
        _state.value = _state.value.copy(passwordPromptError = null)
    }

    fun submitPassword(newPassword: String) {
        currentPassword = newPassword
        _state.value = _state.value.copy(passwordPromptError = null, error = null)
        if (cachedListing == null) {
            refresh()
        }
    }

    private fun handleFailure(e: Throwable, @StringRes fallback: Int) {
        when (classifyPasswordError(e)) {
            PasswordErrorKind.WRONG -> {
                _state.value = _state.value.copy(
                    isLoading = false,
                    error = null,
                    passwordPromptError = R.string.browser_wrong_password
                )
            }
            PasswordErrorKind.REQUIRED -> {
                _state.value = _state.value.copy(
                    isLoading = false,
                    error = null,
                    passwordPromptError = R.string.browser_password_required
                )
            }
            PasswordErrorKind.NONE -> {
                _state.value = _state.value.copy(isLoading = false, error = fallback)
            }
        }
    }

    suspend fun deleteSelected(): Boolean {
        val selected = _state.value.selected
        if (selected.isEmpty()) return false
        _state.value = _state.value.copy(isLoading = true, error = null)
        val result = repo.deleteArchiveEntries(archive, selected.toList(), currentPassword.ifEmpty { null })
        return result.fold(
            onSuccess = {
                _state.value = _state.value.copy(selected = emptySet())
                doLoad()
                true
            },
            onFailure = { e ->
                handleFailure(e, R.string.archive_update_failed)
                false
            }
        )
    }

    suspend fun renameEntry(from: String, newName: String): Boolean {
        val clean = newName.trim()
        if (clean.isEmpty() || clean.contains("/")) {
            _state.value = _state.value.copy(error = R.string.archive_invalid_name)
            return false
        }
        if (from.isEmpty()) {
            _state.value = _state.value.copy(error = R.string.archive_invalid_name)
            return false
        }
        val base = normalizeInside(_state.value.insidePath)
        val target = base + clean
        if (target == from) return true
        _state.value = _state.value.copy(isLoading = true, error = null)
        val result = repo.renameArchiveEntry(archive, from, target, currentPassword.ifEmpty { null })
        return result.fold(
            onSuccess = {
                doLoad()
                true
            },
            onFailure = { e ->
                handleFailure(e, R.string.archive_update_failed)
                false
            }
        )
    }

    suspend fun setEntryModified(path: String, millis: Long): Boolean {
        if (path.isEmpty() || millis <= 0L) {
            _state.value = _state.value.copy(error = R.string.archive_invalid_date)
            return false
        }
        _state.value = _state.value.copy(isLoading = true, error = null)
        val result = repo.setArchiveEntryMeta(archive, path, millis, -1, currentPassword.ifEmpty { null })
        return result.fold(
            onSuccess = {
                doLoad()
                true
            },
            onFailure = { e ->
                handleFailure(e, R.string.archive_update_failed)
                false
            }
        )
    }

    suspend fun setEntryMode(path: String, mode: Int): Boolean {
        if (path.isEmpty() || mode < 0) {
            _state.value = _state.value.copy(error = R.string.archive_invalid_permissions)
            return false
        }
        _state.value = _state.value.copy(isLoading = true, error = null)
        val result = repo.setArchiveEntryMeta(archive, path, -1L, mode, currentPassword.ifEmpty { null })
        return result.fold(
            onSuccess = {
                doLoad()
                true
            },
            onFailure = { e ->
                handleFailure(e, R.string.archive_update_failed)
                false
            }
        )
    }

    suspend fun addFiles(sources: List<File>) {
        if (sources.isEmpty()) return
        _state.value = _state.value.copy(isLoading = true, error = null)
        val dest = _state.value.insidePath
        val result = repo.addFilesToArchive(archive, sources, dest, currentPassword.ifEmpty { null })
        result.fold(
            onSuccess = {
                doLoad()
            },
            onFailure = { e ->
                handleFailure(e, R.string.archive_update_failed)
            }
        )
    }

    suspend fun extractSelected(destDir: File): Boolean {
        val selected = _state.value.selected
        if (selected.isEmpty()) return false
        _state.value = _state.value.copy(isLoading = true, error = null)
        val result = repo.extractArchiveEntries(archive, selected.toList(), destDir, currentPassword.ifEmpty { null })
        return result.fold(
            onSuccess = {
                _state.value = _state.value.copy(isLoading = false)
                true
            },
            onFailure = { e ->
                handleFailure(e, R.string.archive_extract_entries_failed)
                false
            }
        )
    }

    suspend fun extractAll(destDir: File): Boolean {
        _state.value = _state.value.copy(isLoading = true, error = null)
        val result = repo.extract(archive, destDir, currentPassword.ifEmpty { null }, elevationEngineFor(elevationMode), elevationMode)
        return result.fold(
            onSuccess = {
                _state.value = _state.value.copy(isLoading = false)
                true
            },
            onFailure = { e ->
                handleFailure(e, R.string.archive_extract_archive_failed)
                false
            }
        )
    }

    private suspend fun doLoad() {
        _state.value = _state.value.copy(isLoading = true, error = null)
        val result = repo.previewArchive(archive, currentPassword.ifEmpty { null }, elevationEngineFor(elevationMode), elevationMode)
        result.fold(
            onSuccess = { listing ->
                cachedListing = listing
                val rows = buildRows(_state.value.insidePath, listing)
                _state.value = _state.value.copy(rows = rows, isLoading = false, error = null)
            },
            onFailure = { e ->
                handleFailure(e, previewArchiveError(e))
            }
        )
    }

    private fun normalizeInside(path: String): String {
        val t = path.trim().trimStart('/')
        if (t.isEmpty()) return ""
        return t.trimEnd('/') + "/"
    }

    private fun buildRows(insidePath: String, listing: PreviewListing?): List<ExplorerRow> {
        if (listing == null) return emptyList()
        val prefix = normalizeInside(insidePath)
        val sizes = HashMap<String, Long>()
        val dirFlags = HashSet<String>()
        val names = HashMap<String, String>()
        val meta = HashMap<String, Pair<Long, Int>>()
        for (entry in listing.entries) {
            val raw = entry.name.trim().trimStart('/')
            if (raw.isEmpty()) continue
            val isDirEntry = entry.isDir || raw.endsWith("/")
            val clean = raw.trimEnd('/')
            if (clean.isEmpty()) continue
            if (prefix.isNotEmpty()) {
                if (clean == prefix.trimEnd('/')) continue
                if (!clean.startsWith(prefix)) continue
            }
            val relative = if (prefix.isEmpty()) clean else clean.removePrefix(prefix)
            if (relative.isEmpty()) continue
            val parts = relative.split("/").filter { it.isNotEmpty() }
            if (parts.isEmpty()) continue
            val first = parts[0]
            val childPath = prefix + first
            names[childPath] = first
            meta[clean] = entry.modified to entry.mode
            if (parts.size > 1) {
                dirFlags.add(childPath)
                if (!isDirEntry) {
                    sizes[childPath] = (sizes[childPath] ?: 0L) + entry.size
                }
            } else {
                if (isDirEntry) {
                    dirFlags.add(childPath)
                    if (!sizes.containsKey(childPath)) {
                        sizes[childPath] = 0L
                    }
                } else {
                    if (dirFlags.contains(childPath)) {
                        sizes[childPath] = (sizes[childPath] ?: 0L) + entry.size
                    } else {
                        sizes[childPath] = entry.size
                    }
                }
            }
        }
        return names.map { (path, display) ->
            val isDir = dirFlags.contains(path)
            val entryMeta = meta[path]
            ExplorerRow(
                path = path,
                displayName = display,
                isDir = isDir,
                size = sizes[path] ?: 0L,
                modified = entryMeta?.first ?: 0L,
                mode = entryMeta?.second ?: 0
            )
        }.sortedWith(compareBy<ExplorerRow> { !it.isDir }.thenBy { it.displayName.lowercase() }.thenBy { it.displayName })
    }
}
