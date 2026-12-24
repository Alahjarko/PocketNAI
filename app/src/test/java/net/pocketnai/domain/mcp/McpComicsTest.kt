package net.pocketnai.domain.mcp

import com.google.common.truth.Truth.assertThat
import kotlinx.serialization.json.*
import net.pocketnai.domain.chat.*
import net.pocketnai.domain.comic.*
import org.junit.Test

class McpComicsTest {
    private fun parse(s: String, tool: String = ComicTools.GENERATE, previous: ComicBook? = null) =
        McpComics.parse(tool, Json.parseToJsonElement(s).jsonObject, previous)

    @Test fun toolsDeclareEveryStepAndIdentifyWrites() {
        val tools = McpProtocol.schema.map { it.jsonObject }.associateBy { it.string("name") }
        for (name in listOf("create_comic", "append_comic_pages", "generate_comic", "letter_comic_page",
            "read_comic_page", "list_comics", "read_comic_outline", "inspect_comic_region")) {
            val spec = tools.getValue(name)
            val write = name in listOf("create_comic", "append_comic_pages", "generate_comic", "letter_comic_page")
            assertThat(spec.getValue("annotations").jsonObject.getValue("readOnlyHint").jsonPrimitive.boolean).isEqualTo(!write)
            if (write && name != ComicTools.LETTER) {
                val input = spec.getValue("inputSchema").jsonObject
                if (name == ComicTools.GENERATE) {
                    val fields = input.getValue("properties").jsonObject
                    assertThat(fields.keys).containsAtLeast("request_id", "action", "replacements", "order_revision")
                    assertThat(input.getValue("required").jsonArray).isEmpty()
                } else assertThat(input.getValue("required").jsonArray).contains(JsonPrimitive("request_id"))
                val row = input.getValue("properties").jsonObject.getValue("pages").jsonObject.getValue("items")
                assertThat(row.jsonObject.getValue("properties").jsonObject.keys).containsAtLeast("letters", "avoid", "layout")
            }
        }
    }

    @Test fun pageMutationsRequireTargetAndRevision() {
        val tools = McpProtocol.schema.map { it.jsonObject }.associateBy { it.string("name") }
        for (name in listOf("replace_comic_page", "delete_comic_page")) {
            val tool = tools.getValue(name)
            val input = tool.getValue("inputSchema").jsonObject
            assertThat(tool.getValue("annotations").jsonObject["readOnlyHint"]).isEqualTo(JsonPrimitive(false))
            assertThat(input.getValue("required").jsonArray.map { it.jsonPrimitive.content })
                .containsExactly("book_id", "page", "revision")
            val fields = input.getValue("properties").jsonObject.keys
            if (name == ComicTools.REPLACE) assertThat(fields).containsAtLeast("ref_id", "panel", "mode", "replacement", "source")
            else assertThat(fields).containsExactly("book_id", "page", "revision")
        }
    }

    @Test fun arrangementIsAWriteWithAnExplicitTargetAndPageOrder() {
        val spec = McpProtocol.schema.map { it.jsonObject }.single { it.string("name") == "edit_comic" }
        assertThat(spec.getValue("annotations").jsonObject.getValue("readOnlyHint").jsonPrimitive.boolean).isFalse()
        val schema = spec.getValue("inputSchema").jsonObject
        assertThat(schema.getValue("required").jsonArray.map { it.jsonPrimitive.content })
            .containsExactly("action", "book_id", "order_revision")
        val fields = schema.getValue("properties").jsonObject
        assertThat(fields.keys).containsAtLeast("source_book_id", "source_revision", "first_page", "last_page", "to_page")
        assertThat(fields.getValue("action").jsonObject.getValue("enum").jsonArray).contains(JsonPrimitive("replace"))
        val item = fields.getValue("replacements").jsonObject.getValue("items").jsonObject
        assertThat(item.getValue("required").jsonArray.map { it.jsonPrimitive.content }).containsExactly("page", "ref_id")
        assertThat(item.getValue("properties").jsonObject.keys).containsAtLeast("page", "ref_id", "panel")
    }

    @Test fun continueMoreThanTwelveAndKeepDialogueLocal() {
        val previous = ComicBook("same title", style = "watercolor")
        val page = """{"scenes":["clouds","rain"],"letters":[{"kind":"caption","text":"天晴了","x":0.5,"y":0.3}],"characters":[{"prompt":"raven"}]}"""
        val plan = parse("""{"pages":[${List(13) { page }.joinToString()}]}""", previous = previous)
        assertThat(plan.draft.id).isEqualTo(previous.id)
        assertThat(plan.prompts).hasSize(13)
        assertThat(plan.prompts.first().string("prompt")).contains("watercolor")
        assertThat(plan.prompts.first().toString()).contains("raven")
        assertThat(plan.prompts.toString()).doesNotContain("天晴了")
        assertThat(plan.overlays.first()!!.letters!!.single().text).isEqualTo("天晴了")
        assertThat(plan.page(0, listOf("art")).fullArt).isEqualTo("art")
    }

    @Test fun rightToLeftSlotsMatchImagesAndScenes() {
        val plan = parse("""{"title":"雨","mode":"panels","pages":[{"layout":"grid","right_to_left":true,
            "ref_ids":["a","b","c","d"],"scenes":["A","B","C","D"]}]}""", McpComics.CREATE)
        val page = plan.page(0, plan.refs.single())
        assertThat(page.pictures).containsExactly("b","a","d","c").inOrder()
        assertThat(page.scenes).containsExactly("B","A","D","C").inOrder()
        assertThat(plan.prompts).isEmpty()
    }

    @Test fun rejectAmbiguousOrIncompletePages() {
        for (args in listOf(
            """{"title":"x","pages":[]}""",
            """{"title":"x","mode":"panels","pages":[{"layout":"free","ref_ids":["x"]}]}""",
            """{"title":"x","mode":"panels","pages":[{"layout":"pair","ref_ids":["x"]}]}""",
            """{"title":"x","pages":[{"ref_ids":["a","b"]}]}""",
            """{"title":"x","pages":[{"ref_ids":["a"],"fullArt":"/etc/file"}]}""",
            """{"title":"x","pages":[{"ref_ids":["a"],"avoid":[{"left":1,"top":0,"right":0,"bottom":1}]}]}"""
        )) assertThat(runCatching { parse(args, McpComics.CREATE) }.exceptionOrNull()).isInstanceOf(ChatFailure::class.java)
    }
}
