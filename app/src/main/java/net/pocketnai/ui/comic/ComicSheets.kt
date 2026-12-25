package net.pocketnai.ui.comic

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import net.pocketnai.domain.comic.*
import net.pocketnai.domain.model.*
import net.pocketnai.domain.safety.SfwPolicy
import net.pocketnai.ui.LocalAppContainer
import net.pocketnai.ui.generate.CharacterAvatar
import net.pocketnai.ui.generate.GenerateViewModel
import net.pocketnai.ui.settings.SettingsEditorSheet

@Composable
internal fun ComicLayoutPicker(selected: Layout, enabled: Boolean = true, select: (Layout) -> Unit) {
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Layout.nativeChoices.forEach { layout ->
            FilterChip(selected == layout, { if (layout != selected) select(layout) }, { Text(layout.title) },
                enabled = enabled, modifier = Modifier.testTag("comic-layout-${layout.name}"))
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

@Composable
internal fun ScriptSheet(book: ComicBook, page: ComicPage, close: () -> Unit, save: (ComicBook) -> Unit) {
    var style by rememberSaveable(book.id, page.id) { mutableStateOf(book.style) }
    var script by rememberSaveable(book.id, page.id, stateSaver = ComicPageSaver) { mutableStateOf(page) }
    var freeText by rememberSaveable(book.id, page.id) { mutableStateOf<String?>(null) }
    val hasUnsavedChanges = style != book.style || script != page
    SettingsEditorSheet("分镜", Icons.Outlined.Dashboard, close, onSave = {
        save(book.copy(style = style).edit(script))
        true
    }, hasUnsavedChanges = hasUnsavedChanges, discardMessage = "当前分镜编辑尚未保存，离开后将丢失本次输入。") {
        ComicLayoutPicker(script.layout) { layout ->
            script = script.switchLayout(layout)
            freeText = null
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("从右向左读", Modifier.weight(1f))
            Switch(script.rightToLeft, { script = script.copy(rightToLeft = it) })
        }
        OutlinedTextField(style, { style = it }, Modifier.fillMaxWidth(),
            label = { Text("全书画风与设定") }, minLines = 2)
        if (script.layout == Layout.Free) {
            OutlinedTextField(script.composition, { script = script.copy(composition = it) },
                Modifier.fillMaxWidth().testTag("comic-composition"), label = { Text("页面构图") }, minLines = 2)
            OutlinedTextField(freeText ?: script.scenes.joinToString("\n").trimEnd('\n'), { text ->
                freeText = text
                script = script.copy(scenes = text.lines())
            }, Modifier.fillMaxWidth().testTag("comic-script"), label = { Text("分镜脚本") }, minLines = 4)
        } else script.layout.panels.indices.forEach { i ->
            val label = when (script.layout) {
                Layout.Free, Layout.Single -> "整页画面"
                Layout.Pair -> listOf("上格", "下格")[i]
                Layout.Strip -> listOf("上格", "中格", "下格")[i]
                Layout.Grid -> listOf("左上", "右上", "左下", "右下")[i]
            }
            OutlinedTextField(script.scenes[i], { text ->
                script = script.copy(scenes = script.scenes.toMutableList().apply { set(i, text) })
            }, Modifier.fillMaxWidth().testTag("scene-$i"), label = { Text(label) }, minLines = 2)
        }
    }
}

private val StringListSaver = listSaver<List<String>, String>(
    save = { it },
    restore = { it },
)

@Composable
internal fun CastSheet(page: ComicPage, close: () -> Unit, save: (ComicPage) -> Unit) {
    val library by LocalAppContainer.current.characterLibrary.entries.collectAsStateWithLifecycle()
    var cast by rememberSaveable(page.id, stateSaver = StringListSaver) { mutableStateOf(page.cast) }
    val hasUnsavedChanges = cast != page.cast
    SettingsEditorSheet("本页角色", Icons.Outlined.People, close, onSave = {
        save(page.copy(cast = cast))
        true
    }, hasUnsavedChanges = hasUnsavedChanges, discardMessage = "当前角色勾选尚未保存，离开后将放弃本次修改。") {
        if (library.isEmpty()) Text("角色库为空")
        library.forEach { role ->
            val selected = role.id in cast
            Surface(onClick = { cast = if (selected) cast - role.id else cast + role.id },
                shape = MaterialTheme.shapes.large, color = if (selected) MaterialTheme.colorScheme.secondaryContainer
                else MaterialTheme.colorScheme.surfaceContainer) {
                Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)) {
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
}

@Composable
internal fun LetterDialog(initial: Letter, existing: Boolean, close: () -> Unit, save: (Letter?) -> Unit) {
    var letter by rememberSaveable(initial.id, stateSaver = LetterSaver) { mutableStateOf(initial) }
    var discardConfirm by rememberSaveable(initial.id) { mutableStateOf(false) }
    val hasSpeaker = letter.kind == LetterKind.Speech || letter.kind == LetterKind.Thought
    val hasUnsavedChanges = if (existing) {
        letter != initial
    } else {
        letter.text.isNotBlank() || letter.speaker.isNotBlank() ||
            letter.kind != initial.kind || letter.size != initial.size || letter.tail != initial.tail
    }
    fun requestClose() {
        if (hasUnsavedChanges) discardConfirm = true else close()
    }
    AlertDialog(
        onDismissRequest = ::requestClose,
        properties = DialogProperties(dismissOnClickOutside = !hasUnsavedChanges),
        title = { Text(if (existing) "编辑文字" else "添加文字") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.verticalScroll(rememberScrollState())) {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    LetterKind.entries.forEach { kind ->
                        FilterChip(letter.kind == kind, { letter = letter.copy(kind = kind) },
                            label = { Text(kind.title) })
                    }
                }
                OutlinedTextField(letter.text, { text -> if (text.length <= 120 && text.lines().size <= 6)
                    letter = letter.copy(text = text) }, Modifier.fillMaxWidth().testTag("comic-text"),
                    label = { Text("文字") }, minLines = 2, maxLines = 6)
                val shape = remember(letter.text, letter.kind, letter.size, letter.tail) {
                    LetterShape(letter.copy(text = letter.text.ifBlank { letter.kind.title }))
                }
                val range = .024f.. .075f
                fun resize(size: Float) { letter = letter.copy(size = size.coerceIn(range)) }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("字号  ${shape.fontPixels} px", style = MaterialTheme.typography.labelLarge,
                        modifier = Modifier.weight(1f))
                    if (existing) IconButton({ save(null) }) { Icon(Icons.Outlined.Delete, "删除文字") }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton({ resize(letter.size - .002f) }, enabled = letter.size > range.start) {
                        Icon(Icons.Outlined.Remove, "减小字号")
                    }
                    Slider(letter.size, { resize(it) }, Modifier.weight(1f).testTag("comic-font-size"), valueRange = range)
                    IconButton({ resize(letter.size + .002f) }, enabled = letter.size < range.endInclusive) {
                        Icon(Icons.Outlined.Add, "增大字号")
                    }
                }
                LetterPreview(shape)
                if (hasSpeaker) Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Tail.entries.forEach { direction ->
                        FilterChip(letter.tail == direction, { letter = letter.copy(tail = direction) }, label = { Text(direction.title) })
                    }
                }
                if (hasSpeaker) OutlinedTextField(letter.speaker, { letter = letter.copy(speaker = it) },
                    Modifier.fillMaxWidth(), singleLine = true, label = { Text("说话人") })
            }
        },
        confirmButton = { TextButton({ save(letter.copy(text = letter.text.trim())) }, enabled = letter.text.isNotBlank()) { Text("完成") } },
        dismissButton = { TextButton(::requestClose) { Text("取消") } })
    if (discardConfirm) {
        AlertDialog(
            onDismissRequest = { discardConfirm = false },
            title = { Text("放弃未保存的文字修改？") },
            text = { Text("当前文字编辑尚未保存，离开后将丢失本次输入。") },
            confirmButton = {
                TextButton({
                    discardConfirm = false
                    close()
                }) { Text("放弃", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton({ discardConfirm = false }) { Text("继续编辑") }
            },
        )
    }
}

@Composable
internal fun RenderSheet(
    book: ComicBook, page: ComicPage, generator: GenerateViewModel, connected: Boolean, close: () -> Unit,
) {
    val app = LocalAppContainer.current
    val store = app.comicStore
    val library by app.characterLibrary.entries.collectAsStateWithLifecycle()
    val draft by generator.state.collectAsStateWithLifecycle()
    val busy by store.rendering.collectAsStateWithLifecycle()
    val sfw by app.settingsStore.sfwMode.collectAsStateWithLifecycle()
    val account = remember(connected) { generator.artistLabAccount() }
    var model by remember { mutableStateOf(if (draft.params.model == ImageModel.V5_CURATED) ImageModel.V5_CURATED else ImageModel.V5_FULL) }
    var baked by remember { mutableStateOf(false) }
    val result = remember(page, book.style, library, model, baked, draft.params, sfw) {
        runCatching {
            val text = page.prompt(book.style, baked)
            val limit = if (model == ImageModel.V5_FULL) 750 else 374
            require(text.substringAfter("\nText: ", "").length <= limit) { "本页文字超过 $limit 字符" }
            val base = if (model == draft.params.model) draft.params else GenerationParams.defaultsFor(ModelCatalog.profileOf(model))
            val params = base.copy(prompt = text, negativePrompt = "watermark, signature, page number, blurry",
                undesiredContentPresetIndex = net.pocketnai.domain.prompt.NovelAiPromptPresets.NONE_INDEX,
                qualityTags = QualityTagsOption.NONE, characters = emptyList(), useCharacterCoordinates = false,
                sampleCount = 1, size = ImageSizePreset(832, 1216), outputSize = null, seedMode = SeedMode.RANDOM, baseSeed = 0)
            val cast = page.cast.map { id -> requireNotNull(library.find { it.id == id }) { "本页有已失效角色" } }
            val req = generator.comicRequest(params, cast)
            require(net.pocketnai.domain.prompt.NovelAiTextPrompt.appendAutomatic(
                text, req.params.characters, false) == text) { "请将引号内的台词移到排字中" }
            require(!SfwPolicy.blocks(sfw, req.params)) { SfwPolicy.BLOCK_MESSAGE }
            require(req.references.all { app.fileStore.exists(it.relativePath) }) { "角色参考图已失效" }
            req
        }
    }
    val request = result.getOrNull()
    val quote by produceState<String?>(null, request, draft.balanceState) {
        value = request?.let { generator.quoteForChat(it.params, it.references).label }
    }
    val ready = connected && account != null && request != null && quote != null && busy == null &&
        !draft.inFlight && !draft.artistLabActive && !draft.externalGenerationActive && !draft.referenceBusy && page.hasScene
    SettingsEditorSheet("生成本页", Icons.Outlined.AutoAwesome, close,
        saveLabel = "生成 1 张", saveEnabled = ready, onSave = {
            if (ready) {
                store.render(book, page, baked) { generator.generateForComic(request, account) }
                true
            } else false
        }) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(ImageModel.V5_FULL, ImageModel.V5_CURATED).forEach {
                FilterChip(model == it, { model = it }, { Text(it.shortDisplayName) })
            }
        }
        if (page.letters.isNotEmpty()) SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            listOf("本地排字", "V5 出字").forEachIndexed { i, label ->
                SegmentedButton(baked == (i == 1), { baked = i == 1 },
                    shape = SegmentedButtonDefaults.itemShape(i, 2)) { Text(label) }
            }
        }
        Text(listOfNotNull("832 × 1216", quote, if (!connected) "未连接 NovelAI" else null).joinToString(" · "),
            style = MaterialTheme.typography.titleSmall)
        if (page.cast.isNotEmpty()) Text(page.cast.mapNotNull { id -> library.find { it.id == id }?.name }.joinToString("、") +
            " · ${request?.references?.size ?: 0} Precise")
        result.exceptionOrNull()?.let { Text(it.message.orEmpty(), color = MaterialTheme.colorScheme.error) }
        if (request != null) androidx.compose.foundation.text.selection.SelectionContainer {
            Text(request.params.prompt, style = MaterialTheme.typography.bodyMedium)
        }
    }
}
