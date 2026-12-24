package net.pocketnai.domain.mcp

import kotlinx.serialization.json.*
import net.pocketnai.domain.chat.*
import net.pocketnai.domain.comic.*

/** Pages carry local overlays separately from prompts and provider inputs. */
internal data class McpComicPlan(
    val draft: ComicBook,
    val mode: ComicMode,
    val prompts: List<JsonObject>,
    val refs: List<List<String>>,
    val overlays: List<ComicEdit?>,
) {
    val generate get() = prompts.isNotEmpty()
    val blank get() = !generate && refs.isEmpty()
    fun width(i: Int) = if (mode == ComicMode.Page) 1 else draft.pages[i].layout.panels.size
    fun page(i: Int, paths: List<String>): ComicPage {
        require(paths.size == width(i))
        val page = draft.pages[i]
        return if (mode == ComicMode.Page) page.copy(fullArt = paths.single())
            else page.copy(pictures = List(4) { paths.getOrElse(it) { "" } })
    }
}

internal object McpComics {
    const val DELETE = "delete_comic_page"
    const val CREATE = "create_comic"
    const val APPEND = "append_comic_pages"

    private fun properties(tool: JsonObject) = tool.getValue("function").jsonObject
        .getValue("parameters").jsonObject.getValue("properties").jsonObject

    fun fields(name: String, requestId: JsonElement): JsonObject = buildJsonObject {
        val generation = properties(ComicTools.generate(ComicMode.Page))
        val page = generation.getValue("pages").jsonObject.getValue("items").jsonObject
        val lettering = properties(ComicTools.letter)
        put("request_id", requestId)
        if (name != CREATE) put("book_id", generation.getValue("book_id"))
        if (name != APPEND) {
            put("title", generation.getValue("title"))
            put("style", generation.getValue("style"))
        }
        if (name == ComicTools.GENERATE) {
            put("new_book", generation.getValue("new_book"))
            put("action", buildJsonObject {
                put("type", "string"); put("enum", buildJsonArray { add("generate"); add("replace"); add("undo") })
            })
            put("order_revision", buildJsonObject { put("type", "string") })
            put("replacements", properties(ComicProjectTools.edit).getValue("replacements"))
        }
        put("mode", buildJsonObject {
            put("type", "string"); put("enum", buildJsonArray { add("page"); add("panels") })
            put("description", "page (default): one image per page. panels: one per panel, fixed layout required.")
        })
        put("pages", buildJsonObject {
            put("type", "array"); put("minItems", 1); put("maxItems", ComicTools.MAX_PAGES)
            put("items", buildJsonObject {
                put("type", "object"); put("additionalProperties", false)
                put("properties", buildJsonObject {
                    val generate = name == ComicTools.GENERATE
                    page.getValue("properties").jsonObject.forEach { (key, field) ->
                        if (generate || key in setOf("layout", "right_to_left", "scenes", "composition")) put(key, field)
                    }
                    if (!generate) put("ref_ids", buildJsonObject {
                        put("type", "array"); put("minItems", 1); put("maxItems", 4)
                        put("items", buildJsonObject { put("type", "string") })
                        put("description", "One result or viewable gallery ref_id per image, in reading order. Never file paths.")
                    })
                    put("letters", lettering.getValue("letters")); put("avoid", lettering.getValue("avoid"))
                })
                put("required", buildJsonArray { add(if (name == ComicTools.GENERATE) "scenes" else "ref_ids") })
            })
        })
    }

    fun parse(name: String, args: JsonObject, previous: ComicBook?): McpComicPlan = ComicTools.parse {
        val generate = name == ComicTools.GENERATE
        val mode = when (args["mode"]) {
            null, JsonPrimitive("page") -> ComicMode.Page
            JsonPrimitive("panels") -> ComicMode.Panels
            else -> throw ChatFailure("mode 请使用 page 或 panels")
        }
        val title = if ("title" in args) with(ComicTools) { args.text("title", 80) }
            else previous?.title ?: throw ChatFailure("新漫画需要 title")
        val style = if ("style" in args) with(ComicTools) { args.text("style", 4000, true) }
            else previous?.style.orEmpty()
        if (name == CREATE && "pages" !in args)
            return@parse McpComicPlan(ComicBook(title, style = style), mode, emptyList(), emptyList(), listOf(null))
        val existing = mutableListOf<ComicPage>()
        val pages = args.getValue("pages").jsonArray
        require(pages.size in 1..ComicTools.MAX_PAGES)
        val overlays = mutableListOf<ComicEdit?>()
        val refs = mutableListOf<List<String>>()
        val rows = pages.mapIndexed { index, value ->
            val row = value.jsonObject
            val layers = row["letters"]?.let { Json.decodeFromJsonElement<List<Layer>>(it) }.orEmpty()
            val avoid = row["avoid"]?.let { Json.decodeFromJsonElement<List<Area>>(it) }.orEmpty()
            require(layers.all { it.id == null } && avoid.size <= 32 && (layers.isNotEmpty() || avoid.isEmpty()))
            overlays += if (layers.isEmpty()) null else ComicEdit("", index + 1, letters = layers, avoid = avoid)
            val fields = row - "letters" - "avoid"
            row["right_to_left"]?.jsonPrimitive?.let { require(!it.isString && it.booleanOrNull != null) }
            if (generate) {
                require("ref_ids" !in row)
                JsonObject(fields)
            } else {
                require(fields.keys.all { it in setOf("layout", "right_to_left", "scenes", "composition", "ref_ids") })
                val ids = row.getValue("ref_ids").jsonArray.map {
                    require(it.jsonPrimitive.isString)
                    it.jsonPrimitive.content
                }
                require(ids.size in 1..4)
                val page = ComicTools.parsePage(row, mode, Layout.Free, existingArt = true)
                require(ids.size == if (mode == ComicMode.Page) 1 else page.layout.panels.size)
                refs += if (page.layout == Layout.Grid && ids.size == 4 && page.rightToLeft)
                    ids.indices.map { ids[it xor 1] } else ids
                existing += page
                row
            }
        }
        if (!generate) {
            val draft = previous?.copy(pages = existing) ?: ComicBook(title, style = style, pages = existing)
            return@parse McpComicPlan(draft, mode, emptyList(), refs, overlays)
        }
        val payload = buildJsonObject {
            put("title", title); put("style", style); put("pages", JsonArray(rows))
        }
        val plan = ComicTools.plan(ToolCall("mcp", ComicTools.GENERATE, payload.toString()), mode)
        val draft = previous?.copy(pages = plan.draft.pages) ?: plan.draft
        val prompts = Json.parseToJsonElement(plan.batch.arguments).jsonObject.getValue("images").jsonArray.map {
            JsonObject(it.jsonObject + ("provider" to JsonPrimitive("novelai")))
        }
        McpComicPlan(draft, mode, prompts, refs, overlays)
    }
}
