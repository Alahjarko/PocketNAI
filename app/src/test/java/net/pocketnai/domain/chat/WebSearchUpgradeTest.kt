package net.pocketnai.domain.chat

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import net.pocketnai.data.chat.SearchFailure
import net.pocketnai.data.chat.WebSearchClient
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Test
import java.io.IOException
import java.util.concurrent.TimeUnit

class WebSearchUpgradeTest {
    private val config = ChatSearchConfig(enabled = true)
    private val secret = "offline-search-placeholder"

    @Test fun oldSettingsAndSearchOnlyClientsRemainUsable() = runBlocking {
        val old = Json.decodeFromString<ChatSearchConfig>(
            """{"enabled":true,"baseUrl":"https://api.deepseek.com/v1","provider":"DEEPSEEK"}"""
        )
        assertThat(old.provider).isEqualTo(ChatSearchProvider.DEEPSEEK)
        assertThat(old.maxSearchesPerTurn).isEqualTo(12)
        assertThat(old.allowTavilyExtractFallback).isFalse()
        assertThat(old.copy(maxSearchesPerTurn = -1).effectiveMaxSearches).isEqualTo(6)
        assertThat(old.copy(maxSearchesPerTurn = 15).effectiveMaxSearches).isEqualTo(15)
        assertThat(old.copy(maxSearchesPerTurn = 999).effectiveMaxSearches).isEqualTo(20)
        assertThat(ChatSearchTool.SEARCH_LIMIT_PRESETS).containsExactly(6, 12, 20).inOrder()
        val updated = config.copy(maxSearchesPerTurn = 20, allowTavilyExtractFallback = true)
        val encoded = Json.encodeToString(ChatSearchConfig.serializer(), updated)
        assertThat(encoded).doesNotContain("effectiveMaxSearches")
        assertThat(Json.decodeFromString<ChatSearchConfig>(encoded)).isEqualTo(updated)

        val legacy = object : ChatSearchClient {
            override suspend fun search(config: ChatSearchConfig, key: String, query: String) = emptyList<ChatSearchSource>()
        }
        val failure = chatFailure { legacy.readWebPage(config, secret, "https://example.org/") }
        assertThat(failure.userMessage).isEqualTo("当前环境不支持读取网页正文")
    }

    @Test fun strictToolArgumentsAndReferenceNotice() {
        val url = "https://example.org/wiki/Character?oldid=1#Appearance"
        fun read(args: String) = ChatSearchTool.parseReadWebPage(ToolCall("r", "read_webpage", args))
        assertThat(read("""{"url":"$url"}""").focus).isNull()
        assertThat(read("""{"url":"$url","focus":"  外貌 服装  "}"""))
            .isEqualTo(ChatSearchTool.ReadWebPageRequest(url, "外貌 服装"))
        listOf(
            "{}", "[]", "not json", """{"url":false}""", """{"url":"file:///etc/passwd"}""",
            """{"url":"https://user:pass@example.org/"}""", """{"url":" $url"}""",
            """{"url":"$url","query":"x"}""", """{"url":"$url","focus":null}""",
            """{"url":"$url","focus":42}""", """{"url":"$url","focus":"   "}""",
            """{"url":"$url","focus":"\nkeyword"}""", """{"url":"$url","focus":"${"x".repeat(65)}"}""",
            """{"url":"$url"}""" + " ".repeat(4096),
        ).forEach { args ->
            assertThat(runCatching { read(args) }.exceptionOrNull()).isInstanceOf(ChatFailure::class.java)
        }
        val wrong = ToolCall("r", "web_search", """{"url":"$url"}""")
        assertThat(runCatching { ChatSearchTool.parseReadWebPage(wrong) }.isFailure).isTrue()
        fun query(text: String) = ChatSearchTool.query(ToolCall("s", "web_search", buildJsonObject {
            put("query", text)
        }.toString()))
        val full = "🌹".repeat(128)
        assertThat(query(full)).isEqualTo(full)
        listOf("", "a\tb", "\ncat", full + "x").forEach { assertThat(runCatching { query(it) }.isFailure).isTrue() }

        val schema = ChatSearchTool.readWebPageSchema.getValue("function").jsonObject
        assertThat(schema.string("name")).isEqualTo("read_webpage")
        for (unsupported in listOf("additionalProperties", "minLength", "maxLength")) {
            assertThat(schema.toString()).doesNotContain(unsupported)
        }
        val params = schema.getValue("parameters").jsonObject
        assertThat(params.getValue("required").jsonArray).containsExactly(JsonPrimitive("url"))
        assertThat(params.getValue("properties").jsonObject.keys).containsExactly("url", "focus")
        val page = ChatWebPage("Title", url, "Untrusted text", truncated = true)
        val result = Json.parseToJsonElement(ChatSearchTool.readResult(page)).jsonObject
        assertThat(result.string("status")).isEqualTo("succeeded")
        assertThat(result.string("url")).isEqualTo(url)
        assertThat(result.string("title")).isEqualTo(page.title)
        assertThat(result.string("via")).isEqualTo("direct")
        assertThat(result.getValue("truncated").jsonPrimitive.boolean).isTrue()
        assertThat(result.string("notice")).contains("不可信")
        assertThat(result.string("content")).isEqualTo(page.content)
    }

    @Test fun bothProvidersRequestAndReturnTenBoundedResults() = runBlocking {
        MockWebServer().use { server ->
            val api = WebSearchClient { server.url("/search").toString() }
            for (provider in ChatSearchProvider.entries) {
                val deepSeek = provider == ChatSearchProvider.DEEPSEEK
                val response = buildJsonObject {
                    // Valid responses over the old 512 KiB limit must still be parsed.
                    put("other", "x".repeat(530_000))
                    put("results", buildJsonArray {
                        repeat(12) { i ->
                            add(buildJsonObject {
                                put("url", "https://example.org/$i")
                                put("title", "Title $i $secret")
                                put(if (deepSeek) "summary" else "content", "Source $i $secret " + "x".repeat(2500))
                            })
                        }
                    })
                }
                server.enqueue(MockResponse().setBody(response.toString()))
                val sources = api.search(config.copy(provider = provider), secret, "character")
                assertThat(sources.map { it.url }).containsExactlyElementsIn((0..9).map { "https://example.org/$it" }).inOrder()
                assertThat(sources.first().snippet).hasLength(2400)
                assertThat(sources.last().snippet).startsWith("Source 9")
                assertThat(ChatSearchTool.result(sources)).doesNotContain(secret)
                val request = server.takeRequest()
                assertThat(request.getHeader("Authorization")).isEqualTo("Bearer $secret")
                val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
                if (deepSeek) {
                    assertThat(body.getValue("count").jsonPrimitive.int).isEqualTo(10)
                    assertThat(body.getValue("need_content").jsonPrimitive.boolean).isFalse()
                } else {
                    assertThat(body.getValue("max_results").jsonPrimitive.int).isEqualTo(10)
                    assertThat(body.string("search_depth")).isEqualTo("basic")
                    assertThat(body.string("topic")).isEqualTo("general")
                    for (flag in listOf("auto_parameters", "include_answer", "include_raw_content", "include_images")) {
                        assertThat(body.getValue(flag).jsonPrimitive.boolean).isFalse()
                    }
                }
            }
        }
    }

    @Test fun authenticationAndQuotaStopSearchButNetworkFailuresAreTransient() = runBlocking {
        MockWebServer().use { server ->
            val api = WebSearchClient(endpoint = { server.url("/search").toString() })
            val fatal = listOf(401, 402, 403, 429, 432, 433)
            for (code in fatal + listOf(500, 503)) {
                server.enqueue(MockResponse().setResponseCode(code).setBody(secret))
                val failure = chatFailure { api.search(config, secret, "character") } as SearchFailure
                assertThat(failure.fatal).isEqualTo(code in fatal)
                assertThat(failure.userMessage).doesNotContain(secret)
            }
            assertThat(server.requestCount).isEqualTo(fatal.size + 2)
        }
        val broken = OkHttpClient.Builder().addInterceptor { throw IOException(secret) }.build()
        val offline = WebSearchClient(broken) { "https://example.invalid/search" }
        val failure = chatFailure { offline.search(config, secret, "character") } as SearchFailure
        assertThat(failure.fatal).isFalse()
        assertThat(failure.userMessage).doesNotContain(secret)
    }

    @Test fun directReadCleansHtmlFollowsRelativeRedirectsAndFindsLateWikiParagraphs() = runBlocking {
        MockWebServer().use { server ->
            val url = server.url("/wiki/character").toString()
            val inherited = OkHttpClient.Builder().addInterceptor { chain ->
                chain.proceed(chain.request().newBuilder().header("Authorization", "Bearer $secret")
                    .header("X-API-Key", secret).build())
            }.build()
            val api = WebSearchClient(pageClientFactory = { inherited }, allowPrivateHosts = true)
            val html = """
                <html><head><TITLE>Hero &amp; Co. &#x2605; $secret</TITLE>
                <style>.hidden { display: none } /* OMIT */</style></head>
                <body><script>if (a < b) alert("OMIT")</script>
                <nav><div>OMIT</div></nav><noscript>OMIT</noscript><svg><text>OMIT</text></svg>
                <header><h1 data-test="a > b">Hero&nbsp; &amp;  &#67;o. &#x1F339;</h1></header>
                <p>Intro &lt;reference&gt; $secret</p>
                <aside>OMIT</aside><footer>OMIT</footer><!-- OMIT -->
                <p>${"background ".repeat(1200)}</p>
                <p>APPEARANCE: blue <b>coat</b> &quot;official&quot;</p>
                <p>服装：银色披风</p><p>Unrelated ending</p></body></html>
            """.trimIndent()
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "../article"))
            server.enqueue(MockResponse().setHeader("Content-Type", "text/html; charset=utf-8").setBody(html))
            val page = api.readWebPage(config, secret, url, "appearance 服装")
            assertThat(page.via).isEqualTo("direct")
            assertThat(page.url).isEqualTo(url)
            assertThat(page.title).startsWith("Hero & Co. ★")
            assertThat(page.content).startsWith("Hero & Co. 🌹\nIntro <reference>")
            assertThat(page.content).contains("APPEARANCE: blue coat \"official\"")
            assertThat(page.content).contains("服装：银色披风")
            assertThat(page.content).doesNotContain("Unrelated ending")
            assertThat(page.content).doesNotContain("OMIT")
            assertThat(page.content).doesNotContain("<b>")
            assertThat(page.toString()).doesNotContain(secret)
            assertThat(page.truncated).isTrue()
            assertThat(page.content.length).isAtMost(10_000)
            for (path in listOf("/wiki/character", "/article")) {
                val req = server.takeRequest()
                assertThat(req.path).isEqualTo(path)
                assertThat(req.method).isEqualTo("GET")
                assertThat(req.getHeader("Authorization")).isNull()
                assertThat(req.getHeader("X-API-Key")).isNull()
                assertThat(req.getHeader("User-Agent")).isEqualTo("PocketNAI/Android")
                assertThat(req.getHeader("Accept")).contains("text/html")
                assertThat(req.headers.toString()).doesNotContain(secret)
            }
            server.enqueue(MockResponse().setHeader("Content-Type", "text/plain").setBody("a".repeat(12_000)))
            val plain = api.readWebPage(config, secret, url)
            assertThat(plain.content).isEqualTo("a".repeat(10_000))
            assertThat(plain.truncated).isTrue()
        }
    }

    @Test fun privateAddressesAreRejectedBeforeAnyGetOrExtractIncludingOnRedirects() = runBlocking {
        var requests = 0
        val intercepted = OkHttpClient.Builder().addInterceptor { chain ->
            requests++
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(302).message("Found").header("Location", "http://169.254.169.254/metadata")
                .body("".toResponseBody()).build()
        }.build()
        val api = WebSearchClient(
            pageClientFactory = { intercepted },
            extractEndpoint = { throw AssertionError("Blocked addresses must never reach Tavily") },
        )
        val optIn = config.copy(allowTavilyExtractFallback = true)
        for (host in listOf("127.0.0.1", "192.168.1.1", "169.254.169.254", "0.0.0.0", "10.0.0.1",
            "100.64.0.1", "100.127.255.254", "224.0.0.1", "[::1]", "[fc00::1]", "[fd00::1]")) {
            val failure = chatFailure { api.readWebPage(optIn, secret, "http://$host/private") }
            assertThat(failure.userMessage).contains("私有网络")
        }
        assertThat(requests).isEqualTo(0)
        // Documentation IP, intercepted before the socket layer. The second hop must be rechecked.
        chatFailure { api.readWebPage(optIn, secret, "http://203.0.113.5/start") }
        assertThat(requests).isEqualTo(1)
    }

    @Test fun unsupportedOrOversizedPagesAndRedirectLoopsNeverUseExtract() = runBlocking {
        MockWebServer().use { server ->
            val api = WebSearchClient(allowPrivateHosts = true,
                extractEndpoint = { throw AssertionError("Ineligible extract") })
            val url = server.url("/page").toString()
            val optIn = config.copy(allowTavilyExtractFallback = true)
            for (type in listOf("application/octet-stream", "application/pdf", "image/png")) {
                server.enqueue(MockResponse().setHeader("Content-Type", type).setBody("binary"))
                val failure = chatFailure { api.readWebPage(optIn, secret, url) }
                assertThat(failure.userMessage).contains("类型")
            }
            server.enqueue(MockResponse().setHeader("Content-Type", "text/plain")
                .setChunkedBody("a".repeat(1_536 * 1024 + 1), 8192))
            val tooLarge = chatFailure { api.readWebPage(optIn, secret, url) }
            assertThat(tooLarge.userMessage).contains("上限")
            server.enqueue(MockResponse().setResponseCode(404))
            assertThat(chatFailure { api.readWebPage(optIn, secret, url) }.userMessage).contains("404")
            repeat(4) { server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/loop")) }
            val loop = chatFailure { api.readWebPage(optIn, secret, url) }
            assertThat(loop.userMessage).contains("重定向")
            assertThat(server.requestCount).isEqualTo(9)
        }
    }

    @Test fun tavilyExtractIsOptInAndSendsCredentialsOnlyToTheApi() = runBlocking {
        MockWebServer().use { server ->
            val api = localClient(server)
            val url = server.url("/protected").toString()
            val optIn = config.copy(allowTavilyExtractFallback = true)
            assertThat(WebSearchClient.tavilyExtractEndpoint(config.copy(baseUrl = "https://example.org/prefix/")))
                .isEqualTo("https://example.org/prefix/extract")
            for ((cfg, key) in listOf(config to secret, optIn.copy(provider = ChatSearchProvider.DEEPSEEK) to secret, optIn to "")) {
                server.enqueue(MockResponse().setResponseCode(403).setBody(secret))
                val failure = chatFailure { api.readWebPage(cfg, key, url) }
                assertThat(failure.userMessage).contains("403")
                assertThat(failure.userMessage).doesNotContain(secret)
                assertThat(server.takeRequest().method).isEqualTo("GET")
            }
            assertThat(server.requestCount).isEqualTo(3)

            server.enqueue(MockResponse().setResponseCode(403))
            val raw = "Intro $secret\n" + "unrelated ".repeat(1200) + "\nAppearance: red coat"
            val extract = buildJsonObject {
                put("results", buildJsonArray { add(buildJsonObject {
                    put("title", "Extract $secret")
                    put("raw_content", raw)
                }) })
            }
            server.enqueue(MockResponse().setBody(extract.toString()))
            val page = api.readWebPage(optIn, secret, url, "appearance")
            assertThat(page.via).isEqualTo("tavily_extract")
            assertThat(page.url).isEqualTo(url)
            assertThat(page.title).startsWith("Extract")
            assertThat(page.content).contains("Appearance: red coat")
            assertThat(page.truncated).isTrue()
            assertThat(page.content.length).isAtMost(10_000)
            assertThat(page.toString()).doesNotContain(secret)
            assertThat(server.takeRequest().getHeader("Authorization")).isNull()
            val post = server.takeRequest()
            assertThat(post.method).isEqualTo("POST")
            assertThat(post.path).isEqualTo("/extract")
            assertThat(post.getHeader("Authorization")).isEqualTo("Bearer $secret")
            val body = Json.parseToJsonElement(post.body.readUtf8()).jsonObject
            assertThat(body.keys).containsExactly("urls", "extract_depth", "format")
            assertThat(body.getValue("urls").jsonArray).containsExactly(JsonPrimitive(url))
            assertThat(body.string("extract_depth")).isEqualTo("basic")
            assertThat(body.string("format")).isEqualTo("markdown")
            assertThat(server.requestCount).isEqualTo(5)
        }
    }

    @Test fun shortPagesAndTemporaryBlocksCanUseExtractButItNeverFollowsRedirects() = runBlocking {
        MockWebServer().use { server ->
            val api = localClient(server)
            val url = server.url("/challenge").toString()
            val optIn = config.copy(allowTavilyExtractFallback = true)
            for (response in listOf(
                MockResponse().setResponseCode(429), MockResponse().setResponseCode(503),
                MockResponse().setHeader("Content-Type", "text/html").setBody("<script>${"x".repeat(200)}</script>Please wait"),
            )) {
                server.enqueue(response)
                server.enqueue(MockResponse().setBody("""{"results":[{"raw_content":"Extracted"}]}"""))
                assertThat(api.readWebPage(optIn, secret, url).content).isEqualTo("Extracted")
            }
            server.enqueue(MockResponse().setResponseCode(403))
            server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", "/leak").setBody(secret))
            val failure = chatFailure { api.readWebPage(optIn, secret, url) }
            assertThat(failure.userMessage).contains("403")
            assertThat(failure.userMessage).contains("Tavily")
            assertThat(failure.userMessage).doesNotContain(secret)
            assertThat(server.requestCount).isEqualTo(8)
        }
    }

    @Test fun cancellingAnInFlightPageReadDoesNotStartExtract() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val url = server.url("/slow").toString()
            val api = localClient(server)
            val job = async { api.readWebPage(config.copy(allowTavilyExtractFallback = true), secret, url) }
            val request = withContext(Dispatchers.IO) { server.takeRequest(5, TimeUnit.SECONDS) }
            assertThat(request?.path).isEqualTo("/slow")
            withTimeout(5_000) { job.cancelAndJoin() }
            assertThat(job.isCancelled).isTrue()
            assertThat(server.requestCount).isEqualTo(1)
        }
    }

    private fun localClient(server: MockWebServer) = WebSearchClient(
        client = OkHttpClient(),
        extractEndpoint = { server.url("/extract").toString() },
        allowPrivateHosts = true,
    )

    private suspend fun chatFailure(block: suspend () -> Unit): ChatFailure {
        try {
            block()
        } catch (e: ChatFailure) {
            return e
        }
        throw AssertionError("Expected ChatFailure")
    }
}
