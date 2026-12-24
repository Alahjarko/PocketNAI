package net.pocketnai.data.mcp

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import net.pocketnai.domain.chat.*
import net.pocketnai.domain.comic.*
import net.pocketnai.domain.mcp.McpComics
import net.pocketnai.domain.mcp.McpProtocol
import net.pocketnai.ui.comic.fitLetters

internal data class McpPageImages(val paths: Map<String, String>, val permitted: () -> Boolean)

internal fun JsonObject.number(key: String): Int =
    (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull?.takeIf { it > 0 }
        ?: throw McpToolFailure("请提供从 1 开始的整数 $key")

internal fun JsonObject.textField(key: String): String =
    (get(key) as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.content
        ?: throw McpToolFailure("请提供有效的 $key")

/** Resolve only published references. A page revision binds both the page identity and its contents. */
internal suspend fun McpShelf.changePage(
    name: String, args: JsonObject, images: suspend (List<String>) -> McpPageImages,
    active: (String, String?) -> Boolean,
): JsonObject {
    val target = books[args.textField("book_id")] ?: throw McpToolFailure("请先共享目标漫画")
    val number = args.number("page")
    return target.changePages(listOf(number)) {
        val agent = target.agent
        val paused = agent.otherPlans("mcp")
        val snapshot = agent.shelf.value ?: throw McpToolFailure("漫画暂不可用")
        fun findBook(id: String) = snapshot.singleOrNull { it.id == id } ?: throw McpToolFailure("漫画已删除")
        fun read(session: McpComicSession, book: ComicBook, input: JsonObject): ComicPage {
            val page = book.pages.getOrNull(input.number("page") - 1) ?: throw McpToolFailure("漫画页码无效")
            session.agent.checkRevision(page, input.textField("revision"))
            return page
        }
        val book = findBook(target.bookId)
        val old = read(target, book, args)
        val source = args["source"]?.let {
            val input = it as? JsonObject ?: throw McpToolFailure("请提供来源页和版本")
            if (input.keys != setOf("book_id", "page", "revision")) throw McpToolFailure("来源参数有误")
            input
        }
        val origin = source?.let {
            books[it.textField("book_id")] ?: throw McpToolFailure("请先共享来源漫画")
        }
        val other = origin?.let { findBook(it.bookId) }
        fun available() = book.id !in paused && (other == null || other.id !in paused) && active(book.id, other?.id)
        if (!available()) throw McpToolFailure("请先完成漫画任务或检查共享状态")
        var permitted: () -> Boolean = { true }
        val fields = args.keys - setOf("book_id", "page", "revision")
        val next = when {
            name == McpComics.DELETE -> {
                if (book.pages.size == 1) throw McpToolFailure("至少保留一页，可直接替换最后一页")
                null
            }
            fields == setOf("ref_id") || fields == setOf("ref_id", "panel") -> {
                val ref = args.textField("ref_id")
                val resolved = images(listOf(ref))
                permitted = resolved.permitted
                old.withArtwork(resolved.paths.getValue(ref), if ("panel" in args) args.number("panel") else null)
            }
            fields == setOf("replacement") || fields == setOf("replacement", "mode") -> {
                val plan = McpComics.parse(McpComics.APPEND, buildJsonObject {
                    args["mode"]?.let { put("mode", it) }
                    put("pages", buildJsonArray { add(args.getValue("replacement")) })
                }, book)
                val refs = plan.refs.single()
                val resolved = images(refs)
                permitted = resolved.permitted
                val art = plan.page(0, refs.map(resolved.paths::getValue)).copy(id = old.id)
                plan.overlays.single()?.let { edit ->
                    withContext(Dispatchers.Default) { ComicTools.parse { fitLetters(art, edit) } }
                } ?: art
            }
            fields == setOf("source") && source != null && origin != null && other != null -> {
                val original = read(origin, other, source)
                if (other.id == book.id && original.id == old.id) throw McpToolFailure("来源与目标是同一页")
                original.copy(id = old.id, sourceBookId = other.id, sourcePageId = original.id)
            }
            else -> throw McpToolFailure("请只选一种换页方式：ref_id 换底图、replacement 重组整页或 source 复制整页")
        }
        if (next == old) throw McpToolFailure("页面内容未变化")
        val updated = book.changePage(number, next)
        val (details, proofs) = agent.changeSharedPage(snapshot, book, number, updated, other) {
            available() && permitted()
        }
        if (!active(book.id, other?.id) || !permitted()) throw McpToolFailure("授权已变更，请重新检查漫画")
        val result = buildJsonObject {
            put("status", "succeeded"); put("book_id", book.id); put("page", number)
            put("pages", updated.pages.size); put("order_revision", updated.orderRevision())
            if (next == null) put("deleted", true) else {
                details.forEach { (k, v) -> put(k, v) }
                put("review", "preview_attached")
            }
        }
        if (next == null) McpProtocol.text(result) else McpProtocol.visual(result, proofs)
    }
}
