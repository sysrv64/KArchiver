package com.kerneldroid.karchiver.presentation.history

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.kerneldroid.karchiver.data.SettingsRepository
import com.kerneldroid.karchiver.data.SortBy
import com.kerneldroid.karchiver.data.TypeFilter
import com.kerneldroid.karchiver.data.history.HistoryEntry
import com.kerneldroid.karchiver.data.history.HistoryRepository
import com.kerneldroid.karchiver.data.history.HistoryTypeFilter
import com.kerneldroid.karchiver.data.history.filterHistory
import com.kerneldroid.karchiver.data.search.parseSearchQuery
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class HistoryViewModel(application: Application) : AndroidViewModel(application) {

    private val repo = HistoryRepository.get(application)
    private val settingsRepo = SettingsRepository(application)

    private val query = MutableStateFlow("")
    val queryText: StateFlow<String> = query

    private val stored: StateFlow<List<HistoryEntry>> = repo.entries
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val globalPrefs: StateFlow<Triple<SortBy, Boolean, TypeFilter>> = settingsRepo.settings
        .map { Triple(it.defaultSort, it.defaultAscending, it.defaultTypeFilter) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), Triple(SortBy.DATE, false, TypeFilter.ALL))

    val entries: StateFlow<List<HistoryEntry>> =
        combine(stored, query, globalPrefs) { entries, q, (sortBy, ascending, typeFilter) ->
            val mappedFilter = when (typeFilter) {
                TypeFilter.ALL -> HistoryTypeFilter.ALL
                TypeFilter.FOLDERS -> HistoryTypeFilter.FOLDERS
                TypeFilter.FILES -> HistoryTypeFilter.FILES
            }
            val filtered = filterHistory(entries, parseSearchQuery(q), mappedFilter, newestFirst = !ascending)
            val cmp: Comparator<HistoryEntry> = when (sortBy) {
                SortBy.NAME -> compareBy(String.CASE_INSENSITIVE_ORDER) { it.name }
                SortBy.DATE -> compareBy { it.lastVisitedAt }
                SortBy.SIZE -> compareBy { it.size }
                SortBy.TYPE -> compareBy<HistoryEntry> { if (it.isDirectory) "" else it.extension.lowercase() }
                    .thenBy(String.CASE_INSENSITIVE_ORDER) { it.name }
            }
            if (ascending) filtered.sortedWith(cmp) else filtered.sortedWith(cmp.reversed())
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val hasAnyEntries: StateFlow<Boolean> = stored
        .map { it.isNotEmpty() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    fun setQuery(value: String) {
        query.value = value
    }

    fun remove(path: String) {
        viewModelScope.launch { repo.remove(path) }
    }

    fun clear() {
        viewModelScope.launch { repo.clear() }
    }
}
