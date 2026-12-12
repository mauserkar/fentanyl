package com.fentanyl.ui.logs

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.fentanyl.logging.ConnectionLogEntry
import com.fentanyl.logging.ConnectionLogRepository
import com.fentanyl.logging.LogSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

data class LogsUiState(
    val selectedSource: LogSource? = null,
    val entries: List<ConnectionLogEntry> = emptyList(),
    val totalCount: Int = 0
)

/**
 * Exposes connection and request activity logs from [ConnectionLogRepository] newest-first,
 * with optional [LogSource] filtering and a clear action.
 */
class LogsViewModel(
    private val logRepository: ConnectionLogRepository
) : ViewModel() {

    private val selectedSource = MutableStateFlow<LogSource?>(null)

    val uiState: StateFlow<LogsUiState> = combine(
        logRepository.entries,
        selectedSource
    ) { allEntries, source ->
        val filtered = if (source == null) {
            allEntries
        } else {
            allEntries.filter { it.source == source }
        }
        LogsUiState(
            selectedSource = source,
            entries = filtered.asReversed(),
            totalCount = allEntries.size
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = LogsUiState(
            selectedSource = null,
            entries = logRepository.entries.value.asReversed(),
            totalCount = logRepository.entries.value.size
        )
    )

    fun selectSource(source: LogSource?) {
        selectedSource.value = source
    }

    fun clearLogs() {
        logRepository.clear()
    }

    class Factory(
        private val logRepository: ConnectionLogRepository
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return LogsViewModel(logRepository) as T
        }
    }
}
