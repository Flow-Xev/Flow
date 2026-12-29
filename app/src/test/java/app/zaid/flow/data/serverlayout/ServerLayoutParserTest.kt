package app.zaid.flow.data.serverlayout

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerLayoutParserTest {
    @Test fun unknownAndMissingNeverThrow() {
        val root = Json.parseToJsonElement("""{"unknownRenderer":{"x":1},"chipCloudRenderer":{"chips":[]}}""").jsonObject
        val page = ServerLayoutParser.parse("FEwhat_to_watch", root)
        assertTrue(page.isEmpty)
    }
}
