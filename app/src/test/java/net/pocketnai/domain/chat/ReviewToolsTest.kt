package net.pocketnai.domain.chat

import com.google.common.truth.Truth.assertThat
import kotlinx.serialization.json.*
import net.pocketnai.domain.model.*
import org.junit.Test

class ReviewToolsTest {
    private val base = GenerationParams.defaultsFor(ModelCatalog.profileOf(ImageModel.V5_FULL))
    private val history = ChatConversation("c", updatedAt = 0, entries = listOf(
        ChatEntry("a", wireMessage("tool", ""), images = listOf(ChatImage("i", "image.png", 1216, 832)))))
    private val call = ToolCall("c", ReviewTools.INPAINT,
        """{"ref_id":"ref_1","region":{"left":0.25,"top":0.4,"right":0.6,"bottom":0.7},"prompt":"a lighthouse","negative_prompt":""}""")

    @Test fun repairUsesOriginalCanvasAndRejectsOtherSourcesOrFullFrame() {
        val repair = ReviewTools.repair(call, history, base)
        assertThat(repair.params.size.width).isEqualTo(1216)
        assertThat(repair.params.size.height).isEqualTo(832)
        assertThat(repair.source.relativePath).isEqualTo("image.png")
        assertThat(repair.params.sampleCount).isEqualTo(1)
        for (args in listOf(call.arguments.replace("ref_1", "ref_3"), call.arguments.replace("0.25", "-0.1"),
            call.arguments.replace("0.6", "0.1"), call.arguments.replace("0.25", "0").replace("0.4", "0")
                .replace("0.6", "1").replace("0.7", "1"), call.arguments.replace("ref_id", "path"))) {
            assertThat(runCatching { ReviewTools.repair(call.copy(arguments = args), history, base) }
                .exceptionOrNull()).isInstanceOf(ChatFailure::class.java)
        }
    }

    @Test fun focusContainsOldAndNewPositionsWithClippedMargins() {
        val area = listOf(Area(.01f, .2f, .4f, .5f), Area(.6f, .8f, .99f, .98f)).enclosingArea()!!
        val focus = area.padded(.08f, .08f)
        assertThat(focus.left).isEqualTo(0f)
        assertThat(focus.top).isLessThan(.2f)
        assertThat(focus.right).isEqualTo(1f)
        assertThat(focus.bottom).isEqualTo(1f)
    }

    @Test fun schemasRetainRectangleFieldsAcrossProviders() {
        val tools = JsonArray(listOf(ReviewTools.image, ReviewTools.region, ReviewTools.inpaint))
        val input = listOf(wireMessage("user", "细看"))
        val requests = listOf(ChatProtocol.request(LlmConfig(model = "local"), input, tools),
            GeminiProtocol.request(LlmConfig(model = "gemini-4-neon"), input, tools),
            OpenAiResponses.request(LlmConfig(model = "gpt-6.2-sol"), input, tools))
        requests.forEach { payload ->
            val functions = payload.getValue("tools").toString()
            for (field in listOf(ReviewTools.IMAGE, ReviewTools.REGION, ReviewTools.INPAINT, "left", "right", "top", "bottom"))
                assertThat(functions).contains(field)
        }
    }
}
