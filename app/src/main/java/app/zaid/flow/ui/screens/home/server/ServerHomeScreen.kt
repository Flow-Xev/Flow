package app.zaid.flow.ui.screens.home.server

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import app.zaid.flow.innertube.pages.renderer.FeedShelf

/**
 * Server-order home shell. Caller renders shelves with existing
 * FeedShelfSections and supplies legacy HomeScreen as fallback.
 */
@Composable
fun ServerHomeScreen(
    viewModel: ServerHomeViewModel,
    fallback: @Composable () -> Unit,
    content: @Composable (List<FeedShelf>) -> Unit,
    modifier: Modifier = Modifier,
) {
    LaunchedEffect(Unit) { viewModel.load() }
    val state by viewModel.state.collectAsState()
    when {
        state.page != null -> content(state.page!!.sections.toFeedShelves())
        state.isLoading -> Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
        else -> fallback()
    }
}
