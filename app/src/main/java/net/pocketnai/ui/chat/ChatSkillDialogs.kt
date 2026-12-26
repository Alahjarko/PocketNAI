package net.pocketnai.ui.chat

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.LibraryBooks
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.pocketnai.domain.chat.ChatSkill
import net.pocketnai.domain.chat.ChatSkillTool
import net.pocketnai.domain.chat.ComicMode
import net.pocketnai.ui.comic.ComicLayoutPicker
import net.pocketnai.ui.settings.*
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.UUID

internal data class LoadedMarkdownDocument(
    val displayName: String?,
    val content: String,
)

internal sealed interface MarkdownReadOutcome {
    data class Success(val doc: LoadedMarkdownDocument) : MarkdownReadOutcome
    data class Failure(val message: String) : MarkdownReadOutcome
}

/**
 * 兼容 Android 8+（minSdk 26）的安全 Markdown 文本读取：
 * - 不使用 API 33+ 的 InputStream.readNBytes；
 * - 拒绝二进制文件（如误选图片/压缩包/PDF），并兼容 UTF-8、UTF-16 BOM 与常见中文 GB18030 文本。
 */
internal fun readMarkdownDocument(
    context: Context,
    uri: Uri,
    maxBytes: Int,
): MarkdownReadOutcome {
    val displayName = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0)?.takeIf { it.isNotBlank() } else null
        }
    }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }

    val bytes = runCatching {
        context.contentResolver.openInputStream(uri)?.use { stream ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(4096)
            while (out.size() <= maxBytes) {
                val count = stream.read(buffer, 0, minOf(buffer.size, maxBytes + 1 - out.size()))
                if (count < 0) break
                out.write(buffer, 0, count)
            }
            out.toByteArray()
        }
    }.getOrNull() ?: return MarkdownReadOutcome.Failure("无法读取所选文件，请确认文件仍在本地且已下载完成")

    if (bytes.isEmpty()) return MarkdownReadOutcome.Failure("所选文件为空")
    if (bytes.size > maxBytes) {
        return MarkdownReadOutcome.Failure("文件超过 ${maxBytes / 1024} KiB 上限，请精简后再导入")
    }

    val decoded = decodeMarkdownBytes(bytes)
        ?: return MarkdownReadOutcome.Failure("所选文件不是可读的 Markdown / 纯文本文件")
    val normalized = decoded.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')
    if (normalized.isBlank()) return MarkdownReadOutcome.Failure("所选文件内容为空")
    return MarkdownReadOutcome.Success(LoadedMarkdownDocument(displayName, normalized))
}

internal fun decodeMarkdownBytes(bytes: ByteArray): String? {
    if (bytes.size >= 2) {
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        if (b0 == 0xFF && b1 == 0xFE) {
            return decodeStrict(bytes.copyOfRange(2, bytes.size), Charsets.UTF_16LE)
        }
        if (b0 == 0xFE && b1 == 0xFF) {
            return decodeStrict(bytes.copyOfRange(2, bytes.size), Charsets.UTF_16BE)
        }
    }
    if (bytes.any { it == 0.toByte() }) return null
    decodeStrict(bytes, Charsets.UTF_8)?.let { text ->
        if (!looksBinaryText(text)) return text
    }
    val gbCharset = runCatching { Charset.forName("GB18030") }.getOrNull()
    if (gbCharset != null) {
        decodeStrict(bytes, gbCharset)?.let { text ->
            if (!looksBinaryText(text)) return text
        }
    }
    return null
}

private fun decodeStrict(bytes: ByteArray, charset: Charset): String? = runCatching {
    charset.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes))
        .toString()
}.getOrNull()

private fun looksBinaryText(text: String): Boolean {
    if (text.isEmpty()) return false
    val sample = text.take(4096)
    val suspicious = sample.count { ch ->
        val code = ch.code
        code < 0x20 && ch != '\n' && ch != '\r' && ch != '\t' && ch != '\u000C'
    }
    return suspicious * 20 > sample.length || suspicious >= 8
}

private val NullableSkillDraftSaver: Saver<SkillDraft?, Any> = listSaver(
    save = { draft ->
        if (draft == null) emptyList()
        else listOf(
            draft.draftKey,
            draft.id.orEmpty(),
            draft.name,
            draft.description,
            draft.body,
            draft.builtIn,
            draft.customized,
            draft.enabled,
            draft.importNotice.orEmpty(),
        )
    },
    restore = { list ->
        if (list.isEmpty()) null
        else SkillDraft(
            draftKey = list[0] as String,
            id = (list[1] as String).takeIf { it.isNotEmpty() },
            name = list[2] as String,
            description = list[3] as String,
            body = list[4] as String,
            builtIn = list[5] as Boolean,
            customized = list[6] as Boolean,
            enabled = list[7] as Boolean,
            importNotice = (list[8] as String).takeIf { it.isNotEmpty() },
        )
    },
)

/**
 * 聊天界面底部的「创作技能（Skills）」面板：
 * - 支持查看模型可自动按需调用的已启用技能目录；
 * - 支持一键将某个技能「固定挂载」到当前对话（无需等待额外工具轮次即全文注入）；
 * - 支持直接预览、编辑或新建自定义技能。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChatSkillsSheet(
    viewModel: ChatViewModel,
    onDismiss: () -> Unit,
) {
    LaunchedEffect(Unit) { viewModel.refreshSkills() }
    val state by viewModel.state.collectAsStateWithLifecycle()
    var pickingBooks by remember { mutableStateOf(false) }
    if (pickingBooks) ComicLinkPicker(viewModel, state.selectedComics.keys.toList(), { pickingBooks = false }) {
        viewModel.selectComics(it)
        pickingBooks = false
        onDismiss()
    }
    var editingSkill by rememberSaveable(stateSaver = NullableSkillDraftSaver) { mutableStateOf<SkillDraft?>(null) }
    var viewingSkill by remember { mutableStateOf<Pair<String, String>?>(null) }
    var listImportError by remember { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val quickImporter = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            when (val outcome = withContext(Dispatchers.IO) { readMarkdownDocument(context, uri, ChatSkillTool.MAX_SKILL_BYTES) }) {
                is MarkdownReadOutcome.Success -> {
                    val parsed = ChatSkillTool.parseImportedMarkdown(outcome.doc.content, outcome.doc.displayName)
                    listImportError = null
                    editingSkill = SkillDraft(
                        name = parsed.name,
                        description = parsed.description,
                        body = parsed.body,
                        importNotice = "已导入 ${outcome.doc.displayName ?: "Markdown 文件"}，确认无误后点击「保存技能」",
                    )
                }
                is MarkdownReadOutcome.Failure -> {
                    listImportError = outcome.message
                }
            }
        }
    }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Text("创作技能 (Skills)", style = MaterialTheme.typography.titleLarge)
                    Text(
                        "平时仅向模型提供一行目录按需调用 load_skill；点「挂载」可在本轮全程强制生效",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                OutlinedButton(
                    onClick = {
                        listImportError = null
                        runCatching { quickImporter.launch(arrayOf("*/*")) }
                            .onFailure { listImportError = "系统未找到可用的文件选择器" }
                    },
                    enabled = !state.busy,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                    modifier = Modifier.testTag("chat-skills-quick-import"),
                ) {
                    Text("导入")
                }
                FilledTonalButton(
                    onClick = { listImportError = null; editingSkill = SkillDraft() },
                    enabled = !state.busy,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Icon(Icons.Default.Add, null, Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("新建")
                }
            }
            listImportError?.let {
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 460.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(state.skills, key = { it.id }) { skill ->
                    val isPinned = skill.id in state.pinnedSkillIds
                    Surface(
                        shape = RoundedCornerShape(18.dp),
                        color = if (isPinned) {
                            MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f)
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerLow
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Icon(
                                    Icons.Outlined.Extension,
                                    contentDescription = null,
                                    tint = if (skill.enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                                    modifier = Modifier.size(18.dp),
                                )
                                Text(
                                    text = skill.name,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.weight(1f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Surface(
                                    shape = CircleShape,
                                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                                ) {
                                    Text(
                                        text = when {
                                            skill.builtIn && skill.customized -> "内置·已改"
                                            skill.builtIn -> "内置"
                                            else -> "自定义"
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                    )
                                }
                            }
                            Text(
                                text = skill.description,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (skill.id == net.pocketnai.domain.chat.ComicTools.SKILL) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    ComicMode.entries.forEach { mode ->
                                        FilterChip(state.comicMode == mode, { viewModel.selectComicMode(mode) },
                                            label = { Text(mode.title) }, enabled = !state.busy,
                                            leadingIcon = if (state.comicMode == mode) {
                                                { Icon(Icons.Default.Check, null, Modifier.size(16.dp)) }
                                            } else null,
                                            modifier = Modifier.testTag("comic-mode-${mode.name}"))
                                    }
                                }
                                viewModel.comicShelf?.let { flow ->
                                    val shelf by flow.collectAsStateWithLifecycle()
                                    if (!shelf.isNullOrEmpty()) OutlinedButton(
                                        onClick = { pickingBooks = true },
                                        enabled = !state.busy && !state.switchingConversation,
                                        modifier = Modifier.fillMaxWidth().testTag("chat-link-comics"),
                                    ) {
                                        Icon(Icons.AutoMirrored.Filled.LibraryBooks, null, Modifier.size(18.dp))
                                        Spacer(Modifier.width(8.dp))
                                        Text("关联已有漫画")
                                    }
                                }
                                if (state.comicMode == ComicMode.Page) {
                                    val layout by viewModel.comicLayout.collectAsStateWithLifecycle()
                                    ComicLayoutPicker(layout, !state.busy, viewModel::selectComicLayout)
                                }
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    FilterChip(
                                        selected = isPinned,
                                        onClick = {
                                            if (!skill.enabled) viewModel.setSkillEnabled(skill.id, true)
                                            viewModel.togglePinnedSkill(skill.id)
                                        },
                                        label = { Text(if (isPinned) "已挂载本轮" else "挂载到本轮") },
                                        leadingIcon = if (isPinned) {
                                            { Icon(Icons.Default.Check, null, Modifier.size(16.dp)) }
                                        } else null,
                                        modifier = Modifier.testTag("chat-skill-pin-${skill.id}"),
                                    )
                                    FilterChip(
                                        selected = skill.enabled,
                                        onClick = { viewModel.setSkillEnabled(skill.id, !skill.enabled) },
                                        enabled = !state.busy,
                                        label = { Text(if (skill.enabled) "自动可用" else "已停用") },
                                    )
                                }
                                Row {
                                    IconButton(
                                        onClick = {
                                            runCatching { skill.name to viewModel.skillBody(skill.id) }
                                                .onSuccess { viewingSkill = it }
                                        },
                                        modifier = Modifier.size(34.dp),
                                    ) {
                                        Icon(Icons.Default.Visibility, "查看技能全文", Modifier.size(18.dp))
                                    }
                                    IconButton(
                                        onClick = {
                                            val body = runCatching { viewModel.skillBody(skill.id) }.getOrDefault("")
                                            editingSkill = SkillDraft.from(skill, body)
                                        },
                                        enabled = !state.busy,
                                        modifier = Modifier.size(34.dp),
                                    ) {
                                        Icon(Icons.Default.Edit, "编辑技能", Modifier.size(18.dp))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    viewingSkill?.let { (title, text) ->
        ChatTextReader(title, text) { viewingSkill = null }
    }
    editingSkill?.let { draft ->
        ChatSkillEditorSheet(
            viewModel = viewModel,
            initial = draft,
            onDismiss = { editingSkill = null },
        )
    }
}

/**
 * 设置 → 连接与人格 → 创作技能管理面板。
 */
@Composable
internal fun ChatSkillsSettingsDialog(
    viewModel: ChatViewModel,
    onDismiss: () -> Unit,
) {
    LaunchedEffect(Unit) { viewModel.refreshSkills() }
    val state by viewModel.state.collectAsStateWithLifecycle()
    var editingSkill by rememberSaveable(stateSaver = NullableSkillDraftSaver) { mutableStateOf<SkillDraft?>(null) }
    var listImportError by remember { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val quickImporter = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            when (val outcome = withContext(Dispatchers.IO) { readMarkdownDocument(context, uri, ChatSkillTool.MAX_SKILL_BYTES) }) {
                is MarkdownReadOutcome.Success -> {
                    val parsed = ChatSkillTool.parseImportedMarkdown(outcome.doc.content, outcome.doc.displayName)
                    listImportError = null
                    editingSkill = SkillDraft(
                        name = parsed.name,
                        description = parsed.description,
                        body = parsed.body,
                        importNotice = "已导入 ${outcome.doc.displayName ?: "Markdown 文件"}，确认无误后点击「保存技能」",
                    )
                }
                is MarkdownReadOutcome.Failure -> {
                    listImportError = outcome.message
                }
            }
        }
    }

    SettingsEditorSheet(
        title = "创作技能 (Skills)",
        icon = Icons.Outlined.Extension,
        onDismiss = onDismiss,
        scrollContent = false,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                "已启用 ${state.skills.count { it.enabled }} / ${state.skills.size} 个技能",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(
                    onClick = {
                        listImportError = null
                        runCatching { quickImporter.launch(arrayOf("*/*")) }
                            .onFailure { listImportError = "系统未找到可用的文件选择器" }
                    },
                    enabled = !state.busy,
                ) {
                    Text("导入 .md")
                }
                TextButton(onClick = { listImportError = null; editingSkill = SkillDraft() }, enabled = !state.busy) {
                    Icon(Icons.Default.Add, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("新建")
                }
            }
        }
        listImportError?.let {
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
        Text(
            "启用的技能只把一行简介放进系统目录，模型遇到匹配任务会主动调用 load_skill 工具拉取完整指南，既省上下文又能精准联动生图、改词与搜索工具。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(state.skills, key = { "settings-skill:${it.id}" }) { skill ->
                SettingsCard {
                    SettingsNavigationRow(
                        title = skill.name,
                        subtitle = buildString {
                            append(if (skill.builtIn) (if (skill.customized) "内置（已自定义）" else "官方内置") else "自定义")
                            append(" · ")
                            append(skill.description)
                        },
                        icon = Icons.Outlined.Extension,
                        onClick = {
                            val body = runCatching { viewModel.skillBody(skill.id) }.getOrDefault("")
                            editingSkill = SkillDraft.from(skill, body)
                        },
                        enabled = !state.busy,
                        active = skill.enabled,
                        trailing = {
                            Switch(
                                checked = skill.enabled,
                                onCheckedChange = { viewModel.setSkillEnabled(skill.id, it) },
                                enabled = !state.busy,
                            )
                        },
                    )
                }
            }
        }
    }

    editingSkill?.let { draft ->
        ChatSkillEditorSheet(
            viewModel = viewModel,
            initial = draft,
            onDismiss = { editingSkill = null },
        )
    }
}

internal data class SkillDraft(
    val id: String? = null,
    val name: String = "",
    val description: String = "",
    val body: String = "",
    val builtIn: Boolean = false,
    val customized: Boolean = false,
    val enabled: Boolean = true,
    val importNotice: String? = null,
    val draftKey: String = UUID.randomUUID().toString(),
) {
    companion object {
        fun from(skill: ChatSkill, body: String) = SkillDraft(
            id = skill.id,
            name = skill.name,
            description = skill.description,
            body = body,
            builtIn = skill.builtIn,
            customized = skill.customized,
            enabled = skill.enabled,
        )
    }
}

@Composable
internal fun ChatSkillEditorSheet(
    viewModel: ChatViewModel,
    initial: SkillDraft,
    onDismiss: () -> Unit,
) {
    var name by rememberSaveable(initial.draftKey) { mutableStateOf(initial.name) }
    var description by rememberSaveable(initial.draftKey) { mutableStateOf(initial.description) }
    var body by rememberSaveable(initial.draftKey) { mutableStateOf(initial.body) }
    var importNotice by rememberSaveable(initial.draftKey) { mutableStateOf(initial.importNotice) }
    var localError by remember { mutableStateOf<String?>(null) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            when (val outcome = withContext(Dispatchers.IO) { readMarkdownDocument(context, uri, ChatSkillTool.MAX_SKILL_BYTES) }) {
                is MarkdownReadOutcome.Success -> {
                    val parsed = ChatSkillTool.parseImportedMarkdown(outcome.doc.content, outcome.doc.displayName)
                    body = parsed.body
                    if ((initial.id == null || name.isBlank()) && parsed.name.isNotBlank()) {
                        name = parsed.name
                    }
                    if ((initial.id == null || description.isBlank()) && parsed.description.isNotBlank()) {
                        description = parsed.description
                    }
                    localError = null
                    importNotice = "已导入 ${outcome.doc.displayName ?: "Markdown 文件"}"
                }
                is MarkdownReadOutcome.Failure -> {
                    importNotice = null
                    localError = outcome.message
                }
            }
        }
    }
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/markdown")) { uri ->
        if (uri != null) scope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    context.contentResolver.openOutputStream(uri)?.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                        ?: throw java.io.IOException("无法写入")
                }
            }.onSuccess {
                localError = null
                importNotice = "已导出 Markdown 文件"
            }.onFailure {
                importNotice = null
                localError = "无法导出文件"
            }
        }
    }

    val canSave = !state.busy && name.isNotBlank() && description.isNotBlank() && body.isNotBlank()

    SettingsEditorSheet(
        title = if (initial.id == null) "新建创作技能" else if (initial.builtIn) "编辑内置技能" else "编辑自定义技能",
        icon = Icons.Outlined.Extension,
        onDismiss = onDismiss,
        saveLabel = "保存技能",
        saveEnabled = canSave,
        onSave = {
            val ok = viewModel.saveSkill(
                id = initial.id,
                name = name,
                description = description,
                body = body,
                enabled = initial.enabled,
            )
            if (!ok) localError = viewModel.state.value.error
            ok
        },
    ) {
        SettingsCard {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it.take(48); localError = null },
                    modifier = Modifier.fillMaxWidth().testTag("chat-skill-name"),
                    label = { Text("技能名称") },
                    placeholder = { Text("例如：赛博夜景光影精修") },
                    singleLine = true,
                )
                OutlinedTextField(
                    value = description,
                    onValueChange = { description = it.take(200); localError = null },
                    modifier = Modifier.fillMaxWidth().testTag("chat-skill-desc"),
                    label = { Text("一句话触发说明（供模型判断何时自动调用）") },
                    placeholder = { Text("例如：当用户要求营造霓虹雨夜、冷暖对比光或电影感暗部层次时调用") },
                    minLines = 2,
                    maxLines = 3,
                )
                OutlinedTextField(
                    value = body,
                    onValueChange = { body = it; localError = null },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 200.dp).testTag("chat-skill-body"),
                    label = { Text("技能指南正文（Markdown）") },
                    placeholder = { Text("# 技能规范\n写出分步操作要求、标签组织顺序以及如何配合 get_capabilities / propose_prompt_edit / generate_image 等工具…") },
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedButton(
                        onClick = {
                            localError = null
                            runCatching { importer.launch(arrayOf("*/*")) }
                                .onFailure { localError = "系统未找到可用的文件选择器" }
                        },
                        modifier = Modifier.testTag("chat-skill-import"),
                    ) {
                        Text("导入 .md")
                    }
                    OutlinedButton(
                        onClick = {
                            localError = null
                            val fileName = "${(initial.id ?: name.ifBlank { "skill" }).replace(Regex("[\\\\/:*?\"<>|]"), "_")}.md"
                            runCatching { exporter.launch(fileName) }
                                .onFailure { localError = "无法打开系统文件保存器" }
                        },
                        enabled = body.isNotBlank(),
                    ) {
                        Text("导出 .md")
                    }
                    Spacer(Modifier.weight(1f))
                    if (initial.builtIn && initial.id != null) {
                        TextButton(
                            onClick = {
                                val id = initial.id
                                viewModel.resetOrDeleteSkill(id)
                                val spec = ChatSkillTool.BUILT_INS.first { it.id == id }
                                name = spec.name
                                description = spec.description
                                body = viewModel.defaultSkillBody(id)
                                importNotice = null
                                localError = null
                            },
                        ) {
                            Text("恢复默认")
                        }
                    } else if (!initial.builtIn && initial.id != null) {
                        val close = LocalSettingsSheetDismiss.current
                        TextButton(
                            onClick = {
                                if (viewModel.resetOrDeleteSkill(initial.id)) close()
                            },
                            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                        ) {
                            Text("删除技能")
                        }
                    }
                }
                importNotice?.let {
                    Text(
                        it,
                        color = MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.testTag("chat-skill-import-status"),
                    )
                }
                localError?.let {
                    Text(
                        it,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.testTag("chat-skill-import-error"),
                    )
                }
            }
        }
    }
}

@Composable
private fun ComicLinkPicker(
    viewModel: ChatViewModel, initial: List<String>, close: () -> Unit, save: (List<String>) -> Unit,
) {
    val shelf by checkNotNull(viewModel.comicShelf).collectAsStateWithLifecycle()
    var picked by remember { mutableStateOf(initial) }
    AlertDialog(close, title = { Text("关联到本次对话") }, text = {
        LazyColumn(Modifier.heightIn(max = 360.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(shelf.orEmpty(), key = { it.id }) { book ->
                val number = picked.indexOf(book.id) + 1
                Surface(onClick = {
                    picked = if (number > 0) picked - book.id else picked + book.id
                }, shape = MaterialTheme.shapes.medium, modifier = Modifier.testTag("pick-comic-${book.id}"),
                    color = if (number > 0) MaterialTheme.colorScheme.secondaryContainer
                        else MaterialTheme.colorScheme.surfaceContainerLow) {
                    Row(Modifier.padding(8.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        net.pocketnai.ui.comic.ComicPaper(book.pages.first(), Modifier.width(42.dp))
                        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                            Text(book.title, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text("${book.pages.size} 页", style = MaterialTheme.typography.bodySmall)
                        }
                        if (number > 0) Text(number.toString(), style = MaterialTheme.typography.titleMedium)
                    }
                }
            }
        }
    }, confirmButton = {
        TextButton({ save(picked) }, enabled = picked != initial) {
            Text(if (picked.isEmpty()) "清空" else "关联 ${picked.size} 本")
        }
    }, dismissButton = { TextButton(close) { Text("取消") } })
}
