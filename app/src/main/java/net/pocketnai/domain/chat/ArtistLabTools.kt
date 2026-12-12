package net.pocketnai.domain.chat

import kotlinx.serialization.json.*
import net.pocketnai.domain.artistlab.ArtistLabForm
import net.pocketnai.domain.model.GenerationParams
import kotlin.random.Random

object ArtistLabTools {
    private fun field(type: String, label: String) = buildJsonObject {
        put("type", type)
        put("description", label)
    }

    val list = ImageChatTools.function("list_lab_artists", "按用户要求查询抽卡实验室已启用的画师标签。", buildJsonObject {
        put("query", field("string", "可选，画师名称片段"))
        put("offset", field("integer", "起始位置，从 0 开始，每页 80 位"))
    }, emptyList())

    private val fields = buildJsonObject {
        val image = ImageChatTools.schema[1].jsonObject["function"]!!.jsonObject["parameters"]!!.jsonObject["properties"]!!.jsonObject
        for (key in listOf("prompt", "negative_prompt", "characters", "use_coords", "seed")) put(key, image.getValue(key))
        put("count", field("integer", "用户要求的实验张数 1–10000"))
        put("artist_count", field("integer", "每张画师数 1–10，含锁定画师"))
        put("locked_artists", buildJsonObject {
            put("type", "array")
            put("items", field("string", "list_lab_artists 返回的完整标签，最多锁定 3 位"))
        })
        put("min_weight", field("number", "最低权重 0.5–1.5，步长 0.05"))
        put("max_weight", field("number", "最高权重 0.5–1.5，步长 0.05"))
        put("tiered_weights", field("boolean", "是否主高辅低"))
    }
    val propose = ImageChatTools.function("propose_artist_lab",
        "用户明确要求画师抽卡实验时，创建确认卡。使用当前 NovelAI 设置，固定基础词和每个角色，正负词不带 artist:。始终由用户确认，不能改用普通生图绕过。",
        fields, listOf("prompt", "count", "artist_count"))

    private fun args(call: ToolCall) = runCatching { Json.parseToJsonElement(call.arguments).jsonObject }
        .getOrElse { throw ChatFailure("抽卡参数格式错误") }

    private fun JsonObject.integer(key: String, range: IntRange): Int =
        (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull?.takeIf { it in range }
            ?: throw ChatFailure("$key 必须是 ${range.first}–${range.last} 的整数")

    fun catalog(call: ToolCall, active: List<String>): String {
        val data = args(call)
        if (data.keys.any { it !in setOf("query", "offset") }) throw ChatFailure("画师查询参数无效")
        val query = data["query"]?.let { (it as? JsonPrimitive)?.takeIf { value -> value.isString }?.content
            ?: throw ChatFailure("画师名必须是文本") }.orEmpty()
        val matches = active.filter { it.contains(query, ignoreCase = true) }
        val offset = if ("offset" in data) data.integer("offset", 0..matches.size) else 0
        return buildJsonObject {
            put("total", matches.size)
            put("artists", JsonArray(matches.drop(offset).take(80).map(::JsonPrimitive)))
            if (offset + 80 < matches.size) put("next_offset", offset + 80)
        }.toString()
    }

    fun parse(call: ToolCall, current: GenerationParams, active: List<String>): ArtistLabForm {
        val data = args(call)
        if (data.keys.any { it !in fields }) throw ChatFailure("抽卡参数包含不支持的字段")
        val artists = data.integer("artist_count", 1..10)
        val locked = data["locked_artists"]?.let { value ->
            (value as? JsonArray)?.map { tag ->
                (tag as? JsonPrimitive)?.takeIf { it.isString && it.content in active }?.content
                    ?: throw ChatFailure("请使用已启用的完整画师标签")
            } ?: throw ChatFailure("locked_artists 必须是数组")
        }.orEmpty()
        if (locked.distinct().size != locked.size || locked.size > minOf(3, artists)) throw ChatFailure("锁定画师重复或过多")
        fun weight(key: String, fallback: Int): Int {
            if (key !in data) return fallback
            val value = (data[key] as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull
                ?.takeIf { it in 0.5..1.5 } ?: throw ChatFailure("权重须在 0.5–1.5 之间")
            val ticks = kotlin.math.round(value * 20).toInt()
            if (ticks / 20.0 != value) throw ChatFailure("画师权重步长为 0.05")
            return ticks
        }
        val min = weight("min_weight", 10)
        val max = weight("max_weight", 30)
        if (min > max) throw ChatFailure("最低权重不能大于最高权重")
        val tiered = data["tiered_weights"]?.let {
            (it as? JsonPrimitive)?.takeUnless { value -> value.isString }?.booleanOrNull ?: throw ChatFailure("阶梯权重必须为布尔值")
        } ?: false
        val image = buildJsonObject {
            for (key in listOf("prompt", "negative_prompt", "characters", "use_coords", "seed")) data[key]?.let { put(key, it) }
            if ("negative_prompt" !in data) put("negative_prompt", "")
        }
        val parsed = ImageChatTools.parse(ToolCall(call.id, "generate_image", image.toString()), current)
        if (current.isMediumEffort && parsed.negativePrompt.isNotBlank()) throw ChatFailure("Medium 使用固定排除词，请改用 High 或留空")
        val seed = if ("seed" in data) parsed.baseSeed else Random.nextLong(GenerationParams.MAX_SEED + 1)
        return ArtistLabForm(parsed.prompt, parsed.negativePrompt, seed.toString(), data.integer("count", 1..10000).toString(),
            artists, min, max, locked, tiered, parsed.characters, parsed.useCharacterCoordinates)
    }
}
