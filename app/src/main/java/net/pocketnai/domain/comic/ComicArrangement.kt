package net.pocketnai.domain.comic

import kotlinx.serialization.Serializable

// A single reversible structural edit. Keep IDs only, never a second copy of the artwork or script.
@Serializable
internal data class ComicArrangement(
    val action: String,
    val before: List<String>,
    val after: List<String>,
    val selection: String,
    val source: String? = null,
    val originals: List<String> = emptyList(),
    val emptyCover: String? = null,
) {
    fun restore(book: ComicBook, books: List<ComicBook>): ComicBook? {
        if (book.pages.map { it.id } != after || before.isEmpty()) return null
        val byId = book.pages.associateBy { it.id }
        val restored = before.map { id ->
            if (id == emptyCover) ComicPage(id = id, layout = Layout.Free) else byId[id] ?: return null
        }
        val added = after - before.toSet()
        if (added.size != originals.size) return null
        if (source != null) {
            val other = books.find { it.id == source } ?: return null
            val existing = other.pages.associateBy { it.id }
            // Never discard a page edited since the merge, or the only remaining copy.
            for ((index, id) in added.withIndex()) {
                val original = existing[originals[index]] ?: return null
                if (byId[id] != original.copy(id = id, sourceBookId = source, sourcePageId = original.id)) return null
            }
        }
        return book.copy(pages = restored, lastPage = selection, arrangement = null)
    }
}

internal fun ComicBook.insertCopies(source: ComicBook, range: IntRange, afterPage: Int): ComicBook {
    require(range.first >= 1 && range.last <= source.pages.size && !range.isEmpty())
    require(afterPage in 0..pages.size)
    val selected = source.pages.subList(range.first - 1, range.last)
    require(canInsert(source, selected))
    val added = selected.map { it.copy(id = java.util.UUID.randomUUID().toString(), sourceBookId = source.id, sourcePageId = it.id) }
    val blank = blankCover()
    val result = if (blank != null) added else pages.toMutableList().apply { addAll(afterPage, added) }
    val action = if (afterPage == pages.size && selected.size == source.pages.size) "合并" else "插页"
    return copy(pages = result, lastPage = added.first().id, arrangement = ComicArrangement(
        action, pages.map { it.id }, result.map { it.id }, lastPage, source.id, selected.map { it.id }, blank?.id))
}

internal fun ComicBook.moveRange(range: IntRange, toPage: Int): ComicBook {
    require(range.first >= 1 && range.last <= pages.size && !range.isEmpty())
    val moved = pages.subList(range.first - 1, range.last)
    require(toPage in 1..(pages.size - moved.size + 1) && toPage != range.first)
    val result = pages.toMutableList().apply {
        subList(range.first - 1, range.last).clear()
        addAll(toPage - 1, moved)
    }
    return copy(pages = result, lastPage = moved.first().id, arrangement = ComicArrangement(
        "移页", pages.map { it.id }, result.map { it.id }, lastPage))
}

// Only a pristine empty first page may be replaced when artwork arrives.
internal fun ComicBook.blankCover(): ComicPage? = pages.singleOrNull()?.takeIf {
    it == ComicPage(id = it.id, layout = Layout.Free)
}
