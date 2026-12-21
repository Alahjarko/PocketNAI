package net.pocketnai.data.comic

import android.util.AtomicFile
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import net.pocketnai.domain.comic.ComicBook
import net.pocketnai.domain.comic.ComicPage

internal class ComicStore(directory: File, private val scope: CoroutineScope) {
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
            state.filterNotNull().dropWhile { it === initial }.collect { books ->
                try {
                    val bytes = json.encodeToString(books).encodeToByteArray()
                    val stream = file.startWrite()
                    try {
                        stream.write(bytes)
                        file.finishWrite(stream)
                    } catch (e: Exception) {
                        file.failWrite(stream)
                        throw e
                    }
                } catch (_: Exception) {
                    error.value = "漫画草稿保存失败"
                }
            }
        }
    }

    fun save(book: ComicBook) {
        state.update { books -> books?.let { listOf(book) + it.filterNot { old -> old.id == book.id } } }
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
