package net.pocketnai.domain.chat

import net.pocketnai.domain.agent.AgentTools
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import net.pocketnai.domain.comic.*

enum class ComicMode(val title: String, val instruction: String) {
    Page("整页生成", "每页只生成一张完整漫画，所有分镜放在同一页 scenes，保留原生分格"),
    Panels("逐格拼页", "每格单独生成一张，应用按 layout 拼成一页，按总格数计费"),
}

internal object ComicTools {
    const val MAX_PAGES = 100
    const val RESUME = "resume_comic"
    const val GENERATE = AgentTools.GENERATE_COMIC_PAGES
    const val READ = AgentTools.READ_COMIC
    const val LETTER = AgentTools.LETTER_COMIC_PAGE
    const val SKILL = "v5-comic-page"

    private fun field(type: String, note: String = "", choices: List<String> = emptyList()) = buildJsonObject {
        put("type", type)
        if (note.isNotEmpty()) put("description", note)
        if (choices.isNotEmpty()) put("enum", JsonArray(choices.map(::JsonPrimitive)))
    }
    private fun array(item: JsonObject, note: String) = buildJsonObject {
        put("type", "array"); put("items", item); put("description", note)
    }
    private fun record(vararg required: String, fields: JsonObjectBuilder.() -> Unit) = buildJsonObject {
        put("type", "object"); put("properties", buildJsonObject(fields))
        put("required", JsonArray(required.map(::JsonPrimitive)))
    }
    private val pageArgs = buildJsonObject {
        put("book_id", field("string", "本对话已创建的漫画 ID"))
        put("page", field("integer", "页码，从 1 开始"))
    }
    private val coordinate = field("number", "相对整页 0–1，左上为原点")
    private val generationFields = ImageChatTools.imageFields - "prompt"
    fun generate(mode: ComicMode, preferred: Layout = Layout.Free): JsonObject = ImageChatTools.function(GENERATE,
        "付费生成 1–$MAX_PAGES 页可编辑漫画（每条消息独立漫画额度 $MAX_PAGES 页，不受普通生图 12 张上限限制，也不占用审图后用 generate_image 重画的 12 张额度）。可一次传入全部新增页由应用自动分批，也可同轮分批追加；默认${mode.title}，整页默认 ${preferred.name.lowercase()}，拼页需固定版式。",
        bookFields(true), listOf("pages"))

    val assemble get() = ImageChatTools.function(AgentTools.CREATE_OR_APPEND_COMIC,
        "用已有 ref_ids 按阅读顺序组页，不生图。传 book_id 追加，只有 title 时建空书。",
        bookFields(false), emptyList())

    private fun bookFields(generate: Boolean) = buildJsonObject {
        put("book_id", field("string")); put("new_book", field("boolean"))
        put("title", field("string")); put("style", field("string"))
        put("reading_direction", field("string", choices = listOf("ltr", "rtl")))
        put("mode", field("string", choices = listOf("page", "panels")))
        if (generate) put("provider", field("string", choices = listOf("novelai", "openai")))
        put("pages", buildJsonObject {
            put("type", "array"); put("minItems", 1); put("maxItems", MAX_PAGES)
            put("description", if (generate) "按页顺序列出本次要生成的全部新增页（1–$MAX_PAGES 页，可一次传入多页连续生成）"
                else "按页顺序列出要组页的全部页面（1–$MAX_PAGES 页）")
            put("items", record(if (generate) "scenes" else "ref_ids") {
                put("layout", field("string", choices = Layout.entries.map { it.name.lowercase() }))
                put("composition", field("string", "仅 free 使用"))
                put("scenes", array(field("string"), "按阅读顺序，固定版式每格一条，台词另放 letters"))
                put("right_to_left", field("boolean"))
                if (generate) generationFields.forEach { (key, value) -> put(key, compactSchema(value.jsonObject)) }
                else put("ref_ids", array(field("string"), "整页一张，拼页每格一张"))
                val fields = letter.getValue("function").jsonObject.getValue("parameters").jsonObject
                    .getValue("properties").jsonObject
                for (key in listOf("letters", "avoid")) put(key, compactSchema(fields.getValue(key).jsonObject))
            })
        })
    }

    val resume = ImageChatTools.function(RESUME, "仅用户要求续画暂停的计划时调用，沿用断点，按当前授权生成剩余图片。不要重新提交原计划。",
        buildJsonObject { put("book_id", pageArgs.getValue("book_id")) }, listOf("book_id"))

    fun resumeId(call: ToolCall) = parse {
        val args = Json.parseToJsonElement(call.arguments).jsonObject
        require(args.keys == setOf("book_id"))
        args.text("book_id", 80)
    }

    fun resumeCall(id: String, callId: String) = buildJsonObject {
        put("role", "assistant")
        put("tool_calls", buildJsonArray {
            add(buildJsonObject {
                put("id", callId); put("type", "function")
                put("function", buildJsonObject {
                    put("name", RESUME)
                    put("arguments", buildJsonObject { put("book_id", id) }.toString())
                })
            })
        })
    }

    val read = ImageChatTools.function(READ, "默认当前书末四页摘要。传 page 读取页和版本，可加 region 放大。",
        buildJsonObject {
            pageArgs.forEach { (key, value) -> put(key, value) }
            put("scope", field("string", choices = listOf("outline", "page")))
            put("first_page", field("integer")); put("region", ReviewTools.rectangle)
        }, emptyList())

    val letter = ImageChatTools.function(LETTER, "仅传改动。新增只需 text、x、y，修改加 id，删除用 remove_ids。",
        buildJsonObject {
            pageArgs.forEach { (key, value) -> put(key, value) }
            put("revision", field("string"))
            put("letters", array(record("text", "x", "y") {
                put("id", field("string")); put("text", field("string", "原文，最多 120 字、6 行"))
                put("kind", field("string", choices = LetterKind.entries.map { it.name.lowercase() }))
                put("speaker", field("string")); put("tail", field("string", choices = Tail.entries.map { it.name }))
                put("x", coordinate); put("y", coordinate); put("size", field("number", "字号占页宽 0.024–0.075"))
                put("vertical", field("boolean"))
                put("box_style", field("string", choices = BubbleShape.entries.map { it.name }))
                put("rotation_deg", field("number", "旋转角度 -180–180"))
                for (color in listOf("text_color", "fill_color", "stroke_color")) put(color, field("integer", "ARGB"))
            }, "只传变动的图层，x/y 为气泡中心"))
            put("remove_ids", array(field("string"), "需要删除的图层"))
            put("avoid", array(record("left", "top", "right", "bottom") {
                listOf("left", "top", "right", "bottom").forEach { put(it, coordinate) }
            }, "人脸、关键动作和格线所在矩形，每次更新重新提供"))
        }, listOf("book_id", "page", "revision"))

    fun plan(call: ToolCall, mode: ComicMode, preferred: Layout = Layout.Free): ComicPlan = parse {
        val args = Json.parseToJsonElement(call.arguments).jsonObject
        require(args.keys - setOf("book_id", "new_book") == setOf("title", "style", "pages"))
        val newBook = args["new_book"]?.jsonPrimitive?.let { require(!it.isString); it.boolean } ?: false
        require(!newBook || "book_id" !in args)
        val appendTo = if ("book_id" in args) args.text("book_id", 80) else null
        val title = args.text("title", 80)
        val style = args.text("style", 4000, true)
        val images = mutableListOf<JsonObject>()
        val pages = args.getValue("pages").jsonArray.also { if (it.size !in 1..MAX_PAGES) throw ChatFailure("一次请规划 1–$MAX_PAGES 页") }.map { row ->
            val p = row.jsonObject
            require(p.keys.all { it in generationFields || it in setOf("layout", "composition", "scenes", "right_to_left") })
            val page = parsePage(p, mode, preferred)
            val whole = page.prompt(style, false)
            if (page.layout == Layout.Free && net.pocketnai.domain.prompt.NovelAiTextPrompt.appendAutomatic(whole, emptyList(), false) != whole)
                throw ChatFailure("请把引号内的台词移至排字工具")
            val prompts = if (mode == ComicMode.Page) listOf(whole)
                else page.layout.panels.indices.map { page.panelPrompt(style, it) }
            for (prompt in prompts) images += buildJsonObject {
                put("prompt", prompt)
                p.filterKeys { it in generationFields }.forEach { (key, value) -> put(key, value) }
            }
            page
        }
        val batch = call.copy(name = AgentTools.GENERATE_IMAGE, arguments = (images.singleOrNull()
            ?: buildJsonObject { put("images", JsonArray(images)) }).toString())
        ComicPlan(ComicBook(title, style = style, pages = pages), mode, batch, images.size, appendTo, newBook)
    }

    fun parsePage(p: JsonObject, mode: ComicMode, preferred: Layout, existingArt: Boolean = false): ComicPage {
        val layout = when {
            "layout" in p -> Layout.entries.single { it.name.equals(p.string("layout"), true) }
            mode == ComicMode.Page -> preferred
            else -> {
                val count = p.getValue(if (existingArt) "ref_ids" else "scenes").jsonArray.size
                Layout.entries.single { it != Layout.Free && it.panels.size == count }
            }
        }
        if (layout == Layout.Free && mode != ComicMode.Page) throw ChatFailure("自由分镜需要整页生成")
        val composition = if ("composition" in p) p.text("composition", 4000, true) else ""
        if (composition.isNotEmpty() && layout != Layout.Free) throw ChatFailure("自定义构图请用 free 版式")
        val rtl = p["right_to_left"]?.jsonPrimitive?.boolean ?: false
        val pageMode = if (mode == ComicMode.Page) PageMode.WHOLE_PAGE else PageMode.MULTI_PANEL
        if (existingArt && "scenes" !in p)
            return ComicPage(layout = layout, rightToLeft = rtl, composition = composition, pageMode = pageMode)
        val scenes = p.getValue("scenes").jsonArray
        if (scenes.isEmpty() || (layout != Layout.Free && scenes.size != layout.panels.size))
            throw ChatFailure("分镜数量与版式不符")
        val slots = MutableList(if (layout == Layout.Free) scenes.size else 4) { "" }
        scenes.forEachIndexed { i, value ->
            require(value.jsonPrimitive.isString && value.jsonPrimitive.content.length in 1..4000 && value.jsonPrimitive.content.isNotBlank())
            slots[if (rtl && layout == Layout.Grid) i xor 1 else i] = value.jsonPrimitive.content
        }
        return ComicPage(layout = layout, rightToLeft = rtl, scenes = slots, composition = composition, pageMode = pageMode)
    }

    fun JsonObject.text(key: String, max: Int, blank: Boolean = false) =
        getValue(key).jsonPrimitive.let { require(it.isString && (blank || it.content.isNotBlank()) && it.content.length <= max); it.content.trim() }

    inline fun <T> parse(block: () -> T): T = try { block() }
    catch (e: ChatFailure) { throw e }
    catch (_: RuntimeException) { throw ChatFailure("漫画参数无效，请检查版式、分镜、文字或坐标") }
}

internal data class ComicPlan(val draft: ComicBook, val mode: ComicMode, val batch: ToolCall, val count: Int, val appendTo: String? = null, val newBook: Boolean = false, val provider: String = "novelai") {
    val queued get() = appendTo != null || count > ImageChatTools.MAX_IMAGES

    fun rows(): List<JsonObject> {
        val payload = Json.parseToJsonElement(batch.arguments).jsonObject
        return payload["images"]?.jsonArray?.map { it.jsonObject } ?: listOf(payload)
    }

    fun parseItems(base: net.pocketnai.domain.model.GenerationParams, refs: Map<String, String>) =
        rows().mapIndexed { i, row ->
            ImageChatTools.parseWithReferences(batch.copy(id = "${batch.id}-$i", arguments = row.toString()), base, refs)
        }

    fun assemble(images: List<ChatImage>): ComicBook {
        require(images.size == count)
        var i = 0
        return draft.copy(pages = draft.pages.map { page ->
            if (mode == ComicMode.Page) page.withWholeImage(images[i++].relativePath)
            else page.withPanelImages(List(4) { if (it < page.layout.panels.size) images[i++].relativePath else "" })
        })
    }
}

@Serializable
internal data class ComicEdit(
    val book_id: String, val page: Int, val revision: String? = null,
    val letters: List<Layer>? = null, val remove_ids: List<String> = emptyList(), val avoid: List<Area> = emptyList(),
)

@Serializable
internal data class Layer(
    val text: String, val kind: String = "speech", val x: Float, val y: Float, val size: Float? = null,
    val id: String? = null, val speaker: String? = null, val tail: Tail? = null,
    val vertical: Boolean? = null, val box_style: BubbleShape? = null, val rotation_deg: Float? = null,
    val text_color: Long? = null, val fill_color: Long? = null, val stroke_color: Long? = null,
) {
    fun applyTo(previous: Letter?): Letter {
        require(text.isNotBlank() && text.length <= 120 && text.lines().size <= 6 && speaker.orEmpty().length <= 80)
        require(x in 0f..1f && y in 0f..1f && (size == null || size in .024f.. .075f))
        require(rotation_deg == null || rotation_deg in -180f..180f)
        val base = previous ?: Letter(text, size = .036f)
        val nextKind = LetterKind.entries.single { it.name.equals(kind, true) }
        val resolvedBoxStyle = (box_style ?: if (nextKind != base.kind) null else base.boxStyle)
            ?.takeIf { it != nextKind.defaultShape }
        return base.copy(text = text, kind = nextKind,
            x = x, y = y, size = size ?: base.size, speaker = speaker ?: base.speaker, tail = tail ?: base.tail,
            vertical = vertical ?: base.vertical, boxStyle = resolvedBoxStyle,
            rotationDeg = rotation_deg ?: base.rotationDeg, textColor = text_color ?: base.textColor,
            fillColor = fill_color ?: base.fillColor, strokeColor = stroke_color ?: base.strokeColor)
    }
}

@Serializable
data class Area(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    init { require(left >= 0f && right <= 1f && top >= 0f && bottom <= 1f && left < right && top < bottom) }
    fun intersects(o: Area) = left < o.right + .006f && right > o.left - .006f && top < o.bottom + .004f && bottom > o.top - .004f
}

internal fun ComicPage.withArtwork(path: String, panel: Int?): ComicPage {
    if (isWholePage) {
        if (bakedLetters) throw ChatFailure("原图文字无法分离，请明确替换整页")
        if (panel != null) throw ChatFailure("整页底图不能单独换格")
        if (path == fullArt) throw ChatFailure("该图已在此位置")
        return withWholeImage(path)
    }
    if (panel == null || panel !in 1..paths.size) throw ChatFailure("拼页请指定有效格位 panel")
    if (path == pictures[panel - 1]) throw ChatFailure("该图已在此位置")
    return withPanelImage(panel - 1, path)
}
