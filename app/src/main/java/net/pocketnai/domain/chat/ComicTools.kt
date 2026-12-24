package net.pocketnai.domain.chat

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
    const val GENERATE = "generate_comic"
    const val READ = "read_comic_page"
    const val LETTER = "letter_comic_page"
    const val REPLACE = "replace_comic_page"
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
    private val generationFields = ImageChatTools.schema[1].jsonObject.getValue("function").jsonObject
        .getValue("parameters").jsonObject.getValue("properties").jsonObject - "prompt"
    fun generate(mode: ComicMode, preferred: Layout = Layout.Free): JsonObject {
        val native = mode == ComicMode.Page
        val choices = if (native) Layout.nativeChoices else Layout.entries.filterNot { it == Layout.Free }
        val required = if (native) arrayOf("scenes", "negative_prompt") else arrayOf("layout", "scenes", "negative_prompt")
        return ImageChatTools.function(GENERATE,
            "按用户偏好「${mode.title}」创作可编辑的 NovelAI 漫画并保存。${mode.instruction}。会消耗额度，一次传全计划，最多 $MAX_PAGES 页。应用按生图授权自动分批，默认接在当前漫画末尾，仅传新增页。完成后每批最多四页审图排字。",
            buildJsonObject {
                put("book_id", field("string", "续篇才传。本对话已有漫画，追加至末尾"))
                put("new_book", field("boolean", "用户明确要求另开独立作品时才设为 true，与 book_id 互斥"))
                put("title", field("string"))
                put("style", field("string", "共用画风、人物和连续性描述"))
                put("pages", array(record(*required) {
                    val hint = if (native) "默认 ${preferred.name.lowercase()}。free 自由构图，不限固定格数，各页可不同。" else ""
                    put("layout", field("string", hint + "single 单幅、pair 上下双格、strip 竖三格、grid 田字四格", choices.map { it.name.lowercase() }))
                    if (native) put("composition", field("string", "仅 free 使用，英文描述各镜头空间关系、占比、插格或破框。"))
                    put("scenes", array(field("string"), "按阅读顺序描述英文镜头，为文字留白，禁止写入台词或 Text:。固定版式每格恰好一条。"))
                    put("right_to_left", field("boolean"))
                    generationFields.forEach { (key, value) -> put(key, compactSchema(value.jsonObject)) }
                }, "按页顺序，生图参数同 generate_image，宽高为单次出图尺寸"))
            }, listOf("title", "style", "pages"))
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

    val read = ImageChatTools.function(READ, "读取漫画页、图层和版本。用户选择审图后下一轮会收到合成图。一次最多四页。",
        pageArgs, pageArgs.keys.toList())
    val replace = ImageChatTools.function(REPLACE,
        "单页换图并校样。先读页，用本对话已生成的 ref_id 换底图，保留文字。批量换图用 edit_comic action=replace。",
        buildJsonObject {
            pageArgs.forEach { (key, value) -> put(key, value) }
            put("revision", field("string"))
            put("ref_id", field("string", "来自本对话 generated 图片，如 ref_70"))
            put("panel", field("integer", "仅拼页指定格位，从 1 开始，按画面从上到下、同行从左到右"))
        }, listOf("book_id", "page", "revision", "ref_id"))

    val letter = ImageChatTools.function(LETTER, "按版本增改文字，自动避让，返回实际位置和新版本。按 id 修订，省略 id 新增。先看校样再修正。",
        buildJsonObject {
            pageArgs.forEach { (key, value) -> put(key, value) }
            put("revision", field("string"))
            put("letters", array(record("text", "kind", "x", "y") {
                put("id", field("string")); put("text", field("string", "原文，最多 120 字、6 行"))
                put("kind", field("string", choices = LetterKind.entries.map { it.name.lowercase() }))
                put("speaker", field("string")); put("tail", field("string", choices = Tail.entries.map { it.name }))
                put("x", coordinate); put("y", coordinate); put("size", field("number", "字号占页宽 0.024–0.075"))
            }, "只传变动的图层，x/y 为气泡中心"))
            put("remove_ids", array(field("string"), "需要删除的图层"))
            put("avoid", array(record("left", "top", "right", "bottom") {
                listOf("left", "top", "right", "bottom").forEach { put(it, coordinate) }
            }, "人脸、关键动作和格线所在矩形，每次更新重新提供"))
        }, listOf("book_id", "page", "revision", "letters"))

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
            val prompts = if (mode == ComicMode.Page) listOf(whole) else page.activeScenes.map {
                "Single borderless manga panel, no text, no speech bubbles, $style\n$it"
            }
            for (prompt in prompts) images += buildJsonObject {
                put("prompt", prompt)
                p.filterKeys { it in generationFields }.forEach { (key, value) -> put(key, value) }
            }
            page
        }
        val batch = call.copy(name = "generate_images", arguments = buildJsonObject { put("images", JsonArray(images)) }.toString())
        ComicPlan(ComicBook(title, style = style, pages = pages), mode, batch, images.size, appendTo, newBook)
    }

    fun parsePage(p: JsonObject, mode: ComicMode, preferred: Layout, existingArt: Boolean = false): ComicPage {
        val layout = if ("layout" !in p && mode == ComicMode.Page) preferred
            else Layout.entries.single { it.name.equals(p.string("layout"), true) }
        if (layout == Layout.Free && mode != ComicMode.Page) throw ChatFailure("自由分镜需要整页生成")
        val composition = if ("composition" in p) p.text("composition", 4000, true) else ""
        if (composition.isNotEmpty() && layout != Layout.Free) throw ChatFailure("自定义构图请用 free 版式")
        val rtl = p["right_to_left"]?.jsonPrimitive?.boolean ?: false
        if (existingArt && "scenes" !in p)
            return ComicPage(layout = layout, rightToLeft = rtl, composition = composition)
        val scenes = p.getValue("scenes").jsonArray
        if (scenes.isEmpty() || (layout != Layout.Free && scenes.size != layout.panels.size))
            throw ChatFailure("分镜数量与版式不符")
        val slots = MutableList(if (layout == Layout.Free) scenes.size else 4) { "" }
        scenes.forEachIndexed { i, value ->
            require(value.jsonPrimitive.isString && value.jsonPrimitive.content.length in 1..4000 && value.jsonPrimitive.content.isNotBlank())
            slots[if (rtl && layout == Layout.Grid) i xor 1 else i] = value.jsonPrimitive.content
        }
        return ComicPage(layout = layout, rightToLeft = rtl, scenes = slots, composition = composition)
    }

    fun JsonObject.text(key: String, max: Int, blank: Boolean = false) =
        getValue(key).jsonPrimitive.let { require(it.isString && (blank || it.content.isNotBlank()) && it.content.length <= max); it.content.trim() }

    inline fun <T> parse(block: () -> T): T = try { block() }
    catch (e: ChatFailure) { throw e }
    catch (_: RuntimeException) { throw ChatFailure("漫画参数无效，请检查版式、分镜、文字或坐标") }
}

internal data class ComicPlan(val draft: ComicBook, val mode: ComicMode, val batch: ToolCall, val count: Int, val appendTo: String? = null, val newBook: Boolean = false) {
    val queued get() = appendTo != null || count > ImageChatTools.MAX_IMAGES

    fun parseItems(base: net.pocketnai.domain.model.GenerationParams, refs: Map<String, String>) =
        Json.parseToJsonElement(batch.arguments).jsonObject.getValue("images").jsonArray.mapIndexed { i, row ->
            ImageChatTools.parseWithReferences(ToolCall("${batch.id}-$i", "generate_image", row.toString()), base, refs)
        }

    fun assemble(images: List<ChatImage>): ComicBook {
        require(images.size == count)
        var i = 0
        return draft.copy(pages = draft.pages.map { page ->
            if (mode == ComicMode.Page) page.copy(fullArt = images[i++].relativePath)
            else page.copy(pictures = List(4) { if (it < page.layout.panels.size) images[i++].relativePath else "" })
        })
    }
}

@Serializable
internal data class ComicReplacement(
    val book_id: String, val page: Int, val revision: String, val ref_id: String, val panel: Int? = null,
)

@Serializable
internal data class ComicEdit(
    val book_id: String, val page: Int, val revision: String? = null,
    val letters: List<Layer>? = null, val remove_ids: List<String> = emptyList(), val avoid: List<Area> = emptyList(),
)

@Serializable
internal data class Layer(
    val text: String, val kind: String, val x: Float, val y: Float, val size: Float? = null,
    val id: String? = null, val speaker: String? = null, val tail: Tail? = null,
) {
    fun applyTo(previous: Letter?): Letter {
        require(text.isNotBlank() && text.length <= 120 && text.lines().size <= 6 && speaker.orEmpty().length <= 80)
        require(x in 0f..1f && y in 0f..1f && (size == null || size in .024f.. .075f))
        return (previous ?: Letter(text)).copy(text = text, kind = LetterKind.entries.single { it.name.equals(kind, true) },
            x = x, y = y, size = size ?: previous?.size ?: .043f, speaker = speaker ?: previous?.speaker.orEmpty(),
            tail = tail ?: previous?.tail ?: Tail.down_right)
    }
}

@Serializable
data class Area(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    init { require(left >= 0f && right <= 1f && top >= 0f && bottom <= 1f && left < right && top < bottom) }
    fun intersects(o: Area) = left < o.right + .006f && right > o.left - .006f && top < o.bottom + .004f && bottom > o.top - .004f
}

internal fun ComicPage.withArtwork(path: String, panel: Int?): ComicPage {
    if (bakedLetters) throw ChatFailure("原图文字无法分离，请明确替换整页")
    val slot = if (fullArt != null) {
        if (panel != null) throw ChatFailure("整页底图不能单独换格")
        0
    } else {
        if (panel == null || panel !in 1..paths.size) throw ChatFailure("拼页请指定有效格位 panel")
        panel - 1
    }
    if (path == paths[slot]) throw ChatFailure("该图已在此位置")
    return if (fullArt != null) copy(fullArt = path)
        else copy(pictures = pictures.toMutableList().apply { set(slot, path) })
}
