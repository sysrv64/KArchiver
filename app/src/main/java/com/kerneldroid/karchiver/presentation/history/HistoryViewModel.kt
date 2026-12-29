package com.kerneldroid.karchiver.presentation.history

import android.app.Application
import android.database.sqlite.SQLiteException
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.kerneldroid.karchiver.data.history.HistoryEntry
import com.kerneldroid.karchiver.data.history.HistoryRepository
import com.kerneldroid.karchiver.data.history.HistoryTypeFilter
import com.kerneldroid.karchiver.data.history.forHistory
import com.kerneldroid.karchiver.data.history.matches
import com.kerneldroid.karchiver.data.log.KLog
import com.kerneldroid.karchiver.data.search.parseSearchQuery
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class HistoryViewModel(application: Application) : AndroidViewModel(application) {

    private val repo = HistoryRepository.get(application)

    private val query = MutableStateFlow("")
    val queryText: StateFlow<String> = query

    private val stored: StateFlow<List<HistoryEntry>> = repo.entries
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val entries: StateFlow<List<HistoryEntry>> =
        combine(stored, query) { entries, q ->
            val effective = parseSearchQuery(q).forHistory(HistoryTypeFilter.ALL)
            val filtered = if (effective.isEmpty) entries else entries.filter { effective.matches(it) }
            filtered.sortedByDescending { it.lastVisitedAt }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val hasAnyEntries: StateFlow<Boolean> = stored
        .map { it.isNotEmpty() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    fun setQuery(value: String) {
        query.value = value
    }

    fun remove(path: String) {
        viewModelScope.launch {
            try {
                repo.remove(path)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e is SQLiteException || e is IOException) {
                    KLog.w("HistoryViewModel", "Failed to remove history entry", e)
                } else {
                    KLog.w("HistoryViewModel", "Unexpected error removing history entry", e)
                }
            }
        }
    }

    fun removeAll(paths: Collection<String>) {
        if (paths.isEmpty()) return
        viewModelScope.launch {
            try {
                repo.removeAll(paths)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                KLog.w("HistoryViewModel", "Failed to remove history entries", e)
            }
        }
    }

    fun clear() {
        viewModelScope.launch {
            try {
                repo.clear()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                KLog.w("HistoryViewModel", "Failed to clear history", e)
            }
        }
    }
}
