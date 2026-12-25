package net.pocketnai.ui.generate

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import net.pocketnai.domain.model.GalleryItem
import net.pocketnai.ui.LocalAppContainer
import net.pocketnai.ui.gallery.GalleryModelFilterChip
import net.pocketnai.ui.gallery.GalleryViewModel
import net.pocketnai.ui.safety.SfwAsyncImage
import net.pocketnai.ui.settings.SettingsEditorSheet
import kotlinx.coroutines.flow.collect

/** One selection surface shared by NovelAI references, OpenAI editing, chat attachments, and MCP multi-pick. */
@Composable
internal fun HistoryImagePickerDialog(
    onPick: (String) -> Unit,
    onDismiss: () -> Unit,
    onPickItem: ((GalleryItem) -> Unit)? = null,
    maxSelection: Int = 1,
    alreadySelectedIds: Set<String> = emptySet(),
    onPickItems: ((List<GalleryItem>) -> Unit)? = null,
) {
    val multiSelect = maxSelection > 1 || onPickItems != null
    val effectiveMax = maxSelection.coerceAtLeast(1)
    val container = LocalAppContainer.current
    val vm: GalleryViewModel = viewModel(key = "history-image-picker", factory = viewModelFactory {
        initializer { GalleryViewModel(container.generationRepository, container.favoriteImageRepository) }
    })
    val all by vm.items.collectAsStateWithLifecycle()
    val filter by vm.filter.collectAsStateWithLifecycle()
    val hasMore by vm.hasMore.collectAsStateWithLifecycle()
    val items = remember(all) { all.filterNot { it.relativePath.endsWith(".svg", true) } }
    val grid = rememberLazyGridState()
    var query by rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue(filter.query)) }
    val sfw = net.pocketnai.ui.safety.LocalSfwDisplay.current
    val haptics = net.pocketnai.ui.motion.rememberPocketHaptics()
    var selected by remember { mutableStateOf<GalleryItem?>(null) }
    var selectedMulti by remember { mutableStateOf<List<GalleryItem>>(emptyList()) }
    var preview by remember { mutableStateOf<GalleryItem?>(null) }
    var confirmed by remember { mutableStateOf(false) }
    LaunchedEffect(grid) {
        snapshotFlow { grid.layoutInfo.let { Triple(it.visibleItemsInfo.lastOrNull()?.index ?: -1, it.totalItemsCount, hasMore) } }
            .collect { (last, count, more) -> if (more && (count == 0 || last >= count - 12)) vm.loadMore() }
    }
    fun toggleItem(item: GalleryItem) {
        if (!multiSelect) {
            selected = item
            return
        }
        if (item.imageId in alreadySelectedIds) return
        val existingIdx = selectedMulti.indexOfFirst { it.imageId == item.imageId }
        selectedMulti = if (existingIdx >= 0) {
            selectedMulti.filterNot { it.imageId == item.imageId }
        } else if (selectedMulti.size < effectiveMax) {
            selectedMulti + item
        } else {
            selectedMulti
        }
    }
    val hasSelection = if (multiSelect) selectedMulti.isNotEmpty() else selected != null
    val saveButtonText = if (multiSelect && selectedMulti.isNotEmpty()) "添加图片 (${selectedMulti.size})" else "使用图片"
    SettingsEditorSheet(
        title = if (multiSelect) "从历史多选参考图" else "从历史选择图片",
        icon = Icons.Default.PhotoLibrary,
        onDismiss = {
            if (confirmed) {
                if (multiSelect && selectedMulti.isNotEmpty()) {
                    onPickItems?.invoke(selectedMulti) ?: selectedMulti.firstOrNull()?.let { onPickItem?.invoke(it) ?: onPick(it.relativePath) }
                } else {
                    val choice = selected
                    if (choice != null) onPickItem?.invoke(choice) ?: onPick(choice.relativePath) else onDismiss()
                }
            } else {
                onDismiss()
            }
        },
        scrollContent = false,
        saveLabel = saveButtonText,
        saveEnabled = hasSelection,
        onSave = { confirmed = true; true },
    ) {
        net.pocketnai.ui.common.PillSearchField(
            value = query,
            onValueChange = { query = it; vm.onQueryChange(it.text) },
            placeholder = "搜索提示词",
            clearContentDescription = "清除搜索",
            onClear = { query = TextFieldValue(""); vm.onQueryChange("") },
            modifier = Modifier.fillMaxWidth(),
            inputModifier = Modifier.testTag("history-image-search"),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { GalleryModelFilterChip(filter.modelApiIds, vm::onModelsChange) }
            FilterChip(filter.favoritesOnly, { vm.onFavoritesOnlyChange(!filter.favoritesOnly) }, label = { Text("仅收藏") },
                leadingIcon = { Icon(Icons.Default.Favorite, null, Modifier.size(18.dp)) })
        }
        if (items.isEmpty() && !hasMore) Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            Text(if (filter.isActive) "没有符合条件的图片" else "还没有可选图片", color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else LazyVerticalGrid(columns = GridCells.Adaptive(104.dp), state = grid,
            modifier = Modifier.weight(1f).fillMaxWidth().testTag("history-image-picker"),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(items, key = { it.imageId }) { item ->
                val file = container.fileStore.resolve(item.relativePath)
                val alreadyAdded = multiSelect && item.imageId in alreadySelectedIds
                val multiIndex = if (multiSelect) selectedMulti.indexOfFirst { it.imageId == item.imageId } else -1
                val isSelected = if (multiSelect) multiIndex >= 0 else selected?.imageId == item.imageId
                Box(Modifier.aspectRatio(item.width.toFloat() / item.height.coerceAtLeast(1)).clip(RoundedCornerShape(14.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainer).testTag("history-image-${item.imageId}")
                    .clickable(enabled = !alreadyAdded) {
                        if (sfw.masks(file, item.sensitivePrompt)) haptics.tick()
                        toggleItem(item)
                    }) {
                    SfwAsyncImage(file, "选择图片", sensitive = item.sensitivePrompt,
                        contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                    if (alreadyAdded) {
                        Surface(
                            modifier = Modifier.align(Alignment.TopStart).padding(6.dp),
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.92f),
                        ) {
                            Text("已添加", style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
                        }
                    }
                    androidx.compose.animation.AnimatedVisibility(
                        visible = isSelected,
                        modifier = Modifier.align(Alignment.TopEnd).padding(6.dp),
                        enter = fadeIn(tween(100)) + scaleIn(spring(dampingRatio = 0.65f, stiffness = Spring.StiffnessMedium), initialScale = 0.7f),
                        exit = fadeOut(tween(80)) + scaleOut(tween(80), targetScale = 0.8f),
                    ) {
                        if (multiSelect) {
                            Surface(
                                shape = RoundedCornerShape(50),
                                color = MaterialTheme.colorScheme.primary,
                                contentColor = MaterialTheme.colorScheme.onPrimary,
                                modifier = Modifier.size(24.dp),
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Text("${multiIndex + 1}", style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        } else {
                            Icon(Icons.Default.CheckCircle, "已选中", tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.background(MaterialTheme.colorScheme.surface, RoundedCornerShape(50)))
                        }
                    }
                    FilledTonalIconButton(onClick = {
                        if (sfw.masks(file, item.sensitivePrompt)) haptics.tick()
                        preview = item
                    }, modifier = Modifier.align(Alignment.BottomEnd).padding(2.dp).size(36.dp)) {
                        Icon(Icons.Default.OpenInFull, "预览图片", Modifier.size(18.dp))
                    }
                }
            }
        }
        if (multiSelect) {
            Text(
                "已选 ${selectedMulti.size} / $effectiveMax 张（按选择顺序传入参考图）",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            )
        } else {
            selected?.let { Text("已选 · ${net.pocketnai.domain.model.GalleryModels.labelOf(it.modelApiId)}", style = MaterialTheme.typography.labelMedium,
                maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) }
        }
    }
    preview?.let { item -> Dialog(onDismissRequest = { preview = null }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.safeDrawingPadding().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { IconButton(onClick = { preview = null }) { Icon(Icons.Default.Close, "关闭预览") } }
                SfwAsyncImage(container.fileStore.resolve(item.relativePath), "图片预览", sensitive = item.sensitivePrompt,
                    contentScale = ContentScale.Fit, modifier = Modifier.weight(1f).fillMaxWidth())
                Text(item.prompt, maxLines = 3, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                val alreadyIn = multiSelect && (item.imageId in alreadySelectedIds || selectedMulti.any { it.imageId == item.imageId })
                Button(
                    onClick = {
                        if (!alreadyIn) toggleItem(item)
                        preview = null
                    },
                    enabled = !alreadyIn,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(if (alreadyIn) "已选中" else "选择这张") }
            }
        }
    } }
}
