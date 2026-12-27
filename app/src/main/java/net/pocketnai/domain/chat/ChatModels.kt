package net.pocketnai.domain.chat

import net.pocketnai.domain.agent.ComicAccessLevel

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable
enum class LlmDialect { AUTO, KIMI, DEEPSEEK, GEMINI, OPENAI_COMPATIBLE }

@Serializable
enum class ChatToolPermission { ASK, SINGLE_IMAGE, FULL }

/** 密钥单独通过 Keystore 保存，不属于可序列化配置。 */
@Serializable
data class LlmConfig(
    val baseUrl: String = "https://api.openai.com/v1",
    val model: String = "",
    val dialect: LlmDialect = LlmDialect.AUTO,
    val thinking: Boolean = true,
    val maxTokens: Int = AUTO_MAX_TOKENS,
    val autoGenerate: Boolean = false,
    val assistantName: String = "绘伴",
    val toolPermission: ChatToolPermission? = null,
    val thinkingEffort: ThinkingEffort? = null,
    val contextTokens: Int = 0,
    val visionReviewEnabled: Boolean = true,
    val comicAccess: Map<String, ComicAccessLevel> = emptyMap(),
) {
    // Existing installations retain their old behavior; FULL is never inferred during migration.
    val effectiveToolPermission: ChatToolPermission get() = toolPermission
        ?: if (autoGenerate) ChatToolPermission.SINGLE_IMAGE else ChatToolPermission.ASK

    val effectiveThinkingEffort: ThinkingEffort get() {
        val saved = thinkingEffort ?: if (thinking) ThinkingEffort.HIGH else ThinkingEffort.OFF
        return if (saved == ThinkingEffort.OFF && OpenAiResponses.requiresReasoning(this)) ThinkingEffort.LOW else saved
    }

    val effectiveContextTokens: Int get() =
        if (contextTokens > 0) contextTokens else KnownModelCatalog.inferContextTokens(model)

    companion object {
        /** 不主动传 max_tokens / maxOutputTokens，交由服务端按模型原生最大输出额度处理。 */
        const val AUTO_MAX_TOKENS = -1
        const val MIN_CUSTOM_MAX_TOKENS = 1024
        const val MAX_CUSTOM_MAX_TOKENS = 262_144
        const val LEGACY_DEFAULT_MAX_TOKENS = 16_384

        fun isValidMaxTokens(value: Int): Boolean =
            value == AUTO_MAX_TOKENS || value in MIN_CUSTOM_MAX_TOKENS..MAX_CUSTOM_MAX_TOKENS
    }
}

@Serializable
data class ChatImage(val imageId: String, val relativePath: String, val width: Int, val height: Int)

@Serializable
data class ChatAttachment(val id: String, val relativePath: String, val mimeType: String, val width: Int, val height: Int,
    val promptContext: ChatImageContext? = null,
    val sensitivePrompt: Boolean = false,
) {
    val hasSensitivePrompt: Boolean get() = sensitivePrompt || promptContext?.let(net.pocketnai.domain.safety.SfwPolicy::isSensitive) == true
    companion object { const val MAX_COUNT = 4 }
}

@Serializable
data class ChatTurnBranch(
    val entries: List<ChatEntry> = emptyList(),
)

@Serializable
data class ChatEntry(
    val id: String,
    val wire: JsonObject,
    val images: List<ChatImage> = emptyList(),
    val notice: String? = null,
    val attachments: List<ChatAttachment> = emptyList(),
    val sources: List<ChatSearchSource> = emptyList(),
    val promptEdit: PromptEdit? = null,
    val skillProposals: List<SkillProposal> = emptyList(),
    val usage: ChatUsageSnapshot? = null,
    val thinkingSeconds: Int? = null,
    val siblings: List<ChatTurnBranch> = emptyList(),
    val siblingIndex: Int = 0,
    val comicBookId: String? = null,
    val comicQueue: ComicCheckpoint? = null,
    val linkedComicIds: List<String> = emptyList(),
) {
    val comicIds: List<String> get() = comicBookId?.let { linkedComicIds + it } ?: linkedComicIds
    val role: String get() = wire.string("role").orEmpty()
    @kotlinx.serialization.Transient
    val content: String = wire.string("content").orEmpty().let { if (role == "assistant") ComicEcho.visible(it) else it }
    internal val hasComicEcho: Boolean get() = role == "assistant" && content != wire.string("content").orEmpty()
    internal fun withoutComicEcho(): ChatEntry =
        if (!hasComicEcho) this else copy(wire = JsonObject(wire + ("content" to JsonPrimitive(content))))

    val reasoning: String get() = wire.string("reasoning_content") ?: wire.string("reasoning").orEmpty()
    val calls: List<ToolCall> get() = (wire["tool_calls"] as? JsonArray).orEmpty().mapNotNull {
        val obj = it as? JsonObject ?: return@mapNotNull null
        val fn = obj["function"] as? JsonObject ?: return@mapNotNull null
        val id = obj.string("id") ?: return@mapNotNull null
        ToolCall(id, fn.string("name").orEmpty(), fn.string("arguments").orEmpty())
    }
}

/** An interrupted display draft may be kept, but its incomplete calls are never actionable. */
fun interruptedChatEntry(id: String, partial: JsonObject?, notice: String): ChatEntry? {
    if (partial == null) return null
    val wire = JsonObject(ChatProtocol.assistant(partial).filterKeys { it != "tool_calls" })
    val entry = ChatEntry(id, wire, notice = notice).withoutComicEcho()
    return entry.takeIf { it.content.isNotBlank() || it.reasoning.isNotBlank() }
}

@Serializable
data class ToolCall(val id: String, val name: String, val arguments: String)

@Serializable
data class ChatConversation(
    val id: String,
    val title: String = "新对话",
    val updatedAt: Long,
    val entries: List<ChatEntry> = emptyList(),
)

data class ChatReferenceCandidate(
    val refId: String,
    val relativePath: String,
    val source: String,
)

@Serializable
data class ChatReferenceSpec(
    val refId: String,
    val relativePath: String,
    val role: net.pocketnai.domain.model.ReferenceRole,
    val strength: Double? = null,
    val directorKind: net.pocketnai.domain.model.DirectorReferenceKind? = null,
    val fidelity: Double? = null,
    val information: Double? = null,
)

/** 按对话出现顺序列出可作为参考图的图片（用户附件与已生成图片），跳过矢量图并按路径去重。 */
fun ChatConversation.availableReferenceImages(): List<ChatReferenceCandidate> {
    val seen = mutableSetOf<String>()
    val result = mutableListOf<ChatReferenceCandidate>()
    for (entry in entries) {
        for (att in entry.attachments) {
            if (att.relativePath.isNotBlank() && !att.relativePath.endsWith(".svg", ignoreCase = true) && seen.add(att.relativePath)) {
                result += ChatReferenceCandidate("ref_${result.size + 1}", att.relativePath, "attachment")
            }
        }
        for (img in entry.images) {
            if (img.relativePath.isNotBlank() && !img.relativePath.endsWith(".svg", ignoreCase = true) && seen.add(img.relativePath)) {
                result += ChatReferenceCandidate("ref_${result.size + 1}", img.relativePath, "generated")
            }
        }
    }
    return result
}

fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

/** 服务端误回显认证值时也不进入界面、工具参数或普通历史。 */
fun JsonObject.withoutSecret(secret: String): JsonObject {
    if (secret.isEmpty()) return this
    fun clean(value: JsonElement): JsonElement = when (value) {
        is JsonObject -> JsonObject(value.mapValues { clean(it.value) })
        is JsonArray -> JsonArray(value.map(::clean))
        is JsonPrimitive -> if (value.isString && secret in value.content) JsonPrimitive(value.content.replace(secret, "[API Key 已隐藏]")) else value
    }
    return clean(this) as JsonObject
}

fun wireMessage(role: String, content: String, toolCallId: String? = null): JsonObject = buildJsonObject {
    put("role", role); put("content", content)
    toolCallId?.let { put("tool_call_id", it) }
}

/** Finish the open batch before sending feedback. Providers may reuse tool IDs across turns. */
internal fun ChatConversation.declinePendingTools(): ChatConversation {
    val start = entries.indexOfLast { it.role == "assistant" }
    if (start < 0) return this
    val completed = entries.drop(start + 1).mapNotNull { it.wire.string("tool_call_id") }.toSet()
    val cancelled = entries[start].calls.filterNot { it.id in completed }.map { call ->
        val result = """{"status":"cancelled","message":"用户已用新消息替代本次确认。停止原计划，按最新意见回复，不自动重试。"}"""
        ChatEntry(java.util.UUID.randomUUID().toString(), wireMessage("tool", result, call.id), notice = "已取消待确认操作")
    }
    return copy(entries = entries + cancelled)
}

/** 重新打开对话时只补齐未完成的工具结果，绝不自动重发图片请求。 */
fun ChatConversation.recoverInterruptedTools(): ChatConversation {
    val result = mutableListOf<ChatEntry>()
    var i = 0
    while (i < entries.size) {
        val entry = entries[i]
        result += entry
        val calls = entry.calls
        if (entry.role == "assistant" && calls.isNotEmpty()) {
            val replied = mutableSetOf<String>()
            var j = i + 1
            while (j < entries.size && entries[j].role == "tool") {
                entries[j].wire.string("tool_call_id")?.let(replied::add)
                result += entries[j]
                j++
            }
            calls.filter { it.id !in replied }.forEach { call ->
                result += ChatEntry(
                    "interrupted-${entry.id}-${call.id}",
                    wireMessage("tool", "{\"status\":\"interrupted\",\"message\":\"上次任务已中断，未自动重试。\"}", call.id),
                    notice = "上次工具任务已中断",
                )
            }
            i = j
        } else {
            i++
        }
    }
    return copy(entries = result)
}

/** 修改某条用户或助手消息的正文，保留原有附件、思考与工具字段。 */
fun ChatConversation.editEntry(entryId: String, newText: String): ChatConversation? {
    val index = entries.indexOfFirst { it.id == entryId }
    if (index < 0) return null
    val target = entries[index]
    if (target.role != "user" && target.role != "assistant") return null
    val updatedWire = JsonObject(target.wire + ("content" to JsonPrimitive(newText)))
    return copy(entries = entries.mapIndexed { i, entry -> if (i == index) entry.copy(wire = updatedWire) else entry })
}

/**
 * 为「重试」截断对话：
 * - 若选中用户消息，截断该消息之后的所有内容（保留该用户消息及附件）；
 * - 若选中助手消息，回溯到它所属的那条用户消息，一并清掉该轮旧回复与中间工具调用。
 * 返回截断后的对话与被截掉的条目（供清理孤立附件）。
 */
fun ChatConversation.truncateForRetry(entryId: String): Pair<ChatConversation, List<ChatEntry>>? {
    val index = entries.indexOfFirst { it.id == entryId }
    if (index < 0) return null
    val userIndex = when (entries[index].role) {
        "user" -> index
        "assistant" -> (index - 1 downTo 0).firstOrNull { entries[it].role == "user" } ?: return null
        else -> return null
    }
    val kept = entries.take(userIndex + 1)
    val dropped = entries.drop(userIndex + 1)
    return copy(entries = kept) to dropped
}

/** 递归枚举当前条目及其所有同楼层候选分支中的条目（用于保护非激活版本引用的图片与附件不被误清理）。 */
fun ChatEntry.allNestedEntries(): Sequence<ChatEntry> = sequence {
    yield(this@allNestedEntries)
    siblings.forEach { branch ->
        branch.entries.forEach { child ->
            yieldAll(child.allNestedEntries())
        }
    }
}

/**
 * 为「重试」或「原地改词重发」在当前楼层派生新候选版本（`< N / N >`），保留原回复与附图不丢失。
 */
fun ChatConversation.forkTurnVariant(entryId: String, newUserText: String? = null): ChatConversation? {
    val index = entries.indexOfFirst { it.id == entryId }
    if (index < 0) return null
    val userIndex = when (entries[index].role) {
        "user" -> index
        "assistant" -> (index - 1 downTo 0).firstOrNull { entries[it].role == "user" } ?: return null
        else -> return null
    }
    val currentUser = entries[userIndex]
    val currentTail = entries.drop(userIndex)
    val cleanHead = currentUser.copy(siblings = emptyList(), siblingIndex = 0)
    val nextHeadClean = if (newUserText != null) {
        cleanHead.copy(wire = JsonObject(cleanHead.wire + ("content" to JsonPrimitive(newUserText))))
    } else {
        cleanHead
    }
    if (currentTail.size == 1 && newUserText == null && currentUser.siblings.size <= 1) {
        return copy(entries = entries.take(userIndex) + currentUser)
    }
    val snapshotBranch = ChatTurnBranch(listOf(cleanHead) + currentTail.drop(1))
    val syncedExisting = if (currentUser.siblings.isEmpty()) {
        listOf(snapshotBranch)
    } else {
        val safeIdx = currentUser.siblingIndex.coerceIn(0, currentUser.siblings.lastIndex)
        currentUser.siblings.mapIndexed { i, b -> if (i == safeIdx) snapshotBranch else b }
    }
    val boundedExisting = if (syncedExisting.size >= 16) syncedExisting.drop(syncedExisting.size - 15) else syncedExisting
    val nextSiblings = boundedExisting + ChatTurnBranch(listOf(nextHeadClean))
    val nextSiblingIndex = nextSiblings.lastIndex
    val forkedUser = nextHeadClean.copy(siblings = nextSiblings, siblingIndex = nextSiblingIndex)
    return copy(entries = entries.take(userIndex) + forkedUser)
}

/**
 * 在同一楼层的多个历史候选版本（`< 1 / N >`）之间原地切换，自动同步当前激活分支的最新状态。
 */
fun ChatConversation.switchTurnVariant(userEntryId: String, targetIndex: Int): ChatConversation? {
    val userIndex = entries.indexOfFirst { it.id == userEntryId && it.role == "user" }
    if (userIndex < 0) return null
    val currentUser = entries[userIndex]
    if (currentUser.siblings.size <= 1 || targetIndex !in currentUser.siblings.indices) return null
    val currentSafeIdx = currentUser.siblingIndex.coerceIn(0, currentUser.siblings.lastIndex)
    if (targetIndex == currentSafeIdx) return this
    val cleanHead = currentUser.copy(siblings = emptyList(), siblingIndex = 0)
    val currentBranch = ChatTurnBranch(listOf(cleanHead) + entries.drop(userIndex + 1))
    val syncedSiblings = currentUser.siblings.mapIndexed { i, b -> if (i == currentSafeIdx) currentBranch else b }
    val chosen = syncedSiblings[targetIndex].entries
    if (chosen.isEmpty()) return null
    val restoredHead = chosen.first().copy(siblings = syncedSiblings, siblingIndex = targetIndex)
    return copy(entries = entries.take(userIndex) + restoredHead + chosen.drop(1)).recoverInterruptedTools()
}

/**
 * 从指定消息处分叉出一条独立新对话：
 * - 若该消息是带 `tool_calls` 的助手消息，自动把紧随其后的配对 `tool` 结果一起带入分支，
 *   再经 [recoverInterruptedTools] 兜底，避免悬空 `tool_call_id` 引发 400。
 * - 所有条目分配全新 id，避免与原对话共享界面状态键；附件文件按引用计数安全共享。
 */
fun ChatConversation.branchAt(
    entryId: String,
    newConversationId: String,
    now: Long,
    idGenerator: () -> String = { java.util.UUID.randomUUID().toString() },
): ChatConversation? {
    val index = entries.indexOfFirst { it.id == entryId }
    if (index < 0) return null
    var end = index
    val pendingCallIds = entries[index].calls.map { it.id }.toMutableSet()
    while (pendingCallIds.isNotEmpty() && end + 1 < entries.size && entries[end + 1].role == "tool") {
        end++
        entries[end].wire.string("tool_call_id")?.let(pendingCallIds::remove)
    }
    val baseTitle = title.ifBlank { "新对话" }
    val branchTitle = if (baseTitle.endsWith(" · 分支")) baseTitle else "${baseTitle.take(40)} · 分支"
    val cloned = entries.take(end + 1).map { it.copy(id = idGenerator()) }
    return ChatConversation(
        id = newConversationId,
        title = branchTitle,
        updatedAt = now,
        entries = cloned,
    ).recoverInterruptedTools()
}

open class ChatFailure(val userMessage: String, val uncertain: Boolean = true) : Exception(userMessage)

interface ChatClient {
    suspend fun models(config: LlmConfig, apiKey: String): List<String>
    suspend fun discoveredModels(config: LlmConfig, apiKey: String): List<DiscoveredModel> =
        models(config, apiKey).map { DiscoveredModel(it) }
    suspend fun complete(
        config: LlmConfig, apiKey: String, messages: List<JsonObject>, tools: JsonArray,
        onPartial: (JsonObject) -> Unit = {},
    ): JsonObject
}

interface ChatImageGenerator {
    fun currentParams(): net.pocketnai.domain.model.GenerationParams
    fun openAiParams(): net.pocketnai.domain.openai.OpenAiImageParams? = null
    fun promptSnapshot() = PromptEdit(beforePrompt = currentParams().prompt, beforeNegative = currentParams().negativePrompt)
    fun applyPromptEdit(edit: PromptEdit): Int? = null
    fun undoPromptEdit(provider: String, revision: Int): Boolean = false
    suspend fun prepare(params: List<net.pocketnai.domain.model.GenerationParams>): List<net.pocketnai.domain.model.GenerationParams> = params
    suspend fun prepareReferences(
        specs: List<ChatReferenceSpec>,
        model: net.pocketnai.domain.model.ImageModel?,
    ): List<net.pocketnai.domain.model.ReferenceImage> = emptyList()
    suspend fun prepareInpaint(source: ChatReferenceCandidate, area: Area, params: net.pocketnai.domain.model.GenerationParams):
        List<net.pocketnai.domain.model.ReferenceImage> = throw ChatFailure("局部重绘暂不可用")
    fun authorizationKey(): String?
    suspend fun quote(params: net.pocketnai.domain.model.GenerationParams): ChatImageQuote
    suspend fun quote(
        params: net.pocketnai.domain.model.GenerationParams,
        references: List<net.pocketnai.domain.model.ReferenceImage>,
    ): ChatImageQuote {
        if (references.any { it.role == net.pocketnai.domain.model.ReferenceRole.INPAINT_MASK })
            throw ChatFailure("当前生图服务不支持局部重绘报价")
        return quote(params)
    }
    suspend fun generate(params: net.pocketnai.domain.model.GenerationParams, account: String?, beforeSend: suspend () -> Unit, onImage: (ChatImage) -> Unit): List<ChatImage>
    suspend fun generate(
        params: net.pocketnai.domain.model.GenerationParams,
        references: List<net.pocketnai.domain.model.ReferenceImage>,
        account: String?,
        beforeSend: suspend () -> Unit,
        onImage: (ChatImage) -> Unit,
    ): List<ChatImage> {
        if (references.any { it.role == net.pocketnai.domain.model.ReferenceRole.INPAINT_MASK })
            throw ChatFailure("当前生图服务不支持局部重绘")
        return generate(params, account, beforeSend, onImage)
    }
    suspend fun quoteOpenAi(params: net.pocketnai.domain.openai.OpenAiImageParams): ChatImageQuote =
        throw ChatFailure("OpenAI 图片生成未配置")
    suspend fun quoteOpenAi(
        params: net.pocketnai.domain.openai.OpenAiImageParams,
        references: List<net.pocketnai.domain.model.ReferenceImage>,
    ): ChatImageQuote = quoteOpenAi(params)
    suspend fun generateOpenAi(
        params: net.pocketnai.domain.openai.OpenAiImageParams,
        account: String?,
        beforeSend: suspend () -> Unit,
        onImage: (ChatImage) -> Unit,
    ): List<ChatImage> = throw ChatFailure("OpenAI 图片生成未配置")
    suspend fun generateOpenAi(
        params: net.pocketnai.domain.openai.OpenAiImageParams,
        references: List<net.pocketnai.domain.model.ReferenceImage>,
        account: String?,
        beforeSend: suspend () -> Unit,
        onImage: (ChatImage) -> Unit,
    ): List<ChatImage> = generateOpenAi(params, account, beforeSend, onImage)
}
