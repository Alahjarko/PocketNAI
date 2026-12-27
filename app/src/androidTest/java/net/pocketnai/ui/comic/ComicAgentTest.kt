package net.pocketnai.ui.comic

import net.pocketnai.domain.agent.*
import android.graphics.Bitmap
import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*
import net.pocketnai.data.comic.ComicStore
import net.pocketnai.domain.chat.*
import net.pocketnai.domain.comic.*
import net.pocketnai.ui.chat.*
import net.pocketnai.ui.motion.ImageMotionRoot
import org.junit.After
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.UUID

class ComicAgentTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val folder = File(context.cacheDir, UUID.randomUUID().toString()).apply { mkdirs() }
    private val file = File(folder, "page.png")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val store = ComicStore(folder, scope)
    private fun agent() = ComicAgent(store, { file }, { true })
    @After fun cleanup() {
        scope.cancel()
        folder.deleteRecursively()
    }

    private fun reviewArt() {
        val bitmap = Bitmap.createBitmap(832, 1216, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.LTGRAY)
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    @Test fun persistedChatPermissionsApplyToToolsWithoutAnApprovalCard() {
        reviewArt()
        val fixture = ChatAgentAcceptance(context, file, comic = ::agent)
        val vm = fixture.viewModel
        try {
            compose.waitUntil(8000) { vm.state.value.current != null && store.books.value != null }
            val book = ComicBook("授权测试", pages = listOf(ComicPage(fullArt = "page.png")))
            store.save(book)
            var round = 0
            fixture.onReply = { messages, tools ->
                check("data:image" !in messages.toString())
                fun result() = Json.parseToJsonElement(messages.last().string("content")!!).jsonObject
                fun tool(name: String, args: String) = buildJsonObject {
                    put("role", "assistant")
                    put("tool_calls", buildJsonArray { add(buildJsonObject {
                        put("id", "grant-$round"); put("type", "function")
                        put("function", buildJsonObject { put("name", name); put("arguments", args) })
                    }) })
                }
                when (round++) {
                    0 -> tool(AgentTools.GET_CAPABILITIES, "{}")
                    1 -> {
                        check(result()["vision_review_enabled"] == JsonPrimitive(false))
                        check(result().getValue("shared_comics").jsonArray.single().jsonObject.string("access") == "read")
                        check(result().getValue("server_tools").jsonArray.size == tools.size)
                        tool(AgentTools.READ_COMIC, """{"page":1}""")
                    }
                    2 -> {
                        check(result().string("review") == "text_only")
                        tool(AgentTools.LETTER_COMIC_PAGE, """{"book_id":"${book.id}","page":1,
                            "revision":${result()["revision"]},"letters":[{"text":"风","x":0.5,"y":0.3}]}""")
                    }
                    3 -> {
                        check(result().string("message") == "该作品当前为只读权限，请在权限设置中切换为可编辑")
                        tool(AgentTools.INSPECT_IMAGE, """{"ref_id":"ref_1"}""")
                    }
                    else -> {
                        check(result().string("message") == "已关闭看图审图权限，请在权限设置中开启")
                        wireMessage("assistant", "仅查看文字")
                    }
                }
            }
            compose.runOnUiThread {
                check(vm.setComicAccess(book.id, ComicAccessLevel.READ))
                check(vm.setVisionReviewEnabled(false))
                check(fixture.savedConfig().comicAccess[book.id] == ComicAccessLevel.READ)
                check(!fixture.savedConfig().visionReviewEnabled)
                vm.selectComics(listOf(book.id))
                vm.send("核对漫画授权")
                check(!vm.setVisionReviewEnabled(true))
            }
            compose.waitUntil(10000) { !vm.state.value.busy }
            check(round == 5 && fixture.generated == 0 && store.books.value!!.single() == book)
            compose.runOnUiThread {
                check(vm.setComicAccess(book.id, ComicAccessLevel.NONE))
                check(fixture.savedConfig().comicAccess.isEmpty())
            }
        } finally { fixture.close() }
    }

    @Test fun linkedBookGrantsAndVisionAreIndependent() = runBlocking {
        reviewArt()
        val agent = agent()
        agent.ready()
        val book = ComicBook("测试", pages = listOf(ComicPage(fullArt = "old.png")))
        store.save(book)
        val chat = ChatConversation("test", updatedAt = 0, entries = listOf(
            ChatEntry("t", wireMessage("tool", ""), comicBookId = book.id,
                images = listOf(ChatImage("id", "new.png", 832, 1216)))))
        fun call(name: String, args: String) = ToolCall("test", name, args)
        suspend fun run(name: String, args: String): JsonObject {
            val reply = agent.handle(call(name, args), chat) { _, _ -> error("unexpected approval") }
            return Json.parseToJsonElement(reply.second).jsonObject
        }
        agent.permissions = AgentPermissionsSnapshot(comicAccess = mapOf(book.id to ComicAccessLevel.READ))
        check(run(ComicTools.READ, "{}").string("review") == "text_only")
        val page = run(ComicTools.READ, """{"page":1}""")
        check(page.string("review") == "preview_attached" && agent.takePreviews().isNotEmpty())
        val letter = """{"book_id":"${book.id}","page":1,"revision":${page["revision"]},"letters":[{"text":"晴","x":0.5,"y":0.3}]}"""
        suspend fun denied(action: suspend () -> Unit) {
            val error = runCatching { action() }.exceptionOrNull()
            check(error is ChatFailure && error.userMessage == "该作品当前为只读权限，请在权限设置中切换为可编辑")
        }
        denied { run(ComicTools.LETTER, letter) }
        denied { agent.project(call(AgentTools.MUTATE_COMIC, """{"action":"delete_page","page":1}"""), chat) }
        val append = call(AgentTools.CREATE_OR_APPEND_COMIC, """{"book_id":"${book.id}","pages":[{"ref_ids":["ref_1"]}]}""")
        denied { agent.assemble(append, chat) }
        denied { agent.generationPlan(call(ComicTools.GENERATE, """{"pages":[{"scenes":["rain"]}]}"""),
            chat, ComicMode.Page, Layout.Free, "novelai") }
        agent.permissions = AgentPermissionsSnapshot(comicAccess = mapOf(book.id to ComicAccessLevel.EDIT), visionReviewEnabled = false)
        val written = run(ComicTools.LETTER, letter)
        check(written.string("review") == "text_only" && agent.takePreviews().isEmpty())
        val layer = written.getValue("letters").jsonArray.single().jsonObject
        check(layer.string("kind") == "speech")
        val swapped = run(AgentTools.MUTATE_COMIC, """{"action":"replace_art","page":1,"ref_id":"ref_1",
            "revision":${written["revision"]},"book_revision":${written["book_revision"]}}""")
        check(swapped.string("review") == "text_only" && agent.takePreviews().isEmpty())
        run(ComicTools.LETTER, """{"book_id":"${book.id}","page":1,"revision":${swapped["revision"]},"remove_ids":[${layer["id"]}]}""")
        check(store.books.value!!.single().pages.single().letters.isEmpty())
        agent.assemble(append, chat)
        check(store.books.value!!.single().pages.size == 2)
        val attached = chat.copy(entries = chat.entries + ChatEntry("u", wireMessage("user", ""),
            attachments = listOf(ChatAttachment("a", "attached.png", "image/png", 832, 1216))))
        val assembled = agent.assemble(call(AgentTools.CREATE_OR_APPEND_COMIC,
            """{"title":"附件","pages":[{"ref_ids":["ref_2"]}]}"""), attached)
        check(store.books.value!!.single { it.id == assembled.bookId }.pages.single().fullArt == "attached.png")
        check(agent.usesArtwork("attached.png") && !agent.usesArtwork("unrelated.png"))
        val failure = runCatching { agent.inspectImage(ReviewTools.source(chat, "ref_1"), null, approved = true) }.exceptionOrNull()
        check(failure is ChatFailure && failure.userMessage == "已关闭看图审图权限，请在权限设置中开启")
        val fallback = agent().also { it.permissions = AgentPermissionsSnapshot(visionReviewEnabled = false) }
        var asked = false
        check(runCatching { fallback.assemble(append, chat) { title, pages ->
            asked = title == book.title && pages == 1
            false
        } }.exceptionOrNull() is ChatFailure)
        check(asked && store.books.value!!.single { it.id == book.id }.pages.size == 2)
        val open = agent.generationPlan(call(ComicTools.GENERATE,
            """{"new_book":true,"pages":[{"scenes":["clouds"],"quality":"medium"}]}"""),
            chat, ComicMode.Page, Layout.Free, "openai")
        check(open.provider == "openai" && open.rows().single().string("quality") == "medium")
        asked = false
        val text = fallback.handle(call(ComicTools.READ, """{"page":1}"""), chat) { _, _ -> asked = true; ComicReview.Vision }
        check(asked && "text_only" in text.second && fallback.takePreviews().isEmpty())
    }

    @Test fun externalComicEditsAreScopedAndRevisionChecked() = runBlocking {
        reviewArt()
        agent().ready()
        val book = ComicBook("共享", pages = listOf(ComicPage(fullArt = "page.png")))
        store.save(book)
        fun session(grant: net.pocketnai.data.mcp.McpBookGrant) =
            net.pocketnai.data.mcp.McpComicSession(book.id, grant, agent())
        val readGrant = net.pocketnai.data.mcp.McpBookGrant.editable().copy(level = ComicAccessLevel.READ)
        val editGrant = net.pocketnai.data.mcp.McpBookGrant(level = ComicAccessLevel.EDIT)
        check(session(readGrant).let { !it.append && !it.lettering && !it.arrange && !it.pageChanges })
        check(session(editGrant).let { it.append && it.lettering && it.arrange && it.pageChanges })
        check(session(net.pocketnai.data.mcp.McpBookGrant(append = true)).let {
            it.append && !it.lettering && !it.arrange && !it.pageChanges
        })
        val view = net.pocketnai.data.mcp.McpComicSession(book.id, false, agent())
        val edit = net.pocketnai.data.mcp.McpComicSession(book.id, true, agent())
        val args = buildJsonObject { put("book_id", book.id); put("page", 1) }
        check(runCatching { view.call(ComicTools.READ, JsonObject(args + ("book_id" to JsonPrimitive("other")))) { true } }.isFailure)
        check(runCatching { view.call(ComicTools.LETTER, args) { true } }.isFailure)
        val page = edit.call(ComicTools.READ, args) { true }
        val data = page.getValue("structuredContent").jsonObject
        check(data.getValue("image_order").jsonArray.size == 1 && "page.png" !in page.toString())
        val zoom = JsonObject(args + ("region" to Json.parseToJsonElement("""{"left":0.3,"top":0.5,"right":0.7,"bottom":0.9}""")))
        val detail = edit.call(ComicTools.READ, zoom) { true }.getValue("structuredContent").jsonObject
        check(detail["revision"] == data["revision"] && detail.getValue("image_order").jsonArray.size == 2)
        val letter = JsonObject(args + ("revision" to data.getValue("revision")) +
            ("letters" to Json.parseToJsonElement("""[{"text":"晴","kind":"caption","x":0.5,"y":0.35}]""")))
        var checks = 0
        check(runCatching { edit.call(ComicTools.LETTER, letter) { ++checks == 1 } }.isFailure)
        check(store.books.value!!.single().pages.single().letters.isEmpty())
        val result = edit.call(ComicTools.LETTER, letter) { true }
        check(result.getValue("content").jsonArray.size == 4)
        check(runCatching { edit.call(ComicTools.LETTER, letter) { true } }.isFailure)
        check(store.books.value!!.single().pages.single().letters.single().text == "晴")
    }

    @Test fun reviewZoomCompareRevisionAndBoundedMemory() = runBlocking {
        reviewArt()
        val agent = agent()
        agent.ready()
        val book = ComicBook("海", pages = listOf(ComicPage(fullArt = "page.png")))
        store.save(book)
        val chat = ChatConversation("1", updatedAt = 1, entries = listOf(ChatEntry("1", wireMessage("tool", ""), comicBookId = book.id)))
        val read = ToolCall("r", ComicTools.READ, """{"book_id":"${book.id}","page":1}""")
        val zoom = ToolCall("z", ComicTools.READ, """{"book_id":"${book.id}","page":1,"region":{"left":0.2,"top":0.1,"right":0.5,"bottom":0.3}}""")
        val textOnly = agent()
        textOnly.handle(read, chat) { _, _ -> ComicReview.Text }
        check(runCatching { textOnly.handle(zoom, chat) { _, _ -> error("twice") } }.exceptionOrNull() is ChatFailure)
        check(textOnly.takePreviews().isEmpty())
        var approvals = 0
        suspend fun handle(call: ToolCall): JsonObject {
            val data = agent.handle(call, chat) { _, _ -> approvals++; ComicReview.Vision }.second
            return Json.parseToJsonElement(data).jsonObject
        }
        suspend fun proof() = agent.takePreviews().single().getValue("content").jsonArray
        var token = handle(read).string("revision")!!
        check(proof().size == 2)
        check(handle(zoom).string("revision") == token)
        val zoomed = proof()
        check(zoomed.size == 3)
        val bytes = android.util.Base64.decode(zoomed.last().jsonObject.getValue("image_url").jsonObject.string("url")!!.substringAfter(','), 0)
        val crop = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        check(crop.width in 498..501 && crop.height in 485..489)
        crop.recycle()
        fun edit(n: Int) = ToolCall("e$n", ComicTools.LETTER,
            """{"book_id":"${book.id}","page":1,"revision":"$token","letters":[{"text":"晴$n","kind":"caption","x":0.5,"y":${0.2 * n}}]}""")
        for (n in 1..3) {
            val response = handle(edit(n))
            token = response.string("revision")!!
            check(response.string("corrections_left") == (3 - n).toString())
            val images = proof()
            check(images.size == 4 && images[2] != images[3])
            check(images.first().jsonObject.string("text")!!.contains("修改前"))
        }
        check(runCatching { handle(edit(4)) }.exceptionOrNull() is ChatFailure)
        check(proof().size == 2)
        check(agent.takePreviews().isEmpty())
        check(approvals == 1)
        check(store.books.value!!.single().pages.single().letters.size == 3)
    }

    @Test fun verifyGeneratedImagesRequireConsentAndRecheckProtection() = runBlocking {
        reviewArt()
        var safe = true
        val reader = ComicAgent(store, { file }) { safe }
        val ref = ChatReferenceCandidate("ref_1", "art", "generated")
        check(runCatching { reader.inspectImage(ref, null) { false } }.exceptionOrNull() is ChatFailure)
        check(reader.takePreviews().isEmpty())
        val allowed = ComicAgent(store, { file }) { safe }
        allowed.inspectImage(ref, null) { true }
        check(allowed.takePreviews().single().toString().contains("ref_1"))
        allowed.inspectImage(ref, Area(.3f, .2f, .6f, .4f)) { error("duplicate permission") }
        safe = false
        check(runCatching { allowed.takePreviews() }.exceptionOrNull() is ChatFailure)
        check(allowed.takePreviews().isEmpty())
    }

    @Test fun repairRequiresCardAndMissingProofNeverRetries() {
        reviewArt()
        val fixture = ChatAgentAcceptance(context, file, comic = ::agent)
        fixture.pictureSize = 832 to 1216
        val vm = fixture.viewModel
        try {
            compose.waitUntil(8000) { vm.state.value.current != null }
            var step = 0
            fixture.onReply = { messages, _ ->
                val turn = step++
                val name = when (turn) {
                    0 -> "generate_image"
                    2 -> "inpaint_image"
                    4 -> "generate_image"
                    else -> null
                }
                if (name != null) {
                    val args = when (name) {
                        "inpaint_image" -> """{"prompt":"island","negative_prompt":"","ref_id":"ref_1","region":{"left":0.1,"top":0.2,"right":0.4,"bottom":0.6}}"""
                        else -> """{"prompt":"island","negative_prompt":""}"""
                    }
                    buildJsonObject {
                        put("role", "assistant")
                        put("tool_calls", buildJsonArray { add(buildJsonObject {
                            put("id", "m$turn"); put("type", "function")
                            put("function", buildJsonObject { put("name", name); put("arguments", args) })
                        }) })
                    }
                } else {
                    if (turn == 3) check(messages.last().getValue("content").jsonArray.size == 4)
                    if (turn == 5) check("校样不可用" in messages.toString() && "data:image" !in messages.toString())
                    wireMessage("assistant", "完成")
                }
            }
            for (i in 0..2) {
                compose.runOnUiThread {
                    if (i == 2) check(vm.saveConfig(vm.config.value.copy(toolPermission = ChatToolPermission.ASK), ""))
                    vm.send(listOf("画海岛","重绘右上角","再画天空")[i])
                }
                if (i > 0) {
                    compose.waitUntil(8000) { vm.state.value.pending != null || !vm.state.value.busy }
                    val pending = checkNotNull(vm.state.value.pending)
                    check((pending.region != null) == (i == 1) && fixture.generated == i)
                    if (i == 2) file.writeText("invalid sample")
                    compose.runOnUiThread { vm.confirmImage(pending.callId, true, true) }
                }
                compose.waitUntil(10000) { !vm.state.value.busy }
                assertThat(vm.state.value.error).isNull()
            }
            check(step == 6 && fixture.generated == 3 && fixture.masked == 1)
        } finally { fixture.close() }
    }

    @Test fun reviewOptInResetsForEveryPlan() {
        var checked = false
        var plan by mutableStateOf(ChatImagePlan(listOf(ChatPlannedImage(
            net.pocketnai.domain.model.GenerationParams.defaultsFor(net.pocketnai.domain.model.ModelCatalog.defaultProfile()),
            ChatImageQuote("预计 1 Anlas", 1)))))
        compose.setContent {
            MaterialTheme {
                ChatImagePlanCard(plan, { checked = false }, {}, { _, _ -> },
                    reviewModel = "offline", onConfirmReview = { checked = true })
            }
        }
        compose.onNodeWithTag("review-result").assertIsOff().performClick()
        compose.onNodeWithTag("chat-confirm-image").performClick()
        compose.runOnIdle { check(checked); plan = plan.copy(changed = true) }
        compose.onNodeWithTag("review-result").assertIsOff()
        compose.onNodeWithTag("chat-confirm-image").performClick()
        compose.runOnIdle { check(!checked) }
    }

    @Test fun generatorChecksResultOnlyWhenSelected() {
        reviewArt()
        val fixture = ChatAgentAcceptance(context, file, comic = ::agent)
        val vm = fixture.viewModel
        try {
            compose.waitUntil(8000) { vm.state.value.current != null }
            var step = 0
            fixture.onReply = { messages, tools ->
                check(ReviewTools.IMAGE in tools.toString() && ReviewTools.INPAINT in tools.toString())
                if (step++ % 2 == 0) {
                    val args = """{"prompt":"island","negative_prompt":""}"""
                    buildJsonObject {
                        put("role", "assistant")
                        put("tool_calls", buildJsonArray { add(buildJsonObject {
                            put("id", "c$step")
                            put("type", "function")
                            put("function", buildJsonObject { put("name", "generate_image"); put("arguments", args) })
                        }) })
                    }
                } else {
                    check(("data:image/jpeg" in messages.toString()) == (step == 4))
                    wireMessage("assistant", "完成")
                }
            }
            compose.runOnUiThread { check(vm.saveConfig(vm.config.value.copy(toolPermission = ChatToolPermission.ASK), "")) }
            for (inspect in listOf(false, true)) {
                compose.runOnUiThread { vm.send("画海岛") }
                compose.waitUntil(10000) { vm.state.value.pending != null || !vm.state.value.busy }
                val pending = checkNotNull(vm.state.value.pending)
                check(pending.reviewModel != null)
                compose.runOnUiThread { vm.confirmImage(pending.callId, true, inspect) }
                compose.waitUntil(10000) { !vm.state.value.busy }
                assertThat(vm.state.value.error).isNull()
            }
            check(step == 4 && fixture.generated == 2)
            assertThat(fixture.savedChat().entries.toString()).doesNotContain("base64")
        } finally { fixture.close() }
    }

    @Test fun rectangularMaskOnlyPaintsApprovedRegion() {
        val files = net.pocketnai.data.files.GenerationFileStore(context)
        val processor = net.pocketnai.data.image.MaskImageProcessor(context, files)
        val original = net.pocketnai.domain.model.ReferenceImage("a", net.pocketnai.domain.model.ReferenceRole.IMG2IMG,
            0, "original", 832, 1216, 100L, "b", 0L)
        val refs = processor.forChat(original, Area(.25f, .25f, .75f, .75f), 832, 1216)
        val mask = android.graphics.BitmapFactory.decodeFile(files.resolve(refs.last().relativePath).path)
        try {
            check(mask.getPixel(416, 608) == Color.WHITE)
            check(mask.getPixel(12, 24) == Color.BLACK)
            check(mask.width == 832 && mask.height == 1216)
        } finally { mask.recycle() }
    }

    @Test fun shortConfirmationKeepsComicToolsBeforeAnyProjectExists() {
        val fixture = ChatAgentAcceptance(context, file, comic = ::agent)
        val vm = fixture.viewModel
        try {
            val gemini = mutableListOf<List<String>>()
            val compatible = mutableListOf<List<String>>()
            val advertised = mutableListOf<Boolean>()
            fixture.onReply = { messages, tools ->
                val google = GeminiProtocol.request(LlmConfig(model = "gemini-4-helium", dialect = LlmDialect.GEMINI), messages, tools)
                gemini += google.getValue("tools").jsonArray.single().jsonObject.getValue("functionDeclarations")
                    .jsonArray.map { it.jsonObject.getValue("name").jsonPrimitive.content }
                val open = ChatProtocol.request(LlmConfig(model = "offline", dialect = LlmDialect.OPENAI_COMPATIBLE), messages, tools)
                compatible += open.getValue("tools").jsonArray.map {
                    it.jsonObject.getValue("function").jsonObject.getValue("name").jsonPrimitive.content
                }
                advertised += ComicTools.GENERATE in messages.first().string("content").orEmpty()
                if (gemini.size == 2 && ComicTools.GENERATE in gemini.last()) {
                    buildJsonObject {
                        put("role", "assistant")
                        put("tool_calls", buildJsonArray { add(buildJsonObject {
                            put("id", "continue"); put("type", "function")
                            put("function", buildJsonObject {
                                put("name", ComicTools.GENERATE)
                                put("arguments", """{"title":"雨","style":"ink","pages":[{"scenes":["rain","sun"],"negative_prompt":"blur"}]}""")
                            })
                        }) })
                    }
                } else wireMessage("assistant", "好的")
            }
            compose.waitUntil(8000) { vm.state.value.current != null }
            fun send(text: String) {
                compose.runOnUiThread { vm.send(text) }
                compose.waitUntil(10000) { !vm.state.value.busy }
                assertThat(vm.state.value.error).isNull()
            }
            send("先设计一页漫画，等我确认再画")
            assertThat(fixture.generated).isEqualTo(0)
            assertThat(vm.state.value.pinnedSkillIds).isEmpty()
            compose.runOnUiThread { check(vm.savePreferences(vm.config.value.copy(toolPermission = ChatToolPermission.FULL))) }
            send("可以，开始吧")
            val expected = listOf(ComicTools.GENERATE, ComicTools.READ, ComicTools.LETTER, AgentTools.MUTATE_COMIC, ComicTools.RESUME, ComicProjectTools.LIST, AgentTools.CREATE_OR_APPEND_COMIC)
            assertThat(gemini[1]).containsAtLeastElementsIn(expected)
            assertThat(gemini).isEqualTo(compatible)
            assertThat(gemini).hasSize(3)
            for (names in gemini) assertThat(names.filter { it in expected }).containsExactlyElementsIn(expected)
            assertThat(advertised).doesNotContain(false)
            assertThat(fixture.generated).isEqualTo(1)
            assertThat(store.books.value!!.single().title).isEqualTo("雨")
        } finally { fixture.close() }
    }

    @Test fun disabledComicSkillDoesNotAdvertiseMissingTools() {
        val fixture = ChatAgentAcceptance(context, file, comic = ::agent)
        val vm = fixture.viewModel
        try {
            compose.waitUntil(8000) { vm.state.value.current != null }
            val prompts = mutableListOf<String>()
            fixture.onReply = { messages, tools ->
                prompts += messages.first().string("content").orEmpty() + tools.toString()
                wireMessage("assistant", "好的")
            }
            compose.runOnUiThread {
                check(vm.setSkillEnabled(ComicTools.SKILL, false))
                vm.send("能做漫画吗？")
            }
            compose.waitUntil(8000) { !vm.state.value.busy }
            assertThat(vm.state.value.error).isNull()
            for (name in listOf(ComicTools.GENERATE, ComicTools.READ, ComicTools.LETTER, AgentTools.MUTATE_COMIC, ComicTools.RESUME, ComicProjectTools.LIST, AgentTools.CREATE_OR_APPEND_COMIC))
                assertThat(prompts.single()).doesNotContain(name)
            assertThat(fixture.generated).isEqualTo(0)
        } finally { fixture.close() }
    }

    @Test fun chooseModeGenerateReviewAndReopenFromChat() {
        val source = Bitmap.createBitmap(832, 1216, Bitmap.Config.ARGB_8888)
        source.eraseColor(Color.CYAN)
        file.outputStream().use { source.compress(Bitmap.CompressFormat.PNG, 100, it) }
        source.recycle()
        val fixture = ChatAgentAcceptance(context, file, comic = ::agent)
        try {
            var opened = ""
            var sheet by mutableStateOf(true)
            val vm = fixture.viewModel
            compose.setContent {
                MaterialTheme {
                    ImageMotionRoot {
                        if (sheet) ChatSkillsSheet(vm) { sheet = false }
                        else ChatScreen(vm, { file }, { _, _ -> }, { opened = it })
                    }
                }
            }
            compose.waitUntil(8000) { vm.state.value.current != null }
            compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasTestTag("comic-mode-Panels"))
            compose.onNodeWithTag("comic-mode-Panels").performScrollTo().performClick()
            compose.waitUntil { fixture.savedMode() == ComicMode.Panels }
            compose.onNodeWithTag("comic-mode-Page").performClick()
            compose.waitUntil { fixture.savedMode() == ComicMode.Page }
            compose.onNodeWithTag("comic-layout-Free").performScrollTo().assertIsSelected()
            compose.onNodeWithTag("comic-layout-Pair").performClick()
            compose.waitUntil { fixture.savedLayout() == Layout.Pair }
            compose.onNodeWithTag("comic-layout-Free").performClick()
            compose.waitUntil { fixture.savedLayout() == Layout.Free }
            val previews = mutableListOf<String>()
            var step = 0
            fixture.onReply = { messages, tools ->
                val data = messages.lastOrNull { it.string("role") == "tool" }?.string("content")?.let { Json.parseToJsonElement(it).jsonObject }
                val id = data?.string("book_id")
                val token = data?.string("revision")
                val content = messages.last()["content"]
                if (content is JsonArray) previews += content.last().jsonObject.getValue("image_url").jsonObject.string("url")!!
                fun call(name: String, args: String) = buildJsonObject {
                    put("role", "assistant")
                    put("tool_calls", buildJsonArray { add(buildJsonObject {
                        put("id", "step-$step"); put("type", "function")
                        put("function", buildJsonObject { put("name", name); put("arguments", args) })
                    }) })
                }
                when (step++) {
                    0 -> {
                        check("整页生成" in messages.first().toString() && "generate_comic_pages" in tools.toString() && "composition" in tools.toString())
                        call(ComicTools.GENERATE, """{"title":"风","style":"ink","pages":[{"layout":"free","composition":"diagonal insets","scenes":["sea","sky","wind","gull","wave"],"negative_prompt":"lowres"}]}""")
                    }
                    1 -> call(ComicTools.READ, """{"book_id":"$id","page":1}""")
                    2 -> {
                        check(checkNotNull(data).string("composition") == "diagonal insets")
                        check(data.getValue("scenes").jsonArray.size == 5)
                        call(ComicTools.LETTER, """{"book_id":"$id","page":1,"revision":"$token","letters":[{"text":"起风了。","kind":"speech","x":0.25,"y":0.1,"tail":"up_left"}]}""")
                    }
                    else -> wireMessage("assistant", "已完成")
                }
            }
            compose.runOnUiThread {
                sheet = false
                check(vm.savePreferences(vm.config.value.copy(toolPermission = ChatToolPermission.FULL)))
                vm.send("请制作带斜切插格的漫画并排字")
            }
            compose.waitUntil(12000) { vm.state.value.pendingComic != null || !vm.state.value.busy }
            assertThat(vm.state.value.error).isNull()
            assertThat(vm.state.value.pendingComic).isNotNull()
            compose.onNodeWithTag("chat-messages").performScrollToNode(hasTestTag("comic-approve"))
            compose.onNodeWithTag("comic-approve").performClick()
            compose.waitUntil(15000) { !vm.state.value.busy }
            assertThat(vm.state.value.error).isNull()
            assertThat(previews).hasSize(2)
            assertThat(previews[0]).startsWith("data:image/jpeg;base64,")
            assertThat(previews[0]).isNotEqualTo(previews[1])
            assertThat(fixture.generated).isEqualTo(1)
            val book = store.books.value!!.single()
            assertThat(book.pages.single().letters.single().tail).isEqualTo(Tail.up_left)
            assertThat(fixture.savedChat().entries.toString()).doesNotContain("base64")
            assertThat(fixture.savedChat().entries.mapNotNull { it.comicBookId }.distinct()).containsExactly(book.id)
            compose.onNodeWithTag("chat-messages").performScrollToNode(hasTestTag("open-comic"))
            compose.onNodeWithTag("open-comic").performClick()
            assertThat(opened).isEqualTo(book.id)
        } finally { fixture.close() }
    }

    @Test fun panelPreferenceAsksForTheWholePlanAndCancellationSpendsNothing() {
        val fixture = ChatAgentAcceptance(context, file, comic = ::agent)
        val vm = fixture.viewModel
        try {
            var sent = false
            fixture.onReply = { _, tools ->
                if (sent) wireMessage("assistant", "已处理") else {
                    sent = true
                    check("逐格拼页" in tools.toString())
                    buildJsonObject {
                        put("role", "assistant")
                        put("tool_calls", buildJsonArray { add(buildJsonObject {
                            put("id", UUID.randomUUID().toString()); put("type", "function")
                            put("function", buildJsonObject {
                                put("name", ComicTools.GENERATE)
                                put("arguments", """{"title":"灯塔","style":"ink","pages":[{"layout":"pair","scenes":["wave","light"],"negative_prompt":"lowres"}]}""")
                            })
                        }) })
                    }
                }
            }
            compose.waitUntil(8000) { vm.state.value.current != null }
            for (approve in listOf(false, true)) {
                sent = false
                compose.runOnUiThread {
                    vm.selectComicMode(ComicMode.Panels)
                    vm.send("生成两格漫画")
                }
                compose.waitUntil(8000) { vm.state.value.pending != null || !vm.state.value.busy }
                val card = checkNotNull(vm.state.value.pending) { vm.state.value.error.orEmpty() }
                assertThat(card.comicTitle).isEqualTo("灯塔 · 逐格拼页 · 1 页")
                assertThat(card.plan.items).hasSize(2)
                assertThat(fixture.generated).isEqualTo(0)
                compose.runOnUiThread { vm.confirmImage(card.callId, approve) }
                compose.waitUntil(10000) { !vm.state.value.busy }
                assertThat(vm.state.value.error).isNull()
                if (!approve) {
                    assertThat(store.books.value).isEmpty()
                    assertThat(fixture.generated).isEqualTo(0)
                }
            }
            assertThat(fixture.generated).isEqualTo(2)
            val page = store.books.value!!.single().pages.single()
            assertThat(page.frames).hasSize(2)
            assertThat(page.paths).containsExactly(file.path, file.path)
            assertThat(page.fullArt).isNull()
        } finally { fixture.close() }
    }

    @Test fun permissionsTextOnlyCollisionAndConcurrentEdits() = runBlocking {
        val agent = agent()
        agent.ready()
        val book = ComicBook("海", pages = listOf(ComicPage(fullArt = "page.png")))
        store.save(book)
        val chat = ChatConversation("1", updatedAt = 1, entries = listOf(ChatEntry("1", wireMessage("tool", ""), comicBookId = book.id)))
        val read = ToolCall("r", ComicTools.READ, """{"book_id":"${book.id}","page":1}""")
        suspend fun reject(block: suspend () -> Unit) {
            assertThat(runCatching { block() }.exceptionOrNull()).isInstanceOf(ChatFailure::class.java)
        }
        reject { agent.handle(read, chat.copy(entries = emptyList())) { _, _ -> error("no access") } }
        reject { agent().handle(read, chat) { _, _ -> ComicReview.Cancel } }
        reject { ComicAgent(store, { file }, { false }).handle(read, chat) { _, _ -> ComicReview.Vision } }
        val info = agent.handle(read, chat) { _, _ -> ComicReview.Text }.second
        assertThat(info).contains("text_only")
        fun edit(data: String): ToolCall {
            val token = Json.parseToJsonElement(data).jsonObject.string("revision")
            return ToolCall("e", ComicTools.LETTER, """{"book_id":"${book.id}","page":1,"revision":"$token","letters":[
                {"text":"天亮","kind":"caption","x":0.5,"y":0.15},
                {"text":"嗯？","kind":"thought","x":0.5,"y":0.15}],
                "avoid":[{"left":0.1,"top":0.25,"right":0.9,"bottom":0.7}]}""")
        }
        val proof = agent.handle(edit(info), chat) { _, _ -> error("repeated approval") }.second
        val page = store.books.value!!.single().pages.single()
        assertThat(page.letters).hasSize(2)
        val areas = page.letters.map { LetterShape(it).bounds(it.x, it.y) }
        assertThat(areas.first().intersects(areas.last())).isFalse()
        assertThat(areas.all { it.bottom < .25f }).isTrue()
        assertThat(agent.takePreviews()).isEmpty()
        reject { agent.handle(edit(info), chat) { _, _ -> error("stale") } }
        val layerId = page.letters.last().id
        val revision = Json.parseToJsonElement(proof).jsonObject.string("revision")
        val patch = ToolCall("p", ComicTools.LETTER, """{"book_id":"${book.id}","page":1,"revision":"$revision","letters":[
          {"id":"$layerId","text":"听到了","kind":"thought","x":0.8,"y":0.75,"tail":"up_right"}]}""")
        val revised = agent.handle(patch, chat) { _, _ -> error("repeated approval") }.second
        val adjusted = store.books.value!!.single().pages.single()
        assertThat(adjusted.letters.first()).isEqualTo(page.letters.first())
        assertThat(adjusted.letters.last().id).isEqualTo(layerId)
        assertThat(adjusted.letters.last().text).isEqualTo("听到了")
        assertThat(adjusted.letters.last().tail).isEqualTo(Tail.up_right)
        val manual = page.copy(letters = listOf(Letter("手动修改")))
        store.save(book.edit(manual))
        reject { agent.handle(edit(revised), chat) { _, _ -> error("changed") } }
        assertThat(store.books.value!!.single().pages.single()).isEqualTo(manual)
    }

    @Test fun changeArtCardUsesExistingRefAndKeepsLetteringAcrossTurns() {
        val bitmap = Bitmap.createBitmap(160, 240, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.CYAN)
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        val fixture = ChatAgentAcceptance(context, file, comic = ::agent)
        try {
            val vm = fixture.viewModel
            compose.setContent { MaterialTheme { ImageMotionRoot { ChatScreen(vm, { file }, { _, _ -> }) } } }
            compose.waitUntil(8000) { vm.state.value.current != null }
            var step = 0
            var bookId = ""
            fixture.onReply = { messages, tools ->
                check(AgentTools.MUTATE_COMIC in tools.toString())
                fun call(name: String, args: String) = buildJsonObject {
                    put("role", "assistant")
                    put("tool_calls", buildJsonArray { add(buildJsonObject {
                        put("id", "swap-$step"); put("type", "function")
                        put("function", buildJsonObject { put("name", name); put("arguments", args) })
                    }) })
                }
                fun result() = Json.parseToJsonElement(messages.last { it.string("role") == "tool" }.string("content")!!).jsonObject
                when (step++) {
                    0 -> call(ComicTools.GENERATE, """{"title":"海","style":"ink","pages":[{"scenes":["sunset"],"negative_prompt":"blur"}]}""")
                    1 -> {
                        bookId = result().string("book_id")!!
                        wireMessage("assistant", "已创建")
                    }
                    2 -> call(ComicTools.READ, """{"book_id":"$bookId","page":1}""")
                    3 -> call(AgentTools.MUTATE_COMIC, """{"action":"replace_art","book_revision":"${result().string("book_revision")}","book_id":"$bookId","page":1,"revision":"${result().string("revision")}","ref_id":"ref_1"}""")
                    4 -> {
                        check(result().string("ref_id") == "ref_1")
                        check(result().getValue("letters").jsonArray.size == 1)
                        call(ComicTools.LETTER, """{"book_id":"$bookId","page":1,"revision":"${result().string("revision")}","letters":[{"text":"风","kind":"caption","x":0.3,"y":0.7}]}""")
                    }
                    5 -> wireMessage("assistant", "已替换")
                    else -> {
                        check(messages.none { it.string("content")?.contains("revision") == true && it.string("role") == "tool" })
                        val note = messages.single { it.string("role") == "user" && ComicEcho.NOTES_START in it.string("content").orEmpty() }
                        val saved = note.string("content")!!.substringAfter(ComicEcho.NOTES_START).substringBefore(ComicEcho.NOTES_END)
                        check("风" in saved && "海" in saved && "ref_1" in saved)
                        check(messages.none { it.string("role") == "assistant" && "风" in it.string("content").orEmpty() })
                        check("data:image" !in messages.toString())
                        wireMessage("assistant", "已保留")
                    }
                }
            }
            compose.runOnUiThread {
                check(vm.savePreferences(vm.config.value.copy(toolPermission = ChatToolPermission.FULL)))
                vm.send("画漫画")
            }
            compose.waitUntil(12000) { !vm.state.value.busy }
            val book = store.books.value!!.single()
            val page = book.pages.single().copy(fullArt = "manual.png", letters = listOf(Letter("海")))
            store.save(book.edit(page))
            compose.runOnUiThread { vm.send("换回第一张，保留对白并加旁白") }
            compose.waitUntil(12000) { vm.state.value.pendingComic != null || !vm.state.value.busy }
            compose.onNodeWithTag("chat-messages").performScrollToNode(hasTestTag("comic-approve"))
            compose.onNodeWithTag("comic-approve").performClick()
            compose.waitUntil(12000) { vm.state.value.pendingComic?.change != null || !vm.state.value.busy }
            assertThat(store.books.value!!.single().pages.single()).isEqualTo(page)
            compose.onNodeWithTag("chat-messages").performScrollToNode(hasTestTag("comic-replace"))
            compose.onNodeWithTag("comic-replace").performClick()
            compose.waitUntil(15000) { !vm.state.value.busy }
            assertThat(vm.state.value.error).isNull()
            val updated = store.books.value!!.single().pages.single()
            assertThat(updated.fullArt).isEqualTo(file.path)
            assertThat(updated.letters.map { it.text }).containsExactly("海", "风")
            compose.runOnUiThread { vm.send("保留了吗") }
            compose.waitUntil(10000) { !vm.state.value.busy }
            assertThat(step).isEqualTo(7)
            assertThat(vm.state.value.error).isNull()
            assertThat(fixture.generated).isEqualTo(1)
            assertThat(fixture.savedChat().entries.flatMap { it.calls }.map { it.name }).contains(AgentTools.MUTATE_COMIC)
        } finally { fixture.close() }
    }

    @Test fun swapExistingImagesAcrossGapInOneCardAndUndo() = runBlocking {
        reviewArt()
        val agent = agent()
        agent.ready()
        val book = ComicBook("夜航", pages = (1..38).map {
            ComicPage(fullArt = "old-$it", letters = listOf(Letter("原文 $it")))
        })
        store.save(book)
        val chat = ChatConversation("1", updatedAt = 1, entries = listOf(ChatEntry("1", wireMessage("tool", ""),
            images = (1..6).map { ChatImage("$it", "art-$it", 832, 1216) }, comicBookId = book.id)))
        val list = agent.project(ToolCall("l", ComicProjectTools.LIST, "{}"), chat)
        val data = Json.parseToJsonElement(list.data).jsonObject
        val target = data.getValue("books").jsonArray.single().jsonObject
        val refs = data.getValue("generated_refs").jsonArray
        val numbers = listOf(29, 30, 31, 33, 34, 35)
        val args = buildJsonObject {
            put("action", "replace_art"); put("book_id", target.getValue("book_id"))
            put("book_revision", target.getValue("book_revision"))
            put("replacements", buildJsonArray {
                numbers.forEachIndexed { i, n -> add(buildJsonObject {
                    put("page", n); put("ref_id", refs[i])
                }) }
            })
        }
        var cards = 0
        agent.project(ToolCall("r", AgentTools.MUTATE_COMIC, args.toString()), chat) { changes ->
            cards++
            check(changes.map { it.page } == numbers)
            check(store.books.value!!.single() == book)
            true
        }
        check(cards == 1 && agent.takePreviews().isEmpty())
        val expected = book.pages.mapIndexed { i, page ->
            val n = numbers.indexOf(i + 1)
            if (n < 0) page else page.copy(fullArt = "art-${n + 1}")
        }
        assertThat(store.books.value!!.single().pages).isEqualTo(expected)
        agent.project(ToolCall("u", AgentTools.MUTATE_COMIC, """{"book_id":"${book.id}","action":"undo"}"""), chat)
        assertThat(store.books.value!!.single()).isEqualTo(book)
    }

    @Test fun pageTenOfTwelveRequiresCurrentSafeLocalArtAndExplicitApproval() = runBlocking {
        val bmp = Bitmap.createBitmap(100, 200, Bitmap.Config.ARGB_8888)
        file.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bmp.recycle()
        val agent = agent()
        agent.ready()
        val pages = List(12) { i -> if (i == 10) ComicPage(layout = Layout.Pair, pictures = listOf("a", "b", "", ""))
            else ComicPage(fullArt = "old-$i", letters = listOf(Letter("海"))) }
        val book = ComicBook("海", pages = pages)
        store.save(book)
        val chat = ChatConversation("1", updatedAt = 1, entries = listOf(ChatEntry("1", wireMessage("tool", ""),
            images = List(70) { ChatImage("$it", "art-$it", 100, 200) }, comicBookId = book.id)))
        suspend fun read(a: ComicAgent, n: Int): String {
            val result = a.handle(ToolCall("r", ComicTools.READ, """{"book_id":"${book.id}","page":$n}"""), chat) { _, _ -> ComicReview.Text }
            return Json.parseToJsonElement(result.second).jsonObject.string("revision")!!
        }
        fun replace(n: Int, token: String, ref: String = "ref_70", extra: String = "") = ToolCall("w", AgentTools.MUTATE_COMIC,
            """{"action":"replace_art","book_revision":"${store.books.value!!.single().orderRevision()}","book_id":"${book.id}","page":$n,"ref_id":"$ref","revision":"$token"$extra}""")
        suspend fun reject(a: ComicAgent, call: ToolCall, accept: suspend (ArtChange) -> Boolean = { error("unexpected card") }) {
            assertThat(runCatching { a.handle(call, chat, accept) { _, _ -> error("unexpected approval") } }.exceptionOrNull())
                .isInstanceOf(ChatFailure::class.java)
        }
        val token = read(agent, 10)
        val call = replace(10, token)
        reject(agent, replace(10, token, "../outside"))
        reject(agent, replace(10, token, extra = ""","panel":1"""))
        reject(agent, call) { false }
        val guarded = ComicAgent(store, { file }, { "art-69" !in it })
        reject(guarded, replace(10, read(guarded, 10)))
        assertThat(store.books.value!!.single()).isEqualTo(book)
        agent.handle(call, chat, { true }) { _, _ -> error("repeated") }
        reject(agent, call)
        val first = book.edit(pages[9].copy(fullArt = "art-69"))
        val afterFirst = store.books.value!!.single()
        assertThat(afterFirst.copy(arrangement = null)).isEqualTo(first)
        assertThat(afterFirst.arrangement?.restore(afterFirst, emptyList())).isEqualTo(book)
        val pair = read(agent, 11)
        reject(agent, replace(11, pair))
        agent.handle(replace(11, pair, "ref_69", ""","panel":2"""), chat, { true }) { _, _ -> error("repeated") }
        val second = first.edit(pages[10].copy(pictures = listOf("a", "art-68", "", "")))
        val afterSecond = store.books.value!!.single()
        assertThat(afterSecond.copy(arrangement = null)).isEqualTo(second)
        assertThat(afterSecond.arrangement?.restore(afterSecond, emptyList())).isEqualTo(first)
        assertThat(agent.takePreviews()).isEmpty()
        val manual = second.edit(pages[11].copy(fullArt = "manual"))
        reject(agent, replace(12, read(agent, 12))) { store.save(manual); true }
        assertThat(store.books.value!!.single()).isEqualTo(manual)
        file.delete()
        reject(agent, replace(12, read(agent, 12))) { true }
        assertThat(store.books.value!!.single()).isEqualTo(manual)
    }

    @Test fun pauseResumeThirteenPagesThenAppendToSameBook() {
        val fixture = ChatAgentAcceptance(context, file, comic = ::agent)
        val vm = fixture.viewModel
        try {
            compose.setContent { MaterialTheme { ImageMotionRoot { ChatScreen(vm, { file }, { _, _ -> }) } } }
            compose.waitUntil(8000) { vm.state.value.current != null }
            val page = """{"layout":"single","scenes":["sunrise"],"negative_prompt":"blur"}"""
            var step = 0
            var id = ""
            fixture.onReply = { messages, tools ->
                check(ComicTools.RESUME in tools.toString())
                fun generate(pages: String, extra: String = "") = buildJsonObject {
                    put("role", "assistant")
                    put("tool_calls", buildJsonArray { add(buildJsonObject {
                        put("id", "plan-$step"); put("type", "function")
                        put("function", buildJsonObject {
                            put("name", ComicTools.GENERATE)
                            put("arguments", """{"title":"日出","style":"ink","pages":[$pages]$extra}""")
                        })
                    }) })
                }
                when (step++) {
                    0 -> generate(List(13) { page }.joinToString())
                    1 -> {
                        val result = Json.parseToJsonElement(messages.last().string("content")!!).jsonObject
                        check(result.string("pages") == "13" && result.string("book_id") == id)
                        wireMessage("assistant", "已完成")
                    }
                    2 -> generate(page, ",\"book_id\":\"$id\"")
                    else -> wireMessage("assistant", "已追加")
                }
            }
            val gate = CompletableDeferred<Unit>()
            fixture.gate = gate
            compose.runOnUiThread { vm.send("生成十三页漫画") }
            fun waitCard(count: Int) {
                compose.waitUntil(15000) { vm.state.value.pending != null || !vm.state.value.busy }
                assertThat(vm.state.value.error).isNull()
                assertThat(vm.state.value.pending?.plan?.items).hasSize(count)
            }
            waitCard(13)
            assertThat(fixture.generated).isEqualTo(0)
            compose.onNodeWithTag("chat-messages").performScrollToNode(hasTestTag("chat-confirm-image"))
            compose.onNodeWithTag("chat-confirm-image").performClick()
            compose.waitUntil(10000) { fixture.generated == 1 }
            compose.onNodeWithTag("chat-messages").performScrollToNode(hasTestTag("comic-pause"))
            compose.onNodeWithTag("comic-pause").performClick()
            assertThat(vm.state.value.stoppingImages).isTrue()
            check(gate.complete(Unit))
            fun awaitDone(ms: Long) {
                try { compose.waitUntil(ms) { !vm.state.value.busy } }
                catch (e: ComposeTimeoutException) {
                    val state = vm.state.value
                    val progress = state.current?.entries?.mapNotNull { it.comicQueue }?.lastOrNull()
                    error("step=$step phase=${state.phase} sent=${fixture.generated} saved=${progress?.done} attached=${progress?.attached} stopping=${state.stoppingImages}")
                }
            }
            awaitDone(12000)
            val saved = fixture.savedChat().entries.mapNotNull { it.comicQueue }.single()
            assertThat(saved.done).isEqualTo(1)
            assertThat(saved.attached).isEqualTo(1)
            assertThat(saved.uncertain).isFalse()
            id = saved.work.bookId
            assertThat(fixture.otherComicPlans()).containsExactly(id)
            assertThat(store.books.value!!.single().id).isEqualTo(id)
            compose.onNodeWithTag("chat-messages").performScrollToNode(hasTestTag("comic-resume"))
            compose.onNodeWithTag("comic-resume").performClick()
            waitCard(12)
            assertThat(vm.state.value.pending!!.plan.completed).isEqualTo(1)
            compose.runOnUiThread { vm.confirmImage(vm.state.value.pending!!.callId, true) }
            awaitDone(45000)
            assertThat(vm.state.value.error).isNull()
            assertThat(fixture.generated).isEqualTo(13)
            val original = store.books.value!!.single()
            assertThat(original.pages).hasSize(13)
            assertThat(fixture.savedChat().entries.mapNotNull { it.comicQueue }).isEmpty()
            assertThat(fixture.otherComicPlans()).isEmpty()
            compose.runOnUiThread { vm.send("继续追加一页") }
            waitCard(1)
            compose.runOnUiThread { vm.confirmImage(vm.state.value.pending!!.callId, true) }
            awaitDone(12000)
            assertThat(vm.state.value.error).isNull()
            val book = store.books.value!!.single()
            assertThat(book.id).isEqualTo(id)
            assertThat(book.pages.take(13)).isEqualTo(original.pages)
            assertThat(book.pages).hasSize(14)
            val restored = runBlocking { withTimeout(5000) { ComicStore(folder, scope).books.filterNotNull().first() } }
            assertThat(restored.single()).isEqualTo(book)
            assertThat(fixture.generated).isEqualTo(14)
        } finally { fixture.close() }
    }

    @Test fun singleImageUsesTheActualCountAndFullPermissionCoversComicAppends() {
        val fixture = ChatAgentAcceptance(context, file, comic = ::agent)
        val vm = fixture.viewModel
        try {
            compose.waitUntil(8000) { vm.state.value.current != null }
            fun send(text: String, count: Int) {
                compose.runOnUiThread { vm.send(text) }
                compose.waitUntil(12000) {
                    check(vm.state.value.pending == null)
                    !vm.state.value.busy
                }
                assertThat(vm.state.value.error).isNull()
                assertThat(fixture.generated).isEqualTo(count)
            }
            fixture.plannedCount = 1
            send("画一张风景", 1)
            compose.runOnUiThread { check(vm.saveConfig(vm.config.value.copy(toolPermission = ChatToolPermission.FULL), "")) }
            var step = 0
            fixture.onReply = { _, _ ->
                if (step++ % 2 == 0) buildJsonObject {
                    val pages = List(2) { """{"layout":"single","scenes":["sky $step $it"],"negative_prompt":"blur"}""" }
                    put("role", "assistant")
                    put("tool_calls", buildJsonArray { add(buildJsonObject {
                        put("id", "full-$step"); put("type", "function")
                        put("function", buildJsonObject {
                            put("name", ComicTools.GENERATE)
                            put("arguments", """{"title":"天空","style":"ink","pages":$pages}""")
                        })
                    }) })
                } else wireMessage("assistant", "完成")
            }
            send("创作两页漫画", 3)
            send("再追加两页漫画", 5)
            assertThat(store.books.value!!.single().pages).hasSize(4)
        } finally { fixture.close() }
    }

    @Test fun twoSeparateTwelvePageTurnsDefaultToSameBook() {
        val fixture = ChatAgentAcceptance(context, file, comic = ::agent)
        val vm = fixture.viewModel
        try {
            compose.waitUntil(8000) { vm.state.value.current != null }
            var step = 0
            var id = ""
            fixture.onReply = { messages, _ ->
                if (step++ % 2 == 0) {
                    val title = if (step == 1) "灯塔" else "第二章"
                    val pages = List(12) { """{"layout":"single","scenes":["scene $step $it"],"negative_prompt":"blur"}""" }
                    buildJsonObject {
                        put("role", "assistant")
                        put("tool_calls", buildJsonArray { add(buildJsonObject {
                            put("id", "plan-$step"); put("type", "function")
                            put("function", buildJsonObject {
                                put("name", ComicTools.GENERATE)
                                put("arguments", """{"title":"$title","style":"ink","pages":$pages}""")
                            })
                        }) })
                    }
                } else {
                    val result = Json.parseToJsonElement(messages.last().string("content")!!).jsonObject
                    if (step == 2) {
                        check(result.string("pages") == "12")
                        id = checkNotNull(result.string("book_id"))
                    } else {
                        check(result.string("pages") == "24" && result.string("first_page") == "13")
                        check(result.string("book_id") == id)
                    }
                    wireMessage("assistant", "已完成")
                }
            }
            fun request(message: String, expected: String) {
                compose.runOnUiThread { vm.send(message) }
                compose.waitUntil(15000) { vm.state.value.pending != null || !vm.state.value.busy }
                val card = checkNotNull(vm.state.value.pending)
                assertThat(card.comicTitle).contains(expected)
                assertThat(card.plan.items).hasSize(12)
                compose.runOnUiThread { vm.confirmImage(card.callId, true) }
                compose.waitUntil(45000) { !vm.state.value.busy }
                assertThat(vm.state.value.error).isNull()
            }
            request("创作十二页漫画", "灯塔")
            val original = store.books.value!!.single()
            request("接着画第13到24页", "追加至《灯塔》 · 第13–24页")
            val book = store.books.value!!.single()
            assertThat(book.id).isEqualTo(original.id)
            assertThat(book.pages.take(12)).isEqualTo(original.pages)
            assertThat(book.pages).hasSize(24)
            assertThat(fixture.generated).isEqualTo(24)
            assertThat(step).isEqualTo(4)
            assertThat(runBlocking { withTimeout(5000) { ComicStore(folder, scope).books.filterNotNull().first() } }.single()).isEqualTo(book)
        } finally { fixture.close() }
    }

    @Test fun selectOldBooksInChatMergeAndUndoWithoutGenerating() {
        compose.waitUntil(5000) { store.books.value != null }
        fun volume(tag: String) = ComicBook("灯塔", pages = List(12) {
            ComicPage(fullArt = "$tag-$it.png", letters = listOf(Letter("对白 $it")))
        })
        val first = volume("first")
        val second = volume("second")
        val privateBook = ComicBook("另一段对话")
        store.save(first)
        store.save(second)
        store.save(privateBook)
        val fixture = ChatAgentAcceptance(context, file, comic = ::agent)
        val vm = fixture.viewModel
        try {
            var sheet by mutableStateOf(true)
            compose.setContent {
                CompositionLocalProvider(net.pocketnai.ui.LocalAppContainer provides
                    (context.applicationContext as net.pocketnai.PocketNaiApplication).container) {
                    MaterialTheme {
                        if (sheet) ChatSkillsSheet(vm) { sheet = false }
                        else ImageMotionRoot { ChatScreen(vm, { file }, { _, _ -> }) }
                    }
                }
            }
            compose.waitUntil(8000) { vm.state.value.current != null }
            compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasTestTag("chat-link-comics"))
            compose.onNodeWithTag("chat-link-comics").performScrollTo().performClick()
            compose.onNodeWithTag("pick-comic-${first.id}").performScrollTo().performClick()
            compose.onNodeWithTag("pick-comic-${second.id}").performScrollTo().performClick()
            compose.onNodeWithText("关联 2 本").performClick()
            compose.runOnIdle {
                assertThat(vm.state.value.selectedComics.keys.toList()).containsExactly(first.id, second.id).inOrder()
            }
            var round = 0
            fixture.onReply = { messages, tools ->
                check(ComicProjectTools.LIST in tools.toString() && AgentTools.MUTATE_COMIC in tools.toString())
                check(privateBook.id !in messages.toString() && privateBook.title !in messages.toString())
                fun tool(name: String, args: String) = buildJsonObject {
                    put("role", "assistant")
                    put("tool_calls", buildJsonArray { add(buildJsonObject {
                        put("id", "project-$round"); put("type", "function")
                        put("function", buildJsonObject { put("name", name); put("arguments", args) })
                    }) })
                }
                fun result() = Json.parseToJsonElement(messages.last().string("content")!!).jsonObject
                when (round++) {
                    0 -> tool(ComicProjectTools.LIST, "{}")
                    1 -> {
                        val books = result().getValue("books").jsonArray
                        check(books.map { it.jsonObject.string("book_id") } == listOf(first.id, second.id))
                        tool(AgentTools.MUTATE_COMIC, """{"action":"merge"}""")
                    }
                    2 -> {
                        check(result().string("pages") == "24" && result().string("book_id") == first.id)
                        check(result().string("first_page") == "13")
                        check("第 25 页" in messages.first().string("content").orEmpty())
                        wireMessage("assistant", "已合并")
                    }
                    3 -> tool(AgentTools.MUTATE_COMIC, """{"action":"undo"}""")
                    else -> {
                        check(result().string("pages") == "12")
                        wireMessage("assistant", "已撤销")
                    }
                }
            }
            fun send(text: String) {
                compose.runOnUiThread { vm.send(text) }
                compose.waitUntil(15000) { !vm.state.value.busy }
                assertThat(vm.state.value.error).isNull()
            }
            send("把这两本合起来")
            assertThat(vm.state.value.selectedComics).isEmpty()
            val saved = fixture.savedChat()
            assertThat(saved.entries.first().linkedComicIds).containsExactly(first.id, second.id).inOrder()
            assertThat(agent().currentBook(saved)?.pages).hasSize(24)
            compose.onNodeWithTag("chat-messages").performScrollToNode(hasTestTag("open-comic"))
            compose.onNodeWithTag("open-comic").assertExists()
            send("撤销刚才的合并")
            assertThat(round).isEqualTo(5)
            assertThat(store.books.value!!).containsExactly(first, second, privateBook)
            assertThat(fixture.generated).isEqualTo(0)
            val restored = runBlocking { withTimeout(5000) { ComicStore(folder, scope).books.filterNotNull().first() } }
            assertThat(restored).containsExactly(first, second, privateBook)
        } finally { fixture.close() }
    }

    @Test fun outlineOnlySendsApprovedPagesAndNeverIncludesImagesOrFilePaths() = runBlocking {
        val reader = agent()
        reader.ready()
        val book = ComicBook("夜", style = "ink", pages = List(12) { i ->
            ComicPage(fullArt = "private-$i.png", scenes = listOf("scene-$i"),
                letters = listOf(Letter("对白 $i", speaker = "主角")))
        })
        store.save(book)
        val chat = ChatConversation("story", updatedAt = 0,
            entries = listOf(ChatEntry("u", wireMessage("user", "继续"), linkedComicIds = listOf(book.id))))
        val call = ToolCall("outline", ComicTools.READ, "{}")
        suspend fun reject(block: suspend () -> Unit) {
            assertThat(runCatching { block() }.exceptionOrNull()).isInstanceOf(ChatFailure::class.java)
        }
        reject { agent().handle(call, chat.copy(entries = emptyList())) { _, _ -> error("unlinked") } }
        reject { agent().handle(call, chat) { _, _ -> ComicReview.Cancel } }
        reject { ComicAgent(store, { file }, { false }).handle(call, chat) { _, _ -> ComicReview.Text } }
        val result = reader.handle(call, chat) { _, _ -> ComicReview.Text }.second
        assertThat(result).doesNotContain("private-")
        assertThat(result).doesNotContain("scene-7")
        assertThat(result).contains("主角：对白 11")
        assertThat(Json.parseToJsonElement(result).jsonObject.getValue("outline").jsonArray
            .map { it.jsonObject.string("page") }).containsExactly("9","10","11","12").inOrder()
        assertThat(reader.takePreviews()).isEmpty()
        val earlier = reader.handle(call.copy(arguments = """{"first_page":2}"""), chat) { _, _ -> error("repeated") }
        assertThat(earlier.second).contains("scene-1")
        reject { reader.handle(call.copy(arguments = """{"first_page":13}"""), chat) { _, _ -> error("invalid") } }
        reject { reader.handle(ToolCall("page", ComicTools.READ, """{"book_id":"${book.id}","page":1}"""), chat) { _, _ -> ComicReview.Cancel } }
    }

    @Test fun sendFeedbackInsteadOfApprovingComicReviewOrImageGeneration() {
        val fixture = ChatAgentAcceptance(context, file, comic = ::agent)
        val vm = fixture.viewModel
        val book = ComicBook("暂停之后", pages = List(84) {
            ComicPage(fullArt = "private-$it.png", letters = listOf(Letter("原对白")))
        })
        try {
            compose.waitUntil(8000) { vm.state.value.current != null && store.books.value != null }
            store.save(book)
            compose.setContent { MaterialTheme { ImageMotionRoot { ChatScreen(vm, { file }, { _, _ -> }) } } }
            var round = 0
            fixture.onReply = { messages, _ ->
                fun calls(vararg tools: Pair<String, String>) = buildJsonObject {
                    put("role", "assistant")
                    put("tool_calls", buildJsonArray {
                        tools.forEachIndexed { i, (tool, args) ->
                            add(buildJsonObject {
                                // Deliberately reuse call IDs across turns.
                                put("id", "call-$i"); put("type", "function")
                                put("function", buildJsonObject { put("name", tool); put("arguments", args) })
                            })
                        }
                    })
                }
                val draw = "generate_image" to """{"images":[{"prompt":"morning","negative_prompt":"blur"},{"prompt":"evening","negative_prompt":"blur"}]}"""
                when (round++) {
                    0 -> calls(ComicProjectTools.LIST to "{}",
                        ComicTools.READ to """{"book_id":"${book.id}","page":3}""",
                        ComicTools.READ to """{"book_id":"${book.id}","page":4}""", draw)
                    1 -> {
                        check(messages.last().string("role") == "user" && messages.last().string("content") == "不太行，先改第三页")
                        val results = messages.filter { it.string("role") == "tool" }
                        check(results.map { it.string("tool_call_id") } == List(4) { "call-$it" })
                        check("books" in results.first().string("content").orEmpty())
                        check(results.drop(1).all { "cancelled" in it.string("content").orEmpty() })
                        check("private-" !in messages.toString() && "原对白" !in messages.toString())
                        wireMessage("assistant", "先调整第三页。")
                    }
                    2 -> calls(draw)
                    3 -> {
                        check(messages.last().string("content") == "只改文字，别画图")
                        check("cancelled" in messages[messages.lastIndex - 1].string("content").orEmpty())
                        wireMessage("assistant", "已停止原计划。")
                    }
                    else -> error("Unexpected model request")
                }
            }
            compose.runOnUiThread {
                vm.selectComics(listOf(book.id))
                vm.send("审图排字")
            }
            compose.waitUntil(10000) { vm.state.value.pendingComic != null }
            val card = checkNotNull(vm.state.value.approvalId)
            compose.onNodeWithTag("chat-stop").assertExists()
            compose.onNodeWithTag("chat-input").performTextReplacement("   ")
            compose.onNodeWithTag("chat-stop").assertExists()
            compose.onNodeWithTag("chat-input").performTextReplacement("不太行，先改第三页")
            compose.onNodeWithTag("chat-send").assertIsEnabled().performClick()
            compose.runOnUiThread {
                vm.confirmComic(card, ComicReview.Vision)
                vm.send("旧卡重复提交", card)
            }
            fun waitForReply(expected: Int) {
                compose.waitUntil(12000) { !vm.state.value.busy }
                assertThat(vm.state.value.error).isNull()
                assertThat(round).isEqualTo(expected)
                assertThat(vm.state.value.draftText).isEmpty()
                assertThat(vm.state.value.approvalId).isNull()
                assertThat(fixture.generated).isEqualTo(0)
                assertThat(store.books.value!!.single()).isEqualTo(book)
            }
            waitForReply(2)
            compose.runOnUiThread { vm.send("再给一份两张图的计划") }
            compose.waitUntil(10000) { vm.state.value.pending != null }
            compose.onNodeWithTag("chat-input").performTextReplacement("只改文字，别画图")
            compose.onNodeWithTag("chat-input").performImeAction()
            waitForReply(4)
            val saved = fixture.savedChat()
            assertThat(saved.entries.filter { it.role == "user" }.map { it.content }).containsExactly(
                "审图排字", "不太行，先改第三页", "再给一份两张图的计划", "只改文字，别画图").inOrder()
            assertThat(saved.entries.count { it.role == "tool" }).isEqualTo(5)
            assertThat(saved.recoverInterruptedTools()).isEqualTo(saved)
        } finally { fixture.close() }
    }

    @Test fun multiPageComicAcrossSequentialAndParallelCallsWithReusedIds() {
        val fixture = ChatAgentAcceptance(context, file, comic = ::agent)
        val vm = fixture.viewModel
        try {
            compose.waitUntil(8000) { vm.state.value.current != null }
            compose.runOnUiThread {
                check(vm.savePreferences(vm.config.value.copy(toolPermission = ChatToolPermission.FULL)))
            }
            var round = 0
            fixture.onReply = { messages, _ ->
                fun calls(vararg items: Pair<String, String>) = buildJsonObject {
                    put("role", "assistant")
                    put("tool_calls", buildJsonArray {
                        items.forEachIndexed { idx, (name, args) ->
                            add(buildJsonObject {
                                // Intentionally reuse gemini_call_0 across every round to verify no cross-round collision.
                                put("id", "gemini_call_$idx"); put("type", "function")
                                put("function", buildJsonObject { put("name", name); put("arguments", args) })
                            })
                        }
                    })
                }
                when (round++) {
                    0 -> calls(AgentTools.GET_CAPABILITIES to "{}")
                    1 -> calls(
                        ComicTools.GENERATE to """{"title":"连载测试","style":"ink","pages":[{"layout":"single","scenes":["page 1"],"negative_prompt":"blur"}]}""",
                        ComicTools.GENERATE to """{"title":"连载测试","style":"ink","pages":[{"layout":"single","scenes":["page 2"],"negative_prompt":"blur"}]}""",
                    )
                    2 -> {
                        val lastTool = messages.last { it.string("role") == "tool" }.string("content").orEmpty()
                        check("\"status\":\"succeeded\"" in lastTool) { "page 2 failed: $lastTool" }
                        calls(
                            ComicTools.GENERATE to """{"title":"连载测试","style":"ink","pages":[{"layout":"single","scenes":["page 3"],"negative_prompt":"blur"}]}""",
                        )
                    }
                    3 -> {
                        val lastTool = messages.last { it.string("role") == "tool" }.string("content").orEmpty()
                        check("\"status\":\"succeeded\"" in lastTool && "\"pages\":3" in lastTool) { "page 3 failed: $lastTool" }
                        calls(
                            AgentTools.GENERATE_IMAGE to """{"width":832,"height":1216,"negative_prompt":"blur","images":[{"prompt":"bonus 1"},{"prompt":"bonus 2"}]}""",
                        )
                    }
                    4 -> {
                        val lastTool = messages.last { it.string("role") == "tool" }.string("content").orEmpty()
                        check("\"status\":\"succeeded\"" in lastTool && "\"completed\":2" in lastTool) { "batch failed: $lastTool" }
                        wireMessage("assistant", "三页漫画和两张附图已完成。")
                    }
                    5 -> calls(
                        ComicTools.GENERATE to """{"title":"连载测试","style":"ink","pages":[{"layout":"single","scenes":["page 4"],"negative_prompt":"blur"}]}""",
                    )
                    6 -> {
                        // After a user cancellation in the same turn, trying to retry must be blocked.
                        calls(
                            ComicTools.GENERATE to """{"title":"连载测试","style":"ink","pages":[{"layout":"single","scenes":["retry page 4"],"negative_prompt":"blur"}]}""",
                        )
                    }
                    else -> {
                        val lastTool = messages.last { it.string("role") == "tool" }.string("content").orEmpty()
                        check("\"status\":\"failed\"" in lastTool) { "retry after cancel should fail: $lastTool" }
                        wireMessage("assistant", "已停止。")
                    }
                }
            }
            compose.runOnUiThread { vm.send("连续画三页漫画再出两张附图") }
            compose.waitUntil(25000) { !vm.state.value.busy }
            assertThat(vm.state.value.error).isNull()
            assertThat(round).isEqualTo(5)
            assertThat(fixture.generated).isEqualTo(5)
            val book = store.books.value!!.single()
            assertThat(book.title).isEqualTo("连载测试")
            assertThat(book.pages).hasSize(3)

            // Verify cancellation still blocks any retry within the same turn.
            compose.runOnUiThread {
                check(vm.savePreferences(vm.config.value.copy(toolPermission = ChatToolPermission.ASK)))
                vm.send("再画第四页")
            }
            compose.waitUntil(10000) { vm.state.value.pending != null || !vm.state.value.busy }
            val pending = checkNotNull(vm.state.value.pending)
            compose.runOnUiThread { vm.confirmImage(pending.callId, false) }
            compose.waitUntil(12000) { !vm.state.value.busy }
            assertThat(vm.state.value.error).isNull()
            assertThat(fixture.generated).isEqualTo(5)
            assertThat(store.books.value!!.single().pages).hasSize(3)
        } finally { fixture.close() }
    }

    @Test fun twelvePageNewComicAllowsSameTurnAppendPastTwelveAndRedraws() {
        val fixture = ChatAgentAcceptance(context, file, comic = ::agent)
        val vm = fixture.viewModel
        try {
            compose.waitUntil(8000) { vm.state.value.current != null }
            compose.runOnUiThread {
                check(vm.savePreferences(vm.config.value.copy(toolPermission = ChatToolPermission.FULL)))
            }
            val singlePage = """{"layout":null,"composition":null,"scenes":["page art"],"negative_prompt":"blur","seed":null}"""
            var round = 0
            fixture.onReply = { messages, _ ->
                fun call(name: String, args: String) = buildJsonObject {
                    put("role", "assistant")
                    put("tool_calls", buildJsonArray {
                        add(buildJsonObject {
                            put("id", "ds_call_$round"); put("type", "function")
                            put("function", buildJsonObject { put("name", name); put("arguments", args) })
                        })
                    })
                }
                fun lastToolJson() = Json.parseToJsonElement(
                    messages.last { it.string("role") == "tool" }.string("content")!!
                ).jsonObject
                when (round++) {
                    0 -> call(AgentTools.GET_CAPABILITIES, "{}")
                    1 -> {
                        val caps = lastToolJson()
                        check(caps["remaining_comic_pages"]?.jsonPrimitive?.int == 100) { "caps=$caps" }
                        check(caps["remaining_images"]?.jsonPrimitive?.int == 12) { "caps=$caps" }
                        check(caps["comic_quota_independent"]?.jsonPrimitive?.boolean == true) { "caps=$caps" }
                        check(!caps.containsKey("comic_batch_images")) { "misleading key still present: $caps" }
                        call(
                            ComicTools.GENERATE,
                            """{"book_id":null,"new_book":true,"title":"十二页新书","style":"ink","pages":[${List(12) { singlePage }.joinToString()}]}""",
                        )
                    }
                    2 -> {
                        val res = lastToolJson()
                        check(res.string("status") == "succeeded") { "12p failed: $res" }
                        check(res["pages"]?.jsonPrimitive?.int == 12) { "12p pages: $res" }
                        check(res["remaining_images"]?.jsonPrimitive?.int == 12) { "12p drained ordinary quota: $res" }
                        check(res["remaining_comic_pages"]?.jsonPrimitive?.int == 88) { "12p comic quota: $res" }
                        call(
                            ComicTools.GENERATE,
                            """{"pages":[${List(2) { singlePage }.joinToString()}]}""",
                        )
                    }
                    3 -> {
                        val res = lastToolJson()
                        check(res.string("status") == "succeeded") { "append past 12 failed: $res" }
                        check(res["pages"]?.jsonPrimitive?.int == 14 && res["first_page"]?.jsonPrimitive?.int == 13) { "append res: $res" }
                        check(res["remaining_images"]?.jsonPrimitive?.int == 12) { "append drained ordinary quota: $res" }
                        check(res["remaining_comic_pages"]?.jsonPrimitive?.int == 86) { "append comic quota: $res" }
                        call(
                            AgentTools.GENERATE_IMAGE,
                            """{"negative_prompt":"blur","images":[{"prompt":"redraw page 3","seed":null},{"prompt":"redraw page 4","width":null}]}""",
                        )
                    }
                    4 -> {
                        val res = lastToolJson()
                        check(res.string("status") == "succeeded" && res["completed"]?.jsonPrimitive?.int == 2) { "redraw failed: $res" }
                        check(res["remaining_images"]?.jsonPrimitive?.int == 10) { "redraw remaining_images: $res" }
                        check(res["remaining_comic_pages"]?.jsonPrimitive?.int == 86) { "redraw comic quota: $res" }
                        call(AgentTools.GET_CAPABILITIES, "{}")
                    }
                    5 -> {
                        val caps = lastToolJson()
                        check(caps["remaining_images"]?.jsonPrimitive?.int == 10) { "post caps: $caps" }
                        check(caps["remaining_comic_pages"]?.jsonPrimitive?.int == 86) { "post caps: $caps" }
                        wireMessage("assistant", "14页漫画与2张重画已全部在同一轮完成。")
                    }
                    6 -> call(
                        ComicTools.GENERATE,
                        """{"new_book":true,"title":"十三页长篇","style":"ink","pages":[${List(13) { singlePage }.joinToString()}]}""",
                    )
                    7 -> {
                        val res = lastToolJson()
                        check(res.string("status") == "succeeded" && res["pages"]?.jsonPrimitive?.int == 13) { "13p failed: $res" }
                        check(res["remaining_images"]?.jsonPrimitive?.int == 12) { "13p drained ordinary: $res" }
                        check(res["remaining_comic_pages"]?.jsonPrimitive?.int == 87) { "13p comic quota: $res" }
                        call(AgentTools.GENERATE_IMAGE, """{"prompt":"redraw page 1","seed":null}""")
                    }
                    8 -> {
                        val res = lastToolJson()
                        check(res.string("status") == "succeeded" && res["completed"]?.jsonPrimitive?.int == 1) { "13p redraw failed: $res" }
                        check(res["remaining_images"]?.jsonPrimitive?.int == 11) { "13p redraw remaining: $res" }
                        wireMessage("assistant", "13页长篇与同轮重画完成。")
                    }
                    9 -> call(
                        ComicTools.GENERATE,
                        """{"pages":[$singlePage]}""",
                    )
                    10 -> call(AgentTools.GENERATE_IMAGE, """{"prompt":"should be blocked after cancel"}""")
                    else -> {
                        val res = lastToolJson()
                        check(res.string("status") == "failed") { "ordinary draw after cancelled comic must fail: $res" }
                        wireMessage("assistant", "已停止。")
                    }
                }
            }
            compose.runOnUiThread { vm.send("画十二页新书、再追两页、再重画两页") }
            compose.waitUntil(60000) { !vm.state.value.busy }
            assertThat(vm.state.value.error).isNull()
            assertThat(round).isEqualTo(6)
            assertThat(fixture.generated).isEqualTo(16)
            assertThat(store.books.value!!.single().pages).hasSize(14)

            compose.runOnUiThread { vm.send("另开一本十三页长篇并同轮重画一页") }
            compose.waitUntil(60000) { !vm.state.value.busy }
            assertThat(vm.state.value.error).isNull()
            assertThat(round).isEqualTo(9)
            assertThat(fixture.generated).isEqualTo(30)
            assertThat(store.books.value!!).hasSize(2)
            assertThat(store.books.value!!.first { it.title == "十三页长篇" }.pages).hasSize(13)

            compose.runOnUiThread {
                check(vm.savePreferences(vm.config.value.copy(toolPermission = ChatToolPermission.ASK)))
                vm.send("取消后不能继续补画")
            }
            compose.waitUntil(10000) { vm.state.value.pending != null || !vm.state.value.busy }
            val pending = checkNotNull(vm.state.value.pending)
            compose.runOnUiThread { vm.confirmImage(pending.callId, false) }
            compose.waitUntil(15000) { !vm.state.value.busy }
            assertThat(vm.state.value.error).isNull()
            assertThat(fixture.generated).isEqualTo(30)
        } finally { fixture.close() }
    }
}
