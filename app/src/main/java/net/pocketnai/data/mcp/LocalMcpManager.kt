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
import net.pocketnai.domain.mcp.McpProtocol
import net.pocketnai.domain.chat.*
import net.pocketnai.domain.task.BackgroundTasks
import java.io.File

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
    suspend fun capabilities(): JsonObject
    suspend fun prepare(arguments: JsonObject, sourceIds: Map<String, String>): McpImagePlan
    suspend fun quote(plan: McpImagePlan): String
    suspend fun generate(plan: McpImagePlan, protection: BackgroundTasks.Task,
        beforeSend: suspend () -> Unit, onImage: suspend (String) -> Unit)
    suspend fun inspect(imageId: String, beforeId: String?, region: Area?): List<Pair<String, String>> =
        throw McpToolFailure("图片审阅暂不可用")
    suspend fun image(imageId: String): McpImageData
}
class McpToolFailure(message: String) : IllegalStateException(message)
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
        val references: Map<String, net.pocketnai.domain.model.GalleryItem> = emptyMap(),
        val viewable: Set<String> = emptySet(),
        val comicId: String? = null, val lettering: Boolean = false,
        val directGeneration: Boolean = false, val jobs: List<McpImageJob> = emptyList(),
        val message: String? = null, val executing: Boolean = false,
    ) { val active get() = if (executing) 1 else 0
        val pending get() = jobs.count { it.state == McpImageJob.PENDING } }
    private val app = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + CoroutineExceptionHandler { _, _ ->
        operationFailed()
    })
    private val mutex = Mutex()
    private val _state = MutableStateFlow(State())
    val state = _state.asStateFlow()
    private var server: LocalMcpServer? = null
    private var attached = false
    @Volatile private var serial = 0L
    @Volatile private var lastActivity = SystemClock.elapsedRealtime()
    private val plans = mutableMapOf<String, List<McpImagePlan>>()
    @Volatile private var stoppingBatch: String? = null
    @Volatile private var comic: McpComicSession? = null
    internal fun shareComic(session: McpComicSession?) {
        if (!_state.value.running) return
        comic = session
        _state.update { it.copy(comicId = session?.bookId, lettering = session?.lettering == true) }
    }
    internal fun allowView(refId: String, enabled: Boolean) {
        _state.update { if (refId !in it.references) it else
            it.copy(viewable = if (enabled) it.viewable + refId else it.viewable - refId) }
    }
    internal fun maskBase(jobId: String) = plans[jobId]?.singleOrNull()?.maskBase
    private val preparing = Mutex()
    private val imageLinks = McpImageLinks()
    private val ready = scope.async {
        val recovered = withContext(Dispatchers.IO) { store.recover() }
        _state.update { it.copy(jobs = recovered) }
    }

    fun start(directGeneration: Boolean) {
        if (_state.value.running || _state.value.starting) return
        if (attached && _state.value.active == 0) return
        serial++
        _state.update { it.copy(starting = true, stopping = false, directGeneration = directGeneration, message = null) }
        if (attached) { scope.launch { attach() }; return }
        try {
            if (serviceStart != null) serviceStart.invoke(this)
            else ContextCompat.startForegroundService(app, Intent(app, LocalMcpService::class.java))
        }
        catch (_: RuntimeException) { _state.update { it.copy(starting = false, directGeneration = false, message = "本机服务未能启动，请在应用内重试") } }
    }
    internal suspend fun attach() = mutex.withLock { attachLocked() }
    private suspend fun attachLocked() {
        ready.await()
        if (!_state.value.starting) return
        val session = serial
        attached = true
        try {
            val listener = withContext(Dispatchers.IO) {
                LocalMcpServer(PORT, access.token(), McpProtocol(this@LocalMcpManager), readImage = ::sharedImage) {
                    lastActivity = SystemClock.elapsedRealtime()
                }.also { it.start(5_000, true) }
            }
            if (session != serial || !_state.value.starting) { withContext(Dispatchers.IO) { listener.stop() }; return }
            server = listener
            lastActivity = SystemClock.elapsedRealtime()
            _state.update { it.copy(running = true, starting = false) }
        } catch (_: Exception) {
            attached = false
            _state.update { it.copy(starting = false, directGeneration = false, message = "本机服务启动失败，端口可能已被占用") }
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
    private fun operationFailed() { _state.update { it.copy(message = "本机操作未完成，请检查存储和任务状态；没有自动重试") } }
    private suspend fun stopListening() = mutex.withLock {
        serial++
        _state.update { it.copy(running = false, starting = false, stopping = attached, directGeneration = false, references = emptyMap(),
            viewable = emptySet(), comicId = null, lettering = false) }
        comic = null
        imageLinks.clear()
        withContext(Dispatchers.IO) { server?.stop() }; server = null
        _state.value.jobs.filter { it.state == McpImageJob.PENDING }.forEach { job ->
            save(job.copy(state = McpImageJob.CANCELLED, message = "连接已结束，未发送")); plans.remove(job.id)
        }
    }
    internal fun detached() {
        attached = false
        scope.launch { stopListening(); _state.update { it.copy(stopping = false) } }
    }
    internal fun expireIfIdle() {
        if (_state.value.active == 0 && SystemClock.elapsedRealtime() - lastActivity > 20 * 60_000L) stop()
    }
    suspend fun connectionToken(): String = withContext(Dispatchers.IO) { access.token() }
    fun resetConnection() { scope.launch { stopListening(); withContext(Dispatchers.IO) { access.reset() }; _state.update { it.copy(message = "连接令牌已重置，请重新配置客户端") } } }
    fun approve(id: String) { scope.launch { approveNow(id, false) } }
    fun reject(id: String) { scope.launch { cancel(id) } }

    override suspend fun call(name: String, arguments: JsonObject): JsonObject {
        ready.await()
        if (!_state.value.running) return McpProtocol.failure("本机服务已关闭，请先在 PocketNAI 开启")
        return try {
            val schema = McpProtocol.schema.firstOrNull { it.jsonObject.string("name") == name }
                ?.jsonObject?.get("inputSchema")?.jsonObject ?: throw McpToolFailure("未知工具")
            val allowed = schema.getValue("properties").jsonObject.keys
            if (arguments.keys.any { it !in allowed }) throw McpToolFailure("工具参数包含不支持的字段")
            if (schema.getValue("required").jsonArray.any { it.jsonPrimitive.content !in arguments })
                throw McpToolFailure("请补齐工具所需参数")
            when (name) {
                ComicTools.READ, ComicTools.LETTER, ReviewTools.REGION -> {
                    val shared = comic ?: throw McpToolFailure("请先在本机助手连接中共享一本漫画")
                    shared.call(name, arguments) { _state.value.running && comic === shared }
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
                    comic?.info()?.let { put("shared_comic", it) }
                    put("review", "inspect_image accepts job results and gallery refs with can_view. inpaint_image always requires confirmation. Only shared_comic is accessible, edits require can_letter.")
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
                    if (seconds > 0 && initial.state in setOf(McpImageJob.PENDING, McpImageJob.RUNNING)) {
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
            if (!Regex("[0-9a-f]{64}:([1-9]|1[0-2])").matches(id)) throw McpToolFailure("只接受已有 MCP 结果的 ref_id")
            read(id.substringBefore(':')).imageIds.getOrNull(id.substringAfter(':').toInt() - 1)
                ?: throw McpToolFailure("尚无该参考图")
        }
    }

    private fun List<String>.numbered() = if (size == 1) single() else
        mapIndexed { index, text -> "${index + 1}. $text" }.joinToString("\n")

    private suspend fun submit(args: JsonObject, session: Long): McpImageJob {
        val requestId = (args["request_id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?.takeIf { Regex("[A-Za-z0-9_-]{8,128}").matches(it) } ?: throw McpToolFailure("请提供唯一且可复用的 request_id")
        val id = McpJobStore.digest(requestId)
        val fingerprint = McpJobStore.digest(JsonObject(args.filterKeys { it != "request_id" }.toSortedMap()).toString())
        suspend fun previous(): McpImageJob? = withContext(Dispatchers.IO) { store.read(id) }?.also {
            if (it.fingerprint != fingerprint) throw McpToolFailure("request_id 已用于不同参数，未发送新请求")
        }
        mutex.withLock { previous()?.let { return it } }
        if (args.toString().contains(connectionToken())) throw McpToolFailure("生成参数不能包含连接令牌")
        val mask = args["region"]?.let { ComicTools.parse { Json.decodeFromJsonElement<Area>(it) } }
        val rows = if ("images" !in args) listOf(args) else {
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
            if (_state.value.pending + _state.value.active >= 4) throw McpToolFailure("待处理任务较多，请先完成或取消已有任务")
            val single = items.singleOrNull()
            val details = items.map { item ->
                listOf(item.description, item.prompt, item.negative.takeIf { it.isNotBlank() }?.let { "排除词：$it" },
                    item.characterDetails).filterNotNull().joinToString("\n")
            }
            McpImageJob(id, fingerprint, System.currentTimeMillis(), items.first().provider,
                single?.prompt ?: details.numbered(), single?.negative.orEmpty(),
                single?.description ?: "批量生成 · ${items.size} 张 · 逐张执行",
                items.map { it.quote }.numbered(), characterDetails = single?.characterDetails.orEmpty(),
                imageCount = items.size, region = mask).also { save(it); plans[id] = items }
        }
        if (mask == null && items.size == 1 && _state.value.directGeneration) scope.launch { approveNow(id, true) }
        return job
    }
    private suspend fun approveNow(id: String, automatic: Boolean) {
        ready.await()
        data class Approved(val items: List<McpImagePlan>, val quotes: List<String>, val session: Long)
        val work = mutex.withLock {
            val job = read(id)
            if (job.state != McpImageJob.PENDING || !_state.value.running || !attached) return
            if (automatic && (!_state.value.directGeneration || job.imageCount != 1 || job.region != null)) return
            if (_state.value.active > 0) { _state.update { it.copy(message = "请等待正在生成的任务完成") }; return }
            val plan = plans[id] ?: return
            try {
                if (plan.any { !_state.value.references.keys.containsAll(it.galleryRefs) })
                    throw McpToolFailure("参考图已撤回")
                val quotes = plan.map { backend.quote(it) }
                val quote = quotes.numbered()
                if (quote != job.quote && !automatic) { save(job.copy(quote = quote, message = "报价已变化，请核对后再次确认")); return }
                save(job.copy(state = McpImageJob.RUNNING, quote = quote, message = "正在生成；已发送后不会重试"))
                _state.update { it.copy(executing = true) }
                Approved(plan, quotes, serial)
            } catch (_: Exception) { save(job.copy(state = McpImageJob.FAILED, message = "参数、账号或费用校验未通过，未自动重试")); plans.remove(id); return }
        }
        val executionSerial = work.session
        var changedQuote: String? = null
        val protection = object : BackgroundTasks.Task {
            override suspend fun awaitReady() { ensureRunning() }
            override fun ensureRunning() { if (stoppingBatch == id || !attached || !_state.value.running || serial != executionSerial) throw McpToolFailure("连接已结束，未再发送请求") }
            override fun waitingForUser(waiting: Boolean) = Unit
            override fun close() = Unit
        }
        try {
            withContext(NonCancellable) {
                for ((index, item) in work.items.withIndex()) {
                    if (index > 0) delay(1000)
                    protection.ensureRunning()
                    backend.generate(item, protection, beforeSend = {
                        val latestQuote = backend.quote(item)
                        if (!_state.value.references.keys.containsAll(item.galleryRefs)) throw McpToolFailure("参考图已撤回")
                        if (!automatic && latestQuote != work.quotes[index]) {
                            changedQuote = latestQuote
                            throw McpToolFailure("报价已变化，未发送")
                        }
                        protection.ensureRunning()
                    }) { imageId -> mutex.withLock {
                        val latest = read(id)
                        check(latest.imageIds.size == index)
                        save(latest.copy(imageIds = latest.imageIds + imageId, message = "已保存 ${index + 1}/${work.items.size} 张"))
                    } }
                    check(read(id).imageIds.size == index + 1)
                }
                mutex.withLock {
                    val latest = read(id)
                    if (latest.imageIds.isEmpty()) throw McpToolFailure("没有最终图片")
                    save(latest.copy(state = McpImageJob.SUCCEEDED, message = "已保存到 PocketNAI 画廊，可取回图片"))
                }
            }
        } catch (_: Exception) {
            mutex.withLock {
                val latest = read(id)
                save(if (changedQuote != null && work.items.size == 1 && latest.imageIds.isEmpty() && serial == executionSerial) latest.copy(state = McpImageJob.PENDING, quote = changedQuote!!,
                    message = "发送前报价已变化，图片请求未发送；请重新核对确认")
                else if (stoppingBatch == id && latest.imageIds.isNotEmpty()) latest.copy(state = McpImageJob.CANCELLED, message = "已停止后续图片；已发送的请求请核对画廊与费用")
                else if (changedQuote != null) latest.copy(state = McpImageJob.FAILED, message = "报价变化，已停止后续请求，已保存图片可取回")
                else latest.copy(state = McpImageJob.UNCERTAIN, message = "任务未完成，请核对画廊与费用；没有重试"))
            }
        } finally {
            stoppingBatch = null
            _state.update { it.copy(executing = false) }
            mutex.withLock { if (read(id).state != McpImageJob.PENDING) plans.remove(id) }
            if (_state.value.running && _state.value.directGeneration) {
                _state.value.jobs.lastOrNull { it.state == McpImageJob.PENDING && it.imageCount == 1 && it.region == null }?.let { scope.launch { approveNow(it.id, true) } }
            }
        }
    }
    private suspend fun cancel(id: String): McpImageJob = mutex.withLock {
        val job = read(id)
        if (job.state == McpImageJob.RUNNING && job.imageCount > 1) {
            stoppingBatch = id
            return job.copy(message = "正在停止后续图片，已发送的请求继续保存").also { save(it) }
        }
        if (job.state == McpImageJob.RUNNING) throw McpToolFailure("请求可能已发送，不能取消；请等待并核对结果，不要重试")
        if (job.state != McpImageJob.PENDING) return job
        job.copy(state = McpImageJob.CANCELLED, message = "已取消，未发送").also { save(it); plans.remove(id) }
    }
    private fun jobId(args: JsonObject) = (args["job_id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        ?.takeIf { Regex("[0-9a-f]{64}").matches(it) } ?: throw McpToolFailure("任务编号无效")
    private suspend fun read(id: String) = withContext(Dispatchers.IO) { store.read(id) } ?: throw McpToolFailure("没有此任务；不会自动重新提交")
    private suspend fun save(job: McpImageJob) {
        withContext(Dispatchers.IO) { store.write(job) }
        _state.update {
            val all = (it.jobs.filterNot { old -> old.id == job.id } + job).sortedByDescending { row -> row.createdAt }
            val live = all.filter { row -> row.state in setOf(McpImageJob.PENDING, McpImageJob.RUNNING) }
            it.copy(jobs = (live + all.filterNot { row -> row in live }.take(40)).sortedByDescending { row -> row.createdAt })
        }
    }
    private fun McpImageJob.publicInfo() = buildJsonObject {
        put("job_id", id); put("state", state); put("provider", provider); put("parameters", description)
        put("image_count", imageCount); put("completed", imageIds.size)
        put("quote", quote); put("message", message); put("has_image", imageIds.isNotEmpty())
        put("results", buildJsonArray {
            imageIds.indices.forEach { index -> add(buildJsonObject {
                put("image_index", index + 1); put("ref_id", "$id:${index + 1}")
            }) }
        })
        put("next_action", when (state) {
            McpImageJob.PENDING -> "wait_for_user"
            McpImageJob.RUNNING -> "get_image_task"
            else -> if (imageIds.isNotEmpty()) "get_image_result" else "stop"
        })
        if (characterDetails.isNotBlank()) put("character_details", characterDetails)
    }
    companion object {
        const val PORT = 47761
        const val BASE_URL = "http://127.0.0.1:47761"
        const val URL = "$BASE_URL/mcp"
    }
}
