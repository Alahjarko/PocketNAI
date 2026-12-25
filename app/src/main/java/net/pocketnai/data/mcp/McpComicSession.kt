package net.pocketnai.data.mcp

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import net.pocketnai.domain.chat.*
import net.pocketnai.domain.mcp.McpProtocol
import net.pocketnai.domain.comic.ComicPage
import net.pocketnai.ui.comic.ComicAgent
import net.pocketnai.ui.comic.ComicReview

/** One explicitly shared book. Re-selecting it invalidates old revisions. */
internal class McpComicSession(
    val bookId: String, val grant: McpBookGrant, internal val agent: ComicAgent,
    val starter: ComicPage? = null,
) {
    constructor(bookId: String, lettering: Boolean, agent: ComicAgent, append: Boolean = false,
        starter: ComicPage? = null, arrange: Boolean = false, pageChanges: Boolean = false) :
        this(bookId, McpBookGrant(append, lettering, arrange, pageChanges), agent, starter)

    val lettering = grant.level?.canEdit ?: grant.lettering
    val append = grant.level?.canEdit ?: grant.append
    val arrange = grant.level?.canEdit ?: grant.arrange
    val pageChanges = grant.level?.canEdit ?: grant.pageChanges
    private val lock = Mutex()

    suspend fun editBook(block: suspend () -> JsonObject): JsonObject = lock.withLock { block() }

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
            if (owner == job && pages.getOrNull(number - 1) == page && agent.hasRevision(page, revision)) add(buildJsonObject { put("page", number); put("revision", revision) })
        }
    }

    fun info(): JsonObject? = agent.shelf.value?.find { it.id == bookId }?.let { book ->
        val count = if (starter != null && book.pages.singleOrNull() == starter) 0 else book.pages.size
        buildJsonObject {
            put("book_id", bookId); put("title", book.title); put("pages", count)
            put("book_revision", book.orderRevision()); put("can_arrange", arrange)
            put("reading_direction", book.readingDirection.name.lowercase())
            put("access", grant.effectiveLevel.name.lowercase())
            put("can_change_pages", pageChanges)
            put("can_undo", (agent.canUndoEdit(book.id) && lettering && arrange && pageChanges) ||
                book.arrangement?.let { (if (it.changesPages) pageChanges else arrange) &&
                    it.restore(book, agent.shelf.value.orEmpty()) != null } == true)
            put("can_letter", lettering); put("can_append", append); put("next_page", count + 1)
        }
    }

    suspend fun call(name: String, args: JsonObject, vision: () -> Boolean = { true }, active: () -> Boolean): JsonObject = lock.withLock {
        if (!active() || args.string("book_id") != bookId) throw McpToolFailure("请在本机助手连接中选择要共享的漫画")
        if (name == ComicTools.LETTER && !lettering) throw McpToolFailure("本次漫画仅供审图，未授权修改文字")
        if (name !in setOf(ComicTools.READ, ComicTools.LETTER)) throw McpToolFailure("不支持此操作")
        try {
            val enabled = vision()
            val (_, data) = agent.handle(ToolCall("mcp", name, args.toString()), chat, canCommit = active, visionEnabled = enabled) { _, _ -> ComicReview.Vision }
            if ("region" !in args) (args["page"] as? JsonPrimitive)?.intOrNull?.let { initial.remove(it) }
            val images = agent.takeToolImages()
            if (!active()) throw McpToolFailure("本次漫画共享已结束")
            val meta = Json.parseToJsonElement(data).jsonObject
            if (images.isEmpty() || !vision()) McpProtocol.text(JsonObject(meta + ("review" to JsonPrimitive("text_only"))))
            else McpProtocol.visual(meta, images)
        } finally {
            agent.forgetPreviews()
        }
    }
}
