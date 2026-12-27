package net.pocketnai.domain.mcp

import kotlinx.serialization.json.*
import net.pocketnai.domain.agent.AgentTools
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
        return if (mode == ComicMode.Page) page.withWholeImage(paths.single())
            else page.withPanelImages(List(4) { paths.getOrElse(it) { "" } })
    }
}

internal object McpComics {
    private val optionalTopKeys = setOf("book_id", "new_book", "title", "style", "mode", "reading_direction", "provider")
    private val optionalPageKeys = setOf("layout", "composition", "right_to_left", "letters", "avoid") +
        (ImageChatTools.imageFields.keys - "prompt")

    internal fun stripOptionalNulls(args: JsonObject): JsonObject = buildJsonObject {
        for ((key, value) in args) {
            if (value is JsonNull && key in optionalTopKeys) continue
            if (key == "pages" && value is JsonArray) {
                put("pages", buildJsonArray {
                    for (item in value) {
                        if (item is JsonObject) {
                            add(JsonObject(item.filterNot { (k, v) -> v is JsonNull && k in optionalPageKeys }))
                        } else add(item)
                    }
                })
            } else {
                put(key, value)
            }
        }
    }

    fun parse(
        name: String, rawArgs: JsonObject, previous: ComicBook?,
        defaultMode: ComicMode = ComicMode.Page, preferred: Layout = Layout.Free,
        defaultProvider: String = "novelai",
    ): McpComicPlan = ComicTools.parse {
        val args = stripOptionalNulls(rawArgs)
        val generate = name == AgentTools.GENERATE_COMIC_PAGES
        require(generate || name == AgentTools.CREATE_OR_APPEND_COMIC)
        require(args.keys.all { it in setOf("book_id", "new_book", "title", "style", "mode", "reading_direction", "request_id", "pages") ||
            (generate && it == "provider") })
        args["new_book"]?.let {
            require(it is JsonPrimitive && !it.isString && it.booleanOrNull != null)
            require(!it.boolean || ("book_id" !in args && previous == null))
        }
        if ("book_id" in args) require(args["book_id"] == JsonPrimitive(previous?.id ?: throw ChatFailure("请使用已有漫画编号")))
        val provider = when (args["provider"]) {
            null -> defaultProvider
            JsonPrimitive("novelai") -> "novelai"
            JsonPrimitive("openai") -> "openai"
            else -> throw ChatFailure("不支持该生图服务")
        }
        val direction = when (args["reading_direction"]) {
            null -> previous?.readingDirection ?: ReadingDirection.LTR
            JsonPrimitive("ltr") -> ReadingDirection.LTR
            JsonPrimitive("rtl") -> ReadingDirection.RTL
            else -> throw ChatFailure("阅读方向请使用 ltr 或 rtl")
        }
        val mode = when (args["mode"]) {
            null -> defaultMode
            JsonPrimitive("page") -> ComicMode.Page
            JsonPrimitive("panels") -> ComicMode.Panels
            else -> throw ChatFailure("mode 请使用 page 或 panels")
        }
        val title = if ("title" in args) with(ComicTools) { args.text("title", 80) }
            else previous?.title ?: if ("pages" in args) "未命名漫画" else throw ChatFailure("新漫画需要 title")
        val style = if ("style" in args) with(ComicTools) { args.text("style", 4000, true) }
            else previous?.style.orEmpty()
        if (!generate && previous == null && "pages" !in args)
            return@parse McpComicPlan(ComicBook(title, style = style, readingDirection = direction), mode, emptyList(), emptyList(), listOf(null))
        val existing = mutableListOf<ComicPage>()
        val pages = args.getValue("pages").jsonArray
        require(pages.size in 1..ComicTools.MAX_PAGES)
        val overlays = mutableListOf<ComicEdit?>()
        val refs = mutableListOf<List<String>>()
        val rows = pages.mapIndexed { index, value ->
            val input = value.jsonObject
            val row = if ("right_to_left" in input) input else
                JsonObject(input + ("right_to_left" to JsonPrimitive(direction == ReadingDirection.RTL)))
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
            val draft = previous?.copy(pages = existing) ?: ComicBook(title, style = style, pages = existing, readingDirection = direction)
            return@parse McpComicPlan(draft, mode, emptyList(), refs, overlays)
        }
        val payload = buildJsonObject {
            put("title", title); put("style", style); put("pages", JsonArray(rows))
        }
        val plan = ComicTools.plan(ToolCall("comic", ComicTools.GENERATE, payload.toString()), mode, preferred)
        val draft = previous?.copy(pages = plan.draft.pages) ?: plan.draft.copy(readingDirection = direction)
        val prompts = plan.rows().map { row ->
            if (provider == "openai") require(row.keys.all { it in setOf("prompt", "model", "size", "width", "height", "quality", "reference_refs") })
            else require(row.keys.none { it in setOf("size", "quality", "reference_refs") })
            JsonObject(row + ("provider" to JsonPrimitive(provider)))
        }
        McpComicPlan(draft, mode, prompts, refs, overlays)
    }
}
