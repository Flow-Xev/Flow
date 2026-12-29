package app.zaid.flow.innertube.pages.home

import app.zaid.flow.innertube.pages.renderer.FeedItem

/**
 * Home exactly as YouTube (or YouTube Music) laid it out: its sections in the server's order, each
 * keeping the shape the server gave it, so the screen draws the page instead of re-mixing it.
 */
data class ServerPage(
    val sections: List<ServerSection>,
    /** The token for the next page of sections; null on the last page. */
    val continuation: String? = null,
)

/** One filter chip at the top of Home. Picking it loads a page of its own. */
data class ServerChip(
    val id: String,
    val text: String,
    val selected: Boolean = false,
    /** youtube.com reloads the feed for a chip through a continuation. */
    val continuation: String? = null,
    /** YouTube Music browses the same page again with the chip's params. */
    val browseParams: String? = null,
)

sealed interface ServerSection {
    /** Stable across refreshes for the same layout, and unique within a page: the lazy list keys on it. */
    val stableId: String

    /** A titled horizontal row. */
    data class Shelf(
        override val stableId: String,
        val title: String?,
        val subtitle: String? = null,
        val items: List<FeedItem>,
    ) : ServerSection

    /** Full-width cards one under another, the way youtube.com's Home grid reads on a phone. */
    data class Grid(
        override val stableId: String,
        val title: String?,
        val items: List<FeedItem>,
    ) : ServerSection

    /** A titled vertical list of compact rows (YouTube Music's song lists, search's "Latest from"). */
    data class ListSection(
        override val stableId: String,
        val title: String?,
        val items: List<FeedItem>,
    ) : ServerSection

    /** A horizontal strip of reels. */
    data class ShortsRow(
        override val stableId: String,
        val title: String?,
        val items: List<FeedItem.ShortItem>,
    ) : ServerSection

    data class Chips(
        override val stableId: String,
        val chips: List<ServerChip>,
    ) : ServerSection

    /** A renderer this parser does not know. Kept so the order stays honest; the screen skips it. */
    data class Unknown(
        override val stableId: String,
        val rendererKey: String,
    ) : ServerSection
}
