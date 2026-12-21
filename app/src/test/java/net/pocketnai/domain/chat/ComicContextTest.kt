package net.pocketnai.domain.chat

import com.google.common.truth.Truth.assertThat
import kotlinx.serialization.json.*
import org.junit.Test

class ComicContextTest {
    private fun batch(operation: String, pages: IntRange): List<ChatEntry> {
        fun id(n: Int) = "$operation-$n"
        val calls = buildJsonArray {
            for (n in pages) {
                val args = buildJsonObject {
                    put("book_id", "book")
                    put("page", n)
                    if (operation == ComicTools.LETTER) {
                        put("revision", "read-$n")
                        put("avoid", Json.parseToJsonElement("""[{"left":0.1,"top":0.2,"right":0.6,"bottom":0.7}]"""))
                        put("letters", letters(n, false))
                    }
                }
                add(buildJsonObject {
                    put("id", id(n))
                    put("type", "function")
                    put("function", buildJsonObject { put("name", operation); put("arguments", args.toString()) })
                    put("extra_content", GeminiProtocol.extraContentWithSignature("signature-$n"))
                })
            }
        }
        val assistant = ChatEntry(id(pages.first()), buildJsonObject {
            put("role", "assistant"); put("content", "处理第${pages.first()}页"); put("tool_calls", calls)
        })
        return listOf(assistant) + pages.map { n ->
            val read = operation == ComicTools.READ
            val result = buildJsonObject {
                put("book_id", "book"); put("page", n); put("revision", if (read) "read-$n" else "edit-$n")
                put("review", "preview_attached"); put("layout", "free"); put("art", "whole_page")
                put("composition", "Wide view across the top. Two close-up inset panels under the bridge.")
                put("scenes", JsonArray((1..3).map { JsonPrimitive("Panel $it: a lighthouse keeper in a yellow raincoat walks along the pier in heavy rain, leaving room for dialogue on the left.") }))
                put("letters", if (read) JsonArray(emptyList()) else letters(n, true))
            }
            ChatEntry("result-${id(n)}", wireMessage("tool", result.toString(), id(n)), comicBookId = "book")
        }
    }

    private fun letters(n: Int, result: Boolean) = buildJsonArray {
        repeat(3) { i ->
            add(buildJsonObject {
                put("text", "灯又亮了。$n-$i"); put("kind", "speech"); put("speaker", "守塔人")
                put("x", 0.2); put("y", 0.15 + i * 0.3); put("size", 0.04); put("tail", "down_right")
                if (result) {
                    put("id", "letter-$n-$i")
                    put("bounds", Json.parseToJsonElement("""{"left":0.125,"right":0.275,"top":0.1,"bottom":0.2}"""))
                }
            })
        }
    }

    @Test fun twelvePagesKeepLiveCallsAndCompactCompletedWorkWithoutMutatingHistory() {
        val entries = buildList {
            add(ChatEntry("u", wireMessage("user", "审图排字")))
            for (n in 1..12 step 4) {
                addAll(batch(ComicTools.READ, n..n + 3))
                addAll(batch(ComicTools.LETTER, n..n + 3))
            }
        }
        val original = entries.toString()
        val live = ComicContext.project(entries)
        assertThat(live.filter { it.role == "assistant" }).isEqualTo(entries.filter { it.role == "assistant" })
        assertThat(live.takeLast(5)).isEqualTo(entries.takeLast(5))
        assertThat(live.map { it.wire.string("tool_call_id") }).isEqualTo(entries.map { it.wire.string("tool_call_id") })
        for (n in 1..12) assertThat(live.toString()).contains("edit-$n")
        assertThat(live[7].content).contains("letter-1-0")
        val end = ChatEntry("end", wireMessage("assistant", "校样完成"))
        fun estimate(history: List<ChatEntry>) =
            KnownModelCatalog.estimateContextStatus(LlmConfig(), history, 10, "", emptyList())
        assertThat(estimate(entries + end)).isEqualTo(estimate(ComicContext.project(entries, entries.size) + end))
        val measured = estimate(entries + end.copy(usage = ChatUsageSnapshot(52000)))
        assertThat(measured.usedTokens).isEqualTo(52000)
        assertThat(measured.fromServerUsage).isTrue()
        val follow = entries + ChatEntry("u2", wireMessage("user", "第十页"))
        val next = ComicContext.project(follow)
        assertThat(next).isEqualTo(ComicContext.project(entries, entries.size) + follow.last())
        assertThat(next.toString()).doesNotContain("signature-")
        assertThat(next.toString()).doesNotContain("revision")
        assertThat(next.toString()).contains("处理第9页")
        for (n in 1..12) assertThat(next.toString()).contains("灯又亮了。$n-2")
        assertThat(entries.toString()).isEqualTo(original)
        fun bytes(list: List<ChatEntry>) = GeminiProtocol.request(LlmConfig(model = "gemini-4-helium"),
            list.map { it.wire }, JsonArray(emptyList())).toString().toByteArray().size
        println("12-page Gemini text bytes active ${bytes(entries)} -> ${bytes(live)}, follow-up ${bytes(follow)} -> ${bytes(next)}")
        assertThat(bytes(live)).isLessThan(bytes(entries) * 8 / 10)
        assertThat(bytes(next)).isLessThan(bytes(follow) / 4)
    }

    @Test fun incompleteMixedAndFailedBatchesRemainIntact() {
        val batch = batch(ComicTools.READ, 1..2)
        val mixed = batch.first().copy(wire = Json.parseToJsonElement(batch.first().wire.toString()
            .replaceFirst(ComicTools.READ, "generate_image")).jsonObject)
        val error = batch.last().copy(wire = wireMessage("tool", """{"status":"failed"}""", "read_comic_page-2"))
        for (history in listOf(batch.dropLast(1), listOf(mixed) + batch.drop(1), batch.dropLast(1) + error)) {
            assertThat(ComicContext.project(history, history.size)).isEqualTo(history)
        }
    }

    @Test fun longReviewKeepsLatestBatchAndAllDialogueWithoutUnboundedToolHistory() {
        val entries = buildList {
            add(ChatEntry("u", wireMessage("user", "排字")))
            for (n in 1..100 step 4) {
                addAll(batch(ComicTools.READ, n..n + 3))
                addAll(batch(ComicTools.LETTER, n..n + 3))
            }
        }
        val result = ComicContext.project(entries)
        assertThat(result.takeLast(5)).isEqualTo(entries.takeLast(5))
        assertThat(result.filter { it.role == "tool" }).hasSize(4)
        val text = result.joinToString { it.content }
        for (n in 1..100) assertThat(text).contains("灯又亮了。$n-2")
        assertThat(result.flatMap { it.calls }.map { it.id }).isEqualTo(result.mapNotNull { it.wire.string("tool_call_id") })
    }
}
