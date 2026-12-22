package net.pocketnai.domain.chat

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import net.pocketnai.domain.model.GenerationParams
import net.pocketnai.domain.model.ModelCatalog

/** Normalized coordinates always refer to the whole original, never to a thumbnail. */
internal object ReviewTools {
    const val REGION = "inspect_comic_region"
    const val IMAGE = "inspect_image"
    const val INPAINT = "inpaint_image"
    const val MAX_CORRECTIONS = 2

    val rectangle = buildJsonObject {
        put("type", "object")
        put("description", "相对整图的矩形，左上为原点，坐标 0–1")
        val fields = listOf("left", "top", "right", "bottom")
        put("properties", buildJsonObject {
            fields.forEach { put(it, buildJsonObject { put("type", "number") }) }
        })
        put("required", JsonArray(fields.map(::JsonPrimitive)))
    }
    private fun field(type: String) = buildJsonObject { put("type", type) }

    val region = ImageChatTools.function(REGION,
        "查看当前漫画页局部高清校样，按需核对气泡、尾巴和遮挡。仅限审图授权，不修改页面或刷新版本。",
        buildJsonObject {
            put("book_id", field("string")); put("page", field("integer")); put("region", rectangle)
        }, listOf("book_id", "page", "region"))
    val image = ImageChatTools.function(IMAGE,
        "按用户要求查看本对话已生成的图片或放大局部。ref_id 来自生图结果或 get_generation_settings，需用户同意。",
        buildJsonObject { put("ref_id", field("string")); put("region", rectangle) }, listOf("ref_id"))
    val inpaint = ImageChatTools.function(INPAINT,
        "仅用户要求修图时，对本对话的 ref_id 做 NovelAI 矩形蒙版局部重绘。用原图尺寸，描述完整画面与修改目标，逐次确认。",
        buildJsonObject {
            put("ref_id", field("string")); put("region", rectangle)
            put("prompt", field("string")); put("negative_prompt", field("string"))
        }, listOf("ref_id", "region", "prompt", "negative_prompt"))

    @Serializable data class Zoom(val book_id: String, val page: Int, val region: Area)
    @Serializable data class Inspect(val ref_id: String, val region: Area? = null)
    @Serializable private data class Repair(val ref_id: String, val region: Area, val prompt: String, val negative_prompt: String)
    data class RepairPlan(val source: ChatReferenceCandidate, val region: Area, val params: GenerationParams)

    fun source(chat: ChatConversation, ref: String) =
        chat.availableReferenceImages().singleOrNull { it.refId == ref }
            ?: throw ChatFailure("请先核对本对话可用图片")

    fun checkMask(region: Area, base: GenerationParams) {
        if ((region.right - region.left) * (region.bottom - region.top) > .75f)
            throw ChatFailure("局部重绘区域过大，请缩小范围")
        if (!ModelCatalog.profileOf(base.model).supportsInpaint) throw ChatFailure("当前模型不支持局部重绘")
    }

    fun repair(call: ToolCall, chat: ChatConversation, base: GenerationParams): RepairPlan {
        val request = ComicTools.parse { Json.decodeFromString<Repair>(call.arguments) }
        val source = source(chat, request.ref_id)
        val region = request.region
        checkMask(region, base)
        val size = chat.entries.firstNotNullOfOrNull { entry ->
            entry.images.find { it.relativePath == source.relativePath }?.let { it.width to it.height }
                ?: entry.attachments.find { it.relativePath == source.relativePath }?.let { it.width to it.height }
        } ?: throw ChatFailure("原图尺寸不可用")
        // Keep the source aspect ratio so the approved mask cannot drift onto another subject.
        val args = buildJsonObject {
            put("prompt", request.prompt); put("negative_prompt", request.negative_prompt)
            put("width", size.first); put("height", size.second)
        }
        val params = ImageChatTools.parse(call.copy(name = "generate_image", arguments = args.toString()), base)
        return RepairPlan(source, region, params)
    }
}

internal fun Area.padded(x: Float, y: Float) = Area((left - x).coerceAtLeast(0f), (top - y).coerceAtLeast(0f),
    (right + x).coerceAtMost(1f), (bottom + y).coerceAtMost(1f))

internal fun List<Area>.enclosingArea(): Area? = if (isEmpty()) null else
    Area(minOf { it.left }, minOf { it.top }, maxOf { it.right }, maxOf { it.bottom })
