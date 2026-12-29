package app.zaid.flow.data.serverlayout

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

/**
 * Cache-first, single-flight. Fetch is injected so real InnerTube/AccountFeed
 * callers stay in charge of client/auth; no invented browse/cache APIs.
 */
class ServerLayoutRepository(
    private val fetchJson: suspend (browseId: String, params: String?) -> JsonObject?,
    private val ttlMillis: Long = 6 * 60 * 60 * 1000L,
) {
    private val mutex = Mutex()
    private var cached: ServerPage? = null
    fun cachedPage(): ServerPage? = cached?.takeIf { System.currentTimeMillis() - it.fetchedAtMillis < ttlMillis }
    suspend fun fetchPage(browseId: String = VIDEO_HOME, params: String? = null): ServerPage? =
        mutex.withLock {
            withContext(Dispatchers.Default) {
                runCatching {
                    val json = fetchJson(browseId, params) ?: return@runCatching null
                    ServerLayoutParser.parse(browseId, json).takeUnless { it.isEmpty }
                        ?.also { if (params == null) cached = it }
                }.getOrNull() ?: cachedPage()
            }
        }
    fun invalidate() { cached = null }
    companion object { const val VIDEO_HOME = "FEwhat_to_watch"; const val MUSIC_HOME = "FEmusic_home" }
}
