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
import net.pocketnai.domain.chat.allNestedEntries
import net.pocketnai.domain.chat.ChatFailure
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.security.MessageDigest

/** Room retains summaries and publishes the current immutable index for long chats. */
class ChatStore(
    private val dao: ChatConversationDao,
    private val filesDir: File? = null,
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val archive = filesDir?.let { ConversationArchive(it, json) }
    fun observeSummaries() = dao.observeSummaries()
    suspend fun rename(id: String, title: String) = dao.rename(id, title.trim().take(120).ifBlank { "新对话" })
    suspend fun pin(id: String, pinned: Boolean) = fileLock.withLock {
        dao.pin(id, if (pinned) System.currentTimeMillis() else null)
    }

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

    private fun media(row: ChatConversationEntity) =
        if (row.entriesJson.startsWith(ConversationArchive.PREFIX)) {
            val blocks = checkNotNull(archive).index(row.id, row.entriesJson)
            blocks.asReversed().flatMap { it.images } to blocks.flatMap { it.attachments }
        } else ConversationArchive.media(decodeEntries(row))

    suspend fun imageHistory() = withContext(Dispatchers.IO) {
        fileLock.withLock {
            dao.observeAll().first().flatMap { media(it).first }.distinctBy { it.imageId }
        }
    }

    suspend fun liveAttachmentIds() = withContext(Dispatchers.IO) {
        fileLock.withLock {
            val ids = dao.observeAll().first().flatMapTo(mutableSetOf()) { media(it).second }
            draftAttachments().mapTo(ids) { it.id }
        }
    }

    fun observeAll() = flow {
        val cache = mutableMapOf<String, Pair<ChatConversationEntity, ChatConversation>>()
        dao.observeAll().collect { rows ->
            cache.keys.retainAll(rows.map { it.id }.toSet())
            emit(rows.mapNotNull { row ->
                cache[row.id]?.takeIf { it.first == row }?.second ?: fileLock.withLock {
                    // A suspended collector may have seen a now-retired index.
                    dao.find(row.id)?.let { current ->
                        ChatConversation(current.id, current.title, current.updatedAt, decodeEntries(current))
                            .also { cache[current.id] = current to it }
                    }
                }
            })
        }
    }.flowOn(Dispatchers.IO)

    // Only consult other conversations when editing a book attached from the shelf.
    // Cache the outstanding IDs, never their messages, and refresh when the stored marker changes.
    private val queuedBooks = mutableMapOf<String, Pair<String, Set<String>>>()

    internal suspend fun otherComicPlans(currentId: String): Set<String> = withContext(Dispatchers.IO) {
        fileLock.withLock {
            val rows = dao.observeAll().first()
            queuedBooks.keys.retainAll(rows.map { it.id }.toSet())
            buildSet {
                for (row in rows) {
                    if (row.id == currentId || row.entriesJson == "[]") continue
                    val marker = row.entriesJson.takeIf { it.startsWith(EXTERNAL_PREFIX) }
                    val cached = queuedBooks[row.id]?.takeIf { marker != null && it.first == marker }
                    val ids = cached?.second ?: decodeEntries(row).asSequence()
                        .flatMap { it.allNestedEntries() }.mapNotNull { it.comicQueue?.work?.bookId }.toSet()
                    if (marker != null) queuedBooks[row.id] = marker to ids
                    addAll(ids)
                }
            }
        }
    }

    suspend fun load(id: String): ChatConversation? = withContext(Dispatchers.IO) {
        fileLock.withLock {
            dao.find(id)?.let { ChatConversation(it.id, it.title, it.updatedAt, decodeEntries(it)) }
        }
    }

    /** A read-only tail cannot accidentally be saved as an entire conversation. */
    suspend fun recentEntries(id: String, count: Int): List<ChatEntry> = withContext(Dispatchers.IO) {
        fileLock.withLock {
            dao.find(id)?.let { decodeEntries(it, count) }.orEmpty()
        }
    }

    suspend fun save(chat: ChatConversation) = withContext(Dispatchers.IO) {
        fileLock.withLock {
            val target = entryFile(chat.id)
            val previous = if (archive != null) dao.find(chat.id) else null
            suspend fun publish(marker: String) {
                dao.save(ChatConversationEntity(chat.id, chat.title, chat.updatedAt, marker, dao.pinnedAt(chat.id)))
            }
            if (archive != null && (chat.entries.size >= ConversationArchive.BLOCK_SIZE ||
                    previous?.entriesJson?.startsWith(ConversationArchive.PREFIX) == true)) {
                archive.save(chat.id, previous?.entriesJson, chat.entries, ::publish)
                target?.let { if (it.exists()) AtomicFile(it).delete() }
            } else {
                archive?.clearCache()
                val encoded = json.encodeToString(chat.entries)
                val bytes = encoded.toByteArray()
                if (bytes.size > ConversationArchive.MAX_BYTES) {
                    throw ChatFailure("单条对话记录已超过 64 MiB，请创建分支或新建对话；已保存的历史保留")
                }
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
                    publish(if (chat.entries.isEmpty()) "[]" else "$EXTERNAL_PREFIX${chat.entries.size}:${bytes.size}:${encoded.hashCode()}")
                } else {
                    if (bytes.size > LEGACY_DB_LIMIT_BYTES) throw ChatFailure("对话记录过长，请新建对话；已保存的历史保留")
                    publish(encoded)
                }
            }
        }
    }

    suspend fun delete(id: String) = withContext(Dispatchers.IO) {
        fileLock.withLock {
            dao.deleteWithDraft(id)
            entryFile(id)?.let { AtomicFile(it).delete() }
            archive?.delete(id)
            Unit
        }
    }

    private fun decodeEntries(row: ChatConversationEntity, count: Int = Int.MAX_VALUE): List<ChatEntry> {
        if (row.entriesJson.startsWith(ConversationArchive.PREFIX)) {
            return checkNotNull(archive).load(row.id, row.entriesJson, count)
        }
        archive?.clearCache()
        val target = entryFile(row.id)
        if (target != null && target.isFile) {
            val decoded = runCatching {
                json.decodeFromString<List<ChatEntry>>(AtomicFile(target).readFully().decodeToString())
            }.getOrNull()
            if (decoded != null) return decoded.takeLast(count)
        }
        if (row.entriesJson.startsWith(EXTERNAL_PREFIX)) throw ChatFailure("对话文件暂时不可读，原记录已保留")
        return json.decodeFromString<List<ChatEntry>>(row.entriesJson).takeLast(count)
    }

    private fun entryFile(id: String): File? {
        val base = filesDir ?: return null
        val fileName = if (SAFE_FILE_ID.matches(id)) id else sha256Hex(id)
        return File(File(base, "chat-conversations"), "$fileName.json")
    }

    private companion object {
        const val EXTERNAL_PREFIX = "@file:"
        const val LEGACY_DB_LIMIT_BYTES = 1536 * 1024
        val fileLock = Mutex()
        val SAFE_FILE_ID = Regex("[A-Za-z0-9_-]{1,128}")

        fun sha256Hex(input: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest(input.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}
