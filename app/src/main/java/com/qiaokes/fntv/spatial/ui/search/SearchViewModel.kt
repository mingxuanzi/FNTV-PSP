package com.qiaokes.fntv.spatial.ui.search

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.qiaokes.fntv.spatial.data.repository.BrowseRepository
import com.qiaokes.fntv.spatial.platform.AppGraph
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SearchViewModel(
    private val repository: BrowseRepository,
) : ViewModel() {
    private val _state = MutableStateFlow(SearchUiState())
    val state: StateFlow<SearchUiState> = _state.asStateFlow()
    private var searchJob: Job? = null

    fun dispatch(event: SearchEvent) {
        when (event) {
            is SearchEvent.QueryChanged -> _state.value = _state.value.copy(query = event.value, error = "")
            SearchEvent.Submit -> search()
            SearchEvent.Clear -> {
                searchJob?.cancel()
                _state.value = SearchUiState()
            }
        }
    }

    private fun search() {
        val query = _state.value.query.trim()
        if (query.isBlank()) return
        searchJob?.cancel()
        _state.value = _state.value.copy(loading = true, searched = true, error = "")
        searchJob = viewModelScope.launch {
            try {
                val results = withContext(Dispatchers.IO) { repository.search(query) }
                _state.value = _state.value.copy(loading = false, results = results, error = "")
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Throwable) {
                _state.value = _state.value.copy(
                    loading = false,
                    results = emptyList(),
                    error = error.message ?: "搜索失败",
                )
            }
        }
    }

    companion object {
        val Factory: ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return SearchViewModel(AppGraph.browseRepository) as T
            }
        }
    }
}
