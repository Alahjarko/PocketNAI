package net.pocketnai.ui.generate

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import net.pocketnai.data.settings.SavedCharacter
import net.pocketnai.domain.model.ReferenceImage
import net.pocketnai.ui.LocalAppContainer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun CharacterLibrary(
    entries: List<SavedCharacter>,
    directors: List<ReferenceImage>,
    canAdd: Boolean,
    onPick: (SavedCharacter) -> Unit,
    onSave: (SavedCharacter) -> Unit,
    onDelete: (SavedCharacter) -> Unit,
) {
    var editing by remember { mutableStateOf<SavedCharacter?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("已保存 · ${entries.size}", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
        TextButton(onClick = { editing = SavedCharacter("", "") }) { Text("新建角色") }
    }
    if (entries.isEmpty()) {
        Text("在下方添加独立角色，点书签即可保存角色特征与排除词。", style = MaterialTheme.typography.bodyMedium)
    } else {
        if (entries.size > 4 || query.isNotEmpty()) {
            OutlinedTextField(query, { query = it }, label = { Text("搜索角色") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        }
        val shown = entries.filter { it.name.contains(query.trim(), ignoreCase = true) }
        if (shown.isEmpty()) Text("未找到角色")
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(shown, key = { it.id }) { item ->
                Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = RoundedCornerShape(18.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { onPick(item) }, enabled = canAdd) {
                            CharacterAvatar(item.photo, Modifier.size(40.dp))
                            Column(Modifier.padding(start = 8.dp).widthIn(max = 132.dp)) {
                                Text(item.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(if (item.photo?.precise == true) "＋ 角色和 Precise" else "＋ 添加角色",
                                    style = MaterialTheme.typography.labelSmall)
                            }
                        }
                        IconButton(onClick = { editing = item }) {
                            Icon(Icons.Outlined.Edit, "编辑${item.name}", Modifier.size(18.dp))
                        }
                    }
                }
            }
        }
        if (!canAdd) Text("已达当前模型的角色上限", style = MaterialTheme.typography.bodySmall)
    }
    editing?.let { item ->
        CharacterEditor(
            item = item,
            directors = directors,
            onSave = onSave,
            onDelete = onDelete.takeIf { entries.any { it.id == item.id } },
            dismiss = { editing = null },
        )
    }
}

@Composable
internal fun CharacterEditor(
    item: SavedCharacter,
    onSave: (SavedCharacter) -> Unit,
    onDelete: ((SavedCharacter) -> Unit)? = null,
    directors: List<ReferenceImage> = emptyList(),
    dismiss: () -> Unit,
) {
    var name by rememberSaveable(item.id) { mutableStateOf(item.name) }
    var prompt by rememberSaveable(item.id) { mutableStateOf(item.prompt) }
    var negative by rememberSaveable(item.id) { mutableStateOf(item.negativePrompt) }
    var photo by remember(item.id) { mutableStateOf(item.photo) }
    var busy by remember { mutableStateOf(false) }
    var deleting by rememberSaveable(item.id) { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(if (deleting) "从角色库移除「${item.name}」？" else if (onDelete == null) "保存到角色库" else "编辑角色") },
        text = {
            if (deleting) Text("已添加到画面中的角色不会受影响。")
            else Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                CharacterPhotoPicker(photo, directors, { photo = it }, busy, { busy = it })
                OutlinedTextField(name, { name = it }, label = { Text("角色名") }, singleLine = true)
                OutlinedTextField(prompt, { prompt = it }, label = { Text("角色特征") }, maxLines = 5)
                OutlinedTextField(negative, { negative = it }, label = { Text("角色排除词") }, maxLines = 4)
                if (onDelete != null) TextButton(onClick = { deleting = true }) {
                    Text("从角色库移除", color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !busy && (deleting || name.isNotBlank() && prompt.isNotBlank()),
                onClick = {
                    if (deleting) onDelete?.invoke(item)
                    else onSave(item.copy(name = name, prompt = prompt, negativePrompt = negative, photo = photo))
                    dismiss()
                },
            ) { Text(if (deleting) "确认移除" else "保存") }
        },
        dismissButton = { TextButton(onClick = { if (deleting) deleting = false else dismiss() }) { Text("取消") } },
    )
}

@Composable
internal fun rememberCharacterPick(viewModel: GenerateViewModel, onApplied: () -> Unit = {}): (SavedCharacter) -> Unit {
    val files = LocalAppContainer.current.fileStore
    val scope = rememberCoroutineScope()
    var checking by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<Pair<SavedCharacter, String>?>(null) }
    problem?.let { (item, message) ->
        AlertDialog(
            onDismissRequest = { problem = null },
            title = { Text("无法带入参考图") },
            text = { Text("$message。保留已有参考，只添加「${item.name}」的提示词？") },
            confirmButton = {
                TextButton(onClick = {
                    problem = null
                    if (viewModel.addSavedCharacter(item.copy(photo = null)) == null) onApplied()
                }) { Text("仅添加提示词") }
            },
            dismissButton = { TextButton(onClick = { problem = null }) { Text("取消") } },
        )
    }
    return { item ->
        if (!checking) {
            checking = true
            scope.launch(Dispatchers.Main.immediate) {
                try {
                    val photo = item.photo?.takeIf { it.precise }
                    val missing = photo != null && withContext(Dispatchers.IO) {
                        !files.resolve(photo.image.relativePath).isFile
                    }
                    val error = if (missing) "本地参考图已丢失" else viewModel.addSavedCharacter(item)
                    if (error == null) onApplied()
                    else if (photo != null) problem = item to error
                } finally { checking = false }
            }
        }
    }
}
