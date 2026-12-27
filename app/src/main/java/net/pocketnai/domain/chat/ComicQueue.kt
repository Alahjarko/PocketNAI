package net.pocketnai.domain.chat

import net.pocketnai.domain.agent.allowsAuto
import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable
import net.pocketnai.domain.comic.ComicBook
import net.pocketnai.domain.comic.ComicPage
import net.pocketnai.domain.model.ReferenceImage

/** Local to the owning conversation. No credentials, approval or image bytes are persisted. */
@Serializable
class ComicWork internal constructor(
    val chatId: String,
    internal val draft: ComicBook,
    val mode: ComicMode,
    val originalPages: List<String>,
    val items: List<ImageChatTools.ParsedNovelAiItem>,
    val openAiItems: List<ImageChatTools.ParsedOpenAiItem> = emptyList(),
    internal val starter: ComicPage? = null,
) {
    val bookId get() = draft.id
    val title get() = draft.title
    internal fun width(page: ComicPage) = if (mode == ComicMode.Page) 1 else page.layout.panels.size
    fun pageAt(index: Int): Int {
        var end = 0
        for ((i, page) in draft.pages.withIndex()) {
            end += width(page)
            if (index < end) return originalPages.size + i + 1
        }
        return originalPages.size + draft.pages.size
    }
}

@Serializable
data class ComicCheckpoint(
    val work: ComicWork,
    val paths: List<String> = emptyList(),
    val attached: Int = 0,
    val uncertain: Boolean = false,
) {
    val done get() = paths.size
    val total get() = work.items.size + work.openAiItems.size

    /** A partial panel set stays in the checkpoint, never in the reader. */
    internal fun completePages(): List<ComicPage> = buildList {
        var start = 0
        for (page in work.draft.pages) {
            val end = start + work.width(page)
            if (end > done) break
            add(if (work.mode == ComicMode.Page) page.withWholeImage(paths[start])
                else page.withPanelImages(List(4) { if (start + it < end) paths[start + it] else "" }))
            start = end
        }
    }

    internal fun merge(current: ComicBook?): ComicBook? {
        val completed = completePages()
        if (current == null && (work.originalPages.isNotEmpty() || attached > 0))
            throw ChatFailure("漫画已删除，已停止续画")
        val starter = work.starter
        if (starter != null && attached == 0 && current?.pages?.singleOrNull() == starter)
            return if (completed.isEmpty()) current else checkNotNull(current).copy(pages = completed, lastPage = completed.first().id)
        if (starter != null && current == null) throw ChatFailure("空白首页已删除，已停止续画")
        val ids = current?.pages.orEmpty().map { it.id }
        val expected = work.originalPages + completed.map { it.id }
        // A crash may have occurred between saving the book and recording the new page count.
        if (ids.size !in (work.originalPages.size + attached)..expected.size ||
            ids != expected.take(ids.size) || (current != null && current.id != work.bookId))
            throw ChatFailure("漫画页序已变化，已停止追加")
        if (ids.size == expected.size) return current
        return (current ?: work.draft).copy(pages = current?.pages.orEmpty() + completed.drop(ids.size - work.originalPages.size))
    }
}

internal class ComicQueue(
    private val images: ChatImageGenerator,
    private val permission: ChatToolPermission = ChatToolPermission.ASK,
    private val pause: suspend () -> Unit = { delay(1000) },
) {
    suspend fun run(
        initial: ComicCheckpoint,
        confirm: suspend (ChatImagePlan) -> Boolean,
        active: () -> Boolean,
        progress: (Int, Int, ChatImageQuote) -> Unit,
        onImage: (ChatImage) -> Unit,
        save: suspend (ComicCheckpoint) -> Unit,
        attach: suspend (ComicCheckpoint) -> Unit,
        onAttempted: (Int) -> Unit = {},
    ): ChatBatchResult {
        val account = images.authorizationKey()
        val work = initial.work
        val output = mutableListOf<ChatImage>()
        val requested = initial.total - initial.done
        fun result(status: String, message: String) = ChatBatchResult(output.toList(), status, message, requested)
        val openAi = work.openAiItems.isNotEmpty()
        fun valid() = active() && (images.openAiParams() != null) == openAi && images.authorizationKey() == account
        if (!valid()) throw ChatFailure("请切换到原生图服务后续画")
        var state = initial
        suspend fun publishPages() {
            val complete = state.completePages().size
            if (complete > state.attached) {
                attach(state)
                state = state.copy(attached = complete)
                save(state)
            }
        }
        publishPages()
        val cache = mutableMapOf<Pair<List<ChatReferenceSpec>, net.pocketnai.domain.model.ImageModel>, List<ReferenceImage>>()
        val pending = if (openAi) work.openAiItems.drop(initial.done).map { item ->
            if (!valid()) throw ChatFailure("已停止漫画计划")
            val refs = images.prepareReferences(item.references, null)
            ChatPlannedImage(images.currentParams().copy(prompt = item.params.prompt),
                images.quoteOpenAi(item.params, refs), item.params, refs)
        } else work.items.drop(initial.done).map { item ->
            if (!valid()) throw ChatFailure("已停止漫画计划")
            val refs = cache.getOrPut(item.references to item.params.model) {
                images.prepareReferences(item.references, item.params.model)
            }
            ChatPlannedImage(item.params, images.quote(item.params, refs), references = refs)
        }
        // An ambiguous previous send can cost twice. Never silently resume that image.
        val full = permission.allowsAuto(initial.total, isComic = true) && !initial.uncertain
        if (pending.isNotEmpty() && !full && !confirm(ChatImagePlan(pending, initial.done)))
            return result("cancelled", "已取消，未发送图片请求")
        if (!valid()) return result("cancelled", "授权条件改变，已停止生成")
        save(state)
        var approved = pending
        for (chunk in pending.chunked(ImageChatTools.MAX_IMAGES)) {
            if (output.isNotEmpty()) pause()
            if (!valid()) return result("cancelled", "已暂停漫画")
            val start = state.done
            val batch = ChatImageBatch(images, pause)
            var markedForSend = false
            val outcome = try {
                batch.executeItems(
                    chunk, if (full) ChatToolPermission.FULL else ChatToolPermission.ASK,
                    confirm = { part ->
                        val index = start - initial.done + part.completed
                        val quotes = part.items.map { it.quote }
                        if (quotes == approved.drop(index).take(quotes.size).map { it.quote }) true
                        else {
                            val remaining = part.items + approved.drop(index + quotes.size).map {
                                it.copy(quote = images.quoteItem(it))
                            }
                            val accepted = confirm(ChatImagePlan(remaining, initial.done + index, changed = true))
                            if (accepted) approved = approved.take(index) + remaining
                            accepted
                        }
                    },
                    active = ::valid,
                    onProgress = { n, _, quote -> progress(start + n, initial.total, quote) },
                    onImage = { output += it; onImage(it) },
                    beforeRequest = {
                        state = state.copy(uncertain = true)
                        save(state)
                        markedForSend = true
                    },
                    onRejected = {
                        // Only roll back this attempt's marker, never a previous interrupted send.
                        if (markedForSend) {
                            state = state.copy(uncertain = false)
                            save(state)
                        }
                    },
                    checkpoint = { received ->
                        if (start + received.size > state.done) {
                            markedForSend = false
                            state = state.copy(paths = state.paths + received.last().relativePath, uncertain = false)
                            save(state)
                            publishPages()
                        }
                    },
                )
            } finally {
                if (batch.attempted > 0) onAttempted(batch.attempted)
            }
            if (outcome.status != "succeeded") return result(outcome.status, outcome.message)
        }
        check(state.done == state.total && state.attached == work.draft.pages.size)
        return result("succeeded", "漫画已保存，共 ${work.originalPages.size + state.attached} 页")
    }
}
