package net.pocketnai.data.mcp

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import net.pocketnai.domain.chat.*
import net.pocketnai.domain.comic.*
import net.pocketnai.domain.mcp.McpComics
import net.pocketnai.domain.mcp.McpComicPlan
import net.pocketnai.ui.comic.ComicAgent
import net.pocketnai.ui.comic.fitLetters

/** Only complete pages are visible. Never persist a file path received from the caller. */
internal class McpComicWrite private constructor(
    private val jobId: String,
    val plan: McpComicPlan,
    private val pages: List<ComicPage>,
    val target: McpComicSession,
    private val original: List<String>,
    private val starter: ComicPage?,
    private val active: () -> Boolean,
    private val activate: () -> Unit,
) {
    val firstPage = if (starter == null) original.size + 1 else 1
    val description = "《${plan.draft.title}》 · 第 ${firstPage} 页起 · ${pages.size} 页 · ${plan.mode.title} · ${plan.prompts.size} 张"
    private var attached = 0
    private val pending = mutableListOf<String>()

    private fun expected() = if (attached == 0) original
        else original.take(firstPage - 1) + pages.take(attached).map { it.id }
    private fun placeholder() = starter.takeIf { attached == 0 }
    suspend fun validate() {
        target.agent.checkAppend(target.bookId, expected(), placeholder())
        if (!active()) throw McpToolFailure("漫画共享已变化，请重新确认")
    }

    private suspend fun commit(batch: List<ComicPage>, available: () -> Boolean) {
        target.agent.addPages(plan.draft.copy(pages = batch), expected(), placeholder()) { active() && available() }
        if (!plan.blank) target.added(jobId, firstPage + attached, batch)
        attached += batch.size
        withContext(Dispatchers.Main.immediate) { if (active()) activate() }
    }

    suspend fun addExisting(paths: List<List<String>>, available: () -> Boolean) {
        commit(if (plan.blank) pages else pages.mapIndexed { i, page -> withArt(i, page, paths[i]) }, available)
    }

    private fun withArt(i: Int, page: ComicPage, paths: List<String>) =
        plan.page(i, paths).copy(letters = page.letters)

    suspend fun generated(path: String): Int {
        pending += path
        if (pending.size == plan.width(attached)) {
            commit(listOf(withArt(attached, pages[attached], pending))) { true }
            pending.clear()
        }
        return attached
    }

    companion object {
        suspend fun prepare(
            jobId: String, name: String, args: JsonObject, shared: McpComicSession?, newAgent: () -> ComicAgent,
            current: (String) -> McpComicSession?, connected: () -> Boolean, share: (McpComicSession) -> Unit,
        ): McpComicWrite {
            val create = name == McpComics.CREATE || args["new_book"] == JsonPrimitive(true)
            if (("new_book" in args && args["new_book"] !in listOf(JsonPrimitive(true), JsonPrimitive(false))) ||
                (create && "book_id" in args)) throw McpToolFailure("请明确新建或续画")
            val parent = if (create) null else shared
            if ("book_id" in args && (parent == null || args["book_id"] != JsonPrimitive(parent.bookId)))
                throw McpToolFailure("只能追加到本次共享的漫画")
            if (parent != null && !parent.append) throw McpToolFailure("请在「管理共享」中为该漫画开启「追加」")
            val agent = parent?.agent ?: newAgent()
            agent.ready()
            val previous = parent?.let { session ->
                agent.shelf.value?.find { it.id == session.bookId } ?: throw McpToolFailure("共享漫画已删除")
            }
            val plan = McpComics.parse(name, args, previous)
            if (parent != null && !parent.lettering && plan.overlays.any { it != null })
                throw McpToolFailure("请在「管理共享」中为该漫画开启「改字」")
            // Typeset before quoting. A bad overlay must never trigger a paid call.
            val pages = withContext(Dispatchers.Default) {
                plan.draft.pages.mapIndexed { index, page ->
                    val edit = plan.overlays[index] ?: return@mapIndexed page
                    val layout = if (plan.mode == ComicMode.Page) page.copy(fullArt = "pending") else page
                    ComicTools.parse { fitLetters(layout, edit) }.copy(fullArt = null)
                }
            }
            val target = parent ?: McpComicSession(plan.draft.id, true, agent, append = true,
                starter = if (plan.blank) pages.single() else null, arrange = true, pageChanges = true)
            var owner = parent
            return McpComicWrite(jobId, plan, pages, target, previous?.pages.orEmpty().map { it.id },
                starter = parent?.starter?.takeIf { previous?.pages?.singleOrNull() == it },
                active = { connected() && current(target.bookId) === owner },
                activate = { if (owner !== target) { share(target); owner = target } }
            ).also { it.validate() }
        }
    }
}
