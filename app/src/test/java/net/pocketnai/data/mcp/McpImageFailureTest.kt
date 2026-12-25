package net.pocketnai.data.mcp

import com.google.common.truth.Truth.assertThat
import net.pocketnai.core.AppError
import net.pocketnai.core.ErrorCode
import net.pocketnai.domain.chat.ChatFailure
import net.pocketnai.ui.generate.novelAiChatFailure
import org.junit.Test

class McpImageFailureTest {
    private val job = McpImageJob("job", "fixture", 0, "novelai", "sky", description = "test", quote = "1",
        state = McpImageJob.RUNNING, imageCount = 2, imageIds = listOf("first"), pagesAdded = 1, plannedPages = 2)

    @Test fun rejectionPreservesPreviouslySavedImagesAndReportsTheReason() {
        val busy = ErrorCode.RATE_LIMITED.novelAiChatFailure()
        assertThat(busy.userMessage).isEqualTo("请求过于繁忙，请稍后再试（RATE_LIMITED），未自动重试")
        for (failure in listOf(busy, McpToolFailure("参考图已撤回", uncertain = false),
            ChatFailure("另一个图片任务正在执行，请等待完成", uncertain = false))) {
            assertThat(job.generationFailed(failure)).isEqualTo(
                job.copy(state = McpImageJob.FAILED, message = failure.message!!))
        }
        assertThat(job.generationFailed(McpToolFailure(" ", uncertain = false)).message).isEqualTo("生成失败，未自动重试")
    }

    @Test fun openAiKeepsTheSafeDetailAndClassifiesEachProviderError() {
        val openAi = job.copy(provider = "openai")
        for (code in listOf(ErrorCode.RATE_LIMITED, ErrorCode.INVALID_PARAMS, ErrorCode.TOKEN_INVALID,
            ErrorCode.REFERENCE_MISSING, ErrorCode.STORAGE_FULL)) {
            val failure = AppError.of(code, detail = "拒绝请求").openAiMcpFailure()
            assertThat(openAi.generationFailed(failure)).isEqualTo(openAi.copy(state = McpImageJob.FAILED, message = "拒绝请求"))
        }
        for (code in listOf(ErrorCode.TIMEOUT_UNCERTAIN, ErrorCode.UNKNOWN, ErrorCode.SERVER_ERROR)) {
            assertThat(openAi.generationFailed(AppError.of(code).openAiMcpFailure()).state).isEqualTo(McpImageJob.UNCERTAIN)
        }
    }

    @Test fun explicitNovelAiRejectionsAreDefinite() {
        for (code in listOf(ErrorCode.INVALID_PARAMS, ErrorCode.TOKEN_INVALID, ErrorCode.INSUFFICIENT_ANLAS,
            ErrorCode.MODEL_UNAVAILABLE, ErrorCode.CLIENT_UPDATE_REQUIRED, ErrorCode.PROXY_QUOTA_EXCEEDED,
            ErrorCode.NETWORK_UNAVAILABLE, ErrorCode.REFERENCE_MISSING, ErrorCode.REFERENCE_DECODE_FAILED,
            ErrorCode.REFERENCE_TOO_LARGE, ErrorCode.STORAGE_FULL, ErrorCode.VIBE_ENCODE_FAILED)) {
            val failed = job.generationFailed(code.novelAiChatFailure())
            assertThat(failed.state).isEqualTo(McpImageJob.FAILED)
            assertThat(failed.message).contains(code.name)
        }
    }

    @Test fun ambiguousAndUnexpectedFailuresStayUncertainWithoutLeakingExceptionText() {
        val ambiguous = listOf(ErrorCode.TIMEOUT_UNCERTAIN, ErrorCode.SERVER_ERROR, ErrorCode.UNKNOWN, ErrorCode.ZIP_INVALID)
        for (failure in ambiguous.map { it.novelAiChatFailure() } + listOf(ChatFailure("timeout"),
            McpToolFailure("timeout"), IllegalStateException("secret"))) {
            val result = job.generationFailed(failure)
            assertThat(result.state).isEqualTo(McpImageJob.UNCERTAIN)
            assertThat(result.imageIds).isEqualTo(job.imageIds)
            assertThat(result.message).doesNotContain("secret")
        }
    }
}
