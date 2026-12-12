package com.qiaokes.fntv.spatial.ui.detail

import com.qiaokes.fntv.spatial.domain.model.Episode
import com.qiaokes.fntv.spatial.domain.model.MediaItem
import com.qiaokes.fntv.spatial.domain.model.Season

data class DetailUiState(
    val loading: Boolean = true,
    val episodesLoading: Boolean = false,
    val item: MediaItem? = null,
    val seasons: List<Season> = emptyList(),
    val episodes: List<Episode> = emptyList(),
    val selectedSeasonIndex: Int = 0,
    val isFavorite: Boolean = false,
    val isWatched: Boolean = false,
    val error: String = "",
    val actionMessage: String = "",
)

sealed interface DetailEvent {
    data object Refresh : DetailEvent
    data class SelectSeason(val index: Int) : DetailEvent
    data object ToggleFavorite : DetailEvent
    data object ToggleWatched : DetailEvent
    data class Play(val itemGuid: String) : DetailEvent
}
