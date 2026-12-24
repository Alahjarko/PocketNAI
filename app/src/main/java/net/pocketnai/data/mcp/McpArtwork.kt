package net.pocketnai.data.mcp

import kotlinx.serialization.json.*
import net.pocketnai.domain.chat.*

/** Preflight every target and reference. Commit once, with no generation or proof rendering. */
internal suspend fun McpShelf.replaceArtwork(
    args: JsonObject, images: suspend (List<String>) -> McpPageImages, active: (String) -> Boolean,
): JsonObject {
    val target = books[args.textField("book_id")] ?: throw McpToolFailure("请先共享目标漫画")
    val swaps = ArtworkRequest.parse(args)
    val numbers = swaps.map { it.page }.toSet()
    return target.changePages(numbers) {
        val agent = target.agent
        val snapshot = agent.shelf.value ?: throw McpToolFailure("漫画暂不可用")
        val book = snapshot.singleOrNull { it.id == target.bookId } ?: throw McpToolFailure("漫画已删除")
        if (!active(book.id)) throw McpToolFailure("请先完成漫画任务或检查共享状态")
        if (book.orderRevision() != args.textField("order_revision"))
            throw McpToolFailure("漫画已变化，请用 list_comics 获取最新的 order_revision")
        if (numbers.any { it > book.pages.size }) throw McpToolFailure("漫画页码无效")
        val refs = images(swaps.map { it.ref })
        val updated = book.swapArtwork(swaps, refs.paths)
        agent.replaceSharedArtwork(snapshot, book, updated, numbers) { active(book.id) && refs.permitted() }
        if (!active(book.id) || !refs.permitted()) throw McpToolFailure("授权已变更，请重新检查漫画")
        buildJsonObject {
            put("status", "succeeded"); put("book_id", book.id)
            put("pages", updated.pages.size); put("order_revision", updated.orderRevision())
            put("replaced_pages", JsonArray(numbers.map { JsonPrimitive(it) }))
        }
    }
}
