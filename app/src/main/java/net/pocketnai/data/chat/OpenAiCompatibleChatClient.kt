package net.pocketnai.data.chat

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import net.pocketnai.domain.chat.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

class OpenAiCompatibleChatClient(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS).readTimeout(300, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.MINUTES).retryOnConnectionFailure(false)
        .followRedirects(false).followSslRedirects(false).build(),
    private val endpoint: (String, String) -> String = ChatProtocol::endpoint,
    private val geminiModelsEndpoint: (String) -> String = GeminiProtocol::modelsEndpoint,
    private val geminiStreamEndpoint: (String, String) -> String = GeminiProtocol::streamEndpoint,
) : ChatClient {
    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun discoveredModels(config: LlmConfig, apiKey: String): List<DiscoveredModel> = withContext(Dispatchers.IO) {
        if (ChatProtocol.dialect(config) == LlmDialect.GEMINI) {
            val request = Request.Builder().url(geminiModelsEndpoint(config.baseUrl))
                .header("User-Agent", "PocketNAI/Android")
                .header("x-goog-api-key", apiKey).get().build()
            return@withContext execute(request) { response ->
                val body = response.body ?: throw ChatFailure("模型列表为空")
                val bytes = readBounded(body)
                val root = json.parseToJsonElement(bytes.toString(Charsets.UTF_8)) as? JsonObject
                    ?: throw ChatFailure("模型列表格式不兼容")
                GeminiProtocol.parseDiscoveredModels(root, apiKey)
            }
        }
        val request = Request.Builder().url(endpoint(config.baseUrl, "models"))
            .header("User-Agent", "PocketNAI/Android")
            .header("Authorization", "Bearer $apiKey").get().build()
        execute(request) { response ->
            val body = response.body ?: throw ChatFailure("模型列表为空")
            val bytes = readBounded(body)
            val root = json.parseToJsonElement(bytes.toString(Charsets.UTF_8)) as? JsonObject
                ?: throw ChatFailure("模型列表格式不兼容")
            (root["data"] as? JsonArray).orEmpty().mapNotNull { item ->
                val obj = item as? JsonObject ?: return@mapNotNull null
                val id = obj.string("id")?.takeIf(String::isNotBlank) ?: return@mapNotNull null
                DiscoveredModel(id, KnownModelCatalog.extractReportedContextTokens(obj))
            }.filterNot { apiKey in it.id }.distinctBy { it.id }.sortedBy { it.id }.take(500)
        }
    }

    override suspend fun models(config: LlmConfig, apiKey: String): List<String> =
        discoveredModels(config, apiKey).map { it.id }

    override suspend fun complete(
        config: LlmConfig, apiKey: String, messages: List<JsonObject>, tools: JsonArray,
        onPartial: (JsonObject) -> Unit,
    ): JsonObject = withContext(Dispatchers.IO) {
        fun messageHasImage(msg: JsonObject): Boolean =
            (msg["content"] as? JsonArray)?.any { part -> (part as? JsonObject)?.string("type") == "image_url" } == true
        val hasImages = messages.any(::messageHasImage)
        val latestUserHasImages = messages.lastOrNull { it.string("role") == "user" }?.let(::messageHasImage) == true
        if (ChatProtocol.dialect(config) == LlmDialect.GEMINI) {
            return@withContext completeGemini(config, apiKey, messages, tools, hasImages, latestUserHasImages, onPartial)
        }
        val native = OpenAiResponses.matches(config)
        val resource = if (native) "responses" else "chat/completions"
        val payload = if (native) OpenAiResponses.request(config, messages, tools)
            else ChatProtocol.request(config, messages, tools)
        val request = Request.Builder().url(endpoint(config.baseUrl, resource))
            .header("User-Agent", "PocketNAI/Android")
            .header("Authorization", "Bearer $apiKey")
            .header("Accept", "text/event-stream")
            .post(payload.toString().toRequestBody("application/json".toMediaType())).build()
        execute(request, hasImages = hasImages, latestUserHasImages = latestUserHasImages) { response ->
            val body = response.body ?: throw ChatFailure("供应商返回空响应")
            if (response.header("Content-Type").orEmpty().contains("application/json")) {
                val bytes = readBounded(body)
                val root = json.parseToJsonElement(bytes.toString(Charsets.UTF_8)) as? JsonObject ?: throw ChatFailure("回复格式不兼容")
                if (native) return@execute OpenAiResponses.completed(root).withoutSecret(apiKey)
                val choice = (root["choices"] as? JsonArray)?.firstOrNull() as? JsonObject ?: throw ChatFailure("模型未返回回复")
                if (choice.string("finish_reason") !in setOf("stop", "tool_calls")) throw ChatFailure("模型回复未完成，未执行工具")
                val baseAssistant = ChatProtocol.assistant(choice["message"] as? JsonObject ?: throw ChatFailure("回复格式不兼容"))
                val usageObj = ChatStreamAccumulator.extractUsageWire((root["usage"] as? JsonObject) ?: (choice["usage"] as? JsonObject))
                val withUsage = if (usageObj != null) JsonObject(baseAssistant + (ChatUsageSnapshot.TRANSIENT_WIRE_KEY to usageObj)) else baseAssistant
                withUsage.withoutSecret(apiKey)
            } else {
                val chat = if (native) null else ChatStreamAccumulator()
                val responses = if (native) ResponsesStream() else null
                fun draft() = (responses?.draft() ?: checkNotNull(chat).message()).withoutSecret(apiKey)
                val source = body.source()
                val event = StringBuilder()
                var done = false
                var lastEmission = 0L
                fun consume() {
                    val data = event.toString().trim()
                    event.clear()
                    if (data.isBlank()) return
                    if (data == "[DONE]") { done = true; return }
                    val chunk = json.parseToJsonElement(data) as? JsonObject ?: throw ChatFailure("流式回复格式不兼容")
                    if (chunk["error"] is JsonObject) throw ChatFailure("供应商中断了回复")
                    if (responses != null) {
                        done = responses.append(chunk)
                    } else checkNotNull(chat).append(chunk)
                    val now = System.nanoTime()
                    if (now - lastEmission >= 120_000_000L) {
                        onPartial(draft())
                        lastEmission = now
                    }
                }
                try {
                    var totalBytes = 0L
                    while (!done && !source.exhausted()) {
                        currentCoroutineContext().ensureActive()
                        val line = source.readUtf8LineStrict(if (native) MAX_RESPONSE_BYTES else MAX_SSE_LINE_BYTES)
                        totalBytes += line.toByteArray(Charsets.UTF_8).size
                        if (totalBytes > MAX_STREAM_BYTES) throw ChatFailure("模型回复过长")
                        if (line.isEmpty()) consume()
                        else if (line.startsWith("data:")) {
                            if (event.isNotEmpty()) event.append('\n')
                            event.append(line.removePrefix("data:").trimStart())
                        }
                    }
                    if (event.isNotEmpty()) consume()
                    if (!done) throw ChatFailure("流式连接中断，未自动重试或执行工具")
                    (responses?.complete() ?: checkNotNull(chat).complete()).withoutSecret(apiKey)
                } finally {
                    // Throttling must not discard the last received chunk on stop/EOF/error.
                    // This remains a display draft: complete() still guards all executable calls.
                    onPartial(draft())
                }
            }
        }
    }

    private suspend fun completeGemini(
        config: LlmConfig,
        apiKey: String,
        messages: List<JsonObject>,
        tools: JsonArray,
        hasImages: Boolean,
        latestUserHasImages: Boolean,
        onPartial: (JsonObject) -> Unit,
    ): JsonObject {
        val request = Request.Builder().url(geminiStreamEndpoint(config.baseUrl, config.model))
            .header("User-Agent", "PocketNAI/Android")
            .header("x-goog-api-key", apiKey)
            .header("Accept", "text/event-stream")
            .post(GeminiProtocol.request(config, messages, tools).toString().toRequestBody("application/json".toMediaType()))
            .build()
        return execute(request, hasImages = hasImages, latestUserHasImages = latestUserHasImages) { response ->
            val body = response.body ?: throw ChatFailure("供应商返回空响应")
            val contentType = response.header("Content-Type").orEmpty()
            if (contentType.contains("application/json")) {
                val bytes = readBounded(body)
                val parsed = json.parseToJsonElement(bytes.toString(Charsets.UTF_8))
                val accumulator = GeminiStreamAccumulator()
                when (parsed) {
                    is JsonObject -> {
                        if (parsed["error"] != null) throw ChatFailure("供应商中断了回复")
                        accumulator.append(parsed)
                    }
                    is JsonArray -> parsed.forEach { el ->
                        val chunk = el as? JsonObject ?: return@forEach
                        if (chunk["error"] != null) throw ChatFailure("供应商中断了回复")
                        accumulator.append(chunk)
                    }
                    else -> throw ChatFailure("回复格式不兼容")
                }
                accumulator.complete().withoutSecret(apiKey)
            } else {
                val accumulator = GeminiStreamAccumulator()
                val source = body.source()
                val event = StringBuilder()
                var lastEmission = 0L
                fun consume() {
                    val data = event.toString().trim()
                    event.clear()
                    if (data.isBlank() || data == "[DONE]") return
                    val chunk = json.parseToJsonElement(data) as? JsonObject ?: throw ChatFailure("流式回复格式不兼容")
                    if (chunk["error"] != null) throw ChatFailure("供应商中断了回复")
                    accumulator.append(chunk)
                    val now = System.nanoTime()
                    if (now - lastEmission >= 120_000_000L) {
                        onPartial(accumulator.message().withoutSecret(apiKey))
                        lastEmission = now
                    }
                }
                try {
                    var totalBytes = 0L
                    while (!source.exhausted()) {
                        currentCoroutineContext().ensureActive()
                        val line = source.readUtf8LineStrict(MAX_SSE_LINE_BYTES)
                        totalBytes += line.toByteArray(Charsets.UTF_8).size
                        if (totalBytes > MAX_STREAM_BYTES) throw ChatFailure("模型回复过长")
                        if (line.isEmpty()) consume()
                        else if (line.startsWith("data:")) {
                            if (event.isNotEmpty()) event.append('\n')
                            event.append(line.removePrefix("data:").trimStart())
                        }
                    }
                    if (event.isNotEmpty()) consume()
                    accumulator.complete().withoutSecret(apiKey)
                } finally {
                    onPartial(accumulator.message().withoutSecret(apiKey))
                }
            }
        }
    }

    private fun readBounded(body: okhttp3.ResponseBody): ByteArray {
        val buffer = okio.Buffer()
        val source = body.source()
        while (source.read(buffer, 8192) != -1L) {
            if (buffer.size > MAX_RESPONSE_BYTES) throw ChatFailure("供应商响应过长")
        }
        return buffer.readByteArray()
    }

    private suspend fun <T> execute(
        request: Request,
        hasImages: Boolean = false,
        latestUserHasImages: Boolean = hasImages,
        read: suspend (okhttp3.Response) -> T,
    ): T = coroutineScope {
        val call = client.newCall(request)
        val cancellation = launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { call.cancel() }
        }
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    val errorHint = if (response.code == 400 || response.code == 413) {
                        runCatching {
                            val snippet = okio.Buffer()
                            response.body?.source()?.read(snippet, 16 * 1024)
                            snippet.readUtf8().lowercase()
                        }.getOrDefault("")
                    } else ""
                    val contextExceeded = response.code == 413 || CONTEXT_LIMIT_MARKERS.any { it in errorHint }
                    val maxTokensRejected = response.code == 400 && MAX_TOKENS_MARKERS.any { it in errorHint }
                    val signatureOrReasoningHistoryRejected = response.code == 400 && HISTORY_SIGNATURE_MARKERS.any { it in errorHint }
                    val toolsRejected = response.code == 400 &&
                        ("tool" in errorHint || "function call" in errorHint) &&
                        ("responses" in errorHint || "reasoning_effort" in errorHint || "chat completions" in errorHint)
                    val thinkingLevelRejected = response.code == 400 && THINKING_PARAM_MARKERS.any { it in errorHint }
                    val imageRejected = response.code == 400 && hasImages &&
                        (latestUserHasImages || IMAGE_REJECT_MARKERS.any { it in errorHint })
                    throw ChatFailure(when {
                        response.code in setOf(401, 403) -> "API Key 无效或没有模型访问权限"
                        response.code == 429 -> "供应商额度不足或请求限流，请稍后再试"
                        contextExceeded -> "已超出该模型的服务端上下文上限，可从近期消息创建分支或新建对话"
                        maxTokensRejected -> "供应商拒绝当前最大输出 Tokens 设置，建议在模型配置中留空跟随默认上限"
                        signatureOrReasoningHistoryRejected -> "供应商校验历史思考签名或推理字段未通过，可重试或从近期消息创建分支"
                        toolsRejected -> "当前接口不支持此模型的工具调用，请核对供应商地址与 Responses API 支持"
                        thinkingLevelRejected -> "当前模型不支持所选思考强度档位，请在底部思考面板切换为自动或其他档位"
                        imageRejected -> "供应商拒绝图片或参数，请核对模型是否支持识图及思考协议"
                        response.code == 400 -> "供应商拒绝参数，请核对模型和思考协议"
                        response.code in 300..399 -> "API 地址发生重定向，请填写供应商最终 Base URL"
                        else -> "LLM 服务请求失败（HTTP ${response.code}）"
                    })
                }
                read(response)
            }
        } catch (e: CancellationException) { throw e }
        catch (e: ChatFailure) { throw e }
        catch (_: IOException) { currentCoroutineContext().ensureActive(); throw ChatFailure("LLM 连接失败或超时，未自动重试") }
        catch (_: Exception) { throw ChatFailure("LLM 响应格式不兼容") }
        finally { cancellation.cancel() }
    }

    private companion object {
        const val MAX_SSE_LINE_BYTES = 2L * 1024 * 1024
        const val MAX_RESPONSE_BYTES = 16L * 1024 * 1024
        const val MAX_STREAM_BYTES = 64L * 1024 * 1024
        val CONTEXT_LIMIT_MARKERS = listOf(
            "context_length_exceeded",
            "maximum context length",
            "context window",
            "prompt is too long",
            "token count exceeds",
            "input token count",
            "exceeds the maximum number of tokens",
            "too many tokens",
        )
        val MAX_TOKENS_MARKERS = listOf(
            "max_tokens",
            "max_completion_tokens",
            "max_output_tokens",
            "maxoutputtokens",
        )
        val HISTORY_SIGNATURE_MARKERS = listOf(
            "thought_signature",
            "thoughtsignature",
            "reasoning_content",
        )
        val THINKING_PARAM_MARKERS = listOf(
            "thinking_level",
            "thinkinglevel",
            "thinking_budget",
            "thinkingbudget",
            "reasoning_effort",
            "reasoning.effort",
        )
        val IMAGE_REJECT_MARKERS = listOf(
            "image_url",
            "inline_data",
            "inlinedata",
            "multimodal",
            "vision",
            "unsupported image",
        )
    }
}
