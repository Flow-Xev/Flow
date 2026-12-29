package app.zaid.flow.ui.screens.home.server

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.zaid.flow.data.home.ServerHomeRepository
import app.zaid.flow.data.home.ServerHomeSource
import app.zaid.flow.data.local.PlayerPreferences
import app.zaid.flow.innertube.pages.home.ServerChip
import app.zaid.flow.innertube.pages.home.ServerPage
import app.zaid.flow.innertube.pages.home.ServerSection
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import javax.inject.Inject

sealed interface ServerHomeUiState {
    /** The layout is on its way and there is nothing cached to show meanwhile. */
    data object Loading : ServerHomeUiState

    data class Server(
        val page: ServerPage,
        val isRefreshing: Boolean = false,
        val isLoadingMore: Boolean = false,
        /** The chip whose feed is on screen; null for the server's own selection. */
        val selectedChipId: String? = null,
        /** True while the page on screen is the cached one and the network has not answered yet. */
        val fromCache: Boolean = false,
    ) : ServerHomeUiState

    /** The setting is off: Home is the usual feed. */
    data object Fallback : ServerHomeUiState

    /** The server layout could not be loaded and nothing was cached: Home falls back to the usual feed. */
    data class Error(
        val message: String,
    ) : ServerHomeUiState
}

/**
 * Home as YouTube lays it out. The cached layout paints at once and the network answer replaces it;
 * when the setting is off, or the first load fails with nothing cached, the screen shows the usual feed.
 */
@HiltViewModel
class ServerHomeViewModel
    @Inject
    constructor(
        private val repository: ServerHomeRepository,
        preferences: PlayerPreferences,
    ) : ViewModel() {
        private val source = ServerHomeSource.VIDEO
        private val _state = MutableStateFlow<ServerHomeUiState>(ServerHomeUiState.Fallback)
        val state: StateFlow<ServerHomeUiState> = _state.asStateFlow()

        private var loadJob: Job? = null
        private var moreJob: Job? = null

        /** The unfiltered first page, kept so its chips stay on screen while a chip's feed is shown. */
        private var basePage: ServerPage? = null

        init {
            viewModelScope.launch {
                preferences.serverHomeEnabled.distinctUntilChanged().collect { enabled ->
                    if (enabled) {
                        loadFirst()
                    } else {
                        loadJob?.cancel()
                        moreJob?.cancel()
                        basePage = null
                        _state.value = ServerHomeUiState.Fallback
                    }
                }
            }
        }

        private fun loadFirst() {
            loadJob?.cancel()
            moreJob?.cancel()
            loadJob =
                viewModelScope.launch {
                    val cached = repository.cached(source)
                    _state.value =
                        if (cached != null) {
                            basePage = cached
                            ServerHomeUiState.Server(cached, isRefreshing = true, fromCache = true)
                        } else {
                            ServerHomeUiState.Loading
                        }
                    fetchFirstPage()
                }
        }

        /** Pull-to-refresh and retry: the unfiltered Home again, from the network. */
        fun refresh() {
            when (val current = _state.value) {
                is ServerHomeUiState.Fallback -> {
                    return
                }

                is ServerHomeUiState.Server -> {
                    _state.value = current.copy(isRefreshing = true)
                }

                else -> {
                    _state.value = ServerHomeUiState.Loading
                }
            }
            loadJob?.cancel()
            moreJob?.cancel()
            loadJob = viewModelScope.launch { fetchFirstPage() }
        }

        private suspend fun fetchFirstPage() {
            repository
                .fetch(source)
                .onSuccess { page ->
                    basePage = page
                    _state.value = ServerHomeUiState.Server(page)
                }.onFailure { error ->
                    if (error is CancellationException) throw error
                    val current = _state.value
                    // A layout already on screen (the cached one) stays; only an empty screen falls back.
                    _state.value =
                        if (current is ServerHomeUiState.Server) {
                            current.copy(isRefreshing = false)
                        } else {
                            ServerHomeUiState.Error(error.message ?: error.javaClass.simpleName)
                        }
                }
        }

        /** The next page, when the list nears its end. */
        fun loadMore() {
            val current = _state.value as? ServerHomeUiState.Server ?: return
            if (current.isLoadingMore || current.isRefreshing) return
            val token = current.page.continuation ?: return
            _state.value = current.copy(isLoadingMore = true)
            moreJob =
                viewModelScope.launch {
                    val result = repository.more(source, token, startIndex = current.page.sections.size)
                    val latest = _state.value as? ServerHomeUiState.Server ?: return@launch
                    // A refresh or chip that landed meanwhile owns the screen now.
                    if (latest.page.continuation != token) return@launch
                    _state.value =
                        result.fold(
                            onSuccess = { next ->
                                val seen = latest.page.sections.map { it.stableId }.toSet()
                                latest.copy(
                                    page =
                                        ServerPage(
                                            latest.page.sections + next.sections.filter { it.stableId !in seen },
                                            // Same token again would loop load-more forever.
                                            next.continuation?.takeIf { it != token },
                                        ),
                                    isLoadingMore = false,
                                )
                            },
                            onFailure = { error ->
                                if (error is CancellationException) throw error
                                latest.copy(isLoadingMore = false)
                            },
                        )
                }
        }

        /** A chip's own feed under the same chips; a chip with nowhere to go (All) is the unfiltered Home. */
        fun selectChip(chip: ServerChip) {
            val current = _state.value as? ServerHomeUiState.Server ?: return
            if (current.selectedChipId == chip.id) return
            val base = basePage ?: current.page
            val baseChips = base.sections.filterIsInstance<ServerSection.Chips>()
            if (chip.continuation == null && chip.browseParams == null) {
                loadJob?.cancel()
                moreJob?.cancel()
                _state.value = ServerHomeUiState.Server(base, selectedChipId = chip.id)
                return
            }
            _state.value = current.copy(isRefreshing = true, selectedChipId = chip.id)
            loadJob?.cancel()
            moreJob?.cancel()
            loadJob =
                viewModelScope.launch {
                    repository
                        .chip(source, chip)
                        .onSuccess { page ->
                            val content = page.sections.filterNot { it is ServerSection.Chips }
                            if (content.isEmpty()) {
                                (_state.value as? ServerHomeUiState.Server)?.let {
                                    _state.value = it.copy(isRefreshing = false, selectedChipId = current.selectedChipId)
                                }
                                return@onSuccess
                            }
                            _state.value =
                                ServerHomeUiState.Server(
                                    page = ServerPage(baseChips + content, page.continuation),
                                    selectedChipId = chip.id,
                                )
                        }.onFailure { error ->
                            if (error is CancellationException) throw error
                            (_state.value as? ServerHomeUiState.Server)?.let {
                                _state.value = it.copy(isRefreshing = false, selectedChipId = current.selectedChipId)
                            }
                        }
                }
        }
    }
