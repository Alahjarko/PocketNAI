package net.pocketnai.domain.chat

import kotlinx.serialization.json.*

/** Request projection only. The book, conversation, branches and reference numbering stay intact. */
internal object ComicContext {
    private val operations = setOf(ComicTools.READ, ComicTools.LETTER, net.pocketnai.domain.agent.AgentTools.MUTATE_COMIC)

    private data class PageResult(val book: String, val number: Int, val data: JsonObject) {
        val key get() = book to number

        fun summary(latest: Boolean) = buildJsonObject {
            put("book_id", book)
            put("page", number)
            data["ref_id"]?.let { put("ref_id", it) }
            data["panel"]?.let { put("panel", it) }
            if (!latest) {
                put("superseded", true)
            } else {
                put("revision", data.getValue("revision"))
                put("review", if (data.string("review") == "preview_attached") "previous_preview" else "text_only")
                put("letters", buildJsonArray {
                    for (letter in data.getValue("letters").jsonArray) {
                        add(JsonObject(letter.jsonObject.filterKeys {
                            it == "speaker" || it == "text" || it == "id"
                        }))
                    }
                })
            }
        }

        fun note(latest: Boolean) = buildString {
            append("第${number}页")
            data["panel"]?.let { append(" 格$it") }
            data["ref_id"]?.let { append(" $it") }
            if (!latest) {
                append("（已替换）")
                return@buildString
            }
            if (data.string("review") == "preview_attached") append("（曾附校样）")
            for (item in data.getValue("letters").jsonArray) {
                val letter = item.jsonObject
                append(' ')
                letter.string("speaker")?.takeIf { it.isNotBlank() }?.let { append(JsonPrimitive(it)).append('·') }
                append(JsonPrimitive(letter.string("text").orEmpty()))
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
        if (entries.none { it.comicBookId != null || it.hasComicEcho }) return entries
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
        return buildList<ChatEntry> {
            // Like attachment metadata, quote retired pages as reference data on the
            // originating request. Never teach the model to reply with a page dump.
            var origin = -1
            val notes = linkedMapOf<String, MutableList<String>>()
            fun flushNotes() {
                if (notes.isEmpty()) return
                val request = get(origin)
                val text = buildString {
                    append(request.content).append("\n\n").append(ComicEcho.NOTES_START)
                    for ((book, pages) in notes) {
                        append("\n作品 ").append(JsonPrimitive(book))
                        pages.forEach { append('\n').append(it.replace("【", "\\u3010")) }
                    }
                    append('\n').append(ComicEcho.NOTES_END)
                }
                set(origin, request.copy(wire = JsonObject(request.wire + ("content" to JsonPrimitive(text)))))
                notes.clear()
            }
            var i = 0
            while (i < entries.size) {
                val entry = entries[i]
                val batch = batches[i]
                if (batch == null) {
                    if (entry.role == "user") {
                        flushNotes()
                        origin = size
                    }
                    if (!entry.hasComicEcho || entry.content.isNotBlank() || entry.calls.isNotEmpty()) {
                        add(entry.withoutComicEcho())
                    }
                    i++
                    continue
                }
                val active = origin < 0 || i + batch.size >= keepFrom
                if (active) add(entry.withoutComicEcho())
                for ((j, page) in batch.withIndex()) {
                    val index = i + 1 + j
                    val last = latest[page.key] == index
                    if (active) {
                        val reply = entries[index]
                        if (index in full) {
                            add(reply)
                        } else {
                            val content = JsonPrimitive(page.summary(last).toString())
                            add(reply.copy(wire = JsonObject(reply.wire + ("content" to content))))
                        }
                    } else if (last || "ref_id" in page.data) {
                        notes.getOrPut(page.book) { mutableListOf() }.add(page.note(last))
                    }
                }
                if (!active && entry.content.isNotBlank()) {
                    add(entry.copy(wire = wireMessage("assistant", entry.content)))
                }
                i += batch.size + 1
            }
            flushNotes()
        }
    }
}
