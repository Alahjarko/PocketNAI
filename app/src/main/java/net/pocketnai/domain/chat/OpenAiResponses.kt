package net.pocketnai.domain.chat

import kotlinx.serialization.json.*
import java.net.URI

/** Only opt in on the official host. Gateways often expose the same model IDs with Chat Completions only. */
internal object OpenAiResponses {
    private val models = Regex("""(gpt-6(?:\.2-sol|\.[23]-astra|\.1-terra|-luna))(?:-\d{4}-\d{2}-\d{2})?""")
    private const val OUTPUT = "_openai_turn_output"

    fun matches(config: LlmConfig): Boolean =
        models.matches(config.model.trim().lowercase()) &&
            ChatProtocol.dialect(config) == LlmDialect.OPENAI_COMPATIBLE &&
            runCatching { URI(config.baseUrl.trim()).host.equals("api.openai.com", ignoreCase = true) }.getOrDefault(false)

    fun requiresReasoning(config: LlmConfig): Boolean =
        matches(config) && config.model.lowercase().let { "-sol" in it || "-astra" in it }

    fun effort(config: LlmConfig): String? = when (val level = config.effectiveThinkingEffort) {
        ThinkingEffort.AUTO -> null
        ThinkingEffort.OFF -> "none"
        else -> level.name.lowercase()
    }

    // Encrypted reasoning and interleaved commentary are needed only for this tool loop.
    // ChatProtocol.assistant intentionally drops OUTPUT before persistence or provider changes.
    class Turn {
        private val outputs = mutableMapOf<String, JsonArray>()

        fun remember(id: String, reply: JsonObject) {
            val output = reply[OUTPUT] as? JsonArray ?: return
            // Native replay bypasses the persisted assistant wire. Never reinsert
            // echoed notes from commentary alongside an otherwise valid tool call.
            val text = reply.string("content").orEmpty()
            val visible = ComicEcho.visible(text)
            if (visible == text) {
                outputs[id] = output
                return
            }
            outputs[id] = buildJsonArray {
                var added = false
                for (item in output) {
                    if (item.jsonObject.string("type") != "message") add(item)
                    else if (!added && visible.isNotBlank()) {
                        add(buildJsonObject {
                            put("role", "assistant")
                            put("phase", "commentary")
                            put("content", visible)
                        })
                        added = true
                    }
                }
            }
        }

        fun project(entries: List<ChatEntry>): List<ChatEntry> {
            if (outputs.isEmpty()) return entries
            return entries.map { entry ->
                val output = outputs[entry.id]
                if (output == null || entry.calls.isEmpty()) entry
                else entry.copy(wire = JsonObject(entry.wire + (OUTPUT to output)))
            }
        }
    }

    fun request(config: LlmConfig, messages: List<JsonObject>, tools: JsonArray) = buildJsonObject {
        put("model", config.model.trim())
        put("stream", true)
        put("store", false)
        put("include", buildJsonArray { add("reasoning.encrypted_content") })
        if (config.maxTokens > 0) put("max_output_tokens",
            config.maxTokens.coerceIn(LlmConfig.MIN_CUSTOM_MAX_TOKENS, LlmConfig.MAX_CUSTOM_MAX_TOKENS))
        effort(config)?.let { put("reasoning", buildJsonObject { put("effort", it) }) }
        put("input", buildJsonArray {
            for (message in messages) {
                when (val role = message.string("role")) {
                    "tool" -> add(buildJsonObject {
                        put("type", "function_call_output")
                        put("call_id", message.required("tool_call_id"))
                        put("output", message.string("content").orEmpty())
                    })
                    "assistant" -> {
                        val replay = message[OUTPUT] as? JsonArray
                        if (replay != null) {
                            replay.forEach { add(it) }
                            continue
                        }
                        val calls = (message["tool_calls"] as? JsonArray).orEmpty()
                        val text = message.string("content").orEmpty()
                        if (text.isNotBlank() || calls.isEmpty()) add(buildJsonObject {
                            put("role", role)
                            put("content", text.ifBlank { "（上次回复已中断）" })
                            put("phase", if (calls.isEmpty()) "final_answer" else "commentary")
                        })
                        for (call in calls) add(buildJsonObject {
                            val fn = call.jsonObject.getValue("function").jsonObject
                            put("type", "function_call")
                            put("call_id", call.jsonObject.required("id"))
                            put("name", fn.required("name"))
                            put("arguments", fn.required("arguments"))
                        })
                    }
                    "user", "system", "developer" -> add(buildJsonObject {
                        put("role", role)
                        val parts = message["content"] as? JsonArray
                        if (parts == null) put("content", message.string("content").orEmpty())
                        else put("content", buildJsonArray {
                            for (part in parts) add(buildJsonObject {
                                when (part.jsonObject.string("type")) {
                                    "text" -> {
                                        put("type", "input_text")
                                        put("text", part.jsonObject.string("text").orEmpty())
                                    }
                                    "image_url" -> {
                                        put("type", "input_image")
                                        val image = part.jsonObject.getValue("image_url").jsonObject
                                        put("image_url", image.required("url"))
                                        image.string("detail")?.let { put("detail", it) }
                                    }
                                    else -> throw ChatFailure("消息附件格式不兼容")
                                }
                            })
                        })
                    })
                    else -> throw ChatFailure("对话消息格式不兼容")
                }
            }
        })
        if (tools.isNotEmpty()) put("tools", buildJsonArray {
            for (tool in tools) add(buildJsonObject {
                val fn = tool.jsonObject.getValue("function").jsonObject
                put("type", "function")
                put("name", fn.required("name"))
                fn["description"]?.let { put("description", it) }
                put("parameters", fn.getValue("parameters"))
                // Keep optional drawing parameters optional, as in Chat Completions.
                put("strict", false)
            })
        })
    }

    private fun JsonObject.required(field: String) =
        (this[field] as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.content
            ?: throw ChatFailure("消息或工具格式不完整，未执行工具")

    fun incomplete(response: JsonObject?): Nothing {
        if ((response?.get("incomplete_details") as? JsonObject)?.string("reason") == "max_output_tokens")
            throw ChatFailure("模型达到输出上限，回复未完成；可在模型配置中清空或调高最大输出 Tokens")
        throw ChatFailure("OpenAI 回复未完成，未执行工具")
    }

    fun completed(response: JsonObject): JsonObject {
        if (response.string("status") != "completed" || response["error"] is JsonObject) incomplete(response)
        val output = response["output"] as? JsonArray ?: throw ChatFailure("模型未返回回复")
        val text = mutableListOf<String>()
        val calls = mutableListOf<JsonObject>()
        val ids = mutableSetOf<String>()
        for (item in output) {
            val obj = item.jsonObject
            if (obj.string("status")?.let { it != "completed" } == true)
                throw ChatFailure("OpenAI 回复未完成，未执行工具")
            when (obj.string("type")) {
                "reasoning" -> Unit
                "message" -> for (part in obj.getValue("content").jsonArray) {
                    val segment = part.jsonObject
                    when (segment.string("type")) {
                        "output_text" -> segment.string("text")?.let(text::add)
                        "refusal" -> segment.string("refusal")?.let(text::add)
                    }
                }
                "function_call" -> {
                    val id = obj.required("call_id")
                    val args = obj.required("arguments")
                    if (args.length > 256 * 1024) throw ChatFailure("图片参数过长")
                    if (!ids.add(id) || runCatching { Json.parseToJsonElement(args) }.getOrNull() !is JsonObject)
                        throw ChatFailure("工具调用重复或参数不完整，未执行工具")
                    calls += buildJsonObject {
                        put("id", id)
                        put("type", "function")
                        put("function", buildJsonObject {
                            put("name", obj.required("name"))
                            put("arguments", args)
                        })
                    }
                }
                else -> throw ChatFailure("OpenAI 返回了不支持的输出类型，未执行工具")
            }
        }
        if (text.all { it.isBlank() } && calls.isEmpty()) throw ChatFailure("模型未返回回复")
        return buildJsonObject {
            put("role", "assistant")
            put("content", text.joinToString("\n\n"))
            if (calls.isNotEmpty()) {
                put("tool_calls", JsonArray(calls))
                put(OUTPUT, output)
            }
            ChatStreamAccumulator.extractUsageWire(response["usage"] as? JsonObject)?.let {
                put(ChatUsageSnapshot.TRANSIENT_WIRE_KEY, it)
            }
        }
    }
}

/** Arguments deltas are never executable. Only response.completed contains an authoritative batch. */
internal class ResponsesStream {
    private val text = StringBuilder()
    private var result: JsonObject? = null

    fun append(event: JsonObject): Boolean {
        when (event.string("type")) {
            "response.output_text.delta", "response.refusal.delta" -> {
                event.string("delta")?.let(text::append)
                if (text.length > 4 * 1024 * 1024) throw ChatFailure("回复过长，已停止读取")
            }
            "response.completed" -> {
                result = OpenAiResponses.completed(event.getValue("response").jsonObject)
                return true
            }
            "response.incomplete" -> OpenAiResponses.incomplete(event["response"] as? JsonObject)
            "response.failed", "error" -> throw ChatFailure("OpenAI 中断了回复，未执行工具")
        }
        return false
    }

    fun draft() = wireMessage("assistant", result?.string("content") ?: text.toString())
    fun complete() = result ?: throw ChatFailure("流式连接中断，未自动重试或执行工具")
}
