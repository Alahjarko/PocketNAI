package net.pocketnai.domain.chat

import kotlinx.serialization.json.*
import net.pocketnai.domain.model.*

internal fun parseReferences(
    args: JsonObject, profile: ModelProfile, available: Map<String, String>,
): List<ChatReferenceSpec> = buildList {
    fun JsonObject.textField(key: String): String? = this[key]?.let { value ->
        (value as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw ChatFailure("$key 必须为非空字符串")
    }
    fun JsonObject.number(key: String, max: Double, min: Double = 0.0) = this[key]?.let { value ->
        (value as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull?.takeIf { it in min..max }
            ?: throw ChatFailure("$key 必须在 $min–$max 之间")
    }
    fun path(id: String) = available[id] ?: throw ChatFailure("参考图 ID 不可用，请重新核对可用图片")
    val base = args.textField("img2img_ref")
    if (base != null) {
        add(ChatReferenceSpec(base, path(base), ReferenceRole.IMG2IMG, args.number("img2img_strength", 0.99, 0.01) ?: 0.7))
    } else if ("img2img_strength" in args) throw ChatFailure("缺少 img2img_ref")
    if ("precise_kind" in args && "precise_ref" !in args) throw ChatFailure("多图请在各项中指定 kind")
    fun rows(key: String, limit: Int): List<JsonObject> {
        val multi = key + "s"
        val single = args.textField(key)
        if (single != null) {
            if (multi in args) throw ChatFailure("$key 与 $multi 只选一种")
            return listOf(buildJsonObject {
                put("ref_id", single)
                if (key == "precise_ref") args["precise_kind"]?.let { put("kind", it) }
            })
        }
        if (multi !in args) return emptyList()
        val items = args[multi] as? JsonArray ?: throw ChatFailure("$multi 必须为数组")
        if (items.size > limit) throw ChatFailure("$multi 最多 $limit 张")
        return items.map { it as? JsonObject ?: throw ChatFailure("$multi 每项必须为对象") }
    }
    val directors = rows("precise_ref", profile.maxDirectorReferences)
    val vibes = rows("vibe_ref", profile.maxVibeReferences)
    if (directors.isNotEmpty() && vibes.isNotEmpty()) throw ChatFailure("Precise 与 Vibe 不能同时使用")
    if (vibes.isNotEmpty() && !profile.supportsVibeTransfer) throw ChatFailure("Vibe 仅支持 V4.5")
    if (directors.isNotEmpty() && !profile.supportsDirectorReference) throw ChatFailure("当前模型不支持精确参考")
    val precise = directors.isNotEmpty()
    val allowed = setOf("ref_id", "strength", "information_extracted") +
        if (precise) setOf("kind", "fidelity") else emptySet()
    for (item in directors + vibes) {
        if (item.keys.any { it !in allowed }) throw ChatFailure("参考图包含不支持的参数")
        val id = item.textField("ref_id") ?: throw ChatFailure("缺少 ref_id")
        val info = item.number("information_extracted", 1.0)
        if (precise) {
            val kind = item.textField("kind")?.let { label ->
                DirectorReferenceKind.entries.firstOrNull { it.apiValue == label }
                    ?: throw ChatFailure("未知的精确参考类型")
            } ?: DirectorReferenceKind.DEFAULT
            val fidelity = item.number("fidelity", 1.0)
            val normalized = kind.normalizeFor(profile) ?: throw ChatFailure("当前模型不支持该服装参考类型")
            if (!profile.supportsDirectorFidelity && ((info ?: 1.0) != 1.0 || (fidelity ?: 1.0) != 1.0))
                throw ChatFailure("V5 保真度和信息提取固定为 1")
            add(ChatReferenceSpec(id, path(id), ReferenceRole.DIRECTOR,
                item.number("strength", profile.directorStrengthRange.max), normalized, fidelity, info))
        } else {
            add(ChatReferenceSpec(id, path(id), ReferenceRole.VIBE, item.number("strength", 1.0), information = info))
        }
    }
}
