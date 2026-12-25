package net.pocketnai.data.comic

import androidx.core.util.AtomicFile
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import net.pocketnai.domain.chat.ChatFailure
import net.pocketnai.domain.chat.ComicCheckpoint
import net.pocketnai.domain.comic.ComicBook
import net.pocketnai.domain.comic.ComicPage
import net.pocketnai.domain.comic.Letter
import net.pocketnai.domain.comic.PageMode
import net.pocketnai.domain.comic.insertCopies
import net.pocketnai.domain.comic.moveRange

internal data class EditHistoryState(val canUndo: Boolean = false, val canRedo: Boolean = false)

internal class ComicStore(directory: File, private val scope: CoroutineScope) {
    private val writer = Mutex()
    private var persisted: List<ComicBook>? = null
    private val file = AtomicFile(File(directory, "comic-books.json"))
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    private val state = MutableStateFlow<List<ComicBook>?>(null)
    val books = state.asStateFlow()
    val error = MutableStateFlow<String?>(null)
    val rendering = MutableStateFlow<String?>(null)

    private class History {
        val undo = ArrayDeque<ComicBook>()
        val redo = ArrayDeque<ComicBook>()
    }

    private val histories = mutableMapOf<String, History>()
    private val history = MutableStateFlow<Map<String, EditHistoryState>>(emptyMap())
    val historyState: StateFlow<Map<String, EditHistoryState>> = history.asStateFlow()

    init {
        scope.launch(Dispatchers.IO) {
            val decoded = try {
                if (file.baseFile.exists() || File(file.baseFile.path + ".bak").exists())
                    json.decodeFromString<List<ComicBook>>(file.readFully().decodeToString()) else emptyList()
            } catch (_: Exception) {
                error.value = "漫画草稿读取失败"
                return@launch
            }
            val initial = decoded.map { it.migrateIfNeeded() }
            if (initial != decoded) {
                try { write(initial) } catch (_: Exception) { error.value = "漫画草稿保存失败" }
            }
            state.value = initial
            state.filterNotNull().dropWhile { it === initial }.collect {
                try { flush() } catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { error.value = "漫画草稿保存失败" }
            }
        }
    }

    // Always take the latest snapshot inside the writer lock. An older queued edit
    // must not overwrite an already acknowledged batch after a process restart.
    private suspend fun flush() = withContext(Dispatchers.IO) {
        writer.withLock { write(checkNotNull(state.value)) }
    }

    // Startup writes before publishing books. Subsequent writes hold the writer mutex.
    private fun write(snapshot: List<ComicBook>) {
        if (snapshot === persisted) return
        val bytes = json.encodeToString(snapshot).encodeToByteArray()
        val stream = file.startWrite()
        try { stream.write(bytes); file.finishWrite(stream) }
        catch (e: Exception) { file.failWrite(stream); throw e }
        persisted = snapshot
    }

    fun validate(queue: ComicCheckpoint) {
        queue.merge(state.value?.find { it.id == queue.work.bookId })
    }

    suspend fun append(queue: ComicCheckpoint) {
        synchronized(this) {
            val books = state.value ?: throw ChatFailure("漫画草稿暂不可用")
            val current = books.find { it.id == queue.work.bookId }
            val next = queue.merge(current)
            if (next != null && next !== current) saveExternal(next.migrateIfNeeded())
        }
        try { flush() } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { throw ChatFailure("漫画保存失败，已停止续画") }
    }

    /** Compare the page order, retaining any concurrent local edits to existing pages. */
    suspend fun addPages(draft: ComicBook, expected: List<String>, starter: ComicPage?, active: () -> Boolean) {
        require(draft.pages.isNotEmpty())
        withContext(Dispatchers.Main.immediate) {
            synchronized(this@ComicStore) {
                val books = state.value ?: throw ChatFailure("漫画草稿暂不可用")
                val current = books.find { it.id == draft.id }
                if (!active()) throw ChatFailure("本次漫画授权已结束")
                if ((current == null) != expected.isEmpty() || current?.pages.orEmpty().map { it.id } != expected)
                    throw ChatFailure("漫画已删除或页序已变化，请重新检查")
                if (current?.pages?.any { it.id == rendering.value } == true)
                    throw ChatFailure("漫画正在绘制，请稍后再试")
                if (starter != null && current?.pages?.singleOrNull() != starter)
                    throw ChatFailure("空白首页已修改，请重新检查")
                val updated = when {
                    current == null -> draft
                    starter != null -> current.copy(pages = draft.pages, lastPage = draft.pages.first().id)
                    else -> current.copy(pages = current.pages + draft.pages)
                }
                saveExternal(updated)
            }
        }
        flush()
    }

    // Shelf changes and their histories share one monitor. No file IO or requests run under it.
    @Synchronized
    fun save(book: ComicBook, recordHistory: Boolean = true) {
        val books = state.value ?: return
        val previous = books.find { it.id == book.id }
        if (recordHistory && previous != null && previous.copy(lastPage = book.lastPage) != book) record(previous)
        state.value = listOf(book) + books.filterNot { it.id == book.id }
    }

    private fun ArrayDeque<ComicBook>.pushBook(book: ComicBook) {
        if (size == 30) removeFirst()
        addLast(book)
    }

    private fun record(book: ComicBook) {
        val steps = histories.getOrPut(book.id) { History() }
        steps.undo.pushBook(book)
        steps.redo.clear()
        publishHistory(book.id, steps)
    }

    private fun publishHistory(id: String, steps: History) {
        history.value = history.value + (id to EditHistoryState(steps.undo.isNotEmpty(), steps.redo.isNotEmpty()))
    }

    // An older snapshot must never remove untracked queue additions or bypass a merge's source checks.
    private fun saveExternal(book: ComicBook) {
        clearHistory(book.id)
        save(book, recordHistory = false)
    }

    private fun clearHistory(id: String) {
        if (histories.remove(id) != null) history.value = history.value - id
    }

    // An assembled comic may outlive the chat that originally owned the attachment.
    @Synchronized
    internal fun usesArtwork(path: String): Boolean {
        fun ComicPage.uses() = fullArt == path || path in pictures || panelSlots.any { it.imagePath == path }
        fun ComicBook.uses() = pages.any { it.uses() } || arrangement?.let { change ->
            change.displaced?.uses() == true || change.replacement?.uses() == true ||
                change.artwork.any { it.original.uses() || path in it.paths }
        } == true
        val shelf = state.value ?: return true
        return shelf.any { it.uses() } || histories.values.any { steps ->
            steps.undo.any { it.uses() } || steps.redo.any { it.uses() }
        }
    }

    @Synchronized
    internal fun previousEdit(bookId: String): ComicBook? = histories[bookId]?.undo?.lastOrNull()

    internal suspend fun undoChecked(snapshot: List<ComicBook>, previous: ComicBook, active: () -> Boolean): ComicBook {
        val restored = synchronized(this) {
            if (!active() || state.value !== snapshot || previousEdit(previous.id) !== previous || !undoEdit(previous.id))
                throw ChatFailure("漫画已变化，请重新检查")
            checkNotNull(state.value).single { it.id == previous.id }
        }
        flush()
        return restored
    }

    fun undoEdit(bookId: String): Boolean = restoreEdit(bookId, undo = true)
    fun redoEdit(bookId: String): Boolean = restoreEdit(bookId, undo = false)

    @Synchronized
    private fun restoreEdit(bookId: String, undo: Boolean): Boolean {
        val books = state.value ?: return false
        val current = books.find { it.id == bookId } ?: return false
        val steps = histories[bookId] ?: return false
        val from = if (undo) steps.undo else steps.redo
        val to = if (undo) steps.redo else steps.undo
        val snapshot = from.lastOrNull() ?: return false
        val busy = rendering.value
        if (busy != null && (current.pages.any { it.id == busy } || snapshot.pages.any { it.id == busy })) return false
        val selected = when {
            snapshot.pages.any { it.id == current.lastPage } -> current.lastPage
            snapshot.lastPage.isEmpty() || snapshot.pages.any { it.id == snapshot.lastPage } -> snapshot.lastPage
            else -> snapshot.pages.firstOrNull()?.id.orEmpty()
        }
        from.removeLast()
        to.pushBook(current)
        publishHistory(bookId, steps)
        state.value = books.map { if (it.id == bookId) snapshot.copy(lastPage = selected) else it }
        return true
    }

    // A gesture and the next thumbnail tap can both arrive before the editor recomposes.
    @Synchronized
    private fun updateBook(bookId: String, change: (ComicBook) -> ComicBook) {
        val book = state.value?.firstOrNull { it.id == bookId } ?: return
        val updated = change(book)
        if (updated != book) save(updated)
    }

    fun selectPage(bookId: String, pageId: String) = updateBook(bookId) { book ->
        if (book.pages.any { it.id == pageId }) book.copy(lastPage = pageId) else book
    }

    fun moveLetter(bookId: String, pageId: String, moved: Letter) = updateBook(bookId) { book ->
        val page = book.pages.firstOrNull { it.id == pageId } ?: return@updateBook book
        if (rendering.value == pageId) return@updateBook book
        val letter = page.overlays.firstOrNull { it.id == moved.id } ?: return@updateBook book
        book.edit(page.withLetter(letter.copy(x = moved.x, y = moved.y)))
    }

    fun reorder(book: ComicBook, from: Int, to: Int): Boolean {
        val snapshot = state.value ?: return false
        if (from !in book.pages.indices || to !in book.pages.indices || from == to) return false
        val updated = book.moveRange((from + 1)..(from + 1), to + 1)
        return commitArrangement(snapshot, book, updated, null)
    }

    @Synchronized
    fun transfer(source: ComicBook, index: Int, target: ComicBook, move: Boolean): Boolean {
        val snapshot = state.value ?: return false
        val page = source.pages.getOrNull(index) ?: return false
        if (source !in snapshot || target !in snapshot || !target.canInsert(source, listOf(page))) return false
        val added = target.insertCopies(source, (index + 1)..(index + 1), target.pages.size)
        if (!move) return commitArrangement(snapshot, target, added, source)
        if (source.pages.size <= 1 || (source.pages + target.pages).any { it.id == rendering.value }) return false
        val remaining = source.pages - page
        val reduced = source.copy(pages = remaining, lastPage = remaining[index.coerceAtMost(remaining.lastIndex)].id, arrangement = null)
        // Both books change in one shelf snapshot. A move cannot be undone as a copy.
        val moved = added.copy(pages = added.pages.dropLast(1) + page, lastPage = page.id, arrangement = null)
        clearHistory(source.id)
        clearHistory(target.id)
        state.value = listOf(moved, reduced) + snapshot.filterNot { it.id == target.id || it.id == source.id }
        return true
    }

    fun mergeBooks(target: ComicBook, source: ComicBook): Boolean {
        val snapshot = state.value ?: return false
        if (source !in snapshot || !target.canAppend(source)) return false
        return commitArrangement(snapshot, target, target.appendCopy(source), source)
    }

    @Synchronized
    private fun commitArrangement(
        snapshot: List<ComicBook>, target: ComicBook, updated: ComicBook, source: ComicBook?,
    ): Boolean {
        val busy = rendering.value
        if (snapshot != state.value || target !in snapshot || updated.id != target.id ||
            target.pages.any { it.id == busy } || source?.pages?.any { it.id == busy } == true) return false
        if (source == null) save(updated) else saveExternal(updated)
        return true
    }

    fun undoArrangement(target: ComicBook): Boolean {
        val snapshot = state.value ?: return false
        val restored = target.arrangement?.restore(target, snapshot) ?: return false
        return commitArrangement(snapshot, target, restored, null)
    }

    suspend fun arrange(snapshot: List<ComicBook>, target: ComicBook, updated: ComicBook, source: ComicBook?) {
        if (!commitArrangement(snapshot, target, updated, source))
            throw ChatFailure("漫画正在绘制或已变更，请重新查看作品")
        try { flush() } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { throw ChatFailure("漫画保存失败，请检查存储空间") }
    }

    @Synchronized
    fun replacePage(bookId: String, index: Int, before: ComicPage, after: ComicPage): Boolean {
        val current = state.value ?: return false
        val book = current.find { it.id == bookId } ?: return false
        if (before.id != after.id || book.pages.getOrNull(index) != before || rendering.value == before.id) return false
        if (before != after) {
            record(book)
            state.value = current.map { if (it.id == bookId) book.edit(after) else it }
        }
        return true
    }

    @Synchronized
    fun delete(id: String) {
        clearHistory(id)
        state.value = state.value?.filterNot { it.id == id }
    }

    fun render(book: ComicBook, page: ComicPage, baked: Boolean, request: suspend () -> String) {
        renderSteps(book, page, 1) { current, _ -> current.withWholeImage(request(), baked) }
    }

    fun renderPanel(book: ComicBook, page: ComicPage, panelIndex: Int, request: suspend () -> String) =
        renderPanels(book, page, listOf(panelIndex)) { request() }

    fun renderPanels(
        book: ComicBook, page: ComicPage, panelIndices: List<Int>, requestForPanel: suspend (Int) -> String,
    ) {
        val indices = panelIndices.toList()
        if (indices.isEmpty()) return
        require(indices.distinct().size == indices.size && indices.all { it in page.layout.panels.indices }) { "格位无效或重复" }
        renderSteps(book, page, indices.size) { current, step ->
            val index = indices[step]
            current.withPanelImage(index, requestForPanel(index)).copy(pageMode = PageMode.MULTI_PANEL)
        }
    }

    // Validate before each request and again at commit. Only our own preceding step can advance the page.
    private fun renderSteps(
        book: ComicBook, page: ComicPage, count: Int, step: suspend (ComicPage, Int) -> ComicPage,
    ) {
        synchronized(this) {
            if (!rendering.compareAndSet(null, page.id)) return
        }
        scope.launch(Dispatchers.Main.immediate) {
            try {
                var expected = page
                fun currentBook() = state.value?.find { it.id == book.id && it.style == book.style && expected in it.pages }
                repeat(count) { index ->
                    check(currentBook() != null) { "页面已修改，已停止生成" }
                    val updated = step(expected, index)
                    synchronized(this@ComicStore) {
                        val latest = checkNotNull(currentBook()) { "页面已修改，生成结果保留在画廊" }
                        save(latest.edit(updated))
                    }
                    flush()
                    expected = updated
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error.value = e.message ?: "生成失败"
            }
        }.invokeOnCompletion {
            // Also release a reservation if the scope was cancelled before the coroutine started.
            rendering.compareAndSet(page.id, null)
        }
    }
}
