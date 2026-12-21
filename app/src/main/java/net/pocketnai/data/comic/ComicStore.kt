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

    fun save(book: ComicBook) {
        state.update { books -> books?.let { listOf(book) + it.filterNot { old -> old.id == book.id } } }
    }

    fun mergeBooks(target: ComicBook, source: ComicBook): Boolean {
        val snapshot = state.value ?: return false
        if (target !in snapshot || source !in snapshot || !target.canAppend(source) ||
            target.pages.any { it.id == rendering.value } || source.pages.any { it.id == rendering.value }) return false
        val merged = target.appendCopy(source)
        return state.compareAndSet(snapshot, listOf(merged) + snapshot.filterNot { it.id == target.id })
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
