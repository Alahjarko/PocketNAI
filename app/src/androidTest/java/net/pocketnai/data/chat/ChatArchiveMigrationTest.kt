package net.pocketnai.data.chat

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import net.pocketnai.data.local.ChatConversationEntity
import net.pocketnai.data.local.PocketNaiDatabase
import net.pocketnai.domain.chat.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.UUID

class ChatArchiveMigrationTest {
    @Test fun migrateInlineAndExternalWithBranchesDraftAndPin() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(context.cacheDir, "migration-" + UUID.randomUUID()).apply { mkdirs() }
        val db = Room.inMemoryDatabaseBuilder(context, PocketNaiDatabase::class.java).build()
        fun image(id: String) = ChatImage(id, id, 8, 8)
        fun attachment(id: String) = ChatAttachment(id, id, "image/png", 8, 8)
        fun entry(id: String) = ChatEntry(id, wireMessage("assistant", "历史 $id"))
        try {
            val dao = db.chatConversationDao()
            val store = ChatStore(dao, dir)
            val branch = entry("other").copy(images = listOf(image("nested")), attachments = listOf(attachment("b")))
            val entries = List(70) { entry(it.toString()) }.toMutableList().apply {
                this[0] = this[0].copy(images = listOf(image("first"), image("recent")))
                this[69] = this[69].copy(images = listOf(image("recent")), attachments = listOf(attachment("a")),
                    siblings = listOf(ChatTurnBranch(listOf(branch))))
            }
            val draft = ChatStore.Draft("draft", 1, 3, listOf(attachment("d")))
            for (id in listOf("file", "inline")) {
                val encoded = Json.encodeToString(entries.toList())
                val legacy = File(dir, "chat-conversations/$id.json")
                if (id == "file") {
                    legacy.parentFile!!.mkdirs()
                    legacy.writeText(encoded)
                }
                val row = ChatConversationEntity(id, "历史", 10, if (legacy.exists()) "@file:70:1:0" else encoded, 9L)
                dao.save(row)
                val original = checkNotNull(store.load(id))
                assertEquals(entries, original.entries)
                assertEquals(row, dao.find(id))
                store.saveDraft(original, draft)
                store.save(original)
                assertFalse(legacy.exists())
                assertTrue(dao.find(id)!!.entriesJson.startsWith("@file:v2:"))
                val cold = ChatStore(dao, dir)
                assertEquals(9L, dao.find(id)!!.pinnedAt)
                assertEquals(draft, cold.draft(id))
                assertEquals(original, cold.load(id))
                assertEquals(original, cold.observeAll().first().single())
                assertEquals(entries.takeLast(4), cold.recentEntries(id, 4))
                assertEquals(listOf("recent", "nested", "first"), cold.imageHistory().map { it.imageId })
                assertEquals(setOf("a", "b", "d"), cold.liveAttachmentIds())
                cold.save(original.copy(entries = entries.take(1)))
                assertEquals(entries.take(1), store.load(id)!!.entries)
                assertEquals(setOf("d"), store.liveAttachmentIds())
                cold.delete(id)
                assertNull(dao.find(id))
                assertTrue(store.liveAttachmentIds().isEmpty())
            }
            val missing = ChatConversationEntity("missing", "历史", 1, "@file:10:1:0")
            dao.save(missing)
            assertTrue(runCatching { store.load("missing") }.exceptionOrNull() is ChatFailure)
            assertEquals(missing, dao.find("missing"))
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }
}
