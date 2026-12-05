package net.pocketnai.data.chat

import android.util.AtomicFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import net.pocketnai.data.local.ChatConversationDao
import net.pocketnai.data.local.ChatConversationEntity
import net.pocketnai.data.local.ChatDraftEntity
import net.pocketnai.domain.chat.ChatAttachment
import net.pocketnai.domain.chat.ChatConversation
import net.pocketnai.domain.chat.ChatEntry
import net.pocketnai.domain.chat.ChatFailure
import net.pocketnai.domain.chat.allNestedEntries
import java.io.File
import java.security.MessageDigest

/**
 * 会话摘要与排序仍保存在 Room（零 schema 变更），完整消息体优先落盘到私有目录独立 JSON 文件，
 * 绕开 Android SQLite CursorWindow 单行 2 MB 限制；旧库内嵌 `entriesJson` 自动无缝读取并在下次保存时迁出。
 */
class ChatStore(
    private val dao: ChatConversationDao,
    private val filesDir: File? = null,
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    fun observeSummaries() = dao.observeSummaries()
    suspend fun rename(id: String, title: String) = dao.rename(id, title.trim().take(120).ifBlank { "新对话" })
    suspend fun pin(id: String, pinned: Boolean) = dao.pin(id, if (pinned) System.currentTimeMillis() else null)

    data class Draft(
        val text: String = "",
        val start: Int = 0,
        val end: Int = 0,
        val attachments: List<ChatAttachment> = emptyList(),
    )

    suspend fun draft(id: String): Draft = withContext(Dispatchers.IO) {
        dao.draft(id)?.let {
            Draft(
                it.text,
                it.selectionStart.coerceIn(0, it.text.length),
                it.selectionEnd.coerceIn(0, it.text.length),
                json.decodeFromString<List<ChatAttachment>>(it.attachmentsJson),
            )
        } ?: Draft()
    }

    suspend fun saveDraft(chat: ChatConversation, draft: Draft) = withContext(Dispatchers.IO) {
        val row = if (draft.text.isEmpty() && draft.attachments.isEmpty()) null else
            ChatDraftEntity(chat.id, draft.text, draft.start, draft.end, json.encodeToString(draft.attachments))
        dao.putDraft(ChatConversationEntity(chat.id, chat.title, chat.updatedAt, "[]"), row)
    }

    suspend fun clearDraft(id: String) = dao.deleteDraft(id)

    suspend fun draftAttachments(): List<ChatAttachment> = withContext(Dispatchers.IO) {
        dao.allDrafts().flatMap { json.decodeFromString<List<ChatAttachment>>(it.attachmentsJson) }
    }

    suspend fun imageHistory() = withContext(Dispatchers.IO) {
        observeAll().first().flatMap { chat ->
            chat.entries.asReversed().flatMap { entry -> entry.allNestedEntries().toList().flatMap { it.images } }
        }.distinctBy { it.imageId }
    }

    suspend fun liveAttachmentIds() = withContext(Dispatchers.IO) {
        (observeAll().first().asSequence().flatMap { it.entries.asSequence() }.flatMap { it.allNestedEntries() }.flatMap { it.attachments }.toList() +
            draftAttachments()).map { it.id }.toSet()
    }

    fun observeAll() = flow {
        // 缓存归每个订阅所有，避免新 token/新消息让全部历史重新解析。
        val cache = mutableMapOf<String, Pair<ChatConversationEntity, ChatConversation>>()
        dao.observeAll().collect { rows ->
            cache.keys.retainAll(rows.map { it.id }.toSet())
            emit(rows.map { row ->
                cache[row.id]?.takeIf { it.first == row }?.second ?: ChatConversation(
                    row.id,
                    row.title,
                    row.updatedAt,
                    decodeEntries(row),
                ).also { cache[row.id] = row to it }
            })
        }
    }.flowOn(Dispatchers.IO)

    suspend fun load(id: String): ChatConversation? = withContext(Dispatchers.IO) {
        dao.find(id)?.let {
            ChatConversation(it.id, it.title, it.updatedAt, decodeEntries(it))
        }
    }

    suspend fun save(chat: ChatConversation) = withContext(Dispatchers.IO) {
        val encoded = json.encodeToString(chat.entries)
        val bytes = encoded.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_CONVERSATION_BYTES) {
            throw ChatFailure("单条对话记录已超过 64 MiB，请创建分支或新建对话；已保存的历史保留")
        }
        val target = entryFile(chat.id)
        if (target != null) {
            target.parentFile?.mkdirs()
            val atomic = AtomicFile(target)
            val out = atomic.startWrite()
            try {
                out.write(bytes)
                atomic.finishWrite(out)
            } catch (e: Exception) {
                atomic.failWrite(out)
                throw e
            }
            val marker = if (chat.entries.isEmpty()) "[]" else "$EXTERNAL_PREFIX${chat.entries.size}:${bytes.size}:${encoded.hashCode()}"
            dao.save(ChatConversationEntity(chat.id, chat.title, chat.updatedAt, marker, dao.pinnedAt(chat.id)))
        } else {
            if (bytes.size > LEGACY_DB_LIMIT_BYTES) throw ChatFailure("对话记录过长，请新建对话；已保存的历史保留")
            dao.save(ChatConversationEntity(chat.id, chat.title, chat.updatedAt, encoded, dao.pinnedAt(chat.id)))
        }
    }

    suspend fun delete(id: String) = withContext(Dispatchers.IO) {
        dao.deleteWithDraft(id)
        entryFile(id)?.let { AtomicFile(it).delete() }
    }

    private fun decodeEntries(row: ChatConversationEntity): List<ChatEntry> {
        val target = entryFile(row.id)
        if (target != null && target.isFile) {
            val raw = runCatching { AtomicFile(target).readFully().toString(Charsets.UTF_8) }.getOrNull()
            if (raw != null) {
                runCatching { json.decodeFromString<List<ChatEntry>>(raw) }.getOrNull()?.let { return it }
            }
        }
        if (row.entriesJson.startsWith(EXTERNAL_PREFIX)) return emptyList()
        return runCatching { json.decodeFromString<List<ChatEntry>>(row.entriesJson) }.getOrDefault(emptyList())
    }

    private fun entryFile(id: String): File? {
        val base = filesDir ?: return null
        val fileName = if (SAFE_FILE_ID.matches(id)) id else sha256Hex(id)
        return File(File(base, "chat-conversations"), "$fileName.json")
    }

    private companion object {
        const val EXTERNAL_PREFIX = "@file:"
        const val LEGACY_DB_LIMIT_BYTES = 1536 * 1024
        const val MAX_CONVERSATION_BYTES = 64 * 1024 * 1024
        val SAFE_FILE_ID = Regex("[A-Za-z0-9_-]{1,128}")

        fun sha256Hex(input: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest(input.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}
