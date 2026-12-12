package com.qiaokes.fntv.spatial.ui.detail

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.qiaokes.fntv.spatial.data.repository.BrowseRepository
import com.qiaokes.fntv.spatial.domain.model.MediaType
import com.qiaokes.fntv.spatial.platform.AppGraph
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class DetailViewModel(
    private val repository: BrowseRepository,
    private val guid: String,
) : ViewModel() {
    private val _state = MutableStateFlow(DetailUiState())
    val state: StateFlow<DetailUiState> = _state.asStateFlow()
    private var loadJob: Job? = null
    private var seasonJob: Job? = null

    init {
        load()
    }

    fun dispatch(event: DetailEvent) {
        when (event) {
            DetailEvent.Refresh -> load()
            is DetailEvent.SelectSeason -> selectSeason(event.index)
            DetailEvent.ToggleFavorite -> toggleFavorite()
            DetailEvent.ToggleWatched -> toggleWatched()
            is DetailEvent.Play -> Unit
        }
    }

    private fun load() {
        loadJob?.cancel()
        seasonJob?.cancel()
        _state.value = _state.value.copy(loading = true, error = "")
        loadJob = viewModelScope.launch {
            try {
                val item = withContext(Dispatchers.IO) { repository.detail(guid) }
                if (item == null) {
                    _state.value = _state.value.copy(loading = false, error = "找不到该媒体")
                    return@launch
                }
                _state.value = _state.value.copy(
                    loading = false,
                    item = item,
                    isFavorite = item.isFavorite,
                    isWatched = item.watched,
                    error = "",
                )
                when (item.type) {
                    MediaType.TV -> loadSeasons(item.guid)
                    MediaType.SEASON -> loadEpisodes(item.guid)
                    else -> Unit
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Throwable) {
                _state.value = _state.value.copy(
                    loading = false,
                    error = error.message ?: "加载详情失败",
                )
            }
        }
    }

    private suspend fun loadSeasons(tvGuid: String) {
        try {
            val seasons = withContext(Dispatchers.IO) { repository.seasons(tvGuid) }
            _state.value = _state.value.copy(seasons = seasons)
            if (seasons.isNotEmpty()) {
                val preferred = seasons.indexOfFirst { it.seasonNumber == _state.value.item?.seasonNumber }
                    .let { if (it >= 0) it else 0 }
                selectSeason(preferred)
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Throwable) {
            _state.value = _state.value.copy(error = error.message ?: "加载季失败")
        }
    }

    private fun selectSeason(index: Int) {
        val season = _state.value.seasons.getOrNull(index) ?: return
        seasonJob?.cancel()
        _state.value = _state.value.copy(selectedSeasonIndex = index, episodesLoading = true)
        seasonJob = viewModelScope.launch {
            try {
                val episodes = withContext(Dispatchers.IO) { repository.episodes(season.guid) }
                _state.value = _state.value.copy(
                    episodesLoading = false,
                    episodes = episodes,
                    error = "",
                )
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Throwable) {
                _state.value = _state.value.copy(
                    episodesLoading = false,
                    error = error.message ?: "加载剧集失败",
                )
            }
        }
    }

    private suspend fun loadEpisodes(seasonGuid: String) {
        _state.value = _state.value.copy(episodesLoading = true)
        try {
            val episodes = withContext(Dispatchers.IO) { repository.episodes(seasonGuid) }
            _state.value = _state.value.copy(episodesLoading = false, episodes = episodes)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Throwable) {
            _state.value = _state.value.copy(episodesLoading = false, error = error.message ?: "加载剧集失败")
        }
    }

    private fun toggleFavorite() {
        val item = _state.value.item ?: return
        val target = !_state.value.isFavorite
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching { repository.setFavorite(item.guid, target) }.getOrDefault(false)
            }
            if (ok) {
                _state.value = _state.value.copy(
                    isFavorite = target,
                    actionMessage = if (target) "已加入收藏" else "已取消收藏",
                )
            }
        }
    }

    private fun toggleWatched() {
        val item = _state.value.item ?: return
        val target = !_state.value.isWatched
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching { repository.setWatched(item.guid, target) }.getOrDefault(false)
            }
            if (ok) {
                _state.value = _state.value.copy(
                    isWatched = target,
                    actionMessage = if (target) "已标记为看过" else "已标记为未看",
                )
            }
        }
    }

    fun firstPlayableGuid(): String? {
        val state = _state.value
        val item = state.item ?: return null
        return when (item.type) {
            MediaType.TV, MediaType.SEASON -> state.episodes.firstOrNull()?.guid
            else -> item.guid
        }
    }

    companion object {
        fun factory(guid: String): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return DetailViewModel(AppGraph.browseRepository, guid) as T
            }
        }
    }
}
