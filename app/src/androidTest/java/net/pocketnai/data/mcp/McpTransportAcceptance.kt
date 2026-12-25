package net.pocketnai.data.mcp

import net.pocketnai.domain.agent.ComicAccessLevel
import net.pocketnai.domain.chat.orderRevision
import net.pocketnai.domain.chat.ChatToolPermission
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import net.pocketnai.domain.mcp.McpProtocol
import net.pocketnai.domain.task.BackgroundTasks
import java.net.Socket
import java.net.InetSocketAddress
import java.io.File
import java.io.ByteArrayOutputStream
import java.net.URI
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class McpTransportTest {
    @Test fun localMcpTransportEnforcesLoopbackAuthSfwAndInlineImages() {
        verifyLocalMcpTransport(InstrumentationRegistry.getInstrumentation().targetContext)
    }
}

/** Real loopback sockets with isolated credentials/files and an explicitly fake image backend. */
internal fun verifyLocalMcpTransport(base: Context) = runBlocking {
    val prefix = "mcp-test-${UUID.randomUUID()}"
    val context = object : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir() = File(base.cacheDir, prefix).also { it.mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int) = base.getSharedPreferences("${prefix}_$name", mode)
    }
    val generated = AtomicInteger()
    val gate = CompletableDeferred<Unit>()
    val entered = CompletableDeferred<Unit>()
    var quoteLabel = "offline, no charge"
    var changeAtSend = false
    val blockImage = AtomicBoolean(false)
    val bitmap = Bitmap.createBitmap(16, 24, Bitmap.Config.ARGB_8888).apply { eraseColor(0xff3e5c82.toInt()) }
    val imageBytes = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    bitmap.recycle()
    val launch = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val shelf = net.pocketnai.data.comic.ComicStore(context.filesDir, launch)
    File(context.filesDir, "proof.png").writeBytes(imageBytes)
    File(context.filesDir, "alternate.png").writeBytes(imageBytes)
    val backend = object : McpImageBackend {
        override fun newComicAgent() = net.pocketnai.ui.comic.ComicAgent(shelf, { File(context.filesDir, it) }) { true }
        override suspend fun comicPath(imageId: String): String {
            if (imageId.startsWith("saved-")) return "$imageId.png"
            check(imageId == "offline-image" || imageId == "private-image-id")
            return if (imageId == "private-image-id") "alternate.png" else "proof.png"
        }
        override suspend fun inspect(imageId: String, beforeId: String?, region: net.pocketnai.domain.chat.Area?): List<Pair<String, String>> {
            check(imageId == "private-image-id" && beforeId == "offline-image" && region?.left == .2f)
            return listOf("局部" to "data:image/jpeg;base64,YQ==", "原图" to "data:image/jpeg;base64,Yg==")
        }
        override suspend fun capabilities() = buildJsonObject { put("offline", true) }
        override suspend fun prepare(arguments: JsonObject, sourceIds: Map<String, String>) = object : McpImagePlan {
            override val provider = arguments.getValue("provider").jsonPrimitive.content
            override val maskBase = if ("region" in arguments) net.pocketnai.domain.model.ReferenceImage(
                "test", net.pocketnai.domain.model.ReferenceRole.IMG2IMG, 0, "sample", 832, 1216, 42, "sample", 1) else null
            override val galleryRefs = sourceIds.keys.filter { it.startsWith("gallery_") }.toSet()
            override val prompt = arguments["prompt"]!!.jsonPrimitive.content
            override val negative = ""
            override val description = "offline image"
            override val quote = quoteLabel
            override val characterDetails = if (provider == "openai") "" else net.pocketnai.domain.mcp.McpNovelAiParams.characterDetails(
                net.pocketnai.domain.mcp.McpNovelAiParams.parseWithReferences(JsonObject(arguments - "region"),
                    net.pocketnai.domain.model.GenerationParams.defaultsFor(net.pocketnai.domain.model.ModelCatalog.defaultProfile()), sourceIds).params)
        }
        override suspend fun quote(plan: McpImagePlan) = quoteLabel
        override suspend fun generate(plan: McpImagePlan, protection: BackgroundTasks.Task,
            beforeSend: suspend () -> Unit, onImage: suspend (String) -> Unit) {
            if (changeAtSend) quoteLabel = "changed quote, needs confirmation"
            beforeSend()
            protection.ensureRunning(); generated.incrementAndGet(); entered.complete(Unit)
            gate.await(); onImage("offline-image")
        }
        override suspend fun image(imageId: String): McpImageData {
            if (blockImage.get()) throw McpToolFailure("offline policy blocks image")
            return McpImageData(imageBytes, "image/png", 16, 24)
        }
    }
    val store = McpJobStore(File(context.filesDir, "mcp-jobs"))
    val manager = LocalMcpManager(context, backend, store, serviceStart = { launch.launch { it.attach() } })
    var token = ""
    suspend fun awaitState(timeoutMillis: Long = 6000, predicate: () -> Boolean) {
        val reached = withTimeoutOrNull(timeoutMillis) { while (!predicate()) delay(20); true }
        check(reached == true) {
            val state = manager.state.value
            "MCP timeout: running=${state.running}, starting=${state.starting}, stopping=${state.stopping}, " +
                "recovering=${state.recovering}, active=${state.active}, calls=${generated.get()}, message=${state.message}"
        }
    }
    fun rpc(method: String, params: JsonObject = buildJsonObject {}) = buildJsonObject {
        put("jsonrpc", "2.0"); put("id", UUID.randomUUID().toString()); put("method", method); put("params", params)
    }.toString()
    data class HttpImageReply(val status: Int, val headers: Map<String, String>, val bytes: ByteArray)
    fun request(body: String = "", origin: String? = null, authorized: Boolean = false, host: String? = null,
        path: String = "/mcp", method: String = "GET"): HttpImageReply {
        // Server behavior is tested over a real socket; the app is not an HTTP client.
        val payload = body.toByteArray(Charsets.UTF_8)
        val headers = buildString {
            append("$method $path HTTP/1.1\r\nHost: ${host ?: "127.0.0.1:${LocalMcpManager.PORT}"}\r\n")
            append("Accept: application/json, text/event-stream\r\nMCP-Protocol-Version: 2025-11-25\r\n")
            append("Content-Type: application/json\r\nContent-Length: ${payload.size}\r\nConnection: close\r\n")
            if (authorized) append("Authorization: Bearer $token\r\n")
            if (origin != null) append("Origin: $origin\r\n")
            append("\r\n")
        }
        return Socket().use { socket ->
            socket.connect(InetSocketAddress("127.0.0.1", LocalMcpManager.PORT), 5000)
            socket.soTimeout = 5000
            socket.getOutputStream().write(headers.toByteArray())
            if (payload.size <= LocalMcpServer.MAX_BODY) socket.getOutputStream().write(payload)
            socket.getOutputStream().flush()
            // Read the declared response, not until EOF: early rejection can reset an unread POST body.
            val input = socket.getInputStream()
            val header = ByteArrayOutputStream()
            var ending = 0
            while (ending != 0x0d0a0d0a) {
                val byte = input.read(); check(byte >= 0 && header.size() < 65536)
                header.write(byte); ending = (ending shl 8) or byte
            }
            val lines = header.toString("UTF-8").removeSuffix("\r\n\r\n").split("\r\n")
            val responseHeaders = lines.drop(1).associate {
                it.substringBefore(':').lowercase() to it.substringAfter(':').trim()
            }
            val length = if (method == "HEAD") 0 else responseHeaders.getValue("content-length").toInt()
            check(length in 0..8 * 1024 * 1024)
            val bytes = ByteArray(length)
            var offset = 0
            while (offset < length) { val n = input.read(bytes, offset, length - offset); check(n > 0); offset += n }
            HttpImageReply(lines.first().split(' ')[1].toInt(), responseHeaders, bytes)
        }
    }
    fun http(body: String, origin: String? = null, authorized: Boolean = true, host: String? = null): Pair<Int, String> {
        val reply = request(body, origin, authorized, host, method = "POST")
        return reply.status to reply.bytes.toString(Charsets.UTF_8)
    }
    fun tool(name: String, args: JsonObject): JsonObject {
        val (code, body) = http(rpc("tools/call", buildJsonObject { put("name", name); put("arguments", args) }))
        assertThat(code).isEqualTo(200)
        return Json.parseToJsonElement(body).jsonObject["result"]!!.jsonObject
    }
    fun info(result: JsonObject) = Json.parseToJsonElement(result["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content).jsonObject
    fun args(key: String, prompt: String = "sfw, blue geometric shape") = buildJsonObject {
        put("request_id", key); put("provider", "novelai"); put("prompt", prompt)
    }
    try {
        withContext(Dispatchers.Main) { manager.start(ChatToolPermission.ASK) }
        awaitState { manager.state.value.running }
        token = manager.connectionToken()
        val initialListener = checkNotNull(manager.server)
        check(initialListener.reachable())
        manager.checkListener().join()
        check(initialListener === manager.server && !manager.state.value.receivedRequest)
        assertThat(http(rpc("ping"), authorized = false).first).isEqualTo(401)
        assertThat(http(rpc("ping"), origin = "https://untrusted.invalid").first).isEqualTo(403)
        assertThat(http(rpc("ping"), host = "untrusted.invalid").first).isEqualTo(403)
        assertThat(http("x".repeat(LocalMcpServer.MAX_BODY + 1)).first).isEqualTo(413)
        assertThat(http(rpc("initialize", buildJsonObject { put("protocolVersion", "2025-11-25") })).first).isEqualTo(200)
        check(manager.state.value.receivedRequest && manager.state.value.listedTools == 0)
        val reconnect = "/mcp/v0074"
        fun discovery(path: String, auth: Boolean = true) = request(rpc("tools/list"), authorized = auth, path = path, method = "POST")
        check(discovery(reconnect, false).status == 401)
        check(discovery("/mcp/v1/extra").status == 404)
        check(manager.state.value.listedTools == 0)
        for (path in setOf("/mcp", reconnect, "/mcp/v71")) {
            val response = discovery(path)
            check(response.status == 200)
            val names = Json.parseToJsonElement(response.bytes.decodeToString()).jsonObject
                .getValue("result").jsonObject.getValue("tools").jsonArray.map { it.jsonObject.getValue("name") }
            check(names.size == manager.state.value.listedTools)
            check(names.size == 13 && names.toSet().size == 13)
            check(names == McpProtocol.schema.map { it.jsonObject.getValue("name") })
            val advertised = info(tool("get_capabilities", buildJsonObject {}))
            check(advertised["server_tools"] == JsonArray(names))
        }
        val characterArgs = JsonObject(args("cancel-task-001") + ("characters" to Json.parseToJsonElement(
            """[{"prompt":"blue hair","negative_prompt":"hat","x":0.2,"y":0.3},{"prompt":"red hair","negative_prompt":"glasses","x":0.8,"y":0.7}]""")))
        val cancelled = info(tool("generate_image", characterArgs))
        val cancelledId = cancelled["job_id"]!!.jsonPrimitive.content
        assertThat(cancelled["character_details"]!!.jsonPrimitive.content).contains("角色 2")
        manager.setPermission(ChatToolPermission.FULL)
        check(info(tool("get_capabilities", buildJsonObject {}))["generation_permission"] == JsonPrimitive("full"))
        check(store.read(cancelledId)?.state == McpImageJob.PENDING)
        check(generated.get() == 0)
        manager.setPermission(ChatToolPermission.ASK)
        val saved = McpJobStore(File(context.filesDir, "mcp-jobs")).read(cancelledId)!!
        assertThat(saved.characterDetails).contains("排除词：glasses")
        assertThat(runCatching { McpJobStore(File(context.filesDir, "mcp-jobs")).write(
            saved.copy(characterDetails = "x".repeat(128 * 1024))) }.isFailure).isTrue()
        assertThat(McpJobStore(File(context.filesDir, "mcp-jobs")).read(cancelledId)).isEqualTo(saved)
        val duplicate = info(tool("generate_image", characterArgs))
        assertThat(duplicate["job_id"]).isEqualTo(cancelled["job_id"])
        assertThat(generated.get()).isEqualTo(0)
        assertThat(tool("generate_image", args("cancel-task-001", "different prompt"))["isError"]!!.jsonPrimitive.boolean).isTrue()
        tool("cancel_image_task", buildJsonObject { put("job_id", cancelledId) })
        assertThat(tool("generate_image", args("cancel-task-001"))["isError"]!!.jsonPrimitive.boolean).isTrue()
        assertThat(info(tool("generate_image", characterArgs))["state"]!!.jsonPrimitive.content).isEqualTo(McpImageJob.CANCELLED)
        val job = info(tool("generate_image", args("working-task-002")))
        val id = job["job_id"]!!.jsonPrimitive.content
        withContext(Dispatchers.Main) { manager.approve(id) }
        withTimeout(5000) { entered.await() }
        initialListener.stop()
        check(runCatching { http(rpc("ping"), authorized = false) }.isFailure)
        List(4) { manager.checkListener() }.joinAll()
        check(manager.server !== initialListener && !manager.state.value.recovering)
        check(manager.connectionToken() == token && !manager.state.value.receivedRequest)
        check(manager.state.value.listedTools == 0)
        check(http(rpc("ping"), authorized = false).first == 401)
        check(!manager.state.value.receivedRequest && manager.state.value.active == 1)
        check(http(rpc("ping")).first == 200 && manager.state.value.receivedRequest)
        assertThat(generated.get()).isEqualTo(1)
        info(tool("generate_image", args("working-task-002")))
        assertThat(generated.get()).isEqualTo(1)
        withContext(Dispatchers.Main) { manager.stop() }
        awaitState { !manager.state.value.running }
        assertThat(manager.state.value.active).isEqualTo(1)
        withContext(Dispatchers.Main) { manager.start(ChatToolPermission.ASK) }
        awaitState { manager.state.value.running }
        assertThat(info(tool("get_image_task", buildJsonObject { put("job_id", id) }))["state"]!!.jsonPrimitive.content).isEqualTo(McpImageJob.RUNNING)
        gate.complete(Unit)
        awaitState { manager.state.value.jobs.any { it.id == id && it.state == McpImageJob.SUCCEEDED } }
        fun result() = tool("get_image_result", buildJsonObject { put("job_id", id) })
        val content = result()["content"]!!.jsonArray
        assertThat(content[0].jsonObject["type"]!!.jsonPrimitive.content).isEqualTo("image")
        assertThat(Base64.decode(content[0].jsonObject["data"]!!.jsonPrimitive.content, Base64.DEFAULT)).isEqualTo(imageBytes)
        val metadata = Json.parseToJsonElement(content[1].jsonObject["text"]!!.jsonPrimitive.content).jsonObject
        val url = metadata["image_url"]!!.jsonPrimitive.content
        assertThat(url).startsWith(LocalMcpManager.BASE_URL + "/mcp-image/")
        assertThat(url).doesNotContain(token)
        val markdown = metadata["markdown"]!!.jsonPrimitive.content
        assertThat(Regex("!\\[[^]]*]\\((http://127\\.0\\.0\\.1:[0-9]+/mcp-image/[0-9a-f]{64})\\)").matchEntire(markdown)!!.groupValues[1]).isEqualTo(url)
        val path = URI(url).rawPath
        checkNotNull(manager.server).stop()
        manager.checkListener(probe = false).join()
        val imageReply = request(path = path)
        assertThat(imageReply.status).isEqualTo(200)
        assertThat(imageReply.headers["content-type"]).isEqualTo("image/png")
        assertThat(imageReply.headers["cache-control"]).contains("private")
        assertThat(imageReply.bytes).isEqualTo(imageBytes)
        val decoded = BitmapFactory.decodeByteArray(imageReply.bytes, 0, imageReply.bytes.size)
        assertThat(decoded.width).isEqualTo(16); assertThat(decoded.height).isEqualTo(24); decoded.recycle()
        val head = request(path = path, method = "HEAD")
        assertThat(head.status).isEqualTo(200); assertThat(head.bytes).isEmpty()
        assertThat(head.headers["content-length"]).isEqualTo(imageBytes.size.toString())
        assertThat(request(path = "/mcp-image/" + "0".repeat(64)).status).isEqualTo(404)
        assertThat(request(path = path, origin = "https://untrusted.invalid").status).isEqualTo(403)
        assertThat(request(path = path, host = "untrusted.invalid").status).isEqualTo(403)
        assertThat(request(path = path + "?file=private").status).isEqualTo(404)
        assertThat(request(path = path, method = "POST").status).isEqualTo(405)
        assertThat(request(path = "/mcp").status).isEqualTo(401)
        blockImage.set(true)
        assertThat(request(path = path).status).isEqualTo(404)
        blockImage.set(false)
        withContext(Dispatchers.Main) { manager.stop() }
        awaitState { !manager.state.value.running }
        withContext(Dispatchers.Main) { manager.detached() }
        awaitState { !manager.state.value.stopping }
        withContext(Dispatchers.Main) { manager.start(ChatToolPermission.ASK) }
        awaitState { manager.state.value.running }
        assertThat(request(path = path).status).isEqualTo(404)
        val renewed = Json.parseToJsonElement(result()["content"]!!.jsonArray[1].jsonObject["text"]!!.jsonPrimitive.content).jsonObject["image_url"]!!.jsonPrimitive.content
        assertThat(renewed).isNotEqualTo(url)
        assertThat(request(path = URI(renewed).rawPath).bytes).isEqualTo(imageBytes)
        info(tool("generate_image", args("working-task-002")))
        assertThat(generated.get()).isEqualTo(1)
        assertThat(store.read(id)!!.imageIds).containsExactly("offline-image")
        val priceJob = info(tool("generate_image", args("price-task-004")))["job_id"]!!.jsonPrimitive.content
        changeAtSend = true
        withContext(Dispatchers.Main) { manager.approve(priceJob) }
        awaitState { manager.state.value.jobs.any { it.id == priceJob && it.message.contains("发送前报价已变化") } }
        assertThat(generated.get()).isEqualTo(1)
        assertThat(store.read(priceJob)!!.state).isEqualTo(McpImageJob.PENDING)
        changeAtSend = false
        withContext(Dispatchers.Main) { manager.approve(priceJob) }
        awaitState { manager.state.value.jobs.any { it.id == priceJob && it.state == McpImageJob.SUCCEEDED } }
        assertThat(generated.get()).isEqualTo(2)
        val reference = metadata["ref_id"]!!.jsonPrimitive.content
        assertThat(reference).isEqualTo("$id:1")
        val batch = buildJsonObject {
            put("request_id", "fixture-batch-005")
            put("provider", "novelai")
            put("images", buildJsonArray {
                add(buildJsonObject { put("prompt", "sky"); put("img2img_ref", reference) })
                add(buildJsonObject { put("prompt", "sea") })
            })
        }
        withContext(Dispatchers.Main) { manager.stop() }
        awaitState { !manager.state.value.running }
        withContext(Dispatchers.Main) { manager.detached() }
        awaitState { !manager.state.value.stopping }
        withContext(Dispatchers.Main) { manager.start(ChatToolPermission.FULL) }
        awaitState { manager.state.value.running }
        val sample = net.pocketnai.domain.model.GalleryItem(
            "private-image-id", "private-generation", 0, "private/file.png", 320, 448, 4096, null, false, 1,
            net.pocketnai.domain.model.GenerationStatus.SUCCEEDED, net.pocketnai.domain.model.GenerationMode.TXT2IMG,
            "private title", "test", "private prompt", "", 1)
        manager.shareReference(sample)
        val capabilities = info(tool("get_capabilities", buildJsonObject {}))
        check(JsonPrimitive("generate_comic_pages") in capabilities.getValue("automatic_tools").jsonArray)
        val listed = capabilities.getValue("available_images").jsonArray
        assertThat(listed.toString()).doesNotContain("private")
        val galleryRef = listed.single().jsonObject.getValue("ref_id")
        val region = Json.parseToJsonElement("""{"left":0.2,"top":0.1,"right":0.6,"bottom":0.4}""")
        val inspect = buildJsonObject {
            put("ref_id", galleryRef); put("before_ref_id", reference); put("region", region)
        }
        check(tool("inspect_image", inspect).getValue("isError").jsonPrimitive.boolean)
        val restricted = buildJsonObject {
            put("request_id", "comic-gallery"); put("title", "restricted")
            put("pages", buildJsonArray { add(buildJsonObject { put("ref_ids", buildJsonArray { add(galleryRef) }) }) })
        }
        check(tool("create_or_append_comic", restricted).getValue("isError").jsonPrimitive.boolean)
        manager.allowView(galleryRef.jsonPrimitive.content, true)
        manager.setVisionReviewEnabled(false)
        check(!McpAccess(context).visionReviewEnabled)
        check("已关闭看图审图权限" in tool("inspect_image", inspect).toString())
        manager.setVisionReviewEnabled(true)
        val proof = tool("inspect_image", inspect)
        check(proof.getValue("structuredContent").jsonObject.getValue("image_order").jsonArray.size == 2)
        check(proof.getValue("content").jsonArray.size == 3 && "private" !in proof.toString())
        check(tool("inspect_image", JsonObject(inspect + ("ref_id" to JsonPrimitive("/tmp/file")))).getValue("isError").jsonPrimitive.boolean)
        val repair = buildJsonObject {
            put("request_id", "mask-test-001"); put("ref_id", reference); put("region", region); put("prompt", "blue sky")
        }
        val maskId = info(tool("inpaint_image", repair)).getValue("job_id").jsonPrimitive.content
        check(info(tool("inpaint_image", repair)).getValue("job_id").jsonPrimitive.content == maskId)
        checkNotNull(manager.server).stop()
        manager.checkListener().join()
        check(galleryRef.jsonPrimitive.content in manager.state.value.viewable)
        delay(150)
        check(store.read(maskId)!!.state == McpImageJob.PENDING && generated.get() == 2)
        tool("cancel_image_task", buildJsonObject { put("job_id", maskId) })
        manager.removeReference(galleryRef.jsonPrimitive.content)
        check(tool("inspect_image", inspect).getValue("isError").jsonPrimitive.boolean)
        val withdrawn = JsonObject(args("withdrawn-01") + ("img2img_ref" to galleryRef))
        assertThat(tool("generate_image", withdrawn)["isError"]!!.jsonPrimitive.boolean).isTrue()
        val batchPlan = info(tool("generate_image", batch))
        val batchId = batchPlan.getValue("job_id").jsonPrimitive.content
        check(batchPlan["state"] == JsonPrimitive(McpImageJob.QUEUED))
        check(batchPlan["next_action"] == JsonPrimitive("get_image_task"))
        val waiting = info(tool("generate_image", args("cancel-queued")))
        val waitingId = waiting.getValue("job_id").jsonPrimitive.content
        check(waiting["state"] == JsonPrimitive(McpImageJob.QUEUED))
        tool("cancel_image_task", buildJsonObject { put("job_id", waitingId) })
        check(store.read(waitingId)!!.state == McpImageJob.CANCELLED)
        awaitState { manager.state.value.jobs.any { it.id == batchId && it.state == McpImageJob.SUCCEEDED } }
        assertThat(info(tool("generate_image", batch))["completed"]!!.jsonPrimitive.int).isEqualTo(2)
        val second = tool("get_image_result", buildJsonObject { put("job_id", batchId); put("image_index", 2) })
        assertThat(second.toString()).contains("$batchId:2")
        assertThat(generated.get()).isEqualTo(4)
        // Drive the entire authoring workflow through JSON-RPC, including direct-generation mode.
        fun json(s: String) = Json.parseToJsonElement(s).jsonObject
        fun failed(name: String, params: JsonObject) = tool(name, params).getValue("isError").jsonPrimitive.boolean
        val create = json("""{"request_id":"comic-01","title":"海","pages":[{"ref_ids":["$reference"],
            "letters":[{"text":"早安","kind":"caption","x":0.5,"y":0.25}]}]}""")
        val created = info(tool("create_or_append_comic", create))
        val bookId = created.getValue("book_id").jsonPrimitive.content
        check(created.getValue("pages_added").jsonPrimitive.int == 1)
        check(info(tool("create_or_append_comic", create)) == created)
        check(shelf.books.value!!.single().pages.single().letters.single().text == "早安")
        val append = json("""{"request_id":"comic-02","book_id":"$bookId","mode":"panels",
            "pages":[{"layout":"pair","ref_ids":["$batchId:1","$batchId:2"]}]}""")
        check(info(tool("create_or_append_comic", append)).getValue("first_page").jsonPrimitive.int == 2)
        val appended = info(tool("create_or_append_comic", append))
        check(appended.getValue("next_page").jsonPrimitive.int == 3)
        check(failed("create_or_append_comic", JsonObject(append + ("book_id" to JsonPrimitive("another")))))
        check(shelf.books.value!!.single().pages.size == 2)
        val page = json("""{"book_id":"$bookId","page":2}""")
        val issued = appended.getValue("page_revisions").jsonArray.single().jsonObject
        val letter = JsonObject(page + ("revision" to issued.getValue("revision")) + ("letters" to
            Json.parseToJsonElement("""[{"text":"出发","kind":"speech","x":0.45,"y":0.2}]""")))
        val proofAfter = tool("letter_comic_page", letter)
        check(proofAfter.getValue("content").jsonArray.size >= 3)
        check(failed("letter_comic_page", letter))
        check("出发" in info(tool("read_comic", page)).toString())
        check("出发" in info(tool("read_comic", json("{}"))).toString())
        manager.setVisionReviewEnabled(false)
        fun textOnly(result: JsonObject): JsonObject {
            check(result.getValue("content").jsonArray.all { it.jsonObject["type"] == JsonPrimitive("text") })
            return info(result).also { check(it["review"] == JsonPrimitive("text_only")) }
        }
        val plain = textOnly(tool("read_comic", json("""{"page":2,"scope":"page","region":$region}""")))
        val edited = textOnly(tool("letter_comic_page", json("""{"book_id":"$bookId","page":2,
            "revision":${plain.getValue("revision")},"letters":[{"text":"云","x":0.5,"y":0.8}]}""")))
        check(edited.getValue("letters").jsonArray.last().jsonObject["kind"] == JsonPrimitive("speech"))
        val switched = textOnly(tool("mutate_comic", json("""{"action":"switch_mode","book_id":"$bookId",
            "book_revision":${edited.getValue("book_revision")},"page":2,"mode":"whole_page"}""")))
        check(switched["page_mode"] == JsonPrimitive("whole_page"))
        manager.shareReference(sample)
        val privateRef = manager.state.value.references.keys.single()
        manager.allowView(privateRef, true)
        val textSwap = textOnly(tool("mutate_comic", json("""{"action":"replace_art","book_id":"$bookId",
            "book_revision":${switched.getValue("book_revision")},"page":2,
            "revision":${switched.getValue("revision")},"ref_id":"$privateRef"}""")))
        check("image_order" !in textSwap && shelf.books.value!!.single().pages.last().fullArt == "alternate.png")
        manager.removeReference(privateRef)
        repeat(3) {
            val latest = info(tool("list_comics", json("{}"))).getValue("books").jsonArray.single().jsonObject
            check(!failed("mutate_comic", json("""{"action":"undo","book_id":"$bookId","book_revision":${latest.getValue("book_revision")}}""")))
        }
        check(shelf.books.value!!.single().pages.last().letters.single().text == "出发")
        manager.setVisionReviewEnabled(true)
        check(generated.get() == 4)
        val generate = json("""{"request_id":"comic-03","pages":[{"scenes":["waves","sunset"],
            "letters":[{"text":"黄昏","kind":"caption","x":0.5,"y":0.2}]}]}""")
        val planned = info(tool("generate_comic_pages", generate))
        val draw = planned.getValue("job_id").jsonPrimitive.content
        check(planned["state"] == JsonPrimitive(McpImageJob.QUEUED))
        check("黄昏" !in store.read(draw)!!.prompt)
        awaitState { store.read(draw)?.state == McpImageJob.SUCCEEDED }
        val drawn = info(tool("get_image_task", buildJsonObject { put("job_id", draw) }))
        check(drawn["book_id"] == JsonPrimitive(bookId) && drawn["next_page"] == JsonPrimitive(4))
        check(shelf.books.value!!.single().pages.last().letters.single().text == "黄昏")
        check(info(tool("generate_comic_pages", generate)) == drawn && generated.get() == 5)
        val fresh = json("""{"request_id":"comic-04","provider":"openai","new_book":true,"title":"风",
            "mode":"panels","pages":[{"layout":"pair","scenes":["sky","field"]}]}""")
        val next = info(tool("generate_comic_pages", fresh)).getValue("job_id").jsonPrimitive.content
        awaitState { store.read(next)?.state == McpImageJob.SUCCEEDED }
        check(store.read(next)?.provider == "openai")
        check(shelf.books.value!!.size == 2 && shelf.books.value!!.first().pages.single().paths.size == 2)
        val strips = List(5) { """{"layout":"strip","scenes":["sky","field","river"]}""" }
        val continuation = json("""{"request_id":"comic-15","mode":"panels","pages":$strips}""")
        val queued = info(tool("generate_comic_pages", continuation))
        check(queued["first_page"] == JsonPrimitive(2) && queued["image_count"] == JsonPrimitive(15))
        val continuationId = queued.getValue("job_id").jsonPrimitive.content
        check(info(tool("generate_comic_pages", continuation))["job_id"] == queued["job_id"])
        val afterComic = info(tool("generate_image", args("after-comic")))
        val afterId = afterComic.getValue("job_id").jsonPrimitive.content
        check(afterComic["next_action"] == JsonPrimitive("get_image_task"))
        awaitState(35_000) { store.read(continuationId)?.state == McpImageJob.SUCCEEDED }
        awaitState { store.read(afterId)?.state == McpImageJob.SUCCEEDED && !manager.state.value.executing }
        check(generated.get() == 23)
        val continued = shelf.books.value!!.first().pages
        check(continued.size == 6 && continued.drop(1).all { it.paths.size == 3 })
        val list = info(tool("list_comics", json("{}")))
        check(list.getValue("books").jsonArray.size == 2 && bookId in list.toString())
        val secondId = list.getValue("current_book_id").jsonPrimitive.content
        check(secondId != bookId && !failed("read_comic", page))
        fun revisionOf(key: String) = info(tool("list_comics", json("{}"))).getValue("books").jsonArray
            .single { it.jsonObject["book_id"] == JsonPrimitive(key) }.jsonObject.getValue("book_revision")
        val insert = buildJsonObject {
            put("action", "insert"); put("book_id", secondId); put("source_book_id", bookId)
            put("first_page", 2); put("to_page", 3)
            put("book_revision", revisionOf(secondId)); put("source_revision", revisionOf(bookId))
        }
        check(info(tool("mutate_comic", insert))["pages"] == JsonPrimitive(7))
        check(failed("mutate_comic", insert))
        val copied = shelf.books.value!!.first().pages[2]
        check(copied.letters.single().text == "出发" && copied.paths == listOf("proof.png", "proof.png"))
        val move = buildJsonObject {
            put("action", "move"); put("book_id", secondId); put("first_page", 3); put("to_page", 1)
            put("book_revision", revisionOf(secondId))
        }
        check(!failed("mutate_comic", move) && failed("mutate_comic", move))
        check(shelf.books.value!!.first().pages.first() == copied)
        check(!failed("mutate_comic", buildJsonObject {
            put("action", "undo"); put("book_id", secondId); put("book_revision", revisionOf(secondId))
        }))
        check(shelf.books.value!!.first().pages[2] == copied)
        check(McpAccess(context).selection().current == secondId)
        check(McpAccess(context).selection().grants.getValue(bookId).pageChanges)
        manager.shareReference(sample)
        val sharedRef = info(tool("get_capabilities", json("{}")))["available_images"]!!.jsonArray
            .single().jsonObject.getValue("ref_id").jsonPrimitive.content
        verifyPageChanges(bookId, secondId, sharedRef, reference, shelf, ::tool) { manager.allowView(sharedRef, it) }
        verifyBatchPageChanges(bookId, sharedRef, reference, shelf, manager.comics, ::tool)
        manager.removeReference(sharedRef)
        val savedImages = (1..6).map { "saved-$it" }
        savedImages.forEach { File(context.filesDir, "$it.png").writeBytes(imageBytes) }
        val previousJob = "a".repeat(64)
        store.write(checkNotNull(store.read(id)).copy(id = previousJob, imageIds = savedImages, imageCount = savedImages.size))
        check(generated.get() == 23)
        manager.stop()
        awaitState { !manager.state.value.running && manager.server == null }
        withContext(Dispatchers.Main) { manager.detached() }
        awaitState { !manager.state.value.stopping }
        withContext(Dispatchers.Main) { manager.start(ChatToolPermission.SINGLE_IMAGE, restore = false) }
        awaitState { manager.state.value.running }
        val single = info(tool("generate_image", args("only-single"))).getValue("job_id").jsonPrimitive.content
        awaitState { store.read(single)?.state == McpImageJob.SUCCEEDED && !manager.state.value.executing }
        check(info(tool("list_comics", json("{}")))["books"]!!.jsonArray.isEmpty())
        check(failed("read_comic", page))
        check(failed("generate_comic_pages", JsonObject(generate + ("request_id" to JsonPrimitive("no-clone")))))
        manager.restoreComics()
        awaitState { manager.comics.value.books.size == 2 }
        check(manager.comics.value.current == secondId)
        check(!failed("read_comic", page))
        // Restored references can be swapped atomically without generation or proof rendering.
        check(manager.state.value.lastSwap == null)
        val original = shelf.books.value!!.single { it.id == bookId }
        val restored = original.copy(pages = (1..38).map { n ->
            net.pocketnai.domain.comic.ComicPage(fullArt = "proof.png",
                letters = listOf(net.pocketnai.domain.comic.Letter("原文 $n")))
        }, arrangement = null)
        shelf.save(restored)
        fun client(name: String, args: JsonObject): JsonObject {
            check(name in setOf("list_comics", "mutate_comic"))
            val response = tool(name, args)
            check(response["isError"] == JsonPrimitive(false)) { response.toString().take(300) }
            check(response.getValue("content").jsonArray.all { it.jsonObject["type"] == JsonPrimitive("text") })
            return info(response)
        }
        val listing = client("list_comics", json("{}"))
        val target = listing.getValue("books").jsonArray.map { it.jsonObject }
            .single { it["book_id"] == JsonPrimitive(bookId) }
        val numbers = listOf(29, 30, 31, 33, 34, 35)
        val swap = buildJsonObject {
            put("action", "replace_art"); put("book_id", target.getValue("book_id"))
            put("book_revision", target.getValue("book_revision"))
            put("replacements", buildJsonArray {
                numbers.forEachIndexed { i, n -> add(buildJsonObject {
                    put("page", n); put("ref_id", "$previousJob:${i + 1}")
                }) }
            })
        }
        val callsBefore = generated.get()
        check(failed("generate_comic_pages", JsonObject(swap - "action")))
        check(failed("generate_comic_pages", JsonObject(generate + swap)))
        val changed = client("mutate_comic", swap)
        check(manager.state.value.lastSwap == "已完成换页 · mutate_comic")
        check(failed("mutate_comic", swap))
        val actual = shelf.books.value!!.single { it.id == bookId }
        check(actual.pages == restored.pages.mapIndexed { i, old ->
            val index = numbers.indexOf(i + 1)
            if (index < 0) old else old.copy(fullArt = "${savedImages[index]}.png")
        })
        client("mutate_comic", buildJsonObject {
            put("action", "undo"); put("book_id", bookId); put("book_revision", changed.getValue("book_revision"))
        })
        check(shelf.books.value!!.single { it.id == bookId } == restored && generated.get() == callsBefore)
        shelf.save(original)
        val more = JsonObject(append + ("request_id" to JsonPrimitive("original-again")))
        check(info(tool("create_or_append_comic", more))["first_page"] == JsonPrimitive(4))
        check(shelf.books.value!!.size == 2 && manager.comics.value.current == secondId)
        val pending = info(tool("generate_comic_pages", JsonObject(generate + ("request_id" to JsonPrimitive("comic-05")))))
        check(pending["state"] == JsonPrimitive(McpImageJob.PENDING))
        check(pending["book_id"] == JsonPrimitive(secondId))
        val busyTarget = json("""{"book_id":"$secondId","page":1}""")
        val busyRevision = info(tool("read_comic", busyTarget)).getValue("revision")
        check(failed("mutate_comic", JsonObject(busyTarget + ("revision" to busyRevision) +
            ("action" to JsonPrimitive("delete_page")) + ("book_revision" to revisionOf(secondId)))))
        withContext(Dispatchers.Main) {
            manager.setComicAccess(shelf.books.value!!.single { it.id == bookId }, ComicAccessLevel.READ)
            manager.setComicAccess(shelf.books.value!!.single { it.id == secondId }, ComicAccessLevel.NONE)
        }
        check(failed("mutate_comic", move))
        val noWrite = JsonObject(page + ("revision" to info(tool("read_comic", page)).getValue("revision")))
        check(failed("mutate_comic", JsonObject(noWrite + ("action" to JsonPrimitive("delete_page")) + ("book_revision" to revisionOf(bookId)))))
        check(failed("mutate_comic", JsonObject(noWrite + ("ref_id" to JsonPrimitive(reference)) +
            ("action" to JsonPrimitive("replace_art")) + ("book_revision" to revisionOf(bookId)))))
        check(info(tool("list_comics", json("{}")))["books"]!!.jsonArray.size == 1)
        check(failed("create_or_append_comic", JsonObject(append + ("request_id" to JsonPrimitive("comic-06")))))
        val pendingDraw = pending.getValue("job_id").jsonPrimitive.content
        awaitState { !manager.state.value.executing }
        manager.approve(pendingDraw)
        awaitState { store.read(pendingDraw)?.state == McpImageJob.FAILED }
        check(generated.get() == 24)
        val blankArgs = json("""{"request_id":"comic-07","title":"短篇"}""")
        val blank = info(tool("create_or_append_comic", blankArgs))
        check(blank["next_page"] == JsonPrimitive(1) && blank["pages_added"] == JsonPrimitive(0))
        val blankId = blank.getValue("book_id")
        manager.stop()
        awaitState { !manager.state.value.running && manager.server == null }
        withContext(Dispatchers.Main) { manager.detached() }
        awaitState { !manager.state.value.stopping }
        val starter = shelf.books.value!!.first { JsonPrimitive(it.id) == blankId }
        withContext(Dispatchers.Main) {
            manager.shareReferences(listOf(sample, sample))
            manager.allowView(manager.state.value.references.keys.single(), true)
            manager.setComicAccess(starter, ComicAccessLevel.READ)
            manager.selectDefaultComic(starter.id)
            check(manager.comics.value.books.isEmpty())
            check(manager.comics.value.configuredCount == 2)
            check(manager.comics.value.accessOf(starter.id) == ComicAccessLevel.READ)
            check(manager.comics.value.effectiveCurrent == starter.id)
            manager.setPermission(ChatToolPermission.ASK)
            manager.start()
        }
        awaitState { manager.state.value.running }
        val reopened = info(tool("list_comics", json("{}")))
        check(reopened["current_book_id"] == blankId && secondId !in reopened.toString())
        check(reopened["books"]!!.jsonArray.single { it.jsonObject["book_id"] == blankId }.jsonObject["pages"] == JsonPrimitive(0))
        check(failed("create_or_append_comic", JsonObject(append + ("request_id" to JsonPrimitive("readonly-again")))))
        val first = JsonObject(append + ("request_id" to JsonPrimitive("comic-08")) + ("book_id" to blankId))
        check(failed("create_or_append_comic", first))
        withContext(Dispatchers.Main) { manager.setComicAccess(starter, ComicAccessLevel.EDIT) }
        check(info(tool("create_or_append_comic", first))["first_page"] == JsonPrimitive(1))
        check(shelf.books.value!!.first().pages.single().paths == listOf("proof.png", "proof.png"))
        check(info(tool("create_or_append_comic", blankArgs))["book_id"] == blankId)
        check(generated.get() == 24 && shelf.books.value!!.size == 3)
        val pendingId = McpJobStore.digest("recovered-task-003")
        store.write(McpImageJob(pendingId, "fixture", 0, "fixture", "test", description = "fixture", quote = "none"))
        val queuedId = McpJobStore.digest("unconfirmed-after-restart")
        store.write(store.read(pendingId)!!.copy(id = queuedId, state = McpImageJob.QUEUED))
        store.recover()
        check(store.read(queuedId)!!.state == McpImageJob.CANCELLED)
        assertThat(store.read(pendingId)!!.state).isEqualTo(McpImageJob.CANCELLED)
        assertThat(store.read(id)!!.state).isEqualTo(McpImageJob.SUCCEEDED)
        manager.setKeepRunningOnScreenOff(true)
        check(McpAccess(context).keepRunningOnScreenOff)
        manager.screenOff()
        check(manager.state.value.running && http(rpc("ping")).first == 200)
        manager.setPermission(ChatToolPermission.SINGLE_IMAGE)
        manager.setKeepRunningOnScreenOff(false)
        val draftRef = manager.state.value.references.keys.single()
        manager.screenOff()
        awaitState { !manager.state.value.running && manager.server == null }
        manager.checkListener().join()
        check(manager.state.value.message.orEmpty().contains("锁屏") && manager.comics.value.books.isEmpty())
        check(manager.comics.value.accessOf(starter.id) == ComicAccessLevel.EDIT)
        check(manager.state.value.permission == ChatToolPermission.SINGLE_IMAGE)
        check(manager.state.value.references.keys.single() == draftRef && draftRef in manager.state.value.viewable)
        suspend fun restart() {
            withContext(Dispatchers.Main) { manager.detached() }
            awaitState { !manager.state.value.stopping }
            withContext(Dispatchers.Main) { manager.start() }
            awaitState { manager.state.value.running }
        }
        restart()
        check(manager.comics.value.current == starter.id && draftRef in manager.state.value.viewable)
        manager.checkListener().join()
        manager.expireIfIdle(android.os.SystemClock.elapsedRealtime() + 21 * 60_000L)
        awaitState { !manager.state.value.running && manager.server == null }
        check(manager.state.value.message.orEmpty().contains("20 分钟"))
        restart()
        fun occupyPort(): java.net.ServerSocket {
            checkNotNull(manager.server).stop()
            return java.net.ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress("127.0.0.1", LocalMcpManager.PORT))
            }
        }
        val retry = occupyPort().use {
            val repairListener = manager.checkListener()
            awaitState { manager.state.value.recovering && manager.server == null }
            repairListener
        }
        retry.join()
        check(manager.state.value.running && !manager.state.value.recovering && http(rpc("ping")).first == 200)
        occupyPort().use {
            val repairListener = manager.checkListener()
            awaitState { manager.state.value.recovering }
            manager.stop()
            repairListener.join()
            check(!manager.state.value.running && manager.server == null)
        }
        restart()
        occupyPort().use {
            manager.checkListener().join()
            check(!manager.state.value.running && manager.state.value.message.orEmpty().contains("被占用"))
        }
        manager.checkListener().join()
        check(manager.server == null)
        manager.shareReferences(List(20) { sample.copy(imageId = "offline-$it") })
        check(manager.state.value.references.size == 16)
        manager.clearReferences()
        check(manager.state.value.references.isEmpty() && manager.state.value.viewable.isEmpty())
        manager.shareReference(sample)
        val oldToken = manager.connectionToken()
        manager.resetConnection()
        awaitState { manager.state.value.message == "连接令牌已重置，请重新配置客户端" }
        check(manager.connectionToken() != oldToken && manager.state.value.permission == ChatToolPermission.ASK)
        check(manager.comics.value.configuredCount == 0 && manager.state.value.references.isEmpty())
        check(McpAccess(context).selection().grants.isEmpty())
    } finally {
        gate.complete(Unit)
        withContext(Dispatchers.Main) { manager.stop() }
        awaitState { !manager.state.value.running && manager.state.value.active == 0 }
        withContext(Dispatchers.Main) { manager.detached() }
        launch.cancel()
        base.deleteSharedPreferences("${prefix}_pocketnai_mcp")
        context.filesDir.deleteRecursively()
    }
}

private fun verifyBatchPageChanges(
    id: String, gallery: String, ref: String, shelf: net.pocketnai.data.comic.ComicStore,
    books: McpBooks, tool: (String, JsonObject) -> JsonObject,
) {
    fun target() = shelf.books.value!!.single { it.id == id }
    val original = target()
    val grant = books.value.books.getValue(id).grant
    val listed = tool("list_comics", buildJsonObject {}).getValue("structuredContent").jsonObject
    val revision = listed.getValue("books").jsonArray.single { it.jsonObject["book_id"] == JsonPrimitive(id) }
        .jsonObject.getValue("book_revision")
    fun replace(first: String, second: String, fails: Boolean = true): JsonObject {
        val args = buildJsonObject {
            put("action", "replace_art"); put("book_id", id); put("book_revision", revision)
            put("replacements", buildJsonArray {
                add(buildJsonObject { put("page", 1); put("ref_id", first) })
                add(buildJsonObject { put("page", 2); put("panel", 2); put("ref_id", second) })
            })
        }
        val result = tool("mutate_comic", args)
        val data = result.getValue("structuredContent").jsonObject
        check(result["isError"] == JsonPrimitive(fails)) { "mutate_comic: $data" }
        check(result.getValue("content").jsonArray.none { it.jsonObject["type"] == JsonPrimitive("image") })
        return data
    }
    books.configure(original, grant.copy(level = null, arrange = true, pageChanges = false))
    replace(gallery, gallery)
    books.configure(original, grant.copy(level = null, arrange = false, pageChanges = true))
    replace(gallery, "unshared")
    check(target() == original)
    val result = replace(gallery, gallery, fails = false)
    check(result["replaced_pages"] == buildJsonArray { add(1); add(2) })
    val changed = target()
    check(changed.pages[0].fullArt == "alternate.png")
    check(changed.pages[1].paths == listOf("proof.png", "alternate.png"))
    check(changed.pages.map { it.letters } == original.pages.map { it.letters })
    replace(ref, ref) // Valid images, stale version.
    check(target() == changed)
    val undo = tool("mutate_comic", buildJsonObject {
        put("action", "undo"); put("book_id", id); put("book_revision", result.getValue("book_revision"))
    })
    check(undo["isError"] == JsonPrimitive(false) && target() == original)
    books.configure(original, grant)
}

private fun verifyPageChanges(
    id: String, other: String, gallery: String, ref: String, shelf: net.pocketnai.data.comic.ComicStore,
    tool: (String, JsonObject) -> JsonObject, allow: (Boolean) -> Unit,
) {
    fun call(name: String, args: JsonObject, fail: Boolean = false): JsonObject {
        val result = tool(name, args)
        val data = result.getValue("structuredContent").jsonObject
        check(result["isError"] == JsonPrimitive(fail)) { "$name: $data" }
        return data
    }
    fun read(book: String, n: Int): JsonObject {
        val args = buildJsonObject { put("book_id", book); put("page", n) }
        return JsonObject(args + ("revision" to call("read_comic", args).getValue("revision")))
    }
    fun undo(result: JsonObject) {
        call("mutate_comic", buildJsonObject {
            put("action", "undo"); put("book_id", id); put("book_revision", result.getValue("book_revision"))
        })
    }
    fun target() = shelf.books.value!!.single { it.id == id }
    val original = target()
    fun mutate(action: String, params: JsonObject, fail: Boolean = false) = call("mutate_comic",
        JsonObject(params + ("action" to JsonPrimitive(action)) + ("book_revision" to JsonPrimitive(target().orderRevision()))), fail)
    val first = read(id, 1)
    val swap = JsonObject(first + ("ref_id" to JsonPrimitive(gallery)))
    mutate("replace_art", swap, true)
    allow(true)
    mutate("replace_art", JsonObject(first + ("ref_id" to JsonPrimitive("/tmp/private"))), true)
    check(target() == original)
    val staleOrder = call("list_comics", buildJsonObject {}).getValue("books").jsonArray
        .single { it.jsonObject["book_id"] == JsonPrimitive(id) }.jsonObject
    check(staleOrder["can_change_pages"] == JsonPrimitive(true))
    val capabilities = call("get_capabilities", buildJsonObject {})
    val book = capabilities.getValue("shared_comics").jsonArray.single { it.jsonObject["book_id"] == JsonPrimitive(id) }
    check(book.jsonObject["access"] == JsonPrimitive("edit"))
    check(JsonPrimitive("mutate_comic") !in capabilities.getValue("automatic_tools").jsonArray)
    val result = mutate("replace_art", swap)
    call("mutate_comic", buildJsonObject {
        put("action", "undo"); put("book_id", id); put("book_revision", staleOrder.getValue("book_revision"))
    }, true)
    check(result["image_order"]!!.jsonArray.size >= 2 && "alternate.png" !in result.toString())
    check(target().pages.first() == original.pages.first().copy(fullArt = "alternate.png"))
    mutate("replace_art", swap, true)
    mutate("delete_page", first, true)
    undo(result)
    check(target() == original)
    val second = read(id, 2)
    val panel = JsonObject(second + ("ref_id" to JsonPrimitive(gallery)))
    mutate("replace_art", panel, true)
    val changed = mutate("replace_art", JsonObject(panel + ("panel" to JsonPrimitive(2))))
    check(target().pages[1].paths == listOf("proof.png", "alternate.png"))
    check(target().pages[1].letters == original.pages[1].letters)
    undo(changed)
    val destination = read(id, 1)
    val whole = buildJsonObject {
        put("layout", "pair"); put("ref_ids", buildJsonArray { add(ref); add(gallery) })
        put("letters", Json.parseToJsonElement("""[{"text":"新页","kind":"caption","x":0.5,"y":0.25}]"""))
    }
    val replacement = JsonObject(destination + ("replacement" to whole) + ("mode" to JsonPrimitive("panels")))
    mutate("replace_art", JsonObject(replacement + ("ref_id" to JsonPrimitive(ref))), true)
    val rebuilt = mutate("replace_art", replacement)
    check(rebuilt["panels"] == JsonPrimitive(2) && rebuilt["revision"] != destination["revision"])
    check(target().pages.first().letters.single().text == "新页")
    undo(rebuilt)
    val staleSource = read(other, 3)
    val src = read(other, 3)
    val copy = JsonObject(read(id, 1) + ("source" to src))
    mutate("replace_art", JsonObject(copy + ("source" to staleSource)), true)
    mutate("replace_art", JsonObject(copy + ("source" to JsonObject(src + ("book_id" to JsonPrimitive("unshared"))))), true)
    val copied = mutate("replace_art", copy)
    check(target().pages.first().letters.single().text == "出发")
    check(shelf.books.value!!.single { it.id == other }.pages.size == 7)
    undo(copied)
    val remove = read(id, 2)
    val deleted = mutate("delete_page", remove)
    check(target().pages == original.pages.filterIndexed { i, _ -> i != 1 })
    mutate("delete_page", remove, true)
    undo(deleted)
    check(target() == original)
    mutate("delete_page", remove, true)
}
