package net.pocketnai.data.mcp

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import net.pocketnai.domain.chat.*
import net.pocketnai.domain.mcp.McpProtocol
import net.pocketnai.ui.comic.ComicAgent
import net.pocketnai.ui.comic.ComicReview

/** One explicitly selected draft per connection. Re-selecting it invalidates old revisions. */
internal class McpComicSession(val bookId: String, val lettering: Boolean, private val agent: ComicAgent) {
    private val lock = Mutex()
    private val chat = ChatConversation("mcp", updatedAt = 0, entries = listOf(
        ChatEntry("shared", wireMessage("tool", ""), comicBookId = bookId)
    ))

    fun info(): JsonObject? = agent.shelf.value?.find { it.id == bookId }?.let { book ->
        buildJsonObject {
            put("book_id", bookId); put("title", book.title); put("pages", book.pages.size)
            put("can_letter", lettering)
        }
    }

    suspend fun call(name: String, args: JsonObject, active: () -> Boolean): JsonObject = lock.withLock {
        if (!active() || args.string("book_id") != bookId) throw McpToolFailure("请在本机助手连接中选择要共享的漫画")
        if (name == ComicTools.LETTER && !lettering) throw McpToolFailure("本次漫画仅供审图，未授权修改文字")
        if (name !in setOf(ComicTools.READ, ReviewTools.REGION, ComicTools.LETTER)) throw McpToolFailure("不支持此操作")
        try {
            val (_, data) = agent.handle(ToolCall("mcp", name, args.toString()), chat, canCommit = active) { _, _ -> ComicReview.Vision }
            val images = agent.takeToolImages()
            if (!active()) throw McpToolFailure("本次漫画共享已结束")
            McpProtocol.visual(Json.parseToJsonElement(data).jsonObject, images)
        } finally {
            agent.forgetPreviews()
        }
    }
}
