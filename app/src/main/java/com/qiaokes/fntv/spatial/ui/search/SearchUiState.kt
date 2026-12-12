package com.qiaokes.fntv.spatial.ui.search

import com.qiaokes.fntv.spatial.domain.model.MediaItem

data class SearchUiState(
    val query: String = "",
    val loading: Boolean = false,
    val searched: Boolean = false,
    val results: List<MediaItem> = emptyList(),
    val error: String = "",
)

sealed interface SearchEvent {
    data class QueryChanged(val value: String) : SearchEvent
    data object Submit : SearchEvent
    data object Clear : SearchEvent
}
