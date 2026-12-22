package net.pocketnai.domain.chat

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.net.URI
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * 统一的思考强度档位。不同上游协议在 [ChatProtocol] 与 [GeminiProtocol] 中按模型家族映射为合法字段。
 */
@Serializable
enum class ThinkingEffort(val label: String, val shortLabel: String) {
    OFF("关闭", "关"),
    AUTO("自动", "自动"),
    LOW("低", "低"),
    MEDIUM("中", "中"),
    HIGH("高", "高"),
    MAX("极高", "极高");

    val isEnabled: Boolean get() = this != OFF
}

/** 模型列表拉取结果：区分「接口明确返回的上下文窗口」与「本地常见模型推断值」。 */
data class DiscoveredModel(
    val id: String,
    val reportedContextTokens: Int? = null,
) {
    val suggestedContextTokens: Int
        get() = reportedContextTokens ?: KnownModelCatalog.inferContextTokens(id)
}

/** 单轮服务端返回的真实 Token 统计（不含下一轮会被裁剪掉的单次内部思考 Tokens，以便准确反映后续上下文占用）。 */
@Serializable
data class ChatUsageSnapshot(
    val promptTokens: Int,
    val completionTokens: Int = 0,
    val reasoningTokens: Int = 0,
) {
    /** 本轮结束后进入下一轮上下文的有效累计 Tokens（输入 + 不含思考的正文/工具输出）。 */
    val retainedContextTokens: Int
        get() = (promptTokens.coerceAtLeast(0) + (completionTokens - reasoningTokens).coerceAtLeast(0))

    companion object {
        const val TRANSIENT_WIRE_KEY = "_usage"

        fun toWireObject(promptTokens: Int, completionTokens: Int, reasoningTokens: Int = 0): JsonObject =
            buildJsonObject {
                put("prompt_tokens", promptTokens)
                put("completion_tokens", completionTokens)
                put("reasoning_tokens", reasoningTokens)
            }

        fun fromReply(reply: JsonObject): ChatUsageSnapshot? {
            val obj = reply[TRANSIENT_WIRE_KEY] as? JsonObject ?: return null
            val prompt = (obj["prompt_tokens"] as? JsonPrimitive)?.intOrNull ?: return null
            if (prompt <= 0) return null
            val completion = (obj["completion_tokens"] as? JsonPrimitive)?.intOrNull?.coerceAtLeast(0) ?: 0
            val reasoning = (obj["reasoning_tokens"] as? JsonPrimitive)?.intOrNull?.coerceAtLeast(0) ?: 0
            return ChatUsageSnapshot(prompt, completion, reasoning)
        }
    }
}

data class ChatContextStatus(
    val usedTokens: Int,
    val limitTokens: Int,
    val fromServerUsage: Boolean,
    val historyTokens: Int,
    val systemTokens: Int,
    val draftTokens: Int,
) {
    val fraction: Float
        get() = if (limitTokens <= 0) 0f else (usedTokens.toFloat() / limitTokens.toFloat()).coerceIn(0f, 1f)

    val percentInt: Int
        get() = if (limitTokens <= 0) 0 else ((usedTokens.toDouble() / limitTokens.toDouble()) * 100.0).roundToInt().coerceAtLeast(if (usedTokens > 0) 1 else 0)
}

object KnownModelCatalog {
    const val MIN_CONTEXT_TOKENS = 4_096
    const val MAX_CONTEXT_TOKENS = 10_000_000
    const val DEFAULT_CONTEXT_TOKENS = 128_000

    val CONTEXT_PRESETS: List<Pair<String, Int>> = listOf(
        "128K" to 128_000,
        "200K" to 200_000,
        "256K" to 262_144,
        "1M" to 1_000_000,
        "2M" to 2_000_000,
    )

    fun isValidContextTokens(value: Int): Boolean =
        value == 0 || value in MIN_CONTEXT_TOKENS..MAX_CONTEXT_TOKENS

    /**
     * 当 `/models` 接口未返回上下文长度字段时，按主流模型家族给出合理初值；用户可随时手动改为 100 万等实际值。
     */
    fun inferContextTokens(modelId: String): Int {
        val m = modelId.trim().lowercase().substringAfterLast('/')
        if (m.isEmpty()) return DEFAULT_CONTEXT_TOKENS
        return when {
            // Gemini 系列：1.5 Pro 支持 2M，其余 1.5 / 2.0 / 2.5 / 3 / 4 全系标准 1M (1,048,576)
            "gemini-1.5-pro" in m -> 2_097_152
            "gemini" in m -> 1_048_576
            // OpenAI 系列：GPT-4.1 为 1M，GPT-5.4+/GPT-6 常见 1M，GPT-5 为 400K，o1/o3/o4 为 200K，GPT-4o 为 128K
            "gpt-4.1" in m -> 1_047_576
            m.startsWith("gpt-6") || m.startsWith("gpt-5.4") || m.startsWith("gpt-5.5") || m.startsWith("gpt-5.6") -> 1_000_000
            m.startsWith("gpt-5") -> 400_000
            Regex("^o[134](?:[-_].*)?$").matches(m) -> 200_000
            // DeepSeek 系列：V4 系列为 1M，V3 / R1 / chat / reasoner 为 128K
            "deepseek-v4" in m || "deepseek-r2" in m -> 1_000_000
            "deepseek" in m -> 128_000
            // Kimi / Moonshot 系列：K3 为 1M，K2 / K2.5 / K2.6 / Coding 为 256K (262,144)
            isKimiK3Model(m) -> 1_000_000
            "kimi-k2" in m || "kimi-for-coding" in m || "kimi-latest" in m -> 262_144
            "moonshot-v1-128k" in m -> 128_000
            "moonshot-v1-32k" in m -> 32_768
            // Claude 系列：5 系 1M，3.5 / 3.7 / 4 系 200K
            "claude" in m && ("-5" in m || "5-" in m) && "3-5" !in m && "3.5" !in m && "4-5" !in m && "4.5" !in m -> 1_000_000
            "claude" in m -> 200_000
            // Qwen / Grok / 其他显式 1m 标记
            "1m" in m -> 1_000_000
            "qwen3.5" in m || "qwen3-max" in m || "grok-4" in m -> 256_000
            else -> DEFAULT_CONTEXT_TOKENS
        }
    }

    /** 判断是否为明确不支持思考参数的纯对话模型（避免向 gpt-4.1 / gpt-4o / moonshot-v1 等误发思考字段导致 400）。 */
    fun isKnownNonReasoningModel(modelId: String): Boolean {
        val m = modelId.trim().lowercase().substringAfterLast('/')
        if (m.isEmpty()) return false
        return m.startsWith("gpt-4o") ||
            m.startsWith("gpt-4.1") ||
            m.startsWith("gpt-4-turbo") ||
            m.startsWith("gpt-3.5") ||
            m.startsWith("gemini-1.5") ||
            (m.startsWith("gemini-2.0-flash") && "thinking" !in m) ||
            m.startsWith("moonshot-v1") ||
            m.startsWith("kimi-k2-0711") ||
            m.startsWith("kimi-k2-0905") ||
            m.startsWith("kimi-k2-instruct") ||
            m.startsWith("kimi-k2-turbo")
    }

    fun isGemini3OrNewer(modelId: String): Boolean {
        val m = modelId.trim().lowercase().substringAfterLast('/')
        return Regex("gemini-(?:[3-9]|\\d{2,})(?:[.-]|$)").containsMatchIn(m)
    }

    fun isGemini4OrNewer(modelId: String): Boolean {
        val m = modelId.trim().lowercase().substringAfterLast('/')
        return Regex("gemini-(?:[4-9]|\\d{2,})(?:[.-]|$)").containsMatchIn(m)
    }

    /** Gemini 3+ 家族中仅 3 系 Flash 支持 `minimal`；Gemini 3 Pro 与 Gemini 4 全系不支持 `minimal` / `none`（最低 `low`）。 */
    fun isGemini3FlashAllowingMinimal(modelId: String): Boolean {
        val m = modelId.trim().lowercase().substringAfterLast('/')
        return m.startsWith("gemini-3") && "flash" in m
    }

    fun isGemini25Pro(modelId: String): Boolean {
        val m = modelId.trim().lowercase().substringAfterLast('/')
        return "gemini-2.5-pro" in m || "gemini-pro-latest" in m
    }

    fun isKimiCodingEndpoint(config: LlmConfig): Boolean =
        "/coding/" in config.baseUrl.lowercase()

    private val kimiK3 = Regex("""(?:kimi-)?k3(?:[.]\d+)*(?:[-_:].+)?""")

    fun isKimiK3Model(modelId: String): Boolean {
        val m = modelId.trim().lowercase().substringAfterLast('/')
        return kimiK3.matches(m)
    }

    fun isKimiEffortModel(config: LlmConfig): Boolean =
        isKimiCodingEndpoint(config) || isKimiK3Model(config.model)

    fun isKimiInherentThinkingOnly(modelId: String): Boolean {
        val m = modelId.trim().lowercase().substringAfterLast('/')
        return "k2-thinking" in m || "k2.7-code" in m
    }

    /** 判断当前 Kimi 请求是否处于开启思考状态（决定多轮 `tool_calls` 历史是否必须携带 `reasoning_content`）。 */
    fun isKimiThinkingActive(config: LlmConfig): Boolean {
        if (isKnownNonReasoningModel(config.model)) return false
        val effort = config.effectiveThinkingEffort
        return when {
            isKimiK3Model(config.model) || isKimiInherentThinkingOnly(config.model) -> true
            isKimiCodingEndpoint(config) -> effort != ThinkingEffort.OFF
            else -> effort.isEnabled
        }
    }

    fun isOpenAiXHighSupported(config: LlmConfig): Boolean {
        val host = runCatching { URI(config.baseUrl.trim()).host?.lowercase().orEmpty() }.getOrDefault("")
        val m = config.model.trim().lowercase().substringAfterLast('/')
        return "openrouter.ai" in host ||
            m.startsWith("gpt-5.2") || m.startsWith("gpt-5.4") ||
            m.startsWith("gpt-5.5") || m.startsWith("gpt-5.6") || m.startsWith("gpt-6")
    }

    fun supportsStreamUsageOption(config: LlmConfig): Boolean {
        val host = runCatching { URI(config.baseUrl.trim()).host?.lowercase().orEmpty() }.getOrDefault("")
        return host == "api.openai.com" ||
            "openrouter.ai" in host ||
            "googleapis.com" in host ||
            "deepseek.com" in host ||
            "moonshot.cn" in host ||
            "moonshot.ai" in host ||
            "kimi.com" in host
    }

    /** 返回当前协议与模型实际支持的思考档位列表，供聊天面板与模型编辑页渲染。 */
    fun supportedEfforts(config: LlmConfig): List<ThinkingEffort> {
        if (OpenAiResponses.requiresReasoning(config)) {
            return listOf(ThinkingEffort.AUTO, ThinkingEffort.LOW, ThinkingEffort.MEDIUM, ThinkingEffort.HIGH, ThinkingEffort.MAX)
        }
        if (isKnownNonReasoningModel(config.model)) {
            return listOf(ThinkingEffort.OFF, ThinkingEffort.AUTO)
        }
        return when (ChatProtocol.dialect(config)) {
            LlmDialect.GEMINI -> {
                if (isGemini3OrNewer(config.model) && !isGemini4OrNewer(config.model)) {
                    listOf(ThinkingEffort.OFF, ThinkingEffort.AUTO, ThinkingEffort.LOW, ThinkingEffort.MEDIUM, ThinkingEffort.HIGH)
                } else {
                    listOf(ThinkingEffort.OFF, ThinkingEffort.AUTO, ThinkingEffort.LOW, ThinkingEffort.MEDIUM, ThinkingEffort.HIGH, ThinkingEffort.MAX)
                }
            }
            LlmDialect.DEEPSEEK -> {
                listOf(ThinkingEffort.OFF, ThinkingEffort.AUTO, ThinkingEffort.LOW, ThinkingEffort.HIGH, ThinkingEffort.MAX)
            }
            LlmDialect.KIMI -> {
                when {
                    isKimiCodingEndpoint(config) ->
                        listOf(ThinkingEffort.OFF, ThinkingEffort.AUTO, ThinkingEffort.LOW, ThinkingEffort.MEDIUM, ThinkingEffort.HIGH)
                    isKimiK3Model(config.model) ->
                        // Kimi K3 系列强制开启推理，仅支持 low / high / max（及默认 AUTO）
                        listOf(ThinkingEffort.AUTO, ThinkingEffort.LOW, ThinkingEffort.HIGH, ThinkingEffort.MAX)
                    isKimiInherentThinkingOnly(config.model) ->
                        listOf(ThinkingEffort.HIGH)
                    else ->
                        // Kimi K2.5 / K2.6 仅支持开关式 thinking.type = enabled / disabled
                        listOf(ThinkingEffort.OFF, ThinkingEffort.HIGH)
                }
            }
            LlmDialect.OPENAI_COMPATIBLE, LlmDialect.AUTO -> {
                if (ChatProtocol.isGoogle(config)) {
                    if (isGemini4OrNewer(config.model) || !isGemini3OrNewer(config.model)) {
                        listOf(ThinkingEffort.OFF, ThinkingEffort.AUTO, ThinkingEffort.LOW, ThinkingEffort.MEDIUM, ThinkingEffort.HIGH, ThinkingEffort.MAX)
                    } else {
                        listOf(ThinkingEffort.OFF, ThinkingEffort.AUTO, ThinkingEffort.LOW, ThinkingEffort.MEDIUM, ThinkingEffort.HIGH)
                    }
                } else if (isOpenAiXHighSupported(config)) {
                    listOf(ThinkingEffort.OFF, ThinkingEffort.AUTO, ThinkingEffort.LOW, ThinkingEffort.MEDIUM, ThinkingEffort.HIGH, ThinkingEffort.MAX)
                } else {
                    listOf(ThinkingEffort.OFF, ThinkingEffort.AUTO, ThinkingEffort.LOW, ThinkingEffort.MEDIUM, ThinkingEffort.HIGH)
                }
            }
        }
    }

    /** 用一句话向用户说明当前模型所选档位实际发出的协议参数。 */
    fun protocolHint(config: LlmConfig): String {
        if (OpenAiResponses.matches(config)) {
            val value = OpenAiResponses.effort(config) ?: return "OpenAI Responses · 模型默认思考强度"
            return "OpenAI Responses · reasoning.effort = $value"
        }
        val effort = config.effectiveThinkingEffort
        if (isKnownNonReasoningModel(config.model)) {
            return "当前模型为常规对话模型，自动省略思考参数以避免服务端报错"
        }
        return when (ChatProtocol.dialect(config)) {
            LlmDialect.GEMINI -> {
                if (isGemini3OrNewer(config.model)) {
                    val offLevel = if (isGemini3FlashAllowingMinimal(config.model)) "minimal" else "low"
                    val maxLevel = if (isGemini4OrNewer(config.model)) "xhigh" else "high"
                    when (effort) {
                        ThinkingEffort.OFF -> "Gemini 3/4 原生协议：发送 thinkingLevel = \"$offLevel\" 并隐藏思考输出"
                        ThinkingEffort.AUTO -> "Gemini 3/4 原生协议：动态思考（不固定 thinkingLevel）"
                        ThinkingEffort.LOW -> "Gemini 3/4 原生协议：发送 thinkingLevel = \"low\""
                        ThinkingEffort.MEDIUM -> "Gemini 3/4 原生协议：发送 thinkingLevel = \"medium\""
                        ThinkingEffort.HIGH -> "Gemini 3/4 原生协议：发送 thinkingLevel = \"high\""
                        ThinkingEffort.MAX -> "Gemini 3/4 原生协议：发送 thinkingLevel = \"$maxLevel\""
                    }
                } else {
                    val budget = gemini25Budget(config.model, effort)
                    when {
                        effort == ThinkingEffort.OFF && isGemini25Pro(config.model) ->
                            "Gemini 2.5 Pro 不可彻底关闭思考，已设为最低预算 128 并隐藏思考"
                        effort == ThinkingEffort.OFF ->
                            "Gemini 2.5 原生协议：发送 thinkingBudget = 0（关闭思考）"
                        effort == ThinkingEffort.AUTO ->
                            "Gemini 2.5 原生协议：发送 thinkingBudget = -1（动态预算）"
                        else ->
                            "Gemini 2.5 原生协议：发送 thinkingBudget = $budget Tokens"
                    }
                }
            }
            LlmDialect.DEEPSEEK -> when (effort) {
                ThinkingEffort.OFF -> "DeepSeek 协议：发送 thinking.type = \"disabled\""
                ThinkingEffort.AUTO -> "DeepSeek 协议：开启 thinking，强度交由服务端默认决定"
                ThinkingEffort.LOW -> "DeepSeek 协议：开启 thinking + reasoning_effort = \"low\""
                ThinkingEffort.MEDIUM, ThinkingEffort.HIGH -> "DeepSeek 协议：开启 thinking + reasoning_effort = \"high\""
                ThinkingEffort.MAX -> "DeepSeek 协议：开启 thinking + reasoning_effort = \"max\""
            }
            LlmDialect.KIMI -> when {
                isKimiCodingEndpoint(config) -> when (effort) {
                    ThinkingEffort.OFF -> "Kimi Coding 协议：发送 reasoning_effort = \"none\""
                    ThinkingEffort.AUTO -> "Kimi Coding 协议：不锁定强度，使用模型默认思考"
                    ThinkingEffort.LOW -> "Kimi Coding 协议：发送 reasoning_effort = \"low\""
                    ThinkingEffort.MEDIUM -> "Kimi Coding 协议：发送 reasoning_effort = \"medium\""
                    ThinkingEffort.HIGH, ThinkingEffort.MAX -> "Kimi Coding 协议：发送 reasoning_effort = \"high\""
                }
                isKimiK3Model(config.model) -> when (effort) {
                    ThinkingEffort.AUTO -> "Kimi K3 协议：常驻推理，不锁定 reasoning_effort（默认 max）"
                    ThinkingEffort.OFF, ThinkingEffort.LOW -> "Kimi K3 协议：常驻推理，发送 reasoning_effort = \"low\""
                    ThinkingEffort.MEDIUM, ThinkingEffort.HIGH -> "Kimi K3 协议：发送 reasoning_effort = \"high\""
                    ThinkingEffort.MAX -> "Kimi K3 协议：发送 reasoning_effort = \"max\""
                }
                isKimiInherentThinkingOnly(config.model) ->
                    "该 Kimi 推理型号内建强制思考，无需额外开关字段"
                else ->
                    if (effort == ThinkingEffort.OFF) "Kimi 协议：发送 thinking.type = \"disabled\""
                    else "Kimi K2 系列仅支持开启/关闭两档：发送 thinking.type = \"enabled\""
            }
            LlmDialect.OPENAI_COMPATIBLE, LlmDialect.AUTO -> {
                val host = runCatching { URI(config.baseUrl.trim()).host?.lowercase().orEmpty() }.getOrDefault("")
                if ("openrouter.ai" in host) {
                    when (effort) {
                        ThinkingEffort.OFF -> "OpenRouter 协议：发送 reasoning.effort = \"none\""
                        ThinkingEffort.AUTO -> "OpenRouter 协议：发送 reasoning.enabled = true"
                        ThinkingEffort.MAX -> "OpenRouter 协议：发送 reasoning.effort = \"xhigh\""
                        else -> "OpenRouter 协议：发送 reasoning.effort = \"${effort.name.lowercase()}\""
                    }
                } else {
                    when (effort) {
                        ThinkingEffort.OFF ->
                            if (ChatProtocol.isGoogle(config)) {
                                val gOff = when {
                                    isGemini3FlashAllowingMinimal(config.model) -> "minimal"
                                    isGemini3OrNewer(config.model) || isGemini25Pro(config.model) -> "low"
                                    else -> "none"
                                }
                                "Google 兼容协议：发送 reasoning_effort = \"$gOff\""
                            } else "已关闭思考：不发送或设为 none"
                        ThinkingEffort.AUTO -> "自动模式：不显式锁定 reasoning_effort，由模型默认策略决定"
                        ThinkingEffort.MAX ->
                            if (ChatProtocol.isGoogle(config)) {
                                "Google 兼容协议：发送 reasoning_effort = \"${if (isGemini4OrNewer(config.model)) "xhigh" else "high"}\""
                            } else {
                                "OpenAI 兼容协议：发送 reasoning_effort = \"${if (isOpenAiXHighSupported(config)) "xhigh" else "high"}\""
                            }
                        else -> "OpenAI 兼容协议：发送 reasoning_effort = \"${effort.name.lowercase()}\""
                    }
                }
            }
        }
    }

    fun gemini25Budget(modelId: String, effort: ThinkingEffort): Int {
        val isPro = isGemini25Pro(modelId)
        return when (effort) {
            ThinkingEffort.OFF -> if (isPro) 128 else 0
            ThinkingEffort.AUTO -> -1
            ThinkingEffort.LOW -> 1_024
            ThinkingEffort.MEDIUM -> 4_096
            ThinkingEffort.HIGH -> 16_384
            ThinkingEffort.MAX -> if (isPro) 32_768 else 24_576
        }
    }

    /** 紧凑格式化 Token 数量（如 `1M`、`1.05M`、`256K`、`18.4K`、`640`）。 */
    fun formatTokensCompact(tokens: Int): String {
        val safe = tokens.coerceAtLeast(0)
        return when {
            safe >= 1_000_000 -> {
                if (safe == 1_048_576 || safe == 1_047_576 || safe == 1_000_000) "1M"
                else if (safe == 2_097_152 || safe == 2_000_000) "2M"
                else {
                    val m = (safe / 100_000.0).roundToInt() / 10.0
                    if (m == m.toLong().toDouble()) "${m.toLong()}M" else "${m}M"
                }
            }
            safe >= 1_000 -> {
                if (safe == 131_072) "128K"
                else if (safe == 262_144) "256K"
                else if (safe == 65_536) "64K"
                else if (safe == 32_768) "32K"
                else if (safe >= 100_000) "${(safe / 1000.0).roundToInt()}K"
                else {
                    val k = (safe / 100.0).roundToInt() / 10.0
                    if (k == k.toLong().toDouble()) "${k.toLong()}K" else "${k}K"
                }
            }
            else -> safe.toString()
        }
    }

    /** 从 `/models` 的单条模型 JSON 对象中提取可能存在的上下文窗口字段。 */
    fun extractReportedContextTokens(obj: JsonObject): Int? {
        val directKeys = listOf(
            "inputTokenLimit",
            "context_length",
            "context_window",
            "max_model_len",
            "max_context_length",
            "input_token_limit",
            "max_input_tokens",
        )
        for (key in directKeys) {
            obj.positiveIntOrNull(key)?.let { if (it >= MIN_CONTEXT_TOKENS) return it }
        }
        (obj["top_provider"] as? JsonObject)?.positiveIntOrNull("context_length")
            ?.takeIf { it >= MIN_CONTEXT_TOKENS }?.let { return it }
        (obj["limits"] as? JsonObject)?.positiveIntOrNull("max_context_tokens")
            ?.takeIf { it >= MIN_CONTEXT_TOKENS }?.let { return it }
        (obj["architecture"] as? JsonObject)?.positiveIntOrNull("context_length")
            ?.takeIf { it >= MIN_CONTEXT_TOKENS }?.let { return it }
        return null
    }

    private fun JsonObject.positiveIntOrNull(key: String): Int? {
        val p = this[key] as? JsonPrimitive ?: return null
        if (p.isString) return null
        val v = p.longOrNull ?: p.doubleOrNull?.toLong() ?: return null
        return v.takeIf { it in 1..MAX_CONTEXT_TOKENS.toLong() }?.toInt()
    }

    /** 估算一段混合中英文与符号文本的 Token 数。 */
    fun estimateTextTokens(text: String): Int {
        if (text.isEmpty()) return 0
        var cjk = 0
        var other = 0
        for (ch in text) {
            val code = ch.code
            if (code in 0x2E80..0x9FFF || code in 0xF900..0xFAFF || code in 0xFF00..0xFFEF || code in 0x3000..0x303F) {
                cjk++
            } else {
                other++
            }
        }
        return ceil(cjk * 0.65 + other * 0.27).toInt().coerceAtLeast(1)
    }

    /**
     * 计算当前会话的实时上下文状态：
     * - 若最近一条已完成助手消息带有服务端实测 [ChatUsageSnapshot]，以其 `retainedContextTokens` 为锚点，
     *   再叠加后续新增条目与当前待发送草稿／附图的估算增量；
     * - 否则按裁剪后的实际出站消息 + 系统提示词 + 工具 Schema + 附图统一估算。
     */
    fun estimateContextStatus(
        config: LlmConfig,
        entries: List<ChatEntry>,
        systemPromptChars: Int,
        draftText: String,
        draftAttachments: List<ChatAttachment>,
        toolsActive: Boolean = true,
    ): ChatContextStatus {
        return historyEstimate(config, entries, systemPromptChars, toolsActive).withDraft(draftText, draftAttachments)
    }

    internal class HistoryEstimate(
        private val base: ChatContextStatus,
        private val empty: Boolean,
    ) {
        fun withDraft(text: String, attachments: List<ChatAttachment>): ChatContextStatus {
            if (empty && text.isBlank() && attachments.isEmpty()) {
                return base.copy(usedTokens = 0, systemTokens = 0, draftTokens = estimateTextTokens(text))
            }
            val draft = estimateTextTokens(text) + attachments.sumOf { att ->
                768 + (att.promptContext?.let { estimateTextTokens(it.asReferenceText()) } ?: 0)
            }
            return base.copy(usedTokens = base.usedTokens + draft, draftTokens = draft)
        }
    }

    internal fun historyEstimate(
        config: LlmConfig, entries: List<ChatEntry>, systemPromptChars: Int, toolsActive: Boolean = true,
    ): HistoryEstimate {
        val system = ceil(systemPromptChars * 0.42).toInt() + if (toolsActive) 620 else 0
        val index = entries.indexOfLast { it.usage != null && it.usage.retainedContextTokens > 0 }
        val anchor = entries.getOrNull(index)?.usage?.retainedContextTokens
        // Preserve provider usage when available. Offline estimates use the same page history as the next request.
        val tail = if (index >= 0) entries.drop(index + 1) else {
            val complete = entries.lastOrNull()?.let { it.role == "assistant" && it.calls.isEmpty() } == true
            if (complete) ComicContext.project(entries, entries.size) else ComicContext.project(entries)
        }
        val tailTokens = estimateEntriesTokens(config, tail)
        val used = (anchor ?: system) + tailTokens
        val history = ((anchor ?: system) - system).coerceAtLeast(0) + tailTokens
        return HistoryEstimate(ChatContextStatus(used, config.effectiveContextTokens, anchor != null,
            history, system, 0), entries.isEmpty())
    }

    private fun estimateEntriesTokens(config: LlmConfig, entries: List<ChatEntry>): Int {
        if (entries.isEmpty()) return 0
        val outbound = ChatProtocol.outboundMessages(config, entries.map { it.wire })
        val wireTokens = outbound.sumOf { elem ->
            val obj = elem as? JsonObject ?: return@sumOf 0
            val content = obj.string("content").orEmpty()
            val reasoning = obj.string("reasoning_content").orEmpty()
            val calls = (obj["tool_calls"] as? JsonArray)?.toString().orEmpty()
            6 + estimateTextTokens(content) + estimateTextTokens(reasoning) + estimateTextTokens(calls)
        }
        val attachmentTokens = entries.sumOf { entry ->
            entry.attachments.sumOf { att ->
                768 + (att.promptContext?.let { estimateTextTokens(it.asReferenceText()) } ?: 0)
            }
        }
        return wireTokens + attachmentTokens
    }
}
