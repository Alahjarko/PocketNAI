package net.pocketnai.data.repo

import android.os.Bundle
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.runBlocking
import net.pocketnai.data.chat.ChatStore
import net.pocketnai.data.local.*
import net.pocketnai.domain.chat.*
import net.pocketnai.domain.model.*
import org.junit.Test
import java.io.File
import java.util.UUID

class RuntimeBenchmarkTest {
    @Test fun offlineWorkloads() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val dir = File(context.cacheDir, "bench-" + UUID.randomUUID()).apply { mkdirs() }
        val db = Room.inMemoryDatabaseBuilder(context, PocketNaiDatabase::class.java).build()
        suspend fun measure(name: String, action: suspend (Int) -> Unit) {
            action(0)
            val times = (1..5).map {
                val start = System.nanoTime()
                action(it)
                (System.nanoTime() - start) / 1000
            }
            instrumentation.sendStatus(2, Bundle().apply { putString("runtime_us", name + "=" + times.joinToString(",")) })
        }
        try {
            val dao = db.generationDao()
            val params = GenerationParams.defaultsFor(ModelCatalog.profileOf(ImageModel.V4_5_FULL))
            val images = (0 until 1200).map { i ->
                GeneratedImageEntity("i$i", "g${i / 4}", 1 + i % 4, null, "bench/$i", 832, 1216, 1, "test", null, i / 8L, null)
            }
            for (i in 0 until 300) {
                val prompt = "sky $i, " + "flower, ".repeat(32)
                dao.upsertGeneration(Mappers.toEntity(Generation("g$i", i.toLong(), i.toLong(),
                    GenerationStatus.SUCCEEDED, "", prompt, params.copy(prompt = prompt, sampleCount = 4), 1)))
            }
            dao.upsertImages(images)
            val filter = GalleryFilter.None
            val order = dao.galleryIds(GalleryQueries.build(filter, Int.MAX_VALUE, true))
            measure("gallery10") {
                val pages = GalleryPager(dao).pages(filter, (1..10).asFlow().map { it * 120 }).take(10).toList()
                pages.forEachIndexed { i, page ->
                    check(page.items.map { it.imageId } == order.take((i + 1) * 120))
                    check(page.hasMore == (i < 9))
                }
            }
            val irregular = listOf(3, 5, 121, 239, 500, 120, Int.MAX_VALUE, 120)
            GalleryPager(dao).pages(filter, irregular.asFlow()).take(irregular.size).toList().forEachIndexed { i, page ->
                check(page.items.map { it.imageId } == order.take(irregular[i]))
            }
            // A deeper change must reset the cursor even when the first 120 rows are identical.
            kotlinx.coroutines.withTimeout(10_000) {
                var changed = false
                GalleryPager(dao).pages(filter, flowOf(1200)).first { page ->
                    if (!changed) {
                        changed = true
                        dao.setDeleted(setOf("g0"), true, 99)
                        false
                    } else page.items.size == 1196 && page.items.none { it.generationId == "g0" }
                }
                dao.setDeleted(setOf("g0"), false, 100)
            }
            val favorites = FavoriteImageRepository(db.favoriteImageDao())
            val targets = order.take(200)
            measure("favorite200") { round ->
                val add = round % 2 == 0
                favorites.setFavorites(targets, add)
                check(db.favoriteImageDao().count() == if (add) 200 else 0)
            }
            favorites.setFavorites(order, true)
            favorites.setFavorites(order, true)
            check(db.favoriteImageDao().count() == order.size)
            val selected = dao.galleryTargets(GalleryQueries.build(
                filter.copy(favoritesOnly = true, query = "sky"), 3, selected = listOf("i0", "i1", "missing")))
            check(selected.size == 2 && selected.all { it.generationId == "g0" })
            dao.setDeleted(setOf("g0"), true, 100)
            check(dao.galleryIds(GalleryQueries.build(filter, Int.MAX_VALUE, true)).size == order.size - 4)
            dao.setDeleted(setOf("g0"), false, 101)
            check(dao.galleryIds(GalleryQueries.build(filter, Int.MAX_VALUE, true)) == order)
            favorites.setFavorites(order, false)
            check(db.favoriteImageDao().count() == 0)
            val safety = ImageSafetyIndex()
            measure("safety1200") { round ->
                dao.updateExportedUri("i0", "fixture:$round")
                val rows = dao.observeImageSafetyRows().first()
                val flags = safety.classify(rows).map { it.second }
                check(flags.size == 1200 && flags.none { it })
            }
            val store = ChatStore(db.chatConversationDao(), dir)
            fun entry(i: Int) = ChatEntry("e$i", wireMessage("user", "message $i " + "drawing ".repeat(64)))
            val base = (0 until 1000).map(::entry)
            var chat = ChatConversation("fixture", updatedAt = 1, entries = base)
            store.save(chat)
            measure("chatAppend1000") { round ->
                chat = chat.copy(updatedAt = round + 2L, entries = chat.entries + entry(1000 + round))
                store.save(chat)
            }
            check(ChatStore(db.chatConversationDao(), dir).load(chat.id) == chat)
            measure("history1000") { check(store.imageHistory().isEmpty()) }
        } finally {
            db.close()
            dir.deleteRecursively()
        }
        Unit
    }
}
