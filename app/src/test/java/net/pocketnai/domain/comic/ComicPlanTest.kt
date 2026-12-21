package net.pocketnai.domain.comic

import com.google.common.truth.Truth.assertThat
import kotlinx.serialization.json.*
import net.pocketnai.domain.chat.*
import net.pocketnai.domain.model.*
import org.junit.Test
import java.io.File
import kotlinx.serialization.encodeToString
import net.pocketnai.data.network.NovelAiRequestBuilder

class ComicPlanTest {
    private val row = """{"layout":"grid","right_to_left":true,"scenes":["first","second","third","fourth"],"negative_prompt":"lowres"}"""
    private fun plan(mode: ComicMode, page: String = row) = ComicTools.plan(ToolCall("1", ComicTools.GENERATE,
        """{"title":"灯塔","style":"ink","pages":[$page]}"""), mode)
    private val base = GenerationParams.defaultsFor(ModelCatalog.profileOf(ImageModel.V5_FULL))
    private fun images(n: Int) = List(n) { ChatImage("$it", "image-$it", 832, 1216) }

    @Test fun freeFiveShotsAndFixedPagesStayOneRequestPerPageThroughV5() {
        val sample = File("src/main/assets/chat/skills/v5-comic-page.md").readLines()
            .single { it.trimStart().startsWith("{\"layout\":\"free\"") }
        val last = """{"layout":"single","scenes":["sunrise"],"negative_prompt":"lowres"}"""
        val plan = plan(ComicMode.Page, "$sample,$row,$last")
        val book = plan.assemble(images(3))
        assertThat(book.pages.map { it.layout }).containsExactly(Layout.Free, Layout.Grid, Layout.Single).inOrder()
        assertThat(book.pages.map { it.paths.single() }).containsExactly("image-0", "image-1", "image-2").inOrder()
        val first = book.pages.first()
        assertThat(first.scenes).hasSize(5)
        assertThat(first.frames).hasSize(1)
        assertThat(Json.decodeFromString<ComicBook>(Json.encodeToString(book))).isEqualTo(book)
        val outputs = ImageChatTools.parsePlan(plan.batch, base)
        assertThat(outputs).hasSize(3)
        val prompt = outputs[0].prompt
        assertThat(prompt).contains("two small diagonal insets")
        assertThat(prompt).contains("Bottom: empty platform.")
        assertThat(prompt).doesNotContain("exactly")
        assertThat(prompt).doesNotContain("Text:")
        assertThat(outputs[1].prompt).contains("exactly four panels")
        assertThat(outputs[2].prompt).contains("single full-page illustration")
        val payload = NovelAiRequestBuilder.build(ModelCatalog.profileOf(ImageModel.V5_FULL), outputs[0])
        assertThat(payload.getValue("input").jsonPrimitive.content).isEqualTo(prompt)
        val caption = payload.getValue("parameters").jsonObject.getValue("v4_prompt").jsonObject
            .getValue("caption").jsonObject.getValue("base_caption").jsonPrimitive.content
        assertThat(caption).isEqualTo(prompt)
    }

    @Test fun preferenceIsADefaultAndFreeCannotAccidentallyBillPerShot() {
        val noLayout = """{"scenes":["one","two"],"negative_prompt":"lowres"}"""
        val free = """{"layout":"free","scenes":["one","two","three","four","five","six"],"negative_prompt":"lowres"}"""
        assertThat(plan(ComicMode.Page, noLayout).draft.pages.single().layout).isEqualTo(Layout.Free)
        val call = ToolCall("1", ComicTools.GENERATE, """{"title":"站台","style":"","pages":[$noLayout,$free]}""")
        val separate = call.copy(arguments = call.arguments.dropLast(1) + ""","new_book":true}""")
        assertThat(ComicTools.plan(separate, ComicMode.Page).newBook).isTrue()
        val conflict = separate.copy(arguments = separate.arguments.dropLast(1) + ""","book_id":"old"}""")
        assertThat(runCatching { ComicTools.plan(conflict, ComicMode.Page) }.exceptionOrNull()).isInstanceOf(ChatFailure::class.java)
        val override = ComicTools.plan(call, ComicMode.Page, Layout.Pair)
        assertThat(override.draft.pages.map { it.layout }).containsExactly(Layout.Pair, Layout.Free).inOrder()
        assertThat(override.count).isEqualTo(2)
        assertThat(ComicTools.generate(ComicMode.Panels).toString()).doesNotContain("composition")
        assertThat(runCatching { plan(ComicMode.Panels, free) }.exceptionOrNull()).isInstanceOf(ChatFailure::class.java)
        for (invalid in listOf(free.replace("one", "Text: invalid"), free.replace("one", "“quoted line”"),
            """{"layout":"free","scenes":[],"negative_prompt":""}""")) {
            assertThat(runCatching { plan(ComicMode.Page, invalid) }.exceptionOrNull()).isInstanceOf(ChatFailure::class.java)
        }
    }

    @Test fun editSwitchesKeepExtraShotsAndRightReadOrder() {
        val page = ComicPage(layout = Layout.Free, rightToLeft = true, composition = "diagonal",
            scenes = listOf("one", "two", "three", "four", "five"),
            letters = listOf(Letter("出发！", x = .8f), Letter("再见", x = .2f)))
        val grid = page.switchLayout(Layout.Grid)
        assertThat(grid.activeScenes).containsExactly("two", "one", "four", "three").inOrder()
        assertThat(grid.switchLayout(Layout.Free)).isEqualTo(page)
        assertThat(page.prompt("", true)).endsWith("Text: 出发！\n\n再见")
        assertThat(page.copy(scenes = listOf("", "", "", "", "five")).hasScene).isTrue()
        assertThat(Json.decodeFromString<ComicPage>("""{"id":"old","layout":"Pair"}""").composition).isEmpty()
    }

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
        for (page in listOf(row.replace("grid", "pair"), row.replace("first", "Text: extra"), List(101) { row }.joinToString(","))) {
            assertThat(runCatching { plan(ComicMode.Panels, page) }.exceptionOrNull()).isInstanceOf(ChatFailure::class.java)
        }
        val tools = buildJsonArray { add(ComicTools.generate(ComicMode.Page)); add(ComicTools.read); add(ComicTools.letter) }
        val request = GeminiProtocol.request(LlmConfig(model = "gemini-test"), listOf(wireMessage("user", "漫画")), tools)
        for (name in listOf("generate_comic", "read_comic_page", "letter_comic_page", "scenes", "avoid", "precise_refs"))
            assertThat(request.toString()).contains(name)
    }
}
