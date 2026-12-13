package net.pocketnai.data.chat

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import net.pocketnai.core.Hashing
import net.pocketnai.domain.chat.ChatEntry
import net.pocketnai.domain.chat.ChatFailure
import net.pocketnai.domain.chat.ChatImage
import net.pocketnai.domain.chat.allNestedEntries
import java.io.File

/** Immutable message blocks. Room publishes the new index only after all its files are durable. */
internal class ConversationArchive(private val base: File, private val json: Json) {
    @Serializable
    data class Block(
        val digest: String,
        val bytes: Int,
        val count: Int,
        val images: List<ChatImage>,
        val attachments: List<String>,
    )

    private data class Snapshot(val marker: String, val entries: List<ChatEntry>, val blocks: List<Block>)
    private var last: Snapshot? = null

    fun clearCache() { last = null }

    private fun directory(id: String) = File(base, "chat-blocks/" + Hashing.sha256(id.toByteArray()))

    private fun read(dir: File, hash: String): ByteArray {
        require(DIGEST.matches(hash))
        val bytes = File(dir, hash).readBytes()
        if (Hashing.sha256(bytes) != hash) throw ChatFailure("对话文件校验失败，已保留原记录")
        return bytes
    }

    private fun store(dir: File, bytes: ByteArray, created: MutableList<File>): String {
        val hash = Hashing.sha256(bytes)
        val file = File(dir, hash)
        if (!file.isFile || file.length() != bytes.size.toLong() || Hashing.sha256(file) != hash) {
            if (!file.exists()) created += file
            val temp = File.createTempFile("writing-", ".tmp", dir)
            try {
                temp.outputStream().use { out -> out.write(bytes); out.fd.sync() }
                check(Hashing.sha256(temp) == hash && temp.renameTo(file)) { "无法写入会话文件" }
            } finally {
                temp.delete()
            }
        }
        return hash
    }

    fun index(id: String, marker: String): List<Block> =
        json.decodeFromString(read(directory(id), marker.removePrefix(PREFIX)).decodeToString())

    fun load(id: String, marker: String, tail: Int = Int.MAX_VALUE): List<ChatEntry> {
        require(tail >= 0)
        val dir = directory(id)
        val blocks = index(id, marker)
        val selected = ArrayDeque<List<ChatEntry>>()
        var count = 0
        for (block in blocks.asReversed()) {
            if (count >= tail) break
            val entries = json.decodeFromString<List<ChatEntry>>(read(dir, block.digest).decodeToString())
            check(entries.size == block.count)
            selected.addFirst(entries)
            count += entries.size
        }
        val entries = selected.flatten()
        if (selected.size == blocks.size) last = Snapshot(marker, entries, blocks)
        return if (count <= tail) entries else entries.takeLast(tail)
    }

    suspend fun save(id: String, previous: String?, entries: List<ChatEntry>, publish: suspend (String) -> Unit) {
        val dir = directory(id)
        check(dir.isDirectory || dir.mkdirs())
        val old = last?.takeIf { it.marker == previous }
        val created = mutableListOf<File>()
        val blocks = mutableListOf<Block>()
        val hash = try {
            var total = 2L
            for (start in entries.indices.step(BLOCK_SIZE)) {
                val end = minOf(start + BLOCK_SIZE, entries.size)
                val slice = entries.subList(start, end)
                val cached = old?.blocks?.getOrNull(start / BLOCK_SIZE)?.takeIf { block ->
                    block.count == slice.size && end <= old.entries.size &&
                        old.entries.subList(start, end) == slice && File(dir, block.digest).length() == block.bytes.toLong()
                }
                val bytes = if (cached == null) json.encodeToString(slice).toByteArray() else null
                total += (cached?.bytes ?: checkNotNull(bytes).size) - 2L + if (start == 0) 0 else 1
                if (total > MAX_BYTES) throw ChatFailure("单条对话记录已超过 64 MiB，请创建分支或新建对话；已保存的历史保留")
                blocks += cached ?: run {
                    val (images, attachments) = media(slice)
                    Block(store(dir, checkNotNull(bytes), created), bytes.size, slice.size, images, attachments)
                }
            }
            store(dir, json.encodeToString(blocks).toByteArray(), created)
        } catch (failure: Exception) {
            created.forEach { it.delete() }
            throw failure
        }
        // A cancelled Room operation may already have committed. Retire files only on confirmed success.
        val marker = PREFIX + hash
        publish(marker)
        last = Snapshot(marker, entries.toList(), blocks)
        val keep = blocks.mapTo(hashSetOf(hash)) { it.digest }
        dir.listFiles()?.forEach { file -> if (file.name !in keep && DIGEST.matches(file.name)) file.delete() }
    }

    fun delete(id: String) {
        last = null
        directory(id).deleteRecursively()
    }

    companion object {
        const val PREFIX = "@file:v2:"
        const val MAX_BYTES = 64 * 1024 * 1024
        const val BLOCK_SIZE = 64
        private val DIGEST = Regex("[0-9a-f]{64}")

        fun media(entries: List<ChatEntry>): Pair<List<ChatImage>, List<String>> {
            val images = mutableListOf<ChatImage>()
            val attachments = mutableSetOf<String>()
            for (entry in entries.asReversed()) for (nested in entry.allNestedEntries()) {
                images.addAll(nested.images)
                nested.attachments.forEach { attachments += it.id }
            }
            return images to attachments.toList()
        }
    }
}
