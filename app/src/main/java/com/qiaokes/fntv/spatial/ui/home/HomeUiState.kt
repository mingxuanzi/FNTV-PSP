package com.qiaokes.fntv.spatial.ui.home

import com.qiaokes.fntv.spatial.domain.model.LibraryRow
import com.qiaokes.fntv.spatial.domain.model.PlayListItem

data class HomeAccount(
    val accountName: String = "",
    val serverName: String = "",
    val serverHost: String = "",
    val offline: Boolean = false,
)

data class HomeUiState(
    val loading: Boolean = false,
    val refreshing: Boolean = false,
    val continueWatching: List<PlayListItem> = emptyList(),
    val libraries: List<LibraryRow> = emptyList(),
    val error: String = "",
    val account: HomeAccount = HomeAccount(),
    val featured: PlayListItem? = null,
) {
    val hasFeed: Boolean
        get() = featured != null || continueWatching.isNotEmpty() || libraries.any { it.items.isNotEmpty() || it.error.isNotBlank() }
}

sealed interface HomeEvent {
    data object Refresh : HomeEvent
    data object Logout : HomeEvent
    data object OpenSearch : HomeEvent
    data class OpenItem(val guid: String) : HomeEvent
    data class OpenLibrary(val guid: String, val title: String) : HomeEvent
    data class PlayContinue(val item: PlayListItem) : HomeEvent
}
