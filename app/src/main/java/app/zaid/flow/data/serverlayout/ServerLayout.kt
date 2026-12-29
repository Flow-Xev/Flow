package app.zaid.flow.data.serverlayout

import app.zaid.flow.innertube.pages.renderer.FeedItem
import app.zaid.flow.innertube.pages.renderer.FeedShelf

/** Server-driven home layout: YouTube decides section order/content, Flow renders known kinds. */
data class ServerPage(
    val browseId: String,
    val sections: List<ServerSection> = emptyList(),
    val continuation: String? = null,
    val fetchedAtMillis: Long = System.currentTimeMillis(),
) { val isEmpty: Boolean get() = sections.all { it.items.isEmpty() } }

sealed interface ServerSection {
    val id: String
    val title: String?
    val items: List<FeedItem>
    data class Shelf(val shelf: FeedShelf) : ServerSection {
        override val id get() = shelf.id
        override val title get() = shelf.title
        override val items get() = shelf.items
    }
    data class ListSection(
        override val id: String,
        override val title: String? = null,
        override val items: List<FeedItem>,
    ) : ServerSection
    data class Chips(
        override val id: String,
        override val title: String? = null,
        override val items: List<FeedItem> = emptyList(),
        val chips: List<ServerChip> = emptyList(),
    ) : ServerSection
    data class Unknown(
        override val id: String,
        override val title: String? = null,
        override val items: List<FeedItem> = emptyList(),
        val rendererType: String,
    ) : ServerSection
}

data class ServerChip(val label: String, val browseId: String? = null, val params: String? = null, val selected: Boolean = false)
