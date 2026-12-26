package net.pocketnai.data.chat

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import net.pocketnai.data.network.singleUseImageBody
import net.pocketnai.domain.chat.*
import okhttp3.Authenticator
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit

internal class SearchFailure(userMessage: String, val fatal: Boolean = false) : ChatFailure(userMessage)

private class DirectReadBlocked(reason: String) : ChatFailure("无法直接读取网页正文（$reason）")

class WebSearchClient(
    private val client: OkHttpClient = OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS).callTimeout(45, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false).followRedirects(false).followSslRedirects(false).build(),
    private val endpoint: (ChatSearchConfig) -> String = ::searchEndpoint,
    private val pageClientFactory: () -> OkHttpClient = { defaultPageClient },
    private val extractEndpoint: (ChatSearchConfig) -> String = ::tavilyExtractEndpoint,
    private val allowPrivateHosts: Boolean = false,
) : ChatSearchClient {
    // Keep the original trailing-lambda forms when the endpoint is supplied positionally.
    constructor(searchUrl: (ChatSearchConfig) -> String) : this(endpoint = searchUrl)
    constructor(client: OkHttpClient, searchUrl: (ChatSearchConfig) -> String) :
        this(client = client, endpoint = searchUrl)

    override suspend fun search(config: ChatSearchConfig, key: String, query: String): List<ChatSearchSource> = withContext(Dispatchers.IO) {
        if (!config.enabled || key.isBlank()) throw ChatFailure("请先配置并开启搜索服务")
        if (query.contains(key)) throw ChatFailure("检索词不能包含 API Key")
        val payload = buildJsonObject {
            put("query", query)
            if (config.provider == ChatSearchProvider.DEEPSEEK) {
                put("count", ChatSearchTool.MAX_RESULTS_PER_SEARCH)
                put("need_content", false)
            } else {
                put("topic", "general")
                put("search_depth", "basic")
                put("max_results", ChatSearchTool.MAX_RESULTS_PER_SEARCH)
                put("auto_parameters", false)
                put("include_answer", false)
                put("include_raw_content", false)
                put("include_images", false)
            }
        }
        try {
            val root = post(endpoint(config), key, payload, MAX_SEARCH_BYTES)
            val rows = root["results"] as? JsonArray ?: throw SearchFailure("搜索响应格式不兼容")
            rows.take(ChatSearchTool.MAX_RESULTS_PER_SEARCH).mapNotNull { row ->
                val item = row as? JsonObject ?: return@mapNotNull null
                val url = item.string("url")?.let(ChatSearchTool::safeUrl) ?: return@mapNotNull null
                if (key in url) return@mapNotNull null
                val snippet = if (config.provider == ChatSearchProvider.DEEPSEEK)
                    item.string("summary")?.takeIf { it.isNotBlank() } ?: item.string("snippet").orEmpty()
                else item.string("content").orEmpty()
                ChatSearchSource(
                    item.string("title").orEmpty().replace(key, "[API Key 已隐藏]").take(200),
                    url,
                    snippet.replace(key, "[API Key 已隐藏]").take(2400),
                )
            }.distinctBy { it.url }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ChatFailure) {
            throw e
        } catch (_: IOException) {
            currentCoroutineContext().ensureActive()
            throw SearchFailure("搜索连接失败或超时，未自动重试")
        } catch (_: Exception) {
            throw SearchFailure("搜索响应格式不兼容")
        }
    }

    private suspend fun post(url: String, key: String, payload: JsonObject, limit: Long): JsonObject {
        val request = Request.Builder().url(url).header("Authorization", "Bearer $key")
            .header("User-Agent", USER_AGENT)
            .post(payload.toString().toRequestBody("application/json".toMediaType()).singleUseImageBody()).build()
        val api = client.newBuilder().retryOnConnectionFailure(false)
            .followRedirects(false).followSslRedirects(false).build()
        return api.executeCancellable(request) { response ->
            if (!response.isSuccessful) throw when (val code = response.code) {
                401, 403 -> SearchFailure("搜索 API Key 无效或无权限", fatal = true)
                402, 429, 432, 433 -> SearchFailure("搜索额度不足或受到限流，未自动重试", fatal = true)
                in 300..399 -> SearchFailure("搜索地址发生重定向，请配置最终服务地址")
                else -> SearchFailure("搜索服务失败（HTTP $code），未自动重试")
            }
            val body = response.body ?: throw SearchFailure("搜索响应为空")
            Json.parseToJsonElement(body.readBounded(limit) { SearchFailure("搜索响应过大") }).jsonObject
        }
    }

    override suspend fun readWebPage(
        config: ChatSearchConfig, key: String, url: String, focus: String?,
    ): ChatWebPage = withContext(Dispatchers.IO) {
        val target = ChatSearchTool.safeUrl(url)?.toHttpUrlOrNull() ?: throw ChatFailure("网页链接不合法")
        if (key.isNotBlank() && key in url) throw ChatFailure("网页链接不能包含 API Key")
        try {
            val page = readDirect(target, key)
            if (page.content.length < 120) throw DirectReadBlocked("正文过短或需要人机验证")
            page.toPage(url, key, focus)
        } catch (blocked: DirectReadBlocked) {
            if (config.provider != ChatSearchProvider.TAVILY || !config.allowTavilyExtractFallback || key.isBlank())
                throw blocked
            currentCoroutineContext().ensureActive()
            try {
                extract(config, key, url).toPage(url, key, focus, via = "tavily_extract")
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                throw ChatFailure("${blocked.userMessage}，Tavily 也未能提取正文")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ChatFailure) {
            throw e
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            throw ChatFailure("无法直接读取网页正文，请检查网络连接和网页地址")
        }
    }

    private suspend fun extract(config: ChatSearchConfig, key: String, url: String): WebPageText {
        val payload = buildJsonObject {
            put("urls", JsonArray(listOf(JsonPrimitive(url))))
            put("extract_depth", "basic")
            put("format", "markdown")
        }
        val root = post(extractEndpoint(config), key, payload, MAX_PAGE_BYTES)
        val item = (root["results"] as? JsonArray)?.firstOrNull() as? JsonObject
            ?: throw ChatFailure("Tavily 未返回网页")
        val text = (item["raw_content"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
            ?.takeIf { it.isNotEmpty() } ?: throw ChatFailure("Tavily 未返回正文")
        return WebPageText(item.string("title").orEmpty(), text)
    }

    private suspend fun readDirect(target: HttpUrl, key: String): WebPageText {
        var current = target
        val base = pageClientFactory()
        for (hop in 0..MAX_REDIRECTS) {
            currentCoroutineContext().ensureActive()
            val url = current
            if (ChatSearchTool.safeUrl(url.toString()) == null) throw ChatFailure("网页链接不合法")
            if (key.isNotBlank() && key in url.toString()) throw ChatFailure("网页链接不能包含 API Key")
            val http = pageClientForHost(base, url.host)
            val request = Request.Builder().url(url).get()
                .header("Accept", "text/html,application/xhtml+xml,text/plain;q=0.9,*/*;q=0.8")
                .header("User-Agent", USER_AGENT).build()
            val page = http.executeCancellable(request) { response ->
                when {
                    response.isRedirect -> {
                        if (hop == MAX_REDIRECTS) throw ChatFailure("网页重定向次数过多")
                        current = response.header("Location")?.let(url::resolve)
                            ?: throw ChatFailure("网页重定向链接不合法")
                        null
                    }
                    response.code in setOf(403, 429, 503) -> throw DirectReadBlocked("HTTP ${response.code}")
                    !response.isSuccessful -> throw ChatFailure("无法直接读取网页正文（HTTP ${response.code}）")
                    else -> readPageBody(response.body)
                }
            }
            if (page != null) return page
        }
        throw ChatFailure("网页重定向次数过多")
    }

    private fun pageClientForHost(base: OkHttpClient, host: String): OkHttpClient {
        val builder = base.newBuilder().followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).authenticator(Authenticator.NONE)
            .addNetworkInterceptor { chain ->
                // Also strip credentials introduced by an injected client's interceptors.
                val request = chain.request().newBuilder()
                    .removeHeader("Authorization").removeHeader("X-API-Key").build()
                chain.proceed(request)
            }
        if (!allowPrivateHosts) {
            val addresses = InetAddress.getAllByName(host).toList()
            if (addresses.isEmpty() || addresses.any { it.isPrivateAddress() })
                throw ChatFailure("不允许读取本地或私有网络地址")
            // Direct connections must use the very same answers we checked. A custom HTTP
            // proxy may require a separate lookup of its own (possibly local) endpoint.
            builder.dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    if (hostname == host) addresses else base.dns.lookup(hostname)
            })
        }
        return builder.build()
    }

    private fun InetAddress.isPrivateAddress(): Boolean {
        if (isAnyLocalAddress || isLoopbackAddress || isLinkLocalAddress || isSiteLocalAddress || isMulticastAddress) return true
        val bytes = address
        val first = bytes[0].toInt() and 0xff
        return if (bytes.size == 4) {
            first == 0 || first >= 240 || (first == 100 && (bytes[1].toInt() and 0xff) in 64..127)
        } else {
            (first and 0xfe) == 0xfc || (0 until 12).all { bytes[it].toInt() == 0 }
        }
    }

    private suspend fun readPageBody(body: ResponseBody?): WebPageText {
        if (body == null) throw DirectReadBlocked("网页正文为空")
        val type = body.contentType()
        if (type == null && body.contentLength() == 0L) throw DirectReadBlocked("网页正文为空")
        val mime = type?.let { "${it.type}/${it.subtype}" }
        val html = when (mime) {
            "text/html", "text/xhtml", "application/xhtml+xml" -> true
            "text/plain", "text/markdown", "text/x-markdown", "application/markdown",
            "application/xml", "text/xml", "application/json", "text/json" -> false
            else -> throw ChatFailure("不支持此网页类型，请选择 HTML 或纯文本网页")
        }
        val raw = body.readBounded(MAX_PAGE_BYTES) { ChatFailure("网页正文超过读取上限") }
        return if (html) WebPageText.fromHtml(raw) else WebPageText("", raw.trim())
    }

    private suspend fun ResponseBody.readBounded(limit: Long, tooLarge: () -> ChatFailure): String {
        if (contentLength() > limit) throw tooLarge()
        val source = source()
        val buffer = Buffer()
        while (true) {
            currentCoroutineContext().ensureActive()
            if (source.read(buffer, minOf(8192L, limit + 1 - buffer.size)) == -1L) break
            if (buffer.size > limit) throw tooLarge()
        }
        return buffer.readString(contentType()?.charset() ?: Charsets.UTF_8).removePrefix("\uFEFF")
    }

    private suspend fun <T> OkHttpClient.executeCancellable(request: Request, read: suspend (Response) -> T): T = coroutineScope {
        ensureActive()
        val call = newCall(request)
        val cancellation = launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { call.cancel() }
        }
        try {
            call.execute().use { read(it) }
        } finally {
            cancellation.cancel()
        }
    }

    companion object {
        private const val USER_AGENT = "PocketNAI/Android"
        private const val MAX_SEARCH_BYTES = 1024L * 1024
        private const val MAX_PAGE_BYTES = 1_536L * 1024
        private const val MAX_REDIRECTS = 3

        internal val defaultPageClient: OkHttpClient by lazy {
            pageClient(OkHttpClient.Builder().proxy(Proxy.NO_PROXY))
        }

        internal fun pageClient(builder: OkHttpClient.Builder): OkHttpClient = builder
            .connectTimeout(10, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(25, TimeUnit.SECONDS).retryOnConnectionFailure(false)
            .followRedirects(false).followSslRedirects(false).build()

        fun searchEndpoint(config: ChatSearchConfig): String = ChatProtocol.endpoint(config.baseUrl,
            if (config.provider == ChatSearchProvider.TAVILY) "search"
            else if (config.baseUrl.trim().trimEnd('/').endsWith("/v1")) "tools/search" else "v1/tools/search")

        fun tavilyExtractEndpoint(config: ChatSearchConfig): String = ChatProtocol.endpoint(config.baseUrl, "extract")
    }
}
