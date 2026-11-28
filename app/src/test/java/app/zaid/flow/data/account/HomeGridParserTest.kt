package app.zaid.flow.data.account

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Synthetic fixtures shaped like youtube.com's Home response; swap in a captured response when one is available. */
class HomeGridParserTest {
    private fun video(id: String) = """{"richItemRenderer":{"content":{"videoRenderer":{"videoId":"$id","title":{"runs":[{"text":"Title $id"}]}}}}}"""

    private fun page(vararg gridEntries: String, extra: String = "") =
        Json.parseToJsonElement(
            """
            {"contents":{"twoColumnBrowseResultsRenderer":{"tabs":[{"tabRenderer":{"content":{"richGridRenderer":{
              "header":{"feedFilterChipBarRenderer":{"contents":[
                {"chipCloudChipRenderer":{"text":{"simpleText":"Music"},"navigationEndpoint":{"continuationCommand":{"token":"CHIP1"}}}}]}},
              "contents":[${gridEntries.joinToString(",")}]}}}}]}}$extra}
            """.trimIndent(),
        )

    @Test
    fun keepsOnlyDirectGridVideos() {
        val shelf =
            """{"richSectionRenderer":{"content":{"richShelfRenderer":{"title":{"simpleText":"Latest from X"},
               "contents":[${video("shelf1")}]}}}}"""
        val shortsRow =
            """{"richSectionRenderer":{"content":{"reelShelfRenderer":{"items":[
               {"shortsLockupViewModel":{"entityId":"shorts-shelf-item-shortAAAAA1"}}]}}}}"""
        val ad = """{"richItemRenderer":{"content":{"adSlotRenderer":{"enablePacfLoggingWeb":true}}}}"""
        val more = """{"continuationItemRenderer":{"continuationEndpoint":{"continuationCommand":{"token":"NEXT"}}}}"""
        val parsed =
            parseHomeGridPage(
                page(video("a"), shelf, video("b"), shortsRow, ad, video("c"), more, extra = ",\"engagementPanels\":[" + video("stray") + "]"),
            )
        assertEquals(listOf("a", "b", "shortAAAAA1", "c"), parsed.videos.map { it.id })
        assertEquals(listOf("shortAAAAA1"), parsed.videos.filter { it.isShort }.map { it.id })
        assertTrue(parsed.shelves.isEmpty())
        assertEquals("NEXT", parsed.continuation)
        assertEquals(listOf("Music"), parsed.chips.map { it.title })
    }

    @Test
    fun readsContinuationItemsAndDropsTheirSections() {
        val response =
            Json.parseToJsonElement(
                """
                {"onResponseReceivedActions":[{"appendContinuationItemsAction":{"continuationItems":[
                  ${video("n1")},
                  {"richSectionRenderer":{"content":{"richShelfRenderer":{"title":{"simpleText":"News"},"contents":[${video("news")}]}}}},
                  ${video("n2")},
                  {"continuationItemRenderer":{"continuationEndpoint":{"continuationCommand":{"token":"T2"}}}}]}}]}
                """.trimIndent(),
            )
        val parsed = parseHomeGridPage(response)
        assertEquals(listOf("n1", "n2"), parsed.videos.map { it.id })
        assertEquals("T2", parsed.continuation)
        assertFalse(parsed.videos.any { it.id == "news" })
    }

    @Test
    fun keepsRichShortsRowsOnContinuationsButNotMixedShelves() {
        fun reel(id: String) = """{"richItemRenderer":{"content":{"shortsLockupViewModel":{"entityId":"shorts-shelf-item-$id","overlayMetadata":{"primaryText":{"content":"Reel"}}}}}}"""
        fun shelf(vararg entries: String) =
            """{"richSectionRenderer":{"content":{"richShelfRenderer":{"title":{"simpleText":"Shorts"},"contents":[${entries.joinToString(",")}]}}}}"""
        val response =
            Json.parseToJsonElement(
                """{"onResponseReceivedActions":[{"appendContinuationItemsAction":{"continuationItems":[
                   ${shelf(reel("reelAAAAAA1"), reel("reelAAAAAA2"))},
                   ${shelf(reel("reelAAAAAA3"), video("mixed"))}]}}]}""",
            )
        assertEquals(listOf("reelAAAAAA1", "reelAAAAAA2"), parseHomeGridPage(response).videos.map { it.id })
    }

    @Test
    fun unrelatedResponseYieldsNothing() {
        val parsed = parseHomeGridPage(Json.parseToJsonElement("""{"contents":{"somethingElse":{"videoRenderer":{"videoId":"x","title":{"simpleText":"t"}}}}}"""))
        assertTrue(parsed.items.isEmpty())
    }
}
