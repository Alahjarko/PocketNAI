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

object ChatSkillTool {
    const val TOOL_NAME = "load_skill"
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
            fallbackBody = "# 参考图反推与提示词精修\n先通过 get_generation_settings 确认当前服务与已有提示词，按人数主体、外貌神态、服饰材质、构图景别、环境光影分层组织标签，未要求直接生图时优先用 propose_prompt_edit 提交改词卡。",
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
            description = "针对特定作品角色或连续差分/漫画分镜：优先用 web_search 交叉核对官方外貌锚点，锁定统一角色与画风串后用 generate_images 规划多图。",
            fallbackBody = "# 角色考据与连续分镜\n不确定角色设定且搜索可用时先用 web_search 核实外貌服饰锚点；固定角色核心特征与画风串，通过景别与姿态变化调用 generate_images 规划连贯分镜。",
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
                        put("description", "技能目录中列出的 skill_id，例如 tag-craft、multi-character、character-storyboard")
                    })
                })
                put("required", buildJsonArray { add(JsonPrimitive("skill_id")) })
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
                    append("- `").append(skill.id).append("`（").append(skill.name).append("）：")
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
