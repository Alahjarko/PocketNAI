package net.pocketnai.data.repo

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.runBlocking
import net.pocketnai.data.local.*
import net.pocketnai.domain.model.*
import net.pocketnai.domain.openai.OpenAiImageParams
import org.junit.Assert.*
import org.junit.Test

class GalleryFilterPagingTest {
    @Test fun modelUnionLiteralKeywordsAndLongSearchMatchTheFullScan() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, PocketNaiDatabase::class.java).build()
        try {
            val dao = db.generationDao()
            val params = GenerationParams.defaultsFor(ModelCatalog.profileOf(ImageModel.V4_5_FULL))
            val openAi = OpenAiImageParams.MODELS.take(2).toSet()
            assertEquals(2, openAi.size)
            val models = openAi.toList() + params.model.apiModelId
            val longQuery = (1..129).joinToString(" ") { "t$it!" }
            val images = (0 until 270).map { i ->
                val prompt = if (i % 5 == 0) "cloud" else "silver_hair 100% 'sky' $longQuery"
                val generation = Generation("g$i", 0, 0, GenerationStatus.SUCCEEDED, "", prompt,
                    params.copy(prompt = prompt), 1)
                dao.upsertGeneration(Mappers.toEntity(generation).copy(modelApiId = models[i % 3]))
                GeneratedImageEntity("i$i", "g$i", 1, null, "test/$i", 832, 1216, 1, "test", null, 5, null)
            }
            dao.upsertImages(images)
            val liked = images.filterIndexed { i, _ -> i % 7 != 0 }.map { it.id }
            FavoriteImageRepository(db.favoriteImageDao()).setFavorites(liked, true)
            val all = dao.galleryChunk(GalleryQueries.build(GalleryFilter.None, Int.MAX_VALUE))
                .map { Mappers.toDomain(it).copy(favorite = it.imageId in liked) }
            for (filter in listOf(
                GalleryFilter("SILVER hair 100% 'sky'", openAi),
                GalleryFilter("SILVER_hair", openAi + params.model.apiModelId, favoritesOnly = true),
                GalleryFilter(longQuery, openAi, favoritesOnly = true),
                GalleryFilter("$longQuery missing", openAi),
            )) {
                val expected = all.filter { GallerySearch.matches(it, filter) }.map { it.imageId }
                val limits = listOf(1, 119, 120, 121, 300)
                val pages = kotlinx.coroutines.withTimeout(15_000) {
                    if (GallerySearch.terms(filter.query).size > 128) {
                        // The fallback combines independent flows, so drive each target to completion.
                        limits.map { GalleryPager(dao).pages(filter, flowOf(it)).first() }
                    } else {
                        GalleryPager(dao).pages(filter, limits.asFlow()).take(limits.size).toList()
                    }
                }
                assertEquals(limits, pages.map { it.limit })
                for (page in pages) {
                    assertEquals(expected.take(page.limit), page.items.map { it.imageId })
                    assertEquals(expected.size > page.limit, page.hasMore)
                }
            }
        } finally {
            db.close()
        }
    }
}
