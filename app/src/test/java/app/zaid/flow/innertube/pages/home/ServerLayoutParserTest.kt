package app.zaid.flow.innertube.pages.home

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerLayoutParserTest {
    @Test
    fun unknownAndMissingNeverThrow() {
        val page = Json.parseToJsonElement("""{"unknownRenderer":{"x":1}}""").toServerPage()
        assertTrue(page.sections.isEmpty())
    }

    @Test
    fun emptyObjectIsEmptyPage() {
        val page = Json.parseToJsonElement("{}").toServerPage()
        assertTrue(page.sections.isEmpty())
        assertEquals(null, page.continuation)
    }
}
