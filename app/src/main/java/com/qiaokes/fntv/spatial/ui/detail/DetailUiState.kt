package com.qiaokes.fntv.spatial.ui.detail

import com.qiaokes.fntv.spatial.domain.model.Episode
import com.qiaokes.fntv.spatial.domain.model.MediaItem
import com.qiaokes.fntv.spatial.domain.model.MediaSourceOption
import com.qiaokes.fntv.spatial.domain.model.OfflineDownloadTask
import com.qiaokes.fntv.spatial.domain.model.Season

data class DetailUiState(
    val loading: Boolean = true,
    val episodesLoading: Boolean = false,
    val sourcesLoading: Boolean = false,
    val item: MediaItem? = null,
    val seasons: List<Season> = emptyList(),
    val episodes: List<Episode> = emptyList(),
    val selectedSeasonIndex: Int = 0,
    val sources: List<MediaSourceOption> = emptyList(),
    val selectedSourceIndex: Int = 0,
    val sourcesTargetGuid: String = "",
    val isFavorite: Boolean = false,
    val isWatched: Boolean = false,
    val error: String = "",
    val actionMessage: String = "",
    val downloadTasks: List<OfflineDownloadTask> = emptyList(),
    val downloadResolutions: List<String> = emptyList(),
    val downloadResolutionsLoading: Boolean = false,
) {
    val selectedSource: MediaSourceOption?
        get() = sources.getOrNull(selectedSourceIndex) ?: sources.firstOrNull()
}

sealed interface DetailEvent {
    data object Refresh : DetailEvent
    data class SelectSeason(val index: Int) : DetailEvent
    data class SelectSource(val index: Int) : DetailEvent
    data object ToggleFavorite : DetailEvent
    data object ToggleWatched : DetailEvent
    data class Play(val itemGuid: String, val sourceIndex: Int = -1) : DetailEvent
}
