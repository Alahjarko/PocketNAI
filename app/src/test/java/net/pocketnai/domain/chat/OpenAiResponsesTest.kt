package net.pocketnai.domain.chat

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import net.pocketnai.data.chat.OpenAiCompatibleChatClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Test

class OpenAiResponsesTest {
    private val config = LlmConfig(model = "gpt-6.2-sol")
    private val token = "fake-openai-key"
    private val hello = wireMessage("user", "你好")
    private val message = """{"type":"message","role":"assistant","phase":"final_answer","content":[{"type":"output_text","text":"你好呀"}]}"""
    private val call = """{"type":"function_call","id":"fc_1","name":"get_capabilities","arguments":"{}","call_id":"call_1","status":"completed"}"""
    private val answer = """{"status":"completed","output":[$message],"usage":{"input_tokens":99,"output_tokens":20,"output_tokens_details":{"reasoning_tokens":12}}}"""

    private fun client(server: MockWebServer) = OpenAiCompatibleChatClient(
        endpoint = { _, resource -> server.url("/v1/$resource").toString() }
    )

    private fun stream(vararg events: String) = MockResponse().setHeader("Content-Type", "text/event-stream")
        .setBody(events.joinToString("") { "data: $it\n\n" })

    @Test fun officialEffortsUseResponsesWithDrawingToolsEvenForHello() = runBlocking {
        MockWebServer().use { server ->
            val api = client(server)
            assertThat(KnownModelCatalog.supportedEfforts(config)).doesNotContain(ThinkingEffort.OFF)
            assertThat(config.copy(thinking = false).effectiveThinkingEffort).isEqualTo(ThinkingEffort.LOW)
            val levels = mapOf(ThinkingEffort.AUTO to null, ThinkingEffort.OFF to "low",
                ThinkingEffort.LOW to "low", ThinkingEffort.MEDIUM to "medium",
                ThinkingEffort.HIGH to "high", ThinkingEffort.MAX to "max")
            for ((level, expected) in levels) {
                val cfg = config.copy(thinkingEffort = level, maxTokens = 8192)
                server.enqueue(stream("""{"type":"response.output_text.delta","delta":"你好"}""",
                    """{"type":"response.completed","response":$answer}"""))
                val partials = mutableListOf<String>()
                val reply = api.complete(cfg, token, listOf(hello), ImageChatTools.schema) {
                    partials.add(it.string("content").orEmpty())
                }
                assertThat(partials).contains("你好")
                assertThat(reply.string("content")).isEqualTo("你好呀")
                assertThat(ChatUsageSnapshot.fromReply(reply)).isEqualTo(ChatUsageSnapshot(99, 20, 12))
                val request = server.takeRequest()
                assertThat(request.path).isEqualTo("/v1/responses")
                assertThat(request.getHeader("Authorization")).isEqualTo("Bearer $token")
                val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
                assertThat(body.keys).containsNoneOf("messages", "max_tokens", "reasoning_effort", "stream_options")
                assertThat(body.string("max_output_tokens")).isEqualTo("8192")
                assertThat(body.string("store")).isEqualTo("false")
                assertThat(body["reasoning"]?.jsonObject?.string("effort")).isEqualTo(expected)
                assertThat(body.getValue("input").jsonArray.single()).isEqualTo(hello)
                val tool = body.getValue("tools").jsonArray.first().jsonObject
                assertThat(tool.keys).containsAtLeast("type", "name", "parameters")
                assertThat(tool.string("strict")).isEqualTo("false")
                assertThat(tool).doesNotContainKey("function")
            }
        }
    }

    @Test fun visionAndParallelToolRoundTripWithoutSavingEncryptedReasoning() = runBlocking {
        MockWebServer().use { server ->
            val api = client(server)
            val url = "data:image/jpeg;base64,dGVzdA=="
            val image = ChatProtocol.withImages(hello, listOf(url))
            val reasoning = """{"type":"reasoning","id":"rs_1","summary":[],"encrypted_content":"opaque"}"""
            val output = """[$reasoning,${message.replace("final_answer", "commentary")},$call,${call.replace("_1","_2")}]"""
            server.enqueue(stream("""{"type":"response.function_call_arguments.delta","delta":"{"}""",
                """{"type":"response.completed","response":{"status":"completed","output":$output}}"""))
            val reply = api.complete(config, token, listOf(image), ImageChatTools.schema) {
                assertThat(it).doesNotContainKey("tool_calls")
            }
            val first = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
            val parts = first.getValue("input").jsonArray.single().jsonObject.getValue("content").jsonArray
            assertThat(parts.first().jsonObject.string("type")).isEqualTo("input_text")
            assertThat(parts.last().jsonObject.string("image_url")).isEqualTo(url)
            assertThat(parts.last().jsonObject.string("type")).isEqualTo("input_image")
            val entry = ChatEntry("a1", ChatProtocol.assistant(reply))
            assertThat(entry.calls.map { it.id }).containsExactly("call_1", "call_2").inOrder()
            assertThat(entry.wire.toString()).doesNotContain("opaque")
            val turn = OpenAiResponses.Turn()
            turn.remember(entry.id, reply)
            val history = listOf(ChatEntry("u1", image), entry) + entry.calls.map {
                ChatEntry(it.id, wireMessage("tool", "success", it.id))
            }
            server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody(answer))
            val result = api.complete(config, token, turn.project(history).map { it.wire }, ImageChatTools.schema)
            assertThat(result.string("content")).isEqualTo("你好呀")
            val next = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject.getValue("input").jsonArray
            assertThat(next.subList(1, 5)).isEqualTo(Json.parseToJsonElement(output).jsonArray)
            assertThat(next.takeLast(2).map { it.jsonObject.string("call_id") }).containsExactly("call_1", "call_2")
            assertThat(next.last().jsonObject.string("type")).isEqualTo("function_call_output")
            val later = OpenAiResponses.request(config, history.map { it.wire } + hello, ImageChatTools.schema)
            assertThat(later.toString()).doesNotContain("opaque")
            assertThat(later.getValue("input").jsonArray[2].jsonObject.string("type")).isEqualTo("function_call")
            assertThat(later).doesNotContainKey("max_output_tokens")
        }
    }

    @Test fun failuresNeverExecutePartialToolsOrRetry() = runBlocking {
        MockWebServer().use { server ->
            val api = client(server)
            val delta = """{"type":"response.output_item.done","item":$call}"""
            val cases = listOf(
                stream(delta),
                stream(delta, "[DONE]"),
                stream(delta, """{"type":"response.failed"}"""),
                stream(delta, """{"type":"response.incomplete","response":{"incomplete_details":{"reason":"max_output_tokens"}}}"""),
                stream("""{"type":"response.completed","response":{"status":"completed","output":[$call,$call]}}"""),
                stream("""{"type":"response.completed","response":{"status":"completed","output":[${call.replace("{}", "{")}]}}""")
            )
            for (response in cases) {
                server.enqueue(response)
                val failure = runCatching {
                    api.complete(config, token, listOf(hello), ImageChatTools.schema) {
                        assertThat(it).doesNotContainKey("tool_calls")
                    }
                }.exceptionOrNull()
                assertThat(failure).isInstanceOf(ChatFailure::class.java)
            }
            assertThat(server.requestCount).isEqualTo(cases.size)
        }
    }

    @Test fun gatewaysAndOlderModelsKeepChatCompletionsAndToolErrorsAreDistinct() = runBlocking {
        MockWebServer().use { server ->
            val api = client(server)
            for (cfg in listOf(config.copy(baseUrl = "https://api.openai.com.example.org/v1"),
                config.copy(model = "gpt-5.4"))) {
                server.enqueue(MockResponse().setResponseCode(400)
                    .setBody("""{"error":{"message":"Use Responses for tools with reasoning_effort, $token"}}"""))
                val error = runCatching { api.complete(cfg, token, listOf(hello), ImageChatTools.schema) }
                    .exceptionOrNull() as ChatFailure
                assertThat(error.userMessage).contains("工具调用")
                assertThat(error.userMessage).doesNotContain(token)
                val request = server.takeRequest()
                assertThat(request.path).isEqualTo("/v1/chat/completions")
                assertThat(Json.parseToJsonElement(request.body.readUtf8()).jsonObject.string("reasoning_effort")).isEqualTo("high")
            }
        }
    }

    @Test fun drawingAndComicFunctionsKeepTheirOptionalArguments() {
        val tools = buildJsonArray {
            ImageChatTools.schemaFor(false).forEach { add(it) }
            add(ChatSkillTool.schema)
            add(ChatSkillTool.proposeSchema)
            add(ArtistLabTools.list)
            add(ArtistLabTools.propose)
            add(ChatSearchTool.schema)
            add(ComicTools.generate(ComicMode.Page))
            add(ComicTools.resume)
            add(ComicProjectTools.list)
            add(ComicTools.assemble)
            add(ComicProjectTools.mutate)
            add(ComicTools.read)
            add(ComicTools.letter)
            add(ReviewTools.image)
            add(ReviewTools.inpaint)
        }
        val converted = OpenAiResponses.request(config, listOf(hello), tools).getValue("tools").jsonArray
        assertThat(converted).hasSize(tools.size)
        for ((index, item) in converted.withIndex()) {
            val original = tools[index].jsonObject.getValue("function").jsonObject
            val function = item.jsonObject
            assertThat(function.string("name")).isEqualTo(original.string("name"))
            assertThat(function["parameters"]).isEqualTo(original["parameters"])
            assertThat(function.string("strict")).isEqualTo("false")
        }
    }

    @Test fun modelSpecificLevelsAndSnapshots() {
        for (model in listOf("gpt-6.2-sol-2026-11-01", "gpt-6.2-astra", "gpt-6.3-astra")) {
            val cfg = config.copy(model = model, thinkingEffort = ThinkingEffort.OFF)
            assertThat(OpenAiResponses.effort(cfg)).isEqualTo("low")
        }
        for (model in listOf("gpt-6-luna", "gpt-6.1-terra")) {
            val cfg = config.copy(model = model, thinkingEffort = ThinkingEffort.OFF)
            assertThat(OpenAiResponses.matches(cfg)).isTrue()
            assertThat(OpenAiResponses.effort(cfg)).isEqualTo("none")
        }
        assertThat(OpenAiResponses.matches(config.copy(dialect = LlmDialect.GEMINI))).isFalse()
        assertThat(OpenAiResponses.matches(config.copy(baseUrl = "https://openrouter.ai/api/v1"))).isFalse()
    }
}
