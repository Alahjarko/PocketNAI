package net.pocketnai.data.chat

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import net.pocketnai.domain.chat.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class ConversationArchiveTest {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private fun entry(i: Int) = ChatEntry("e$i", wireMessage("user", "草稿 $i"))

    @Test fun appendEditRollbackTruncateAndPartialRead() = runTest {
        val dir = Files.createTempDirectory("chat-test").toFile()
        try {
            val archive = ConversationArchive(dir, json)
            val chat = "c"
            var marker = ""
            val initial = List(130, ::entry)
            archive.save(chat, null, initial) { marker = it }
            val before = archive.index(chat, marker)
            assertEquals(listOf(64, 64, 2), before.map { it.count })
            val appended = initial + entry(130)
            archive.save(chat, marker, appended) { marker = it }
            val after = archive.index(chat, marker)
            assertEquals(before.take(2), after.take(2))
            assertNotEquals(before.last(), after.last())
            val edited = appended.toMutableList().apply { this[66] = entry(999) }
            val failed = runCatching { archive.save(chat, marker, edited) { error("publish failed") } }
            assertEquals("publish failed", failed.exceptionOrNull()?.message)
            assertEquals(appended, ConversationArchive(dir, json).load(chat, marker))
            archive.save(chat, marker, edited) { marker = it }
            val changed = archive.index(chat, marker)
            assertEquals(after[0], changed[0])
            assertNotEquals(after[1], changed[1])
            assertEquals(after[2], changed[2])
            assertEquals(edited, ConversationArchive(dir, json).load(chat, marker))
            archive.save(chat, marker, edited.take(90)) { marker = it }
            assertEquals(3, dir.walk().count { it.isFile })
            val first = dir.walk().first { it.name == before.first().digest }
            first.writeBytes(ByteArray(first.length().toInt()))
            val cold = ConversationArchive(dir, json)
            assertEquals(edited.subList(85, 90), cold.load(chat, marker, 5))
            assertTrue(runCatching { cold.load(chat, marker) }.exceptionOrNull() is ChatFailure)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun draftOnlyUpdatesPreserveServerAnchorAndEmptyContext() {
        val config = LlmConfig()
        val empty = KnownModelCatalog.historyEstimate(config, emptyList(), 100)
        assertEquals(0, empty.withDraft(" ", emptyList()).usedTokens)
        val att = ChatAttachment("a", "a", "image/png", 8, 8)
        assertEquals(620 + 42 + 768, empty.withDraft("", listOf(att)).usedTokens)
        val anchor = entry(1).copy(usage = ChatUsageSnapshot(900, 100, 40))
        val history = KnownModelCatalog.historyEstimate(config, listOf(entry(0), anchor), 100)
        val clean = history.withDraft("", emptyList())
        assertTrue(clean.fromServerUsage)
        assertEquals(960, clean.usedTokens)
        assertEquals(960 - 662, clean.historyTokens)
        val draft = history.withDraft("新的构图", listOf(att))
        assertEquals(960 + draft.draftTokens, draft.usedTokens)
        assertTrue(draft.draftTokens > 768)
        assertEquals(clean, history.withDraft("", emptyList()))
    }
}
