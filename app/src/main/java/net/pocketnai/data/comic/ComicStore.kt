package net.pocketnai.data.comic

import android.util.AtomicFile
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import net.pocketnai.domain.chat.ComicCheckpoint
import net.pocketnai.domain.chat.ChatFailure
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import net.pocketnai.domain.comic.ComicBook
import net.pocketnai.domain.comic.ComicPage
import net.pocketnai.domain.comic.Letter
import net.pocketnai.domain.comic.insertCopies
import net.pocketnai.domain.comic.moveRange

internal class ComicStore(directory: File, private val scope: CoroutineScope) {
    private val writer = Mutex()
    private val file = AtomicFile(File(directory, "comic-books.json"))
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    private val state = MutableStateFlow<List<ComicBook>?>(null)
    val books = state.asStateFlow()
    val error = MutableStateFlow<String?>(null)
    val rendering = MutableStateFlow<String?>(null)

    init {
        scope.launch(Dispatchers.IO) {
            val initial = try {
                if (file.baseFile.exists() || File(file.baseFile.path + ".bak").exists())
                    json.decodeFromString<List<ComicBook>>(file.readFully().decodeToString()) else emptyList()
            } catch (_: Exception) {
                error.value = "漫画草稿读取失败"
                return@launch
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
        writer.withLock {
            val bytes = json.encodeToString(checkNotNull(state.value)).encodeToByteArray()
            val stream = file.startWrite()
            try { stream.write(bytes); file.finishWrite(stream) }
            catch (e: Exception) { file.failWrite(stream); throw e }
        }
    }

    fun validate(queue: ComicCheckpoint) {
        queue.merge(state.value?.find { it.id == queue.work.bookId })
    }

    suspend fun append(queue: ComicCheckpoint) {
        state.update { list ->
            val books = list ?: throw ChatFailure("漫画草稿暂不可用")
            val current = books.find { it.id == queue.work.bookId }
            val next = queue.merge(current)
            if (next == null || next === current) books else listOf(next) + books.filterNot { it.id == next.id }
        }
        try { flush() } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { throw ChatFailure("漫画保存失败，已停止续画") }
    }

    /** Compare the page order, retaining any concurrent local edits to existing pages. */
    suspend fun addPages(draft: ComicBook, expected: List<String>, starter: ComicPage?, active: () -> Boolean) {
        require(draft.pages.isNotEmpty())
        withContext(Dispatchers.Main.immediate) {
            state.update { list ->
                val books = list ?: throw ChatFailure("漫画草稿暂不可用")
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
                listOf(updated) + books.filterNot { it.id == draft.id }
            }
        }
        flush()
    }

    fun save(book: ComicBook) {
        state.update { books -> books?.let { listOf(book) + it.filterNot { old -> old.id == book.id } } }
    }

    // A gesture and the next thumbnail tap can both arrive before the editor recomposes.
    private fun updateBook(bookId: String, change: (ComicBook) -> ComicBook) {
        state.update { books ->
            val book = books?.firstOrNull { it.id == bookId } ?: return@update books
            val updated = change(book)
            if (updated == book) books else listOf(updated) + books.filterNot { it.id == bookId }
        }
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
        return state.compareAndSet(snapshot, listOf(moved, reduced) + snapshot.filterNot { it.id == target.id || it.id == source.id })
    }

    fun mergeBooks(target: ComicBook, source: ComicBook): Boolean {
        val snapshot = state.value ?: return false
        if (source !in snapshot || !target.canAppend(source)) return false
        return commitArrangement(snapshot, target, target.appendCopy(source), source)
    }

    private fun commitArrangement(
        snapshot: List<ComicBook>, target: ComicBook, updated: ComicBook, source: ComicBook?,
    ): Boolean {
        val busy = rendering.value
        if (target !in snapshot || updated.id != target.id ||
            target.pages.any { it.id == busy } || source?.pages?.any { it.id == busy } == true) return false
        return state.compareAndSet(snapshot, listOf(updated) + snapshot.filterNot { it.id == target.id })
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

    fun replacePage(bookId: String, index: Int, before: ComicPage, after: ComicPage): Boolean {
        val current = state.value ?: return false
        val book = current.find { it.id == bookId } ?: return false
        if (before.id != after.id || book.pages.getOrNull(index) != before || rendering.value == before.id) return false
        return state.compareAndSet(current, current.map { if (it.id == bookId) book.edit(after) else it })
    }

    fun delete(id: String) {
        state.update { books -> books?.filterNot { it.id == id } }
    }

    // A late result must never replace a newer edit or recreate a discarded page.
    fun render(book: ComicBook, page: ComicPage, baked: Boolean, request: suspend () -> String) {
        if (!rendering.compareAndSet(null, page.id)) return
        scope.launch(Dispatchers.Main.immediate) {
            try {
                val path = request()
                val latest = books.value?.find { it.id == book.id }
                if (latest != null && latest.style == book.style && page in latest.pages) {
                    save(latest.edit(page.copy(fullArt = path, bakedLetters = baked)))
                } else error.value = "页面已修改，生成结果保留在画廊"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error.value = e.message ?: "生成失败"
            } finally {
                rendering.value = null
            }
        }
    }
}
