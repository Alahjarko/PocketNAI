package net.pocketnai.data.mcp

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import net.pocketnai.domain.chat.*
import net.pocketnai.domain.mcp.McpComics
import net.pocketnai.domain.mcp.McpProtocol
import net.pocketnai.domain.comic.ComicPage
import net.pocketnai.ui.comic.ComicAgent
import net.pocketnai.ui.comic.ComicReview

/** One explicitly shared book. Re-selecting it invalidates old revisions. */
internal class McpComicSession(
    val bookId: String, val lettering: Boolean, internal val agent: ComicAgent, val append: Boolean = false,
    val starter: ComicPage? = null, val arrange: Boolean = false, val pageChanges: Boolean = false,
) {
    val grant = McpBookGrant(append, lettering, arrange, pageChanges)
    private val lock = Mutex()

    fun requirePageChanges() {
        if (!pageChanges) throw McpToolFailure("请在「管理共享」中为该漫画开启「换页与删除」")
    }

    suspend fun changePages(numbers: Collection<Int>, block: suspend () -> JsonObject): JsonObject = lock.withLock {
        requirePageChanges()
        block().also { numbers.forEach { initial.remove(it) } }
    }

    private val chat = ChatConversation("mcp", updatedAt = 0, entries = listOf(
        ChatEntry("shared", wireMessage("tool", ""), comicBookId = bookId)
    ))

    // A newly attached page can be lettered without downloading a proof first. A read,
    // edit, or permission change invalidates its initial token, just like a normal revision.
    private data class Initial(val job: String, val page: ComicPage, val revision: String)
    private val initial = java.util.concurrent.ConcurrentHashMap<Int, Initial>()

    suspend fun added(job: String, first: Int, pages: List<ComicPage>) = lock.withLock {
        if (lettering) pages.forEachIndexed { i, page ->
            initial[first + i] = Initial(job, page, agent.issueRevision(page))
        }
    }

    fun revisions(job: String, first: Int, count: Int) = buildJsonArray {
        val pages = agent.shelf.value?.find { it.id == bookId }?.pages ?: return@buildJsonArray
        for (number in first until first + count) {
            val (owner, page, revision) = initial[number] ?: continue
            if (owner == job && pages.getOrNull(number - 1) == page) add(buildJsonObject { put("page", number); put("revision", revision) })
        }
    }

    fun info(): JsonObject? = agent.shelf.value?.find { it.id == bookId }?.let { book ->
        val count = if (starter != null && book.pages.singleOrNull() == starter) 0 else book.pages.size
        buildJsonObject {
            put("book_id", bookId); put("title", book.title); put("pages", count)
            put("order_revision", book.orderRevision()); put("can_arrange", arrange)
            put("can_change_pages", pageChanges)
            put("page_change_tools", buildJsonArray {
                if (pageChanges && count > 0) add(ComicTools.REPLACE)
                if (pageChanges && count > 1) add(McpComics.DELETE)
                if (pageChanges && count > 0) add(ComicProjectTools.EDIT)
            })
            book.arrangement?.let {
                if (pageChanges && it.changesPages && it.restore(book, emptyList()) != null) put("can_undo", it.action)
            }
            put("can_letter", lettering); put("can_append", append); put("next_page", count + 1)
        }
    }

    suspend fun call(name: String, args: JsonObject, active: () -> Boolean): JsonObject = lock.withLock {
        if (!active() || args.string("book_id") != bookId) throw McpToolFailure("请在本机助手连接中选择要共享的漫画")
        if (name == ComicTools.LETTER && !lettering) throw McpToolFailure("本次漫画仅供审图，未授权修改文字")
        if (name !in setOf(ComicTools.READ, ReviewTools.REGION, ComicTools.LETTER, ComicProjectTools.OUTLINE)) throw McpToolFailure("不支持此操作")
        try {
            val (_, data) = agent.handle(ToolCall("mcp", name, args.toString()), chat, canCommit = active) { _, _ -> ComicReview.Vision }
            if (name == ComicTools.READ || name == ComicTools.LETTER)
                args.getValue("page").jsonPrimitive.intOrNull?.let { initial.remove(it) }
            val images = agent.takeToolImages()
            if (!active()) throw McpToolFailure("本次漫画共享已结束")
            McpProtocol.visual(Json.parseToJsonElement(data).jsonObject, images)
        } finally {
            agent.forgetPreviews()
        }
    }
}
