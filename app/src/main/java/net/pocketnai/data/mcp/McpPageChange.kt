package net.pocketnai.data.mcp

import kotlinx.serialization.json.*
import net.pocketnai.domain.agent.ComicMutation
import net.pocketnai.domain.chat.*
import net.pocketnai.domain.comic.*
import net.pocketnai.domain.mcp.McpProtocol
import net.pocketnai.ui.comic.typeset

internal data class McpPageImages(val paths: Map<String, String>, val permitted: () -> Boolean)

internal fun JsonObject.textField(key: String): String =
    (get(key) as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.content
        ?: throw McpToolFailure("请提供有效的 $key")

internal suspend fun McpShelf.changePage(
    args: JsonObject, images: suspend (List<String>) -> McpPageImages, vision: () -> Boolean,
    active: (String, String?) -> Boolean,
): JsonObject {
    val target = books[args.textField("book_id")] ?: throw McpToolFailure("请先共享目标漫画")
    val agent = target.agent
    val snapshot = agent.shelf.value ?: throw McpToolFailure("漫画暂不可用")
    fun findBook(id: String) = snapshot.singleOrNull { it.id == id } ?: throw McpToolFailure("漫画已删除")
    val book = findBook(target.bookId)
    val mutation = ComicMutation.parse(args, book)
    val number = mutation.number
    return target.changePages(listOf(number)) {
        mutation.revision?.let { agent.checkRevision(mutation.old, it) }
        val source = mutation.source
        val other = source?.let { findBook(it.bookId) }
        val origin = source?.let { books[it.bookId] ?: throw McpToolFailure("请先共享来源漫画") }
        val original = source?.let { other?.pages?.getOrNull(it.page - 1) ?: throw McpToolFailure("来源页码无效") }
        if (original != null) checkNotNull(origin).agent.checkRevision(original, checkNotNull(source).revision)
        val paused = agent.otherPlans("mcp")
        fun available() = book.id !in paused && (other == null || other.id !in paused) && active(book.id, other?.id)
        if (!available()) throw McpToolFailure("请先完成漫画任务或检查共享状态")
        val refs = images(mutation.refs)
        val next = mutation.resolve(refs.paths, original)?.let { typeset(it, mutation.plan?.overlays?.single()) }
        val updated = book.changePage(number, next)
        val details = agent.changeSharedPage(snapshot, book, number, updated, other, vision() && mutation.mode == null) {
            if (original != null) checkNotNull(origin).agent.checkRevision(original, checkNotNull(source).revision)
            available() && refs.permitted()
        }
        val proofs = try { if (vision()) agent.takeToolImages() else emptyList() } finally { agent.forgetPreviews() }
        if (!active(book.id, other?.id) || !refs.permitted()) throw McpToolFailure("授权已变更，请重新检查漫画")
        val includeProof = proofs.isNotEmpty() && vision()
        val result = buildJsonObject {
            put("status", "succeeded"); put("book_id", book.id); put("page", number)
            put("pages", updated.pages.size); put("book_revision", updated.orderRevision())
            if (next == null) put("deleted", true) else {
                details.forEach { (k, v) -> put(k, v) }
                put("review", if (includeProof) "preview_attached" else "text_only")
            }
        }
        if (includeProof) McpProtocol.visual(result, proofs) else McpProtocol.text(result)
    }
}
