package net.pocketnai.data.mcp

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import net.pocketnai.domain.chat.*
import net.pocketnai.domain.comic.ComicBook
import net.pocketnai.domain.comic.blankCover
import net.pocketnai.ui.comic.ComicAgent

@Serializable
internal data class McpBookGrant(
    val append: Boolean = false, val lettering: Boolean = false, val arrange: Boolean = false,
    val pageChanges: Boolean = false,
)

@Serializable
internal data class McpBookSelection(val grants: Map<String, McpBookGrant> = emptyMap(), val current: String? = null)

internal data class McpShelf(
    val books: Map<String, McpComicSession> = emptyMap(),
    val current: String? = null,
    val previous: McpBookSelection = McpBookSelection(),
) {
    fun resolve(args: JsonObject): McpComicSession? {
        val id = if ("book_id" in args) args.string("book_id")
            ?: throw McpToolFailure("请指定已共享的 book_id") else current ?: return null
        return books[id] ?: throw McpToolFailure("该漫画未共享，请在本机助手连接中恢复或选择原书，不要新建")
    }

    fun list() = buildJsonObject {
        val visible = books.values.mapNotNull { it.info() }
        put("books", JsonArray(visible))
        if (visible.any { it.string("book_id") == current }) put("current_book_id", current)
    }
}

// The saved selection carries no live agent, proof, or revision. Only a local action restores it.
internal class McpBooks(private val access: McpAccess, private val agent: () -> ComicAgent) {
    private val mutable = MutableStateFlow(McpShelf(previous = access.selection()))
    val state = mutable.asStateFlow()
    val value get() = state.value

    fun disconnect() { mutable.value = McpShelf(previous = value.previous) }
    fun forget() {
        access.saveSelection(McpBookSelection())
        mutable.value = McpShelf()
    }

    private fun publish(books: Map<String, McpComicSession>, current: String?) {
        val selection = McpBookSelection(books.mapValues { it.value.grant }, current)
        access.saveSelection(selection)
        mutable.value = McpShelf(books, current, selection)
    }

    fun share(book: McpComicSession) = publish(value.books + (book.bookId to book), book.bookId)
    fun select(id: String) {
        if (id in value.books) publish(value.books, id)
    }
    fun remove(id: String) {
        val remaining = value.books - id
        publish(remaining, value.current?.takeIf { it in remaining } ?: remaining.keys.lastOrNull())
    }

    private fun session(book: ComicBook, grant: McpBookGrant) =
        McpComicSession(book.id, grant.lettering, agent(), grant.append, book.blankCover(), grant.arrange, grant.pageChanges)

    fun configure(book: ComicBook, grant: McpBookGrant) {
        val shared = session(book, grant)
        val replacing = book.id in value.books
        publish(value.books + (book.id to shared), if (replacing) value.current else book.id)
    }

    suspend fun restore() {
        val before = value
        val previous = before.previous
        if (before.books.isNotEmpty() || previous.grants.isEmpty()) return
        val library = agent()
        library.ready()
        if (before !== value) return
        val available = library.shelf.value.orEmpty().associateBy { it.id }
        val restored = previous.grants.mapNotNull { (id, grant) ->
            val book = available[id] ?: return@mapNotNull null
            id to session(book, grant)
        }.toMap()
        publish(restored, previous.current?.takeIf { it in restored } ?: restored.keys.lastOrNull())
    }

    suspend fun edit(args: JsonObject, busy: () -> Set<String>): JsonObject {
        val shelf = value
        val target = shelf.resolve(args) ?: throw McpToolFailure("请先共享目标漫画")
        val agent = target.agent
        val paused = agent.otherPlans("mcp")
        return withContext(Dispatchers.Main.immediate) {
            val snapshot = agent.shelf.value ?: throw McpToolFailure("漫画暂不可用")
            val shared = snapshot.filter { it.id in shelf.books }
            if (value !== shelf) throw McpToolFailure("共享已变化，请重新列出漫画")
            fun verify(id: String, key: String) {
                val book = shared.singleOrNull { it.id == id } ?: throw McpToolFailure("只能整理已共享的漫画")
                if (args.string(key) != book.orderRevision())
                    throw McpToolFailure("漫画已变化，请用 list_comics 获取最新的 $key")
            }
            val book = shared.singleOrNull { it.id == target.bookId } ?: throw McpToolFailure("目标漫画已删除")
            if (args.string("action") == "undo" && book.arrangement?.changesPages == true) {
                target.requirePageChanges()
            } else if (!target.arrange) throw McpToolFailure("请先允许目标漫画整理页面")
            verify(target.bookId, "order_revision")
            if (args.string("action") in setOf("merge", "insert")) {
                verify(args.string("source_book_id") ?: throw McpToolFailure("请指定来源漫画"), "source_revision")
            }
            val change = ComicTools.parse {
                ComicProjectTools.plan(JsonObject(args - "order_revision" - "source_revision"), shared,
                    book, paused + busy())
            }
            agent.arrangeShared(snapshot, change)
            buildJsonObject {
                put("status", "succeeded"); put("book_id", target.bookId)
                put("pages", change.updated.pages.size); put("order_revision", change.updated.orderRevision())
                put("message", change.message)
            }
        }
    }
}

// A bulk artwork edit consumes the list_comics revision without individual page reads.
// IDs alone would miss local changes to art or lettering between listing and committing.
private val revisionJson = Json { encodeDefaults = true }
internal fun ComicBook.orderRevision() = McpJobStore.digest(
    id + ":" + revisionJson.encodeToString(pages) + ":" + arrangement?.changeId.orEmpty()
)
