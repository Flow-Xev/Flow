package app.zaid.flow.innertube.pages.home

import app.zaid.flow.data.model.Channel
import app.zaid.flow.data.model.Playlist
import app.zaid.flow.data.model.Video
import app.zaid.flow.innertube.pages.arrayOrNull
import app.zaid.flow.innertube.pages.objectOrNull
import app.zaid.flow.innertube.pages.renderer.FeedItem
import app.zaid.flow.innertube.pages.renderer.FeedItemOwner
import app.zaid.flow.innertube.pages.renderer.FeedShelfStyle
import app.zaid.flow.innertube.pages.renderer.distinctKey
import app.zaid.flow.innertube.pages.renderer.forEachObject
import app.zaid.flow.innertube.pages.renderer.largestImageUrl
import app.zaid.flow.innertube.pages.renderer.parseDurationText
import app.zaid.flow.innertube.pages.renderer.toFeedItem
import app.zaid.flow.innertube.pages.renderer.toFeedShelf
import app.zaid.flow.innertube.pages.stringOrNull
import app.zaid.flow.innertube.pages.youtubeText
import app.zaid.flow.utils.ThumbnailUrlResolver
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Reads a Home browse answer (youtube.com's `FEwhat_to_watch` or YouTube Music's `FEmusic_home`),
 * first page or continuation, into [ServerPage] sections in the order the server sent them.
 *
 * Items go through the same [toFeedItem] registry (and [toFeedShelf] for the shelf containers) the
 * channel, search and explore pages use; only YouTube Music's two item renderers, which nothing else
 * in the app reads as raw JSON, are parsed here.
 *
 * [startIndex] offsets the position part of every [ServerSection.stableId], so a continuation's
 * sections never collide with the page they are appended to.
 */
internal fun JsonElement.toServerPage(
    owner: FeedItemOwner = FeedItemOwner(),
    startIndex: Int = 0,
): ServerPage = ServerLayoutParser(owner, startIndex).parse(this)

private class ServerLayoutParser(
    private val owner: FeedItemOwner,
    startIndex: Int,
) {
    private val sections = mutableListOf<ServerSection>()
    private val pendingGrid = mutableListOf<FeedItem>()
    private val usedIds = HashSet<String>()
    private var index = startIndex
    private var continuation: String? = null

    fun parse(root: JsonElement): ServerPage {
        val node = root.objectOrNull() ?: return ServerPage(emptyList())
        tabContent(node)?.let { content ->
            content["richGridRenderer"].objectOrNull()?.let(::walkRichGrid)
            content["sectionListRenderer"].objectOrNull()?.let(::walkSectionList)
        }
        continuationEntries(node).forEach(::walkEntry)
        node["continuationContents"]
            .objectOrNull()
            ?.let { contents ->
                contents["sectionListContinuation"].objectOrNull()?.let(::walkSectionList)
                contents["richGridContinuation"].objectOrNull()?.let(::walkRichGrid)
            }
        flushGrid()
        return ServerPage(sections = sections.toList(), continuation = continuation)
    }

    /** The selected tab's content, or the first tab that has one. */
    private fun tabContent(root: JsonObject): JsonObject? {
        val browse =
            root["contents"].objectOrNull()?.let {
                it["twoColumnBrowseResultsRenderer"].objectOrNull()
                    ?: it["singleColumnBrowseResultsRenderer"].objectOrNull()
            } ?: return null
        val tabs =
            browse["tabs"]
                .arrayOrNull()
                .orEmpty()
                .mapNotNull { it.objectOrNull()?.get("tabRenderer").objectOrNull() }
        val tab =
            tabs.firstOrNull { it["selected"].stringOrNull() == "true" && it["content"] != null }
                ?: tabs.firstOrNull { it["content"] != null }
        return tab?.get("content").objectOrNull()
    }

    /** youtube.com's continuation and chip answers carry their items as commands, not as a page. */
    private fun continuationEntries(root: JsonObject): List<JsonElement> =
        listOf("onResponseReceivedActions", "onResponseReceivedCommands", "onResponseReceivedEndpoints")
            .flatMap { root[it].arrayOrNull().orEmpty() }
            .flatMap { action ->
                val command = action.objectOrNull() ?: return@flatMap emptyList<JsonElement>()
                (
                    command["appendContinuationItemsAction"].objectOrNull()
                        ?: command["reloadContinuationItemsCommand"].objectOrNull()
                )?.get("continuationItems").arrayOrNull().orEmpty()
            }

    private fun walkRichGrid(grid: JsonObject) {
        grid["header"].objectOrNull()?.let(::walkEntry)
        grid["contents"].arrayOrNull().orEmpty().forEach(::walkEntry)
    }

    private fun walkSectionList(list: JsonObject) {
        list["header"].objectOrNull()?.let(::walkEntry)
        list["contents"].arrayOrNull().orEmpty().forEach(::walkEntry)
        list["continuations"].nextContinuation()?.let { continuation = it }
    }

    private fun walkEntry(entry: JsonElement) {
        val node = entry.objectOrNull() ?: return
        when {
            node["richItemRenderer"] != null -> {
                node.toFeedItem(owner)?.let(pendingGrid::add)
            }

            node["continuationItemRenderer"] != null -> {
                node["continuationItemRenderer"].continuationToken()?.let { continuation = it }
            }

            node["richSectionRenderer"] != null -> {
                node["richSectionRenderer"].objectOrNull()?.get("content")?.let(::walkEntry)
            }

            node["itemSectionRenderer"] != null -> {
                val section = node["itemSectionRenderer"].objectOrNull()
                section?.get("contents").arrayOrNull().orEmpty().forEach(::walkEntry)
            }

            node["feedFilterChipBarRenderer"] != null -> {
                chips(node["feedFilterChipBarRenderer"].objectOrNull()?.get("contents"))
            }

            node["chipCloudRenderer"] != null -> {
                chips(node["chipCloudRenderer"].objectOrNull()?.get("chips"))
            }

            node["musicCarouselShelfRenderer"] != null -> {
                musicShelf(node["musicCarouselShelfRenderer"].objectOrNull(), asList = false)
            }

            node["musicImmersiveCarouselShelfRenderer"] != null -> {
                musicShelf(node["musicImmersiveCarouselShelfRenderer"].objectOrNull(), asList = false)
            }

            node["musicShelfRenderer"] != null -> {
                musicShelf(node["musicShelfRenderer"].objectOrNull(), asList = true)
            }

            node["gridRenderer"] != null -> {
                val grid = node["gridRenderer"].objectOrNull()
                val items = collectItems(grid?.get("items"))
                val title = grid?.get("header").headerTitle()
                if (items.isNotEmpty()) add { ServerSection.Grid(it, title, items) }
            }

            SHELF_KEYS.any { node[it] != null } -> {
                feedShelf(node)
            }

            // Ads, survey prompts, "sign in" nudges and every renderer YouTube adds later.
            else -> {
                node.keys.firstOrNull()?.let { key -> add { ServerSection.Unknown(it, key) } }
            }
        }
    }

    /** shelfRenderer, reelShelfRenderer, richShelfRenderer and gridShelfViewModel, through [toFeedShelf]. */
    private fun feedShelf(node: JsonObject) {
        val shelf = node.toFeedShelf(owner, index) ?: return
        val items = shelf.items.distinctBy { it.distinctKey() }
        if (items.isEmpty()) return
        val shorts = items.filterIsInstance<FeedItem.ShortItem>()
        val reelContainer =
            node["reelShelfRenderer"] != null ||
                node["richShelfRenderer"].objectOrNull()?.get("isShorts").stringOrNull() == "true"
        when {
            shorts.isNotEmpty() && (reelContainer || shorts.size == items.size) -> {
                add { ServerSection.ShortsRow(it, shelf.title, shorts) }
            }

            shelf.style == FeedShelfStyle.List -> {
                add { ServerSection.ListSection(it, shelf.title, items) }
            }

            shelf.style == FeedShelfStyle.Grid || node["richShelfRenderer"] != null -> {
                add { ServerSection.Grid(it, shelf.title, items) }
            }

            else -> {
                add { ServerSection.Shelf(it, shelf.title, shelf.subtitle, items) }
            }
        }
    }

    private fun musicShelf(
        shelf: JsonObject?,
        asList: Boolean,
    ) {
        shelf ?: return
        val items = collectItems(shelf["contents"])
        if (items.isEmpty()) return
        val title = shelf["header"].headerTitle() ?: shelf["title"].youtubeText()?.takeIf(String::isNotBlank)
        val subtitle =
            shelf["header"]
                .objectOrNull()
                ?.get("musicCarouselShelfBasicHeaderRenderer")
                .objectOrNull()
                ?.get("strapline")
                .youtubeText()
                ?.takeIf(String::isNotBlank)
        if (asList) {
            add { ServerSection.ListSection(it, title, items) }
        } else {
            add { ServerSection.Shelf(it, title, subtitle, items) }
        }
    }

    private fun chips(entries: JsonElement?) {
        val chips =
            entries
                .arrayOrNull()
                .orEmpty()
                .mapNotNull { it.objectOrNull()?.get("chipCloudChipRenderer").objectOrNull()?.toServerChip() }
                .distinctBy { it.id }
        if (chips.isNotEmpty()) add { ServerSection.Chips(it, chips) }
    }

    /** Items in the server's order, each once. */
    private fun collectItems(entries: JsonElement?): List<FeedItem> =
        entries
            .arrayOrNull()
            .orEmpty()
            .mapNotNull { it.toFeedItem(owner) ?: it.objectOrNull()?.toMusicItem() }
            .distinctBy { it.distinctKey() }

    /** Consecutive rich items form one grid; anything else in between ends it. */
    private fun flushGrid() {
        if (pendingGrid.isEmpty()) return
        val items = pendingGrid.distinctBy { it.distinctKey() }
        pendingGrid.clear()
        add { ServerSection.Grid(it, null, items) }
    }

    private fun add(build: (stableId: String) -> ServerSection) {
        if (pendingGrid.isNotEmpty()) flushGrid()
        val probe = build("")
        val id = stableId(probe)
        sections += build(id)
        index++
    }

    /** Kind, position and title: the same layout keeps its ids across refreshes, and no two collide. */
    private fun stableId(section: ServerSection): String {
        val kind =
            when (section) {
                is ServerSection.Shelf -> "shelf"
                is ServerSection.Grid -> "grid"
                is ServerSection.ListSection -> "list"
                is ServerSection.ShortsRow -> "shorts"
                is ServerSection.Chips -> "chips"
                is ServerSection.Unknown -> "unknown:${section.rendererKey}"
            }
        val title =
            when (section) {
                is ServerSection.Shelf -> section.title
                is ServerSection.Grid -> section.title
                is ServerSection.ListSection -> section.title
                is ServerSection.ShortsRow -> section.title
                else -> null
            }.orEmpty()
        var id = "$kind:$index:$title"
        var suffix = 1
        while (!usedIds.add(id)) id = "$kind:$index:$title#${suffix++}"
        return id
    }
}

private val SHELF_KEYS = listOf("shelfRenderer", "reelShelfRenderer", "richShelfRenderer", "gridShelfViewModel")

/** Readable text from a `runs` or `simpleText` field; null when blank. */
internal fun JsonElement?.textOf(): String? = youtubeText()?.takeIf(String::isNotBlank)

private fun JsonElement?.headerTitle(): String? {
    val header = objectOrNull() ?: return null
    val renderer =
        header["musicCarouselShelfBasicHeaderRenderer"].objectOrNull()
            ?: header["musicImmersiveCarouselShelfBasicHeaderRenderer"].objectOrNull()
            ?: header["gridHeaderRenderer"].objectOrNull()
            ?: header
    return renderer["title"].textOf()
}

private fun JsonElement?.continuationToken(): String? =
    objectOrNull()
        ?.get("continuationEndpoint")
        .objectOrNull()
        ?.get("continuationCommand")
        .objectOrNull()
        ?.get("token")
        .stringOrNull()
        ?.takeIf(String::isNotBlank)

/** YouTube Music's `continuations: [{ nextContinuationData: { continuation } }]`. */
private fun JsonElement?.nextContinuation(): String? =
    arrayOrNull()
        .orEmpty()
        .firstNotNullOfOrNull { entry ->
            entry
                .objectOrNull()
                ?.get("nextContinuationData")
                .objectOrNull()
                ?.get("continuation")
                .stringOrNull()
        }?.takeIf(String::isNotBlank)

private fun JsonObject.toServerChip(): ServerChip? {
    val text = this["text"].textOf() ?: return null
    val endpoint = this["navigationEndpoint"].objectOrNull()
    val token =
        endpoint
            ?.get("continuationCommand")
            .objectOrNull()
            ?.get("token")
            .stringOrNull()
            ?.takeIf(String::isNotBlank)
    val params =
        endpoint
            ?.get("browseEndpoint")
            .objectOrNull()
            ?.get("params")
            .stringOrNull()
            ?.takeIf(String::isNotBlank)
    val selected = this["isSelected"].stringOrNull() == "true"
    return ServerChip(
        id = token ?: params ?: text,
        text = text,
        selected = selected,
        continuation = token,
        browseParams = params,
    )
}

/** YouTube Music's two item renderers; [toFeedItem] knows only youtube.com's. */
private fun JsonObject.toMusicItem(): FeedItem? {
    this["musicTwoRowItemRenderer"].objectOrNull()?.let { return it.toTwoRowItem() }
    this["musicResponsiveListItemRenderer"].objectOrNull()?.let { return it.toResponsiveListItem() }
    return null
}

private fun JsonObject.toTwoRowItem(): FeedItem? {
    val title = this["title"].textOf() ?: return null
    val subtitle = this["subtitle"].textOf().orEmpty()
    val thumbnail =
        this["thumbnailRenderer"]
            .objectOrNull()
            ?.get("musicThumbnailRenderer")
            .objectOrNull()
            ?.get("thumbnail")
            .largestImageUrl()
            .orEmpty()
    val endpoint = this["navigationEndpoint"].objectOrNull()
    endpoint
        ?.get("watchEndpoint")
        .objectOrNull()
        ?.get("videoId")
        .stringOrNull()
        ?.takeIf(String::isNotBlank)
        ?.let { videoId -> return musicVideo(videoId, title, subtitle, thumbnail, this["subtitle"].bylineChannelId()) }
    val browseId =
        endpoint
            ?.get("browseEndpoint")
            .objectOrNull()
            ?.get("browseId")
            .stringOrNull()
            .orEmpty()
    return when {
        browseId.startsWith("UC") -> {
            FeedItem.RelatedChannelItem(
                Channel(id = browseId, name = title, thumbnailUrl = thumbnail, subscriberCount = 0L, isMusic = true),
            )
        }

        browseId.startsWith("VL") -> {
            FeedItem.PlaylistItem(
                Playlist(id = browseId.removePrefix("VL"), name = title, thumbnailUrl = thumbnail, videoCount = 0, isLocal = false),
            )
        }

        else -> {
            // An album (MPREb_…) has no playlist route of its own; its play button names the playlist behind it.
            playablePlaylistId()?.let { id ->
                FeedItem.PlaylistItem(
                    Playlist(id = id, name = title, thumbnailUrl = thumbnail, videoCount = 0, description = subtitle, isLocal = false),
                )
            }
        }
    }
}

private fun JsonObject.toResponsiveListItem(): FeedItem? {
    val videoId =
        this["playlistItemData"]
            .objectOrNull()
            ?.get("videoId")
            .stringOrNull()
            ?.takeIf(String::isNotBlank)
            ?: firstWatchVideoId()
            ?: return null
    val columns =
        this["flexColumns"]
            .arrayOrNull()
            .orEmpty()
            .map { it.objectOrNull()?.get("musicResponsiveListItemFlexColumnRenderer").objectOrNull()?.get("text") }
    val title = columns.getOrNull(0).textOf() ?: return null
    val thumbnail =
        this["thumbnail"]
            .objectOrNull()
            ?.get("musicThumbnailRenderer")
            .objectOrNull()
            ?.get("thumbnail")
            .largestImageUrl()
            .orEmpty()
    return musicVideo(videoId, title, columns.getOrNull(1).textOf().orEmpty(), thumbnail, columns.getOrNull(1).bylineChannelId())
}

private fun musicVideo(
    videoId: String,
    title: String,
    subtitle: String,
    thumbnail: String,
    channelId: String?,
): FeedItem =
    FeedItem.VideoItem(
        Video(
            id = videoId,
            title = title,
            // "Song • Artist • 3:12": the artist is the part that is neither the kind nor a time.
            channelName = subtitle.split(" • ").firstOrNull { parseDurationText(it) == null }.orEmpty().ifBlank { subtitle },
            channelId = channelId.orEmpty(),
            thumbnailUrl = ThumbnailUrlResolver.normalizeVideoThumbnail(videoId, thumbnail.ifBlank { null }),
            duration = subtitle.split(" • ").firstNotNullOfOrNull(::parseDurationText) ?: 0,
            viewCount = 0L,
            uploadDate = "",
            isMusic = true,
        ),
    )

private fun JsonElement?.bylineChannelId(): String? =
    objectOrNull()
        ?.get("runs")
        .arrayOrNull()
        .orEmpty()
        .firstNotNullOfOrNull { run ->
            run
                .objectOrNull()
                ?.get("navigationEndpoint")
                .objectOrNull()
                ?.get("browseEndpoint")
                .objectOrNull()
                ?.get("browseId")
                .stringOrNull()
                ?.takeIf { it.startsWith("UC") }
        }

private fun JsonObject.playablePlaylistId(): String? {
    var found: String? = null
    this["thumbnailOverlay"].forEachObject { node ->
        if (found == null) {
            found =
                node["watchPlaylistEndpoint"]
                    .objectOrNull()
                    ?.get("playlistId")
                    .stringOrNull()
                    ?.takeIf(String::isNotBlank)
        }
    }
    return found
}

private fun JsonObject.firstWatchVideoId(): String? {
    var found: String? = null
    this["overlay"].forEachObject { node ->
        if (found == null) {
            found =
                node["watchEndpoint"]
                    .objectOrNull()
                    ?.get("videoId")
                    .stringOrNull()
                    ?.takeIf(String::isNotBlank)
        }
    }
    return found
}
