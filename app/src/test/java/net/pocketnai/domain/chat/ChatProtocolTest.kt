package net.pocketnai.domain.chat

import com.google.common.truth.Truth.assertThat
import kotlinx.serialization.json.*
import net.pocketnai.domain.model.*
import org.junit.Test

class ChatProtocolTest {
    @Test fun `误回显的认证值在正文思考和嵌套参数中全部移除`() {
        val placeholder = "test-auth-placeholder"
        val wire = buildJsonObject { put("content", placeholder); put("reasoning_content", "prefix $placeholder")
            put("tool_calls", buildJsonArray { add(buildJsonObject { put("arguments", "{\"prompt\":\"$placeholder\"}"); put("n", 42) }) }) }
        val cleaned = wire.withoutSecret(placeholder)
        assertThat(cleaned.toString()).doesNotContain(placeholder)
        assertThat((cleaned["tool_calls"] as JsonArray).first().jsonObject["n"]!!.jsonPrimitive.int).isEqualTo(42)
        assertThat(wire.toString()).contains(placeholder)
    }

    @Test fun `SFW模式敏感词识别与遮罩状态判定`() {
        checkOptionalSfwMode()
    }

    @Test fun `DeepSeek与Moonshot思考默认启用且图片工具不预设内容立场`() {
        val proposal = PromptEdit.parse(ToolCall("edit", "propose_prompt_edit", """{"title":"柔和光线","prompt":"soft evening light"}"""),
            PromptEdit(beforePrompt = "morning light", beforeNegative = "lowres"))
        assertThat(proposal.prompt).isEqualTo("soft evening light")
        assertThat(proposal.negative).isNull()
        assertThat(proposal.beforeNegative).isEqualTo("lowres")
        assertThat(proposal.redacted("light").beforePrompt).doesNotContain("light")
        assertThat(runCatching { PromptEdit.parse(ToolCall("x", "propose_prompt_edit", """{"negative_prompt":"lowres"}"""),
            PromptEdit(beforeNegative = null, provider = "openai")) }.exceptionOrNull()).isInstanceOf(ChatFailure::class.java)
        assertThat(runCatching { PromptEdit.parse(ToolCall("x", "propose_prompt_edit", """{"prompt":"forest","seed":42}"""), PromptEdit()) }.exceptionOrNull())
            .isInstanceOf(ChatFailure::class.java)
        listOf(LlmConfig(model = "deepseek-flash"), LlmConfig(model = "kimi-k2.6")).forEach {
            val body = ChatProtocol.request(it, listOf(wireMessage("user", "hello")), ImageChatTools.schema)
            assertThat((body["thinking"] as JsonObject).string("type")).isEqualTo("enabled")
            assertThat(body.containsKey("temperature")).isFalse()
            assertThat(body.string("tool_choice")).isEqualTo("auto")
        }
        // 2026-10-10 起图片工具不拦截题材（NovelAI 本身支持 NSFW，由服务端与账号策略决定），
        // 唯一底线是涉及未成年人的性内容。
        val base = GenerationParams.defaultsFor(ModelCatalog.profileOf(ImageModel.V4_5_CURATED))
        fun call(prompt: String, negative: String = "lowres") = ToolCall("c1", "generate_image",
            buildJsonObject { put("prompt", prompt); put("negative_prompt", negative) }.toString())
        assertThat(ImageChatTools.parse(call("1girl, penis, ejaculation"), base).prompt)
            .isEqualTo("1girl, penis, ejaculation")
        runCatching { ImageChatTools.parse(call("child sexual content"), base) }.exceptionOrNull().also {
            assertThat(it).isInstanceOf(ChatFailure::class.java)
            assertThat(it).hasMessageThat().contains("未成年")
        }
        runCatching { ImageChatTools.parse(call("1girl", "x".repeat(16001)), base) }.exceptionOrNull().also {
            assertThat(it).isInstanceOf(ChatFailure::class.java)
            assertThat(it).hasMessageThat().contains("逆向提示词过长")
        }
        val panels = ToolCall("panels", "generate_image", """{"images":[{"prompt":"quiet forest","negative_prompt":"lowres","seed":42},{"prompt":"sunset coast","negative_prompt":"lowres","seed":43}]}""")
        val plan = ImageChatTools.parsePlan(panels, base)
        assertThat(plan.map { it.prompt }).containsExactly("quiet forest", "sunset coast").inOrder()
        assertThat(plan.map { it.baseSeed }).containsExactly(42L, 43L).inOrder()
        assertThat(plan.all { it.sampleCount == 1 }).isTrue()
        assertThat(runCatching { ImageChatTools.parsePlan(panels.copy(arguments = """{"images":[{"prompt":"valid","negative_prompt":""},{"prompt":"bad","negative_prompt":"","width":999}]}"""), base) }.isFailure).isTrue()
        val tooMany = buildJsonObject { put("images", JsonArray(List(13) { Json.parseToJsonElement(call("forest").arguments) })) }
        assertThat(runCatching { ImageChatTools.parsePlan(panels.copy(arguments = tooMany.toString()), base) }.isFailure).isTrue()
    }

    private fun checkOptionalSfwMode() {
        val policy = net.pocketnai.domain.safety.SfwPolicy
        val base = GenerationParams.defaultsFor(ModelCatalog.defaultProfile()).copy(prompt = "a landscape", negativePrompt = "nsfw, nude")
        assertThat(policy.blocks(true, base)).isFalse()
        assertThat(policy.blocks(true, base.copy(characters = listOf(CharacterPrompt(negativePrompt = "nsfw"))))).isFalse()
        val marked = base.copy(characters = listOf(CharacterPrompt(prompt = "nsfw")))
        assertThat(policy.blocks(true, marked)).isTrue()
        assertThat(policy.blocks(false, marked)).isFalse()
        listOf("ＮＳＦＷ", "1.4::NSFW::", "exposed_breasts", "rating:explicit", "裸体").forEach {
            assertThat(policy.containsSensitivePrompt(it)).isTrue()
        }
        listOf("cocktail, classic, assassin, sexy dress, breastplate", "explicit instructions for a logo", "no nudity, without nsfw", "不要裸体").forEach {
            assertThat(policy.containsSensitivePrompt(it)).isFalse()
        }
        assertThat(policy.containsSensitivePrompt("nsfw, no nudity")).isTrue()
        val file = java.io.File("/app/files/generations/sample/image.png")
        val display = net.pocketnai.ui.safety.SfwDisplayState(enabled = true)
        assertThat(display.masks(file)).isTrue()
        assertThat(display.copy(ready = true, knownPaths = setOf(file.absolutePath)).masks(file)).isFalse()
        val protected = display.copy(ready = true, paths = setOf(file.absolutePath), knownPaths = setOf(file.absolutePath))
        assertThat(protected.masks(file, knownSensitive = false)).isTrue()
        assertThat(protected.masks(file, revealed = true)).isFalse()
        assertThat(protected.copy(enabled = false).masks(file)).isFalse()
        val source = IntArray(64 * 64) { index -> if ((index / 64 + index % 64) % 2 == 0) -1 else 0xff000000.toInt() }
        val original = source.copyOf()
        val blurred = net.pocketnai.domain.safety.GaussianBlur.apply(source, 64, 64)
        val center = (16..47).flatMap { y -> (16..47).map { x -> blurred[y * 64 + x] and 255 } }
        assertThat(center.max() - center.min()).isLessThan(5)
        assertThat(source.toList()).isEqualTo(original.toList())
        val color = 0xff5483ab.toInt()
        assertThat(net.pocketnai.domain.safety.GaussianBlur.apply(IntArray(25) { color }, 5, 5).toList()).containsExactlyElementsIn(List(25) { color })
    }
    @Test fun `回传assistant完整思考与工具id而不丢签名字段`() {
        val reply = Json.parseToJsonElement("""{"role":"assistant","content":null,"reasoning_content":"provider reasoning","reasoning_details":[{"signature":"opaque"}],"extra_content":{"google":{"thought_signature":"msg-sig"}},"tool_calls":[{"id":"call1","type":"function","function":{"name":"generate_image","arguments":"{}"},"extra_content":{"google":{"thought_signature":"call-sig"}}}],"extra":"ignore"}""") as JsonObject
        val wire = ChatProtocol.assistant(reply)
        assertThat(wire.string("reasoning_content")).isEqualTo("provider reasoning")
        assertThat(wire["reasoning_details"]).isEqualTo(reply["reasoning_details"])
        assertThat(wire["extra_content"]).isEqualTo(reply["extra_content"])
        assertThat(wire["tool_calls"]).isEqualTo(reply["tool_calls"])
        assertThat(wire.containsKey("extra")).isFalse()

        // Google OpenAI 兼容端点的多轮工具流：保留 thought_signature、处理缺 index 并行调用与重复 id，且不回传 reasoning_content。
        val stream = ChatStreamAccumulator()
        stream.append(Json.parseToJsonElement("""{"choices":[{"delta":{"reasoning_content":"think","tool_calls":[{"id":"call_a","function":{"name":"get_capabilities","arguments":"{}"},"extra_content":{"google":{"thought_signature":"sig-a"}}},{"id":"call_b","function":{"name":"web_search","arguments":"{\"query\":\"rose\"}"},"extra_content":{"google":{"thought_signature":"sig-b"}}}]}}]}""") as JsonObject)
        stream.append(Json.parseToJsonElement("""{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_a","function":{"name":"get_capabilities","arguments":""}}]},"finish_reason":"tool_calls"}]}""") as JsonObject)
        val streamedAssistant = stream.complete()
        val streamedCalls = streamedAssistant["tool_calls"] as JsonArray
        assertThat(streamedCalls).hasSize(2)
        assertThat(streamedCalls[0].jsonObject.string("id")).isEqualTo("call_a")
        assertThat(streamedCalls[0].jsonObject["extra_content"].toString()).contains("sig-a")
        assertThat(streamedCalls[1].jsonObject.string("id")).isEqualTo("call_b")
        assertThat(streamedCalls[1].jsonObject["extra_content"].toString()).contains("sig-b")
        assertThat(streamedAssistant["content"]).isEqualTo(JsonNull)

        // 工具 Schema 不含 Google 拒绝的 additionalProperties / minLength / maxLength。
        listOf(ImageChatTools.schema, ImageChatTools.openAiSchema, buildJsonArray { add(ChatSearchTool.schema); add(ChatSkillTool.schema); add(ChatSkillTool.proposeSchema) }).forEach { schema ->
            val raw = schema.toString()
            assertThat(raw).doesNotContain("additionalProperties")
            assertThat(raw).doesNotContain("minLength")
            assertThat(raw).doesNotContain("maxLength")
        }

        val googleCfg = LlmConfig(baseUrl = "https://generativelanguage.googleapis.com/v1beta/openai", model = "gemini-4-pro", thinking = true)
        val googleReq = ChatProtocol.request(
            googleCfg,
            listOf(wireMessage("user", "画一张"), streamedAssistant, wireMessage("tool", "{\"ok\":true}", "call_a")),
            ImageChatTools.schema,
        )
        val outbound = googleReq["messages"] as JsonArray
        assertThat(outbound[1].jsonObject.containsKey("reasoning_content")).isFalse()
        assertThat(outbound[1].jsonObject["tool_calls"].toString()).contains("sig-a")
        assertThat(outbound[2].jsonObject.string("name")).isEqualTo("get_capabilities")

        val deepseekReq = ChatProtocol.request(
            LlmConfig(baseUrl = "https://api.deepseek.com/v1", model = "deepseek-reasoner"),
            listOf(wireMessage("user", "hi"), streamedAssistant),
            ImageChatTools.schema,
        )
        assertThat(deepseekReq.containsKey("max_tokens")).isFalse()
        assertThat((deepseekReq["messages"] as JsonArray)[1].jsonObject.string("reasoning_content")).isEqualTo("think")
        val customMaxReq = ChatProtocol.request(
            LlmConfig(baseUrl = "https://api.deepseek.com/v1", model = "deepseek-reasoner", maxTokens = 131_072),
            listOf(wireMessage("user", "hi")),
            ImageChatTools.schema,
        )
        assertThat(customMaxReq["max_tokens"]!!.jsonPrimitive.int).isEqualTo(131_072)

        // 跨轮次裁剪：已完成旧轮次（最后一条 user 之前）剥离冗余思考与旧签名，当前轮次完整保留。
        val multiTurnHistory = listOf(
            wireMessage("user", "第一轮问题"),
            streamedAssistant,
            wireMessage("tool", """{"ok":true}""", "call_a"),
            wireMessage("tool", """{"ok":true}""", "call_b"),
            Json.parseToJsonElement("""{"role":"assistant","content":"第一轮结论","reasoning_content":"old long reasoning","extra_content":{"google":{"thought_signature":"old-msg-sig"}}}""") as JsonObject,
            wireMessage("user", "第二轮问题"),
            streamedAssistant,
        )
        val dsMulti = ChatProtocol.request(LlmConfig(baseUrl = "https://api.deepseek.com/v1", model = "deepseek-reasoner"), multiTurnHistory, ImageChatTools.schema)["messages"]!!.jsonArray
        assertThat(dsMulti[1].jsonObject.containsKey("reasoning_content")).isFalse()
        assertThat(dsMulti[1].jsonObject["tool_calls"].toString()).doesNotContain("sig-a")
        assertThat(dsMulti[4].jsonObject.containsKey("reasoning_content")).isFalse()
        assertThat(dsMulti[6].jsonObject.string("reasoning_content")).isEqualTo("think")

        val kimiMulti = ChatProtocol.request(LlmConfig(baseUrl = "https://api.moonshot.cn/v1", model = "kimi-k2.5"), multiTurnHistory, ImageChatTools.schema)["messages"]!!.jsonArray
        assertThat(kimiMulti[1].jsonObject.string("reasoning_content")).isEqualTo("think")
        assertThat(kimiMulti[4].jsonObject.containsKey("reasoning_content")).isFalse()
        assertThat(kimiMulti[6].jsonObject.string("reasoning_content")).isEqualTo("think")

        // Kimi 跨模型/中途开启思考：旧轮或当前轮缺少 reasoning_content 的工具调用自动补非空占位，关闭思考时全部剥离。
        val unsignedToolAssistant = Json.parseToJsonElement(
            """{"role":"assistant","content":null,"tool_calls":[{"id":"call_a","type":"function","function":{"name":"get_capabilities","arguments":"{}"}},{"id":"call_b","type":"function","function":{"name":"web_search","arguments":"{\"query\":\"rose\"}"}}]}"""
        ) as JsonObject
        val interruptedThinkingOnly = interruptedChatEntry(
            "stop-1",
            Json.parseToJsonElement("""{"role":"assistant","content":null,"reasoning_content":"half thought"}""").jsonObject,
            "回复已停止",
        )!!
        val mixedHistory = listOf(
            wireMessage("user", "第一轮无思考工具调用"),
            unsignedToolAssistant,
            wireMessage("tool", """{"ok":true}""", "call_a"),
            wireMessage("tool", """{"ok":true}""", "call_b"),
            wireMessage("assistant", "第一轮回复"),
            wireMessage("user", "第二轮中途停止"),
            interruptedThinkingOnly.wire,
            wireMessage("user", "第三轮继续"),
            unsignedToolAssistant,
        )
        val kimiFilled = ChatProtocol.request(
            LlmConfig(baseUrl = "https://api.moonshot.cn/v1", model = "kimi-k3.1-pro", thinkingEffort = ThinkingEffort.HIGH),
            mixedHistory,
            ImageChatTools.schema,
        )["messages"]!!.jsonArray
        assertThat(kimiFilled[1].jsonObject.string("reasoning_content")).isNotEmpty()
        assertThat(kimiFilled[6].jsonObject.string("content")).isNotEmpty()
        assertThat(kimiFilled[8].jsonObject.string("reasoning_content")).isNotEmpty()

        val kimiOff = ChatProtocol.request(
            LlmConfig(baseUrl = "https://api.moonshot.cn/v1", model = "kimi-k2.5", thinking = false, thinkingEffort = ThinkingEffort.OFF),
            multiTurnHistory,
            ImageChatTools.schema,
        )["messages"]!!.jsonArray
        assertThat(kimiOff[1].jsonObject.containsKey("reasoning_content")).isFalse()

        val moonshotV1Vision = ChatProtocol.request(
            LlmConfig(baseUrl = "https://api.moonshot.cn/v1", model = "moonshot-v1-128k-vision-preview", thinkingEffort = ThinkingEffort.HIGH),
            listOf(wireMessage("user", "看图")),
            ImageChatTools.schema,
        )
        assertThat(moonshotV1Vision.containsKey("thinking")).isFalse()

        // Google /v1beta/openai 跨轮次：剥离 reasoning_content 但必须全程保留 extra_content.google.thought_signature；
        // 从无签名模型切到 Gemini 4 时自动仅在首个并行 tool_call 上补 skip_thought_signature_validator。
        val googleMulti = ChatProtocol.request(googleCfg, multiTurnHistory, ImageChatTools.schema)["messages"]!!.jsonArray
        assertThat(googleMulti[1].jsonObject.containsKey("reasoning_content")).isFalse()
        assertThat(googleMulti[1].jsonObject["tool_calls"].toString()).contains("sig-a")
        assertThat(googleMulti[4].jsonObject["extra_content"].toString()).contains("old-msg-sig")
        assertThat(googleMulti[6].jsonObject["tool_calls"].toString()).contains("sig-a")

        val googleHydrogenCfg = LlmConfig(
            baseUrl = "https://generativelanguage.googleapis.com/v1beta/openai",
            model = "models/gemini-4-hydrogen",
            thinkingEffort = ThinkingEffort.HIGH,
        )
        val googleMigrated = ChatProtocol.request(googleHydrogenCfg, mixedHistory, ImageChatTools.schema)["messages"]!!.jsonArray
        val migratedCalls = googleMigrated[1].jsonObject["tool_calls"]!!.jsonArray
        assertThat(migratedCalls[0].jsonObject["extra_content"].toString()).contains(GeminiProtocol.SKIP_THOUGHT_SIGNATURE_VALIDATOR)
        assertThat(migratedCalls[1].jsonObject.containsKey("extra_content")).isFalse()
        assertThat(googleMigrated[6].jsonObject.string("content")).isNotEmpty()

        // Gemini 原生协议：自动识别 /v1beta、URL 归一化、多模态 inlineData、无参工具省 parameters、并行 functionResponse 合并及 thoughtSignature 往返。
        assertThat(ChatProtocol.dialect(LlmConfig(baseUrl = "https://generativelanguage.googleapis.com/v1beta", model = "gemini-4-pro"))).isEqualTo(LlmDialect.GEMINI)
        assertThat(ChatProtocol.dialect(LlmConfig(baseUrl = "https://generativelanguage.googleapis.com/v1beta/openai", model = "gemini-4-pro"))).isEqualTo(LlmDialect.OPENAI_COMPATIBLE)
        assertThat(GeminiProtocol.streamEndpoint("https://generativelanguage.googleapis.com", "models/gemini-4-pro"))
            .isEqualTo("https://generativelanguage.googleapis.com/v1beta/models/gemini-4-pro:streamGenerateContent?alt=sse")
        assertThat(GeminiProtocol.baseRoot("https://generativelanguage.googleapis.com/v1beta/openai"))
            .isEqualTo("https://generativelanguage.googleapis.com/v1beta")
        assertThat(runCatching { GeminiProtocol.streamEndpoint("https://generativelanguage.googleapis.com/v1beta", "../bad") }.isFailure).isTrue()

        val geminiAcc = GeminiStreamAccumulator()
        geminiAcc.append(Json.parseToJsonElement("""{"candidates":[{"content":{"role":"model","parts":[{"thought":true,"text":"plan step"},{"functionCall":{"id":"g1","name":"get_capabilities","args":{}},"thoughtSignature":"gsig-1"},{"functionCall":{"id":"g2","name":"web_search","args":{"query":"rose"}},"thoughtSignature":"gsig-2"}]}}]}""") as JsonObject)
        geminiAcc.append(Json.parseToJsonElement("""{"candidates":[{"finishReason":"STOP"}]}""") as JsonObject)
        val geminiAssistant = geminiAcc.complete()
        assertThat(geminiAssistant.string("reasoning_content")).isEqualTo("plan step")
        val gCalls = geminiAssistant["tool_calls"] as JsonArray
        assertThat(gCalls).hasSize(2)
        assertThat(gCalls[0].jsonObject["extra_content"].toString()).contains("gsig-1")
        assertThat(gCalls[1].jsonObject["extra_content"].toString()).contains("gsig-2")

        val geminiUserWithImage = ChatProtocol.withImages(wireMessage("user", "看看这张图"), listOf("data:image/jpeg;base64,dGVzdA=="))
        val nativeReq = GeminiProtocol.request(
            LlmConfig(baseUrl = "https://generativelanguage.googleapis.com/v1beta", model = "gemini-4-pro", dialect = LlmDialect.GEMINI, thinking = true),
            listOf(
                wireMessage("system", "你是绘伴"),
                geminiUserWithImage,
                geminiAssistant,
                wireMessage("tool", """{"model":"nai-diffusion-4-5-full"}""", "g1"),
                wireMessage("tool", """{"status":"succeeded"}""", "g2"),
            ),
            buildJsonArray { ImageChatTools.schema.forEach(::add); add(ChatSearchTool.schema) },
        )
        assertThat(nativeReq["systemInstruction"].toString()).contains("你是绘伴")
        assertThat(nativeReq["generationConfig"]!!.jsonObject.containsKey("maxOutputTokens")).isFalse()
        assertThat(nativeReq["generationConfig"]!!.jsonObject["thinkingConfig"]!!.jsonObject["includeThoughts"]!!.jsonPrimitive.boolean).isTrue()
        val decls = nativeReq["tools"]!!.jsonArray[0].jsonObject["functionDeclarations"]!!.jsonArray
        val getSettingsDecl = decls.first { it.jsonObject.string("name") == "get_capabilities" }.jsonObject
        assertThat(getSettingsDecl.containsKey("parameters")).isFalse()
        val contents = nativeReq["contents"]!!.jsonArray
        assertThat(contents).hasSize(3) // user(text+image), model(2 functionCalls), user(2 merged functionResponses)
        assertThat(contents[0].jsonObject["parts"].toString()).contains("inlineData")
        assertThat(contents[1].jsonObject["parts"]!!.jsonArray[0].jsonObject.string("thoughtSignature")).isEqualTo("gsig-1")
        val toolTurnParts = contents[2].jsonObject["parts"]!!.jsonArray
        assertThat(toolTurnParts).hasSize(2)
        assertThat(toolTurnParts[0].jsonObject["functionResponse"]!!.jsonObject.string("name")).isEqualTo("get_capabilities")
        assertThat(toolTurnParts[1].jsonObject["functionResponse"]!!.jsonObject.string("name")).isEqualTo("web_search")

        // Gemini 原生协议跨轮次：旧轮次与新轮次均完整保留 thoughtSignature；无签名旧工具调用自动在首项补 skip_thought_signature_validator。
        val nativeMulti = GeminiProtocol.request(
            LlmConfig(baseUrl = "https://generativelanguage.googleapis.com/v1beta", model = "gemini-4-pro", dialect = LlmDialect.GEMINI, thinking = true, maxTokens = 65_536),
            listOf(
                wireMessage("user", "旧问题"),
                geminiAssistant,
                wireMessage("tool", """{"ok":true}""", "g1"),
                wireMessage("tool", """{"ok":true}""", "g2"),
                wireMessage("user", "新问题"),
                unsignedToolAssistant,
            ),
            ImageChatTools.schema,
        )
        assertThat(nativeMulti["generationConfig"]!!.jsonObject["maxOutputTokens"]!!.jsonPrimitive.int).isEqualTo(65_536)
        val multiContents = nativeMulti["contents"]!!.jsonArray
        assertThat(multiContents[1].jsonObject["parts"].toString()).contains("gsig-1")
        val fallbackParts = multiContents.last().jsonObject["parts"]!!.jsonArray
        assertThat(fallbackParts[0].jsonObject.string("thoughtSignature")).isEqualTo(GeminiProtocol.SKIP_THOUGHT_SIGNATURE_VALIDATOR)
        assertThat(fallbackParts[1].jsonObject.containsKey("thoughtSignature")).isFalse()

        val safetyAcc = GeminiStreamAccumulator()
        safetyAcc.append(Json.parseToJsonElement("""{"candidates":[{"finishReason":"SAFETY"}]}""") as JsonObject)
        assertThat(runCatching { safetyAcc.complete() }.exceptionOrNull()).hasMessageThat().contains("安全")

        // Gemini 与 OpenAI 兼容流在服务端省略 call id 时，跨轮生成的兜底 ID 必须互不冲突，且历史复用 ID 仍按就近轮次映射工具名。
        val gRound1 = GeminiStreamAccumulator().apply {
            append(Json.parseToJsonElement("""{"candidates":[{"content":{"role":"model","parts":[{"functionCall":{"name":"get_capabilities","args":{}}}]},"finishReason":"STOP"}]}""") as JsonObject)
        }.complete()
        val gRound2 = GeminiStreamAccumulator().apply {
            append(Json.parseToJsonElement("""{"candidates":[{"content":{"role":"model","parts":[{"functionCall":{"name":"generate_comic_pages","args":{"pages":[]}}}]},"finishReason":"STOP"}]}""") as JsonObject)
        }.complete()
        val gId1 = gRound1["tool_calls"]!!.jsonArray.single().jsonObject.string("id")!!
        val gId2 = gRound2["tool_calls"]!!.jsonArray.single().jsonObject.string("id")!!
        assertThat(gId1).isNotEqualTo(gId2)

        val oaRound1 = ChatStreamAccumulator().apply {
            append(Json.parseToJsonElement("""{"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"name":"get_capabilities","arguments":"{}"}}]},"finish_reason":"tool_calls"}]}""") as JsonObject)
        }.complete()
        val oaRound2 = ChatStreamAccumulator().apply {
            append(Json.parseToJsonElement("""{"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"name":"generate_image","arguments":"{\"prompt\":\"sky\"}"}}]},"finish_reason":"tool_calls"}]}""") as JsonObject)
        }.complete()
        val oaId1 = oaRound1["tool_calls"]!!.jsonArray.single().jsonObject.string("id")!!
        val oaId2 = oaRound2["tool_calls"]!!.jsonArray.single().jsonObject.string("id")!!
        assertThat(oaId1).isNotEqualTo(oaId2)

        val reusedLegacyReq = GeminiProtocol.request(
            LlmConfig(baseUrl = "https://generativelanguage.googleapis.com/v1beta", model = "gemini-4-helium", dialect = LlmDialect.GEMINI),
            listOf(
                wireMessage("user", "画两页漫画"),
                buildJsonObject {
                    put("role", "assistant"); put("content", JsonNull)
                    put("tool_calls", buildJsonArray {
                        add(buildJsonObject {
                            put("id", "gemini_call_0"); put("type", "function")
                            put("function", buildJsonObject { put("name", "get_capabilities"); put("arguments", "{}") })
                        })
                    })
                },
                wireMessage("tool", """{"image_provider":"novelai"}""", "gemini_call_0"),
                buildJsonObject {
                    put("role", "assistant"); put("content", JsonNull)
                    put("tool_calls", buildJsonArray {
                        add(buildJsonObject {
                            put("id", "gemini_call_0"); put("type", "function")
                            put("function", buildJsonObject { put("name", "generate_comic_pages"); put("arguments", "{}") })
                        })
                    })
                },
                wireMessage("tool", """{"status":"succeeded"}""", "gemini_call_0"),
            ),
            ImageChatTools.schema,
        )
        val reusedContents = reusedLegacyReq["contents"]!!.jsonArray
        assertThat(reusedContents[2].jsonObject["parts"]!!.jsonArray.single().jsonObject["functionResponse"]!!.jsonObject.string("name"))
            .isEqualTo("get_capabilities")
        assertThat(reusedContents[4].jsonObject["parts"]!!.jsonArray.single().jsonObject["functionResponse"]!!.jsonObject.string("name"))
            .isEqualTo("generate_comic_pages")

        val reusedInterrupted = ChatConversation(
            id = "reused-id-conv",
            updatedAt = 1L,
            entries = listOf(
                ChatEntry("u1", wireMessage("user", "画两页")),
                ChatEntry("a1", buildJsonObject {
                    put("role", "assistant"); put("content", JsonNull)
                    put("tool_calls", buildJsonArray {
                        add(buildJsonObject {
                            put("id", "call_0"); put("type", "function")
                            put("function", buildJsonObject { put("name", "get_capabilities"); put("arguments", "{}") })
                        })
                    })
                }),
                ChatEntry("t1", wireMessage("tool", """{"ok":true}""", "call_0")),
                ChatEntry("a2", buildJsonObject {
                    put("role", "assistant"); put("content", JsonNull)
                    put("tool_calls", buildJsonArray {
                        add(buildJsonObject {
                            put("id", "call_0"); put("type", "function")
                            put("function", buildJsonObject { put("name", "generate_image"); put("arguments", "{}") })
                        })
                    })
                }),
            ),
        ).recoverInterruptedTools()
        assertThat(reusedInterrupted.entries).hasSize(5)
        assertThat(reusedInterrupted.entries.last().role).isEqualTo("tool")
        assertThat(reusedInterrupted.entries.last().wire.string("tool_call_id")).isEqualTo("call_0")
        assertThat(reusedInterrupted.recoverInterruptedTools()).isEqualTo(reusedInterrupted)

        // 四大主流家族（OpenAI / Gemini / DeepSeek / Kimi）思考强度协议映射与常见上下文推断
        val msgs = listOf(wireMessage("user", "test"))
        // 1) OpenAI：常规非推理模型（gpt-4.1 / gpt-4o）自动省略 reasoning_effort，GPT-5.4 支持 xhigh，附带 stream_options.include_usage
        val gpt41Cfg = LlmConfig(baseUrl = "https://api.openai.com/v1", model = "gpt-4.1", thinkingEffort = ThinkingEffort.HIGH)
        val gpt41Req = ChatProtocol.request(gpt41Cfg, msgs, ImageChatTools.schema)
        assertThat(gpt41Req.containsKey("reasoning_effort")).isFalse()
        assertThat(gpt41Req["stream_options"]!!.jsonObject["include_usage"]!!.jsonPrimitive.boolean).isTrue()
        assertThat(gpt41Cfg.effectiveContextTokens).isEqualTo(1_047_576)

        val gpt54MaxReq = ChatProtocol.request(
            LlmConfig(baseUrl = "https://api.openai.com/v1", model = "gpt-5.4", thinkingEffort = ThinkingEffort.MAX),
            msgs,
            ImageChatTools.schema,
        )
        assertThat(gpt54MaxReq.string("reasoning_effort")).isEqualTo("xhigh")
        val gpt5MaxReq = ChatProtocol.request(
            LlmConfig(baseUrl = "https://api.openai.com/v1", model = "gpt-5", thinkingEffort = ThinkingEffort.MAX),
            msgs,
            ImageChatTools.schema,
        )
        assertThat(gpt5MaxReq.string("reasoning_effort")).isEqualTo("high")
        val openRouterAutoReq = ChatProtocol.request(
            LlmConfig(baseUrl = "https://openrouter.ai/api/v1", model = "openai/gpt-5", thinkingEffort = ThinkingEffort.AUTO),
            msgs,
            ImageChatTools.schema,
        )
        assertThat(openRouterAutoReq["reasoning"]!!.jsonObject["enabled"]!!.jsonPrimitive.boolean).isTrue()

        // 2) Gemini 原生与 OpenAI 兼容：Gemini 3 Flash OFF 为 minimal，Gemini 3 Pro / Gemini 4 OFF 为 low（避免 400），Gemini 4 MAX 支持 xhigh
        val g3FlashOff = GeminiProtocol.request(
            LlmConfig(baseUrl = "https://generativelanguage.googleapis.com/v1beta", model = "gemini-3-flash", dialect = LlmDialect.GEMINI, thinking = false, thinkingEffort = ThinkingEffort.OFF),
            msgs,
            ImageChatTools.schema,
        )["generationConfig"]!!.jsonObject["thinkingConfig"]!!.jsonObject
        assertThat(g3FlashOff["includeThoughts"]!!.jsonPrimitive.boolean).isFalse()
        assertThat(g3FlashOff.string("thinkingLevel")).isEqualTo("minimal")

        val g4HydrogenOff = GeminiProtocol.request(
            LlmConfig(baseUrl = "https://generativelanguage.googleapis.com/v1beta", model = "models/gemini-4-hydrogen", dialect = LlmDialect.GEMINI, thinking = false, thinkingEffort = ThinkingEffort.OFF),
            msgs,
            ImageChatTools.schema,
        )["generationConfig"]!!.jsonObject["thinkingConfig"]!!.jsonObject
        assertThat(g4HydrogenOff["includeThoughts"]!!.jsonPrimitive.boolean).isFalse()
        assertThat(g4HydrogenOff.string("thinkingLevel")).isEqualTo("low")
        assertThat(g4HydrogenOff.containsKey("thinkingBudget")).isFalse()

        val g4HydrogenMaxCompat = ChatProtocol.request(
            LlmConfig(baseUrl = "https://generativelanguage.googleapis.com/v1beta/openai", model = "models/gemini-4-hydrogen", thinkingEffort = ThinkingEffort.MAX),
            msgs,
            ImageChatTools.schema,
        )
        assertThat(g4HydrogenMaxCompat.string("reasoning_effort")).isEqualTo("xhigh")
        val g4HydrogenOffCompat = ChatProtocol.request(
            LlmConfig(baseUrl = "https://generativelanguage.googleapis.com/v1beta/openai", model = "models/gemini-4-hydrogen", thinking = false, thinkingEffort = ThinkingEffort.OFF),
            msgs,
            ImageChatTools.schema,
        )
        assertThat(g4HydrogenOffCompat.string("reasoning_effort")).isEqualTo("low")

        val g25ProOff = GeminiProtocol.request(
            LlmConfig(baseUrl = "https://generativelanguage.googleapis.com/v1beta", model = "gemini-2.5-pro", dialect = LlmDialect.GEMINI, thinking = false, thinkingEffort = ThinkingEffort.OFF),
            msgs,
            ImageChatTools.schema,
        )["generationConfig"]!!.jsonObject["thinkingConfig"]!!.jsonObject
        assertThat(g25ProOff["includeThoughts"]!!.jsonPrimitive.boolean).isFalse()
        assertThat(g25ProOff["thinkingBudget"]!!.jsonPrimitive.int).isEqualTo(128)

        val g25FlashMax = GeminiProtocol.request(
            LlmConfig(baseUrl = "https://generativelanguage.googleapis.com/v1beta", model = "gemini-2.5-flash", dialect = LlmDialect.GEMINI, thinkingEffort = ThinkingEffort.MAX),
            msgs,
            ImageChatTools.schema,
        )["generationConfig"]!!.jsonObject["thinkingConfig"]!!.jsonObject
        assertThat(g25FlashMax["thinkingBudget"]!!.jsonPrimitive.int).isEqualTo(24_576)

        // 3) DeepSeek：thinking.type 与显式 reasoning_effort 协同
        val dsMax = ChatProtocol.request(
            LlmConfig(baseUrl = "https://api.deepseek.com/v1", model = "deepseek-reasoner", thinkingEffort = ThinkingEffort.MAX),
            msgs,
            ImageChatTools.schema,
        )
        assertThat((dsMax["thinking"] as JsonObject).string("type")).isEqualTo("enabled")
        assertThat(dsMax.string("reasoning_effort")).isEqualTo("max")
        val dsOff = ChatProtocol.request(
            LlmConfig(baseUrl = "https://api.deepseek.com/v1", model = "deepseek-chat", thinking = false, thinkingEffort = ThinkingEffort.OFF),
            msgs,
            ImageChatTools.schema,
        )
        assertThat((dsOff["thinking"] as JsonObject).string("type")).isEqualTo("disabled")
        assertThat(dsOff.containsKey("reasoning_effort")).isFalse()

        // 4) Kimi：K3 系列常驻思考映射 low/high/max（1M 上下文），Kimi Coding 支持 none/medium，K2.6 为 enabled/disabled（256K 上下文）
        val kimiK3Cfg = LlmConfig(baseUrl = "https://api.moonshot.cn/v1", model = "kimi-k3.1-pro", thinkingEffort = ThinkingEffort.MAX)
        val kimiK3Req = ChatProtocol.request(kimiK3Cfg, msgs, ImageChatTools.schema)
        assertThat(kimiK3Cfg.effectiveContextTokens).isEqualTo(1_000_000)
        assertThat(kimiK3Req.string("reasoning_effort")).isEqualTo("max")
        assertThat(kimiK3Req.containsKey("thinking")).isFalse()

        val kimiCodeReq = ChatProtocol.request(
            LlmConfig(baseUrl = "https://api.kimi.com/coding/v1", model = "kimi-for-coding", dialect = LlmDialect.KIMI, thinkingEffort = ThinkingEffort.MEDIUM),
            msgs,
            ImageChatTools.schema,
        )
        assertThat(kimiCodeReq.string("reasoning_effort")).isEqualTo("medium")

        // 5) 模型发现上下文提取、服务端流式 usage 捕获与用户自定义 100 万上下文进度计算
        val discoveredGemini = GeminiProtocol.parseDiscoveredModels(
            Json.parseToJsonElement("""{"models":[{"name":"models/gemini-2.5-pro","inputTokenLimit":1048576,"supportedGenerationMethods":["generateContent"]},{"name":"models/custom-lite","supportedGenerationMethods":["generateContent"]}]}""").jsonObject,
            "secret",
        )
        assertThat(discoveredGemini).containsExactly(
            DiscoveredModel("custom-lite", null),
            DiscoveredModel("gemini-2.5-pro", 1_048_576),
        ).inOrder()
        assertThat(KnownModelCatalog.extractReportedContextTokens(Json.parseToJsonElement("""{"id":"m1","top_provider":{"context_length":262144}}""").jsonObject))
            .isEqualTo(262_144)

        val oaUsageStream = ChatStreamAccumulator()
        oaUsageStream.append(Json.parseToJsonElement("""{"choices":[{"delta":{"content":"hello"},"finish_reason":"stop"}]}""").jsonObject)
        oaUsageStream.append(Json.parseToJsonElement("""{"choices":[],"usage":{"prompt_tokens":12000,"completion_tokens":1500,"completion_tokens_details":{"reasoning_tokens":1000}}}""").jsonObject)
        val oaCompleted = oaUsageStream.complete()
        val oaSnapshot = ChatUsageSnapshot.fromReply(oaCompleted)!!
        assertThat(oaSnapshot.retainedContextTokens).isEqualTo(12_500)
        assertThat(ChatProtocol.assistant(oaCompleted).containsKey(ChatUsageSnapshot.TRANSIENT_WIRE_KEY)).isFalse()

        val gUsageStream = GeminiStreamAccumulator()
        gUsageStream.append(Json.parseToJsonElement("""{"candidates":[{"content":{"role":"model","parts":[{"text":"ok"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":8000,"candidatesTokenCount":400,"thoughtsTokenCount":900}}""").jsonObject)
        val gSnapshot = ChatUsageSnapshot.fromReply(gUsageStream.complete())!!
        assertThat(gSnapshot.retainedContextTokens).isEqualTo(8_400)

        val override1mCfg = LlmConfig(model = "custom-relay-model", contextTokens = 1_000_000)
        val statusWithUsage = KnownModelCatalog.estimateContextStatus(
            config = override1mCfg,
            entries = listOf(
                ChatEntry("u1", wireMessage("user", "你好")),
                ChatEntry("a1", ChatProtocol.assistant(oaCompleted), usage = oaSnapshot),
            ),
            systemPromptChars = 800,
            draftText = "补充一个细节",
            draftAttachments = emptyList(),
        )
        assertThat(statusWithUsage.fromServerUsage).isTrue()
        assertThat(statusWithUsage.limitTokens).isEqualTo(1_000_000)
        assertThat(statusWithUsage.usedTokens).isGreaterThan(12_500)
    }
    @Test fun `未结束与截断流不会被当成可执行工具`() {
        val display = "柔和光线 e\u0301 👩‍🎨 和完整画面"
        var shown = 0
        while (shown < display.length) {
            val end = ChatTextLayout.nextVisibleEnd(display, shown)
            assertThat(end).isGreaterThan(shown)
            assertThat(display[end - 1].isHighSurrogate()).isFalse()
            assertThat(display.substring(0, end).endsWith("‍")).isFalse()
            shown = end
        }
        assertThat(display.substring(0, shown)).isEqualTo(display)
        assertThat(ChatTextLayout.nextVisibleEnd("a\uD83D", 1)).isEqualTo(1)
        val stream = ChatStreamAccumulator()
        assertThat(runCatching { stream.complete() }.isFailure).isTrue()
        stream.append(Json.parseToJsonElement("""{"choices":[{"delta":{},"finish_reason":"length"}]}""") as JsonObject)
        assertThat(runCatching { stream.complete() }.isFailure).isTrue()
    }
    @Test fun `中断工具只补齐结果不会重新执行且思考保留`() {
        checkConfirmedBatch()
        val wire = Json.parseToJsonElement("""{"role":"assistant","content":null,"reasoning_content":"original","tool_calls":[{"id":"one","function":{"name":"generate_image","arguments":"{}"}}]}""") as JsonObject
        val old = ChatConversation("chat", updatedAt = 1, entries = listOf(ChatEntry("a", wire)))
        val fixed = old.recoverInterruptedTools()
        assertThat(fixed.entries).hasSize(2)
        assertThat(fixed.entries.first().wire).isEqualTo(wire)
        assertThat(fixed.entries.last().wire.string("tool_call_id")).isEqualTo("one")
        assertThat(fixed.recoverInterruptedTools()).isEqualTo(fixed)
        val stopped = interruptedChatEntry("stopped", wire, "回复已停止")!!
        assertThat(stopped.reasoning).isEqualTo("original")
        assertThat(stopped.calls).isEmpty()
        assertThat(stopped.notice).isEqualTo("回复已停止")
        assertThat(interruptedChatEntry("empty", wireMessage("assistant", ""), "回复已停止")).isNull()

        // 上下文编辑、重试截断与分支克隆（含工具链配对保护）。
        val u1 = ChatEntry("u1", wireMessage("user", "画一只猫"))
        val a1 = ChatEntry("a1", Json.parseToJsonElement("""{"role":"assistant","content":null,"tool_calls":[{"id":"tc1","type":"function","function":{"name":"get_capabilities","arguments":"{}"}}]}""") as JsonObject)
        val t1 = ChatEntry("t1", wireMessage("tool", """{"ok":true}""", "tc1"))
        val a2 = ChatEntry("a2", wireMessage("assistant", "已为你构思好画面"))
        val u2 = ChatEntry("u2", wireMessage("user", "换夜景"))
        val a3 = ChatEntry("a3", wireMessage("assistant", "好的，改成夜景"))
        val conv = ChatConversation("c-main", title = "猫咪创作", updatedAt = 10, entries = listOf(u1, a1, t1, a2, u2, a3))

        val edited = conv.editEntry("u1", "画一只银渐层")!!
        assertThat(edited.entries[0].content).isEqualTo("画一只银渐层")
        assertThat(edited.entries).hasSize(6)
        assertThat(conv.editEntry("t1", "bad")).isNull()

        val (retryA2, droppedA2) = conv.truncateForRetry("a2")!!
        assertThat(retryA2.entries.map { it.id }).containsExactly("u1")
        assertThat(droppedA2.map { it.id }).containsExactly("a1", "t1", "a2", "u2", "a3").inOrder()
        val (retryU2, droppedU2) = conv.truncateForRetry("u2")!!
        assertThat(retryU2.entries.map { it.id }).containsExactly("u1", "a1", "t1", "a2", "u2").inOrder()
        assertThat(droppedU2.map { it.id }).containsExactly("a3")

        val branchAtToolAssistant = conv.branchAt("a1", "c-branch-1", 20L)!!
        assertThat(branchAtToolAssistant.id).isEqualTo("c-branch-1")
        assertThat(branchAtToolAssistant.title).isEqualTo("猫咪创作 · 分支")
        // 自动携带配对的 t1，不产生悬空 tool_call_id。
        assertThat(branchAtToolAssistant.entries).hasSize(3)
        assertThat(branchAtToolAssistant.entries.last().role).isEqualTo("tool")
        assertThat(branchAtToolAssistant.entries.map { it.id }.toSet().intersect(conv.entries.map { it.id }.toSet())).isEmpty()

        // 同楼层候选版本派生与 < 1 / N > 原地切换（保留非激活分支附图引用）
        val attSample = ChatAttachment("att-sib-1", "chat-attachments/sib.jpg", "image/jpeg", 256, 256)
        val sibBase = ChatConversation(
            id = "c-sib",
            updatedAt = 1L,
            entries = listOf(
                ChatEntry("su1", wireMessage("user", "画一只猫"), attachments = listOf(attSample)),
                ChatEntry("sa1", wireMessage("assistant", "第一版回复")),
            ),
        )
        val forkedV2 = sibBase.forkTurnVariant("sa1")!!
        assertThat(forkedV2.entries).hasSize(1)
        assertThat(forkedV2.entries.single().siblings).hasSize(2)
        assertThat(forkedV2.entries.single().siblingIndex).isEqualTo(1)
        val completedV2 = forkedV2.copy(entries = forkedV2.entries + ChatEntry("sa2", wireMessage("assistant", "第二版回复")))
        val switchedToV1 = completedV2.switchTurnVariant("su1", 0)!!
        assertThat(switchedToV1.entries.map { it.content }).containsExactly("画一只猫", "第一版回复").inOrder()
        assertThat(switchedToV1.entries.first().siblingIndex).isEqualTo(0)
        val switchedBackToV2 = switchedToV1.switchTurnVariant("su1", 1)!!
        assertThat(switchedBackToV2.entries.map { it.content }).containsExactly("画一只猫", "第二版回复").inOrder()
        val editedV3 = switchedToV1.forkTurnVariant("su1", "画一只银渐层")!!
        assertThat(editedV3.entries.single().content).isEqualTo("画一只银渐层")
        assertThat(editedV3.entries.single().siblings).hasSize(3)
        assertThat(editedV3.entries.single().siblingIndex).isEqualTo(2)
        assertThat(editedV3.entries.asSequence().flatMap { it.allNestedEntries() }.flatMap { it.attachments.asSequence() }.map { it.id }.toSet())
            .contains("att-sib-1")
        // 从第 3 版切回第 2 版时，第 2 版内容不丢失
        val checkV2Intact = editedV3.switchTurnVariant("su1", 1)!!
        assertThat(checkV2Intact.entries.map { it.content }).containsExactly("画一只猫", "第二版回复").inOrder()

        // 双模式内置与自定义创作 Skill 目录及工具解析
        assertThat(ChatSkillTool.BUILT_INS.map { it.id })
            .containsExactly("tag-craft", "multi-character", "character-storyboard", "v5-comic-page").inOrder()
        assertThat(ChatSkillTool.parseSkillId(ToolCall("sk1", "load_skill", """{"skill_id":"tag-craft"}""")))
            .isEqualTo("tag-craft")
        assertThat(runCatching { ChatSkillTool.parseSkillId(ToolCall("sk2", "load_skill", """{"skill_id":"../soul"}""")) }.isFailure).isTrue()
        val skillA = ChatSkill("tag-craft", "参考图反推与提示词精修", "拆解构图与光影", builtIn = true, enabled = true)
        val skillB = ChatSkill("multi-character", "多角色互动与坐标编排", "防串色与坐标分区", builtIn = true, enabled = true)
        val renderedSkillPrompt = ChatSkillTool.buildSystemSkillPrompt(
            enabledSkills = listOf(skillA, skillB),
            pinnedBodies = listOf(skillA to "# Tag 规范全文\n分层写标签"),
        )
        assertThat(renderedSkillPrompt).contains("multi-character")
        assertThat(renderedSkillPrompt).contains("load_skill")
        assertThat(renderedSkillPrompt).contains("# Tag 规范全文")
    }

    private fun checkConfirmedBatch() = kotlinx.coroutines.test.runTest {
        val base = GenerationParams.defaultsFor(ModelCatalog.profileOf(ImageModel.V4_5_CURATED))
        val calls = mutableListOf<String>()
        var account = "fake-account"
        var failAt = 2
        var active = true
        var priceChange = 0L
        var beforeRequest: () -> Unit = {}
        val fake = object : ChatImageGenerator {
            override fun currentParams() = base
            override fun authorizationKey() = account
            override suspend fun quote(params: GenerationParams) = ChatImageQuote("预计费用", (if (calls.isEmpty()) 1L else 2L) + priceChange)
            override suspend fun generate(params: GenerationParams, account: String?, beforeSend: suspend () -> Unit, onImage: (ChatImage) -> Unit): List<ChatImage> {
                beforeRequest(); beforeSend()
                calls += params.prompt
                if (calls.size == failAt) throw ChatFailure("TIMEOUT_UNCERTAIN")
                return listOf(ChatImage("image-${calls.size}", "local.png", 64, 64)).onEach(onImage)
            }
        }
        val confirmations = mutableListOf<ChatImagePlan>()
        val saved = mutableListOf<List<ChatImage>>()
        val batch = ChatImageBatch(fake)
        val result = batch.execute((1..3).map { base.copy(prompt = "panel-$it") }, permission = ChatToolPermission.SINGLE_IMAGE,
            confirm = { confirmations += it; assertThat(calls.size).isEqualTo(if (it.changed) 1 else 0); true }, active = { active },
            onProgress = { _, _, _ -> }, onImage = {}, checkpoint = { saved += it })
        assertThat(confirmations).hasSize(2) // Auto-single never authorizes a multi-image plan.
        assertThat(confirmations[0].summary).contains("3 Anlas")
        assertThat(confirmations[1].items).hasSize(2)
        assertThat(confirmations[1].summary).contains("4 Anlas")
        assertThat(calls).containsExactly("panel-1", "panel-2").inOrder()
        assertThat(result.images).hasSize(1)
        assertThat(result.status).isEqualTo("failed")
        assertThat(result.message).contains("TIMEOUT_UNCERTAIN")
        assertThat(saved.first()).hasSize(1)
        assertThat(batch.remaining).isEqualTo(0)
        assertThat(runCatching { batch.execute(listOf(base), ChatToolPermission.SINGLE_IMAGE, { true }, { true }, { _, _, _ -> }, {}, {}) }.isFailure).isTrue()
        assertThat(calls).hasSize(2)

        calls.clear(); failAt = -1
        val cancelled = ChatImageBatch(fake).execute(listOf(base, base), ChatToolPermission.ASK, { false }, { true }, { _, _, _ -> }, {}, {})
        assertThat(cancelled.status).isEqualTo("cancelled"); assertThat(calls).isEmpty()
        val changed = ChatImageBatch(fake).execute(listOf(base, base), ChatToolPermission.ASK, { account = "different"; true }, { true }, { _, _, _ -> }, {}, {})
        assertThat(changed.status).isEqualTo("cancelled"); assertThat(calls).isEmpty()
        val stopped = ChatImageBatch(fake).execute(listOf(base, base), ChatToolPermission.ASK, { true }, { active }, { _, _, _ -> }, { active = false }, {})
        assertThat(stopped.status).isEqualTo("cancelled"); assertThat(stopped.images).hasSize(1); assertThat(calls).hasSize(1)
        calls.clear(); active = true
        val successful = ChatImageBatch(fake)
        val all = successful.execute(List(12) { base }, ChatToolPermission.ASK, { true }, { true }, { _, _, _ -> }, {}, {})
        assertThat(all.images).hasSize(12); assertThat(successful.remaining).isEqualTo(0)
        calls.clear(); beforeRequest = { priceChange = 5 }
        val queued = ChatImageBatch(fake).execute(listOf(base), ChatToolPermission.SINGLE_IMAGE, { true }, { true }, { _, _, _ -> }, {}, {})
        assertThat(queued.message).contains("等待发送期间费用变化")
        assertThat(calls).isEmpty() // A changed quote during gate waiting never reaches the API.
        // FULL authorizes the bounded message, including price changes, without plan dialogs.
        calls.clear(); priceChange = 0; beforeRequest = { priceChange = 5 }; failAt = -1
        val full = ChatImageBatch(fake)
        val fullResult = full.execute(List(12) { base }, ChatToolPermission.FULL,
            { error("FULL must not request confirmation") }, { true }, { _, _, _ -> }, {}, {})
        assertThat(fullResult.images).hasSize(12)
        assertThat(full.remaining).isEqualTo(0)
        assertThat(runCatching { full.execute(listOf(base), ChatToolPermission.FULL, { true }, { true }, { _, _, _ -> }, {}, {}) }.isFailure).isTrue()
        calls.clear(); failAt = 2
        val fullFailed = ChatImageBatch(fake)
        val failedResult = fullFailed.execute(List(3) { base }, ChatToolPermission.FULL,
            { error("FULL must not request confirmation") }, { true }, { _, _, _ -> }, {}, {})
        assertThat(failedResult.status).isEqualTo("failed")
        assertThat(calls).hasSize(2); assertThat(fullFailed.remaining).isEqualTo(0)
        assertThat(Json.decodeFromString<LlmConfig>("{} ").effectiveToolPermission).isEqualTo(ChatToolPermission.ASK)
        assertThat(Json.decodeFromString<LlmConfig>("""{"autoGenerate":true}""").effectiveToolPermission).isEqualTo(ChatToolPermission.SINGLE_IMAGE)

        // OpenAI 生图通过同一张确认卡片流执行，支持单图与多图计划及 USD 预估。
        val openAiBase = net.pocketnai.domain.openai.OpenAiImageParams(
            model = net.pocketnai.domain.openai.OpenAiImageParams.FLARE_26,
            size = "1024x1024",
            quality = "low",
        )
        val openAiPlanItems = ImageChatTools.parseOpenAiPlan(
            ToolCall("oa", "generate_image", """{"images":[{"prompt":"a sunny meadow"},{"prompt":"a starry sky","width":1536,"height":1024,"quality":"medium"}]}"""),
            openAiBase,
        )
        assertThat(openAiPlanItems).hasSize(2)
        assertThat(openAiPlanItems[0].size).isEqualTo("1024x1024")
        assertThat(openAiPlanItems[1].size).isEqualTo("1536x1024")
        assertThat(openAiPlanItems[1].quality).isEqualTo("medium")
        val openAiCalls = mutableListOf<String>()
        val openAiFake = object : ChatImageGenerator {
            override fun currentParams() = base
            override fun openAiParams() = openAiBase
            override fun authorizationKey() = "openai:ok"
            override suspend fun quote(params: GenerationParams) = error("unused")
            override suspend fun generate(params: GenerationParams, account: String?, beforeSend: suspend () -> Unit, onImage: (ChatImage) -> Unit) = error("unused")
            override suspend fun quoteOpenAi(params: net.pocketnai.domain.openai.OpenAiImageParams) =
                ChatImageQuote.fromOpenAi(net.pocketnai.domain.openai.OpenAiImagePricing.estimate(params, 0))
            override suspend fun generateOpenAi(params: net.pocketnai.domain.openai.OpenAiImageParams, account: String?, beforeSend: suspend () -> Unit, onImage: (ChatImage) -> Unit): List<ChatImage> {
                beforeSend()
                openAiCalls += params.prompt
                return listOf(ChatImage("oa-${openAiCalls.size}", "oa.png", 1024, 1024)).onEach(onImage)
            }
        }
        val openAiConfirmed = mutableListOf<ChatImagePlan>()
        val openAiResult = ChatImageBatch(openAiFake).executeOpenAi(
            openAiPlanItems, base, ChatToolPermission.ASK,
            confirm = { openAiConfirmed += it; true }, active = { true },
            onProgress = { _, _, _ -> }, onImage = {}, checkpoint = {},
        )
        assertThat(openAiConfirmed).hasSize(1)
        assertThat(openAiConfirmed.single().summary).contains("OpenAI")
        assertThat(openAiConfirmed.single().items.all { it.openAi != null }).isTrue()
        assertThat(openAiResult.status).isEqualTo("succeeded")
        assertThat(openAiCalls).containsExactly("a sunny meadow", "a starry sky").inOrder()

        // Chat reference image indexing & tool parsing (NovelAI + OpenAI)
        val refConv = ChatConversation(
            id = "c-ref",
            updatedAt = 1L,
            entries = listOf(
                ChatEntry(
                    id = "u1",
                    wire = wireMessage("user", "look"),
                    attachments = listOf(
                        ChatAttachment("a1", "chat-attachments/a1.jpg", "image/jpeg", 512, 512),
                        ChatAttachment("a2", "chat-attachments/v.svg", "image/svg+xml", 512, 512),
                    ),
                ),
                ChatEntry(
                    id = "t1",
                    wire = wireMessage("tool", "{}", "tc1"),
                    images = listOf(
                        ChatImage("g1", "generations/g1.png", 832, 1216),
                        ChatImage("g1-dup", "generations/g1.png", 832, 1216),
                    ),
                ),
            ),
        )
        val availList = refConv.availableReferenceImages()
        assertThat(availList.map { it.refId to it.relativePath }).containsExactly(
            "ref_1" to "chat-attachments/a1.jpg",
            "ref_2" to "generations/g1.png",
        ).inOrder()
        val availMap = availList.associate { it.refId to it.relativePath }

        val naiV45Base = GenerationParams.defaultsFor(ModelCatalog.profileOf(ImageModel.V4_5_FULL))
        val parsedNaiRef = ImageChatTools.parseWithReferences(
            ToolCall(
                "r1", "generate_image",
                """{"prompt":"1girl","negative_prompt":"lowres","img2img_ref":"ref_1","img2img_strength":0.65,"precise_ref":"ref_2","precise_kind":"style"}""",
            ),
            naiV45Base,
            availMap,
        )
        assertThat(parsedNaiRef.references).hasSize(2)
        assertThat(parsedNaiRef.references[0].role).isEqualTo(ReferenceRole.IMG2IMG)
        assertThat(parsedNaiRef.references[0].strength).isWithin(1e-6).of(0.65)
        assertThat(parsedNaiRef.references[1].role).isEqualTo(ReferenceRole.DIRECTOR)
        assertThat(parsedNaiRef.references[1].directorKind).isEqualTo(DirectorReferenceKind.STYLE)

        // V5 accepts precise_ref (including costume) while rejecting vibe_ref; V4.5 rejects costume & precise+vibe together
        val naiV5Base = GenerationParams.defaultsFor(ModelCatalog.profileOf(ImageModel.V5_FULL))
        fun references(json: String, base: GenerationParams = naiV5Base) = ImageChatTools.parseWithReferences(
            ToolCall("refs", "generate_image", """{"prompt":"sky","negative_prompt":"",$json}"""), base, availMap
        ).references
        val multiple = references(""""precise_refs":[{"ref_id":"ref_2","kind":"costume","strength":4.25},{"ref_id":"ref_1","kind":"style","strength":0.25}]""")
        assertThat(multiple.map { it.relativePath }).containsExactly("generations/g1.png", "chat-attachments/a1.jpg").inOrder()
        assertThat(multiple.map { it.strength }).containsExactly(4.25, 0.25).inOrder()
        val vibes = references(""""vibe_refs":[{"ref_id":"ref_1","strength":0.1},{"ref_id":"ref_2","information_extracted":0.4}]""", naiV45Base)
        assertThat(vibes.last().information).isEqualTo(0.4)
        val manyRefs = List(7) { """{"ref_id":"ref_1"}""" }.joinToString(",")
        for (invalid in listOf(
            """"precise_refs":[$manyRefs]""",
            """"precise_refs":[{"ref_id":"ref_2","strength":5.01}]""",
            """"precise_refs":[{"ref_id":"ref_2","fidelity":0.8}]""",
            """"precise_refs":[{"ref_id":"ref_2"}],"vibe_ref":"ref_1"""",
            """"precise_ref":"ref_2","precise_refs":[]""",
            """"img2img_ref":"file:///private"""",
        )) assertThat(runCatching { references(invalid) }.exceptionOrNull()).isInstanceOf(ChatFailure::class.java)
        val parsedV5Outfit = ImageChatTools.parseWithReferences(
            ToolCall("r2", "generate_image", """{"prompt":"1girl","negative_prompt":"","precise_ref":"ref_1","precise_kind":"costume"}"""),
            naiV5Base,
            availMap,
        )
        assertThat(parsedV5Outfit.references.single().directorKind).isEqualTo(DirectorReferenceKind.OUTFIT)
        val parsedV45Normalized = ImageChatTools.parseWithReferences(
            ToolCall("r2b", "generate_image", """{"prompt":"1girl","negative_prompt":"","precise_ref":"ref_1","precise_kind":"character_mainoutfit"}"""),
            naiV45Base,
            availMap,
        )
        assertThat(parsedV45Normalized.references.single().directorKind).isEqualTo(DirectorReferenceKind.CHARACTER)
        assertThat(runCatching {
            ImageChatTools.parseWithReferences(
                ToolCall("r2c", "generate_image", """{"prompt":"1girl","negative_prompt":"","vibe_ref":"ref_1"}"""),
                naiV5Base,
                availMap,
            )
        }.isFailure).isTrue()
        assertThat(runCatching {
            ImageChatTools.parseWithReferences(
                ToolCall("r2d", "generate_image", """{"prompt":"1girl","negative_prompt":"","precise_ref":"ref_1","precise_kind":"costume"}"""),
                naiV45Base,
                availMap,
            )
        }.isFailure).isTrue()
        assertThat(runCatching {
            ImageChatTools.parseWithReferences(
                ToolCall("r3", "generate_image", """{"prompt":"1girl","negative_prompt":"","precise_ref":"ref_1","vibe_ref":"ref_2"}"""),
                naiV45Base,
                availMap,
            )
        }.isFailure).isTrue()

        // OpenAI reference_refs parsing & deduplication
        val parsedOaRef = ImageChatTools.parseOpenAiWithReferences(
            ToolCall("r4", "generate_image", """{"prompt":"edit lighting","reference_refs":["ref_1","ref_2","ref_1"]}"""),
            openAiBase,
            availMap,
        )
        assertThat(parsedOaRef.references.map { it.relativePath }).containsExactly(
            "chat-attachments/a1.jpg",
            "generations/g1.png",
        ).inOrder()

        // ArtistPromptSplitter: canonical artist: extraction & newline combine
        val splitFull = net.pocketnai.domain.prompt.ArtistPromptSplitter.split(
            "1girl, artist:foo, {artist:bar}, 1.2::artist:baz, artist:qux ::, blue sky",
            extractOnlyCompleted = false,
        )
        assertThat(splitFull.extractedAny).isTrue()
        assertThat(splitFull.artistPrompt).isEqualTo("artist:foo, {artist:bar}, 1.2::artist:baz, artist:qux ::")
        assertThat(splitFull.mainPrompt).isEqualTo("1girl, blue sky")
        assertThat(net.pocketnai.domain.prompt.ArtistPromptSplitter.combine(splitFull.artistPrompt, splitFull.mainPrompt))
            .isEqualTo("artist:foo, {artist:bar}, 1.2::artist:baz, artist:qux ::,\n1girl, blue sky")

        // Typing mid-tag (no trailing comma) must not yank the incomplete artist: tag
        val splitTyping = net.pocketnai.domain.prompt.ArtistPromptSplitter.split(
            "1girl, artist:incomplete",
            extractOnlyCompleted = true,
        )
        assertThat(splitTyping.extractedAny).isFalse()
        assertThat(splitTyping.mainPrompt).isEqualTo("1girl, artist:incomplete")
        val splitTypedComma = net.pocketnai.domain.prompt.ArtistPromptSplitter.split(
            "1girl, artist:done, ",
            extractOnlyCompleted = true,
        )
        assertThat(splitTypedComma.extractedAny).isTrue()
        assertThat(splitTypedComma.artistPrompt).isEqualTo("artist:done")
        assertThat(splitTypedComma.mainPrompt).isEqualTo("1girl, ")

        // propose_skill 协议解析：新建自定义、更新已有自定义、覆盖内置、白名单与体积校验、凭据脱敏。
        val existingSkills = listOf(
            ChatSkill("tag-craft", "参考图反推与提示词精修", "内置说明", builtIn = true, enabled = true, customized = false),
            ChatSkill("my-style", "我的画风", "自定义说明", builtIn = false, enabled = true, customized = false),
        )
        val newProposal = ChatSkillTool.parseProposal(
            ToolCall("ps1", "propose_skill", """{"skill_id":"cyber-rain","name":"雨夜霓虹","description":"营造雨夜冷暖光","content":"# 雨夜霓虹\n使用 neon lights"}"""),
            existingSkills,
        )
        assertThat(newProposal.skillId).isEqualTo("cyber-rain")
        assertThat(newProposal.updatingExisting).isFalse()
        assertThat(newProposal.updatingBuiltIn).isFalse()
        val updateCustom = ChatSkillTool.parseProposal(
            ToolCall("ps2", "propose_skill", """{"skill_id":"my-style","name":"我的画风 v2","description":"升级说明","content":"# 新规范\n详细步骤"}"""),
            existingSkills,
        )
        assertThat(updateCustom.updatingExisting).isTrue()
        assertThat(updateCustom.updatingBuiltIn).isFalse()
        val overrideBuiltIn = ChatSkillTool.parseProposal(
            ToolCall("ps3", "propose_skill", """{"skill_id":"tag-craft","name":"自定义 Tag 精修","description":"优先自然语言","content":"# 覆盖内置\n保留角色特征"}"""),
            existingSkills,
        )
        assertThat(overrideBuiltIn.updatingExisting).isTrue()
        assertThat(overrideBuiltIn.updatingBuiltIn).isTrue()
        assertThat(newProposal.copy(body = "key=secret-token-123").redacted("secret-token-123").body)
            .doesNotContain("secret-token-123")
        assertThat(runCatching {
            ChatSkillTool.parseProposal(
                ToolCall("ps4", "propose_skill", """{"skill_id":"../escape","name":"坏 ID","description":"d","content":"c"}"""),
                existingSkills,
            )
        }.isFailure).isTrue()
        assertThat(runCatching {
            ChatSkillTool.parseProposal(
                ToolCall("ps5", "propose_skill", """{"name":"多余字段","description":"d","content":"c","unknown":true}"""),
                existingSkills,
            )
        }.isFailure).isTrue()
        assertThat(runCatching {
            ChatSkillTool.parseProposal(
                ToolCall("ps6", "propose_skill", buildJsonObject {
                    put("name", "过大正文")
                    put("description", "超限测试")
                    put("content", "a".repeat(ChatSkillTool.MAX_SKILL_BYTES + 16))
                }.toString()),
                existingSkills,
            )
        }.isFailure).isTrue()
    }
}
