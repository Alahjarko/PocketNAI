package net.pocketnai.data.network

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import net.pocketnai.core.ErrorCode
import net.pocketnai.core.Outcome
import net.pocketnai.data.repo.recordStreamingFailure
import net.pocketnai.domain.model.ImageModel
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException

class NovelAiErrorMapperTest {
    @Test fun busyRejectionsAndUncertainOutcomesStayDistinct() {
        fun code(status: Int, body: String?) = NovelAiErrorMapper.fromHttpStatus(status, body, null).code
        assertThat(code(429, null)).isEqualTo(ErrorCode.RATE_LIMITED)
        for (status in listOf(400, 503, 529)) {
            for (detail in listOf("Concurrent generation lock", "too many requests", "RATE_LIMIT_EXCEEDED",
                "Server busy", "请求过于繁忙")) {
                assertThat(code(status, detail)).isEqualTo(ErrorCode.RATE_LIMITED)
            }
        }
        assertThat(code(400, "invalid size")).isEqualTo(ErrorCode.INVALID_PARAMS)
        assertThat(code(401, null)).isEqualTo(ErrorCode.TOKEN_INVALID)
        assertThat(code(402, null)).isEqualTo(ErrorCode.INSUFFICIENT_ANLAS)
        assertThat(code(503, "internal server error")).isEqualTo(ErrorCode.SERVER_ERROR)
        assertThat(code(503, """{"error":"internal error","prompt":"busy street","seed":429}""")).isEqualTo(ErrorCode.SERVER_ERROR)
        assertThat(code(503, """{"error":{"code":"server_busy"}}""")).isEqualTo(ErrorCode.RATE_LIMITED)
        for (error in listOf(SocketTimeoutException(), IOException("connection lost"))) {
            assertThat(NovelAiErrorMapper.fromTransportError(error).code).isEqualTo(ErrorCode.TIMEOUT_UNCERTAIN)
        }
    }

    @Test fun busyStreamErrorsNeverDisableStreaming() {
        var failures = 0
        fun classify(data: String): ErrorCode {
            val frame = SseFrameReader.Frame("error", data)
            val error = GenerationStreamParser.parse(frame, Json) as GenerationStreamParser.Event.StreamError
            return NovelAiErrorMapper.fromStreamError(error.message).recordStreamingFailure { failures++; true }.code
        }
        for (data in listOf("""{"message":"Too many concurrent requests"}""", """{"error":"busy"}""",
            """{"error":{"code":"rate_limit_exceeded","message":"Rejected"}}""",
            """{"statusCode":429,"message":"Rejected"}""", """{"detail":"Too many active tasks"}""",
            "请求过于繁忙", "HTTP 429", "rate limit exceeded")) {
            assertThat(classify(data)).isEqualTo(ErrorCode.RATE_LIMITED)
        }
        assertThat(failures).isEqualTo(0)
        assertThat(classify("""{"message":"unexpected stream end"}""")).isEqualTo(ErrorCode.SERVER_ERROR)
        assertThat(failures).isEqualTo(1)
    }

    @Test fun zipAndStreamingPostsDoNotRetryAfterBusyResponse() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val client = OkHttpClient()
            val api = OkHttpNovelAiApi(server.url("/").toString().trimEnd('/'), { client }, Json)
            val payload = JsonObject(emptyMap())
            repeat(2) {
                server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0").setBody("busy"))
            }
            server.enqueue(MockResponse().setResponseCode(429))
            server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream")
                .setBody("event: error\ndata: {\"message\":\"Too many concurrent requests\"}\n\n"))
            repeat(2) {
                server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0").setBody("busy"))
            }
            server.enqueue(MockResponse().setResponseCode(500))
            val file = File.createTempFile("offline", ".zip")
            try {
                val zip = api.generateImage("fixture", payload, file) as Outcome.Failure
                assertThat(zip.error.code).isEqualTo(ErrorCode.RATE_LIMITED)
                assertThat(server.requestCount).isEqualTo(1)
                repeat(2) {
                    val stream = api.generateImageStream("fixture", payload).toList().single() as GenerationStreamEvent.Failed
                    assertThat(stream.error.code).isEqualTo(ErrorCode.RATE_LIMITED)
                    assertThat(server.requestCount).isEqualTo(2 + it)
                }
                val events = api.generateImageStream("fixture", payload).toList()
                val rejected = events.filterIsInstance<GenerationStreamEvent.StreamError>().single()
                assertThat(NovelAiErrorMapper.fromStreamError(rejected.message).code).isEqualTo(ErrorCode.RATE_LIMITED)
                assertThat(server.requestCount).isEqualTo(4)
                val vibe = api.encodeVibe("fixture", ImageModel.V4_5_FULL, "AAAA", 0.5) as Outcome.Failure
                assertThat(vibe.error.code).isEqualTo(ErrorCode.RATE_LIMITED)
                val upscale = api.upscaleImage("fixture", "AAAA", file) as Outcome.Failure
                assertThat(upscale.error.code).isEqualTo(ErrorCode.RATE_LIMITED)
                assertThat(server.requestCount).isEqualTo(6)
            } finally {
                file.delete()
            }
        }
    }
}
