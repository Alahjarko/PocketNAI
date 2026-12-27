package net.pocketnai.domain.agent

import kotlinx.serialization.json.*
import net.pocketnai.domain.chat.*

object AgentTools {
    const val GET_CAPABILITIES = "get_capabilities"
    const val GENERATE_IMAGE = "generate_image"
    const val INPAINT_IMAGE = "inpaint_image"
    const val INSPECT_IMAGE = "inspect_image"
    const val GET_IMAGE_TASK = "get_image_task"
    const val GET_IMAGE_RESULT = "get_image_result"
    const val CANCEL_IMAGE_TASK = "cancel_image_task"
    const val LIST_COMICS = "list_comics"
    const val READ_COMIC = "read_comic"
    const val CREATE_OR_APPEND_COMIC = "create_or_append_comic"
    const val GENERATE_COMIC_PAGES = "generate_comic_pages"
    const val MUTATE_COMIC = "mutate_comic"
    const val LETTER_COMIC_PAGE = "letter_comic_page"

    internal val actions = listOf("replace_art", "switch_mode", "delete_page", "move", "insert", "merge", "undo")

    internal fun automatic(permission: GenerationPermission) = buildJsonArray {
        if (permission.allowsAuto(1, false)) add(GENERATE_IMAGE)
        if (permission.allowsAuto(1, true)) add(GENERATE_COMIC_PAGES)
    }

    /** Only the transport may strip request_id and provider before validating the image envelope. */
    internal fun imageRows(args: JsonObject): List<JsonObject> {
        fun hasPrompt(row: JsonObject) = (row["prompt"] as? JsonPrimitive)?.let { it.isString && it.content.isNotBlank() } == true
        val optionalFields = ImageChatTools.imageFields.keys - "prompt"
        fun stripOptionalNulls(row: JsonObject) =
            JsonObject(row.filterNot { (key, value) -> value is JsonNull && key in optionalFields })
        if ("images" !in args) {
            if (!hasPrompt(args)) throw ChatFailure("请提供有效的 prompt")
            return listOf(stripOptionalNulls(args))
        }
        if ("prompt" in args) {
            val promptValue = args["prompt"]
            val emptyPrompt = promptValue is JsonNull || (promptValue is JsonPrimitive && promptValue.isString && promptValue.content.isBlank())
            if (!emptyPrompt) throw ChatFailure("请只提供 prompt 或 images 其中一项")
        }
        val sharedDefaults = args.filterKeys { it != "images" && it != "prompt" }
        if (sharedDefaults.keys.any { it !in ImageChatTools.imageFields }) {
            throw ChatFailure("请将每张图的参数放在 images 内")
        }
        val effectiveDefaults = sharedDefaults.filterValues { it !is JsonNull }
        val rows = args["images"] as? JsonArray ?: throw ChatFailure("images 必须为数组")
        if (rows.size !in 2..ImageChatTools.MAX_IMAGES) throw ChatFailure("每批 2–12 张，单张请直接传 prompt")
        return rows.map {
            val row = it as? JsonObject ?: throw ChatFailure("批次每一项必须为对象")
            if (!hasPrompt(row) || row.keys.any { key -> key !in ImageChatTools.imageFields })
                throw ChatFailure("批次每项需包含 prompt 和有效的图片参数")
            val cleaned = stripOptionalNulls(row)
            if (effectiveDefaults.isEmpty()) cleaned else JsonObject(effectiveDefaults + cleaned)
        }
    }
}

internal data class ComicRead(
    val bookId: String?, val page: Int?, val firstPage: Int?, val region: Area?,
) {
    companion object {
        private val readFields = setOf("book_id", "scope", "page", "first_page", "region")

        fun parse(args: JsonObject): ComicRead = ComicTools.parse {
            require(args.keys.all { it in readFields })
            val clean = JsonObject(args.filterNot { (key, value) -> value is JsonNull && key in readFields })
            fun number(key: String) = clean[key]?.jsonPrimitive?.let { require(!it.isString && it.int > 0); it.int }
            val page = number("page")
            val first = number("first_page")
            val region = clean["region"]?.let { Json.decodeFromJsonElement<Area>(it) }
            val scope = clean["scope"] ?: JsonPrimitive(if (page == null) "outline" else "page")
            require(if (page == null) scope == JsonPrimitive("outline") && region == null
                else scope == JsonPrimitive("page") && first == null)
            ComicRead(if ("book_id" in clean) with(ComicTools) { clean.text("book_id", 80) } else null, page, first, region)
        }
    }
}
