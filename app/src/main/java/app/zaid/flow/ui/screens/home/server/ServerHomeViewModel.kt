package app.zaid.flow.ui.screens.home.server

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.zaid.flow.data.serverlayout.ServerLayoutRepository
import app.zaid.flow.data.serverlayout.ServerPage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class ServerHomeUiState(
    val page: ServerPage? = null,
    val isLoading: Boolean = true,
    val isRefreshing: Boolean = false,
    val error: String? = null,
) { val isFallback: Boolean get() = !isLoading && page == null }

class ServerHomeViewModel(private val repository: ServerLayoutRepository) : ViewModel() {
    private val _state = MutableStateFlow(ServerHomeUiState(page = repository.cachedPage()))
    val state: StateFlow<ServerHomeUiState> = _state.asStateFlow()
    fun load(browseId: String = ServerLayoutRepository.VIDEO_HOME) {
        viewModelScope.launch {
            _state.update { it.copy(isLoading = it.page == null, isRefreshing = it.page != null, error = null) }
            val fresh = repository.fetchPage(browseId)
            _state.update {
                if (fresh != null) ServerHomeUiState(page = fresh, isLoading = false)
                else it.copy(isLoading = false, isRefreshing = false, error = if (it.page == null) "fallback" else null)
            }
        }
    }
    fun refresh() = load()
}
