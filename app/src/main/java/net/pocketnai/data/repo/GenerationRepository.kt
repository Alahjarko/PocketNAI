package net.pocketnai.data.repo

import kotlinx.coroutines.flow.distinctUntilChanged

import android.util.Base64
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import net.pocketnai.core.AppError
import net.pocketnai.core.ErrorCode
import net.pocketnai.core.Hashing
import net.pocketnai.core.Outcome
import net.pocketnai.BuildConfig
import net.pocketnai.data.files.GenerationFileStore
import net.pocketnai.data.image.OutputImageProcessor
import net.pocketnai.data.local.GeneratedImageEntity
import net.pocketnai.data.local.GenerationDao
import net.pocketnai.data.local.Mappers
import net.pocketnai.data.network.GenerationStreamEvent
import net.pocketnai.data.network.NovelAiApi
import net.pocketnai.data.network.NovelAiErrorMapper
import net.pocketnai.data.network.NovelAiRequestBuilder
import net.pocketnai.data.network.PngValidator
import net.pocketnai.data.network.ZipImageExtractor
import net.pocketnai.data.security.CredentialStore
import net.pocketnai.domain.billing.UpscaleCost
import net.pocketnai.domain.metadata.HistoryCharacters
import net.pocketnai.domain.image.ImageGeometry
import net.pocketnai.domain.image.ImageTransform
import net.pocketnai.domain.image.PixelSize
import net.pocketnai.domain.image.LiveReferencePathsProvider
import net.pocketnai.domain.image.ResolutionPlanner
import net.pocketnai.domain.image.ReferenceImageEncoder
import net.pocketnai.domain.image.toPixelSize
import net.pocketnai.domain.model.GeneratedImage
import net.pocketnai.domain.model.GalleryItem
import net.pocketnai.domain.model.Generation
import net.pocketnai.domain.model.GenerationMode
import net.pocketnai.domain.model.GenerationParams
import net.pocketnai.domain.model.GenerationRequest
import net.pocketnai.domain.model.GenerationStatus
import net.pocketnai.domain.model.GenerationSummary
import net.pocketnai.domain.model.ImageModel
import net.pocketnai.domain.model.ModelCatalog
import net.pocketnai.domain.model.ParamViolation
import net.pocketnai.domain.model.ReferenceImage
import net.pocketnai.domain.model.ReferenceRole
import net.pocketnai.domain.model.ReferenceViolation
import net.pocketnai.domain.model.SeedMode
import net.pocketnai.domain.prompt.PromptRandomizer
import net.pocketnai.domain.prompt.PromptTitle
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.UUID
import kotlin.random.Random

/** Provider throttling says nothing about the health of the streaming protocol. */
internal fun AppError.recordStreamingFailure(onFailure: () -> Boolean): AppError {
    if (code == ErrorCode.RATE_LIMITED || !onFailure()) return this
    return copy(detail = listOfNotNull(detail, "流式预览已连续失败并自动关闭；下次生成将使用普通方式。").joinToString(" "))
}

/**
 * 生成任务与历史的唯一入口。
 *
 * 完整流程对应规划书 4.2：
 * 1. 校验 Token 与参数，任何不合法都在**创建记录之前**返回；
 * 2. 先落一条 `Generating` 记录，界面立刻能显示占位卡片；
 * 3. ZIP 响应写入任务专用临时文件；
 * 4. 解包 + 校验 PNG（[ZipImageExtractor]）；
 * 5. 原子写入正式目录；
 * 6. 数据库提交成功后才删除 ZIP 与中间文件；
 * 7. 失败时清中间文件，但保留失败记录供用户查看。
 *
 * 存储策略：图片文件先落盘、数据库后提交。若在两者之间进程被杀，启动时的
 * [cleanupOnStartup] 会把没有数据库记录的图片目录当作孤立文件清理掉。
 */
class GenerationRepository(
    private val api: NovelAiApi,
    private val credentialStore: CredentialStore,
    private val dao: GenerationDao,
    private val fileStore: GenerationFileStore,
    private val zipExtractor: ZipImageExtractor = ZipImageExtractor(),
    /** 生成结果的后处理（自定义分辨率的裁切与元数据保全）。 */
    private val outputImageProcessor: OutputImageProcessor = OutputImageProcessor(),
    /**
     * 参考图 → 请求体 base64 的编码器。
     *
     * 默认实现直接失败：宁可让图生图报"图片无法读取"，也不能在忘记接线时
     * 静默地按纯文生图提交 —— 那会让用户以为自己在用参考图，其实没有。
     */
    private val referenceEncoder: ReferenceImageEncoder = ReferenceImageEncoder { _, _ ->
        Outcome.Failure(AppError.of(ErrorCode.REFERENCE_DECODE_FAILED))
    },
    /**
     * 数据库之外还需要保留的参考图（编辑区草稿里挂着的那几张）。
     *
     * 不是可选参数：漏掉它会让"选好图还没生成就重启"的用户丢掉刚选的图，
     * 而那是一个只在真机上才会发现的静默数据丢失。
     */
    private val liveReferencePaths: LiveReferencePathsProvider,
    /**
     * 流式中间预览是否启用（设置页开关；连续失败后由设置层自动关闭）。
     *
     * 默认关闭：这个开关只影响"用哪条传输链路"，关掉时一切走已验证的 ZIP 路径。
     */
    private val streamingEnabled: () -> Boolean = { false },
    /**
     * 报告一次流式失败（设置层据此累计失败次数，达到阈值自动关闭流式）。
     *
     * 返回 true 表示本次调用触发了自动关闭 —— 错误文案里会带上这句，
     * 让用户知道"下次生成会回到普通方式"，而不是以为功能坏了。
     */
    private val onStreamingFailure: () -> Boolean = { false },
    private val clock: () -> Long = System::currentTimeMillis,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    private val random: Random = Random.Default,
    private val promptMacros: suspend () -> List<net.pocketnai.domain.model.PromptFavorite> = { emptyList() },
    private val sfwEnabled: () -> Boolean = { false },
    private val monotonicNanos: () -> Long = System::nanoTime,
) {

    fun observeGenerations(): Flow<List<GenerationSummary>> =
        dao.observeGenerations().map { rows ->
            rows.mapNotNull { row ->
                Mappers.toDomain(row.generation)?.let { GenerationSummary(it, row.imageCount) }
            }
        }.flowOn(Dispatchers.Default)

    fun observeGallery(): Flow<List<GalleryItem>> =
        dao.observeGalleryImages().map { rows -> rows.map(Mappers::toDomain) }.flowOn(Dispatchers.Default)

    data class GalleryPage(val filter: net.pocketnai.domain.model.GalleryFilter, val limit: Int, val items: List<GalleryItem>, val hasMore: Boolean)
    private val galleryPager = GalleryPager(dao)

    fun observeGalleryPages(filter: net.pocketnai.domain.model.GalleryFilter, limits: Flow<Int>) =
        galleryPager.pages(filter, limits)

    fun observeGalleryWindow(filter: net.pocketnai.domain.model.GalleryFilter, limit: Int) =
        observeGalleryPages(filter, kotlinx.coroutines.flow.flowOf(limit))

    suspend fun galleryOrder(filter: net.pocketnai.domain.model.GalleryFilter): List<String> = withContext(Dispatchers.IO) {
        if (net.pocketnai.domain.model.GallerySearch.terms(filter.query).distinct().size > 128)
            observeGalleryWindow(filter, Int.MAX_VALUE).first().items.map { it.imageId }
        else dao.galleryIds(net.pocketnai.data.local.GalleryQueries.build(filter, Int.MAX_VALUE, idsOnly = true))
    }
    fun observeRecentGenerations(limit: Int): Flow<List<GenerationSummary>> = dao.observeRecentGenerations(limit)
        .map { rows ->
            rows.mapNotNull { row ->
                Mappers.toDomain(row.generation)?.let { generation ->
                    val saved = row.savedOrdinals?.split(',')?.map(String::toInt)?.toSet().orEmpty()
                    GenerationSummary(generation, row.imageCount, saved)
                }
            }
        }.flowOn(Dispatchers.Default)

    fun observeImageSafety() = kotlinx.coroutines.flow.flow {
        val index = ImageSafetyIndex()
        dao.observeImageSafetyRows().distinctUntilChanged().collect { emit(index.classify(it)) }
    }.flowOn(Dispatchers.Default)

    suspend fun selectedTargets(
        filter: net.pocketnai.domain.model.GalleryFilter, ids: Set<String>,
    ): List<net.pocketnai.data.local.GalleryTarget> = withContext(Dispatchers.IO) {
        if (ids.isEmpty()) return@withContext emptyList()
        if (net.pocketnai.domain.model.GallerySearch.terms(filter.query).distinct().size > 128) {
            return@withContext observeGalleryWindow(filter, Int.MAX_VALUE).first().items
                .filter { it.imageId in ids }.map { net.pocketnai.data.local.GalleryTarget(it.imageId, it.generationId) }
        }
        ids.chunked(500).flatMap { chunk ->
            dao.galleryTargets(net.pocketnai.data.local.GalleryQueries.build(filter, chunk.size, selected = chunk))
        }
    }

    suspend fun setDeleted(ids: Set<String>, deleted: Boolean) = dao.setDeleted(ids, deleted, clock())

    data class QueuedGeneration(val id: String, val submittedAt: Long, val request: GenerationRequest,
        val promptTemplate: String, val accountFingerprint: String,
        val prompts: net.pocketnai.domain.prompt.PromptTemplates.Frozen)

    class QueuePreparationFailure(val error: AppError) : IllegalStateException()

    /** Persist the frozen request before waiting; no reference encoding or API call happens here. */
    suspend fun enqueue(request: GenerationRequest, promptTemplate: String, submittedAt: Long,
        expectedAccount: String? = null): QueuedGeneration = withContext(Dispatchers.IO) {
        val token = credentialStore.load()?.token?.takeIf { it.isNotEmpty() }
            ?: throw QueuePreparationFailure(AppError.of(ErrorCode.TOKEN_INVALID))
        val profile = ModelCatalog.profileOf(request.params.model)
        val account = Hashing.sha256(token.toByteArray(Charsets.UTF_8)).take(8)
        if (expectedAccount != null && expectedAccount != account)
            throw QueuePreparationFailure(AppError.of(ErrorCode.TOKEN_INVALID))
        val prompts = try {
            net.pocketnai.domain.prompt.PromptTemplates.prepare(profile.normalize(request.params), promptMacros(), random)
        } catch (_: IllegalArgumentException) {
            throw QueuePreparationFailure(AppError.of(ErrorCode.INVALID_PARAMS, detail = "提示词宏无法展开，请检查收藏片段"))
        }
        val params = profile.normalize(prompts.params).withResolvedSeed(random)
        if (net.pocketnai.domain.safety.SfwPolicy.blocks(sfwEnabled(), params))
            throw QueuePreparationFailure(AppError.of(ErrorCode.INVALID_PARAMS, detail = net.pocketnai.domain.safety.SfwPolicy.BLOCK_MESSAGE))
        val frozen = request.copy(params = params, references = request.references.toList())
        if (frozen.validate(profile) { fileStore.exists(it.relativePath) }.isNotEmpty())
            throw QueuePreparationFailure(AppError.of(ErrorCode.REFERENCE_MISSING))
        val id = idGenerator()
        dao.upsertGeneration(Mappers.toEntity(Generation(id, submittedAt, submittedAt, GenerationStatus.QUEUED,
            PromptTitle.buildTitle(params.prompt, submittedAt), promptTemplate, params, profile.paramsVersion, mode = request.mode)))
        dao.insertReferences(frozen.references.map { Mappers.toEntity(it, id) })
        QueuedGeneration(id, submittedAt, frozen, promptTemplate, account,
            prompts.copy(params = params))
    }

    suspend fun failQueued(id: String, error: AppError) = withContext(Dispatchers.IO) { failGeneration(id, error) }

    suspend fun cancelQueued(generationId: String): Boolean = withContext(Dispatchers.IO) {
        if (dao.deleteQueuedGeneration(generationId) == 0) return@withContext false
        fileStore.deleteGeneration(generationId)
        fileStore.clearPreviews(generationId)
        true
    }

    /**
     * 执行一次生成（纯文生图）。
     *
     * 保留这个重载是为了让既有调用点读起来不变：它只是"参考图为空"的特例。
     */
    fun generate(
        params: GenerationParams,
        promptTemplate: String,
    ): Flow<GenerationEvent> = generate(GenerationRequest(params = params), promptTemplate)

    /**
     * 执行一次生成（可带参考图）。
     *
     * 返回冷流：只有真正收集时才发请求，且请求一旦发出就不会被取消重试
     * —— 规划书 4.2 明确“生成不可取消”，离开页面不等同于取消服务端任务。
     */
    fun generate(
        request: GenerationRequest,
        promptTemplate: String,
        expectedAccountFingerprint: String? = null,
        beforeSend: suspend (String) -> Unit = {},
        templatesResolved: Boolean = false,
        queued: QueuedGeneration? = null,
    ): Flow<GenerationEvent> = flow {
        require(request.openAi == null) { "OpenAI requests require the OpenAI image provider" }
        val generationId = queued?.id ?: idGenerator()
        val startedAt = queued?.submittedAt ?: clock()
        val params = request.params
        val profile = ModelCatalog.profileOf(params.model)

        // 生成链路只关心可用的 Bearer Token，不关心它来自 PST 还是账号会话。
        val token = credentialStore.load()?.token
        if (token.isNullOrEmpty()) {
            emit(GenerationEvent.FatalError(generationId, AppError.of(ErrorCode.TOKEN_INVALID)))
            return@flow
        }

        // 队列的授权属于确认时的账号，用实际加载的不可变 token 核对，避免切号竞态。
        val expectedFingerprint = queued?.accountFingerprint ?: expectedAccountFingerprint
        if (expectedFingerprint != null && Hashing.sha256(token.toByteArray(Charsets.UTF_8)).take(8) != expectedFingerprint) {
            emit(GenerationEvent.FatalError(generationId, AppError.of(ErrorCode.TOKEN_INVALID)))
            return@flow
        }

        val frozenPrompts = try {
            queued?.prompts ?: if (templatesResolved) null else net.pocketnai.domain.prompt.PromptTemplates.prepare(profile.normalize(params), promptMacros(), random)
        } catch (e: IllegalArgumentException) {
            emit(GenerationEvent.FatalError(generationId, AppError.of(ErrorCode.INVALID_PARAMS,
                detail = "提示词宏不存在、重名、循环引用或展开后过长，请检查收藏片段。")))
            return@flow
        }
        val normalized = profile.normalize(frozenPrompts?.params ?: params)
        if (net.pocketnai.domain.safety.SfwPolicy.blocks(sfwEnabled(), normalized)) {
            emit(GenerationEvent.FatalError(generationId, AppError.of(ErrorCode.INVALID_PARAMS,
                detail = net.pocketnai.domain.safety.SfwPolicy.BLOCK_MESSAGE)))
            return@flow
        }
        val blockingViolations = profile.validate(normalized)
            .filterNot { it is ParamViolation.PromptTooLong }
        if (blockingViolations.isNotEmpty()) {
            emit(
                GenerationEvent.FatalError(
                    generationId,
                    AppError.of(ErrorCode.INVALID_PARAMS, detail = describe(blockingViolations)),
                ),
            )
            return@flow
        }

        // 参考图的校验与 base64 编码都在**创建记录之前**完成：
        // 一张已被系统清掉的文件、或一张读不出来的图，不该留下一条注定失败的历史记录。
        val referenceViolations = request.validate(profile) { fileStore.exists(it.relativePath) }
        if (referenceViolations.isNotEmpty()) {
            emit(GenerationEvent.FatalError(generationId, referenceError(referenceViolations)))
            return@flow
        }
        val encodedImages = mutableMapOf<ReferenceRole, List<String>>()
        // Vibe 编码会产出可复用的 `.vibe` 缓存，因此这里保留一份可写回的参考图列表。
        var referencesWithVibe = request.references
        for (role in ReferenceRole.entries) {
            val group = request.referencesOf(role)
            if (group.isEmpty()) continue
            val encoded = mutableListOf<String>()
            for (reference in group) {
                val outcome = if (role == ReferenceRole.VIBE) {
                    vibeBase64For(reference, token, normalized.model)
                } else {
                    referenceEncoder.encodeBase64(
                        reference.relativePath,
                        transformFor(reference, normalized),
                    )
                }
                when (outcome) {
                    is Outcome.Success -> encoded += outcome.value
                    is Outcome.Failure -> {
                        emit(GenerationEvent.FatalError(generationId, outcome.error))
                        return@flow
                    }
                }
            }
            encodedImages[role] = encoded
        }
        if (request.referencesOf(ReferenceRole.VIBE).isNotEmpty()) {
            // 编码产物已落盘，把缓存路径写回参考图：同一张图下次不必再编码一次。
            referencesWithVibe = referencesWithVibe.map { reference ->
                if (reference.role == ReferenceRole.VIBE) {
                    reference.copy(
                        vibeRelativePath = fileStore.vibeRelativePath(
                            vibeCacheKey(reference, normalized.model),
                        ),
                    )
                } else {
                    reference
                }
            }
        }

        val estimatedBytes = normalized.size.totalPixels.toLong() *
            normalized.sampleCount *
            ESTIMATED_BYTES_PER_PIXEL
        if (!fileStore.hasSpaceFor(estimatedBytes)) {
            emit(GenerationEvent.FatalError(generationId, AppError.of(ErrorCode.STORAGE_FULL)))
            return@flow
        }

        // 这一次生成用的 seed 在这里定下来，下面的**历史记录与请求体用的是同一份参数**。
        // 曾经踩过的坑：seed 只算进了落库的那一份，而请求体发的是原始 request.params，
        // 于是 RANDOM 模式下每次都把默认值 0 发出去 —— 同一提示词反复生成同一张图，
        // 而历史里却显示着一个"看起来随机"的 seed（那个值根本没被用过）。
        val effectiveParams = if (queued != null) normalized else normalized.withResolvedSeed(random)
        val title = PromptTitle.buildTitle(effectiveParams.prompt, startedAt)

        dao.upsertGeneration(
            Mappers.toEntity(
                Generation(
                    id = generationId,
                    createdAt = startedAt,
                    updatedAt = startedAt,
                    status = GenerationStatus.GENERATING,
                    title = title,
                    promptTemplate = promptTemplate,
                    params = effectiveParams,
                    requestSnapshotVersion = profile.paramsVersion,
                    mode = request.mode,
                ),
            ),
        )
        // 参考图一条一行。写在生成记录之后：外键要求父行先存在。
        if (referencesWithVibe.isNotEmpty()) {
            dao.insertReferences(referencesWithVibe.map { Mappers.toEntity(it, generationId) })
            if (queued != null) dao.updateReferences(referencesWithVibe.map { Mappers.toEntity(it, generationId) })
        }
        if (queued != null) dao.updateStatus(generationId, GenerationStatus.GENERATING.name, clock(), null, null, null)
        emit(GenerationEvent.Started(generationId))

        // 两条链路（流式 SSE / 普通 ZIP）在这里分叉，产物统一成
        // ZipImageExtractor.ExtractedImage —— 后面的裁切、落盘、记账完全共用。
        val useStreaming = streamingEnabled()
        val payload = NovelAiRequestBuilder.build(
            profile = profile,
            request = request.copy(params = effectiveParams),
            upstreamImages = encodedImages,
            streaming = useStreaming,
            preparedPrompts = frozenPrompts?.prepared,
        )

        // flowOn 会缓冲 Started，不能依赖下游事件处理先于 POST 完成。
        // 持久化批次索引和重新核对授权必须在生产请求的协程里显式等待。
        try { beforeSend(generationId) } catch (e: Exception) {
            dao.updateStatus(generationId, GenerationStatus.FAILED.name, clock(), ErrorCode.INVALID_PARAMS.name,
                "发送前检查未通过，未发送图片请求", null)
            throw e
        }

        if (net.pocketnai.domain.safety.SfwPolicy.blocks(sfwEnabled(), effectiveParams)) {
            val error = AppError.of(ErrorCode.INVALID_PARAMS, detail = net.pocketnai.domain.safety.SfwPolicy.BLOCK_MESSAGE)
            dao.updateStatus(generationId, GenerationStatus.FAILED.name, clock(), error.code.name, error.detail, null)
            emit(GenerationEvent.FatalError(generationId, error))
            return@flow
        }

        val requestStartedNanos = monotonicNanos()
        var timingRecorded = false
        suspend fun recordDuration() {
            if (!timingRecorded) {
                val elapsed = ((monotonicNanos() - requestStartedNanos) / 1_000_000).coerceAtLeast(0)
                withContext(kotlinx.coroutines.NonCancellable) { dao.updateGenerationDuration(generationId, elapsed) }
                timingRecorded = true
            }
        }
        try {
        var archiveToDelete: File? = null
        val extracted: ZipImageExtractor.Result.Success = if (useStreaming) {
            var streamFailure: AppError? = null
            var completed: GenerationStreamEvent.Completed? = null
            val finals = mutableListOf<ZipImageExtractor.ExtractedImage>()

            api.generateImageStream(token, payload).collect { event ->
                when (event) {
                    is GenerationStreamEvent.Intermediate -> {
                        // 中间图只做界面预览：写 cache、同序号覆盖，不落历史。
                        decodePreviewBase64(event.imageBase64)?.let { bytes ->
                            val preview = fileStore.writePreview(generationId, PREVIEW_ORDINAL, bytes)
                            emit(
                                GenerationEvent.Intermediate(
                                    generationId = generationId,
                                    ordinal = PREVIEW_ORDINAL,
                                    previewPath = preview.absolutePath,
                                    // 服务端只给 step_ix（不告诉总步数），
                                    // 百分比用本次请求的 steps 自己算。
                                    progress = event.step
                                        ?.let { (it + 1).toDouble() / effectiveParams.steps }
                                        ?.coerceIn(0.0, 1.0),
                                ),
                            )
                        }
                    }

                    is GenerationStreamEvent.Final ->
                        decodePngBase64(event.imageBase64)?.let { bytes ->
                            finals += storeIncomingImage(generationId, finals.size + 1, bytes)
                        }

                    is GenerationStreamEvent.StreamError -> {
                        if (streamFailure?.code != ErrorCode.RATE_LIMITED)
                            streamFailure = NovelAiErrorMapper.fromStreamError(event.message)
                    }
                    is GenerationStreamEvent.Completed -> completed = event
                    // A disconnect after an explicit rejection must not overwrite the rejection.
                    is GenerationStreamEvent.Failed -> if (streamFailure?.code != ErrorCode.RATE_LIMITED)
                        streamFailure = event.error
                }
            }

            val streamError = streamFailure
                ?: if (finals.isEmpty()) {
                    AppError.of(ErrorCode.SERVER_ERROR, detail = describeStreamMismatch(completed))
                } else {
                    null
                }

            if (streamError != null) {
                fileStore.clearPreviews(generationId)
                fileStore.clearIncoming(generationId)
                val error = streamError.recordStreamingFailure(onStreamingFailure)
                failGeneration(generationId, error)
                emit(GenerationEvent.FatalError(generationId, error))
                return@flow
            }
            ZipImageExtractor.Result.Success(finals)
        } else {
            val archive = fileStore.newArchiveFile(generationId)
            val transport = api.generateImage(
                token = token,
                payload = payload,
                destinationZip = archive,
            )
            if (transport is Outcome.Failure) {
                archive.delete()
                fileStore.clearIncoming(generationId)
                failGeneration(generationId, transport.error)
                emit(GenerationEvent.FatalError(generationId, transport.error))
                return@flow
            }

            val incomingDir = fileStore.newIncomingDir(generationId)
            val extraction = archive.inputStream().use { zipExtractor.extract(it, incomingDir) }
            if (extraction is ZipImageExtractor.Result.Failure) {
                archive.delete()
                fileStore.clearIncoming(generationId)
                failGeneration(generationId, extraction.error)
                emit(GenerationEvent.FatalError(generationId, extraction.error))
                return@flow
            }
            archiveToDelete = archive
            extraction as ZipImageExtractor.Result.Success
        }
        // 自定义分辨率：画布是 64 对齐的，用户要的最终尺寸可能不是。
        // 裁切必须发生在**落盘之前** —— 历史文件、数据库宽高、缩略图与相册导出
        // 都以落盘那一刻为准，之后再改就要重新保证三者一致。
        val outputCrop = effectiveParams.outputSize?.let { output ->
            if (output == effectiveParams.size) {
                null
            } else {
                ResolutionPlanner.centeredCrop(
                    canvas = PixelSize(effectiveParams.size.width, effectiveParams.size.height),
                    target = PixelSize(output.width, output.height),
                )
            }
        }
        // 与请求体共用同一份已归一化底图/蒙版，避免草稿或参考文件变化影响回图合成。
        val inpaintSource = if (request.mode == GenerationMode.INPAINT) {
            val base = encodedImages[ReferenceRole.IMG2IMG]?.firstOrNull()
            val mask = encodedImages[ReferenceRole.INPAINT_MASK]?.firstOrNull()
            if (base != null && mask != null) net.pocketnai.data.image.InpaintSource(base, mask) else null
        } else null
        val blendFailures = mutableListOf<Int>()
        val processed = outputImageProcessor.apply(
            images = extracted.images,
            crop = outputCrop,
            canvas = PixelSize(effectiveParams.size.width, effectiveParams.size.height),
            inpaint = inpaintSource,
            onInpaintFailure = { blendFailures += it },
        )
        for (ordinal in blendFailures) {
            emit(GenerationEvent.ItemError(generationId, ordinal, AppError.of(ErrorCode.UNKNOWN,
                detail = "局部重绘边缘合成失败，已保留服务器原图；未重发生成请求。")))
        }
        val committed = try {
            fileStore.commitImages(generationId, processed)
        } catch (e: IOException) {
            archiveToDelete?.delete()
            fileStore.clearIncoming(generationId)
            fileStore.clearPreviews(generationId)
            val error = AppError.of(ErrorCode.STORAGE_FULL, detail = "写入历史目录失败: ${e.message.orEmpty()}")
            failGeneration(generationId, error)
            emit(GenerationEvent.FatalError(generationId, error))
            return@flow
        }

        // 单张时我们知道这次用的 seed（随机模式下就是我们自己抽的那个），因此直接落库 ——
        // 用户在详情页看到它，才能按同一个 seed 复现。批量（n_samples > 1）时服务端会从
        // 这个 seed 派生出每张图各自的 seed，那个值我们不知道，留空而不是四张都填同一个数。
        val knownSeed = effectiveParams.baseSeed.takeIf { effectiveParams.sampleCount == 1 }
        val committedAt = clock()
        val images = committed.map { image ->
            GeneratedImage(
                id = idGenerator(),
                generationId = generationId,
                ordinal = image.ordinal,
                seed = knownSeed,
                privateFilePath = fileStore.relativePathOf(generationId, image.ordinal),
                width = image.width,
                height = image.height,
                byteSize = image.byteSize,
                sha256 = image.sha256,
                metadataJson = null,
                createdAt = committedAt,
                exportedUri = null,
            )
        }
        dao.upsertImages(images.map(Mappers::toImageEntity))

        val status = if (images.size < effectiveParams.sampleCount) {
            GenerationStatus.PARTIAL
        } else {
            GenerationStatus.SUCCEEDED
        }
        dao.updateStatus(
            generationId = generationId,
            status = status.name,
            updatedAt = clock(),
            errorCode = null,
            errorMessage = null,
            correlationId = null,
        )

        // 规划书 6.2 第 7 步：数据库提交成功后才删除 ZIP 与中间文件；
        // 流式路径的预览图到此也完成使命（它只服务于生成期间的界面显示）。
        archiveToDelete?.delete()
        fileStore.clearIncoming(generationId)
        fileStore.clearPreviews(generationId)

        recordDuration()
        images.forEach { emit(GenerationEvent.Final(generationId, it)) }
        emit(GenerationEvent.Completed(generationId, status))
        } finally {
            recordDuration()
        }
    }.flowOn(Dispatchers.IO)

    /** 详情页需要的完整信息：图片本身 + 它所属的生成记录与参数（含参考图）。 */
    suspend fun loadDetail(imageId: String): ImageDetail? = withContext(Dispatchers.IO) {
        val imageEntity = dao.findImage(imageId) ?: return@withContext null
        val generationEntity = dao.findGeneration(imageEntity.generationId) ?: return@withContext null
        if (imageEntity.deletedAt != null || generationEntity.deletedAt != null) return@withContext null
        val generation = Mappers.toDomain(generationEntity) ?: return@withContext null
        val legacy = if (generationEntity.charactersJson == null) {
            try {
                fileStore.resolve(imageEntity.relativePath).inputStream().buffered()
                    .use(HistoryCharacters::readLegacySnapshot)
            } catch (e: IOException) {
                HistoryCharacters.LegacySnapshot()
            } catch (e: SecurityException) {
                HistoryCharacters.LegacySnapshot()
            }
        } else {
            null
        }
        val characters = legacy?.characters ?: generation.params.characters
        // 参考图单独查一次再拼装：画廊与历史的查询不 join 它，避免影响瀑布流。
        val references = dao.findReferences(generation.id).mapNotNull(Mappers::toDomain)
        ImageDetail(
            image = Mappers.toDomain(imageEntity),
            liveSiblingCount = dao.countLiveImages(generation.id).coerceAtLeast(1),
            generation = generation.copy(
                references = references,
                params = generation.params.copy(characters = characters,
                    useCharacterCoordinates = generationEntity.useCharacterCoordinates ?: legacy?.useCoordinates ?: characters.any { !it.isBlank }),
            ),
        )
    }

    data class ImageDetail(
        val image: GeneratedImage,
        val generation: Generation,
        val liveSiblingCount: Int = 1,
    )

    /**
     * 图像超分放大。
     *
     * 必须且只能由用户在详情页明确确认后触发。
     * 服务端 `/ai/upscale` 按源图面积扣 1-4 Anlas（`UpscaleCost`），
     * 成功后作为一张新图片与记录插入画廊。
     *
     * @return 成功时返回新生成的 [GeneratedImage.id]
     */
    suspend fun upscaleImage(
        imageId: String,
    ): Outcome<String> = withContext(Dispatchers.IO) {
        val detail = loadDetail(imageId)
            ?: return@withContext Outcome.Failure(
                AppError.of(ErrorCode.UNKNOWN, detail = "图片记录不存在"),
            )
        if (sfwEnabled() && net.pocketnai.domain.safety.SfwPolicy.isSensitive(detail.generation)) {
            return@withContext Outcome.Failure(AppError.of(ErrorCode.INVALID_PARAMS,
                detail = net.pocketnai.domain.safety.SfwPolicy.BLOCK_MESSAGE))
        }
        val token = credentialStore.load()?.token
            ?: return@withContext Outcome.Failure(AppError.of(ErrorCode.TOKEN_INVALID))

        val sourceFile = fileOfRelativePath(detail.image.privateFilePath)
        if (!sourceFile.isFile) {
            return@withContext Outcome.Failure(
                AppError.of(ErrorCode.UNKNOWN, detail = "原图文件不存在: ${sourceFile.path}"),
            )
        }

        val sourceBytes = try {
            sourceFile.readBytes()
        } catch (e: IOException) {
            return@withContext Outcome.Failure(
                AppError.of(ErrorCode.STORAGE_FULL, detail = "读取原图失败: ${e.message}"),
            )
        }
        val imageBase64 = Base64.encodeToString(sourceBytes, Base64.NO_WRAP)

        val generationId = idGenerator()
        val incomingDir = fileStore.newIncomingDir(generationId)
        val archiveFile = fileStore.newArchiveFile(generationId)

        if (sfwEnabled() && net.pocketnai.domain.safety.SfwPolicy.isSensitive(detail.generation)) {
            return@withContext Outcome.Failure(AppError.of(ErrorCode.INVALID_PARAMS,
                detail = net.pocketnai.domain.safety.SfwPolicy.BLOCK_MESSAGE))
        }
        val callOutcome = api.upscaleImage(
            token = token,
            imageBase64 = imageBase64,
            destinationFile = archiveFile,
        )

        if (callOutcome is Outcome.Failure) {
            fileStore.clearIncoming(generationId)
            return@withContext callOutcome
        }

        if (!archiveFile.isFile || archiveFile.length() == 0L) {
            fileStore.clearIncoming(generationId)
            return@withContext Outcome.Failure(
                AppError.of(ErrorCode.SERVER_ERROR, detail = "超分响应为空"),
            )
        }

        val header = ByteArray(4)
        archiveFile.inputStream().use { it.read(header) }
        val isZip = header[0] == 0x50.toByte() && header[1] == 0x4B.toByte()
        val dimensions = PngValidator.readDimensions(archiveFile)

        val extractedImages: List<ZipImageExtractor.ExtractedImage> = if (isZip) {
            val extraction = archiveFile.inputStream().use { stream ->
                zipExtractor.extract(stream, incomingDir)
            }
            if (extraction is ZipImageExtractor.Result.Failure) {
                fileStore.clearIncoming(generationId)
                return@withContext Outcome.Failure(extraction.error)
            }
            (extraction as ZipImageExtractor.Result.Success).images
        } else if (dimensions != null) {
            val sha256 = Hashing.sha256(archiveFile)
            listOf(
                ZipImageExtractor.ExtractedImage(
                    ordinal = 1,
                    file = archiveFile,
                    byteSize = archiveFile.length(),
                    sha256 = sha256,
                    width = dimensions.width,
                    height = dimensions.height,
                ),
            )
        } else {
            fileStore.clearIncoming(generationId)
            return@withContext Outcome.Failure(
                AppError.of(ErrorCode.ZIP_INVALID, detail = "未知的超分返回格式"),
            )
        }

        if (extractedImages.isEmpty()) {
            fileStore.clearIncoming(generationId)
            return@withContext Outcome.Failure(
                AppError.of(ErrorCode.ZIP_INVALID, detail = "未能解出有效图片"),
            )
        }

        val committed = try {
            fileStore.commitImages(generationId, extractedImages)
        } catch (e: IOException) {
            fileStore.clearIncoming(generationId)
            return@withContext Outcome.Failure(
                AppError.of(ErrorCode.STORAGE_FULL, detail = "写入历史目录失败: ${e.message.orEmpty()}"),
            )
        }

        val committedAt = clock()
        // 官方超分固定 4 倍；实际尺寸以服务端返回的图为准，这里只是兜底。
        val targetWidth = committed.firstOrNull()?.width
            ?: (detail.image.width * UpscaleCost.SCALE_FACTOR)
        val targetHeight = committed.firstOrNull()?.height
            ?: (detail.image.height * UpscaleCost.SCALE_FACTOR)

        val newGeneration = detail.generation.copy(
            id = generationId,
            title = "${detail.generation.title} (${UpscaleCost.SCALE_FACTOR}x)",
            mode = GenerationMode.UPSCALE,
            createdAt = committedAt,
            updatedAt = committedAt,
            status = GenerationStatus.SUCCEEDED,
        )
        dao.upsertGeneration(Mappers.toEntity(newGeneration))

        val newImageId = idGenerator()
        val newImage = GeneratedImage(
            id = newImageId,
            generationId = generationId,
            ordinal = 1,
            seed = detail.image.seed,
            privateFilePath = fileStore.relativePathOf(generationId, 1),
            width = targetWidth,
            height = targetHeight,
            byteSize = committed.firstOrNull()?.byteSize ?: 0L,
            sha256 = committed.firstOrNull()?.sha256.orEmpty(),
            metadataJson = detail.image.metadataJson,
            createdAt = committedAt,
            exportedUri = null,
        )
        dao.upsertImages(listOf(Mappers.toImageEntity(newImage)))
        fileStore.clearIncoming(generationId)
        Outcome.Success(newImageId)
    }

    /** 删除第一步：标记删除，界面立即隐藏，可以撤销。 */
    suspend fun markDeleted(generationId: String) {
        dao.markDeleted(generationId, clock())
    }

    /** 撤销删除。 */
    suspend fun undoDelete(generationId: String) {
        dao.restore(generationId, clock())
    }

    private val imageDeletionLock = Mutex()

    internal suspend fun singleLiveImageId(generationId: String): String? =
        dao.findImages(generationId).singleOrNull()?.id

    suspend fun markImageDeleted(imageId: String) = setImagesDeleted(setOf(imageId), true)

    suspend fun setImagesDeleted(imageIds: Set<String>, deleted: Boolean) = imageDeletionLock.withLock {
        dao.setImagesDeleted(imageIds, deleted, clock())
    }

    suspend fun deleteImageImmediately(imageId: String) = withContext(Dispatchers.IO) {
        imageDeletionLock.withLock {
            val image = dao.findImage(imageId) ?: return@withLock
            purgeImages(listOf(image))
        }
    }

    /** 启动恢复和全局清理先处理整批删除，级联后再取剩下的单图。 */
    suspend fun purgeDeleted() = withContext(Dispatchers.IO) {
        imageDeletionLock.withLock {
            dao.allDeletedIds().forEach { deleteImmediately(it) }
            purgeImages(dao.allDeletedImages())
        }
    }

    /** 两个页面的撤销窗口可以重叠，计时器只能提交自己标记的图片。 */
    internal suspend fun purgeDeleted(imageIds: Set<String>) = withContext(Dispatchers.IO) {
        imageDeletionLock.withLock {
            purgeImages(dao.allDeletedImages().filter { it.id in imageIds })
        }
    }

    private suspend fun purgeImages(images: List<GeneratedImageEntity>) {
        images.forEach { fileStore.deleteImageFile(it.relativePath) }
        images.map { it.id }.chunked(500).forEach { dao.deleteImages(it) }
        for (generationId in images.map { it.generationId }.toSet()) {
            if (dao.countAllImages(generationId) != 0) continue
            val parent = dao.findGeneration(generationId) ?: continue
            if (parent.status == GenerationStatus.QUEUED.name || parent.status == GenerationStatus.GENERATING.name) continue
            deleteImmediately(generationId)
        }
    }

    /** 立即彻底删除（用户确认不撤销时使用）。 */
    suspend fun deleteImmediately(generationId: String) {
        fileStore.deleteGeneration(generationId)
        dao.purgeGeneration(generationId)
    }

    suspend fun markExported(imageId: String, exportedUri: String?) {
        dao.updateExportedUri(imageId, exportedUri)
    }

    /** 解析图片的绝对路径，供图片加载与导出使用。 */
    fun fileOf(item: GalleryItem): File = fileStore.resolve(item.relativePath)

    fun fileOfRelativePath(relativePath: String): File = fileStore.resolve(relativePath)

    fun usedBytes(): Long = fileStore.usedBytes()

    data class ImageCleanupReport(
        val deletedImagesCount: Int,
        val freedBytes: Long,
        val retainedFavoritesCount: Int,
    )

    /**
     * 清理生成的历史图片（针对大量抽卡图片积压的定制清理）。
     *
     * @param deleteFavorites 是否同时清理已收藏的图片。false 时严格保护所有收藏图片。
     */
    /** 实验室清理仅接受该批次的图片 ID，不触碰其它历史和收藏。 */
    suspend fun cleanupLabImages(imageIds: List<String>): Int = withContext(Dispatchers.IO) {
        val deleted = imageIds.distinct().chunked(400).flatMap { dao.deleteScopedUnfavorited(it) }
        deleted.forEach { fileStore.deleteImageFile(it.relativePath) }
        // 保留空父记录用于追溯请求；文件删除失败的孤儿交由既有启动清理回收。
        deleted.size
    }

    suspend fun cleanupGeneratedImages(deleteFavorites: Boolean): ImageCleanupReport = withContext(Dispatchers.IO) {
        val initialBytes = fileStore.usedBytes()
        if (deleteFavorites) {
            val allImages = dao.allImages()
            val totalCount = allImages.size
            allImages.forEach { image ->
                val file = fileStore.resolve(image.relativePath)
                if (file.exists()) file.delete()
            }
            dao.purgeAllGenerations()
            fileStore.clearAllGenerations()
            cleanupOnStartup()
            val finalBytes = fileStore.usedBytes()
            ImageCleanupReport(
                deletedImagesCount = totalCount,
                freedBytes = (initialBytes - finalBytes).coerceAtLeast(0L),
                retainedFavoritesCount = 0,
            )
        } else {
            val unFavorited = dao.allUnfavoritedImages()
            val allImages = dao.allImages()
            val favoritesCount = (allImages.count { it.deletedAt == null } - unFavorited.size).coerceAtLeast(0)

            unFavorited.forEach { fileStore.deleteImageFile(it.relativePath) }
            unFavorited.map { it.id }.chunked(500).forEach { chunk ->
                dao.deleteImages(chunk)
            }
            val emptyGenIds = dao.findEmptyGenerationIds()
            emptyGenIds.forEach { genId ->
                fileStore.deleteGeneration(genId)
            }
            emptyGenIds.chunked(500).forEach { chunk ->
                dao.purgeGenerations(chunk)
            }
            cleanupOrphans()
            val finalBytes = fileStore.usedBytes()
            ImageCleanupReport(
                deletedImagesCount = unFavorited.size,
                freedBytes = (initialBytes - finalBytes).coerceAtLeast(0L),
                retainedFavoritesCount = favoritesCount,
            )
        }
    }

    private suspend fun cleanupOrphans(): GenerationFileStore.CleanupReport {
        val knownIds = dao.allGenerationIds().toSet()
        val referencedPaths = dao.allReferencePaths().toSet() + liveReferencePaths.provide()
        return fileStore.cleanupOrphans(knownIds, referencedPaths)
    }

    /**
     * 启动时恢复与清理（规划书 7.2）。
     *
     * - 清理没有数据库记录的图片目录与所有中间文件；
     * - 回收不再被任何生成记录引用的参考图与 vibe 文件（内容寻址，不能随记录一起删）；
     * - 把上次进程被系统回收时卡在 `Generating` 的任务标记为失败，
     *   并按规划书 9.1 的口径说明”服务端可能已经接受任务”；
     * - 识别数据库记录指向但磁盘上已缺失的图片文件。
     *
     * 参考图的存活集合由两部分组成：数据库里所有被引用的路径，以及
     * [LiveReferencePathsProvider] 给出的"还没提交但正在编辑"的那几张。
     * 两者缺一都会误删用户还在用的文件。
     */
    suspend fun cleanupOnStartup(): StartupReport = withContext(Dispatchers.IO) {
        // 上次进程可能在撤销窗口内退出。先完成删除，再计算仍被引用的文件。
        purgeDeleted()
        val cleanup = cleanupOrphans()

        // 流式预览图是纯缓存：上次进程被回收时可能留下几张，直接全部清掉。
        fileStore.clearAllPreviews()

        val pending = dao.findGenerationsByStatus(GenerationStatus.QUEUED.name)
        pending.forEach { entity ->
            dao.updateStatus(entity.id, GenerationStatus.FAILED.name, clock(), ErrorCode.INVALID_PARAMS.name,
                "排队任务尚未发送，进程已结束；请手动重新提交", null)
        }
        val stuck = dao.findGenerationsByStatus(GenerationStatus.GENERATING.name)
        stuck.forEach { entity ->
            dao.updateStatus(
                generationId = entity.id,
                status = GenerationStatus.FAILED.name,
                updatedAt = clock(),
                errorCode = ErrorCode.TIMEOUT_UNCERTAIN.name,
                errorMessage = "应用进程在生成过程中被系统回收，结果状态不确定。",
                correlationId = null,
            )
        }

        // One snapshot instead of a query / main-thread resumption per generation.
        val missingFiles = dao.allImages().count { !fileStore.exists(it.relativePath) }

        StartupReport(
            removedGenerationDirs = cleanup.removedGenerationDirs,
            removedIncomingDirs = cleanup.removedIncomingDirs,
            removedReferenceFiles = cleanup.removedReferenceFiles,
            recoveredStuckGenerations = stuck.size + pending.size,
            missingImageFiles = missingFiles,
        )
    }

    suspend fun freezePromptTemplates(params: GenerationParams): GenerationParams =
        net.pocketnai.domain.prompt.PromptTemplates.resolve(params, promptMacros(), random)

    private suspend fun failGeneration(generationId: String, error: AppError) {
        dao.updateStatus(
            generationId = generationId,
            status = GenerationStatus.FAILED.name,
            updatedAt = clock(),
            errorCode = error.code.name,
            errorMessage = error.detail,
            correlationId = error.correlationId,
        )
    }

    private fun describe(violations: List<ParamViolation>): String =
        violations.joinToString(separator = "; ") { it.toString() }

    /**
     * Vibe 参考图 → 请求体里的 base64。
     *
     * ## 为什么先编码再发送
     * 官方网页的做法是先把图编码成 `.vibe` 二进制，再把它的 base64 放进
     * `reference_image_multiple`。OpenAPI 没有说明这个数组收的是原始图片还是编码产物，
     * 因此这里按官方行为实现；**这一层是可摘除的** —— 真机核对后如果服务端直接收原图，
     * 把本函数换成一次 [referenceEncoder.encodeBase64] 即可，其余流程不用动。
     *
     * ## 缓存键含模型与信息量
     * `encode-vibe` 的请求体里有 `model` 与 `information_extracted`，两者都可能影响产物，
     * 因此都进缓存键（多存几个副本的代价远小于"跨参数复用错的 vibe"）。
     */
    private suspend fun vibeBase64For(
        reference: ReferenceImage,
        token: String,
        model: ImageModel,
    ): Outcome<String> {
        val cacheKey = vibeCacheKey(reference, model)
        val cached = fileStore.resolve(fileStore.vibeRelativePath(cacheKey))
        if (cached.isFile) {
            return encodeFileBase64(cached)
        }

        val informationExtracted = reference.informationExtracted ?: DEFAULT_VIBE_INFORMATION_EXTRACTED
        val imageBase64 = when (
            val outcome = referenceEncoder.encodeBase64(reference.relativePath, null)
        ) {
            is Outcome.Success -> outcome.value
            is Outcome.Failure -> return outcome
        }

        val bytes = when (val outcome = api.encodeVibe(token, model, imageBase64, informationExtracted)) {
            is Outcome.Success -> outcome.value
            is Outcome.Failure -> return outcome
        }

        return try {
            val file = fileStore.writeVibe(cacheKey, bytes)
            encodeFileBase64(file)
        } catch (e: IOException) {
            Outcome.Failure(AppError.of(ErrorCode.STORAGE_FULL, detail = e.message.orEmpty()))
        }
    }

    /**
     * 这张 Vibe 是否已经有 `.vibe` 产物（缓存命中）。
     *
     * 费用预估要用它：官方规则里"编码一张 vibe"是一次性 2 Anlas，
     * 只有真的还需要编码的图才该计入本次费用。判定条件与 [vibeBase64For] 完全一致
     * （同一个缓存键），因此不会出现"按钮说免费、实际扣了 2"的偏差。
     */
    val vibeRevision get() = fileStore.vibeRevision

    fun isVibeEncoded(reference: ReferenceImage, model: ImageModel): Boolean =
        fileStore.resolve(fileStore.vibeRelativePath(vibeCacheKey(reference, model))).isFile

    /** 缓存键：模型 + 图片内容 + 信息量，取哈希后当文件名（避免把模型 id 直接拼进路径）。 */
    private fun vibeCacheKey(reference: ReferenceImage, model: ImageModel): String {        val raw = listOf(
            model.apiModelId,
            reference.sha256,
            (reference.informationExtracted ?: DEFAULT_VIBE_INFORMATION_EXTRACTED).toString(),
        ).joinToString(separator = "|")
        return Hashing.sha256(raw.toByteArray())
    }

    private fun encodeFileBase64(file: File): Outcome<String> = try {
        Outcome.Success(Base64.encodeToString(file.readBytes(), Base64.NO_WRAP))
    } catch (e: IOException) {
        Outcome.Failure(AppError.of(ErrorCode.REFERENCE_DECODE_FAILED, detail = e.message.orEmpty()))
    }

    /**
     * base64 → 可显示的图片字节（**中间预览专用**）。
     *
     * 与 final 图不同，中间图只需要能被界面显示，因此：
     * - 剥掉可能的 `data:image/...;base64,` 前缀（有的服务端会给）；
     * - 接受常见图片魔数（PNG / JPEG / WebP / GIF），不要求 PNG ——
     *   服务端为省带宽常把中间图压成 JPEG，若这里只认 PNG，预览会全部被丢弃；
     * - 顺手把魔数与长度记进流式诊断日志（DEBUG），这些值不含图片内容。
     */
    private fun decodePreviewBase64(raw: String): ByteArray? {
        val payload = raw.substringAfter("base64,", missingDelimiterValue = raw)
        val bytes = try {
            Base64.decode(payload, Base64.DEFAULT)
        } catch (e: IllegalArgumentException) {
            return null
        }
        if (BuildConfig.DEBUG) {
            val magic = bytes.take(4).joinToString(separator = "") { "%02x".format(it) }
            Log.d("PocketNaiStream", "preview magic=$magic bytes=${bytes.size}")
        }
        return bytes.takeIf { hasImageSignature(it) }
    }

    /** 常见图片格式的魔数检测（只看文件头 4–12 字节）。 */
    private fun hasImageSignature(bytes: ByteArray): Boolean {
        if (PngValidator.hasSignature(bytes)) return true
        if (bytes.size > 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()) return true
        if (bytes.size > 12 &&
            bytes.copyOfRange(0, 4).decodeToString() == "RIFF" &&
            bytes.copyOfRange(8, 12).decodeToString() == "WEBP"
        ) {
            return true
        }
        return bytes.size > 6 && bytes.copyOfRange(0, 3).decodeToString() == "GIF"
    }

    /** base64 → PNG 字节（**final 图专用**）：不是合法 base64、或没有 PNG 签名时返回 null。 */
    private fun decodePngBase64(base64: String): ByteArray? {
        val payload = base64.substringAfter("base64,", missingDelimiterValue = base64)
        val bytes = try {
            Base64.decode(payload, Base64.DEFAULT)
        } catch (e: IllegalArgumentException) {
            return null
        }
        return bytes.takeIf { PngValidator.hasSignature(it) }
    }

    /**
     * 把一张流式最终图写进本次任务的中间目录。
     *
     * 序号与文件命名跟 ZIP 解包产物保持一致，因此后续的
     * [GenerationFileStore.commitImages] 与自定义分辨率裁切完全不区分图片来自哪条链路。
     */
    private fun storeIncomingImage(
        generationId: String,
        ordinal: Int,
        bytes: ByteArray,
    ): ZipImageExtractor.ExtractedImage {
        val file = File(fileStore.newIncomingDir(generationId), "%04d.png".format(Locale.ROOT, ordinal))
        file.writeBytes(bytes)
        val dimensions = PngValidator.readDimensions(file)
        return ZipImageExtractor.ExtractedImage(
            ordinal = ordinal,
            file = file,
            byteSize = bytes.size.toLong(),
            sha256 = Hashing.sha256(bytes),
            width = dimensions?.width ?: 0,
            height = dimensions?.height ?: 0,
        )
    }

    /**
     * 流式收尾但没有可用图片时的诊断文案。
     *
     * 只含结构信息（帧数、事件名）—— 首次真机验证就是靠它确认服务端的真实结构，
     * 记录在技术决策记录 §24。
     */
    private fun describeStreamMismatch(completed: GenerationStreamEvent.Completed?): String =
        if (completed == null) {
            "流式响应没有产生任何图片（连接提前结束）"
        } else {
            "流式响应没有可用的图片（帧数 ${completed.frames}，未识别 ${completed.unknownFrames}，" +
                "事件：${completed.labels.joinToString(separator = "; ").take(300)}）"
        }

    /**
     * 每类参考图在提交时要被做成什么形状。
     *
     * - 图生图起点图：**铺满**输出尺寸（裁掉多余边缘）；
     * - Precise Reference：**黑边补齐**到官方要求的三种画布之一。
     *   导入时已经补过一次，这里再套一次是恒等变换 —— 保持这条路径一致，
     *   比"导入时补过就跳过"更不容易在将来出错。
     */
    private fun transformFor(
        reference: ReferenceImage,
        normalized: GenerationParams,
    ): ImageTransform = when (reference.role) {
        ReferenceRole.IMG2IMG -> ImageTransform.Cover(normalized.size.toPixelSize())
        ReferenceRole.DIRECTOR -> if (ModelCatalog.profileOf(normalized.model).usesBucketDirectorReference) {
            ImageTransform.DirectorBucket
        } else {
            ImageTransform.DirectorCanvas
        }
        // Vibe 走 encode-vibe 编码，几何变换在编码前不做：官方也是把原图交给编码接口。
        ReferenceRole.VIBE -> ImageTransform.Letterbox(
            PixelSize(reference.width, reference.height),
        )
        // 编辑器在原图上涂抹，原图未必等于生成画布；必须与底图使用相同裁切坐标。
        ReferenceRole.INPAINT_MASK -> ImageTransform.MaskCover(normalized.size.toPixelSize())
    }

    /**
     * 参考图问题 → 错误码。
     *
     * 文件丢失单独成一类：它对应的动作是"重新选一张图"，而其余问题（数量超限、
     * 缺起点图）说明的是界面状态与请求不一致，属于需要用户回去改参数的情况。
     */
    private fun referenceError(violations: List<ReferenceViolation>): AppError =
        if (violations.any { it is ReferenceViolation.FileMissing }) {
            AppError.of(ErrorCode.REFERENCE_MISSING)
        } else {
            AppError.of(
                code = ErrorCode.INVALID_PARAMS,
                detail = violations.joinToString(separator = "; ") { it.toString() },
            )
        }

    data class StartupReport(
        val removedGenerationDirs: Int,
        val removedIncomingDirs: Int,
        val recoveredStuckGenerations: Int,
        val missingImageFiles: Int,
        /** 回收的参考图与 vibe 文件数（内容寻址，因此不能随记录删除，只能在这里回收）。 */
        val removedReferenceFiles: Int = 0,
    )

    private companion object {
        /** 写入前的粗略空间估算：每像素最多约 4 字节的 PNG 未压缩上限，留足余量。 */
        const val ESTIMATED_BYTES_PER_PIXEL = 4L

        /** Vibe 的 Information Extracted 缺省值。官方默认值未核对，取"全部提取"。 */
        const val DEFAULT_VIBE_INFORMATION_EXTRACTED = 1.0

        /** 中间预览只有一张：新的预览覆盖旧的，序号固定为 1。 */
        const val PREVIEW_ORDINAL = 1
    }
}
