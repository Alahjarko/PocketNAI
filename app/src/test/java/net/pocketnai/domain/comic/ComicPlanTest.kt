package net.pocketnai.domain.comic

import com.google.common.truth.Truth.assertThat
import kotlinx.serialization.json.*
import net.pocketnai.domain.chat.*
import net.pocketnai.domain.model.*
import org.junit.Test

class ComicPlanTest {
    private val row = """{"layout":"grid","right_to_left":true,"scenes":["first","second","third","fourth"],"negative_prompt":"lowres"}"""
    private fun plan(mode: ComicMode, page: String = row) = ComicTools.plan(ToolCall("1", ComicTools.GENERATE,
        """{"title":"灯塔","style":"ink","pages":[$page]}"""), mode)
    private val base = GenerationParams.defaultsFor(ModelCatalog.profileOf(ImageModel.V5_FULL))
    private fun images(n: Int) = List(n) { ChatImage("$it", "image-$it", 832, 1216) }

    @Test fun nativePagesAreOneImageEachWithOriginalGuttersAndReadingOrder() {
        val plan = plan(ComicMode.Page, "$row,$row")
        val outputs = ImageChatTools.parsePlan(plan.batch, base)
        assertThat(outputs).hasSize(2)
        val prompt = outputs.first().prompt
        assertThat(prompt).contains("exactly four panels")
        assertThat(prompt).contains("Top right: first\nTop left: second\nBottom right: third\nBottom left: fourth")
        assertThat(prompt).doesNotContain("Text:")
        val book = plan.assemble(images(2))
        assertThat(book.pages.map { it.fullArt }).containsExactly("image-0", "image-1").inOrder()
        assertThat(book.pages.first().frames).hasSize(1)
        assertThat(book.pages.first().layout).isEqualTo(Layout.Grid)
    }

    @Test fun separateFramesGoIntoTheCorrectPhysicalSlots() {
        val plan = plan(ComicMode.Panels)
        val outputs = ImageChatTools.parsePlan(plan.batch, base)
        assertThat(outputs.map { it.prompt.substringAfterLast('\n') }).containsExactly("second", "first", "fourth", "third").inOrder()
        val page = plan.assemble(images(4)).pages.single()
        assertThat(page.paths).containsExactly("image-0", "image-1", "image-2", "image-3").inOrder()
        assertThat(page.fullArt).isNull()
        assertThat(runCatching { plan.assemble(images(3)) }.isFailure).isTrue()
    }

    @Test fun malformedOrOverBudgetPlansFailBeforeGeneration() {
        for (page in listOf(row.replace("grid", "pair"), row.replace("first", "Text: extra"), List(4) { row }.joinToString(","))) {
            assertThat(runCatching { plan(ComicMode.Panels, page) }.exceptionOrNull()).isInstanceOf(ChatFailure::class.java)
        }
        val tools = buildJsonArray { add(ComicTools.generate(ComicMode.Page)); add(ComicTools.read); add(ComicTools.letter) }
        val request = GeminiProtocol.request(LlmConfig(model = "gemini-test"), listOf(wireMessage("user", "漫画")), tools)
        for (name in listOf("generate_comic", "read_comic_page", "letter_comic_page", "scenes", "avoid", "precise_refs"))
            assertThat(request.toString()).contains(name)
    }
}
