package net.pocketnai.domain.chat

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable
data class ChatSkill(
    val id: String,
    val name: String,
    val description: String,
    val builtIn: Boolean = false,
    val enabled: Boolean = true,
    val customized: Boolean = false,
)

data class ImportedSkillMarkdown(
    val name: String,
    val description: String,
    val body: String,
)

@Serializable
data class SkillProposal(
    val proposalId: String = "",
    val skillId: String? = null,
    val name: String,
    val description: String,
    val body: String,
    val updatingExisting: Boolean = false,
    val updatingBuiltIn: Boolean = false,
    val savedSkillId: String? = null,
) {
    fun redacted(secret: String): SkillProposal {
        if (secret.isBlank()) return this
        fun clean(text: String) = text.replace(secret, "[API Key 已隐藏]")
        return copy(
            name = clean(name),
            description = clean(description),
            body = clean(body),
        )
    }
}

object ChatSkillTool {
    const val TOOL_NAME = "load_skill"
    const val PROPOSE_TOOL_NAME = "propose_skill"
    const val MAX_SKILL_BYTES = 64 * 1024
    const val MAX_CUSTOM_SKILLS = 24
    val SAFE_SKILL_ID = Regex("^[a-z0-9][a-z0-9_-]{1,62}$")

    data class BuiltInSpec(
        val id: String,
        val name: String,
        val shortLabel: String,
        val description: String,
        val fallbackBody: String,
    )

    val BUILT_INS: List<BuiltInSpec> = listOf(
        BuiltInSpec(
            id = "tag-craft",
            name = "参考图反推与提示词精修",
            shortLabel = "Tag 精修",
            description = "拆解参考图或自然语言中的主体、服饰材质、镜头景别与光影层次，组织规范的英文 NovelAI 标签权重并联动改词卡。",
            fallbackBody = "# 参考图反推与提示词精修\n先通过 get_capabilities 确认当前服务与已有提示词，按人数主体、外貌神态、服饰材质、构图景别、环境光影分层组织标签，未要求直接生图时优先用 propose_prompt_edit 提交改词卡。",
        ),
        BuiltInSpec(
            id = "multi-character",
            name = "多角色互动与坐标编排",
            shortLabel = "多角色编排",
            description = "规划双人或多人同框构图、source#/target# 视线动作互动与防串色隔离，拆分基础场景提示词与 V4.5/V5 独立角色坐标槽位。",
            fallbackBody = "# 多角色互动与坐标编排\n基础 prompt 只写总人数、公共场景与统一光影；每个角色外貌与专属服饰拆入独立 characters 槽位，合理使用 source#/target# 与角色专属逆向词防止串色。",
        ),
        BuiltInSpec(
            id = "character-storyboard",
            name = "角色考据与连续分镜",
            shortLabel = "考据与分镜",
            description = "针对特定作品角色或连续差分/漫画分镜：优先用 web_search 交叉核对官方外貌锚点，锁定统一角色与画风串后用 generate_image 的 images 规划多图。",
            fallbackBody = "# 角色考据与连续分镜\n不确定角色设定且搜索可用时先用 web_search 核实外貌服饰锚点；固定角色核心特征与画风串，通过景别与姿态变化调用 generate_image 的 images 规划连贯分镜。",
        ),
        BuiltInSpec(
            id = "v5-comic-page",
            name = "V5 漫画",
            shortLabel = "漫画",
            description = "按剧情自由分镜，编排角色、对白与旁白，生成可编辑的漫画草稿。",
            fallbackBody = "# V5 漫画\n优先 generate_comic_pages，整页默认 free，按故事逐页安排 composition 和 scenes。逐格拼页只用固定版式。用 read_comic 读取校样，再用 letter_comic_page 排字。仅要求原图直接出字时，一页四格只调用一次 generate_image。先写格数与阅读顺序，逐格写位置、动作、气泡归属与无尾旁白框。有字页加 text 和语言标签，主 prompt 末尾只写一次 Text:，按阅读顺序列原文，段间空一行，后面不加标签。无字页省略文字块。多页才用 generate_image 的 images 按页提交。只要提示词时不要出图。",
        ),
    )

    val schema: JsonObject = buildJsonObject {
        put("type", "function")
        put("function", buildJsonObject {
            put("name", TOOL_NAME)
            put("description", "按需读取指定内置或自定义创作技能（Skill）的完整指南，不消耗生图额度。遇到对应专项创作任务时先调用。")
            put("parameters", buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject {
                    put("skill_id", buildJsonObject {
                        put("type", "string")
                        put("description", "技能目录中列出的 skill_id，例如 tag-craft、multi-character、character-storyboard、v5-comic-page")
                    })
                })
                put("required", buildJsonArray { add(JsonPrimitive("skill_id")) })
            })
        })
    }

    val proposeSchema: JsonObject = buildJsonObject {
        put("type", "function")
        put("function", buildJsonObject {
            put("name", PROPOSE_TOOL_NAME)
            put(
                "description",
                "向用户提交一张创作技能建议卡，用于新建自定义技能或更新/覆盖已有内置或自定义技能。不会静默改写文件，用户可在卡片中预览、编辑并一键保存到技能库或挂载到本轮。",
            )
            put("parameters", buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject {
                    put("skill_id", buildJsonObject {
                        put("type", "string")
                        put(
                            "description",
                            "可选。更新已有内置或自定义技能时填其 skill_id（如 tag-craft 或已有自定义 ID）；新建自定义技能时可留空，或填 2-63 位小写字母/数字/连字符/下划线标识。",
                        )
                    })
                    put("name", buildJsonObject {
                        put("type", "string")
                        put("description", "简明的技能名称（最多 48 字）")
                    })
                    put("description", buildJsonObject {
                        put("type", "string")
                        put("description", "一句话触发说明，放进技能目录用于判断何时自动调用 load_skill（最多 200 字）")
                    })
                    put("content", buildJsonObject {
                        put("type", "string")
                        put("description", "完整的技能指南 Markdown 正文（写出适用场景、分步规范与可用工具配合方式，不超过 64 KiB）")
                    })
                })
                put("required", buildJsonArray {
                    add(JsonPrimitive("name"))
                    add(JsonPrimitive("description"))
                    add(JsonPrimitive("content"))
                })
            })
        })
    }

    fun parseSkillId(call: ToolCall): String {
        if (call.name != TOOL_NAME) throw ChatFailure("未知技能工具")
        if (call.arguments.length > 4096) throw ChatFailure("技能参数过长")
        val obj = runCatching { Json.parseToJsonElement(call.arguments) as? JsonObject }.getOrNull()
            ?: throw ChatFailure("技能调用参数格式不正确")
        val id = obj.string("skill_id")?.trim()?.lowercase().orEmpty()
        if (!SAFE_SKILL_ID.matches(id)) throw ChatFailure("无效的 skill_id")
        return id
    }

    fun parseProposal(call: ToolCall, existingSkills: List<ChatSkill>): SkillProposal {
        if (call.name != PROPOSE_TOOL_NAME) throw ChatFailure("未知技能工具")
        if (call.arguments.length > 96 * 1024) throw ChatFailure("技能建议内容过长")
        val obj = runCatching { Json.parseToJsonElement(call.arguments) as? JsonObject }.getOrNull()
            ?: throw ChatFailure("技能建议参数格式不正确")
        val allowedKeys = setOf("skill_id", "name", "description", "content")
        if (obj.keys.any { it !in allowedKeys }) throw ChatFailure("技能建议包含不支持的参数")
        fun strField(key: String): String? = obj[key]?.let { el ->
            if (el is JsonNull) null
            else (el as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw ChatFailure("技能字段 $key 须为文字")
        }
        val rawId = strField("skill_id")?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (rawId != null && !SAFE_SKILL_ID.matches(rawId)) {
            throw ChatFailure("技能 ID 仅支持小写字母、数字、连字符与下划线（2–63 字符）")
        }
        val name = strField("name")?.trim().orEmpty()
        val description = strField("description")?.trim()?.replace('\n', ' ').orEmpty()
        val content = strField("content")?.trim().orEmpty()
        if (name.isBlank()) throw ChatFailure("技能建议缺少名称")
        if (description.isBlank()) throw ChatFailure("技能建议缺少触发说明")
        if (content.isBlank()) throw ChatFailure("技能建议缺少正文内容")
        if (content.toByteArray(Charsets.UTF_8).size > MAX_SKILL_BYTES) {
            throw ChatFailure("单个技能内容不能超过 64 KiB")
        }
        val existing = rawId?.let { id -> existingSkills.firstOrNull { it.id == id } }
        val isBuiltIn = rawId != null && BUILT_INS.any { it.id == rawId }
        return SkillProposal(
            proposalId = call.id,
            skillId = rawId,
            name = name.take(48),
            description = description.take(200),
            body = content,
            updatingExisting = existing != null,
            updatingBuiltIn = isBuiltIn,
        )
    }

    /**
     * 解析外部导入的技能 `.md` 文件：
     * - 支持标准 YAML frontmatter（`name` / `description`，兼容单行引号与 `|` / `>` 多行块）；
     * - 无 frontmatter 时自动回退到首个 `#` 标题、文件名与首段正文摘要，导入后即可直接保存。
     */
    fun parseImportedMarkdown(raw: String, fileName: String? = null): ImportedSkillMarkdown {
        val normalized = raw.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')
        var frontName = ""
        var frontDesc = ""
        var bodyText = normalized

        val lines = normalized.lines()
        val firstNonBlank = lines.indexOfFirst { it.isNotBlank() }
        if (firstNonBlank >= 0 && lines[firstNonBlank].trim() == "---") {
            val closeIdx = ((firstNonBlank + 1) until lines.size).firstOrNull { idx ->
                val t = lines[idx].trim()
                t == "---" || t == "..."
            }
            if (closeIdx != null) {
                val fm = parseSimpleFrontmatter(lines.subList(firstNonBlank + 1, closeIdx))
                frontName = fm["name"].orEmpty()
                frontDesc = fm["description"].orEmpty()
                val remainder = lines.drop(closeIdx + 1).joinToString("\n").trim()
                bodyText = remainder.ifBlank { normalized.trim() }
            }
        }

        val cleanBody = bodyText.trim()
        val headingName = cleanBody.lineSequence()
            .firstOrNull { it.trimStart().startsWith("#") }
            ?.trimStart('#', ' ', '\t')
            ?.replace("**", "")
            ?.replace("`", "")
            ?.trim()
            .orEmpty()
        val baseFileName = fileName
            ?.substringAfterLast('/')
            ?.substringAfterLast('\\')
            ?.replace(Regex("(?i)\\.(?:markdown|md|txt)$"), "")
            ?.trim()
            .orEmpty()
        val usableFileName = baseFileName.takeUnless { it.equals("skill", ignoreCase = true) && headingName.isNotBlank() }.orEmpty()

        val resolvedName = listOf(frontName, headingName, usableFileName, baseFileName)
            .firstOrNull { it.isNotBlank() }
            ?.replace('\n', ' ')
            ?.trim()
            ?.take(48)
            .orEmpty()

        val firstSummaryLine = extractFirstSummaryLine(cleanBody)
        val resolvedDesc = listOf(frontDesc, firstSummaryLine, resolvedName)
            .firstOrNull { it.isNotBlank() }
            ?.replace(Regex("\\s+"), " ")
            ?.trim()
            ?.take(200)
            .orEmpty()

        return ImportedSkillMarkdown(
            name = resolvedName,
            description = resolvedDesc,
            body = cleanBody,
        )
    }

    private fun parseSimpleFrontmatter(lines: List<String>): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                i++
                continue
            }
            val colon = line.indexOf(':')
            if (colon <= 0 || line.first().isWhitespace()) {
                i++
                continue
            }
            val key = line.substring(0, colon).trim().lowercase()
            val rawVal = line.substring(colon + 1).trim()
            if (rawVal.isEmpty() || rawVal in setOf("|", ">", "|-", ">-", "|+", ">+")) {
                val block = mutableListOf<String>()
                i++
                while (i < lines.size) {
                    val next = lines[i]
                    if (next.isNotBlank() && !next.first().isWhitespace()) break
                    if (next.isNotBlank()) block += next.trim()
                    i++
                }
                val joined = block.joinToString(" ").trim()
                if (joined.isNotEmpty()) result[key] = joined
            } else {
                result[key] = unquoteYamlScalar(rawVal)
                i++
            }
        }
        return result
    }

    private fun unquoteYamlScalar(value: String): String {
        val trimmed = value.trim()
        if (trimmed.length >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
            return trimmed.substring(1, trimmed.length - 1)
                .replace("\\\"", "\"")
                .replace("\\n", " ")
                .trim()
        }
        if (trimmed.length >= 2 && trimmed.startsWith("'") && trimmed.endsWith("'")) {
            return trimmed.substring(1, trimmed.length - 1)
                .replace("''", "'")
                .trim()
        }
        return trimmed
    }

    private fun extractFirstSummaryLine(body: String): String {
        var inFence = false
        for (rawLine in body.lineSequence()) {
            val trimmed = rawLine.trim()
            if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
                inFence = !inFence
                continue
            }
            if (inFence || trimmed.isEmpty()) continue
            if (trimmed.startsWith("#")) continue
            if (trimmed.matches(Regex("^(?:[-*_]\\s*){3,}$"))) continue
            if (trimmed.startsWith("|") && trimmed.contains("---")) continue
            val cleaned = trimmed
                .removePrefix("> ")
                .removePrefix("- ")
                .removePrefix("* ")
                .replace(Regex("^\\d+[.)]\\s+"), "")
                .replace("**", "")
                .replace("__", "")
                .replace("`", "")
                .trim()
            if (cleaned.isNotEmpty()) return cleaned
        }
        return ""
    }

    /**
     * 构造注入系统提示词的技能段落：
     * - 未手动固定的已启用技能只写入一行轻量目录索引（节省上下文，由模型通过 `load_skill` 按需拉取全文）；
     * - 用户在当前会话手动固定（Pinned）的技能直接附带完整指南正文，确保无需额外工具轮次立即生效。
     */
    fun buildSystemSkillPrompt(
        enabledSkills: List<ChatSkill>,
        pinnedBodies: List<Pair<ChatSkill, String>>,
    ): String {
        if (enabledSkills.isEmpty() && pinnedBodies.isEmpty()) return ""
        val pinnedIds = pinnedBodies.map { it.first.id }.toSet()
        val catalogOnly = enabledSkills.filter { it.id !in pinnedIds }
        return buildString {
            if (catalogOnly.isNotEmpty()) {
                append("\n\n## 可用创作技能目录（按需调用 load_skill）\n")
                append("当用户需求契合以下任一技能且本轮尚未加载该技能时，请先调用 `load_skill` 获取完整规范后再作答或调用生图/改词工具：\n")
                catalogOnly.forEach { skill ->
                    val kind = if (skill.builtIn) "内置" else "自定义"
                    append("- `").append(skill.id).append("`（").append(skill.name).append(" · ").append(kind).append("）：")
                        .append(skill.description.replace('\n', ' ').trim()).append('\n')
                }
            }
            if (pinnedBodies.isNotEmpty()) {
                append("\n\n## 用户已主动挂载的当前会话技能（必须严格遵循）\n")
                pinnedBodies.forEach { (skill, body) ->
                    append("\n### [Skill: ").append(skill.name).append(" (`").append(skill.id).append("`)]\n")
                    append(body.trim()).append('\n')
                }
            }
        }
    }
}
