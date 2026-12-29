package app.zaid.flow.data.home

import app.zaid.flow.data.cache.CacheManager
import app.zaid.flow.data.cache.CacheType
import app.zaid.flow.innertube.YouTube
import app.zaid.flow.innertube.pages.home.ServerChip
import app.zaid.flow.innertube.pages.home.ServerPage
import app.zaid.flow.innertube.pages.home.ServerSection
import app.zaid.flow.innertube.pages.home.toServerPage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

/** Which Home the server lays out, and the cache key its last answer is kept under. */
enum class ServerHomeSource(
    val cacheKey: String,
    val music: Boolean,
) {
    VIDEO(cacheKey = "server_home", music = false),
    MUSIC(cacheKey = "server_home_music", music = true),
}

/** A page with something to draw: chips and unknown renderers alone are not a Home. */
val ServerPage.hasContent: Boolean
    get() =
        sections.any { section ->
            when (section) {
                is ServerSection.Shelf -> section.items.isNotEmpty()
                is ServerSection.Grid -> section.items.isNotEmpty()
                is ServerSection.ListSection -> section.items.isNotEmpty()
                is ServerSection.ShortsRow -> section.items.isNotEmpty()
                is ServerSection.Chips, is ServerSection.Unknown -> false
            }
        }

/** runCatching/mapCatching swallow cancellation; a cancelled load must stay cancelled. */
private fun <T> Result<T>.rethrowCancellation(): Result<T> {
    exceptionOrNull()?.let { if (it is CancellationException) throw it }
    return this
}

/**
 * Home exactly as YouTube lays it out. The first page is kept on disk as the server's own JSON, so the
 * last layout paints at once on the next open while the network answer replaces it.
 */
@Singleton
class ServerHomeRepository
    @Inject
    constructor(
        private val cache: CacheManager,
    ) {
        /** The last first page the server sent, however old; null when there is none or it no longer parses. */
        suspend fun cached(source: ServerHomeSource): ServerPage? {
            val entry = cache.read(source.cacheKey, CacheType.HOME) ?: return null
            return withContext(Dispatchers.Default) {
                runCatching { Json.parseToJsonElement(entry.value).toServerPage() }.getOrNull()
            }?.takeIf { it.hasContent }
        }

        /** The first page from the network; written to the cache only when it has something to draw. */
        suspend fun fetch(source: ServerHomeSource): Result<ServerPage> =
            YouTube.serverHomeJson(music = source.music).mapCatching { json ->
                val page = withContext(Dispatchers.Default) { json.toServerPage() }
                check(page.hasContent) { "Server Home had no sections" }
                cache.write(source.cacheKey, CacheType.HOME, json.toString())
                page
            }.rethrowCancellation()

        /** The page after one that ended in [continuation]. [startIndex] keeps its section ids unique. */
        suspend fun more(
            source: ServerHomeSource,
            continuation: String,
            startIndex: Int,
        ): Result<ServerPage> =
            YouTube.serverHomeJson(music = source.music, continuation = continuation).mapCatching { json ->
                withContext(Dispatchers.Default) { json.toServerPage(startIndex = startIndex) }
            }.rethrowCancellation()

        /** The feed for one chip. Not cached: the cache always holds the unfiltered Home. */
        suspend fun chip(
            source: ServerHomeSource,
            chip: ServerChip,
        ): Result<ServerPage> =
            YouTube
                .serverHomeJson(
                    music = source.music,
                    continuation = chip.continuation,
                    params = chip.browseParams,
                ).mapCatching { json -> withContext(Dispatchers.Default) { json.toServerPage() } }
                .rethrowCancellation()

        suspend fun clear(source: ServerHomeSource) = cache.clear(source.cacheKey, CacheType.HOME)
    }
