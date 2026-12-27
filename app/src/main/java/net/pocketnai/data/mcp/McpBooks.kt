package net.pocketnai.data.mcp

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import net.pocketnai.domain.chat.*
import net.pocketnai.domain.agent.ComicAccessLevel
import net.pocketnai.domain.comic.ComicBook
import net.pocketnai.domain.comic.blankCover
import net.pocketnai.ui.comic.ComicAgent

@Serializable
internal data class McpBookGrant(
    val append: Boolean = false, val lettering: Boolean = false, val arrange: Boolean = false,
    val pageChanges: Boolean = false,
    val level: ComicAccessLevel? = null,
) {
    val effectiveLevel: ComicAccessLevel get() = level ?: if (append || lettering || arrange || pageChanges)
        ComicAccessLevel.EDIT else ComicAccessLevel.READ

    companion object {
        fun readOnly() = McpBookGrant(level = ComicAccessLevel.READ)
        fun editable() = McpBookGrant(append = true, lettering = true, arrange = true, pageChanges = true, level = ComicAccessLevel.EDIT)
        fun fromLevel(level: ComicAccessLevel): McpBookGrant? = when (level) {
            ComicAccessLevel.NONE -> null
            ComicAccessLevel.READ -> readOnly()
            ComicAccessLevel.EDIT -> editable()
        }
    }
}

@Serializable
internal data class McpBookSelection(val grants: Map<String, McpBookGrant> = emptyMap(), val current: String? = null)

internal data class McpShelf(
    val books: Map<String, McpComicSession> = emptyMap(),
    val current: String? = null,
    val previous: McpBookSelection = McpBookSelection(),
) {
    fun accessOf(bookId: String): ComicAccessLevel =
        (books[bookId]?.grant ?: previous.grants[bookId])?.effectiveLevel ?: ComicAccessLevel.NONE
    val effectiveCurrent: String? get() = current ?: previous.current
    val configuredCount: Int get() = if (books.isNotEmpty()) books.size else previous.grants.size

    fun resolve(args: JsonObject): McpComicSession? {
        val rawBookId = args["book_id"]?.takeUnless { it is JsonNull }
        val id = if (rawBookId != null) (rawBookId as? JsonPrimitive)?.takeIf { it.isString }?.content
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

    private fun publish(books: Map<String, McpComicSession>, grants: Map<String, McpBookGrant>, current: String?) {
        val selection = McpBookSelection(grants, current)
        access.saveSelection(selection)
        mutable.value = McpShelf(books, current?.takeIf { it in books } ?: books.keys.lastOrNull(), selection)
    }

    fun share(book: McpComicSession) = publish(value.books + (book.bookId to book),
        value.previous.grants + (book.bookId to book.grant), book.bookId)

    fun select(id: String) {
        if (id in value.previous.grants) publish(value.books, value.previous.grants, id)
    }
    fun remove(id: String) {
        val remaining = value.previous.grants - id
        publish(value.books - id, remaining, value.previous.current?.takeIf { it in remaining } ?: remaining.keys.lastOrNull())
    }

    private fun session(book: ComicBook, grant: McpBookGrant) =
        McpComicSession(book.id, grant, agent(), book.blankCover())

    fun configure(book: ComicBook, grant: McpBookGrant, live: Boolean = true) {
        if (!grant.effectiveLevel.canRead) return remove(book.id)
        val grants = value.previous.grants + (book.id to grant)
        val books = if (live) value.books + (book.id to session(book, grant)) else value.books - book.id
        val current = if (book.id in value.previous.grants) value.previous.current ?: book.id else book.id
        publish(books, grants, current)
    }

    suspend fun restore() {
        if (value.previous.grants.isEmpty()) return
        val library = agent()
        library.ready()
        // A draft can change while the library is loading.
        val before = value
        val previous = before.previous
        val available = library.shelf.value.orEmpty().associateBy { it.id }
        val restored = previous.grants.mapNotNull { (id, grant) ->
            val book = available[id] ?: return@mapNotNull null
            if (!grant.effectiveLevel.canRead) return@mapNotNull null
            id to (before.books[id] ?: session(book, grant))
        }.toMap()
        publish(restored, restored.mapValues { it.value.grant }, previous.current?.takeIf { it in restored } ?: restored.keys.lastOrNull())
    }

    suspend fun edit(args: JsonObject, busy: () -> Set<String>): JsonObject {
        val shelf = value
        val target = shelf.resolve(args) ?: throw McpToolFailure("请先共享目标漫画")
        return target.editBook { editLocked(shelf, target, args, busy) }
    }

    private suspend fun editLocked(
        shelf: McpShelf, target: McpComicSession, args: JsonObject, busy: () -> Set<String>,
    ): JsonObject {
        val agent = target.agent
        val paused = agent.otherPlans("mcp")
        return withContext(Dispatchers.Main.immediate) {
            val snapshot = agent.shelf.value ?: throw McpToolFailure("漫画暂不可用")
            val shared = snapshot.filter { it.id in shelf.books }
            if (value !== shelf) throw McpToolFailure("共享已变化，请重新列出漫画")
            val book = shared.singleOrNull { it.id == target.bookId } ?: throw McpToolFailure("目标漫画已删除")
            val undo = args.string("action") == "undo"
            if (undo && book.arrangement?.changesPages == true) target.requirePageChanges()
            else if (!target.arrange && !(undo && target.pageChanges)) throw McpToolFailure("请先允许目标漫画整理页面")
            if (args["book_revision"] != JsonPrimitive(book.orderRevision()))
                throw McpToolFailure("漫画已变化，请用 list_comics 获取最新的 book_revision")
            val blocked = paused + busy()
            if (undo && book.id !in blocked && agent.canUndoEdit(book.id) &&
                target.lettering && target.pageChanges && target.arrange) {
                return@withContext agent.undoEdit(snapshot, book, args) { value === shelf && book.id !in busy() }
            }
            if (undo && book.arrangement?.changesPages != true && !target.arrange)
                throw McpToolFailure("未授权整理页面")
            val change = ComicTools.parse { ComicProjectTools.plan(args, shared, book, blocked) }
            agent.arrangeShared(snapshot, change) { value === shelf && book.id !in busy() && change.source?.id !in busy() }
            buildJsonObject {
                put("status", "succeeded"); put("book_id", target.bookId)
                put("pages", change.updated.pages.size); put("book_revision", change.updated.orderRevision())
                put("message", change.message)
            }
        }
    }
}
