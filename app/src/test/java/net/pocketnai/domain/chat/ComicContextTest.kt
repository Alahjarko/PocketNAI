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

    @Test fun retiredDialogueIsQuotedOnceAsReferenceNeverAsAnAssistantReply() {
        val user = ChatEntry("u", wireMessage("user", "校对"))
        val follow = ChatEntry("u2", wireMessage("user", "继续"))
        val messages = listOf(user) + batch(ComicTools.LETTER, 14..17) + follow
        val projected = ComicContext.project(messages)
        assertThat(projected.last()).isEqualTo(follow)
        assertThat(projected.first().content).startsWith("校对")
        assertThat(projected.first().content).contains("灯又亮了。14-0")
        assertThat(projected.first().content.split(ComicEcho.NOTES_START)).hasSize(2)
        assertThat(projected.filter { it.role == "assistant" }.map { it.content }).containsExactly("处理第14页")
        val wires = projected.map { it.wire }
        val gemini = GeminiProtocol.request(LlmConfig(model = "gemini-4-neon"), wires, JsonArray(emptyList()))
        val responses = OpenAiResponses.request(LlmConfig(model = "gpt-6.2-sol"), wires, JsonArray(emptyList()))
        val compatible = ChatProtocol.request(LlmConfig(model = "local"), wires, JsonArray(emptyList()))
        for (request in listOf(gemini, responses, compatible)) {
            val turns = (request["contents"] ?: request["input"] ?: request.getValue("messages")).jsonArray
            val replies = turns.filter { it.jsonObject.string("role") in setOf("model", "assistant") }
            assertThat(replies.toString()).doesNotContain("灯又亮了")
            assertThat(request.toString()).doesNotContain("漫画页历史快照")
            assertThat(request.toString()).doesNotContain("previous_preview")
        }
        assertThat(user.content).isEqualTo("校对")
    }

    @Test fun oldSnapshotsDoNotReappearInDisplayOrReplayAndPreserveNormalJson() {
        val snapshot = """漫画页历史快照（修改前重新读取）：[{"book_id":"a","page":14,"review":"previous_preview","letters":[{"text":"等 ] \"好\"","speaker":"哲"}]},{"book_id":"a","page":17,"letters":[]}]"""
        val real = """可用的参数 [{"page":2,"letters":[]}]"""
        val old = ChatEntry("old", wireMessage("assistant", "正文前\n$snapshot\n$real\n$snapshot"))
        val restored = Json.decodeFromString(ChatEntry.serializer(), Json.encodeToString(ChatEntry.serializer(), old))
        assertThat(restored.content).isEqualTo("正文前\n\n$real")
        assertThat(restored.wire.string("content")).contains("previous_preview")
        val empty = ChatEntry("empty", wireMessage("assistant", snapshot))
        assertThat(empty.content).isEmpty()
        val next = ComicContext.project(listOf(restored, empty))
        assertThat(next.single().wire.string("content")).isEqualTo(restored.content)
        assertThat(ChatEntry("u", wireMessage("user", snapshot)).content).isEqualTo(snapshot)
        assertThat(ChatEntry("t", wireMessage("tool", snapshot, "call")).content).isEqualTo(snapshot)
        assertThat(ChatEntry("a", wireMessage("assistant", real)).content).isEqualTo(real)
        val partial = snapshot.substringBefore("等 ]")
        assertThat(interruptedChatEntry("draft", wireMessage("assistant", partial), "已停止")).isNull()
        val entry = interruptedChatEntry("draft", wireMessage("assistant", "前言\n$partial"), "已停止")
        assertThat(entry?.wire?.string("content")).isEqualTo("前言")
    }

    @Test fun echoedNotesNeitherChangeToolCallsNorHideTextFollowingTheBlock() {
        val entries = listOf(ChatEntry("u", wireMessage("user", "排字"))) + batch(ComicTools.LETTER, 1..2)
        val notes = ComicContext.project(entries, entries.size).first().content.substringAfter("排字\n\n")
        val assistant = entries[1]
        val echoed = assistant.copy(wire = JsonObject(assistant.wire + ("content" to JsonPrimitive("$notes\n请看第 1 页。"))))
        val projected = ComicContext.project(listOf(entries.first(), echoed) + entries.drop(2))
        assertThat(projected[1].wire.string("content")).isEqualTo("请看第 1 页。")
        assertThat(projected[1].calls).isEqualTo(assistant.calls)
        assertThat(projected.drop(2)).isEqualTo(entries.drop(2))
        assertThat(ComicEcho.visible(notes.substringBefore(ComicEcho.NOTES_END))).isEmpty()
    }

    @Test fun nativeReplayKeepsEncryptedReasoningAndCallsButNotEchoedCommentary() {
        val notes = "${ComicEcho.NOTES_START}旧台词${ComicEcho.NOTES_END}"
        val output = Json.parseToJsonElement(
            """{"status":"completed","output":[{"type":"reasoning","encrypted_content":"opaque"},{"type":"message","content":[{"type":"output_text","text":"已检查$notes"}]},{"type":"function_call","name":"read_comic_page","call_id":"c1","arguments":"{}"}]}"""
        ).jsonObject
        val reply = OpenAiResponses.completed(output)
        val turn = OpenAiResponses.Turn()
        turn.remember("a", reply)
        val entry = ChatEntry("a", ChatProtocol.assistant(reply)).withoutComicEcho()
        val request = OpenAiResponses.request(LlmConfig(model = "gpt-6.2-sol"),
            turn.project(listOf(entry)).map { it.wire } + wireMessage("tool", "ok", "c1"), JsonArray(emptyList()))
        val input = request.getValue("input").jsonArray
        assertThat(input[0].jsonObject.string("encrypted_content")).isEqualTo("opaque")
        assertThat(input[1].jsonObject.string("content")).isEqualTo("已检查")
        assertThat(input[2].jsonObject.string("call_id")).isEqualTo("c1")
        assertThat(input.toString()).doesNotContain("旧台词")
    }
}
