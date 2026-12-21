package net.pocketnai.domain.chat

import kotlinx.serialization.json.*

/** Request projection only. The book, conversation, branches and reference numbering stay intact. */
internal object ComicContext {
    private val operations = setOf(ComicTools.READ, ComicTools.LETTER, ComicTools.REPLACE)

    private data class PageResult(val book: String, val number: Int, val data: JsonObject) {
        val key get() = book to number

        fun summary(latest: Boolean, active: Boolean) = buildJsonObject {
            put("book_id", book)
            put("page", number)
            data["ref_id"]?.let { put("ref_id", it) }
            data["panel"]?.let { put("panel", it) }
            if (!latest) {
                put("superseded", true)
            } else {
                if (active) put("revision", data.getValue("revision"))
                put("review", if (data.string("review") == "preview_attached") "previous_preview" else "text_only")
                put("letters", buildJsonArray {
                    for (letter in data.getValue("letters").jsonArray) {
                        add(JsonObject(letter.jsonObject.filterKeys {
                            it == "speaker" || it == "text" || (active && it == "id")
                        }))
                    }
                })
            }
        }
    }

    private fun result(entry: ChatEntry): PageResult? {
        val book = entry.comicBookId ?: return null
        val data = runCatching { Json.parseToJsonElement(entry.content) as? JsonObject }.getOrNull() ?: return null
        val page = data.string("page")?.toIntOrNull() ?: return null
        val letters = data["letters"] as? JsonArray ?: return null
        if (data.string("book_id") != book || data.string("revision") == null || letters.any { it !is JsonObject }) return null
        return PageResult(book, page, data)
    }

    fun project(entries: List<ChatEntry>, activeStart: Int = entries.indexOfLast { it.role == "user" }): List<ChatEntry> {
        if (entries.none { it.comicBookId != null }) return entries
        // Only compact complete, successful page-only batches. Never split parallel calls or hide an error.
        val batches = mutableMapOf<Int, List<PageResult>>()
        for ((i, entry) in entries.withIndex()) {
            if (entry.role != "assistant" || entries.getOrNull(i + 1)?.comicBookId == null) continue
            val calls = entry.calls
            if (calls.isEmpty() || calls.size != (entry.wire["tool_calls"] as? JsonArray)?.size ||
                calls.any { it.name !in operations } || i + calls.size >= entries.size) continue
            val results = calls.mapIndexedNotNull { offset, call ->
                val reply = entries[i + 1 + offset]
                if (reply.role == "tool" && reply.wire.string("tool_call_id") == call.id) result(reply) else null
            }
            if (results.size == calls.size) batches[i] = results
        }
        if (batches.isEmpty()) return entries
        // Retain full geometry for the latest four pages. On long reviews, retire only
        // complete batches before the working window, never individual parallel calls.
        val latest = mutableMapOf<Pair<String, Int>, Int>()
        val full = mutableSetOf<Int>()
        for ((i, batch) in batches.entries.reversed()) {
            for (j in batch.indices.reversed()) {
                val index = i + 1 + j
                if (latest.putIfAbsent(batch[j].key, index) == null && i >= activeStart && full.size < 4) full += index
            }
        }
        val longReview = latest.values.count { it >= activeStart } > ImageChatTools.MAX_IMAGES
        val keepFrom = if (longReview) full.minOrNull() ?: activeStart else activeStart
        return buildList {
            var i = 0
            while (i < entries.size) {
                val entry = entries[i]
                val batch = batches[i]
                if (batch == null) {
                    add(entry)
                    i++
                    continue
                }
                val active = i + batch.size >= keepFrom
                if (active) add(entry)
                val history = mutableListOf<JsonObject>()
                for ((j, page) in batch.withIndex()) {
                    val index = i + 1 + j
                    val last = latest[page.key] == index
                    if (active) {
                        val reply = entries[index]
                        if (index in full) {
                            add(reply)
                        } else {
                            val content = JsonPrimitive(page.summary(last, true).toString())
                            add(reply.copy(wire = JsonObject(reply.wire + ("content" to content))))
                        }
                    } else if (last || "ref_id" in page.data) history += page.summary(last, false)
                }
                if (!active) {
                    val text = buildString {
                        append(entry.content)
                        if (history.isNotEmpty()) append("\n漫画页历史快照（修改前重新读取）：${JsonArray(history)}")
                    }.trim()
                    if (text.isNotEmpty()) add(entry.copy(wire = wireMessage("assistant", text)))
                }
                i += batch.size + 1
            }
        }
    }
}
