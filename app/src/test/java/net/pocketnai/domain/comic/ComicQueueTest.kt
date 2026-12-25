package net.pocketnai.domain.comic

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import net.pocketnai.domain.chat.*
import net.pocketnai.domain.model.*
import net.pocketnai.domain.openai.OpenAiImageParams
import org.junit.Test

class ComicQueueTest {
    private val base = GenerationParams.defaultsFor(ModelCatalog.profileOf(ImageModel.V5_FULL))
    private val single = """{"layout":"single","scenes":["pier"],"negative_prompt":"blur"}"""
    private val grid = """{"layout":"grid","scenes":["a","b","c","d"],"negative_prompt":"blur"}"""
    private fun plan(pages: List<String>, mode: ComicMode = ComicMode.Page) = ComicTools.plan(
        ToolCall("abc", ComicTools.GENERATE, """{"title":"灯塔","style":"ink","pages":[${pages.joinToString()}]}"""), mode)
    private fun start(plan: ComicPlan) = ComicCheckpoint(ComicWork("chat", plan.draft, plan.mode,
        emptyList(), plan.parseItems(base, emptyMap())))

    private inner class Fake : ChatImageGenerator {
        var sent = 0
        var fail = -1
        var failure = ChatFailure("timeout")
        var cost = 2L
        var account = "one"
        override fun currentParams() = base
        override fun authorizationKey() = account
        override suspend fun quote(params: GenerationParams) = ChatImageQuote("预计 $cost", cost)
        override suspend fun generate(params: GenerationParams, account: String?, beforeSend: suspend () -> Unit,
            onImage: (ChatImage) -> Unit): List<ChatImage> {
            beforeSend()
            sent++
            if (sent == fail) throw failure
            return listOf(ChatImage("$sent", "$sent.png", 832, 1216)).onEach(onImage)
        }
    }

    @Test fun fullPermissionCoversEveryChunkButAnUncertainSendNeedsConfirmation() = runBlocking {
        val fake = Fake()
        val queue = ComicQueue(fake, ChatToolPermission.FULL) {}
        val initial = start(plan(List(13) { single }))
        val uncertain = queue.run(initial.copy(uncertain = true), { false }, { true },
            { _, _, _ -> }, {}, {}, {})
        assertThat(uncertain.status).isEqualTo("cancelled")
        assertThat(fake.sent).isEqualTo(0)
        val result = queue.run(initial, { error("unexpected confirmation") }, { true },
            { _, _, _ -> fake.cost++ }, {}, {}, {})
        assertThat(result.status).isEqualTo("succeeded")
        assertThat(fake.sent).isEqualTo(13)
    }

    @Test fun singleImagePermissionNeverApprovesComics() = runBlocking {
        val fake = Fake()
        val queue = ComicQueue(fake, ChatToolPermission.SINGLE_IMAGE) {}
        queue.run(start(plan(listOf(single))), { false }, { true },
            { _, _, _ -> }, {}, {}, {})
        queue.run(start(plan(listOf(grid), ComicMode.Panels)), { false }, { true },
            { _, _, _ -> }, {}, {}, {})
        assertThat(fake.sent).isEqualTo(0)
    }

    @Test fun openAiCheckpointResumesOnlyTheRemainingPageAndPreservesQuoteChecks() = runBlocking {
        val openAi = OpenAiImageParams(prompt = "first")
        val sent = mutableListOf<String>()
        val fake = object : ChatImageGenerator by Fake() {
            override fun openAiParams() = openAi
            override suspend fun quoteOpenAi(params: OpenAiImageParams, references: List<ReferenceImage>) =
                ChatImageQuote("offline", usdMin = 0.1, usdMax = 0.2)
            override suspend fun generateOpenAi(params: OpenAiImageParams, references: List<ReferenceImage>,
                account: String?, beforeSend: suspend () -> Unit, onImage: (ChatImage) -> Unit): List<ChatImage> {
                beforeSend()
                sent += params.prompt
                return listOf(ChatImage("second", "second.png", 1024, 1024)).onEach(onImage)
            }
        }
        val plan = plan(listOf(single, single))
        val work = ComicWork("chat", plan.draft, ComicMode.Page, emptyList(), emptyList(), listOf(
            ImageChatTools.ParsedOpenAiItem(openAi), ImageChatTools.ParsedOpenAiItem(openAi.copy(prompt = "second"))))
        val paused = ComicCheckpoint(work, paths = listOf("first.png"), attached = 1, uncertain = true)
        val restored = Json.decodeFromString<ComicCheckpoint>(Json.encodeToString(paused))
        var approvals = 0
        var saved = restored
        val outcome = ComicQueue(fake, ChatToolPermission.FULL) {}.run(restored, {
            approvals++
            check(it.completed == 1 && it.items.single().openAi?.prompt == "second")
            true
        }, { true }, { _, _, _ -> }, {}, { saved = it }, {})
        assertThat(approvals).isEqualTo(1)
        assertThat(outcome.status).isEqualTo("succeeded")
        assertThat(sent).containsExactly("second")
        assertThat(saved.completePages().map { it.fullArt }).containsExactly("first.png", "second.png").inOrder()
        assertThat(saved.uncertain).isFalse()
    }

    @Test fun hundredPagesOneApprovalAndNoChangeToOrdinaryTools() = runBlocking {
        val p = plan(List(100) { single })
        assertThat(p.queued).isTrue()
        assertThat(runCatching { ImageChatTools.parsePlan(p.batch, base) }.exceptionOrNull()).isInstanceOf(ChatFailure::class.java)
        assertThat(runCatching { start(plan(List(99) { single } + single
            .replace("\"negative_prompt\"", "\"width\":13,\"negative_prompt\""))) }.isFailure).isTrue()
        var approvals = 0
        var book: ComicBook? = null
        val fake = Fake()
        val outcome = ComicQueue(fake) {}.run(start(p), {
            approvals++
            assertThat(it.summary).contains("200 Anlas")
            true
        }, { true }, { _, _, _ -> }, {}, {}, { book = it.merge(book) })
        assertThat(outcome.status).isEqualTo("succeeded")
        assertThat(approvals).isEqualTo(1)
        assertThat(fake.sent).isEqualTo(100)
        assertThat(book!!.pages.map { it.fullArt }).isEqualTo((1..100).map { "$it.png" })
    }

    @Test fun pauseAtBoundaryPersistsPartialGridAndResumesWithoutRedrawing() = runBlocking {
        val p = plan(listOf(single, grid, grid, grid, grid), ComicMode.Panels)
        val fake = Fake()
        var checkpoint = start(p)
        var book: ComicBook? = null
        val runner = ComicQueue(fake) {}
        val first = runner.run(checkpoint, { true }, { fake.sent < 12 }, { _, _, _ -> }, {},
            { checkpoint = it }, { book = it.merge(book) })
        assertThat(first.status).isEqualTo("cancelled")
        assertThat(checkpoint.done).isEqualTo(12)
        assertThat(checkpoint.attached).isEqualTo(3)
        assertThat(book!!.pages).hasSize(3)
        val entry = ChatEntry("saved", wireMessage("assistant", ""), comicQueue = checkpoint)
        val loaded = Json.decodeFromString<ChatEntry>(Json.encodeToString(entry)).comicQueue!!
        val manual = book!!.pages.first().copy(letters = listOf(Letter("留着")))
        book = book!!.edit(manual)
        assertThat(runCatching { loaded.merge(null) }.isFailure).isTrue()
        assertThat(runCatching { loaded.merge(book!!.move(manual, 1)) }.isFailure).isTrue()
        val second = runner.run(loaded, {
            assertThat(it.completed).isEqualTo(12)
            assertThat(it.items).hasSize(5)
            true
        }, { true }, { _, _, _ -> }, {}, { checkpoint = it }, { book = it.merge(book) })
        assertThat(second.status).isEqualTo("succeeded")
        assertThat(fake.sent).isEqualTo(17)
        assertThat(book!!.pages.first()).isEqualTo(manual)
        assertThat(book!!.pages.flatMap { it.paths }).isEqualTo((1..17).map { "$it.png" })
        assertThat(checkpoint.copy(attached = 4).merge(book)).isEqualTo(book)
    }

    @Test fun cancelAccountChangeAndUncertainSendNeverRetry() = runBlocking {
        val initial = start(plan(List(13) { single }))
        val fake = Fake()
        var saved: ComicCheckpoint? = null
        suspend fun attempt(confirm: (ChatImagePlan) -> Boolean) = ComicQueue(fake) {}.run(initial,
            { confirm(it) }, { true }, { _, _, _ -> }, {}, { saved = it }, {})
        attempt { false }
        assertThat(saved).isNull()
        attempt { fake.account = "other"; true }
        assertThat(fake.sent).isEqualTo(0)
        fake.fail = 2
        assertThat(attempt { true }.status).isEqualTo("failed")
        assertThat(fake.sent).isEqualTo(2)
        assertThat(saved!!.done).isEqualTo(1)
        assertThat(saved!!.uncertain).isTrue()
    }

    @Test fun rateLimitClearsAndPersistsSendMarkerWithoutLosingCompletedPages() = runBlocking {
        val fake = Fake().apply {
            fail = 2
            failure = ChatFailure("请求过于繁忙，请稍后再试（RATE_LIMITED），未自动重试", uncertain = false)
        }
        val saves = mutableListOf<ComicCheckpoint>()
        val result = ComicQueue(fake) {}.run(start(plan(List(3) { single })), { true }, { true },
            { _, _, _ -> }, {}, { saves += it }, {})
        assertThat(result.status).isEqualTo("failed")
        assertThat(result.message).contains("RATE_LIMITED")
        assertThat(fake.sent).isEqualTo(2)
        assertThat(saves[saves.lastIndex - 1].uncertain).isTrue()
        assertThat(saves.last().uncertain).isFalse()
        assertThat(saves.last().paths).containsExactly("1.png")
        assertThat(saves.last().attached).isEqualTo(1)
    }

    @Test fun finalAccountCheckBeforePostDoesNotLeaveAnUncertainSend() = runBlocking {
        val fake = Fake()
        val saves = mutableListOf<ComicCheckpoint>()
        val result = ComicQueue(fake) {}.run(start(plan(listOf(single))), { true }, { true },
            { _, _, _ -> fake.account = "changed" }, {}, { saves += it }, {})
        assertThat(result.status).isEqualTo("failed")
        assertThat(fake.sent).isEqualTo(0)
        assertThat(saves.map { it.uncertain }).containsExactly(false, true, false).inOrder()
    }

    @Test fun changedPriceRequotesAllRemainingBatches() = runBlocking {
        val initial = start(plan(List(28) { single }))
        val fake = Fake()
        val cards = mutableListOf<ChatImagePlan>()
        val result = ComicQueue(fake) {}.run(initial, { cards += it; !it.changed }, { true }, { _, _, _ -> },
            { if (fake.sent == 12) fake.cost = 5 }, {}, {})
        assertThat(result.status).isEqualTo("cancelled")
        assertThat(fake.sent).isEqualTo(12)
        assertThat(cards.last().completed).isEqualTo(12)
        assertThat(cards.last().summary).contains("80 Anlas")
    }
}
