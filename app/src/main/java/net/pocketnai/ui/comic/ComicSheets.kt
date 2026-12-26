package net.pocketnai.ui.comic

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import net.pocketnai.data.settings.SavedCharacter
import net.pocketnai.domain.comic.*
import net.pocketnai.domain.model.*
import net.pocketnai.domain.openai.OpenAiImageParams
import net.pocketnai.domain.safety.SfwPolicy
import net.pocketnai.ui.LocalAppContainer
import net.pocketnai.ui.generate.CharacterAvatar
import net.pocketnai.ui.generate.CharacterEditor
import net.pocketnai.ui.generate.GenerateViewModel
import net.pocketnai.ui.settings.SettingsEditorSheet
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ComicLayoutPicker(
    selected: Layout,
    enabled: Boolean = true,
    select: (Layout) -> Unit,
) = ComicLayoutPicker(selected = selected, enabled = enabled, includeFree = true, select = select)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ComicLayoutPicker(
    selected: Layout,
    enabled: Boolean = true,
    includeFree: Boolean = true,
    select: (Layout) -> Unit,
) {
    val choices = if (includeFree) Layout.nativeChoices else Layout.nativeChoices.filterNot { it == Layout.Free }
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        choices.forEach { layout ->
            FilterChip(
                selected = selected == layout,
                onClick = { if (layout != selected) select(layout) },
                label = { Text(layout.title) },
                enabled = enabled,
                modifier = Modifier.testTag("comic-layout-${layout.name}"),
            )
        }
    }
}

private val comicSheetJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

private val ComicPageSaver = Saver<ComicPage, String>(
    save = { comicSheetJson.encodeToString(it) },
    restore = { comicSheetJson.decodeFromString(it) },
)

private val LetterSaver = Saver<Letter, String>(
    save = { comicSheetJson.encodeToString(it) },
    restore = { comicSheetJson.decodeFromString(it) },
)

private val StringListSaver = listSaver<List<String>, String>(
    save = { it },
    restore = { it },
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BookSettingsSheet(
    book: ComicBook,
    close: () -> Unit,
    save: (ComicBook) -> Unit,
) {
    val app = LocalAppContainer.current
    val library by app.characterLibrary.entries.collectAsStateWithLifecycle()
    var title by rememberSaveable(book.id) { mutableStateOf(book.title) }
    var style by rememberSaveable(book.id) { mutableStateOf(book.style) }
    var direction by rememberSaveable(book.id) { mutableStateOf(book.readingDirection) }
    var defaultCast by rememberSaveable(book.id, stateSaver = StringListSaver) { mutableStateOf(book.defaultCast) }
    var creatingRole by remember { mutableStateOf(false) }

    val hasUnsavedChanges = title.trim() != book.title || style != book.style ||
        direction != book.readingDirection || defaultCast != book.defaultCast

    SettingsEditorSheet(
        title = "全书设定",
        icon = Icons.AutoMirrored.Outlined.MenuBook,
        onDismiss = close,
        saveEnabled = title.isNotBlank(),
        onSave = {
            if (title.isBlank()) return@SettingsEditorSheet false
            val updated = book.copy(
                title = title.trim(),
                style = style,
                defaultCast = defaultCast,
            ).withReadingDirection(direction)
            save(updated)
            true
        },
        hasUnsavedChanges = hasUnsavedChanges,
        discardMessage = "当前全书设定尚未保存，离开后将丢失本次修改。",
    ) {
        OutlinedTextField(
            value = title,
            onValueChange = { title = it },
            modifier = Modifier.fillMaxWidth().testTag("comic-book-title"),
            singleLine = true,
            label = { Text("作品名") },
        )
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("阅读方向", style = MaterialTheme.typography.labelLarge)
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                listOf(ReadingDirection.LTR to "从左向右", ReadingDirection.RTL to "从右向左").forEachIndexed { idx, (dir, label) ->
                    SegmentedButton(
                        selected = direction == dir,
                        onClick = { direction = dir },
                        shape = SegmentedButtonDefaults.itemShape(idx, 2),
                        modifier = Modifier.testTag("comic-dir-${dir.name}"),
                    ) { Text(label) }
                }
            }
            Text(
                "同时应用于阅读器翻页方向与分镜生成顺序。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        OutlinedTextField(
            value = style,
            onValueChange = { style = it },
            modifier = Modifier.fillMaxWidth().testTag("comic-book-style"),
            label = { Text("全书画风与设定") },
            minLines = 3,
            maxLines = 6,
        )
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("全书常驻角色（新建页自动带入）", style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
            TextButton(onClick = { creatingRole = true }) {
                Icon(Icons.Outlined.PersonAdd, null, Modifier.size(18.dp))
                Spacer(Modifier.width(4.dp))
                Text("新建角色")
            }
        }
        if (library.isEmpty()) {
            Text("角色库为空，可点击上方「新建角色」。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            library.forEach { role ->
                val selected = role.id in defaultCast
                Surface(
                    onClick = { defaultCast = if (selected) defaultCast - role.id else defaultCast + role.id },
                    shape = MaterialTheme.shapes.large,
                    color = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer,
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        CharacterAvatar(role.photo, Modifier.size(40.dp))
                        Text(role.name, Modifier.weight(1f))
                        if (role.photo?.precise == true) Text("Precise", style = MaterialTheme.typography.labelMedium)
                        Checkbox(selected, null)
                    }
                }
            }
        }
    }

    if (creatingRole) {
        CharacterEditor(
            item = SavedCharacter(name = "", prompt = ""),
            onSave = { created ->
                app.characterLibrary.save(created)
                defaultCast = (defaultCast + created.id).distinct()
                creatingRole = false
            },
            dismiss = { creatingRole = false },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ScriptSheet(
    book: ComicBook,
    page: ComicPage,
    close: () -> Unit,
    openBookSettings: () -> Unit,
    save: (ComicBook) -> Unit,
) {
    var script by rememberSaveable(book.id, page.id, stateSaver = ComicPageSaver) { mutableStateOf(page) }
    var freeText by rememberSaveable(book.id, page.id) { mutableStateOf<String?>(null) }
    val hasUnsavedChanges = script != page

    SettingsEditorSheet(
        title = "分镜",
        icon = Icons.Outlined.Dashboard,
        onDismiss = close,
        onSave = {
            save(book.edit(script))
            true
        },
        hasUnsavedChanges = hasUnsavedChanges,
        discardMessage = "当前分镜编辑尚未保存，离开后将丢失本次输入。",
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("页面模式", style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
                TextButton(
                    onClick = {
                        save(book.edit(script))
                        openBookSettings()
                    },
                    contentPadding = PaddingValues(horizontal = 8.dp),
                ) {
                    Icon(Icons.Outlined.Tune, null, Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("全书设定")
                }
            }
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                listOf(PageMode.WHOLE_PAGE to "整页画面", PageMode.MULTI_PANEL to "分格拼页").forEachIndexed { idx, (mode, label) ->
                    SegmentedButton(
                        selected = script.pageMode == mode,
                        onClick = {
                            script = script.switchPageMode(mode)
                            freeText = null
                        },
                        shape = SegmentedButtonDefaults.itemShape(idx, 2),
                        modifier = Modifier.testTag(if (mode == PageMode.WHOLE_PAGE) "comic-mode-whole" else "comic-mode-panels"),
                    ) { Text(label) }
                }
            }
            Text(
                if (script.isWholePage) "整页模式：一张完整漫画页，切换分格拼页时保留各自底图。"
                else "分格拼页：每格独立选图或逐格生成，切换整页时保留原整页底图。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        ComicLayoutPicker(
            selected = script.layout,
            includeFree = script.isWholePage,
        ) { layout ->
            script = script.switchLayout(layout)
            freeText = null
        }

        if (script.layout == Layout.Free) {
            OutlinedTextField(
                value = script.composition,
                onValueChange = { script = script.copy(composition = it) },
                modifier = Modifier.fillMaxWidth().testTag("comic-composition"),
                label = { Text("页面构图") },
                minLines = 2,
            )
            OutlinedTextField(
                value = freeText ?: script.scenes.joinToString("\n").trimEnd('\n'),
                onValueChange = { text ->
                    freeText = text
                    script = script.copy(scenes = text.lines())
                },
                modifier = Modifier.fillMaxWidth().testTag("comic-script"),
                label = { Text("分镜脚本") },
                minLines = 4,
            )
        } else {
            script.layout.panels.indices.forEach { i ->
                val label = when (script.layout) {
                    Layout.Free, Layout.Single -> "整页画面"
                    Layout.Pair -> listOf("上格", "下格")[i]
                    Layout.Strip -> listOf("上格", "中格", "下格")[i]
                    Layout.Grid -> listOf("左上", "右上", "左下", "右下")[i]
                }
                OutlinedTextField(
                    value = script.scenes.getOrElse(i) { "" },
                    onValueChange = { text ->
                        val updated = script.scenes.toMutableList()
                        while (updated.size <= i) updated.add("")
                        updated[i] = text
                        script = script.copy(scenes = updated)
                    },
                    modifier = Modifier.fillMaxWidth().testTag("scene-$i"),
                    label = { Text(label) },
                    minLines = 2,
                )
            }
        }
    }
}

@Composable
internal fun CastSheet(page: ComicPage, close: () -> Unit, save: (ComicPage) -> Unit) {
    val app = LocalAppContainer.current
    val library by app.characterLibrary.entries.collectAsStateWithLifecycle()
    var cast by rememberSaveable(page.id, stateSaver = StringListSaver) { mutableStateOf(page.cast) }
    var creatingRole by remember { mutableStateOf(false) }
    val hasUnsavedChanges = cast != page.cast

    SettingsEditorSheet(
        title = "本页角色",
        icon = Icons.Outlined.People,
        onDismiss = close,
        saveEnabled = library.isNotEmpty() || hasUnsavedChanges,
        onSave = {
            save(page.copy(cast = cast))
            true
        },
        hasUnsavedChanges = hasUnsavedChanges,
        discardMessage = "当前角色勾选尚未保存，离开后将放弃本次修改。",
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            FilledTonalButton(onClick = { creatingRole = true }, modifier = Modifier.testTag("comic-new-role")) {
                Icon(Icons.Outlined.PersonAdd, null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("新建角色")
            }
        }
        if (library.isEmpty()) {
            Surface(
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("角色库为空", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "点击上方「新建角色」即可创建并直接勾选到本页（默认开启 Precise Ref 固定角色外貌）。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        library.forEach { role ->
            val selected = role.id in cast
            Surface(
                onClick = { cast = if (selected) cast - role.id else cast + role.id },
                shape = MaterialTheme.shapes.large,
                color = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer,
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    CharacterAvatar(role.photo, Modifier.size(44.dp))
                    Text(role.name, Modifier.weight(1f))
                    if (role.photo?.precise == true) Text("Precise", style = MaterialTheme.typography.labelMedium)
                    Checkbox(selected, null)
                }
            }
        }
        cast.filter { id -> library.none { it.id == id } }.forEach { id ->
            TextButton({ cast = cast - id }) { Text("移除已失效的角色") }
        }
    }

    if (creatingRole) {
        CharacterEditor(
            item = SavedCharacter(name = "", prompt = ""),
            onSave = { created ->
                app.characterLibrary.save(created)
                cast = (cast + created.id).distinct()
                creatingRole = false
            },
            dismiss = { creatingRole = false },
        )
    }
}

private data class LetterPalettePreset(
    val label: String,
    val textColor: Long?,
    val fillColor: Long?,
    val strokeColor: Long?,
    val swatch: Color,
)

private val LETTER_PALETTES = listOf(
    LetterPalettePreset("经典", null, null, null, Color.White),
    LetterPalettePreset("暗黑", 0xFFFFFFFF, 0xFF18181B, 0xFF18181B, Color(0xFF18181B)),
    LetterPalettePreset("红字", 0xFFC62828, 0xFFFFFFFF, 0xFFC62828, Color(0xFFC62828)),
    LetterPalettePreset("暖黄", 0xFF2D241E, 0xFFFFF8DC, 0xFF2D241E, Color(0xFFFFF3C4)),
    LetterPalettePreset("白字黑边", 0xFFFFFFFF, null, 0xFF111111, Color(0xFF424242)),
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LetteringDockedPanel(
    page: ComicPage,
    editing: Letter?,
    showLayers: Boolean,
    onDraftChange: (Letter?) -> Unit,
    onSelectLayer: (Letter) -> Unit,
    onNewLayer: () -> Unit,
    onToggleLayers: (Boolean) -> Unit,
    onDeleteLayer: (Letter) -> Unit,
    onCommit: (Letter) -> Unit,
    onClose: () -> Unit,
) {
    val existing = editing != null && page.letters.any { it.id == editing.id }
    val initial = remember(editing?.id) { editing }
    var draft by rememberSaveable(editing?.id, stateSaver = LetterSaver) {
        mutableStateOf(editing ?: Letter(""))
    }
    var styleExpanded by rememberSaveable(editing?.id) { mutableStateOf(false) }
    var discardConfirm by rememberSaveable(editing?.id) { mutableStateOf(false) }

    LaunchedEffect(editing?.id) {
        if (editing != null) {
            draft = editing
            onDraftChange(editing)
        } else {
            onDraftChange(null)
        }
    }

    LaunchedEffect(editing?.id, editing?.x, editing?.y) {
        if (editing != null && draft.id == editing.id && (draft.x != editing.x || draft.y != editing.y)) {
            val moved = draft.copy(x = editing.x, y = editing.y)
            draft = moved
            onDraftChange(moved)
        }
    }

    fun updateDraft(next: Letter) {
        draft = next
        onDraftChange(next)
    }

    val hasUnsavedChanges = !showLayers && editing != null && initial != null && (
        if (existing) draft != initial
        else draft.text.isNotBlank() || draft.speaker.isNotBlank() ||
            draft.kind != initial.kind || draft.vertical != initial.vertical ||
            draft.boxStyle != initial.boxStyle || draft.rotationDeg != initial.rotationDeg
    )

    fun requestClose() {
        if (hasUnsavedChanges) discardConfirm = true else onClose()
    }

    Surface(
        tonalElevation = 4.dp,
        shadowElevation = 8.dp,
        shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
        modifier = Modifier.fillMaxWidth().imePadding(),
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp)) {
            // Pinned top header stays reachable even when soft keyboard is expanded!
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (page.letters.isNotEmpty()) {
                    FilterChip(
                        selected = showLayers,
                        onClick = { onToggleLayers(!showLayers) },
                        label = { Text("图层 (${page.letters.size})") },
                        modifier = Modifier.testTag("comic-layers-toggle"),
                    )
                }
                Text(
                    when {
                        showLayers -> "本页排字"
                        existing -> "编辑文字"
                        else -> "添加文字"
                    },
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!showLayers && existing) {
                    IconButton(onClick = { onDeleteLayer(editing!!) }) {
                        Icon(Icons.Outlined.Delete, "删除文字", tint = MaterialTheme.colorScheme.error)
                    }
                }
                TextButton(onClick = ::requestClose) { Text("取消") }
                if (!showLayers) {
                    Button(
                        onClick = { onCommit(draft.copy(text = draft.text.trim())) },
                        enabled = draft.text.isNotBlank(),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                    ) { Text("完成") }
                } else {
                    FilledTonalButton(
                        onClick = onNewLayer,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        Icon(Icons.Outlined.Add, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("添加文字")
                    }
                }
            }

            HorizontalDivider(Modifier.padding(vertical = 6.dp))

            if (showLayers) {
                Column(
                    Modifier.fillMaxWidth().heightIn(max = 260.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (page.letters.isEmpty()) {
                        Text(
                            "本页还没有本地排字，点击右上角「添加文字」开始排版。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 12.dp),
                        )
                    } else {
                        page.letters.forEachIndexed { i, item ->
                            Surface(
                                onClick = { onSelectLayer(item) },
                                shape = MaterialTheme.shapes.medium,
                                color = MaterialTheme.colorScheme.surfaceContainer,
                                modifier = Modifier.fillMaxWidth().testTag("comic-layer-row-${item.id}"),
                            ) {
                                Row(
                                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text("${i + 1}", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                                    AssistChip(
                                        onClick = { onSelectLayer(item) },
                                        label = { Text(item.kind.title + if (item.vertical) "·竖" else "") },
                                    )
                                    Text(
                                        item.text.replace("\n", " "),
                                        modifier = Modifier.weight(1f),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                    IconButton(onClick = { onDeleteLayer(item) }) {
                                        Icon(Icons.Outlined.Delete, "删除文字", Modifier.size(18.dp))
                                    }
                                }
                            }
                        }
                    }
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp).horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    LetterKind.entries.forEach { kind ->
                        FilterChip(
                            selected = draft.kind == kind,
                            onClick = { updateDraft(draft.copy(kind = kind, boxStyle = null)) },
                            label = { Text(kind.title) },
                            modifier = Modifier.testTag("comic-kind-${kind.name}"),
                        )
                    }
                }
                Column(
                    Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    OutlinedTextField(
                        value = draft.text,
                        onValueChange = { text ->
                            if (text.length <= 120 && text.lines().size <= 6) updateDraft(draft.copy(text = text))
                        },
                        modifier = Modifier.fillMaxWidth().testTag("comic-text"),
                        label = { Text("文字（${draft.text.length}/120 · ${draft.text.lines().size}/6行）") },
                        minLines = 1,
                        maxLines = 3,
                    )

                    val shape = remember(
                        draft.text, draft.kind, draft.size, draft.tail,
                        draft.vertical, draft.boxStyle, draft.rotationDeg,
                        draft.textColor, draft.fillColor, draft.strokeColor,
                    ) {
                        LetterShape(draft.copy(text = draft.text.ifBlank { draft.kind.title }))
                    }
                    val range = .024f.. .075f
                    fun resize(size: Float) { updateDraft(draft.copy(size = size.coerceIn(range))) }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text("字号  ${shape.fontPixels} px", style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
                        FilterChip(
                            selected = draft.vertical,
                            onClick = { updateDraft(draft.copy(vertical = !draft.vertical)) },
                            label = { Text("竖排") },
                            leadingIcon = if (draft.vertical) {
                                { Icon(Icons.Outlined.Check, null, Modifier.size(16.dp)) }
                            } else null,
                            modifier = Modifier.testTag("comic-vertical"),
                        )
                        val customShape = draft.boxStyle?.takeIf { it != draft.kind.defaultShape }
                        TextButton(onClick = { styleExpanded = !styleExpanded }) {
                            Text(
                                when {
                                    styleExpanded -> "收起样式"
                                    customShape != null -> "更多样式·${customShape.label}"
                                    else -> "更多样式"
                                },
                            )
                            Icon(
                                if (styleExpanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                                null,
                                Modifier.size(18.dp),
                            )
                        }
                    }

                    LetterPreview(shape)

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton({ resize(draft.size - .002f) }, enabled = draft.size > range.start) {
                            Icon(Icons.Outlined.Remove, "减小字号")
                        }
                        Slider(
                            value = draft.size,
                            onValueChange = ::resize,
                            modifier = Modifier.weight(1f).testTag("comic-font-size"),
                            valueRange = range,
                        )
                        IconButton({ resize(draft.size + .002f) }, enabled = draft.size < range.endInclusive) {
                            Icon(Icons.Outlined.Add, "增大字号")
                        }
                    }

                    if (draft.supportsTail) {
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Tail.entries.forEach { direction ->
                                FilterChip(
                                    selected = draft.tail == direction,
                                    onClick = { updateDraft(draft.copy(tail = direction)) },
                                    label = { Text(direction.title) },
                                )
                            }
                        }
                        OutlinedTextField(
                            value = draft.speaker,
                            onValueChange = { updateDraft(draft.copy(speaker = it.take(80))) },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            label = { Text("说话人（可选）") },
                        )
                    }

                    AnimatedVisibility(visible = styleExpanded) {
                        Column(
                            Modifier.fillMaxWidth().padding(top = 4.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text("气泡形状", style = MaterialTheme.typography.labelMedium)
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                val activeCustomShape = draft.boxStyle?.takeIf { it != draft.kind.defaultShape }
                                FilterChip(
                                    selected = activeCustomShape == null,
                                    onClick = { updateDraft(draft.copy(boxStyle = null)) },
                                    label = { Text("默认（${draft.kind.defaultShape.label}）") },
                                    modifier = Modifier.testTag("comic-shape-default"),
                                )
                                BubbleShape.entries.forEach { box ->
                                    FilterChip(
                                        selected = activeCustomShape == box,
                                        onClick = {
                                            updateDraft(
                                                draft.copy(boxStyle = box.takeUnless { it == draft.kind.defaultShape }),
                                            )
                                        },
                                        label = { Text(box.label) },
                                        modifier = Modifier.testTag("comic-shape-${box.name}"),
                                    )
                                }
                            }

                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("旋转角度 ${draft.rotationDeg.roundToInt()}°", style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f))
                                if (kotlin.math.abs(draft.rotationDeg) >= 0.5f) {
                                    TextButton(onClick = { updateDraft(draft.copy(rotationDeg = 0f)) }) { Text("归零") }
                                }
                            }
                            Slider(
                                value = draft.rotationDeg.coerceIn(-45f, 45f),
                                onValueChange = { updateDraft(draft.copy(rotationDeg = it.roundToInt().toFloat())) },
                                valueRange = -45f..45f,
                                modifier = Modifier.fillMaxWidth().testTag("comic-rotation"),
                            )

                            Text("配色预设", style = MaterialTheme.typography.labelMedium)
                            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                LETTER_PALETTES.forEach { preset ->
                                    val active = draft.textColor == preset.textColor &&
                                        draft.fillColor == preset.fillColor &&
                                        draft.strokeColor == preset.strokeColor
                                    FilterChip(
                                        selected = active,
                                        onClick = {
                                            updateDraft(
                                                draft.copy(
                                                    textColor = preset.textColor,
                                                    fillColor = preset.fillColor,
                                                    strokeColor = preset.strokeColor,
                                                ),
                                            )
                                        },
                                        leadingIcon = {
                                            Box(
                                                Modifier.size(14.dp).clip(CircleShape)
                                                    .background(preset.swatch)
                                                    .border(1.dp, MaterialTheme.colorScheme.outline, CircleShape),
                                            )
                                        },
                                        label = { Text(preset.label) },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (discardConfirm) {
        AlertDialog(
            onDismissRequest = { discardConfirm = false },
            title = { Text("放弃未保存的文字修改？") },
            text = { Text("当前文字编辑尚未保存，离开后将丢失本次输入。") },
            confirmButton = {
                TextButton({
                    discardConfirm = false
                    onClose()
                }) { Text("放弃", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton({ discardConfirm = false }) { Text("继续编辑") }
            },
        )
    }
}

private enum class ComicGenBackend(val label: String, val naiModel: ImageModel?) {
    V5_FULL("V5 Full", ImageModel.V5_FULL),
    V5_CURATED("V5 Curated", ImageModel.V5_CURATED),
    V4_5_FULL("V4.5 Full", ImageModel.V4_5_FULL),
    V4_5_CURATED("V4.5 Curated", ImageModel.V4_5_CURATED),
    OPENAI("OpenAI", null),
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun RenderSheet(
    book: ComicBook,
    page: ComicPage,
    generator: GenerateViewModel,
    connected: Boolean,
    close: () -> Unit,
) {
    val app = LocalAppContainer.current
    val store = app.comicStore
    val library by app.characterLibrary.entries.collectAsStateWithLifecycle()
    val draft by generator.state.collectAsStateWithLifecycle()
    val openAiDraft by app.openAiImageViewModel.state.collectAsStateWithLifecycle()
    val openAiHasKey by app.openAiImageSettings.hasKey.collectAsStateWithLifecycle()
    val busy by store.rendering.collectAsStateWithLifecycle()
    val sfw by app.settingsStore.sfwMode.collectAsStateWithLifecycle()
    val account = remember(connected) { generator.artistLabAccount() }

    val initialBackend = remember(draft.params.model) {
        when (draft.params.model) {
            ImageModel.V5_CURATED -> ComicGenBackend.V5_CURATED
            ImageModel.V4_5_FULL -> ComicGenBackend.V4_5_FULL
            ImageModel.V4_5_CURATED -> ComicGenBackend.V4_5_CURATED
            else -> ComicGenBackend.V5_FULL
        }
    }
    var backend by rememberSaveable(page.id) { mutableStateOf(initialBackend) }
    var baked by rememberSaveable(page.id) { mutableStateOf(false) }

    val blankDrawable = remember(page) { page.blankDrawablePanelIndices() }
    // -1 means batch fill all blank drawable panels; >= 0 means single panel index
    var selectedPanel by rememberSaveable(page.id) {
        mutableIntStateOf(
            when {
                page.isWholePage -> 0
                blankDrawable.size > 1 -> -1
                blankDrawable.size == 1 -> blankDrawable.first()
                else -> page.layout.panels.indices.firstOrNull { page.hasPanelScene(it) } ?: 0
            },
        )
    }

    val isV5 = backend == ComicGenBackend.V5_FULL || backend == ComicGenBackend.V5_CURATED
    val isOpenAi = backend == ComicGenBackend.OPENAI
    val effectiveBaked = page.isWholePage && isV5 && baked

    val autoPrompt = remember(page, book.style, effectiveBaked, selectedPanel) {
        runCatching {
            if (page.isWholePage) page.prompt(book.style, effectiveBaked)
            else if (selectedPanel >= 0) page.panelPrompt(book.style, selectedPanel)
            else ""
        }.getOrDefault("")
    }
    var editablePrompt by remember(autoPrompt) { mutableStateOf(autoPrompt) }

    val panelTargets = remember(page, selectedPanel, blankDrawable) {
        if (page.isWholePage) emptyList()
        else if (selectedPanel < 0) blankDrawable
        else listOf(selectedPanel)
    }

    fun buildNovelAiRequest(promptText: String): Result<GenerationRequest> = runCatching {
        val model = requireNotNull(backend.naiModel)
        val trimmed = promptText.trim()
        require(trimmed.isNotBlank()) { "提示词不能为空" }
        if (effectiveBaked) {
            val limit = if (model == ImageModel.V5_FULL) 750 else 374
            require(trimmed.substringAfter("\nText: ", "").length <= limit) { "本页文字超过 $limit 字符" }
        }
        val base = if (model == draft.params.model) draft.params else GenerationParams.defaultsFor(ModelCatalog.profileOf(model))
        val targetSize = if (page.isWholePage) ImageSizePreset(832, 1216) else base.size
        val params = base.copy(
            prompt = trimmed,
            negativePrompt = base.negativePrompt.ifBlank { "watermark, signature, page number, blurry" },
            undesiredContentPresetIndex = net.pocketnai.domain.prompt.NovelAiPromptPresets.NONE_INDEX,
            qualityTags = QualityTagsOption.NONE,
            characters = emptyList(),
            useCharacterCoordinates = false,
            sampleCount = 1,
            size = targetSize,
            outputSize = null,
            seedMode = SeedMode.RANDOM,
            baseSeed = 0,
        )
        val cast = page.cast.map { id -> requireNotNull(library.find { it.id == id }) { "本页有已失效角色" } }
        val req = generator.comicRequest(params, cast)
        if (page.isWholePage && isV5) {
            require(net.pocketnai.domain.prompt.NovelAiTextPrompt.appendAutomatic(trimmed, req.params.characters, false) == trimmed) {
                "请将引号内的台词移到排字中"
            }
        }
        require(!SfwPolicy.blocks(sfw, req.params)) { SfwPolicy.BLOCK_MESSAGE }
        require(req.references.all { app.fileStore.exists(it.relativePath) }) { "角色参考图已失效" }
        req
    }

    val singleRequestResult = remember(page, editablePrompt, backend, effectiveBaked, library, draft.params, sfw, openAiHasKey) {
        when {
            isOpenAi -> runCatching {
                require(openAiHasKey) { "请先在设置 → 生图服务中配置 OpenAI API 密钥" }
                if (page.isWholePage || selectedPanel >= 0) {
                    require(editablePrompt.isNotBlank()) { "请填写分镜描述" }
                    require(!SfwPolicy.blocks(sfw, editablePrompt)) { SfwPolicy.BLOCK_MESSAGE }
                } else {
                    require(panelTargets.isNotEmpty()) { "没有带分镜的空白格" }
                    panelTargets.forEach { idx ->
                        val p = page.panelPrompt(book.style, idx)
                        require(!SfwPolicy.blocks(sfw, p)) { SfwPolicy.BLOCK_MESSAGE }
                    }
                }
                null as GenerationRequest?
            }
            page.isWholePage || selectedPanel >= 0 -> buildNovelAiRequest(editablePrompt)
            else -> runCatching {
                require(panelTargets.isNotEmpty()) { "没有带分镜的空白格" }
                buildNovelAiRequest(page.panelPrompt(book.style, panelTargets.first())).getOrThrow()
            }
        }
    }

    val singleRequest = singleRequestResult.getOrNull()
    val quote by produceState<String?>(null, singleRequest, isOpenAi, draft.balanceState, panelTargets.size) {
        value = when {
            isOpenAi -> "OpenAI 按用量计费"
            singleRequest == null -> null
            else -> {
                val baseLabel = generator.quoteForChat(singleRequest.params, singleRequest.references).label
                if (!page.isWholePage && panelTargets.size > 1) "$baseLabel × ${panelTargets.size} 格" else baseLabel
            }
        }
    }

    val generationCount = if (page.isWholePage) 1 else panelTargets.size.coerceAtLeast(1)
    val saveLabel = if (page.isWholePage) "生成 1 张" else "生成 $generationCount 格"
    val providerReady = if (isOpenAi) openAiHasKey else (connected && account != null)
    val ready = providerReady && singleRequestResult.isSuccess && quote != null && busy == null &&
        !draft.inFlight && !draft.artistLabActive && !draft.externalGenerationActive && !draft.referenceBusy &&
        (if (page.isWholePage) page.hasScene else panelTargets.isNotEmpty())

    SettingsEditorSheet(
        title = if (page.isWholePage) "生成本页" else "生成分格",
        icon = Icons.Outlined.AutoAwesome,
        onDismiss = close,
        saveLabel = saveLabel,
        saveEnabled = ready,
        onSave = {
            if (!ready) return@SettingsEditorSheet false
            val openAiParams = openAiDraft.draft.params
            val openAiModel = openAiParams.model
            val openAiSize = openAiParams.size.takeIf { it != "auto" } ?: "1024x1536"
            val openAiQuality = openAiParams.quality
            if (page.isWholePage) {
                if (isOpenAi) {
                    val promptToSend = editablePrompt.trim()
                    store.render(book, page, baked = false) {
                        app.generateOpenAiForComic(promptToSend, openAiModel, openAiSize, openAiQuality)
                    }
                } else {
                    val req = buildNovelAiRequest(editablePrompt).getOrNull() ?: return@SettingsEditorSheet false
                    val acct = account ?: return@SettingsEditorSheet false
                    store.render(book, page, effectiveBaked) { generator.generateForComic(req, acct) }
                }
            } else {
                val targets = panelTargets
                if (targets.size == 1) {
                    val idx = targets.single()
                    val promptToSend = editablePrompt.trim()
                    if (isOpenAi) {
                        store.renderPanel(book, page, idx) {
                            app.generateOpenAiForComic(promptToSend, openAiModel, openAiSize, openAiQuality)
                        }
                    } else {
                        val req = buildNovelAiRequest(promptToSend).getOrNull() ?: return@SettingsEditorSheet false
                        val acct = account ?: return@SettingsEditorSheet false
                        store.renderPanel(book, page, idx) { generator.generateForComic(req, acct) }
                    }
                } else {
                    store.renderPanels(book, page, targets) { idx ->
                        val p = page.panelPrompt(book.style, idx)
                        if (isOpenAi) {
                            app.generateOpenAiForComic(p, openAiModel, openAiSize, openAiQuality)
                        } else {
                            val req = buildNovelAiRequest(p).getOrThrow()
                            val acct = checkNotNull(account) { "请先连接 NovelAI" }
                            generator.generateForComic(req, acct)
                        }
                    }
                }
            }
            true
        },
    ) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            ComicGenBackend.entries.forEach { choice ->
                FilterChip(
                    selected = backend == choice,
                    onClick = { backend = choice },
                    label = { Text(choice.label) },
                )
            }
        }

        if (!page.isWholePage) {
            Text("选择要生成的分格", style = MaterialTheme.typography.labelLarge)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (blankDrawable.size > 1) {
                    FilterChip(
                        selected = selectedPanel == -1,
                        onClick = { selectedPanel = -1 },
                        label = { Text("补齐空白格 (${blankDrawable.size})") },
                    )
                }
                page.layout.panels.indices.forEach { i ->
                    val hasArt = page.pictures.getOrNull(i)?.isNotBlank() == true
                    val hasScene = page.hasPanelScene(i)
                    FilterChip(
                        selected = selectedPanel == i,
                        onClick = { selectedPanel = i },
                        enabled = hasScene,
                        label = { Text("第 ${i + 1} 格·" + if (!hasScene) "无脚本" else if (hasArt) "重画" else "空白") },
                    )
                }
            }
        }

        if (page.isWholePage && isV5 && page.letters.isNotEmpty()) {
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                listOf("本地排字", "V5 出字").forEachIndexed { i, label ->
                    SegmentedButton(
                        selected = baked == (i == 1),
                        onClick = { baked = i == 1 },
                        shape = SegmentedButtonDefaults.itemShape(i, 2),
                    ) { Text(label) }
                }
            }
        }

        val summarySize = when {
            isOpenAi -> openAiDraft.draft.params.size.takeIf { it != "auto" } ?: "1024x1536"
            page.isWholePage -> "832 × 1216"
            else -> "${draft.params.size.width} × ${draft.params.size.height}"
        }
        val statusNote = when {
            isOpenAi && !openAiHasKey -> "未配置 OpenAI 密钥"
            !isOpenAi && !connected -> "未连接 NovelAI"
            else -> null
        }
        Text(
            listOfNotNull(summarySize, quote, statusNote).joinToString(" · "),
            style = MaterialTheme.typography.titleSmall,
        )

        if (!isOpenAi && page.cast.isNotEmpty()) {
            Text(
                page.cast.mapNotNull { id -> library.find { it.id == id }?.name }.joinToString("、") +
                    " · ${singleRequest?.references?.size ?: 0} Precise",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        singleRequestResult.exceptionOrNull()?.let {
            Text(it.message.orEmpty(), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }

        if (page.isWholePage || selectedPanel >= 0) {
            OutlinedTextField(
                value = editablePrompt,
                onValueChange = { editablePrompt = it },
                modifier = Modifier.fillMaxWidth().testTag("comic-render-prompt"),
                label = { Text("发送前提示词（可直接微调）") },
                minLines = 3,
                maxLines = 8,
            )
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("即将依次生成以下空白格（每完成一格立即保存）：", style = MaterialTheme.typography.labelMedium)
                panelTargets.forEach { idx ->
                    Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerLow, modifier = Modifier.fillMaxWidth()) {
                        Text(
                            "第 ${idx + 1} 格：${page.scenes.getOrElse(idx) { "" }.trim()}",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(10.dp),
                        )
                    }
                }
            }
        }
    }
}
