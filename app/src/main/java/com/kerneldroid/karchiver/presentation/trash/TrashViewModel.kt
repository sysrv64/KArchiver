package com.kerneldroid.karchiver.presentation.trash

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.kerneldroid.karchiver.data.SettingsRepository
import com.kerneldroid.karchiver.data.SortBy
import com.kerneldroid.karchiver.data.TypeFilter
import com.kerneldroid.karchiver.data.elevation.canUseElevatedForPath
import com.kerneldroid.karchiver.data.elevation.elevationEngineFor
import com.kerneldroid.karchiver.data.search.parseSearchQuery
import com.kerneldroid.karchiver.data.trash.TrashEntry
import com.kerneldroid.karchiver.data.trash.TrashRepository
import com.kerneldroid.karchiver.data.trash.filterTrash
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class TrashViewModel(application: Application) : AndroidViewModel(application) {

    private val repo = TrashRepository.get(application)
    private val settingsRepo = SettingsRepository(application)

    private val query = MutableStateFlow("")

    val queryText: StateFlow<String> = query

    private val stored: StateFlow<List<TrashEntry>> = repo.entries
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val globalPrefs: StateFlow<Triple<SortBy, Boolean, TypeFilter>> = settingsRepo.settings
        .map { Triple(it.defaultSort, it.defaultAscending, it.defaultTypeFilter) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), Triple(SortBy.DATE, false, TypeFilter.ALL))

    val entries: StateFlow<List<TrashEntry>> =
        combine(stored, query, globalPrefs) { list, q, (sortBy, ascending, typeFilter) ->
            val searched = filterTrash(list, parseSearchQuery(q))
            val filtered = when (typeFilter) {
                TypeFilter.ALL -> searched
                TypeFilter.FOLDERS -> searched.filter { it.isDirectory }
                TypeFilter.FILES -> searched.filter { !it.isDirectory }
            }
            val cmp: Comparator<TrashEntry> = when (sortBy) {
                SortBy.NAME -> compareBy(String.CASE_INSENSITIVE_ORDER) { it.name }
                SortBy.DATE -> compareBy { it.deletedAt }
                SortBy.SIZE -> compareBy { it.size }
                SortBy.TYPE -> compareBy<TrashEntry> { if (it.isDirectory) "" else it.name.substringAfterLast('.', "").lowercase() }
                    .thenBy(String.CASE_INSENSITIVE_ORDER) { it.name }
            }
            if (ascending) filtered.sortedWith(cmp) else filtered.sortedWith(cmp.reversed())
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val hasAnyEntries: StateFlow<Boolean> = stored
        .map { it.isNotEmpty() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    private val elevationModeFlow: StateFlow<String> = settingsRepo.settings
        .map { it.elevationMode }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), "off")

    val missing: StateFlow<Set<String>> = combine(stored, elevationModeFlow) { list, elevationMode ->
        withContext(Dispatchers.IO) {
            val elevated = if (elevationMode != "off") elevationEngineFor(elevationMode) else null
            val out = HashSet<String>()
            for (entry in list) {
                if (File(entry.storedPath).exists()) continue
                if (elevated != null && canUseElevatedForPath(entry.storedPath, write = false)) {
                    val stat = runCatching { elevated.stat(entry.storedPath) }.getOrNull()
                    if (stat != null) continue
                }
                out.add(entry.id)
            }
            out
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy

    fun setQuery(value: String) {
        query.value = value
    }

    fun restore(entry: TrashEntry, elevationMode: String, onDone: (Result<String>) -> Unit) {
        viewModelScope.launch {
            _busy.value = true
            try {
                onDone(repo.restore(entry, elevationEngineFor(elevationMode)).map { it.name })
            } finally {
                _busy.value = false
            }
        }
    }

    fun deleteForever(entry: TrashEntry, elevationMode: String, onDone: (Result<Unit>) -> Unit) {
        viewModelScope.launch {
            _busy.value = true
            try {
                onDone(repo.deletePermanently(entry, elevationEngineFor(elevationMode)))
            } finally {
                _busy.value = false
            }
        }
    }

    fun empty(elevationMode: String, onDone: (Result<Int>) -> Unit) {
        viewModelScope.launch {
            _busy.value = true
            try {
                onDone(repo.empty(elevationEngineFor(elevationMode)))
            } finally {
                _busy.value = false
            }
        }
    }
}
