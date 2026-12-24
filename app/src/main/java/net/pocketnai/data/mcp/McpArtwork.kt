package net.pocketnai.data.mcp

import kotlinx.serialization.json.*
import net.pocketnai.domain.chat.ChatFailure
import net.pocketnai.domain.chat.withArtwork
import net.pocketnai.domain.comic.ComicPage
import net.pocketnai.domain.comic.replaceArtwork

private data class Swap(val page: Int, val panel: Int?, val ref: String)

/** Preflight every target and reference. Commit once, with no generation or proof rendering. */
internal suspend fun McpShelf.replaceArtwork(
    args: JsonObject, images: suspend (List<String>) -> McpPageImages, active: (String) -> Boolean,
): JsonObject {
    if (args.keys != setOf("action", "book_id", "order_revision", "replacements"))
        throw McpToolFailure("换图仅接受 action、book_id、order_revision 和 replacements")
    val target = books[args.textField("book_id")] ?: throw McpToolFailure("请先共享目标漫画")
    val rows = args["replacements"] as? JsonArray
    if (rows == null || rows.size !in 1..64) throw McpToolFailure("replacements 须为 1–64 项")
    val swaps = rows.map { row ->
        val item = row as? JsonObject ?: throw McpToolFailure("每项需提供 page 和 ref_id")
        if (item.keys.any { it !in setOf("page", "panel", "ref_id") }) throw McpToolFailure("不支持的换图参数")
        Swap(item.number("page"), if ("panel" in item) item.number("panel") else null, item.textField("ref_id"))
    }
    if (swaps.distinctBy { it.page to it.panel }.size != swaps.size) throw McpToolFailure("换图位置重复")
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
        val changed = mutableMapOf<Int, ComicPage>()
        for (swap in swaps) {
            val current = changed[swap.page] ?: book.pages[swap.page - 1]
            changed[swap.page] = try {
                current.withArtwork(refs.paths.getValue(swap.ref), swap.panel)
            } catch (error: ChatFailure) {
                throw McpToolFailure("第 ${swap.page} 页：${error.userMessage}，未修改任何页面")
            }
        }
        val updated = book.replaceArtwork(changed)
        agent.replaceSharedArtwork(snapshot, book, updated, numbers) { active(book.id) && refs.permitted() }
        if (!active(book.id) || !refs.permitted()) throw McpToolFailure("授权已变更，请重新检查漫画")
        buildJsonObject {
            put("status", "succeeded"); put("book_id", book.id)
            put("pages", updated.pages.size); put("order_revision", updated.orderRevision())
            put("replaced_pages", JsonArray(numbers.map { JsonPrimitive(it) }))
        }
    }
}
