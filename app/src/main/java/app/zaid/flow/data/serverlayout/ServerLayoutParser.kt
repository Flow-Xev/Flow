package app.zaid.flow.data.serverlayout

import app.zaid.flow.innertube.pages.renderer.FeedItemOwner
import app.zaid.flow.innertube.pages.renderer.distinctKey
import app.zaid.flow.innertube.pages.renderer.toFeedItem
import app.zaid.flow.innertube.pages.renderer.toFeedShelf
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

/**
 * Tolerant parser reusing real FeedItemParsers/ShelfParser hooks.
 * Unknown renderers are skipped/Unknown, never throw (Perplexity/ChatGPT advice).
 */
object ServerLayoutParser {
    fun parse(browseId: String, root: JsonObject, owner: FeedItemOwner = FeedItemOwner()): ServerPage {
        val sections = mutableListOf<ServerSection>()
        val seen = mutableSetOf<String>()
        var index = 0
        fun add(s: ServerSection) {
            if (s !is ServerSection.Chips && s.items.isEmpty()) return
            if (seen.add(s.id)) sections += s
        }
        walk(root) { key, obj ->
            when (key) {
                "chipCloudRenderer" -> parseChips(obj)?.let(::add)
                "shelfRenderer", "richShelfRenderer", "reelShelfRenderer",
                "musicShelfRenderer", "musicCarouselShelfRenderer",
                "musicImmersiveCarouselShelfRenderer", "horizontalListRenderer",
                "gridRenderer", "richGridRenderer", "itemSectionRenderer" -> {
                    val holder = JsonObject(mapOf(key to obj))
                    runCatching { holder.toFeedShelf(owner, index++) }.getOrNull()
                        ?.let { add(ServerSection.Shelf(it)) }
                        ?: parseItems(holder, owner, key)?.let(::add)
                }
            }
        }
        if (sections.isEmpty()) parseItems(root, owner, "root")?.let(::add)
        return ServerPage(browseId, sections, findContinuation(root))
    }

    private fun parseItems(root: JsonObject, owner: FeedItemOwner, kind: String): ServerSection? {
        val items = mutableListOf<app.zaid.flow.innertube.pages.renderer.FeedItem>()
        walk(root) { _, obj ->
            runCatching { obj.toFeedItem(owner) }.getOrNull()?.let { items += it }
        }
        val deduped = items.distinctBy { it.distinctKey() }
        if (deduped.isEmpty()) return null
        return ServerSection.ListSection("$kind:${deduped.first().distinctKey()}", null, deduped)
    }

    private fun parseChips(obj: JsonObject): ServerSection.Chips? {
        val chips = (obj["chips"] as? JsonArray)?.mapNotNull { el ->
            val chip = (el as? JsonObject)?.get("chipCloudChipRenderer") as? JsonObject ?: return@mapNotNull null
            val label = textOf(chip["text"]) ?: return@mapNotNull null
            val ep = ((chip["navigationEndpoint"] as? JsonObject)?.get("browseEndpoint") as? JsonObject)
            ServerChip(label, str(ep?.get("browseId")), str(ep?.get("params")),
                str(chip["isSelected"]) == "true")
        }.orEmpty()
        if (chips.isEmpty()) return null
        return ServerSection.Chips("chips:" + chips.joinToString("|") { it.label }.hashCode(), chips = chips)
    }

    private fun findContinuation(root: JsonObject): String? {
        var token: String? = null
        walk(root) { key, obj -> if (token == null && key == "continuationCommand") token = str(obj["token"]) }
        return token
    }
    private fun walk(e: JsonElement, visit: (String, JsonObject) -> Unit) {
        when (e) {
            is JsonObject -> for ((k, v) in e) { if (v is JsonObject) visit(k, v); walk(v, visit) }
            is JsonArray -> e.forEach { walk(it, visit) }
            else -> Unit
        }
    }
    fun textOf(e: JsonElement?): String? {
        val o = e as? JsonObject ?: return str(e)
        str(o["simpleText"])?.let { return it }
        val runs = o["runs"] as? JsonArray ?: return null
        return runs.joinToString("") { str((it as? JsonObject)?.get("text")).orEmpty() }.ifBlank { null }
    }
    private fun str(e: JsonElement?): String? = (e as? JsonPrimitive)?.contentOrNull
}
