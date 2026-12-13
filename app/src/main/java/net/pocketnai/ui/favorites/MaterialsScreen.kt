package net.pocketnai.ui.favorites

import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import net.pocketnai.data.settings.CharacterLibraryStore
import net.pocketnai.data.settings.SavedCharacter
import net.pocketnai.domain.model.CharacterPrompt
import net.pocketnai.domain.model.PromptFavorite
import net.pocketnai.domain.model.PromptFavoriteKind
import net.pocketnai.domain.model.PromptTarget
import net.pocketnai.ui.LocalAppContainer
import net.pocketnai.ui.generate.CharacterEditor
import net.pocketnai.ui.generate.CharacterAvatar
import net.pocketnai.ui.generate.rememberCharacterPick
import net.pocketnai.ui.generate.GenerateViewModel
import net.pocketnai.ui.generate.applyFavorite

private enum class MaterialKind(val title: String, val favorite: PromptFavoriteKind?) {
    Characters("角色库", null), Prompts("提示词", PromptFavoriteKind.PROMPT), Tags("标签", PromptFavoriteKind.TAG),
}

@Composable
internal fun MaterialsScreen(
    generate: GenerateViewModel,
    openAi: Boolean,
    onUse: () -> Unit,
    library: CharacterLibraryStore = LocalAppContainer.current.characterLibrary,
) {
    val container = LocalAppContainer.current
    val favorites: PromptFavoritesViewModel = viewModel(factory = viewModelFactory {
        initializer { PromptFavoritesViewModel(container.promptFavoriteRepository) }
    })
    val state by favorites.state.collectAsStateWithLifecycle()
    val characters by library.entries.collectAsStateWithLifecycle()
    val draft by generate.state.collectAsStateWithLifecycle()
    var kind by rememberSaveable { mutableStateOf(MaterialKind.Characters) }
    var query by rememberSaveable { mutableStateOf("") }
    var editing by remember { mutableStateOf<SavedCharacter?>(null) }
    var editFavorite by remember { mutableStateOf<PromptFavorite?>(null) }
    var create by rememberSaveable { mutableStateOf(false) }
    var remove by remember { mutableStateOf<PromptFavorite?>(null) }
    val full = draft.params.characters.size >= CharacterPrompt.limitFor(draft.params.model)
    val keyword = query.trim()
    val pick = rememberCharacterPick(generate, onUse)

    Column(Modifier.fillMaxSize().imePadding().padding(horizontal = 16.dp)) {
        Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("素材", Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall)
            FilledTonalButton(onClick = {
                if (kind == MaterialKind.Characters) editing = SavedCharacter("", "") else create = true
            }) {
                Icon(Icons.Outlined.Add, null, Modifier.size(18.dp))
                Text("新建", Modifier.padding(start = 4.dp))
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MaterialKind.entries.forEach { tab ->
                FilterChip(selected = kind == tab, onClick = { kind = tab; query = "" },
                    label = { Text(tab.title) }, shape = RoundedCornerShape(24.dp), border = null,
                    colors = FilterChipDefaults.filterChipColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh))
            }
        }
        OutlinedTextField(
            query, { query = it }, singleLine = true, placeholder = { Text("搜索${kind.title}") },
            leadingIcon = { Icon(Icons.Outlined.Search, null) },
            trailingIcon = if (query.isEmpty()) null else ({ IconButton(onClick = { query = "" }) {
                Icon(Icons.Outlined.Close, "清除搜索")
            } }),
            modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp), shape = RoundedCornerShape(24.dp),
        )
        val hint = when {
            openAi -> "可在这里整理素材，切换到 NovelAI 后可直接用于生图。"
            kind == MaterialKind.Characters && full -> "当前模型的角色已满，仍可编辑角色库。"
            else -> null
        }
        if (hint != null) Text(hint, Modifier.padding(bottom = 10.dp), style = MaterialTheme.typography.bodySmall)
        state.notice?.let {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(it, Modifier.weight(1f))
                TextButton(onClick = favorites::dismissNotice) { Text("知道了") }
            }
        }
        AnimatedContent(kind, modifier = Modifier.weight(1f), label = "material kind") { selected ->
            val roles = characters.filter { it.name.contains(keyword, true) || it.prompt.contains(keyword, true) }
            val entries = state.favorites.filter { it.kind == selected.favorite &&
                (it.name.contains(keyword, true) || it.content.contains(keyword, true) || it.category.contains(keyword, true)) }
            val empty = if (selected == MaterialKind.Characters) roles.isEmpty() else entries.isEmpty()
            LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(bottom = 16.dp)) {
                if (empty) {
                    item {
                        Text(
                            when {
                                keyword.isNotEmpty() -> "没有找到匹配的素材"
                                selected == MaterialKind.Characters -> "点右上角新建角色，或从生成抽屉保存独立角色。"
                                else -> "在生成抽屉里收藏的${selected.title}也会显示在这里。"
                            }, Modifier.padding(vertical = 20.dp), color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else if (selected == MaterialKind.Characters) {
                    items(roles, key = { it.id }) { role ->
                        val action = if (role.photo?.precise == true) "带 Precise 添加" else "添加到画面"
                        MaterialRow(role.name, role.prompt, action, !openAi && !full,
                            avatar = { CharacterAvatar(role.photo, Modifier.size(46.dp), "${role.name}的头像") },
                            onEdit = { editing = role }, onApply = { pick(role) })
                    }
                } else {
                    items(entries, key = { it.id }) { item ->
                        val negative = item.target == PromptTarget.NEGATIVE
                        MaterialRow(
                            listOf(item.category, item.name).filter(String::isNotBlank).joinToString(" · "),
                            item.content, if (negative) "追加到负面" else "追加到正向",
                            !openAi && !(negative && draft.params.isMediumEffort),
                            onEdit = { editFavorite = item }, onRemove = { remove = item },
                            onApply = {
                                applyFavorite(item, replace = false, target = item.target, state = generate.state.value, viewModel = generate)
                                favorites.markUsed(item)
                                onUse()
                            },
                        )
                    }
                }
            }
        }
    }
    editing?.let { item ->
        CharacterEditor(item, library::save, library::delete.takeIf { characters.any { it.id == item.id } },
            directors = if (openAi) emptyList() else draft.directorReferences) { editing = null }
    }
    if (create || editFavorite != null) {
        val current = editFavorite
        CreateFavoriteDialog(
            kind = current?.kind ?: requireNotNull(kind.favorite), existing = current,
            onDismiss = { create = false; editFavorite = null },
            onConfirm = { name, content, category ->
                if (current == null) favorites.save(requireNotNull(kind.favorite), content, name, category, PromptTarget.POSITIVE)
                else favorites.edit(current, name, content, category)
                create = false
                editFavorite = null
            },
        )
    }
    remove?.let { item ->
        AlertDialog(onDismissRequest = { remove = null }, title = { Text("移除「${item.name}」？") },
            text = { Text("使用这条收藏的宏也将失效。") },
            confirmButton = { TextButton(onClick = { favorites.delete(item); remove = null }) { Text("确认移除") } },
            dismissButton = { TextButton(onClick = { remove = null }) { Text("取消") } })
    }
}

@Composable
private fun MaterialRow(
    name: String, description: String, action: String, enabled: Boolean,
    avatar: (@Composable () -> Unit)? = null,
    onEdit: () -> Unit, onRemove: (() -> Unit)? = null, onApply: () -> Unit,
) {
    Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (avatar != null) {
                    avatar()
                    Spacer(Modifier.width(12.dp))
                }
                Column(Modifier.weight(1f)) {
                    Text(name, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (avatar != null) Text(description, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                IconButton(onClick = onEdit) { Icon(Icons.Outlined.Edit, "编辑$name", Modifier.size(20.dp)) }
                if (onRemove != null) IconButton(onClick = onRemove) { Icon(Icons.Outlined.Delete, "移除$name", Modifier.size(20.dp)) }
            }
            if (avatar == null) Text(description, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 3, overflow = TextOverflow.Ellipsis)
            TextButton(onClick = onApply, enabled = enabled, modifier = Modifier.align(Alignment.End).testTag("apply-material")) {
                Icon(Icons.Outlined.Add, null, Modifier.size(18.dp))
                Text(action)
            }
        }
    }
}
