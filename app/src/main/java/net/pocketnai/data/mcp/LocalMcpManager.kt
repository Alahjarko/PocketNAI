package net.pocketnai.data.mcp

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Base64
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import net.pocketnai.BuildConfig
import net.pocketnai.domain.mcp.McpProtocol
import net.pocketnai.domain.mcp.McpComics
import net.pocketnai.ui.comic.ComicAgent
import net.pocketnai.domain.chat.*
import net.pocketnai.domain.task.BackgroundTasks
import java.io.File
import java.net.BindException

interface McpImagePlan {
    val provider: String
    val prompt: String
    val negative: String
    val description: String
    val quote: String
    val characterDetails: String
    val maskBase: net.pocketnai.domain.model.ReferenceImage? get() = null
    val galleryRefs: Set<String> get() = emptySet()
}
interface McpImageBackend {
    fun newComicAgent(): ComicAgent = throw McpToolFailure("漫画服务不可用")
    suspend fun comicPath(imageId: String): String = throw McpToolFailure("漫画底图不可用")
    suspend fun capabilities(): JsonObject
    suspend fun prepare(arguments: JsonObject, sourceIds: Map<String, String>): McpImagePlan
    suspend fun quote(plan: McpImagePlan): String
    suspend fun generate(plan: McpImagePlan, protection: BackgroundTasks.Task,
        beforeSend: suspend () -> Unit, onImage: suspend (String) -> Unit)
    suspend fun inspect(imageId: String, beforeId: String?, region: Area?): List<Pair<String, String>> =
        throw McpToolFailure("图片审阅暂不可用")
    suspend fun image(imageId: String): McpImageData
}
class McpToolFailure(message: String, val uncertain: Boolean = true) : IllegalStateException(message)

internal fun McpImageJob.generationFailed(failure: Exception): McpImageJob {
    val rejected = (failure is ChatFailure && !failure.uncertain) ||
        (failure is McpToolFailure && !failure.uncertain)
    return if (rejected) copy(state = McpImageJob.FAILED,
        message = failure.message?.takeIf { it.isNotBlank() } ?: "生成失败，未自动重试")
    else copy(state = McpImageJob.UNCERTAIN, message = "任务未完成，请核对画廊与费用；没有重试")
}

// Only report trusted validation messages to MCP clients. Never expose an arbitrary exception.
private suspend fun checkImagePlan(check: suspend () -> Unit) {
    try {
        check()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        val message = if (e is McpToolFailure || e is ChatFailure) e.message else null
        throw McpToolFailure(message ?: "发送前检查未通过，未发送图片请求", uncertain = false)
    }
}
interface LocalMcpOwner { val localMcpManager: LocalMcpManager }

/** Process-owned tasks outlive HTTP calls. Stopping the listener never cancels a sent POST. */
class LocalMcpManager(
    context: Context,
    private val backend: McpImageBackend,
    private val store: McpJobStore = McpJobStore(File(context.filesDir, "mcp-jobs")),
    private val access: McpAccess = McpAccess(context),
    private val serviceStart: ((LocalMcpManager) -> Unit)? = null,
) : McpProtocol.McpTools {
    data class State(
        val running: Boolean = false, val starting: Boolean = false, val stopping: Boolean = false,
        val recovering: Boolean = false, val receivedRequest: Boolean = false,
        val listedTools: Int = 0, val lastSwap: String? = null,
        val references: Map<String, net.pocketnai.domain.model.GalleryItem> = emptyMap(),
        val viewable: Set<String> = emptySet(),
        val permission: ChatToolPermission = ChatToolPermission.ASK, val jobs: List<McpImageJob> = emptyList(),
        val message: String? = null, val executing: Boolean = false,
    ) { val active get() = if (executing) 1 else 0
        val pending get() = jobs.count { it.state == McpImageJob.PENDING }
        fun automatic(count: Int, comic: Boolean) = when (permission) {
            ChatToolPermission.ASK -> false
            ChatToolPermission.SINGLE_IMAGE -> count == 1 && !comic
            ChatToolPermission.FULL -> true
        }
    }
    private val app = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + CoroutineExceptionHandler { _, _ ->
        operationFailed()
    })
    private val mutex = Mutex()
    private val _state = MutableStateFlow(State())
    val state = _state.asStateFlow()
    @androidx.annotation.VisibleForTesting
    @Volatile internal var server: LocalMcpServer? = null
        private set
    private var checking: Job? = null
    private var attached = false
    @Volatile private var serial = 0L
    @Volatile private var lastActivity = SystemClock.elapsedRealtime()
    private data class Plan(val items: List<McpImagePlan>, val comic: McpComicWrite?)
    private val plans = mutableMapOf<String, Plan>()
    internal fun newComicAgent() = backend.newComicAgent()
    @Volatile private var stoppingBatch: String? = null
    internal val comics = McpBooks(access, ::newComicAgent)
    private var restoreBooks = false
    internal fun restoreComics() {
        scope.launch { mutex.withLock { if (state.value.running) comics.restore() } }
    }
    internal fun allowView(refId: String, enabled: Boolean) {
        _state.update { if (refId !in it.references) it else
            it.copy(viewable = if (enabled) it.viewable + refId else it.viewable - refId) }
    }
    internal fun maskBase(jobId: String) = plans[jobId]?.items?.singleOrNull()?.maskBase
    private val preparing = Mutex()
    private val imageLinks = McpImageLinks()
    private val ready = scope.async {
        val recovered = withContext(Dispatchers.IO) { store.recover() }
        _state.update { it.copy(jobs = recovered) }
    }

    fun start(permission: ChatToolPermission, restore: Boolean = false) {
        val current = state.value
        if (current.running || current.starting || ((current.stopping || attached) && current.active == 0)) return
        serial++
        restoreBooks = restore
        _state.update { it.copy(starting = true, stopping = false, permission = permission, message = null) }
        if (attached) { scope.launch { attach() }; return }
        try {
            if (serviceStart != null) serviceStart.invoke(this)
            else ContextCompat.startForegroundService(app, Intent(app, LocalMcpService::class.java))
        }
        catch (_: RuntimeException) { _state.update { it.copy(starting = false, permission = ChatToolPermission.ASK, message = "本机服务未能启动，请在应用内重试") } }
    }
    // Keep listener ownership in the process scope even when a service is destroyed mid-bind.
    internal suspend fun attach() = mutex.withLock {
        ready.await()
        if (!_state.value.starting) return@withLock
        attached = true
        try {
            if (restoreBooks) comics.restore()
            bind(serial)
            lastActivity = SystemClock.elapsedRealtime()
            _state.update { it.copy(running = true, starting = false) }
        } catch (e: Exception) {
            comics.disconnect()
            attached = false
            _state.update { it.copy(starting = false, permission = ChatToolPermission.ASK, message = bindFailure(e)) }
        }
    }

    private fun bindFailure(e: Exception) = if (e is BindException)
        "本机端口 $PORT 被占用，请关闭占用端口的服务后重试"
    else "本机 MCP 未能启动，请重新开启连接"

    private suspend fun bind(session: Long) = withContext(NonCancellable + Dispatchers.IO) {
        val protocol = McpProtocol(this@LocalMcpManager, BuildConfig.VERSION_NAME) { count ->
            _state.update { if (serial == session && (it.starting || it.running))
                it.copy(listedTools = count, receivedRequest = true) else it }
        }
        val listener = LocalMcpServer(PORT, access.token(), protocol, readImage = ::sharedImage) {
            if (serial == session) {
                lastActivity = SystemClock.elapsedRealtime()
                _state.update { if (it.running && !it.receivedRequest && serial == session)
                    it.copy(receivedRequest = true) else it }
            }
        }
        try {
            listener.start(5_000, true)
            check(listener.isAlive)
            server = listener
        } catch (e: Exception) {
            listener.stop()
            throw e
        }
    }

    // A transport repair never starts a user session or replays a tool / provider request.
    internal fun checkListener(probe: Boolean = true): Job = scope.launch {
        if (!_state.value.running || !attached) return@launch
        checking?.takeIf { it.isActive }?.let { it.join(); return@launch }
        checking = coroutineContext.job
        val session = serial
        fun current() = session == serial && attached && _state.value.running
        val listener = server
        if (listener?.isAlive == true && (!probe || listener.reachable())) return@launch
        if (listener?.isAlive == true) {
            delay(400)
            if (!current() || listener.reachable()) return@launch
        }
        val retries = longArrayOf(0L, 500L, 1500L)
        for ((attempt, wait) in retries.withIndex()) {
            delay(wait)
            mutex.withLock {
                if (!current()) return@launch
                _state.update { it.copy(recovering = true, receivedRequest = false, listedTools = 0) }
                withContext(Dispatchers.IO) { server?.stop() }
                server = null
                try {
                    bind(session)
                    if (probe && server?.reachable() != true) {
                        if (attempt == retries.lastIndex) stopLocked("本机端口 $PORT 无法连接，请重新开启连接")
                        return@withLock
                    }
                    _state.update { it.copy(recovering = false) }
                    return@launch
                } catch (e: Exception) {
                    if (attempt == retries.lastIndex) stopLocked(bindFailure(e))
                }
            }
        }
    }

    fun shareReference(item: net.pocketnai.domain.model.GalleryItem) {
        val refId = "gallery_" + java.util.UUID.randomUUID()
        _state.update { current ->
            if (!current.running || current.references.size >= 16 || current.references.values.any { it.imageId == item.imageId }) current
            else current.copy(references = current.references + (refId to item))
        }
    }

    fun removeReference(refId: String) {
        _state.update { it.copy(references = it.references - refId, viewable = it.viewable - refId) }
    }

    fun stop() { scope.launch { stopListening() } }
    internal fun screenOff() { scope.launch { stopListening("锁屏后已关闭连接") } }
    private fun operationFailed() { _state.update { it.copy(message = "本机操作未完成，请检查存储和任务状态；没有自动重试") } }
    private suspend fun stopListening(reason: String? = null) = mutex.withLock { stopLocked(reason) }
    private suspend fun stopLocked(reason: String?) {
        serial++
        _state.update { it.copy(running = false, starting = false, stopping = attached,
            recovering = false, receivedRequest = false, listedTools = 0, lastSwap = null, message = reason ?: it.message,
            permission = ChatToolPermission.ASK, references = emptyMap(),
            viewable = emptySet()) }
        comics.disconnect()
        imageLinks.clear()
        withContext(Dispatchers.IO) { server?.stop() }; server = null
        _state.value.jobs.filter { it.waiting }.forEach { job ->
            save(job.copy(state = McpImageJob.CANCELLED, message = "连接已结束，未发送")); plans.remove(job.id)
        }
    }
    internal fun detached() {
        attached = false
        scope.launch {
            mutex.withLock {
                val interrupted = state.value.running || state.value.starting
                stopLocked(if (interrupted) "本机服务已中断，请重新开启连接" else null)
                _state.update { it.copy(stopping = false) }
            }
        }
    }
    internal fun expireIfIdle(now: Long = SystemClock.elapsedRealtime()) {
        scope.launch {
            mutex.withLock {
                if (state.value.running && state.value.active == 0 && now - lastActivity > 20 * 60_000L)
                    stopLocked("超过 20 分钟未收到请求，连接已关闭")
            }
        }
    }
    suspend fun connectionToken(): String = withContext(Dispatchers.IO) { access.token() }
    fun resetConnection() { scope.launch { stopListening(); comics.forget(); withContext(Dispatchers.IO) { access.reset() }; _state.update { it.copy(message = "连接令牌已重置，请重新配置客户端") } } }
    fun approve(id: String) { scope.launch { approveNow(id, false) } }
    fun reject(id: String) { scope.launch { cancel(id) } }

    override suspend fun call(name: String, arguments: JsonObject): JsonObject {
        ready.await()
        if (!_state.value.running) return McpProtocol.failure("本机服务已关闭，请先在 PocketNAI 开启")
        val connection = serial
        val comicWrite = name == ComicProjectTools.EDIT || name == ComicTools.GENERATE
        val swapping = name == ComicTools.REPLACE || comicWrite &&
            (arguments["action"] == JsonPrimitive("replace") || "replacements" in arguments)
        val result = try {
            val schema = McpProtocol.schema.firstOrNull { it.jsonObject.string("name") == name }
                ?.jsonObject?.get("inputSchema")?.jsonObject ?: throw McpToolFailure("未知工具")
            val allowed = schema.getValue("properties").jsonObject.keys
            if (arguments.keys.any { it !in allowed }) throw McpToolFailure("工具参数包含不支持的字段")
            if (schema.getValue("required").jsonArray.any { it.jsonPrimitive.content !in arguments })
                throw McpToolFailure("请补齐工具所需参数")
            // Compatibility for clients which expose generate_comic but omit newer write tools.
            // Never send malformed edits down the paid generation path.
            val route = if (name == ComicTools.GENERATE) {
                when (arguments["action"]) {
                    JsonPrimitive("replace"), JsonPrimitive("undo") -> ComicProjectTools.EDIT
                    null, JsonPrimitive("generate") -> {
                        if ("replacements" in arguments || "order_revision" in arguments)
                            throw McpToolFailure("换图请指定 action=replace，不要提供 pages")
                        if ("request_id" !in arguments || "pages" !in arguments)
                            throw McpToolFailure("生成需要 request_id 和 pages")
                        name
                    }
                    else -> throw McpToolFailure("不支持的漫画操作")
                }
            } else name
            when (route) {
                McpComics.CREATE, McpComics.APPEND, ComicTools.GENERATE -> {
                    val input = if (route == ComicTools.GENERATE) JsonObject(arguments - "action") else arguments
                    McpProtocol.text(preparing.withLock { submit(input, connection, name) }.publicInfo())
                }
                ComicTools.REPLACE, McpComics.DELETE -> {
                    val shared = comics.value
                    preparing.withLock {
                        shared.changePage(name, arguments, ::comicImages) { target, source ->
                            _state.value.running && comics.value === shared &&
                                state.value.jobs.none { it.live && it.bookId != null && (it.bookId == target || it.bookId == source) }
                        }
                    }
                }
                ComicProjectTools.LIST -> McpProtocol.text(comics.value.list())
                ComicProjectTools.EDIT -> {
                    val shared = comics.value
                    McpProtocol.text(preparing.withLock {
                        if (arguments.string("action") == "replace") {
                            shared.replaceArtwork(arguments, ::comicImages) { book ->
                                state.value.running && comics.value === shared &&
                                    state.value.jobs.none { it.live && it.bookId == book }
                            }
                        } else {
                            if (name == ComicTools.GENERATE && arguments.keys != setOf("action", "book_id", "order_revision"))
                                throw McpToolFailure("撤销只需 action、book_id、order_revision")
                            comics.edit(arguments) { state.value.jobs.filter { it.live }.mapNotNull { it.bookId }.toSet() }
                        }
                    })
                }
                ComicTools.READ, ComicTools.LETTER, ReviewTools.REGION, ComicProjectTools.OUTLINE -> {
                    val shared = comics.value.resolve(arguments) ?: throw McpToolFailure("请先在本机助手连接中共享一本漫画")
                    val input = if (name == ComicProjectTools.OUTLINE && "book_id" !in arguments)
                        JsonObject(arguments + ("book_id" to JsonPrimitive(shared.bookId))) else arguments
                    shared.call(name, input) { _state.value.running && comics.value.books[shared.bookId] === shared }
                }
                ReviewTools.IMAGE -> inspect(arguments)
                ReviewTools.INPAINT -> {
                    val session = serial
                    val args = buildJsonObject {
                        (arguments - "ref_id").forEach { (k, v) -> put(k, v) }
                        put("img2img_ref", arguments.getValue("ref_id")); put("provider", "novelai")
                    }
                    McpProtocol.text(preparing.withLock { submit(args, session) }.publicInfo())
                }
                "get_image_capabilities" -> McpProtocol.text(buildJsonObject {
                    backend.capabilities().forEach { (key, value) -> put(key, value) }
                    val shelf = comics.value
                    shelf.books[shelf.current]?.info()?.let { put("shared_comic", it) }
                    put("shared_comics", shelf.list().getValue("books"))
                    put("server_version", BuildConfig.VERSION_NAME)
                    put("server_build", BuildConfig.VERSION_CODE)
                    put("server_tools", JsonArray(McpProtocol.schema.map { it.jsonObject.getValue("name") }))
                    val policy = state.value
                    put("automatic_tools", buildJsonArray {
                        if (policy.automatic(1, false)) add("submit_image_task")
                        if (policy.automatic(2, false)) add("submit_image_batch")
                        if (policy.automatic(1, true)) add(ComicTools.GENERATE)
                    })
                    put("comics", "automatic_tools is generation only. For existing art use list_comics then edit_comic or generate_comic with action=replace. No generation or page reads.")
                    put("review", "Use shared_comics permissions. can_view for gallery inspection, can_letter for lettering, can_arrange for arrangement. Read before replace_comic_page or delete_comic_page, both need can_change_pages. Inpainting requires confirmation.")
                    put("available_images", buildJsonArray {
                        _state.value.references.entries.forEachIndexed { index, (ref, item) ->
                            add(buildJsonObject {
                                put("ref_id", ref); put("position", index + 1); put("can_view", ref in _state.value.viewable)
                                put("width", item.width); put("height", item.height)
                            })
                        }
                    })
                })
                "submit_image_task", "submit_image_batch" -> {
                    val session = serial
                    if ((name == "submit_image_batch") != ("images" in arguments)) throw McpToolFailure("批次必须提供 images")
                    McpProtocol.text(preparing.withLock { submit(arguments, session) }.publicInfo())
                }
                "get_image_task" -> {
                    val id = jobId(arguments)
                    val seconds = arguments["wait_seconds"]?.let { (it as? JsonPrimitive)?.intOrNull?.takeIf { n -> n in 0..20 }
                        ?: throw McpToolFailure("wait_seconds 须为 0–20 的整数") } ?: 0
                    val initial = read(id)
                    if (seconds > 0 && initial.live) {
                        withTimeoutOrNull(seconds * 1000L) { state.first { s ->
                            val current = s.jobs.firstOrNull { it.id == id }
                            current?.state != initial.state || current.imageIds.size != initial.imageIds.size
                        } }
                    }
                    McpProtocol.text(read(id).publicInfo())
                }
                "get_image_result" -> {
                    val job = read(jobId(arguments))
                    val index = arguments["image_index"]?.let {
                        (it as? JsonPrimitive)?.takeUnless { value -> value.isString }?.intOrNull?.takeIf { position -> position in 1..job.imageCount }
                            ?: throw McpToolFailure("image_index 从 1 开始，不能超过任务张数")
                    } ?: 1
                    val imageId = job.imageIds.getOrNull(index - 1) ?: throw McpToolFailure("还没有可取回的图片，请查询任务状态，不要重复提交")
                    val session = serial
                    val image = backend.image(imageId)
                    mutex.withLock {
                        if (!_state.value.running || session != serial) throw McpToolFailure("连接已结束，请重新开启后查询原任务")
                        val url = BASE_URL + imageLinks.issue(imageId)
                        val data = buildJsonObject {
                            put("ref_id", "${job.id}:$index")
                            put("image_url", url)
                            put("markdown", "![生成的图片]($url)")
                            put("display_instructions", "Copy markdown into your final answer outside code fences. The link works locally while connected. Query this job again to refresh, never regenerate for display.")
                            put("width", image.width); put("height", image.height)
                            job.region?.let { put("edited_region", Json.encodeToJsonElement(it)) }
                            put("message", "正文图片预览；完整原图保存在 PocketNAI 画廊")
                        }
                        buildJsonObject {
                            put("structuredContent", data)
                            put("content", buildJsonArray {
                                add(buildJsonObject {
                                    put("type", "image"); put("mimeType", image.mimeType)
                                    put("data", Base64.encodeToString(image.bytes, Base64.NO_WRAP))
                                })
                                add(buildJsonObject { put("type", "text"); put("text", data.toString()) })
                            })
                            put("isError", false)
                        }
                    }
                }
                "cancel_image_task" -> McpProtocol.text(cancel(jobId(arguments)).publicInfo())
                else -> McpProtocol.failure("未知工具")
            }
        } catch (e: McpToolFailure) { McpProtocol.failure(e.message ?: "任务未完成") }
        catch (failure: net.pocketnai.domain.chat.ChatFailure) { McpProtocol.failure(failure.userMessage) }
        catch (_: Exception) { McpProtocol.failure("操作未完成，请核对任务状态；没有自动重试") }
        if (swapping) {
            val status = if (result["isError"] == JsonPrimitive(true)) "换页请求未通过"
                else "已完成换页"
            _state.update { if (it.running && serial == connection) it.copy(lastSwap = "$status · $name") else it }
        }
        return result
    }
    private suspend fun inspect(args: JsonObject): JsonObject {
        val session = serial
        val region = args["region"]?.let { ComicTools.parse { Json.decodeFromJsonElement<Area>(it) } }
        val refs = listOfNotNull(args["ref_id"], args["before_ref_id"]).map { value ->
            val id = (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw McpToolFailure("需要 ref_id")
            if (id.startsWith("gallery_") && id !in _state.value.viewable) throw McpToolFailure("这张参考图尚未允许外部审图")
            id to resolveSources(buildJsonObject { put("img2img_ref", id) }).getValue(id)
        }
        val images = backend.inspect(refs.first().second, refs.getOrNull(1)?.second, region)
        if (serial != session || !_state.value.running || refs.any { (key, id) ->
            key.startsWith("gallery_") && (key !in _state.value.viewable || _state.value.references[key]?.imageId != id)
        }) throw McpToolFailure("审图授权已结束")
        return McpProtocol.visual(args, images)
    }

    private suspend fun sharedImage(path: String): McpImageData? {
        val session = serial
        if (!_state.value.running) return null
        val id = imageLinks.resolve(path) ?: return null
        val image = backend.image(id) // Rechecks existence and current SFW policy on every fresh fetch.
        return image.takeIf { _state.value.running && session == serial && imageLinks.resolve(path) == id }
    }
    private suspend fun resolveSources(args: JsonObject): Map<String, String> {
        val ids = buildSet {
            fun collectId(value: JsonElement) {
                val id = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
                    ?: throw McpToolFailure("请使用取图结果中的 ref_id")
                add(id)
            }
            for (key in listOf("img2img_ref", "precise_ref", "vibe_ref")) args[key]?.let(::collectId)
            for (key in listOf("precise_refs", "vibe_refs", "reference_refs")) {
                val array = args[key] as? JsonArray ?: continue
                if (array.size > 16) throw McpToolFailure("参考图数量超过限制")
                array.forEach { row ->
                    if (key == "reference_refs") collectId(row)
                    else (row as? JsonObject)?.get("ref_id")?.let(::collectId)
                }
            }
        }
        return ids.associateWith { id ->
            _state.value.references[id]?.let { return@associateWith it.imageId }
            if (!Regex("[0-9a-f]{64}:[1-9][0-9]{0,2}").matches(id)) throw McpToolFailure("只接受已有 MCP 结果的 ref_id")
            read(id.substringBefore(':')).imageIds.getOrNull(id.substringAfter(':').toInt() - 1)
                ?: throw McpToolFailure("尚无该参考图")
        }
    }

    private fun List<String>.numbered() = if (size == 1) single() else
        mapIndexed { index, text -> "${index + 1}. $text" }.joinToString("\n")

    private suspend fun comicImages(refs: List<String>): McpPageImages {
        val ids = refs.distinct().associateWith { ref ->
            resolveSources(buildJsonObject { put("img2img_ref", ref) }).getValue(ref)
        }
        fun permitted() = ids.all { (ref, image) ->
            !ref.startsWith("gallery_") || (ref in state.value.viewable && state.value.references[ref]?.imageId == image)
        }
        if (!permitted()) throw McpToolFailure("画廊图片需要先允许外部审图")
        return McpPageImages(ids.mapValues { backend.comicPath(it.value) }, ::permitted)
    }

    private suspend fun importPages(write: McpComicWrite, id: String, fingerprint: String): McpImageJob {
        val (paths, permitted) = comicImages(write.plan.refs.flatten())
        val job = McpImageJob(id, fingerprint, System.currentTimeMillis(), "comic", "",
            description = "组装漫画", quote = "不消耗生图额度", imageCount = 0,
            state = McpImageJob.RUNNING, message = "正在保存漫画", bookId = write.target.bookId,
            firstPage = write.firstPage, plannedPages = write.plan.refs.size)
        // Reserve before touching the book. Lost responses or process death cannot duplicate pages.
        return withContext(NonCancellable) {
            withContext(Dispatchers.IO) { store.write(job) }
            val result = try {
                write.addExisting(write.plan.refs.map { row -> row.map(paths::getValue) }, permitted)
                job.copy(state = McpImageJob.SUCCEEDED, pagesAdded = job.plannedPages, message = "已保存到漫画")
            } catch (_: Exception) {
                job.copy(state = McpImageJob.UNCERTAIN, message = "请检查漫画、底图和授权，未自动重试")
            }
            withContext(Dispatchers.IO) { store.write(result) }
            result
        }
    }

    private suspend fun submit(args: JsonObject, session: Long, comicTool: String? = null): McpImageJob {
        val requestId = (args["request_id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?.takeIf { Regex("[A-Za-z0-9_-]{8,128}").matches(it) } ?: throw McpToolFailure("请提供唯一且可复用的 request_id")
        val id = McpJobStore.digest(requestId)
        val fingerprint = McpJobStore.digest(comicTool.orEmpty() + JsonObject(args.filterKeys { it != "request_id" }.toSortedMap()).toString())
        suspend fun previous(): McpImageJob? = withContext(Dispatchers.IO) { store.read(id) }?.also {
            if (it.fingerprint != fingerprint) throw McpToolFailure("request_id 已用于不同参数，未发送新请求")
        }
        mutex.withLock { previous()?.let { return it } }
        if (args.toString().contains(connectionToken())) throw McpToolFailure("生成参数不能包含连接令牌")
        val mask = args["region"]?.let { ComicTools.parse { Json.decodeFromJsonElement<Area>(it) } }
        val write = comicTool?.let {
            val shelf = comics.value
            val creating = it == McpComics.CREATE || args["new_book"] == JsonPrimitive(true)
            val parent = if (creating) null else shelf.resolve(args)
            if (!creating && parent == null && shelf.previous.grants.isNotEmpty())
                throw McpToolFailure("请恢复共享后继续原书，明确另开作品才传 new_book=true")
            McpComicWrite.prepare(id, it, args, parent, ::newComicAgent, { key -> comics.value.books[key] },
                { _state.value.running && session == serial }, comics::share)
        }
        if (write != null && !write.plan.generate) return importPages(write, id, fingerprint)
        val rows = write?.plan?.prompts ?: if ("images" !in args) listOf(args) else {
            val items = args["images"] as? JsonArray ?: throw McpToolFailure("images 必须是数组")
            if (items.size !in 2..net.pocketnai.domain.chat.ImageChatTools.MAX_IMAGES) throw McpToolFailure("每批 2–12 张")
            val provider = args["provider"] ?: throw McpToolFailure("请选择生图服务")
            items.map { value ->
                val row = value as? JsonObject ?: throw McpToolFailure("批次每一项必须为对象")
                if (row.keys.any { it !in McpProtocol.imageFields || it == "provider" || it == "request_id" })
                    throw McpToolFailure("批次包含不支持的参数")
                JsonObject(row + ("provider" to provider))
            }
        }
        val items = rows.map { row ->
            if (!_state.value.running || session != serial) throw McpToolFailure("连接已结束，未发送")
            backend.prepare(row, resolveSources(row)).also {
                if (mask != null && it.maskBase == null) throw McpToolFailure("未能创建重绘蒙版")
            }
        }
        val job = mutex.withLock {
            previous()?.let { return it }
            if (!_state.value.running || session != serial) throw McpToolFailure("连接已结束，未发送")
            if (_state.value.jobs.count { it.live } >= 4) throw McpToolFailure("待处理任务较多，请先完成或取消已有任务")
            val single = items.singleOrNull()
            val details = items.map { item ->
                listOf(item.description, item.prompt, item.negative.takeIf { it.isNotBlank() }?.let { "排除词：$it" },
                    item.characterDetails).filterNotNull().joinToString("\n")
            }
            val automatic = mask == null && _state.value.automatic(items.size, write != null)
            McpImageJob(id, fingerprint, System.currentTimeMillis(), items.first().provider,
                single?.prompt ?: details.numbered(), single?.negative.orEmpty(),
                write?.description ?: single?.description ?: "批量生成 · ${items.size} 张 · 逐张执行",
                items.map { it.quote }.numbered(), characterDetails = single?.characterDetails.orEmpty(),
                imageCount = items.size, region = mask, bookId = write?.target?.bookId,
                firstPage = write?.firstPage ?: 0, plannedPages = write?.plan?.draft?.pages?.size ?: 0)
                .let { if (automatic) it.copy(state = McpImageJob.QUEUED, message = "已授权，排队中") else it }
                .also { save(it); plans[id] = Plan(items, write) }
        }
        if (job.state == McpImageJob.QUEUED) drainQueue()
        return job
    }
    // One worker per manager. A rejected plan must not strand the next authorized job.
    private var draining = false
    private fun drainQueue() {
        scope.launch {
            if (draining) return@launch
            draining = true
            try {
                while (attached && state.value.running && state.value.active == 0) {
                    val next = state.value.jobs.lastOrNull { it.state == McpImageJob.QUEUED } ?: break
                    approveNow(next.id, true)
                    if (state.value.jobs.any { it.id == next.id && it.state == McpImageJob.QUEUED }) break
                }
            } finally { draining = false }
        }
    }

    private suspend fun approveNow(id: String, automatic: Boolean) {
        ready.await()
        data class Approved(val items: List<McpImagePlan>, val quotes: List<String>, val session: Long, val comic: McpComicWrite?)
        val work = mutex.withLock {
            val job = read(id)
            if (!_state.value.running || !attached) return
            if (automatic) {
                if (job.state != McpImageJob.QUEUED || job.region != null ||
                    !state.value.automatic(job.imageCount, job.bookId != null)) return
            } else if (job.state != McpImageJob.PENDING) return
            if (_state.value.active > 0) { _state.update { it.copy(message = "请等待正在生成的任务完成") }; return }
            val request = plans[id] ?: return
            val plan = request.items
            try {
                request.comic?.validate()
                if (plan.any { !_state.value.references.keys.containsAll(it.galleryRefs) })
                    throw McpToolFailure("参考图已撤回", uncertain = false)
                val quotes = plan.map { backend.quote(it) }
                val quote = quotes.numbered()
                if (quote != job.quote && !automatic) { save(job.copy(quote = quote, message = "报价已变化，请核对后再次确认")); return }
                save(job.copy(state = McpImageJob.RUNNING, quote = quote, message = "正在生成；已发送后不会重试"))
                _state.update { it.copy(executing = true) }
                Approved(plan, quotes, serial, request.comic)
            } catch (_: Exception) { save(job.copy(state = McpImageJob.FAILED, message = "参数、账号或费用校验未通过，未自动重试")); plans.remove(id); return }
        }
        val executionSerial = work.session
        var changedQuote: String? = null
        val protection = object : BackgroundTasks.Task {
            override suspend fun awaitReady() { ensureRunning() }
            override fun ensureRunning() { if (stoppingBatch == id || !attached || !_state.value.running || serial != executionSerial) throw McpToolFailure("连接已结束，未再发送请求", uncertain = false) }
            override fun waitingForUser(waiting: Boolean) = Unit
            override fun close() = Unit
        }
        try {
            withContext(NonCancellable) {
                for ((index, item) in work.items.withIndex()) {
                    if (index > 0) delay(1000)
                    protection.ensureRunning()
                    backend.generate(item, protection, beforeSend = {
                        checkImagePlan {
                            work.comic?.validate()
                            if (!_state.value.references.keys.containsAll(item.galleryRefs))
                                throw McpToolFailure("参考图已撤回", uncertain = false)
                            val latestQuote = backend.quote(item)
                            if (!automatic && latestQuote != work.quotes[index]) {
                                changedQuote = latestQuote
                                throw McpToolFailure("报价已变化，未发送", uncertain = false)
                            }
                            protection.ensureRunning()
                        }
                    }) { imageId -> mutex.withLock {
                        val latest = read(id)
                        check(latest.imageIds.size == index)
                        save(latest.copy(imageIds = latest.imageIds + imageId, message = "已保存 ${index + 1}/${work.items.size} 张"))
                    } }
                    val saved = read(id)
                    check(saved.imageIds.size == index + 1)
                    if (work.comic != null) {
                        val count = work.comic.generated(backend.comicPath(saved.imageIds.last()))
                        if (count != saved.pagesAdded) mutex.withLock {
                            save(read(id).copy(pagesAdded = count, message = "漫画已追加 $count/${saved.plannedPages} 页"))
                        }
                    }
                }
                mutex.withLock {
                    val latest = read(id)
                    if (latest.imageIds.isEmpty()) throw McpToolFailure("没有最终图片")
                    check(latest.pagesAdded == latest.plannedPages)
                    save(latest.copy(state = McpImageJob.SUCCEEDED, message = if (work.comic != null)
                        "已保存到漫画，可读取校样" else "已保存到 PocketNAI 画廊，可取回图片"))
                }
            }
        } catch (failure: Exception) {
            mutex.withLock {
                val latest = read(id)
                save(if (changedQuote != null && work.items.size == 1 && latest.imageIds.isEmpty() && serial == executionSerial) latest.copy(state = McpImageJob.PENDING, quote = changedQuote!!,
                    message = "发送前报价已变化，图片请求未发送；请重新核对确认")
                else if (stoppingBatch == id && latest.imageIds.isNotEmpty()) latest.copy(state = McpImageJob.CANCELLED, message = "已停止后续图片；已发送的请求请核对画廊与费用")
                else if (changedQuote != null) latest.copy(state = McpImageJob.FAILED, message = "报价变化，已停止后续请求，已保存图片可取回")
                else latest.generationFailed(failure))
            }
        } finally {
            stoppingBatch = null
            _state.update { it.copy(executing = false) }
            mutex.withLock { if (read(id).state != McpImageJob.PENDING) plans.remove(id) }
            if (!automatic) drainQueue()
        }
    }
    private suspend fun cancel(id: String): McpImageJob = mutex.withLock {
        val job = read(id)
        if (job.state == McpImageJob.RUNNING && job.imageCount > 1) {
            stoppingBatch = id
            return job.copy(message = "正在停止后续图片，已发送的请求继续保存").also { save(it) }
        }
        if (job.state == McpImageJob.RUNNING) throw McpToolFailure("请求可能已发送，不能取消；请等待并核对结果，不要重试")
        if (!job.waiting) return job
        job.copy(state = McpImageJob.CANCELLED, message = "已取消，未发送").also { save(it); plans.remove(id) }
    }
    private fun jobId(args: JsonObject) = (args["job_id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        ?.takeIf { Regex("[0-9a-f]{64}").matches(it) } ?: throw McpToolFailure("任务编号无效")
    private suspend fun read(id: String) = withContext(Dispatchers.IO) { store.read(id) } ?: throw McpToolFailure("没有此任务；不会自动重新提交")
    private suspend fun save(job: McpImageJob) {
        withContext(Dispatchers.IO) { store.write(job) }
        _state.update {
            val all = (it.jobs.filterNot { old -> old.id == job.id } + job).sortedByDescending { row -> row.createdAt }
            val live = all.filter { row -> row.live }
            it.copy(jobs = (live + all.filterNot { row -> row in live }.take(40)).sortedByDescending { row -> row.createdAt })
        }
    }
    private fun McpImageJob.publicInfo() = buildJsonObject {
        put("job_id", id); put("state", state); put("provider", provider); put("parameters", description)
        put("image_count", imageCount); put("completed", imageIds.size)
        put("quote", quote); put("message", message); put("has_image", imageIds.isNotEmpty())
        if (bookId != null) {
            put("book_id", bookId); put("first_page", firstPage)
            put("pages_added", pagesAdded); put("planned_pages", plannedPages)
            put("next_page", firstPage + pagesAdded)
            comics.value.books[bookId]?.revisions(id, firstPage, pagesAdded)
                ?.takeIf { it.isNotEmpty() }?.let { put("page_revisions", it) }
        }
        put("results", buildJsonArray {
            imageIds.indices.forEach { index -> add(buildJsonObject {
                put("image_index", index + 1); put("ref_id", "$id:${index + 1}")
            }) }
        })
        put("next_action", when (state) {
            McpImageJob.PENDING -> "wait_for_user"
            McpImageJob.QUEUED, McpImageJob.RUNNING -> "get_image_task"
            McpImageJob.SUCCEEDED -> when {
                bookId == null -> "get_image_result"
                pagesAdded == 0 -> "generate_comic or append_comic_pages"
                else -> ComicTools.READ
            }
            else -> if (imageIds.isNotEmpty()) "get_image_result" else "stop"
        })
        if (characterDetails.isNotBlank()) put("character_details", characterDetails)
    }
    companion object {
        const val PORT = 47761
        const val BASE_URL = "http://127.0.0.1:47761"
        const val URL = "$BASE_URL/mcp"
        // Changing the URL makes clients such as RikkaHub negotiate and fetch tools again.
        val reconnectUrl = "$URL/v${BuildConfig.VERSION_CODE}"
    }
}
