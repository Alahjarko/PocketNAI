package net.pocketnai.domain.comic

import kotlinx.serialization.Serializable

// Undo keeps only local metadata. A batch uses one snapshot per changed page, even for several panels.
@Serializable
internal data class ArtworkSwap(val original: ComicPage, val paths: List<String>) {
    fun matches(page: ComicPage): Boolean {
        val expected = if (original.isWholePage) original.copy(fullArt = paths.singleOrNull() ?: return false)
            else original.withPanelImages(paths)
        return page == expected
    }
}

@Serializable
internal data class ComicArrangement(
    val action: String,
    val before: List<String>,
    val after: List<String>,
    val selection: String,
    val source: String? = null,
    val originals: List<String> = emptyList(),
    val emptyCover: String? = null,
    val displaced: ComicPage? = null,
    val replacement: ComicPage? = null,
    val changeId: String? = null,
    val artwork: List<ArtworkSwap> = emptyList(),
    val emptyCoverSlots: List<PanelSlot> = emptyList(),
) {
    val changesPages get() = displaced != null || artwork.isNotEmpty()

    internal fun migrateSlots() = copy(
        displaced = displaced?.migrateSlots(),
        replacement = replacement?.migrateSlots(),
        artwork = artwork.map { it.copy(original = it.original.migrateSlots()) },
        emptyCoverSlots = if (emptyCover != null && emptyCoverSlots.isEmpty())
            ComicPage(id = emptyCover, layout = Layout.Free).migrateSlots().panelSlots else emptyCoverSlots,
    )

    fun restore(book: ComicBook, books: List<ComicBook>): ComicBook? {
        if (book.pages.map { it.id } != after || before.isEmpty()) return null
        val byId = book.pages.associateBy { it.id }
        if (artwork.isNotEmpty()) {
            if (before != after) return null
            val originals = artwork.associateBy { it.original.id }
            if (originals.size != artwork.size || artwork.any { !it.matches(byId[it.original.id] ?: return null) }) return null
            val pages = book.pages.map { originals[it.id]?.original ?: it }
            return book.copy(pages = pages, lastPage = selection, arrangement = null)
        }
        if (displaced != null) {
            if (byId[displaced.id] != replacement || displaced.id !in before) return null
            val pages = before.map { if (it == displaced.id) displaced else byId[it] ?: return null }
            return book.copy(pages = pages, lastPage = selection, arrangement = null)
        }
        val restored = before.map { id ->
            if (id == emptyCover) ComicPage(id = id, layout = Layout.Free, panelSlots = emptyCoverSlots)
            else byId[id] ?: return null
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
        action, pages.map { it.id }, result.map { it.id }, lastPage, source.id, selected.map { it.id }, blank?.id,
        emptyCoverSlots = blank?.panelSlots.orEmpty()))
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
internal fun ComicBook.blankCover(): ComicPage? = pages.singleOrNull()?.takeIf { page ->
    page.copy(panelSlots = emptyList()) == ComicPage(id = page.id, layout = Layout.Free) &&
        (page.panelSlots.isEmpty() || page.panelSlots.singleOrNull()?.let { it == PanelSlot(id = it.id) } == true)
}


internal fun ComicBook.changePage(number: Int, next: ComicPage?): ComicBook {
    require(number in 1..pages.size)
    val old = pages[number - 1]
    require(next != old && (next == null || next.id == old.id))
    require(next != null || pages.size > 1)
    val result = pages.toMutableList().apply {
        if (next == null) removeAt(number - 1) else set(number - 1, next)
    }
    val selected = if (next == null && lastPage == old.id) result[minOf(number - 1, result.lastIndex)].id else lastPage
    return copy(pages = result, lastPage = selected, arrangement = ComicArrangement(
        if (next == null) "删页" else "换页", pages.map { it.id }, result.map { it.id }, lastPage,
        displaced = old, replacement = next, changeId = java.util.UUID.randomUUID().toString()))
}

internal fun ComicBook.replaceArtwork(changed: Map<Int, ComicPage>): ComicBook {
    require(changed.isNotEmpty())
    val result = pages.toMutableList()
    val artwork = changed.map { (number, next) ->
        val old = pages[number - 1]
        val swap = ArtworkSwap(old, if (next.isWholePage) listOf(requireNotNull(next.fullArt)) else next.pictures)
        require(next != old && swap.matches(next))
        result[number - 1] = next
        swap
    }
    val ids = pages.map { it.id }
    return copy(pages = result, arrangement = ComicArrangement(
        "批量换图", ids, ids, lastPage, artwork = artwork, changeId = java.util.UUID.randomUUID().toString()))
}
