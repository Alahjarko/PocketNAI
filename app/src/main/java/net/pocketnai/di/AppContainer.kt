package net.pocketnai.di

import android.app.Application
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import net.pocketnai.BuildConfig
import net.pocketnai.data.account.AccountAdder
import net.pocketnai.data.chat.WebSearchClient
import net.pocketnai.data.export.MediaStoreExporter
import net.pocketnai.data.files.GenerationFileStore
import net.pocketnai.data.image.AndroidImageMetadataInspector
import net.pocketnai.data.image.ReferenceImageProcessor
import net.pocketnai.data.local.PocketNaiDatabase
import net.pocketnai.data.network.NovelAiApi
import net.pocketnai.data.network.NovelAiAuthApi
import net.pocketnai.data.network.NovelAiTagSuggestionSource
import net.pocketnai.data.network.OkHttpNovelAiAuthApi
import net.pocketnai.data.network.OkHttpNovelAiApi
import net.pocketnai.data.network.ProxyFailoverInterceptor
import net.pocketnai.data.network.ProxyQuotaInterceptor
import net.pocketnai.data.network.ProxyTrafficListener
import net.pocketnai.data.network.RedactingHttpLogger
import net.pocketnai.data.network.RotatingProxySelector
import net.pocketnai.data.network.SocksProxyAuthenticator
import net.pocketnai.data.proxy.ProxyStore
import net.pocketnai.data.proxy.PublicProxyNodes
import net.pocketnai.data.repo.AccountBalanceRepository
import net.pocketnai.data.repo.AnlasLedgerRepository
import net.pocketnai.data.repo.FavoriteImageRepository
import net.pocketnai.data.repo.GenerationEvent
import net.pocketnai.data.repo.GenerationRepository
import net.pocketnai.data.repo.PromptFavoriteRepository
import net.pocketnai.data.security.CredentialStore
import net.pocketnai.data.security.KeystoreCredentialStore
import net.pocketnai.data.security.SessionState
import net.pocketnai.data.settings.DraftReferencePathsProvider
import net.pocketnai.data.settings.GenerationDraftPreferences
import net.pocketnai.data.update.GitHubReleaseApi
import net.pocketnai.data.update.UpdateDownloader
import net.pocketnai.domain.auth.AccessKeyDeriver
import net.pocketnai.domain.auth.NovelAiAccessKeyDeriver
import net.pocketnai.domain.billing.AnlasCostCalculator
import net.pocketnai.domain.billing.NovelAiPaidAnlasFormula
import net.pocketnai.domain.model.ReferenceImage
import net.pocketnai.domain.openai.OpenAiImageDraft
import net.pocketnai.domain.openai.OpenAiImageParams
import net.pocketnai.domain.prompt.TagSuggestionSource
import net.pocketnai.domain.proxy.ProxyMode
import net.pocketnai.domain.proxy.ProxyType
import net.pocketnai.domain.safety.SfwPolicy
import net.pocketnai.domain.task.BackgroundTasks
import net.pocketnai.data.settings.SettingsStore
import net.pocketnai.ui.state.GenerationDraftStore
import net.pocketnai.ui.state.GenerationPreviewStore
import net.pocketnai.ui.state.GalleryOrderSnapshot
import okhttp3.EventListener
import okhttp3.OkHttpClient
import java.net.Authenticator
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit

/**
 * 手写的依赖装配。
 *
 * 首版刻意不引入 Hilt / Koin：应用只有一条依赖链、一个数据库和一个网络客户端，
 * 手工装配更容易在阅读时一眼看清全貌，也少一层注解处理器。
 * 依赖数量增长到需要作用域管理时再考虑替换。
 *
 * 所有成员都是懒加载：应用启动只初始化 [credentialStore] 与 [sessionState]，
 * 数据库和网络客户端要到真正使用时才创建。
 */
class AppContainer(application: Application, mcpBackendOverride: net.pocketnai.data.mcp.McpImageBackend? = null) {
    val localMcpManager by lazy { net.pocketnai.data.mcp.LocalMcpManager(application,
        mcpBackendOverride ?: net.pocketnai.data.mcp.PocketMcpBackend(this)) }
    val backgroundTasks by lazy { net.pocketnai.data.task.AndroidBackgroundTasks(application) }
    val chatViewModel: net.pocketnai.ui.chat.ChatViewModel by lazy {
        net.pocketnai.ui.chat.ChatViewModel(llmSettingsStore, chatClient, chatStore, agentFiles,
                object : net.pocketnai.domain.chat.ChatImageGenerator {
                    override fun currentParams() = generateViewModel.state.value.params
                    override fun openAiParams() = if (openAiImageSettings.provider.value == net.pocketnai.domain.openai.ImageProvider.OPEN_AI)
                        openAiImageViewModel.state.value.draft.params else null
                    override fun promptSnapshot() = if (openAiImageSettings.provider.value == net.pocketnai.domain.openai.ImageProvider.OPEN_AI)
                        openAiImageViewModel.promptSnapshot() else generateViewModel.promptSnapshot()
                    override fun applyPromptEdit(edit: net.pocketnai.domain.chat.PromptEdit): Int? {
                        val isOpenAi = openAiImageSettings.provider.value == net.pocketnai.domain.openai.ImageProvider.OPEN_AI
                        if ((edit.provider == "openai") != isOpenAi) return null
                        return if (isOpenAi) openAiImageViewModel.applyPromptEdit(edit) else generateViewModel.applyPromptEdit(edit)
                    }
                    override fun undoPromptEdit(provider: String, revision: Int) = if (provider == "openai")
                        openAiImageViewModel.undoPromptEdit(revision) else generateViewModel.undoPromptEdit(revision)
                    override suspend fun prepare(params: List<net.pocketnai.domain.model.GenerationParams>): List<net.pocketnai.domain.model.GenerationParams> {
                        val macros = promptFavoriteRepository.snapshot()
                        return params.map { net.pocketnai.domain.prompt.PromptTemplates.resolve(it, macros, kotlin.random.Random.Default) }
                    }
                    override suspend fun prepareReferences(
                        specs: List<net.pocketnai.domain.chat.ChatReferenceSpec>,
                        model: net.pocketnai.domain.model.ImageModel?,
                    ): List<net.pocketnai.domain.model.ReferenceImage> = prepareImageReferences(specs, model)
                    override suspend fun prepareInpaint(
                        source: net.pocketnai.domain.chat.ChatReferenceCandidate,
                        area: net.pocketnai.domain.chat.Area,
                        params: net.pocketnai.domain.model.GenerationParams,
                    ): List<net.pocketnai.domain.model.ReferenceImage> {
                        return prepareMaskedImage(source.refId, source.relativePath, area, params)
                    }
                    override fun authorizationKey() = if (openAiImageSettings.provider.value == net.pocketnai.domain.openai.ImageProvider.OPEN_AI) {
                        "openai:${openAiImageSettings.hasKey.value}:${openAiImageSettings.apiKey()?.hashCode() ?: 0}:${openAiImageSettings.gifEnabled.value}"
                    } else generateViewModel.artistLabAccount()
                    override suspend fun quote(params: net.pocketnai.domain.model.GenerationParams): net.pocketnai.domain.chat.ChatImageQuote {
                        return generateViewModel.quoteForChat(params)
                    }
                    override suspend fun quote(
                        params: net.pocketnai.domain.model.GenerationParams,
                        references: List<net.pocketnai.domain.model.ReferenceImage>,
                    ): net.pocketnai.domain.chat.ChatImageQuote {
                        return generateViewModel.quoteForChat(params, references)
                    }
                    override suspend fun generate(params: net.pocketnai.domain.model.GenerationParams, account: String?, beforeSend: suspend () -> Unit, onImage: (net.pocketnai.domain.chat.ChatImage) -> Unit): List<net.pocketnai.domain.chat.ChatImage> {
                        return generateViewModel.generateForChat(params, onImage, account, beforeSend)
                    }
                    override suspend fun generate(
                        params: net.pocketnai.domain.model.GenerationParams,
                        references: List<net.pocketnai.domain.model.ReferenceImage>,
                        account: String?,
                        beforeSend: suspend () -> Unit,
                        onImage: (net.pocketnai.domain.chat.ChatImage) -> Unit,
                    ): List<net.pocketnai.domain.chat.ChatImage> {
                        return generateViewModel.generateForChat(params, onImage, account, beforeSend, references)
                    }
                    override suspend fun quoteOpenAi(params: net.pocketnai.domain.openai.OpenAiImageParams): net.pocketnai.domain.chat.ChatImageQuote {
                        return quoteOpenAi(params, emptyList())
                    }
                    override suspend fun quoteOpenAi(
                        params: net.pocketnai.domain.openai.OpenAiImageParams,
                        references: List<net.pocketnai.domain.model.ReferenceImage>,
                    ): net.pocketnai.domain.chat.ChatImageQuote {
                        if (!openAiImageSettings.hasKey.value) throw net.pocketnai.domain.chat.ChatFailure("请在设置 → 生图服务中保存 OpenAI API 密钥")
                        if (params.isAnimated && !openAiImageSettings.gifEnabled.value) throw net.pocketnai.domain.chat.ChatFailure("请先在生图服务中开启 GIF 制作（实验）")
                        params.validate(references.size)?.let { throw net.pocketnai.domain.chat.ChatFailure(it) }
                        return net.pocketnai.domain.chat.ChatImageQuote.fromOpenAi(net.pocketnai.domain.openai.OpenAiImagePricing.estimate(params, references.size))
                    }
                    override suspend fun generateOpenAi(
                        params: net.pocketnai.domain.openai.OpenAiImageParams,
                        account: String?,
                        beforeSend: suspend () -> Unit,
                        onImage: (net.pocketnai.domain.chat.ChatImage) -> Unit,
                    ): List<net.pocketnai.domain.chat.ChatImage> = generateOpenAi(params, emptyList(), account, beforeSend, onImage)
                    override suspend fun generateOpenAi(
                        params: net.pocketnai.domain.openai.OpenAiImageParams,
                        references: List<net.pocketnai.domain.model.ReferenceImage>,
                        account: String?,
                        beforeSend: suspend () -> Unit,
                        onImage: (net.pocketnai.domain.chat.ChatImage) -> Unit,
                    ): List<net.pocketnai.domain.chat.ChatImage> {
                        if (openAiImageSettings.provider.value != net.pocketnai.domain.openai.ImageProvider.OPEN_AI || authorizationKey() != account) {
                            throw net.pocketnai.domain.chat.ChatFailure("图片服务或密钥已改变，本张未发送")
                        }
                        return generateViewModel.withExternalGeneration({
                            throw net.pocketnai.domain.chat.ChatFailure("另一个图片任务正在执行，请等待完成")
                        }) {
                            val saved = mutableListOf<net.pocketnai.domain.chat.ChatImage>()
                            generateViewModel.generationCoordinator.runOpenAi(openAiImageRepository,
                                net.pocketnai.domain.openai.OpenAiImageDraft(params, references),
                                beforeSend = beforeSend,
                            ) { event ->
                                when (event) {
                                    is net.pocketnai.data.repo.GenerationEvent.Final -> {
                                        val img = net.pocketnai.domain.chat.ChatImage(
                                            event.image.id, event.image.privateFilePath, event.image.width, event.image.height,
                                        )
                                        saved += img
                                        onImage(img)
                                    }
                                    is net.pocketnai.data.repo.GenerationEvent.FatalError -> {
                                        throw net.pocketnai.domain.chat.ChatFailure(event.error.detail ?: "OpenAI 图片生成未完成，未重试")
                                    }
                                    else -> Unit
                                }
                            }
                            saved
                        }
                    }
                }, settingsStore.chatEnabled, chatAttachmentStore, search = chatSearchClient, backgroundTasks = backgroundTasks,
                artistLab = artistLabViewModel,
                comicAgent = ::newComicAgent)
    }
    internal fun newComicAgent() =
        net.pocketnai.ui.comic.ComicAgent(comicStore, fileStore::resolve) { paths ->
            if (!settingsStore.sfwMode.value) true else {
                val safety = generationRepository.observeImageSafety().first().associate { it.first.relativePath to it.second }
                paths.all { safety[it] == false }
            }
        }
    private val chatMasks by lazy { net.pocketnai.data.image.MaskImageProcessor(application, fileStore) }
    internal suspend fun prepareMaskedImage(
        refId: String, path: String, area: net.pocketnai.domain.chat.Area,
        params: net.pocketnai.domain.model.GenerationParams,
    ): List<net.pocketnai.domain.model.ReferenceImage> {
        net.pocketnai.domain.chat.ReviewTools.checkMask(area, params)
        val strength = net.pocketnai.domain.model.ModelCatalog.profileOf(params.model).defaultInpaintStrength
        val spec = net.pocketnai.domain.chat.ChatReferenceSpec(refId, path,
            net.pocketnai.domain.model.ReferenceRole.IMG2IMG, strength)
        val original = prepareImageReferences(listOf(spec), params.model).single()
        return kotlinx.coroutines.withContext(Dispatchers.IO) {
            chatMasks.forChat(original, area, params.size.width, params.size.height)
        }
    }
    private val processScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val startupPreparation by lazy {
        processScope.async { generationRepository.cleanupOnStartup() }
    }
    suspend fun awaitStartup() { startupPreparation.await() }
    val openAiImageSettings by lazy { net.pocketnai.data.openai.OpenAiImageSettings(application) }
    val openAiImageApi by lazy { net.pocketnai.data.openai.OpenAiImageApi() }
    val openAiImageRepository by lazy {
        net.pocketnai.data.openai.OpenAiImageRepository(openAiImageApi, database.generationDao(), fileStore,
            openAiImageSettings::apiKey, sfwEnabled = { settingsStore.sfwMode.value }, gifEnabled = { openAiImageSettings.gifEnabled.value })
    }
    val openAiImageViewModel by lazy {
        net.pocketnai.ui.openai.OpenAiImageViewModel(openAiImageSettings, openAiImageRepository,
            referenceImageProcessor, generateViewModel, draftStore, awaitStartup = ::awaitStartup, backgroundTasks = backgroundTasks)
    }

    internal suspend fun generateOpenAiForComic(
        prompt: String, model: String, size: String, quality: String, references: List<ReferenceImage> = emptyList(),
    ): String = withContext(Dispatchers.Main.immediate) {
        val draft = OpenAiImageDraft(OpenAiImageParams(prompt, model, size, quality), references.toList())
        draft.params.validate(draft.references.size)?.let { throw IllegalArgumentException(it) }
        val revision = openAiImageSettings.keyRevision.value
        fun checkAccess() {
            check(openAiImageSettings.hasKey.value) { "请先在设置中保存 OpenAI API 密钥" }
            check(openAiImageSettings.keyRevision.value == revision) { "OpenAI 密钥已改变，本张未发送" }
            val sfw = settingsStore.sfwMode.value
            check(!SfwPolicy.blocks(sfw, prompt)) { SfwPolicy.BLOCK_MESSAGE }
            check(!sfw || draft.references.none { it.sensitiveSource }) { "参考图受 SFW 模式保护" }
        }
        checkAccess()
        generateViewModel.withExternalGeneration({ error("另一个图片任务正在执行，请等待完成") }) {
            val background = backgroundTasks.begin(BackgroundTasks.Kind.OPEN_AI_IMAGE) {}
            try {
                background.awaitReady()
                var path: String? = null
                generateViewModel.generationCoordinator.runOpenAi(openAiImageRepository, draft, beforeSend = {
                    background.ensureRunning()
                    checkAccess()
                }) { event ->
                    when (event) {
                        is GenerationEvent.Final -> path = event.image.privateFilePath
                        is GenerationEvent.FatalError -> error(event.error.detail ?: "OpenAI 图片生成未完成，未重试")
                        is GenerationEvent.ItemError -> error(event.error.detail ?: "OpenAI 图片保存失败，未重试")
                        else -> Unit
                    }
                }
                checkNotNull(path) { "没有收到最终图片，未自动重试" }
            } finally {
                background.close()
            }
        }
    }

    suspend fun prepareImageReferences(
        specs: List<net.pocketnai.domain.chat.ChatReferenceSpec>,
        model: net.pocketnai.domain.model.ImageModel?,
    ): List<net.pocketnai.domain.model.ReferenceImage> {
        if (specs.isEmpty()) return emptyList()
        val profile = model?.let(net.pocketnai.domain.model.ModelCatalog::profileOf)
        val result = mutableListOf<net.pocketnai.domain.model.ReferenceImage>()
        var directorOrdinal = 0
        var vibeOrdinal = 0
        var openAiOrdinal = 0
        for (spec in specs) {
            if (!fileStore.resolve(spec.relativePath).isFile) {
                throw net.pocketnai.domain.chat.ChatFailure("参考图 ${spec.refId} 的本地文件不存在，可能已被删除")
            }
            val outcome = referenceImageProcessor.import(
                source = net.pocketnai.domain.image.ReferenceSource.LocalPath(spec.relativePath),
                transform = null,
            )
            val prepared = when (outcome) {
                is net.pocketnai.core.Outcome.Success -> outcome.value
                is net.pocketnai.core.Outcome.Failure ->
                    throw net.pocketnai.domain.chat.ChatFailure("无法读取参考图 ${spec.refId}")
            }
            val id = java.util.UUID.randomUUID().toString()
            val now = System.currentTimeMillis()
            if (model == null) {
                result += net.pocketnai.domain.model.ReferenceImage.img2imgSource(prepared, 1.0, id, now)
                    .copy(ordinal = openAiOrdinal++)
            } else {
                result += when (spec.role) {
                    net.pocketnai.domain.model.ReferenceRole.IMG2IMG ->
                        net.pocketnai.domain.model.ReferenceImage.img2imgSource(prepared, spec.strength ?: 0.7, id, now)
                    net.pocketnai.domain.model.ReferenceRole.DIRECTOR ->
                        net.pocketnai.domain.model.ReferenceImage(
                            id = id,
                            role = net.pocketnai.domain.model.ReferenceRole.DIRECTOR,
                            ordinal = directorOrdinal++,
                            relativePath = prepared.relativePath,
                            width = prepared.width,
                            height = prepared.height,
                            byteSize = prepared.byteSize,
                            sha256 = prepared.sha256,
                            sourceImageId = prepared.sourceImageId,
                            createdAt = now,
                            strength = spec.strength ?: profile?.defaultDirectorStrength ?: 0.6,
                            secondaryStrength = spec.fidelity ?: profile?.defaultDirectorFidelity ?: 1.0,
                            informationExtracted = spec.information ?: profile?.defaultDirectorInfoExtracted ?: 1.0,
                            directorKind = spec.directorKind ?: net.pocketnai.domain.model.DirectorReferenceKind.DEFAULT,
                        )
                    net.pocketnai.domain.model.ReferenceRole.VIBE ->
                        net.pocketnai.domain.model.ReferenceImage(
                            id = id,
                            role = net.pocketnai.domain.model.ReferenceRole.VIBE,
                            ordinal = vibeOrdinal++,
                            relativePath = prepared.relativePath,
                            width = prepared.width,
                            height = prepared.height,
                            byteSize = prepared.byteSize,
                            sha256 = prepared.sha256,
                            sourceImageId = prepared.sourceImageId,
                            createdAt = now,
                            strength = spec.strength ?: 0.6,
                            informationExtracted = spec.information ?: 1.0,
                        )
                    net.pocketnai.domain.model.ReferenceRole.INPAINT_MASK ->
                        throw net.pocketnai.domain.chat.ChatFailure("不支持在对话中直接使用蒙版参考")
                }
            }
        }
        return result
    }

    internal val comicStore by lazy { net.pocketnai.data.comic.ComicStore(application.filesDir, processScope) }
    val artistLabStore by lazy { net.pocketnai.data.artistlab.ArtistLabStore(application, database) }
    val artistLabBackgroundExecution by lazy { net.pocketnai.data.artistlab.AndroidArtistLabBackgroundExecution(application) }

    // 页面与后台服务共用进程级实例，Activity 重建/退出不销毁已确认的批次或生成锁。
    val generateViewModel by lazy {
        net.pocketnai.ui.generate.GenerateViewModel(
            generationRepository, draftStore, generationPreviewStore, generationDraftPreferences,
            tagSuggestionSource, referenceImageProcessor, imageMetadataInspector, accountBalanceRepository,
            settingsStore, anlasCostCalculator, anlasLedgerRepository = anlasLedgerRepository,
            credentialStore = credentialStore,
            awaitStartup = ::awaitStartup, backgroundTasks = backgroundTasks,
        )
    }
    val artistLabViewModel by lazy {
        net.pocketnai.ui.artistlab.ArtistLabViewModel(artistLabStore, generationRepository,
            favoriteImageRepository, generateViewModel, settingsStore.artistLabEnabled, artistLabBackgroundExecution)
    }

    val llmSettingsStore by lazy { net.pocketnai.data.chat.LlmSettingsStore(application) }
    val chatClient by lazy { net.pocketnai.data.chat.OpenAiCompatibleChatClient() }
    private val chatSearchClient by lazy {
        WebSearchClient(pageClientFactory = {
            val settings = proxyStore.settings.value
            if (settings.active && settings.mode == ProxyMode.CUSTOM) {
                // Pin the custom endpoint for this read, even if proxy settings change mid-request.
                // Page traffic must never use NovelAI's node rotation, quota or traffic listener.
                val type = if (settings.type == ProxyType.HTTP) Proxy.Type.HTTP else Proxy.Type.SOCKS
                val proxy = Proxy(type, InetSocketAddress.createUnresolved(settings.host, settings.port))
                WebSearchClient.pageClient(proxiedHttpClient.newBuilder()
                    .proxy(proxy)
                    .apply { interceptors().clear() }
                    .eventListener(EventListener.NONE))
            } else WebSearchClient.defaultPageClient
        })
    }
    val chatStore by lazy { net.pocketnai.data.chat.ChatStore(database.chatConversationDao(), application.filesDir) }
    val chatAttachmentStore by lazy {
        net.pocketnai.data.chat.ChatAttachmentStore(application, imageMetadataInspector) { imageId, path ->
            generationRepository.loadDetail(imageId)?.takeIf { it.image.privateFilePath == path }?.let {
                net.pocketnai.domain.chat.ChatImageContext.fromGeneration(it.generation, it.image.seed, it.image.width, it.image.height)
            }
        }
    }
    val agentFiles by lazy { net.pocketnai.data.chat.AgentFiles(application) }

    private val json: Json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        encodeDefaults = true
    }

    /**
     * 超时配置按生成任务的特点设置：
     * 单次高清生成可能耗时较久，因此读超时给到 5 分钟；
     * 但不设置整体 callTimeout，避免把“服务端仍在排队”误判为失败。
     */
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .readTimeout(300, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .addInterceptor(RedactingHttpLogger(enabled = BuildConfig.DEBUG))
        .build()

    // ---- 代理（2026-09-18）----

    val proxyStore: ProxyStore by lazy { ProxyStore(application) }

    val publicProxyNodes: PublicProxyNodes by lazy { PublicProxyNodes(application) }

    private val rotatingProxySelector: RotatingProxySelector by lazy {
        RotatingProxySelector(proxyStore, publicProxyNodes)
    }

    /**
     * 代理模式下的客户端。
     *
     * - `connectTimeout = 3 秒`：连代理、SOCKS 握手、到目标建连都算在内 ——
     *   超过即失败，由 [ProxyFailoverInterceptor] 换节点重试（"3 秒不通就换"）；
     * - 流量统计只挂在这个客户端上（直连不计入公益额度）。
     */
    private val proxiedHttpClient: OkHttpClient by lazy {
        httpClient.newBuilder()
            .connectTimeout(PROXY_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .proxySelector(rotatingProxySelector)
            .addInterceptor(ProxyQuotaInterceptor(proxyStore))
            .addInterceptor(ProxyFailoverInterceptor(rotatingProxySelector))
            .eventListener(ProxyTrafficListener(proxyStore))
            .build()
    }

    /** NovelAI 请求用哪个客户端：代理实际生效时走代理，否则直连。开关切换无需重建 API。 */
    private fun novelAiClient(): OkHttpClient =
        if (proxyStore.settings.value.active) proxiedHttpClient else httpClient

    /**
     * 登录专用客户端：代理能力继承 [novelAiClient]，只把整体超时收紧到 60 秒。
     *
     * 图片生成需要 5 分钟的读取等待（服务端排队 + 出图），而登录只在一次
     * 快速请求里完成。让登录继承 5 分钟会让"网络不通"表现为长时间无响应。
     */
    private fun authClient(): OkHttpClient =
        novelAiClient().newBuilder().callTimeout(60, TimeUnit.SECONDS).build()

    init {
        // SOCKS5 认证不在 OkHttp 层（proxyAuthenticator 只管 HTTP 代理的 407）——
        // JDK 的 Socket 实现走全局 java.net.Authenticator，不注册它凭据会被代理拒绝。
        Authenticator.setDefault(SocksProxyAuthenticator(rotatingProxySelector))
    }

    val credentialStore: CredentialStore = KeystoreCredentialStore(application)

    val sessionState: SessionState = SessionState(
        connected = credentialStore.hasCredential(),
        type = credentialStore.hint()?.type,
    )

    val api: NovelAiApi = OkHttpNovelAiApi(
        baseUrl = BuildConfig.NOVELAI_API_BASE_URL,
        clientFactory = ::novelAiClient,
        json = json,
    )

    val database: PocketNaiDatabase by lazy { PocketNaiDatabase.build(application) }

    val fileStore: GenerationFileStore by lazy { GenerationFileStore(application) }

    val characterLibrary by lazy { net.pocketnai.data.settings.CharacterLibraryStore(application) }
    val settingsStore: SettingsStore by lazy { SettingsStore(application) }

    val generationDraftPreferences: GenerationDraftPreferences by lazy {
        GenerationDraftPreferences(application)
    }

    val mediaStoreExporter: MediaStoreExporter by lazy {
        MediaStoreExporter(application) { settingsStore.stripExportMetadata.value }
    }

    /** 参考图处理管线（解码 / 变换 / 编码 / 落盘）。全部几何计算在 domain 层，见 ImageGeometry。 */
    val referenceImageProcessor: ReferenceImageProcessor by lazy {
        ReferenceImageProcessor(application, fileStore, database.generationDao()::galleryOriginOf)
    }

    /**
     * 图片元数据探针。
     *
     * 与参考图处理器共用 [fileStore]，但**必须在它之前调用**：参考图落盘时会重新编码 PNG，
     * 那一步会把 NovelAI 写在文本块里的参数全部丢掉。
     */
    val imageMetadataInspector: AndroidImageMetadataInspector by lazy {
        AndroidImageMetadataInspector(application, fileStore, json)
    }

    val draftStore: GenerationDraftStore = GenerationDraftStore()

    /**
     * 流式中间预览的状态出口：生成页写入、画廊占位卡读取。
     *
     * 与 [draftStore] 同层 —— 都是"跨界面共享的一小块内存状态"，
     * 不需要落盘（预览图本身在 cache 目录，由文件层管）。
     */
    val generationPreviewStore: GenerationPreviewStore = GenerationPreviewStore()

    /**
     * 画廊列表顺序的快照：用户点进详情页时写入，详情页左右滑动时读取。
     * 见 [GalleryOrderSnapshot] 的注释 —— 它是快照而不是实时流，故意如此。
     */
    val galleryOrderSnapshot: GalleryOrderSnapshot = GalleryOrderSnapshot()

    val generationRepository: GenerationRepository by lazy {
        GenerationRepository(
            api = api,
            credentialStore = credentialStore,
            dao = database.generationDao(),
            fileStore = fileStore,
            referenceEncoder = referenceImageProcessor,
            liveReferencePaths = net.pocketnai.domain.image.LiveReferencePathsProvider {
                DraftReferencePathsProvider(generationDraftPreferences).provide() + characterLibrary.liveReferencePaths() +
                    openAiImageSettings.loadDraft().references.map { it.relativePath }
            },
            // 流式预览的开关与失败计数都归设置层：连续失败 3 次会自动关闭，
            // 那时这里读到的就是 false，生成回到已验证的 ZIP 链路。
            // 2026-11-04: retired by user request, including previously enabled installs.
            streamingEnabled = { false },
            onStreamingFailure = { settingsStore.recordStreamingFailure() },
            promptMacros = { promptFavoriteRepository.snapshot() },
            sfwEnabled = { settingsStore.sfwMode.value },
        )
    }

    /**
     * Access Key 派生器。默认在 Dispatchers.Default 上执行 ——
     * Argon2 的 CPU 与内存开销不能落在主线程上。
     */
    val accessKeyDeriver: AccessKeyDeriver = NovelAiAccessKeyDeriver()

    val authApi: NovelAiAuthApi = OkHttpNovelAiAuthApi(
        baseUrl = BuildConfig.NOVELAI_API_BASE_URL,
        clientFactory = ::authClient,
        json = json,
    )

    /** 多账号"添加账号"的统一入口：两种来源都先验证再落盘（见 [AccountAdder]）。 */
    val accountAdder: AccountAdder by lazy {
        AccountAdder(
            credentialStore = credentialStore,
            api = api,
            authApi = authApi,
            accessKeyDeriver = accessKeyDeriver,
        )
    }

    val promptFavoriteRepository: PromptFavoriteRepository by lazy {
        PromptFavoriteRepository(dao = database.promptFavoriteDao())
    }

    /**
     * 图片收藏。
     *
     * 与 [generationRepository] 分开：它只管 `favorite_images` 这一张关联表，
     * 不参与生成链路，两边没有必要绑在一起（画廊与详情页各自消费）。
     */
    val favoriteImageRepository: FavoriteImageRepository by lazy {
        FavoriteImageRepository(dao = database.favoriteImageDao())
    }

    /**
     * Anlas 消耗流水账目仓库。
     *
     * 记录每次生图与超分放大等操作观察到的点数变动。
     */
    val anlasLedgerRepository: AnlasLedgerRepository by lazy {
        AnlasLedgerRepository(dao = database.anlasTransactionDao())
    }

    /**
     * 账户余额。只在内存中缓存，不落库（规划书 §7.4）——
     * 余额属于"当前会话的账户事实"，跨会话持久化会把上一个账号的余额显示给下一个账号。
     */
    val accountBalanceRepository: AccountBalanceRepository = AccountBalanceRepository(
        api = api,
        credentialStore = credentialStore,
    )

    /**
     * 费用预估。用 [NovelAiPaidAnlasFormula]：计价式子与免费规则都是 2026-09-14
     * 从官方网页前端 bundle 反解出来的（见技术决策记录），不再是"未校准"状态。
     * 超出官方报价范围的参数仍然返回"费用待确认"，不给猜测数字（余额规划 §10）。
     */
    val anlasCostCalculator: AnlasCostCalculator = AnlasCostCalculator(NovelAiPaidAnlasFormula())

    /**
     * 标签补全的来源。与生成共用同一个 [api]，但补全失败会静默成"没有建议"，
     * 不会碰生成链路上的任何状态。
     */
    val tagSuggestionSource: TagSuggestionSource by lazy {
        NovelAiTagSuggestionSource(api = api, credentialStore = credentialStore)
    }

    /**
     * 检查更新：读 GitHub 上公开的 Release 信息。
     *
     * 与 NovelAI 链路完全无关 —— 匿名 GET、不带凭据、不带任何用户数据。
     * 用派生客户端（30 秒整体超时）：这是一次快速查询，不该继承生成用的 5 分钟读超时。
     */
    val githubReleaseApi: GitHubReleaseApi by lazy {
        GitHubReleaseApi(
            repo = BuildConfig.UPDATE_REPO,
            client = httpClient.newBuilder().callTimeout(30, TimeUnit.SECONDS).build(),
            json = json,
        )
    }

    /** 更新包下载：走基础客户端（几十 MB 的大文件需要长读超时）。 */
    val updateDownloader: UpdateDownloader by lazy { UpdateDownloader(application, httpClient) }

    private companion object {
        /** 代理模式下的连接超时 —— "3 秒不通就换节点"的来源。 */
        const val PROXY_CONNECT_TIMEOUT_SECONDS = 3L
    }
}
