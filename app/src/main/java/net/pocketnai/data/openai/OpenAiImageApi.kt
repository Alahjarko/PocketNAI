package net.pocketnai.data.openai

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.*
import net.pocketnai.core.ErrorCode
import net.pocketnai.data.network.isRateLimitResponse
import net.pocketnai.data.network.singleUseImageBody
import net.pocketnai.domain.openai.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.io.FilterInputStream
import java.util.concurrent.TimeUnit

data class OpenAiImageResponse(val data: List<String>, val snapshot: OpenAiImageSnapshot)
class OpenAiImageFailure(
    val uncertain: Boolean,
    override val message: String,
    val code: ErrorCode = if (uncertain) ErrorCode.TIMEOUT_UNCERTAIN else ErrorCode.INVALID_PARAMS,
) : IOException(message)
fun interface OpenAiImagesTransport {
    suspend fun generate(key: String, params: OpenAiImageParams, images: List<String>): OpenAiImageResponse
}

@Serializable
private data class ImageWireResult(
    val data: List<ImageWireData> = emptyList(),
    val usage: JsonElement? = null,
    val size: String? = null,
    val quality: String? = null,
    val background: String? = null,
)
@Serializable
private data class ImageWireData(val b64_json: String? = null)

/** Single POST, with no redirects, fallback or transport retries. No raw response errors are surfaced. */
@OptIn(ExperimentalSerializationApi::class)
class OpenAiImageApi(
    client: OkHttpClient = OkHttpClient.Builder().connectTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS).readTimeout(600, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false).followRedirects(false).followSslRedirects(false).build(),
    private val baseUrl: String = "https://api.openai.com/v1",
) : OpenAiImagesTransport {
    private val client = client.newBuilder().retryOnConnectionFailure(false)
        .followRedirects(false).followSslRedirects(false).build()
    override suspend fun generate(key: String, params: OpenAiImageParams, images: List<String>): OpenAiImageResponse = withContext(Dispatchers.IO) {
        params.validate(images.size)?.let { throw OpenAiImageFailure(false, it) }
        require(images.size <= 16)
        val payload = payload(params, images)
        val encoded = payload.toString().toRequestBody("application/json".toMediaType())
        val request = Request.Builder().url(baseUrl.trimEnd('/') + if (images.isEmpty()) "/images/generations" else "/images/edits")
            .header("Authorization", "Bearer $key")
            .post(encoded.singleUseImageBody()).build()
        try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw httpFailure(response)
                val body = response.body ?: throw OpenAiImageFailure(true, "OpenAI 未返回图片，可能已计费")
                // Decode JSON from the stream: never duplicate the entire base64 response as a second String.
                val bounded = object : FilterInputStream(body.byteStream()) {
                    private var total = 0L
                    private fun account(count: Int): Int {
                        if (count > 0) total += count
                        if (total > 64L * 1024 * 1024) throw OpenAiImageFailure(true,
                            "图片响应超过本机读取上限，可能已计费，请减少张数或尺寸")
                        return count
                    }
                    override fun read(): Int = super.read().also { if (it >= 0) account(1) }
                    override fun read(bytes: ByteArray, offset: Int, length: Int): Int = account(`in`.read(bytes, offset, length))
                }
                val obj = OpenAiImageCodec.json.decodeFromStream<ImageWireResult>(bounded)
                val data = obj.data.mapNotNull { it.b64_json }
                if (data.isEmpty() || data.size > params.count) throw OpenAiImageFailure(true, "OpenAI 返回的图片数量异常，可能已计费")
                val usage = parseUsage(obj.usage, hasImages = images.isNotEmpty())
                OpenAiImageResponse(data, OpenAiImageSnapshot(params, usage, obj.size, obj.quality, obj.background))
            }
        } catch (e: CancellationException) { throw e }
        catch (e: OpenAiImageFailure) { throw e }
        catch (_: IOException) { throw OpenAiImageFailure(true, "OpenAI 请求超时或连接中断，可能已计费，未自动重试") }
        catch (_: Exception) { throw OpenAiImageFailure(true, "OpenAI 响应无法完整读取，可能已计费，未自动重试") }
    }

    private fun httpFailure(response: okhttp3.Response): OpenAiImageFailure {
        val status = response.code
        if (status == 429 || ((status == 503 || status == 529) && isRateLimitResponse(response.peekBody(4096).string()))) {
            return OpenAiImageFailure(false, if (status == 429) "OpenAI 配额不足或请求频率受限，请在平台检查额度"
                else "OpenAI 请求过于繁忙，请稍后再试，未自动重试", ErrorCode.RATE_LIMITED)
        }
        return when (status) {
            400, 422 -> OpenAiImageFailure(false, "OpenAI 拒绝了参数或图片内容，请检查描述、尺寸及参考图")
            401 -> OpenAiImageFailure(false, "OpenAI API 密钥无效或已失效", ErrorCode.TOKEN_INVALID)
            403 -> OpenAiImageFailure(false, "当前项目没有该模型的访问权限，或需要完成组织验证", ErrorCode.TOKEN_INVALID)
            in 500..599 -> OpenAiImageFailure(true, "OpenAI 服务异常，结果及计费待确认，本次请求未重试")
            else -> OpenAiImageFailure(false, "OpenAI 请求失败（HTTP $status），未重试")
        }
    }

    companion object {
        /** Bad or incomplete billing metadata must not discard otherwise valid generated images. */
        internal fun parseUsage(raw: JsonElement?, hasImages: Boolean): OpenAiImageUsage? = runCatching {
            val u = raw as? JsonObject ?: return null
            fun JsonObject.tokens(key: String): Long? = this[key]?.jsonPrimitive?.longOrNull
            val details = u["input_tokens_details"] as? JsonObject
            val text = details?.tokens("text_tokens") ?: if (!hasImages) u.tokens("input_tokens") else null
            val image = details?.tokens("image_tokens") ?: if (!hasImages) 0L else null
            val outputDetails = u["output_tokens_details"] as? JsonObject
            // These models only bill image output. Never silently price non-image output at the image rate.
            if (outputDetails?.tokens("text_tokens")?.let { it != 0L } == true) return null
            val output = outputDetails?.tokens("image_tokens") ?: u.tokens("output_tokens")
            if (text == null || image == null || output == null || minOf(text, image, output) < 0) return null
            u.tokens("input_tokens")?.let { if (it < text || it - text != image) return null }
            u.tokens("output_tokens")?.let { if (it != output) return null }
            OpenAiImageUsage(text, image, output)
        }.getOrNull()

        fun payload(params: OpenAiImageParams, images: List<String> = emptyList()): JsonObject = buildJsonObject {
            put("model", params.model); put("prompt", params.prompt); put("n", params.count)
            put("size", params.size); put("quality", params.quality); put("output_format", params.outputFormat)
            put("background", params.background); put("moderation", params.moderation)
            if (params.supportsComplexity) put("complexity", params.complexity)
            if (params.hasCompression) put("output_compression", params.compression)
            if (params.isAnimated) {
                put("frame_count", params.frameCount)
                put("frame_duration_ms", params.frameDurationMs)
            }
            if (images.isNotEmpty()) put("images", buildJsonArray {
                images.forEach { add(buildJsonObject { put("image_url", it) }) }
            })
        }
    }
}
