package com.qiaokes.fntv.spatial.ui.home

import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.qiaokes.fntv.spatial.data.repository.BrowseRepository
import com.qiaokes.fntv.spatial.data.repository.DemoCatalog
import com.qiaokes.fntv.spatial.data.repository.PosterRequest
import com.qiaokes.fntv.spatial.domain.usecase.loadPreviews
import com.qiaokes.fntv.spatial.domain.usecase.retainRows
import com.qiaokes.fntv.spatial.platform.AppGraph
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

class HomeViewModel(
    private val repository: BrowseRepository,
) : ViewModel() {
    private val _state = MutableStateFlow(HomeUiState())
    val state: StateFlow<HomeUiState> = _state.asStateFlow()
    private var loadJob: Job? = null

    init {
        val samples = repository as? DemoCatalog
        val account = if (samples == null) AppGraph.currentAccount() else null
        Log.d(TAG, "init signedIn=${account != null} api=${AppGraph.authRepository.currentApi() != null}")
        _state.value = HomeUiState(
            account = HomeAccount(
                offline = samples != null,
                accountName = account?.account.orEmpty(),
                serverName = account?.serverName.orEmpty(),
                serverHost = account?.domain.orEmpty(),
            ),
            featured = samples?.featured,
        )
        if (samples == null) load() else observeSamples(samples)
    }

    private fun observeSamples(samples: DemoCatalog) {
        viewModelScope.launch { samples.changes.collect { load(refresh = true) } }
        val player = AppGraph.playerController
        viewModelScope.launch {
            var lastId = ""
            var lastSecond = -1
            player.progress.collect { progress ->
                val plan = player.state.value.plan ?: return@collect
                if (!plan.isDemo) return@collect
                val second = (progress.positionMs / 1000L).toInt()
                if (second <= 0 || (lastId == plan.itemGuid && lastSecond == second)) return@collect
                lastId = plan.itemGuid
                lastSecond = second
                samples.recordPosition(plan.itemGuid, second)
                val history = samples.continueWatching()
                _state.update { it.copy(continueWatching = history) }
            }
        }
    }

    fun dispatch(event: HomeEvent) {
        when (event) {
            HomeEvent.Refresh -> load(refresh = true)
            HomeEvent.Logout -> {
                if (repository is DemoCatalog) return
                loadJob?.cancel()
                viewModelScope.launch(Dispatchers.IO) { AppGraph.authRepository.logout() }
            }
            else -> Unit
        }
    }

    fun load(refresh: Boolean = false) {
        if (_state.value.loading && !refresh) return
        loadJob?.cancel()
        Log.d(TAG, "load start refresh=$refresh api=${AppGraph.authRepository.currentApi() != null}")
        _state.update { it.copy(loading = true, refreshing = refresh, error = "") }
        val posters = AppGraph.posters
        loadJob = viewModelScope.launch {
            val started = SystemClock.elapsedRealtime()
            fun warm(requests: List<PosterRequest>, firstScreen: Boolean = false) {
                if (posters == null || requests.isEmpty()) return
                launch(Dispatchers.Default) {
                    val before = SystemClock.elapsedRealtime()
                    posters.prefetch(requests, firstScreen)
                    if (AppGraph.debugBuild) {
                        val now = SystemClock.elapsedRealtime()
                        val ready = requests.count { posters.cached(it) != null }
                        Log.i(TAG, "preload ready=$ready/${requests.size} images=${now - before}ms fromLoad=${now - started}ms")
                    }
                }
            }

            var timedOut = false
            suspend fun <T> fetch(name: String, block: suspend () -> List<T>): List<T>? {
                return try {
                    withTimeoutOrNull(25_000) { withContext(Dispatchers.IO) { block() } }
                        .also { if (it == null) timedOut = true }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: Exception) {
                    Log.w(TAG, "$name failed", error)
                    null
                }
            }

            // History and libraries can each start painting while the other request is pending.
            val history = launch history@{
                val items = fetch("continueWatching") {
                    // Start decoding as soon as the response arrives, even if the UI is busy.
                    repository.continueWatching().also { warm(it.firstImages(), firstScreen = true) }
                } ?: return@history
                _state.update { it.copy(continueWatching = items) }
            }
            val libraries = fetch("libraries", repository::libraries)
            if (libraries != null) {
                val rows = libraries.retainRows(_state.value.libraries)
                _state.update { it.copy(libraries = rows) }
                var warmed = false
                loadPreviews(
                    rows = rows,
                    fetch = { library ->
                        withContext(Dispatchers.IO) {
                            repository.library(library.guid, page = 1, pageSize = 16).list
                        }
                    },
                    publish = { ready ->
                        if (!warmed) {
                            ready.firstOrNull { it.items.isNotEmpty() }?.let { first ->
                                warmed = true
                                warm(first.firstPosters())
                            }
                        }
                        _state.update { it.copy(libraries = ready) }
                    },
                )
            }
            history.join()
            val state = _state.value
            Log.d(TAG, "load fetched continue=${state.continueWatching.size} libraries=${state.libraries.size}")
            _state.update { current ->
                current.copy(
                    loading = false,
                    refreshing = false,
                    error = when {
                        current.hasFeed || current.libraries.isNotEmpty() -> ""
                        timedOut -> "加载超时，请检查服务器连接后重试。"
                        else -> "没有获取到媒体库。请检查服务器地址、账号权限与网络连接。"
                    },
                )
            }
        }
    }

    companion object {
        private const val TAG = "HomeViewModel"
        val Factory: ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return HomeViewModel(AppGraph.browseRepository) as T
            }
        }
    }
}
