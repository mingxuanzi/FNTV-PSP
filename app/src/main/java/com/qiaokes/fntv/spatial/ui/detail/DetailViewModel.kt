package com.qiaokes.fntv.spatial.ui.detail

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.qiaokes.fntv.spatial.data.download.FntvOfflineDownloadResolver
import com.qiaokes.fntv.spatial.data.repository.MediaRepository
import com.qiaokes.fntv.spatial.data.repository.MediaSourceCatalog
import com.qiaokes.fntv.spatial.domain.model.MediaType
import com.qiaokes.fntv.spatial.domain.model.OfflineDownloadRequest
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
    private val repository: MediaRepository,
    private val guid: String,
) : ViewModel() {
    private val _state = MutableStateFlow(DetailUiState())
    val state: StateFlow<DetailUiState> = _state.asStateFlow()
    private var loadJob: Job? = null
    private var seasonJob: Job? = null
    private var sourceJob: Job? = null

    init {
        viewModelScope.launch {
            AppGraph.offlineDownloads.state.collect { tasks ->
                _state.value = _state.value.copy(downloadTasks = tasks)
            }
        }
        AppGraph.offlineDownloads.refreshDiskStatus()
        load()
    }

    fun dispatch(event: DetailEvent) {
        when (event) {
            DetailEvent.Refresh -> load()
            is DetailEvent.SelectSeason -> selectSeason(event.index)
            is DetailEvent.SelectSource -> selectSource(event.index)
            DetailEvent.ToggleFavorite -> toggleFavorite()
            DetailEvent.ToggleWatched -> toggleWatched()
            is DetailEvent.Play -> Unit
        }
    }

    private fun load() {
        loadJob?.cancel()
        seasonJob?.cancel()
        sourceJob?.cancel()
        _state.value = _state.value.copy(
            loading = true,
            error = "",
            sources = emptyList(),
            selectedSourceIndex = 0,
            sourcesTargetGuid = "",
        )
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
                    else -> loadSources(item.guid)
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
                episodes.firstOrNull()?.guid?.let { loadSources(it) }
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
            episodes.firstOrNull()?.guid?.let { loadSources(it) }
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

    private fun loadSources(targetGuid: String) {
        if (targetGuid.isBlank()) return
        sourceJob?.cancel()
        _state.value = _state.value.copy(sourcesLoading = true, sourcesTargetGuid = targetGuid)
        sourceJob = viewModelScope.launch {
            val sources = withContext(Dispatchers.IO) {
                runCatching { repository.streamSources(targetGuid) }.getOrDefault(emptyList())
            }
            if (_state.value.sourcesTargetGuid != targetGuid) return@launch
            val defaultIndex = MediaSourceCatalog.pickDefaultSourceIndex(sources)
            _state.value = _state.value.copy(
                sourcesLoading = false,
                sources = sources,
                selectedSourceIndex = defaultIndex,
            )
        }
    }

    private fun selectSource(index: Int) {
        val current = _state.value
        if (index !in current.sources.indices) return
        _state.value = current.copy(selectedSourceIndex = index)
    }

    fun loadDownloadResolutions(targetGuid: String) {
        if (targetGuid.isBlank() || _state.value.downloadResolutionsLoading) return
        _state.value = _state.value.copy(downloadResolutionsLoading = true)
        viewModelScope.launch {
            val resolutions = withContext(Dispatchers.IO) {
                runCatching {
                    AppGraph.authRepository.currentApi()?.getDownloadResolutions(targetGuid)
                }.getOrNull().orEmpty()
            }
            _state.value = _state.value.copy(
                downloadResolutionsLoading = false,
                downloadResolutions = FntvOfflineDownloadResolver.displayResolutions(resolutions),
            )
        }
    }

    fun enqueueDownloads(requests: List<OfflineDownloadRequest>) {
        if (requests.isEmpty()) return
        val owner = AppGraph.offlineDownloads.currentOwnerKey()
        val prepared = if (owner.isBlank()) {
            requests
        } else {
            requests.map { request ->
                if (request.ownerKey.isBlank()) request.copy(ownerKey = owner) else request
            }
        }
        AppGraph.offlineDownloads.enqueue(prepared)
        _state.value = _state.value.copy(
            actionMessage = "已添加下载（${prepared.size} 项）",
        )
    }

    fun clearActionMessage() {
        _state.value = _state.value.copy(actionMessage = "")
    }

    fun firstPlayableGuid(): String? {
        val state = _state.value
        val item = state.item ?: return null
        return when (item.type) {
            MediaType.TV, MediaType.SEASON -> state.episodes.firstOrNull()?.guid ?: item.guid
            else -> item.guid
        }
    }

    fun firstPlayableSourceIndex(targetGuid: String): Int {
        val current = _state.value
        return if (current.sourcesTargetGuid == targetGuid && current.sources.isNotEmpty()) {
            current.selectedSourceIndex.coerceIn(0, current.sources.lastIndex)
        } else {
            -1
        }
    }

    companion object {
        fun factory(guid: String): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return DetailViewModel(AppGraph.mediaRepository, guid) as T
            }
        }
    }
}
