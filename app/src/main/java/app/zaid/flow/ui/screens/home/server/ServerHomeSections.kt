package app.zaid.flow.ui.screens.home.server

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.zaid.flow.R
import app.zaid.flow.data.model.Channel
import app.zaid.flow.data.model.Playlist
import app.zaid.flow.data.model.Video
import app.zaid.flow.innertube.pages.home.ServerChip
import app.zaid.flow.innertube.pages.home.ServerSection
import app.zaid.flow.innertube.pages.renderer.FeedItem
import app.zaid.flow.innertube.pages.renderer.distinctKey
import app.zaid.flow.ui.components.layout.flowBottomContentPadding
import app.zaid.flow.ui.components.shared.ChannelAvatarImage
import app.zaid.flow.ui.components.shared.CollectionThumbnail
import app.zaid.flow.ui.components.shared.FlowFeedProgress
import app.zaid.flow.ui.components.shared.FlowFilterChip
import app.zaid.flow.ui.components.shared.MediaShortCard
import app.zaid.flow.ui.components.shared.MediaShortsShelf
import app.zaid.flow.ui.components.shared.ShortCardDefaults
import app.zaid.flow.ui.components.shared.card.MediaVideoCard
import app.zaid.flow.ui.components.shared.card.VideoCardLayout
import app.zaid.flow.ui.components.shared.feedStripCardWidth
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter

/** How close to the end of the list the next page is asked for. */
private const val LOAD_MORE_THRESHOLD = 4
private val SectionHorizontalPadding = 12.dp
private val StripSpacing = 10.dp
private val ChannelAvatarSize = 88.dp
private val ChannelCardWidth = 112.dp

/** Every tap a server section can make; the screen routes each to its destination. */
internal class ServerHomeActions(
    val onVideoClick: (Video) -> Unit,
    val onShortClick: (shelf: List<Video>, tapped: Video) -> Unit,
    val onPlaylistClick: (Playlist) -> Unit,
    val onChannelClick: (Channel) -> Unit,
    val onChipClick: (ServerChip) -> Unit,
)

/**
 * Home in the server's order: one lazy column, each section drawn in the shape the server gave it.
 * Unknown renderers are skipped; pull-to-refresh is the screen's, around this column.
 */
@Composable
internal fun ServerHomeContent(
    state: ServerHomeUiState.Server,
    actions: ServerHomeActions,
    onLoadMore: () -> Unit,
    modifier: Modifier = Modifier,
    listState: LazyListState = rememberLazyListState(),
) {
    val currentOnLoadMore by rememberUpdatedState(onLoadMore)
    LaunchedEffect(listState) {
        snapshotFlow {
            val info = listState.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull()?.index ?: 0
            info.totalItemsCount > 0 && last >= info.totalItemsCount - LOAD_MORE_THRESHOLD
        }.distinctUntilChanged()
            .filter { it }
            .collect { currentOnLoadMore() }
    }

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val stripCardWidth = feedStripCardWidth(maxWidth)
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = flowBottomContentPadding()),
        ) {
            state.page.sections.forEach { section ->
                serverSection(
                    section = section,
                    selectedChipId = state.selectedChipId,
                    stripCardWidth = stripCardWidth,
                    actions = actions,
                )
            }
            if (state.isLoadingMore) {
                item(key = "server_home_loading_more", contentType = "progress") {
                    FlowFeedProgress()
                }
            }
        }
    }
}

private fun LazyListScope.serverSection(
    section: ServerSection,
    selectedChipId: String?,
    stripCardWidth: Dp,
    actions: ServerHomeActions,
) {
    when (section) {
        is ServerSection.Chips -> {
            item(key = section.stableId, contentType = "chips") {
                ServerChipsRow(section.chips, selectedChipId, actions.onChipClick)
            }
        }

        is ServerSection.Shelf -> {
            item(key = section.stableId, contentType = "shelf") {
                ServerShelfRow(section.title, section.subtitle, section.items, stripCardWidth, actions)
            }
        }

        is ServerSection.ShortsRow -> {
            item(key = section.stableId, contentType = "shorts") {
                val shorts = remember(section.items) { section.items.map { it.video } }
                MediaShortsShelf(
                    shorts = shorts,
                    onShortClick = actions.onShortClick,
                    title = section.title ?: stringResource(R.string.server_home_shorts_title),
                    modifier = Modifier.padding(vertical = 4.dp),
                )
            }
        }

        is ServerSection.Grid -> {
            section.title?.let { title ->
                item(key = "${section.stableId}/title", contentType = "title") { SectionTitle(title) }
            }
            items(
                items = section.items,
                key = { "${section.stableId}/${it.distinctKey()}" },
                contentType = { it.contentType() },
            ) { item ->
                ServerGridItem(item, actions)
            }
        }

        is ServerSection.ListSection -> {
            section.title?.let { title ->
                item(key = "${section.stableId}/title", contentType = "title") { SectionTitle(title) }
            }
            items(
                items = section.items,
                key = { "${section.stableId}/${it.distinctKey()}" },
                contentType = { "list_${it.contentType()}" },
            ) { item ->
                ServerListItem(item, actions)
            }
        }

        is ServerSection.Unknown -> {
            Unit
        }
    }
}

private fun FeedItem.contentType(): String =
    when (this) {
        is FeedItem.VideoItem -> "video"
        is FeedItem.ShortItem -> "short"
        is FeedItem.PlaylistItem -> "playlist"
        is FeedItem.RelatedChannelItem -> "channel"
        is FeedItem.PostItem -> "post"
    }

@Composable
private fun SectionTitle(
    title: String,
    subtitle: String? = null,
) {
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = SectionHorizontalPadding, vertical = 8.dp)) {
        subtitle?.let {
            Text(
                text = it,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ServerChipsRow(
    chips: List<ServerChip>,
    selectedChipId: String?,
    onChipClick: (ServerChip) -> Unit,
) {
    val selected = selectedChipId ?: chips.firstOrNull { it.selected }?.id ?: chips.firstOrNull()?.id
    LazyRow(
        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
        contentPadding = PaddingValues(horizontal = SectionHorizontalPadding),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(chips, key = { it.id }) { chip ->
            FlowFilterChip(
                label = chip.text,
                selected = chip.id == selected,
                onClick = { onChipClick(chip) },
            )
        }
    }
}

@Composable
private fun ServerShelfRow(
    title: String?,
    subtitle: String?,
    items: List<FeedItem>,
    cardWidth: Dp,
    actions: ServerHomeActions,
) {
    val shorts = remember(items) { items.filterIsInstance<FeedItem.ShortItem>().map { it.video } }
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        title?.let { SectionTitle(it, subtitle) }
        LazyRow(
            contentPadding = PaddingValues(horizontal = SectionHorizontalPadding),
            horizontalArrangement = Arrangement.spacedBy(StripSpacing),
        ) {
            items(items, key = { it.distinctKey() }) { item ->
                when (item) {
                    is FeedItem.VideoItem -> {
                        MediaVideoCard(
                            video = item.video,
                            onClick = { actions.onVideoClick(item.video) },
                            layout = VideoCardLayout.Stacked,
                            useInternalPadding = false,
                            modifier = Modifier.width(cardWidth),
                        )
                    }

                    is FeedItem.ShortItem -> {
                        MediaShortCard(
                            video = item.video,
                            onClick = { actions.onShortClick(shorts, item.video) },
                        )
                    }

                    is FeedItem.PlaylistItem -> {
                        PlaylistCard(item.playlist, cardWidth, onClick = { actions.onPlaylistClick(item.playlist) })
                    }

                    is FeedItem.RelatedChannelItem -> {
                        ChannelCard(item.channel, onClick = { actions.onChannelClick(item.channel) })
                    }

                    is FeedItem.PostItem -> {
                        Unit
                    }
                }
            }
        }
    }
}

/** youtube.com's Home grid on a phone: full-width 16:9 cards with the duration badge and channel avatar. */
@Composable
private fun ServerGridItem(
    item: FeedItem,
    actions: ServerHomeActions,
) {
    when (item) {
        is FeedItem.VideoItem -> {
            MediaVideoCard(
                video = item.video,
                onClick = { actions.onVideoClick(item.video) },
                layout = VideoCardLayout.Stacked,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        is FeedItem.ShortItem -> {
            MediaShortCard(
                video = item.video,
                onClick = { actions.onShortClick(listOf(item.video), item.video) },
                modifier = Modifier.padding(horizontal = SectionHorizontalPadding, vertical = 4.dp).width(ShortCardDefaults.MinWidth),
            )
        }

        else -> {
            ServerListItem(item, actions)
        }
    }
}

/** A compact row: a video beside its thumbnail, a playlist beside its cover, a channel beside its avatar. */
@Composable
private fun ServerListItem(
    item: FeedItem,
    actions: ServerHomeActions,
) {
    when (item) {
        is FeedItem.VideoItem -> {
            MediaVideoCard(
                video = item.video,
                onClick = { actions.onVideoClick(item.video) },
                layout = VideoCardLayout.Row,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        is FeedItem.ShortItem -> {
            MediaVideoCard(
                video = item.video,
                onClick = { actions.onShortClick(listOf(item.video), item.video) },
                layout = VideoCardLayout.Row,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        is FeedItem.PlaylistItem -> {
            CompactRow(
                title = item.playlist.name,
                subtitle = item.playlist.description,
                onClick = { actions.onPlaylistClick(item.playlist) },
            ) {
                CollectionThumbnail(thumbnailUrl = item.playlist.thumbnailUrl)
            }
        }

        is FeedItem.RelatedChannelItem -> {
            CompactRow(
                title = item.channel.name,
                subtitle = item.channel.handle,
                onClick = { actions.onChannelClick(item.channel) },
            ) {
                ChannelAvatarImage(
                    url = item.channel.thumbnailUrl,
                    contentDescription = item.channel.name,
                    modifier = Modifier.size(48.dp).clip(CircleShape),
                )
            }
        }

        is FeedItem.PostItem -> {
            Unit
        }
    }
}

@Composable
private fun CompactRow(
    title: String,
    subtitle: String,
    onClick: () -> Unit,
    leading: @Composable () -> Unit,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .clickable(onClick = onClick)
                .padding(horizontal = SectionHorizontalPadding, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        leading()
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (subtitle.isNotBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun PlaylistCard(
    playlist: Playlist,
    width: Dp,
    onClick: () -> Unit,
) {
    Column(modifier = Modifier.width(width).clickable(onClick = onClick)) {
        CollectionThumbnail(thumbnailUrl = playlist.thumbnailUrl, width = width, shape = MaterialTheme.shapes.medium)
        Text(
            text = playlist.name,
            style = MaterialTheme.typography.titleSmall,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 8.dp),
        )
        if (playlist.description.isNotBlank()) {
            Text(
                text = playlist.description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun ChannelCard(
    channel: Channel,
    onClick: () -> Unit,
) {
    Column(
        modifier = Modifier.width(ChannelCardWidth).clickable(onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        ChannelAvatarImage(
            url = channel.thumbnailUrl,
            contentDescription = channel.name,
            modifier = Modifier.size(ChannelAvatarSize).clip(CircleShape),
        )
        Text(
            text = channel.name,
            style = MaterialTheme.typography.titleSmall,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 8.dp),
        )
    }
}
