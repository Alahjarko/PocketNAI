package net.pocketnai.data.repo

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.*
import net.pocketnai.data.local.GalleryQueries
import net.pocketnai.data.local.GenerationDao
import net.pocketnai.data.local.Mappers
import net.pocketnai.domain.model.GalleryFilter
import net.pocketnai.domain.model.GallerySearch
import net.pocketnai.domain.model.GalleryItem

internal class GalleryPager(private val dao: GenerationDao) {
    @OptIn(ExperimentalCoroutinesApi::class)
    fun pages(filter: GalleryFilter, limits: Flow<Int>): Flow<GenerationRepository.GalleryPage> {
        // Keep the original exact matcher for queries beyond SQLite's binding budget.
        if (GallerySearch.terms(filter.query).distinct().size > 128) {
            return dao.observeGalleryWindow(GalleryQueries.build(filter.copy(query = ""), Int.MAX_VALUE))
                .combine(limits) { rows, limit ->
                    val data = rows.asSequence().map(Mappers::toDomain)
                        .filter { GallerySearch.matches(it.copy(favorite = filter.favoritesOnly), filter) }
                        .take(extra(limit)).toList()
                    GenerationRepository.GalleryPage(filter, limit, data.take(limit), data.size > limit)
                }.flowOn(Dispatchers.Default)
        }
        // Room re-emits even when only a deeper row changes. Restart the cursor on every invalidation.
        return dao.observeGalleryWindow(GalleryQueries.build(filter, FIRST + 1)).flatMapLatest { head ->
            flow {
                var items = head.take(FIRST).map(Mappers::toDomain)
                var more = head.size > FIRST
                limits.distinctUntilChanged().collect { limit ->
                    if (limit > items.size && more) {
                        val need = limit - items.size
                        val chunk = dao.galleryChunk(GalleryQueries.build(filter, extra(need), after = items.lastOrNull()))
                        items = items + chunk.take(need).map(Mappers::toDomain)
                        more = chunk.size > need
                    }
                    // Release a previous select-all window when the user returns to browsing.
                    if (limit < items.size) {
                        items = items.take(limit)
                        more = true
                    }
                    emit(GenerationRepository.GalleryPage(filter, limit, items, more))
                }
            }
        }.flowOn(Dispatchers.Default)
    }

    private fun extra(n: Int) = if (n == Int.MAX_VALUE) n else n + 1
    private companion object { const val FIRST = 120 }
}
