package net.pocketnai.ui.chat

import android.content.Context
import android.content.ContextWrapper
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import net.pocketnai.data.chat.*
import net.pocketnai.data.local.PocketNaiDatabase
import net.pocketnai.domain.chat.*
import net.pocketnai.domain.model.*
import java.io.File
import java.util.UUID
import com.google.common.truth.Truth.assertThat

/** Real ViewModel and Room, isolated preferences/files, fake APIs only. */
internal class ChatAgentAcceptance(base: Context, val image: File,
    private val lab: net.pocketnai.ui.artistlab.ArtistLabViewModel? = null,
    comic: (() -> net.pocketnai.ui.comic.ComicAgent)? = null,
    backgroundTasks: net.pocketnai.domain.task.BackgroundTasks = net.pocketnai.testing.FakeBackgroundTasks()) {
    private val id = UUID.randomUUID().toString()
    private val directory = File(base.cacheDir, "agent-$id").apply { mkdirs() }
    private val context = object : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir() = directory
        override fun getSharedPreferences(name: String, mode: Int) = base.getSharedPreferences("agent-$id-$name", mode)
    }
    private val database = Room.inMemoryDatabaseBuilder(context, PocketNaiDatabase::class.java).build()
    private val settings = LlmSettingsStore(context).apply {
        save(LlmConfig(model = "offline-agent", autoGenerate = true,
            toolPermission = if (lab == null) null else ChatToolPermission.FULL), "test-only-llm-placeholder")
        saveSearch(ChatSearchConfig(enabled = true), "test-only-search-placeholder")
    }
    private val store = ChatStore(database.chatConversationDao(), context.filesDir)
    var generated = 0
    var masked = 0
    var pictureSize = 400 to 1000
    var searches = 0
    var plannedCount = 3
    var failOn = -1
    var proposeOnly = false
    var proposeSkillMode = false
    var editedPrompt: String? = null
    var gate: CompletableDeferred<Unit>? = null
    var onReply: ((List<JsonObject>, JsonArray) -> JsonObject)? = null
    fun otherComicPlans() = runBlocking { store.otherComicPlans("another-conversation") }
    fun savedChat() = runBlocking { store.load(viewModel.state.value.current!!.id)!! }
    fun savedConfig() = LlmSettingsStore(context).config.value
    fun savedLayout() = LlmSettingsStore(context).comicLayout
    fun savedMode() = LlmSettingsStore(context).comicMode
    val viewModel = ChatViewModel(settings, object : ChatClient {
        override suspend fun models(config: LlmConfig, apiKey: String) = emptyList<String>()
        override suspend fun complete(config: LlmConfig, apiKey: String, messages: List<JsonObject>, tools: JsonArray, onPartial: (JsonObject) -> Unit): JsonObject {
            assertThat(messages.toString()).doesNotContain("test-only-llm-placeholder")
            assertThat(messages.toString()).doesNotContain("test-only-search-placeholder")
            assertThat(tools.toString()).contains("web_search")
            assertThat(tools.toString()).contains("propose_skill")
            onReply?.let { return it(messages, tools) }
            val current = messages.drop(messages.indexOfLast { it.string("role") == "user" } + 1)
            val count = current.count { it.string("role") == "tool" }
            if (lab != null) {
                assertThat(tools.toString()).contains("propose_artist_lab")
                if (count > 0) return wireMessage("assistant", "抽卡操作已处理")
                return buildJsonObject {
                    put("role", "assistant")
                    put("tool_calls", buildJsonArray { add(buildJsonObject {
                        put("id", "lab-$id"); put("type", "function")
                        put("function", buildJsonObject {
                            put("name", "propose_artist_lab")
                            put("arguments", """{"prompt":"sfw, blue sky","count":2,"artist_count":3,"seed":123456789,"characters":[{"prompt":"blue coat","negative_prompt":"hat","x":0.3,"y":0.7},{"prompt":"red coat","x":0.7}]}""")
                        })
                    }) })
                }
            }
            if (proposeSkillMode) return if (count > 0) wireMessage("assistant", "技能建议卡已生成，请预览并确认保存。") else buildJsonObject {
                put("role", "assistant"); put("content", "我已为你起草了雨夜霓虹光影技能。")
                put("tool_calls", buildJsonArray { add(buildJsonObject {
                    put("id", "skill-proposal-$id"); put("type", "function")
                    put("function", buildJsonObject {
                        put("name", "propose_skill")
                        put("arguments", """{"skill_id":"neon-noir","name":"霓虹雨夜光影","description":"营造赛博霓虹雨夜与冷暖对比光","content":"# 霓虹雨夜光影\n使用 neon lights, rain, wet reflections 与冷暖互补光。"}""")
                    })
                }) })
            }
            if (proposeOnly) return if (count > 0) wireMessage("assistant", "改词建议已准备好。") else buildJsonObject {
                put("role", "assistant"); put("content", "保持构图，仅调整光线。")
                put("tool_calls", buildJsonArray { add(buildJsonObject {
                    put("id", "prompt-edit-$id"); put("type", "function")
                    put("function", buildJsonObject { put("name", "propose_prompt_edit"); put("arguments", """{"title":"柔化光线","prompt":"soft evening light"}""") })
                }) })
            }
            val name = if (count == 0) "web_search" else "generate_image"
            val arguments = if (count == 0) """{"query":"forest traveler official costume"}"""
            else if (plannedCount == 1) """{"prompt":"sfw, quiet forest","negative_prompt":"lowres"}"""
            else buildJsonObject {
                put("images", buildJsonArray { repeat(plannedCount) { index -> add(buildJsonObject {
                    put("prompt", listOf("sfw, quiet forest", "sfw, sunset coast", "sfw, mountain village").getOrElse(index) { "sfw, landscape panel ${index + 1}" })
                    put("negative_prompt", "lowres")
                }) } })
            }.toString()
            return if (count >= 2) wireMessage("assistant", "已整理本次创作结果，请查看图片与来源。")
            else buildJsonObject {
                put("role", "assistant"); put("content", if (count == 0) "先核对角色资料。" else "准备三张独立分镜。")
                put("tool_calls", buildJsonArray { add(buildJsonObject {
                    put("id", UUID.randomUUID().toString()); put("type", "function")
                    put("function", buildJsonObject { put("name", name); put("arguments", arguments) })
                }) })
            }
        }
    }, store, AgentFiles(context), object : ChatImageGenerator {
        override fun currentParams() = GenerationParams.defaultsFor(ModelCatalog.profileOf(if (comic == null) ImageModel.V4_5_CURATED else ImageModel.V5_FULL))
        override fun applyPromptEdit(edit: PromptEdit): Int { editedPrompt = edit.prompt; return 1 }
        override fun undoPromptEdit(provider: String, revision: Int): Boolean { editedPrompt = null; return true }
        override fun authorizationKey() = "offline-account"
        override suspend fun quote(params: GenerationParams) = ChatImageQuote("预计 2 Anlas", 2)
        override suspend fun prepareInpaint(source: ChatReferenceCandidate, area: Area, params: GenerationParams): List<ReferenceImage> {
            val base = ReferenceImage("source", ReferenceRole.IMG2IMG, 0, source.relativePath,
                params.size.width, params.size.height, 10, "test", 0)
            return net.pocketnai.data.image.MaskImageProcessor(context, net.pocketnai.data.files.GenerationFileStore(context))
                .forChat(base, area, base.width, base.height)
        }
        override suspend fun quote(params: GenerationParams, references: List<ReferenceImage>) = quote(params)
        override suspend fun generate(params: GenerationParams, references: List<ReferenceImage>, account: String?,
            beforeSend: suspend () -> Unit, onImage: (ChatImage) -> Unit): List<ChatImage> {
            if (references.any { it.role == ReferenceRole.INPAINT_MASK }) {
                check(references.map { it.role } == listOf(ReferenceRole.IMG2IMG, ReferenceRole.INPAINT_MASK))
                masked++
            }
            return generate(params, account, beforeSend, onImage)
        }
        override suspend fun generate(params: GenerationParams, account: String?, beforeSend: suspend () -> Unit, onImage: (ChatImage) -> Unit): List<ChatImage> {
            beforeSend()
            generated++
            gate?.await()
            if (generated == failOn) throw ChatFailure("模拟断流 TIMEOUT_UNCERTAIN，未自动重试")
            return listOf(ChatImage("offline-$generated", image.path, pictureSize.first, pictureSize.second)).onEach(onImage)
        }
    }, MutableStateFlow(true), ChatAttachmentStore(context), object : ChatSearchClient {
        override suspend fun search(config: ChatSearchConfig, key: String, query: String): List<ChatSearchSource> {
            searches++
            return listOf(ChatSearchSource("角色官方设定（离线样本）", "https://example.org/character", "Travel outfit, blue coat"))
        }
    }, backgroundTasks = backgroundTasks, artistLab = lab, comicAgent = comic)
    fun verifySaved(expectedImages: Int) = runBlocking {
        val current = viewModel.state.value.current!!
        val saved = store.load(current.id)!!
        assertThat(saved.entries.sumOf { it.images.size }).isEqualTo(expectedImages)
        assertThat(saved.entries.flatMap { it.images }.map { it.imageId }.distinct()).hasSize(expectedImages)
        assertThat(saved.entries.flatMap { it.sources }).hasSize(1)
        assertThat(saved.entries.toString()).doesNotContain("test-only-search-placeholder")
        assertThat(saved.recoverInterruptedTools()).isEqualTo(saved)
        // 验证百万上下文级别长对话（> 2 MiB JSON，超出旧 1.5 MiB CursorWindow 限制）可正常落盘与重读。
        val largeChunk = "长上下文测试段落".repeat(12_000)
        val largeEntries = (1..8).map { idx -> ChatEntry("large-$idx", wireMessage(if (idx % 2 == 1) "user" else "assistant", largeChunk)) }
        val largeChat = ChatConversation("large-$id", "百万上下文长对话", System.currentTimeMillis(), largeEntries)
        store.save(largeChat)
        val reloadedLarge = store.load(largeChat.id)!!
        assertThat(reloadedLarge.entries).hasSize(8)
        assertThat(reloadedLarge.entries.first().content).hasLength(largeChunk.length)
        store.delete(largeChat.id)
        assertThat(store.load(largeChat.id)).isNull()

        // 验证内置与自定义创作 Skill 的读取、挂载与持久化往返。
        val agentFiles = AgentFiles(context)
        val initialSkills = agentFiles.listSkills()
        assertThat(initialSkills.map { it.id }).containsAtLeast("tag-craft", "multi-character", "character-storyboard", "v5-comic-page")
        val comic = agentFiles.readSkillBody("v5-comic-page")
        assertThat(comic).contains("exactly three wide panels")
        assertThat(comic).contains("generate_image")
        assertThat(comic.toByteArray().size).isAtMost(ChatSkillTool.MAX_SKILL_BYTES)
        assertThat(agentFiles.readSkillBody("tag-craft")).contains("propose_prompt_edit")
        val customSkill = agentFiles.saveSkill(null, "赛博光影精修", "营造雨夜霓虹冷暖光", "# 赛博规范\n使用 neon lights, wet street")
        assertThat(agentFiles.listSkills().any { it.id == customSkill.id && !it.builtIn }).isTrue()
        assertThat(agentFiles.readSkillBody(customSkill.id)).contains("neon lights")
        agentFiles.resetOrDeleteSkill(customSkill.id)
        assertThat(agentFiles.listSkills().none { it.id == customSkill.id }).isTrue()

        // 验证通过提案卡覆盖内置技能并撤销恢复默认。
        val defaultTagCraft = agentFiles.defaultSkillBody("tag-craft")
        val builtInOverrideProposal = SkillProposal(
            proposalId = "override-tag-craft",
            skillId = "tag-craft",
            name = "精修内置覆盖",
            description = "测试覆盖内置说明",
            body = "# 自定义内置覆盖\n验证覆盖后可完整撤销",
            updatingExisting = true,
            updatingBuiltIn = true,
        )
        val savedOverride = viewModel.applySkillProposal("manual-entry", builtInOverrideProposal, pinToConversation = false)
        assertThat(savedOverride?.id).isEqualTo("tag-craft")
        assertThat(savedOverride?.customized).isTrue()
        assertThat(agentFiles.readSkillBody("tag-craft")).contains("自定义内置覆盖")
        assertThat(viewModel.undoSkillProposal("manual-entry", "override-tag-craft")).isTrue()
        assertThat(agentFiles.listSkills().first { it.id == "tag-craft" }.customized).isFalse()
        assertThat(agentFiles.readSkillBody("tag-craft")).isEqualTo(defaultTagCraft)
    }
    fun savedPermission() = LlmSettingsStore(context).config.value.effectiveToolPermission
    val draftId = "held-draft-$id"
    private val heldAttachment = File(directory, "chat-attachments/held.jpg")
    fun seedHeldDraft() = runBlocking {
        heldAttachment.parentFile!!.mkdirs(); image.copyTo(heldAttachment)
        val chat = ChatConversation(draftId, "持续创作", System.currentTimeMillis())
        store.saveDraft(chat, ChatStore.Draft("保持构图", 2, 2,
            listOf(ChatAttachment("held", "chat-attachments/held.jpg", "image/jpeg", 400, 1000))))
    }
    fun verifyHeldDraft(expected: String) = runBlocking {
        val draft = store.draft(draftId)
        assertThat(draft.text).isEqualTo(expected)
        assertThat(draft.attachments.single().id).isEqualTo("held")
        assertThat(heldAttachment.isFile).isTrue()
        store.rename(draftId, "保留的草稿"); store.pin(draftId, true)
        val summary = store.observeSummaries().first { rows -> rows.any { it.id == draftId && it.pinnedAt != null } }.first { it.id == draftId }
        assertThat(summary.title).isEqualTo("保留的草稿"); assertThat(summary.hasDraft).isTrue()
    }
    fun close() {
        // Room removes its observers asynchronously. Never block Main while joining it.
        check(android.os.Looper.myLooper() != android.os.Looper.getMainLooper())
        runBlocking { withTimeout(10_000) { viewModel.viewModelScope.coroutineContext.job.cancelAndJoin() } }
        database.close()
        context.getSharedPreferences("pocketnai_llm", Context.MODE_PRIVATE).edit().clear().commit()
        directory.deleteRecursively()
    }
}
