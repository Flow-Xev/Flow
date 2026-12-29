package app.zaid.flow.ui.screens.home.server

import app.zaid.flow.data.serverlayout.ServerSection
import app.zaid.flow.innertube.pages.renderer.FeedShelf
import app.zaid.flow.innertube.pages.renderer.FeedShelfStyle

/** Adapter to existing FeedShelfSections renderer; no duplicate cards. */
fun List<ServerSection>.toFeedShelves(): List<FeedShelf> = mapNotNull { section ->
    when (section) {
        is ServerSection.Shelf -> section.shelf
        is ServerSection.ListSection -> FeedShelf(
            id = section.id, title = section.title,
            style = FeedShelfStyle.Carousel, items = section.items,
        )
        is ServerSection.Chips, is ServerSection.Unknown -> null
    }
}
