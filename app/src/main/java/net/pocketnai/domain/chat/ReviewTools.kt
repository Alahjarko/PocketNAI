package net.pocketnai.domain.chat

import net.pocketnai.domain.agent.AgentTools
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import net.pocketnai.domain.model.GenerationParams
import net.pocketnai.domain.model.ModelCatalog

/** Normalized coordinates always refer to the whole original, never to a thumbnail. */
internal object ReviewTools {
    const val IMAGE = AgentTools.INSPECT_IMAGE
    const val INPAINT = AgentTools.INPAINT_IMAGE
    const val MAX_CORRECTIONS = 2

    val rectangle = buildJsonObject {
        put("type", "object")
        put("description", "相对整图的矩形，左上为原点，坐标 0–1")
        val fields = listOf("left", "top", "right", "bottom")
        put("properties", buildJsonObject {
            fields.forEach { put(it, buildJsonObject { put("type", "number"); put("minimum", 0); put("maximum", 1) }) }
        })
        put("required", JsonArray(fields.map(::JsonPrimitive)))
    }
    private fun field(type: String) = buildJsonObject { put("type", type) }

    val image = ImageChatTools.function(IMAGE, "查看参考图或结果，可比较修改前的局部。",
        buildJsonObject {
            put("ref_id", field("string")); put("before_ref_id", field("string")); put("region", rectangle)
        }, listOf("ref_id"))
    val inpaint = ImageChatTools.function(INPAINT, "NovelAI 局部重绘，描述完整画面，每次确认。",
        buildJsonObject {
            put("ref_id", field("string")); put("region", rectangle)
            for (key in listOf("model", "prompt", "negative_prompt", "seed", "characters", "use_coords"))
                put(key, ImageChatTools.imageFields.getValue(key))
        }, listOf("ref_id", "region", "prompt"))

    @Serializable data class Inspect(val ref_id: String, val region: Area? = null, val before_ref_id: String? = null)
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
        val request = ComicTools.parse {
            Json.parseToJsonElement(call.arguments).jsonObject.also { args ->
                require(args.keys.all { it in setOf("ref_id", "region", "prompt", "negative_prompt", "model", "seed", "characters", "use_coords") })
            }
        }
        val source = source(chat, request.string("ref_id") ?: throw ChatFailure("请提供 ref_id"))
        val region = ComicTools.parse { Json.decodeFromJsonElement<Area>(request.getValue("region")) }
        val size = chat.entries.firstNotNullOfOrNull { entry ->
            entry.images.find { it.relativePath == source.relativePath }?.let { it.width to it.height }
                ?: entry.attachments.find { it.relativePath == source.relativePath }?.let { it.width to it.height }
        } ?: throw ChatFailure("原图尺寸不可用")
        // Keep the source aspect ratio so the approved mask cannot drift onto another subject.
        val args = buildJsonObject {
            (request - "ref_id" - "region").forEach { (key, value) -> put(key, value) }
            put("width", size.first); put("height", size.second)
        }
        val params = ImageChatTools.parse(call.copy(name = AgentTools.GENERATE_IMAGE, arguments = args.toString()), base)
        checkMask(region, params)
        return RepairPlan(source, region, params)
    }
}

internal fun Area.padded(x: Float, y: Float) = Area((left - x).coerceAtLeast(0f), (top - y).coerceAtLeast(0f),
    (right + x).coerceAtMost(1f), (bottom + y).coerceAtMost(1f))

internal fun List<Area>.enclosingArea(): Area? = if (isEmpty()) null else
    Area(minOf { it.left }, minOf { it.top }, maxOf { it.right }, maxOf { it.bottom })
