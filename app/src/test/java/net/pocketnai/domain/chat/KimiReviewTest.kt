package net.pocketnai.domain.chat

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import net.pocketnai.data.chat.OpenAiCompatibleChatClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Test

class KimiReviewTest {
    private val config = LlmConfig(baseUrl = "https://api.moonshot.cn/v1", model = "k3.2-flash",
        thinkingEffort = ThinkingEffort.HIGH)
    private val proof = ChatProtocol.withImages(wireMessage("user", "两页校样"),
        listOf("data:image/jpeg;base64,YQ==", "data:image/jpeg;base64,Yg=="))
    private val tools = JsonArray(listOf(ComicTools.read))
    private fun call(id: String, name: String) = buildJsonObject {
        put("id", id); put("type", "function")
        put("function", buildJsonObject { put("name", name); put("arguments", "{}") })
    }
    private val history = listOf(
        wireMessage("user", "前一轮"),
        buildJsonObject {
            put("role","assistant"); put("content", JsonNull)
            put("tool_calls", buildJsonArray { add(call("a", "load_skill")) })
        },
        wireMessage("tool", "ok", "a"),
        buildJsonObject { put("role","assistant"); put("content","收到"); put("reasoning_content","previous") },
        wireMessage("user", "检查两页"),
        buildJsonObject {
            put("role","assistant"); put("content", JsonNull); put("reasoning_content","current")
            put("tool_calls", buildJsonArray { add(call("a", ComicTools.READ)); add(call("b", ComicTools.READ)) })
        },
        wireMessage("tool", """{"page":1}""", "a"),
        wireMessage("tool", """{"page":2}""", "b"), proof,
    )

    @Test fun dottedIdUsesK3WithAutoDetectionAndExplicitOverrides() {
        for (name in listOf("k3.2-flash", "K3.1-Pro", "moonshotai/kimi-k3.2-flash", "k3", "k3-preview")) {
            val cfg = config.copy(model = name, baseUrl = "https://gateway.invalid/v1")
            assertThat(ChatProtocol.dialect(cfg)).isEqualTo(LlmDialect.KIMI)
            assertThat(cfg.effectiveContextTokens).isEqualTo(1_000_000)
            assertThat(KnownModelCatalog.supportedEfforts(cfg)).contains(ThinkingEffort.MAX)
            val req = ChatProtocol.request(cfg, history, tools)
            assertThat(req.string("model")).isEqualTo(name)
            assertThat(req.string("reasoning_effort")).isEqualTo("high")
            assertThat(req).doesNotContainKey("thinking")
            assertThat(ChatProtocol.dialect(cfg.copy(dialect = LlmDialect.OPENAI_COMPATIBLE)))
                .isEqualTo(LlmDialect.OPENAI_COMPATIBLE)
        }
        for (name in listOf("k30", "k3.x", "mk3.2-flash")) assertThat(KnownModelCatalog.isKimiK3Model(name)).isFalse()
    }

    @Test fun moonshotShortIdDoesNotReceiveK2Thinking() {
        val req = ChatProtocol.request(config, history, tools)
        assertThat(req).doesNotContainKey("thinking")
        assertThat(req.string("reasoning_effort")).isEqualTo("high")
    }

    @Test fun twoPageContinuationKeepsReasoningAndPairsReusedIdsLocally() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setHeader("Content-Type","application/json")
                .setBody("""{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"完成"}}]}"""))
            val client = OpenAiCompatibleChatClient(endpoint = { _, path -> server.url("/$path").toString() })
            client.complete(config, "fake-key", history, tools)
            val sent = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
            val messages = sent.getValue("messages").jsonArray.map { it.jsonObject }
            assertThat(messages[3].string("reasoning_content")).isEqualTo("previous")
            assertThat(messages[5].string("reasoning_content")).isEqualTo("current")
            assertThat(messages[2].string("name")).isEqualTo("load_skill")
            assertThat(messages[6].string("name")).isEqualTo(ComicTools.READ)
            assertThat(messages[7].string("name")).isEqualTo(ComicTools.READ)
            assertThat(messages.takeLast(3).map { it.string("role") }).containsExactly("tool", "tool", "user").inOrder()
            assertThat(messages.last()).isEqualTo(proof)
            assertThat(history[2]).doesNotContainKey("name")
        }
    }

    @Test fun streamedParallelCallsKeepTheirReasoningAfterProofIsAppended() = runBlocking {
        MockWebServer().use { server ->
            val cfg = config.copy(baseUrl = "https://gateway.invalid/v1")
            val client = OpenAiCompatibleChatClient(endpoint = { _, path -> server.url("/$path").toString() })
            val chunk = buildJsonObject {
                put("tool_calls", buildJsonArray {
                    for ((i, id) in listOf("r1", "r2").withIndex())
                        add(JsonObject(call(id, ComicTools.READ) + ("index" to JsonPrimitive(i))))
                })
            }
            server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                """data: {"choices":[{"delta":{"reasoning_content":"part1 "}}]}

data: {"choices":[{"delta":{"reasoning_content":"part2"}}]}

data: {"choices":[{"delta":$chunk,"finish_reason":"tool_calls"}]}

data: [DONE]

"""))
            val user = wireMessage("user", "复核")
            val reply = client.complete(cfg, "fake-key", listOf(user), tools)
            val follow = listOf(user, ChatProtocol.assistant(reply), wireMessage("tool", "1", "r1"),
                wireMessage("tool", "2", "r2"), proof)
            for (dialect in listOf(LlmDialect.AUTO, LlmDialect.KIMI, LlmDialect.OPENAI_COMPATIBLE)) {
                val sent = ChatProtocol.outboundMessages(cfg.copy(dialect = dialect), follow)
                assertThat(sent[1].jsonObject.string("reasoning_content")).isEqualTo("part1 part2")
                assertThat(sent[2].jsonObject.string("tool_call_id")).isEqualTo("r1")
                assertThat(sent[3].jsonObject.string("tool_call_id")).isEqualTo("r2")
                assertThat(sent.last()).isEqualTo(proof)
            }
        }
    }

    @Test fun proofDoesNotMakeEveryBadRequestAnImageFailure() = runBlocking {
        MockWebServer().use { server ->
            val client = OpenAiCompatibleChatClient(endpoint = { _, path -> server.url("/$path").toString() })
            suspend fun reject(reason: String): String {
                server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"message":"$reason private-text"}}"""))
                val count = server.requestCount
                val error = runCatching { client.complete(config, "fake-key", history, tools) }.exceptionOrNull() as ChatFailure
                assertThat(server.requestCount).isEqualTo(count + 1)
                assertThat(error.userMessage).doesNotContain("private-text")
                return error.userMessage
            }
            assertThat(reject("invalid request")).contains("HTTP 400")
            assertThat(reject("invalid request")).doesNotContain("识图")
            assertThat(reject("invalid tool_call_id")).contains("工具")
            assertThat(reject("invalid image_url")).contains("图片")
            assertThat(reject("missing reasoning_content")).contains("推理")
            assertThat(reject("thinking.type is unsupported")).contains("思考")
        }
    }
}
