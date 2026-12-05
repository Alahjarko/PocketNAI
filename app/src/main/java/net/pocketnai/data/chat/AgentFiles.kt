package net.pocketnai.data.chat

import android.content.Context
import android.util.AtomicFile
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import net.pocketnai.domain.chat.ChatFailure
import net.pocketnai.domain.chat.ChatSkill
import net.pocketnai.domain.chat.ChatSkillTool
import java.io.File
import java.util.UUID

class AgentFiles(private val context: Context) {
    private val root = File(context.filesDir, "chat-agent")
    private val skillsDir = File(root, "skills")
    private val skillsIndexFile = File(root, "skills-index.json")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    val names = listOf("soul.md", "tools.md")

    @Serializable
    private data class StoredSkillEntry(
        val id: String,
        val name: String,
        val description: String,
        val enabled: Boolean = true,
        val builtIn: Boolean = false,
    )

    @Serializable
    private data class StoredSkillIndex(
        val items: List<StoredSkillEntry> = emptyList(),
    )

    fun defaultText(name: String): String {
        require(name in names)
        return context.assets.open("chat/$name").bufferedReader(Charsets.UTF_8).use { it.readText() }
    }

    fun read(name: String): String {
        require(name in names)
        val file = File(root, name)
        return if (file.isFile) file.readText(Charsets.UTF_8)
        else defaultText(name)
    }

    fun save(name: String, text: String) {
        require(name in names && text.toByteArray(Charsets.UTF_8).size <= 128 * 1024)
        writeAtomic(File(root, name), text.toByteArray(Charsets.UTF_8))
    }

    fun reset(name: String) {
        require(name in names)
        File(root, name).delete()
    }

    fun systemPrompt(): String = read("soul.md") + "\n\n" + read("tools.md")

    // ---- 创作技能（内置 + 用户自定义）----

    fun listSkills(): List<ChatSkill> = synchronized(SKILL_LOCK) {
        val stored = readSkillIndex().items.associateBy { it.id }
        val builtIns = ChatSkillTool.BUILT_INS.map { spec ->
            val overrideMeta = stored[spec.id]
            val overrideFile = skillBodyFile(spec.id)
            ChatSkill(
                id = spec.id,
                name = overrideMeta?.name?.takeIf(String::isNotBlank) ?: spec.name,
                description = overrideMeta?.description?.takeIf(String::isNotBlank) ?: spec.description,
                builtIn = true,
                enabled = overrideMeta?.enabled ?: true,
                customized = overrideFile.isFile || (overrideMeta != null && (overrideMeta.name != spec.name || overrideMeta.description != spec.description)),
            )
        }
        val builtInIds = ChatSkillTool.BUILT_INS.map { it.id }.toSet()
        val customs = readSkillIndex().items
            .filter { it.id !in builtInIds && ChatSkillTool.SAFE_SKILL_ID.matches(it.id) && skillBodyFile(it.id).isFile }
            .map { entry ->
                ChatSkill(
                    id = entry.id,
                    name = entry.name,
                    description = entry.description,
                    builtIn = false,
                    enabled = entry.enabled,
                    customized = true,
                )
            }
        builtIns + customs
    }

    fun defaultSkillBody(id: String): String {
        val spec = ChatSkillTool.BUILT_INS.firstOrNull { it.id == id }
            ?: throw ChatFailure("不是内置技能")
        return runCatching {
            context.assets.open("chat/skills/${spec.id}.md").bufferedReader(Charsets.UTF_8).use { it.readText() }
        }.getOrDefault(spec.fallbackBody)
    }

    fun readSkillBody(id: String): String = synchronized(SKILL_LOCK) {
        if (!ChatSkillTool.SAFE_SKILL_ID.matches(id)) throw ChatFailure("无效的技能标识")
        val file = skillBodyFile(id)
        if (file.isFile) return file.readText(Charsets.UTF_8)
        if (ChatSkillTool.BUILT_INS.any { it.id == id }) return defaultSkillBody(id)
        throw ChatFailure("未找到技能：$id")
    }

    fun setSkillEnabled(id: String, enabled: Boolean) = synchronized(SKILL_LOCK) {
        if (!ChatSkillTool.SAFE_SKILL_ID.matches(id)) throw ChatFailure("无效的技能标识")
        val current = readSkillIndex().items.toMutableList()
        val idx = current.indexOfFirst { it.id == id }
        val builtIn = ChatSkillTool.BUILT_INS.firstOrNull { it.id == id }
        if (idx >= 0) {
            current[idx] = current[idx].copy(enabled = enabled)
        } else if (builtIn != null) {
            current += StoredSkillEntry(
                id = builtIn.id,
                name = builtIn.name,
                description = builtIn.description,
                enabled = enabled,
                builtIn = true,
            )
        } else {
            throw ChatFailure("未找到技能：$id")
        }
        writeSkillIndex(StoredSkillIndex(current))
    }

    fun saveSkill(
        id: String?,
        name: String,
        description: String,
        body: String,
        enabled: Boolean = true,
    ): ChatSkill = synchronized(SKILL_LOCK) {
        val cleanName = name.trim().take(48)
        val cleanDesc = description.trim().replace('\n', ' ').take(200)
        val cleanBody = body.trim()
        if (cleanName.isBlank()) throw ChatFailure("请填写技能名称")
        if (cleanDesc.isBlank()) throw ChatFailure("请填写一句话触发说明，方便模型判断何时调用")
        if (cleanBody.isBlank()) throw ChatFailure("请填写技能正文内容")
        val bodyBytes = cleanBody.toByteArray(Charsets.UTF_8)
        if (bodyBytes.size > ChatSkillTool.MAX_SKILL_BYTES) {
            throw ChatFailure("单个技能内容不能超过 64 KiB")
        }

        val resolvedId = id?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: generateCustomSkillId(cleanName)
        if (!ChatSkillTool.SAFE_SKILL_ID.matches(resolvedId)) {
            throw ChatFailure("技能 ID 仅支持小写字母、数字、连字符与下划线（2–63 字符）")
        }
        val builtIn = ChatSkillTool.BUILT_INS.firstOrNull { it.id == resolvedId }
        val current = readSkillIndex().items.toMutableList()
        val existingIdx = current.indexOfFirst { it.id == resolvedId }
        if (builtIn == null && existingIdx < 0) {
            val customCount = current.count { item -> ChatSkillTool.BUILT_INS.none { it.id == item.id } }
            if (customCount >= ChatSkillTool.MAX_CUSTOM_SKILLS) {
                throw ChatFailure("自定义技能最多保存 ${ChatSkillTool.MAX_CUSTOM_SKILLS} 个")
            }
        }

        skillsDir.mkdirs()
        writeAtomic(skillBodyFile(resolvedId), bodyBytes)
        val nextEntry = StoredSkillEntry(
            id = resolvedId,
            name = cleanName,
            description = cleanDesc,
            enabled = enabled,
            builtIn = builtIn != null,
        )
        if (existingIdx >= 0) current[existingIdx] = nextEntry else current += nextEntry
        writeSkillIndex(StoredSkillIndex(current))
        listSkills().first { it.id == resolvedId }
    }

    fun resetOrDeleteSkill(id: String) = synchronized(SKILL_LOCK) {
        if (!ChatSkillTool.SAFE_SKILL_ID.matches(id)) return@synchronized
        skillBodyFile(id).delete()
        val current = readSkillIndex().items.filterNot { it.id == id }
        writeSkillIndex(StoredSkillIndex(current))
    }

    private fun generateCustomSkillId(name: String): String {
        val slug = name.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(24)
        val suffix = UUID.randomUUID().toString().substring(0, 6)
        return if (slug.length >= 2) "custom-$slug-$suffix" else "skill-$suffix"
    }

    private fun skillBodyFile(id: String): File = File(skillsDir, "$id.md")

    private fun readSkillIndex(): StoredSkillIndex {
        if (!skillsIndexFile.isFile) return StoredSkillIndex()
        return runCatching {
            json.decodeFromString<StoredSkillIndex>(AtomicFile(skillsIndexFile).readFully().toString(Charsets.UTF_8))
        }.getOrDefault(StoredSkillIndex())
    }

    private fun writeSkillIndex(index: StoredSkillIndex) {
        writeAtomic(skillsIndexFile, json.encodeToString(index).toByteArray(Charsets.UTF_8))
    }

    private fun writeAtomic(target: File, bytes: ByteArray) {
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
    }

    private companion object {
        val SKILL_LOCK = Any()
    }
}
