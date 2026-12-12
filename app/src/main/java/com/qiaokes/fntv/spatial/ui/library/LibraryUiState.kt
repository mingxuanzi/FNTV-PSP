package com.qiaokes.fntv.spatial.ui.library

import com.qiaokes.fntv.spatial.domain.model.MediaItem

data class LibraryUiState(
    val title: String = "",
    val guid: String = "",
    val loading: Boolean = true,
    val items: List<MediaItem> = emptyList(),
    val page: Int = 1,
    val pageSize: Int = 42,
    val total: Int = 0,
    val sortColumn: String = "create_time",
    val sortType: String = "DESC",
    val error: String = "",
) {
    val pageCount: Int get() = if (total <= 0) 1 else ((total + pageSize - 1) / pageSize)
    val hasPrevious: Boolean get() = page > 1
    val hasNext: Boolean get() = page < pageCount
}

sealed interface LibraryEvent {
    data object Refresh : LibraryEvent
    data object NextPage : LibraryEvent
    data object PreviousPage : LibraryEvent
    data class SortBy(val column: String) : LibraryEvent
    data object ToggleOrder : LibraryEvent
}
