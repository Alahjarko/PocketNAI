package net.pocketnai.data.mcp

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.*
import net.pocketnai.core.AppError
import net.pocketnai.core.ErrorCode
import net.pocketnai.di.AppContainer
import net.pocketnai.domain.agent.AgentTools
import net.pocketnai.domain.chat.ChatFailure
import net.pocketnai.domain.chat.Area
import net.pocketnai.domain.chat.ComicTools
import net.pocketnai.ui.comic.makeProof
import net.pocketnai.ui.comic.decodeReviewImage
import net.pocketnai.domain.chat.ImageChatTools
import net.pocketnai.domain.chat.ToolCall
import net.pocketnai.domain.mcp.McpNovelAiParams
import net.pocketnai.domain.model.*
import net.pocketnai.domain.openai.*
import net.pocketnai.domain.task.BackgroundTasks
import net.pocketnai.domain.safety.SfwPolicy
import net.pocketnai.data.repo.GenerationEvent
import java.io.ByteArrayOutputStream

internal fun AppError.openAiMcpFailure() = McpToolFailure(
    detail?.takeIf { it.isNotBlank() } ?: "图片生成失败（${code.name}），未自动重试",
    uncertain = code == ErrorCode.TIMEOUT_UNCERTAIN || code == ErrorCode.SERVER_ERROR || code == ErrorCode.UNKNOWN,
)

class PocketMcpBackend(private val container: AppContainer) : McpImageBackend {
    private val previews = Semaphore(1)
    private data class Plan(
        override val provider: String, override val prompt: String, override val negative: String,
        override val description: String, override val quote: String,
        override val characterDetails: String,
        val references: List<ReferenceImage>, val sources: Map<String, String>,
        val nai: GenerationParams? = null, val openai: OpenAiImageParams? = null, val account: String,
    ) : McpImagePlan {
        override val maskBase = if (references.any { it.role == ReferenceRole.INPAINT_MASK })
            references.single { it.role == ReferenceRole.IMG2IMG } else null
        override val galleryRefs = sources.keys.filter { it.startsWith("gallery_") }.toSet()
    }
    override suspend fun capabilities() = buildJsonObject {
        put("providers", buildJsonArray {
            add(buildJsonObject {
                put("id", "novelai"); put("models", JsonArray(ImageModel.entries.map { JsonPrimitive(it.apiModelId) }))
                put("characters", buildJsonObject {
                    put("max_by_model", buildJsonObject { ImageModel.entries.forEach { put(it.apiModelId, CharacterPrompt.limitFor(it)) } })
                    put("fields", "characters: [{prompt, negative_prompt?, x?, y?}], use_coords: boolean")
                    put("layout", "x/y are normalized canvas centers in 0..1. Explicit x/y enable coordinates unless use_coords=false; omitted axes default to 0.5. V4.5 uses a 5x5 grid; V5 preserves free coordinates. Array order is preserved.")
                    put("weights", "Put NovelAI emphasis syntax inside each character prompt, e.g. 1.2::blue hair::. No separate weight field. A single | in the base prompt is not a structured character array.")
                    put("negative_prompts", "V5 Medium uses fixed negatives. Switch to High in PocketNAI before requesting per-character negatives; unsupported negatives are rejected, never silently dropped.")
                    put("defaults", "Omitted characters means no characters; never inherits the current draft's roles or references.")
                })
            })
            add(buildJsonObject { put("id", "openai"); put("models", JsonArray(OpenAiImageParams.MODELS.map(::JsonPrimitive)))
                put("sizes", JsonArray(OpenAiImageParams.SIZE_PRESETS.filter { it != "auto" }.map(::JsonPrimitive)))
                put("qualities", JsonArray(OpenAiImageParams.QUALITIES.map(::JsonPrimitive))) })
        })
        put("mode", "generate_image supports 1 prompt or 2–12 images per job (submit additional sequential jobs with new request_id for >12 redraws). generate_comic_pages supports 1–100 pages in a single job (NOT capped at 12). Current draft references are never attached.")
        put("generate_image_max_per_batch", ImageChatTools.MAX_IMAGES)
        put("comic_max_pages_per_job", ComicTools.MAX_PAGES)
        put("replace_art_max_pages_per_call", net.pocketnai.domain.chat.ArtworkRequest.MAX)
        put("comic_workflow", "Create or append comics with generate_comic_pages (1–100 pages per job, NOT limited to 12). To modify/redraw existing comic pages without losing bubbles: generate replacement images with generate_image (2–12 per job, repeat with new request_id if >12 pages) or generate_comic_pages (1–100 pages), then bulk-swap up to 64 pages in one mutate_comic(action=replace_art, replacements=[{page, ref_id}, ...]) call using the latest book_revision from list_comics.")
        put("references", "Use ref_id from available_images (user-selected gallery images, in selection order) or get_image_result. NovelAI: img2img_ref and up to 6 precise_refs (V5 strength 0–5, V4.5 0–1) OR up to 4 vibe_refs (V4.5). OpenAI: up to 16 reference_refs.")
        put("workflow", "generate_image or generate_comic_pages once per request_id -> get_image_task -> get_image_result (or read_comic / mutate_comic); confirmation in PocketNAI unless explicitly allowed for this connection")
        put("result", "MCP image plus image_url and markdown for a large picture in the final reply. Copy the returned markdown exactly. Preview up to 1536px; full original remains in PocketNAI gallery.")
    }
    private fun secrets() = listOfNotNull(container.credentialStore.load()?.token, container.openAiImageSettings.apiKey()).filter { it.isNotBlank() }
    private fun rejectSecrets(text: String) { if (secrets().any { text.contains(it) }) throw McpToolFailure("生成内容不能包含账户凭据") }
    override fun newComicAgent() = container.newComicAgent().also { it.otherPlans = container.chatStore::otherComicPlans }
    override suspend fun comicPath(imageId: String) = referencePath(imageId)
    private suspend fun referencePath(imageId: String): String {
        val detail = container.generationRepository.loadDetail(imageId) ?: throw McpToolFailure("参考图已被删除")
        if (container.settingsStore.sfwMode.value && SfwPolicy.isSensitive(detail.generation))
            throw McpToolFailure("当前 SFW 模式下无法引用该图片")
        return detail.image.privateFilePath
    }
    override suspend fun prepare(arguments: JsonObject, sourceIds: Map<String, String>): McpImagePlan = withContext(Dispatchers.Main.immediate) {
        fun string(name: String): String? = arguments[name]?.let {
            (it as? JsonPrimitive)?.takeIf { value -> value.isString }?.content ?: throw McpToolFailure("参数类型不正确")
        }
        rejectSecrets(arguments.toString())
        val available = sourceIds.mapValues { referencePath(it.value) }
        val provider = string("provider")
        val prompt = string("prompt")?.trim()?.takeIf { it.isNotBlank() } ?: throw McpToolFailure("图片描述不能为空")
        if (SfwPolicy.blocks(container.settingsStore.sfwMode.value, prompt)) throw McpToolFailure(SfwPolicy.BLOCK_MESSAGE)
        if (provider == "novelai") {
            if (arguments.keys.any { it in setOf("size", "quality") }) throw McpToolFailure("NovelAI 请使用 width、height，质量沿用当前生图设置")
            val account = container.generateViewModel.artistLabAccount() ?: throw McpToolFailure("请先连接 NovelAI 账户")
            val base = container.generateViewModel.state.value.params
            val area = arguments["region"]?.let { ComicTools.parse { Json.decodeFromJsonElement<Area>(it) } }
            val request = if (area == null) arguments else {
                val source = container.generationRepository.loadDetail(sourceIds.values.single())?.image
                    ?: throw McpToolFailure("原图已被删除")
                buildJsonObject {
                    (arguments - "region" - "img2img_ref").forEach { (key, value) -> put(key, value) }
                    put("width", source.width); put("height", source.height)
                }
            }
            val parsed = try { McpNovelAiParams.parseWithReferences(request, base, available) }
                catch (e: ChatFailure) { throw McpToolFailure(e.message ?: "NovelAI 参数不合法") }
            val params = ModelCatalog.profileOf(parsed.params.model).normalize(net.pocketnai.domain.prompt.PromptTemplates.resolve(
                parsed.params, container.promptFavoriteRepository.snapshot(), kotlin.random.Random.Default))
            if (parsed.params.isMediumEffort && parsed.params.characters.any { it.negativePrompt.isNotBlank() })
                throw McpToolFailure("V5 Medium 不支持角色排除词，请切换 High")
            rejectSecrets(naiTexts(params))
            if (SfwPolicy.blocks(container.settingsStore.sfwMode.value, params)) throw McpToolFailure(SfwPolicy.BLOCK_MESSAGE)
            val references = if (area == null) container.prepareImageReferences(parsed.references, params.model)
                else container.prepareMaskedImage(available.keys.single(), available.values.single(), area, params)
            val quote = container.generateViewModel.quoteForChat(params, references).label
            val referenceLabel = if (area != null) "局部重绘" else references.joinToString("、") { ref ->
                "${ref.directorKind?.apiValue ?: ref.role.name} ×${ref.strength}" +
                    (ref.secondaryStrength?.let { " 保真 $it" } ?: "") +
                    (ref.informationExtracted?.let { " 信息 $it" } ?: "")
            }
            Plan(provider, params.prompt, params.negativePrompt,
                "${params.model.displayName} · ${params.size.width} × ${params.size.height} · ${params.steps} 步 · Guidance ${params.guidance} · Seed ${if (params.seedMode == SeedMode.FIXED) params.baseSeed.toString() else "随机"}" +
                    (if (referenceLabel.isBlank()) "" else " · 参考：$referenceLabel") +
                    if (params.characters.isEmpty()) "" else " · ${params.characters.size} 个独立角色 · ${if (params.useCharacterCoordinates) "手动站位" else "AI 布局"}",
                quote, McpNovelAiParams.characterDetails(params), references, sourceIds, nai = params, account = account)
        } else if (provider == "openai") {
            if (arguments.keys.any { it in setOf("negative_prompt", "seed", "characters", "use_coords") })
                throw McpToolFailure("OpenAI 请使用 size 和 quality；独立角色、排除词和 Seed 仅适用于 NovelAI")
            val key = container.openAiImageSettings.apiKey() ?: throw McpToolFailure("请先配置 OpenAI 生图密钥")
            val base = container.openAiImageViewModel.state.value.draft.params
            val defaults = base.copy(prompt = prompt, model = string("model") ?: base.model,
                size = string("size") ?: base.size.takeIf { it != "auto" } ?: "1024x1024",
                quality = string("quality") ?: base.quality, count = 1, outputFormat = "png")
            val payload = JsonObject(arguments - "request_id" - "provider")
            val parsed = ImageChatTools.parseOpenAiWithReferences(ToolCall("mcp", AgentTools.GENERATE_IMAGE, payload.toString()), defaults, available)
            val params = parsed.params
            val references = container.prepareImageReferences(parsed.references, null)
            params.validate(references.size)?.let { throw McpToolFailure(it) }
            Plan(provider, prompt, "", "${params.modelLabel} · ${params.size} · ${params.quality} · PNG · 1 张 · 参考 ${references.size} 张",
                openAiQuote(), "", references, sourceIds, openai = params, account = McpJobStore.digest(key))
        } else throw McpToolFailure("请选择 novelai 或 openai")
    }
    private fun openAiQuote() = "OpenAI 按实际用量计费（USD），生成前金额无法确定"
    private fun naiTexts(params: GenerationParams) = (listOf(params.prompt, params.negativePrompt) +
        params.characters.flatMap { listOf(it.prompt, it.negativePrompt) }).joinToString("\n")
    override suspend fun quote(plan: McpImagePlan): String = withContext(Dispatchers.Main.immediate) {
        val p = plan as Plan
        p.sources.values.forEach { referencePath(it) }
        rejectSecrets(p.nai?.let(::naiTexts) ?: p.prompt)
        if (p.nai?.let { SfwPolicy.blocks(container.settingsStore.sfwMode.value, it) }
                ?: SfwPolicy.blocks(container.settingsStore.sfwMode.value, p.prompt)) throw McpToolFailure(SfwPolicy.BLOCK_MESSAGE)
        if (p.nai != null) {
            if (container.generateViewModel.artistLabAccount() != p.account) throw McpToolFailure("账户已改变，请重新提交新任务")
            container.generateViewModel.quoteForChat(p.nai, p.references).label
        } else {
            val key = container.openAiImageSettings.apiKey() ?: throw McpToolFailure("生图密钥已移除")
            if (McpJobStore.digest(key) != p.account) throw McpToolFailure("生图密钥已改变，请重新提交新任务")
            openAiQuote()
        }
    }
    override suspend fun generate(plan: McpImagePlan, protection: BackgroundTasks.Task,
        beforeSend: suspend () -> Unit, onImage: suspend (String) -> Unit) = withContext(Dispatchers.Main.immediate) {
        val p = plan as Plan
        if (p.nai != null) {
            container.generateViewModel.generateForMcp(p.nai, p.account, protection, beforeSend, p.references) { onImage(it.imageId) }
        } else {
            container.generateViewModel.withExternalGeneration({
                throw McpToolFailure("另一项图片任务正在执行，请等待完成", uncertain = false)
            }) {
                beforeSend()
                container.generateViewModel.generationCoordinator.runOpenAi(container.openAiImageRepository, OpenAiImageDraft(p.openai!!, p.references), beforeSend = {
                    beforeSend()
                    protection.ensureRunning()
                    if (McpJobStore.digest(container.openAiImageSettings.apiKey().orEmpty()) != p.account)
                        throw McpToolFailure("生图密钥已改变", uncertain = false)
                }) { event -> when (event) {
                    is GenerationEvent.Final -> onImage(event.image.id)
                    is GenerationEvent.FatalError -> throw event.error.openAiMcpFailure()
                    is GenerationEvent.ItemError -> throw event.error.openAiMcpFailure()
                    else -> Unit
                } }
            }
        }
        Unit
    }
    override suspend fun inspect(imageId: String, beforeId: String?, region: Area?) = previews.withPermit {
        val path = referencePath(imageId)
        val original = beforeId?.let { referencePath(it) }
        val proof = makeProof("当前图", listOfNotNull(path, original), region,
            original?.let { { decodeReviewImage(container.fileStore.resolve(it)) } },
            { decodeReviewImage(container.fileStore.resolve(path)) })
        if (referencePath(imageId) != path || beforeId?.let { referencePath(it) } != original)
            throw McpToolFailure("图片已变化，请重新审图")
        listOfNotNull("当前图" to proof.whole, proof.detail?.let { "当前局部" to it },
            proof.previous?.let { "修改前同区域" to it })
    }

    override suspend fun image(imageId: String): McpImageData = previews.withPermit { withContext(Dispatchers.IO) {
        val detail = container.generationRepository.loadDetail(imageId) ?: throw McpToolFailure("图片已从画廊移除")
        if (container.settingsStore.sfwMode.value && SfwPolicy.isSensitive(detail.generation)) throw McpToolFailure("当前 SFW 模式下请在 PocketNAI 详情中查看此图")
        val file = container.fileStore.resolve(detail.image.privateFilePath)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw McpToolFailure("图片无法读取")
        val options = BitmapFactory.Options().apply { inSampleSize = 1; while (maxOf(bounds.outWidth, bounds.outHeight) / inSampleSize > 2048) inSampleSize *= 2 }
        val decoded = BitmapFactory.decodeFile(file.path, options) ?: throw McpToolFailure("图片无法读取")
        val factor = (1536f / maxOf(decoded.width, decoded.height)).coerceAtMost(1f)
        val preview = if (factor < 1f) Bitmap.createScaledBitmap(decoded, (decoded.width * factor).toInt().coerceAtLeast(1),
            (decoded.height * factor).toInt().coerceAtLeast(1), true) else decoded
        try {
            val bytes = ByteArrayOutputStream().also { preview.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
            if (bytes.size > 4 * 1024 * 1024) throw McpToolFailure("图片预览过大，请在 PocketNAI 画廊查看")
            McpImageData(bytes, "image/jpeg", preview.width, preview.height)
        } finally { if (preview !== decoded) preview.recycle(); decoded.recycle() }
    } }
}
