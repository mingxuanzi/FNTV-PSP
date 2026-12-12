package com.qiaokes.fntv.spatial.ui.library

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.qiaokes.fntv.spatial.data.repository.BrowseRepository
import com.qiaokes.fntv.spatial.data.repository.DemoCatalog
import com.qiaokes.fntv.spatial.platform.AppGraph
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class LibraryViewModel(
    private val repository: BrowseRepository,
    private val guid: String,
    private val title: String,
    private val ancestorGuid: String = "",
    private val isFolder: Boolean = false,
) : ViewModel() {
    private val _state = MutableStateFlow(
        LibraryUiState(guid = guid, title = title, loading = true),
    )
    val state: StateFlow<LibraryUiState> = _state.asStateFlow()
    private var loadJob: Job? = null

    init {
        if (repository is DemoCatalog) {
            viewModelScope.launch { repository.changes.collect { load(1) } }
        } else {
            load(1)
        }
    }

    fun dispatch(event: LibraryEvent) {
        when (event) {
            LibraryEvent.Refresh -> load(_state.value.page)
            LibraryEvent.NextPage -> if (_state.value.hasNext) load(_state.value.page + 1)
            LibraryEvent.PreviousPage -> if (_state.value.hasPrevious) load(_state.value.page - 1)
            is LibraryEvent.SortBy -> {
                if (_state.value.sortColumn == event.column) return
                _state.value = _state.value.copy(sortColumn = event.column)
                load(1)
            }
            LibraryEvent.ToggleOrder -> {
                _state.value = _state.value.copy(
                    sortType = if (_state.value.sortType == "DESC") "ASC" else "DESC",
                )
                load(1)
            }
        }
    }

    private fun load(page: Int) {
        loadJob?.cancel()
        val sortColumn = _state.value.sortColumn
        val sortType = _state.value.sortType
        val pageSize = _state.value.pageSize
        _state.value = _state.value.copy(loading = true, error = "", page = page)
        loadJob = viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    // fnOS groups multi-file VR movies into a virtual folder and
                    // only returns its files when the request keeps the media-db
                    // root as ancestor_guid plus the folder as parent_guid.
                    val rootGuid = ancestorGuid.ifBlank { guid }
                    val folderGuid = if (isFolder && rootGuid != guid) guid else ""
                    repository.library(
                        guid = if (isFolder) rootGuid else guid,
                        page = page,
                        pageSize = pageSize,
                        sortColumn = sortColumn,
                        sortType = sortType,
                        // Inside a folder grouped files must be shown as-is,
                        // matching the official web client's folder page.
                        excludeGroupedVideo = !isFolder,
                        parentGuid = folderGuid,
                    )
                }
                _state.value = _state.value.copy(
                    loading = false,
                    items = result.list,
                    total = result.total,
                    error = "",
                )
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Throwable) {
                _state.value = _state.value.copy(
                    loading = false,
                    error = error.message ?: "加载媒体库失败",
                )
            }
        }
    }

    companion object {
        fun factory(
            guid: String,
            title: String,
            ancestorGuid: String = "",
            isFolder: Boolean = false,
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return LibraryViewModel(
                    AppGraph.browseRepository,
                    guid,
                    title,
                    ancestorGuid,
                    isFolder,
                ) as T
            }
        }
    }
}
