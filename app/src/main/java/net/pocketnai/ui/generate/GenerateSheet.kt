package net.pocketnai.ui.generate

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AddPhotoAlternate
import androidx.compose.material.icons.filled.BookmarkAdd
import androidx.compose.material.icons.filled.Bookmarks
import androidx.compose.material.icons.filled.Casino
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.Switch
import net.pocketnai.domain.image.ReferenceSource
import net.pocketnai.domain.model.ImageModel
import net.pocketnai.domain.model.ReferenceRole
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import net.pocketnai.ui.common.adjustPromptWeightAtCursor
import net.pocketnai.ui.common.imageUriDropTarget
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import net.pocketnai.ui.LocalAppContainer
import net.pocketnai.ui.favorites.CreateFavoriteDialog
import net.pocketnai.ui.favorites.FavoritePickerDialog
import net.pocketnai.domain.model.CharacterPrompt
import net.pocketnai.ui.favorites.PromptFavoritesViewModel
import net.pocketnai.ui.favorites.SaveFavoriteDialog
import net.pocketnai.domain.model.PromptFavorite
import net.pocketnai.domain.model.PromptFavoriteKind
import net.pocketnai.domain.model.PromptTarget
import net.pocketnai.domain.prompt.PromptComposition
import net.pocketnai.domain.prompt.PromptTitle
import net.pocketnai.core.AppError
import net.pocketnai.core.ErrorCode
import net.pocketnai.data.security.CredentialType
import net.pocketnai.domain.billing.GenerationCostEstimate
import net.pocketnai.domain.billing.SubscriptionStatus
import net.pocketnai.ui.billing.BalanceDetailDialog
import net.pocketnai.ui.billing.compactLabel
import net.pocketnai.ui.billing.detailLabel
import net.pocketnai.ui.billing.shortLabel
import net.pocketnai.ui.common.credentialInvalidMessageRes
import net.pocketnai.R
import net.pocketnai.domain.model.ModelCatalog
import net.pocketnai.domain.model.GenerationMode
import net.pocketnai.domain.model.NoiseSchedule
import net.pocketnai.domain.model.QualityTagsOption
import net.pocketnai.domain.model.ResolutionTier
import net.pocketnai.domain.model.SeedMode
import net.pocketnai.domain.model.shortDisplayName
import net.pocketnai.domain.prompt.EmphasisSyntax
import net.pocketnai.ui.common.DropdownSelector
import net.pocketnai.ui.common.InfoButton
import net.pocketnai.ui.common.LabeledSlider
import net.pocketnai.ui.common.ResolutionSelector
import net.pocketnai.ui.common.WeightHighlightedTextField
import net.pocketnai.ui.common.messageRes

@Composable
fun GenerateSheet(
    viewModel: GenerateViewModel,
    state: GenerateViewModel.UiState,
    expanded: Boolean,
    connected: Boolean,
    credentialType: CredentialType?,
    onRequestConnect: () -> Unit,
    onOpenInpaintEditor: () -> Unit,
    modifier: Modifier = Modifier,
    headerDragModifier: Modifier = Modifier,
    onOpenStatistics: (() -> Unit)? = null,
    characterLibrary: net.pocketnai.data.settings.CharacterLibraryStore = LocalAppContainer.current.characterLibrary,
) {
    val profile = state.profile

    val artistPromptSplitEnabled by viewModel.artistPromptSplitEnabled.collectAsStateWithLifecycle()

    // 两个输入框都用 TextFieldValue 跟踪：只有拿到选区，才能判断"收藏选中片段"
    // 还是"收藏整条提示词"。负面提示词也同样处理，否则两个长得一样的框行为不一致。
    // textRevision 是"外部整体替换过文本"的代数，见 rememberSyncedField 的说明。
    var promptField by rememberSyncedField(
        if (artistPromptSplitEnabled) state.positiveMainPrompt else state.promptTemplate,
        state.textRevision,
    )
    var artistField by rememberSyncedField(state.artistPrompt, state.artistTextRevision)
    var negativeField by rememberSyncedField(state.negativeTemplate, state.textRevision)

    var promptFocused by remember { mutableStateOf(false) }
    var artistFocused by remember { mutableStateOf(false) }
    var negativeFocused by remember { mutableStateOf(false) }

    val container = LocalAppContainer.current
    val favoritesViewModel: PromptFavoritesViewModel = viewModel(
        factory = viewModelFactory {
            initializer { PromptFavoritesViewModel(container.promptFavoriteRepository) }
        },
    )
    val favoritesState by favoritesViewModel.state.collectAsStateWithLifecycle()

    // 待保存的收藏内容；非空时弹出命名对话框。
    var saveRequest by remember { mutableStateOf<SaveRequest?>(null) }
    var pickerOpen by remember { mutableStateOf(false) }
    // 收藏夹填到哪个框由打开它的入口决定（正向 / 画师 / 负向），而不是收藏自己的 target：
    // 用户在负向框旁点了「收藏夹」，内容却填进上方的正向框，看起来像"没反应"。
    var pickerTarget by remember { mutableStateOf(PromptTarget.POSITIVE) }
    var pickerForArtist by remember { mutableStateOf(false) }
    // 从收藏夹里"新建"时弹出的表单。
    var createFavoriteOpen by remember { mutableStateOf(false) }
    var editingFavorite by remember { mutableStateOf<PromptFavorite?>(null) }
    var balanceDialogOpen by remember { mutableStateOf(false) }
    var queueDialogOpen by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(state.queuedTasks.isEmpty()) {
        if (state.queuedTasks.isEmpty()) queueDialogOpen = false
    }

    // 费用预估由 ViewModel 从"参数 + 余额"派生，这里是纯展示。
    val costEstimate by viewModel.costEstimate.collectAsStateWithLifecycle()
    val subscriptionStatus by viewModel.subscriptionStatus.collectAsStateWithLifecycle()
    var sheetDragOver by remember { mutableStateOf(false) }
    var refSectionDragOver by remember { mutableStateOf(false) }
    var hoveredDropRole by remember { mutableStateOf<ReferenceRole?>(null) }
    val showDropSlots = sheetDragOver || refSectionDragOver || hoveredDropRole != null

    Box(
        modifier = modifier
            .fillMaxWidth()
            .imageUriDropTarget(
                enabled = expanded,
                onDragStateChange = { sheetDragOver = it },
                onDropLocalPath = { path ->
                    sheetDragOver = false
                    hoveredDropRole = null
                    viewModel.sendImageAsReference(ReferenceSource.LocalPath(path), ReferenceRole.IMG2IMG)
                },
                onDropUri = { uri ->
                    sheetDragOver = false
                    hoveredDropRole = null
                    viewModel.onReferencePicked(ReferenceSource.PickedUri(uri))
                },
            ),
    ) {
        GenerationPages(
            expanded = expanded,
            referenceSignal = state.referenceTabSignal,
            referenceInfo = stringResource(R.string.generate_img2img_info) + "\n\n" +
                stringResource(R.string.generate_director_hint) + "\n\n" +
                stringResource(R.string.generate_vibe_hint),
            actions = {
                SheetHeader(
                    expanded = expanded,
                    state = state,
                    connected = connected,
                    credentialType = credentialType,
                    costEstimate = costEstimate,
                    subscriptionStatus = subscriptionStatus,
                    onGenerate = viewModel::generate,
                    onRequestConnect = onRequestConnect,
                    onOpenBalance = { balanceDialogOpen = true },
                    onOpenQueue = { queueDialogOpen = true },
                    onCancelAllQueued = viewModel::cancelAllQueuedTasks,
                    modifier = headerDragModifier,
                )
            },
        ) { page, open ->
            state.queueNotice?.let { notice ->
                NoticeCard(text = notice, onDismiss = viewModel::dismissQueueNotice)
            }

            state.modelSwitchNotice?.let { notice ->
                NoticeCard(text = notice, onDismiss = viewModel::dismissModelSwitchNotice)
            }

            state.error?.let { error ->
                NoticeCard(
                    text = stringResource(error.messageResFor(credentialType)),
                    detail = error.detail,
                    isError = true,
                    // 凭据失效时给一个直达连接页的入口。不自动重登、不自动刷新。
                    actionLabel = if (error.code == ErrorCode.TOKEN_INVALID) {
                        stringResource(R.string.action_go_connect)
                    } else {
                        null
                    },
                    onAction = onRequestConnect,
                    onDismiss = viewModel::dismissError,
                )
            }

            when (page) {
                GenerationPage.Prompt -> {
                    if (!connected) {
                        NotConnectedCard(onRequestConnect = onRequestConnect)
                    }

                    if (artistPromptSplitEnabled) {
                        WeightHighlightedTextField(
                            value = artistField,
                            onFocusChanged = { artistFocused = it },
                            onValueChange = { newValue ->
                                artistField = newValue
                                viewModel.onArtistPromptChange(newValue.text)
                            },
                            label = "画师提示词（artist:）",
                            minLines = 2,
                            trailingIcon = {
                                Column {
                                    FavoriteSaveButton(
                                        field = artistField,
                                        target = PromptTarget.POSITIVE,
                                        onRequest = { saveRequest = it },
                                    )
                                    net.pocketnai.ui.common.ClearPromptButton(artistField.text, "画师提示词", state.artistTextRevision) {
                                        viewModel.replaceArtistPromptText(it)
                                        viewModel.state.value.artistTextRevision
                                    }
                                }
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("artist-prompt-field")
                                .promptWeightShortcuts(
                                    currentValue = { artistField },
                                    onAdjusted = { next ->
                                        artistField = next
                                        viewModel.onArtistPromptChange(next.text)
                                    },
                                ),
                        )

                        PromptTagSuggestions(
                            field = artistField,
                            focused = artistFocused,
                            target = "artist",
                            macros = favoritesState.favorites,
                            state = state,
                            onQuery = viewModel::onSuggestionFragmentChange,
                            onFieldChange = { next ->
                                artistField = next
                                viewModel.onArtistPromptChange(next.text)
                            },
                        )

                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            OutlinedButton(
                                onClick = {
                                    artistField = applyEmphasisTo(artistField, EmphasisSyntax::strengthen, viewModel::onArtistPromptChange)
                                },
                                enabled = !artistField.selection.collapsed,
                            ) {
                                Text(stringResource(R.string.generate_emphasis_strong))
                            }
                            OutlinedButton(
                                onClick = {
                                    artistField = applyEmphasisTo(artistField, EmphasisSyntax::weaken, viewModel::onArtistPromptChange)
                                },
                                enabled = !artistField.selection.collapsed,
                            ) {
                                Text(stringResource(R.string.generate_emphasis_weak))
                            }
                            TextButton(
                                onClick = {
                                    pickerTarget = PromptTarget.POSITIVE
                                    pickerForArtist = true
                                    pickerOpen = true
                                },
                            ) {
                                Icon(Icons.Default.Bookmarks, contentDescription = null)
                                Text(
                                    text = "画师收藏 (${favoritesState.promptCount + favoritesState.tagCount})",
                                    modifier = Modifier.padding(start = 4.dp),
                                )
                            }
                            InfoButton(dialogText = "独立画师提示词框：支持直接从收藏夹填入画师串，也支持一键清除；提交时自动单独成行并与正向提示词合并。")
                        }
                    }

                    // 权重高亮：{}/[] 与 `0.9::tag ::` 会被画上绿/红底纹，见 PromptWeightScanner。
                    WeightHighlightedTextField(
                        value = promptField,
                        onFocusChanged = { focused ->
                            if (!focused && promptFocused) viewModel.flushArtistExtraction()
                            promptFocused = focused
                        },
                        onValueChange = { newValue ->
                            promptField = newValue
                            viewModel.onPromptChange(newValue.text)
                        },
                        label = stringResource(R.string.generate_prompt_label),
                        minLines = 4,
                        trailingIcon = {
                            Column {
                                FavoriteSaveButton(
                                    field = promptField,
                                    target = PromptTarget.POSITIVE,
                                    onRequest = { saveRequest = it },
                                )
                                net.pocketnai.ui.common.ClearPromptButton(promptField.text, "正向提示词", state.textRevision) {
                                    viewModel.replacePromptText(PromptTarget.POSITIVE, it)
                                    viewModel.state.value.textRevision
                                }
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .promptWeightShortcuts(
                                currentValue = { promptField },
                                onAdjusted = { next ->
                                    promptField = next
                                    viewModel.onPromptChange(next.text)
                                },
                            ),
                    )

                    PromptTagSuggestions(
                        field = promptField,
                        focused = promptFocused,
                        target = "base",
                        macros = favoritesState.favorites,
                        state = state,
                        onQuery = viewModel::onSuggestionFragmentChange,
                        onFieldChange = { next ->
                            promptField = next
                            viewModel.onPromptChange(next.text)
                        },
                    )
                    // 软上限只提示，不阻断提交（规划书 3.1）。
                    if (state.exceedsPromptSoftLimit) {
                        Text(
                            text = "提示词长度 ${state.promptLength} 已超过该模型建议上限 " +
                                "${profile.promptSoftLimitChars}，仍可提交但可能被服务端截断。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedButton(
                            onClick = {
                                promptField = applyEmphasis(promptField, viewModel, EmphasisSyntax::strengthen)
                            },
                            enabled = !promptField.selection.collapsed,
                        ) {
                            Text(stringResource(R.string.generate_emphasis_strong))
                        }
                        OutlinedButton(
                            onClick = {
                                promptField = applyEmphasis(promptField, viewModel, EmphasisSyntax::weaken)
                            },
                            enabled = !promptField.selection.collapsed,
                        ) {
                            Text(stringResource(R.string.generate_emphasis_weak))
                        }
                        TextButton(
                            onClick = {
                                pickerTarget = PromptTarget.POSITIVE
                                pickerForArtist = false
                                pickerOpen = true
                            },
                        ) {
                            Icon(Icons.Default.Bookmarks, contentDescription = null)
                            Text(
                                text = stringResource(R.string.favorites_button) +
                                    " (${favoritesState.promptCount + favoritesState.tagCount})",
                                modifier = Modifier.padding(start = 4.dp),
                            )
                        }
                        // 用法说明（选中才能强化/弱化、书签收藏两种粒度）收进 ⓘ，不再常驻一行散文。
                        InfoButton(
                            dialogText = stringResource(R.string.prompt_tools_info) +
                                if (profile.supportsMultilingualPrompt) "" else
                                    "\n\n${profile.displayName} 对非英语提示词的理解弱于 V5，可以继续输入，但英文标签通常更稳定。",
                        )
                    }

                    if (state.randomizerCombinations > 1) {
                        Text(
                            text = "检测到随机选项模板：本次将展开为 1 / ${state.randomizerCombinations} 种组合，" +
                                "实际使用的提示词会随快照一起保存。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }

                    if (!state.params.isMediumEffort) CollapsedNegativePrompt(
                        label = stringResource(R.string.generate_negative_label),
                        hasContent = negativeField.text.isNotBlank(),
                    ) {
                        WeightHighlightedTextField(
                            value = negativeField,
                            onFocusChanged = { negativeFocused = it },
                            onValueChange = { newValue ->
                                negativeField = newValue
                                viewModel.onNegativePromptChange(newValue.text)
                            },
                            label = null,
                            minLines = 2,
                            trailingIcon = {
                                Column {
                                    FavoriteSaveButton(
                                        field = negativeField,
                                        target = PromptTarget.NEGATIVE,
                                        onRequest = { saveRequest = it },
                                    )
                                    net.pocketnai.ui.common.ClearPromptButton(negativeField.text, "负向提示词", state.textRevision) {
                                        viewModel.replacePromptText(PromptTarget.NEGATIVE, it)
                                        viewModel.state.value.textRevision
                                    }
                                }
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .promptWeightShortcuts(
                                    currentValue = { negativeField },
                                    onAdjusted = { next ->
                                        negativeField = next
                                        viewModel.onNegativePromptChange(next.text)
                                    },
                                ),
                        )

                        PromptTagSuggestions(
                            field = negativeField,
                            focused = negativeFocused,
                            target = "base-negative",
                            macros = favoritesState.favorites,
                            state = state,
                            onQuery = viewModel::onSuggestionFragmentChange,
                            onFieldChange = { next ->
                                negativeField = next
                                viewModel.onNegativePromptChange(next.text)
                            },
                        )
                        // 负向词也要能从收藏夹填充。入口与正向的同一形态（图标 + 计数），
                        // 但名字点明目标框，两个入口不再长得一模一样分不清。
                        TextButton(
                            onClick = {
                                pickerTarget = PromptTarget.NEGATIVE
                                pickerForArtist = false
                                pickerOpen = true
                            },
                        ) {
                            Icon(Icons.Default.Bookmarks, contentDescription = null)
                            Text(
                                text = stringResource(R.string.favorites_button_negative) +
                                    " (${favoritesState.promptCount + favoritesState.tagCount})",
                                modifier = Modifier.padding(start = 4.dp),
                            )
                        }

                    }

                    val active = state.activeReferences.count { it.role != ReferenceRole.INPAINT_MASK }
                    val total = state.allReferences.count { it.role != ReferenceRole.INPAINT_MASK }
                    GenerationLinks(
                        open = open,
                        characters = when (val count = state.params.characters.size) {
                            0 -> "添加独立角色"
                            else -> "$count 人 · " + if (state.params.useCharacterCoordinates) "手动位置" else "自动安排"
                        },
                        references = when {
                            state.referenceBusy -> "正在导入"
                            state.referenceError != null -> "导入失败"
                            total == 0 -> "未使用"
                            total > active -> "$active 张生效 · ${total - active} 张停用"
                            state.hasInpaintMask -> "局部重绘 · $active 张"
                            else -> "$active 张"
                        },
                        parameters = "${state.params.model.shortDisplayName} · ${state.params.steps} 步",
                    )
                    CostDetailLine(costEstimate)
                }
                GenerationPage.Characters -> {
                    val library = characterLibrary
                    val presets by library.entries.collectAsStateWithLifecycle()
                    CharacterLibrary(
                        entries = presets,
                        state = state,
                        viewModel = viewModel,
                        onSave = library::save,
                        onDelete = library::delete,
                    )
                    MultiCharacterSection(
                        characterLibrary = library,
                        characters = state.params.characters,
                        onAddCharacter = viewModel::addCharacter,
                        onRemoveCharacter = viewModel::removeCharacter,
                        onUpdateCharacter = viewModel::updateCharacter,
                        textRevision = state.textRevision,
                        suggestionState = state,
                        onSuggestionQuery = viewModel::onSuggestionFragmentChange,
                        canvasSize = state.params.size,
                        maxCharacters = CharacterPrompt.limitFor(state.params.model),
                        useCoordinates = state.params.useCharacterCoordinates,
                        onCoordinateModeChange = viewModel::onCharacterCoordinateModeChange,
                        macros = favoritesState.favorites,
                        negativeEnabled = !state.params.isMediumEffort,
                    )
                }
                GenerationPage.Parameters -> GenerationParameters(state, viewModel, subscriptionStatus)
                GenerationPage.References -> {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .then(
                                if (refSectionDragOver || sheetDragOver) {
                                    Modifier.border(
                                        width = 2.dp,
                                        color = MaterialTheme.colorScheme.primary,
                                        shape = RoundedCornerShape(22.dp),
                                    )
                                } else Modifier,
                            )
                            .imageUriDropTarget(
                                enabled = expanded,
                                onDragStateChange = { refSectionDragOver = it },
                                onDropLocalPath = { path ->
                                    refSectionDragOver = false
                                    sheetDragOver = false
                                    hoveredDropRole = null
                                    viewModel.sendImageAsReference(ReferenceSource.LocalPath(path), ReferenceRole.IMG2IMG)
                                },
                                onDropUri = { uri ->
                                    refSectionDragOver = false
                                    sheetDragOver = false
                                    hoveredDropRole = null
                                    viewModel.onReferencePicked(ReferenceSource.PickedUri(uri))
                                },
                            ),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        ReferenceTabsSection(
                            state = state,
                            connected = connected,
                            viewModel = viewModel,
                            onOpenInpaintEditor = onOpenInpaintEditor,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }

        AnimatedVisibility(
            visible = showDropSlots,
            enter = fadeIn() + slideInVertically { it / 2 },
            exit = fadeOut() + slideOutVertically { it / 2 },
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(12.dp),
        ) {
            ReferenceDropSlotsOverlay(
                supportsDirector = state.supportsDirectorReference,
                supportsVibe = state.supportsVibeTransfer,
                hoveredRole = hoveredDropRole,
                onHoverRoleChange = { role, hovered ->
                    hoveredDropRole = if (hovered) role else if (hoveredDropRole == role) null else hoveredDropRole
                },
                onDropLocalPath = { path, role ->
                    sheetDragOver = false
                    refSectionDragOver = false
                    hoveredDropRole = null
                    viewModel.sendImageAsReference(ReferenceSource.LocalPath(path), role)
                },
                onDropUri = { uri, role ->
                    sheetDragOver = false
                    refSectionDragOver = false
                    hoveredDropRole = null
                    if (role == ReferenceRole.IMG2IMG) {
                        viewModel.onReferencePicked(ReferenceSource.PickedUri(uri))
                    } else {
                        viewModel.sendImageAsReference(ReferenceSource.PickedUri(uri), role)
                    }
                },
            )
        }
    }

    saveRequest?.let { request ->
        SaveFavoriteDialog(
            kind = request.kind,
            content = request.content,
            initialName = request.defaultName,
            target = request.target,
            onConfirm = { name, category ->
                favoritesViewModel.save(
                    kind = request.kind,
                    content = request.content,
                    name = name,
                    category = category,
                    target = request.target,
                )
                saveRequest = null
                // 存完顺势把收藏夹摊开：既确认存进去了，也顺手能看到刚存的那条。
                pickerOpen = true
            },
            onDismiss = { saveRequest = null },
        )
    }

    if (pickerOpen) {
        FavoritePickerDialog(
            state = favoritesState,
            onQueryChange = favoritesViewModel::onQueryChange,
            onKindChange = favoritesViewModel::onKindChange,
            onAppend = { favorite ->
                applyFavorite(
                    favorite = favorite,
                    replace = false,
                    target = pickerTarget,
                    forArtist = pickerForArtist,
                    state = state,
                    viewModel = viewModel,
                )
                favoritesViewModel.markUsed(favorite)
            },
            onReplace = { favorite ->
                applyFavorite(
                    favorite = favorite,
                    replace = true,
                    target = pickerTarget,
                    forArtist = pickerForArtist,
                    state = state,
                    viewModel = viewModel,
                )
                favoritesViewModel.markUsed(favorite)
            },
            onCreate = {
                // 两个对话框不叠加显示：先收起收藏夹，建完再摊开（新条目就在列表里）。
                pickerOpen = false
                createFavoriteOpen = true
            },
            onDelete = favoritesViewModel::delete,
            onDismiss = { pickerOpen = false; pickerForArtist = false },
            onDismissNotice = favoritesViewModel::dismissNotice,
            onEdit = { editingFavorite = it; pickerOpen = false },
            onUseMacro = { favorite ->
                if (pickerForArtist) {
                    viewModel.replaceArtistPromptText(PromptComposition.append(state.artistPrompt, "!macro:${favorite.name}!"))
                } else {
                    val current = if (pickerTarget == PromptTarget.POSITIVE) {
                        if (artistPromptSplitEnabled) state.positiveMainPrompt else state.promptTemplate
                    } else state.negativeTemplate
                    viewModel.replacePromptText(pickerTarget, PromptComposition.append(current, "!macro:${favorite.name}!"))
                }
                favoritesViewModel.markUsed(favorite)
                pickerOpen = false
                pickerForArtist = false
            },
        )
    }

    if (createFavoriteOpen) {
        CreateFavoriteDialog(
            kind = favoritesState.kind,
            onConfirm = { name, content, category ->
                favoritesViewModel.save(
                    kind = favoritesState.kind,
                    content = content,
                    name = name,
                    category = category,
                    target = pickerTarget,
                )
                createFavoriteOpen = false
                // 建完立刻回到收藏夹：既确认建成，也能看到刚建的条目。
                pickerOpen = true
            },
            onDismiss = { createFavoriteOpen = false },
        )
    }

    editingFavorite?.let { favorite ->
        CreateFavoriteDialog(kind = favorite.kind, existing = favorite,
            onConfirm = { name, content, category ->
                favoritesViewModel.edit(favorite, name, content, category)
                editingFavorite = null; pickerOpen = true
            }, onDismiss = { editingFavorite = null; pickerOpen = true })
    }

    if (queueDialogOpen && state.queuedTasks.isNotEmpty()) {
        PendingQueueDialog(
            tasks = state.queuedTasks,
            activeCount = (state.homeOutstanding - state.queuedTasks.size).coerceAtLeast(0),
            onCancelOne = viewModel::cancelQueuedTask,
            onCancelAll = {
                viewModel.cancelAllQueuedTasks()
                queueDialogOpen = false
            },
            onDismiss = { queueDialogOpen = false },
        )
    }

    if (balanceDialogOpen) {
        BalanceDetailDialog(
            state = state.balanceState,
            subscriptionStatus = subscriptionStatus,
            onRefresh = viewModel::refreshBalance,
            onViewLedger = onOpenStatistics?.let { navigate -> { balanceDialogOpen = false; navigate() } },
            onDismiss = { balanceDialogOpen = false },
        )
    }

    // 选图时读到的元数据：只填参数，不自动生成。
    state.metadataCandidate?.let { candidate ->
        MetadataImportDialog(
            metadata = candidate.metadata,
            selection = candidate.selection,
            plan = viewModel.currentMetadataPlan(),
            currentPromptIsNotEmpty = state.params.prompt.isNotBlank(),
            onSelectionChange = viewModel::onMetadataSelectionChange,
            onConfirm = viewModel::confirmMetadataImport,
            onDismiss = viewModel::dismissMetadataImport,
            onCancel = viewModel::cancelMetadataImport,
        )
    }

    // 本地预估余额不足时的**非阻断**确认：用户仍可继续（余额规划 §11.3）。
    // 绝不用本地数字禁用生成 —— 额度是否够用以服务端 402 为准。
    if (state.pendingCostConfirmation) {
        val total = (costEstimate as? GenerationCostEstimate.EstimatedAnlas)?.batchTotal ?: 0L
        val balance = state.balanceState.knownBalance?.totalAnlas ?: 0L
        AlertDialog(
            onDismissRequest = viewModel::dismissCostConfirmation,
            title = { Text(stringResource(R.string.cost_insufficient_title)) },
            text = { Text(stringResource(R.string.cost_insufficient_message, total, balance)) },
            confirmButton = {
                TextButton(onClick = viewModel::confirmCostAndGenerate) {
                    Text(stringResource(R.string.cost_insufficient_continue))
                }
            },
            dismissButton = {
                TextButton(onClick = viewModel::dismissCostConfirmation) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
}

@Composable
private fun GenerationParameters(
    state: GenerateViewModel.UiState,
    viewModel: GenerateViewModel,
    subscriptionStatus: SubscriptionStatus,
) {
    val profile = state.profile
    val opusV5PresetEnabled by viewModel.opusV5PresetEnabled.collectAsStateWithLifecycle()
    val opusNormalMinimum = opusV5PresetEnabled && subscriptionStatus.isOpus &&
        state.params.model.family == net.pocketnai.domain.model.GenerationFamily.V5 && state.customResolution == null &&
        profile.tierOf(state.params.size) == ResolutionTier.NORMAL

    // 模型：标签与控件同一行。它曾是"区块标题 + 字段标签"两个一样的"模型"叠着。
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = stringResource(R.string.generate_model),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        DropdownSelector(
            label = null,
            selectedText = profile.displayName,
            options = ModelCatalog.models,
            optionLabel = { ModelCatalog.profileOf(it).displayName },
            onSelect = viewModel::onModelSelected,
            modifier = Modifier.weight(1f),
        )
    }

    if (state.params.model.family == net.pocketnai.domain.model.GenerationFamily.V5) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Normal 至少 28 步", Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
            InfoButton("仅在当前账号具有有效 Opus 权益、使用 V5 的 Normal 预设尺寸时，限制步数不能低于 28。可以提高步数，也可自由使用其他尺寸或自定义尺寸；不修改张数和参考图。\n\nMedium Effort 固定 14 步，需使用自定义尺寸或关闭此下限。是否消耗 Anlas 仍以当前报价为准。")
            Switch(checked = opusV5PresetEnabled, onCheckedChange = viewModel::onOpusV5PresetEnabled,
                enabled = subscriptionStatus.isOpus || opusV5PresetEnabled,
                modifier = Modifier.semantics { contentDescription = "Normal 至少 28 步" })
        }
    }
    val tier = profile.tierOf(state.params.size) ?: ResolutionTier.NORMAL
    ResolutionSelector(
        tier = tier,
        size = state.params.size,
        availableTiers = profile.availableTiers(),
        availableOrientations = profile.availableOrientations(tier),
        onTierChange = viewModel::onResolutionTierChange,
        onOrientationChange = viewModel::onOrientationChange,
        custom = state.customResolution,
        plan = state.resolutionPlan,
        customError = state.customResolutionError,
        constraints = profile.sizeConstraints,
        onCustomEnabled = viewModel::onCustomResolutionEnabled,
        onCustomDisabled = viewModel::onCustomResolutionDisabled,
        onCustomWidthChange = viewModel::onCustomWidthChange,
        onCustomHeightChange = viewModel::onCustomHeightChange,
        onCustomSwap = viewModel::onCustomSwapDimensions,
        onExactOutputChange = viewModel::onCustomExactOutputChange,
        modifier = Modifier.fillMaxWidth(),
    )

    // 张数：上限只有 4（见 ModelProfile.maxSampleCount），直接平铺成 chip，
    // 比下拉少点一次、一眼看全所有选择。
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = stringResource(R.string.generate_count),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        (1..profile.maxSampleCount).forEach { count ->
            FilterChip(
                selected = state.params.sampleCount == count,
                onClick = { viewModel.onSampleCountChange(count) },
                label = { Text(count.toString()) },
            )
        }
    }

    // 质量标签与负面预设并排：两者都是短文本下拉，半宽放得下。
    // 质量标签实际追加的文本仍写在下方（官方网页版同样把它明确告诉用户）。
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        DropdownSelector(
            label = stringResource(R.string.generate_quality_tags),
            selectedText = state.params.qualityTags.displayName,
            options = QualityTagsOption.selectableFor(state.params.model),
            optionLabel = { it.displayName },
            onSelect = viewModel::onQualityTagsChange,
            modifier = Modifier.weight(1f),
        )
        if (!state.params.isMediumEffort) DropdownSelector(
            label = stringResource(R.string.generate_uc_preset),
            selectedText = profile.undesiredContentPresets
                .firstOrNull { it.index == state.params.undesiredContentPresetIndex }
                ?.displayName
                ?: "Heavy",
            options = profile.undesiredContentPresets,
            optionLabel = { it.displayName },
            onSelect = { viewModel.onUndesiredContentPresetChange(it.index) },
            modifier = Modifier.weight(1f),
        )
    }
    Text(
        text = state.params.qualityTags.textFor(state.params.model)?.let {
            stringResource(R.string.generate_quality_tags_appended, it)
        } ?: stringResource(R.string.generate_quality_tags_none),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )

    // ---- 高级参数 ----
    var advancedExpanded by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    val sheetHaptics = net.pocketnai.ui.motion.rememberPocketHaptics()
    net.pocketnai.ui.common.MotionTextButton(onClick = {
        sheetHaptics.tick()
        advancedExpanded = !advancedExpanded
    }) {
        net.pocketnai.ui.common.ExpandingChevron(expanded = advancedExpanded)
        Text(
            text = stringResource(R.string.generate_advanced),
            modifier = Modifier.padding(start = 4.dp),
        )
    }

    net.pocketnai.ui.common.AnimatedDisclosure(advancedExpanded) {
        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        if (state.params.model == ImageModel.V5_FULL) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                DropdownSelector(label = "Effort", selectedText = state.params.effort.label,
                    options = if (opusNormalMinimum) listOf(net.pocketnai.domain.model.NovelAiEffort.HIGH)
                        else net.pocketnai.domain.model.NovelAiEffort.entries,
                    optionLabel = { it.label }, onSelect = viewModel::onEffortSelected, modifier = Modifier.weight(1f))
                InfoButton("Medium 使用固定 14 步、Euler Ancestral、Karras 和 Heavy 排除预设，不启用 CFG Rescale。自定义负向词与角色排除词暂不参与请求，原文保留，切回 High 后可继续编辑。Normal 的 28 步下限开启时不能选择 Medium。")
            }
        }
        if (state.params.isMediumEffort) Text("14 步 · Euler Ancestral · Karras · Heavy", style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        else LabeledSlider(
            label = stringResource(R.string.generate_steps),
            value = state.params.steps.toDouble(),
            onValueChange = { viewModel.onStepsChange(it.toInt()) },
            valueRange = (if (opusNormalMinimum) 28.0 else 1.0)..50.0,
            steps = if (opusNormalMinimum) 21 else 48,
            decimals = 0,
            modifier = Modifier.fillMaxWidth(),
        )
        LabeledSlider(
            label = stringResource(R.string.generate_guidance),
            value = state.params.guidance,
            onValueChange = viewModel::onGuidanceChange,
            valueRange = profile.guidanceRange.min..profile.guidanceRange.max,
            decimals = 1,
            modifier = Modifier.fillMaxWidth(),
        )
        if (!state.params.isMediumEffort) LabeledSlider(
            label = stringResource(R.string.generate_cfg_rescale),
            value = state.params.cfgRescale,
            onValueChange = viewModel::onCfgRescaleChange,
            valueRange = profile.cfgRescaleRange.min..profile.cfgRescaleRange.max,
            decimals = 2,
            modifier = Modifier.fillMaxWidth(),
        )

        if (!state.params.isMediumEffort) DropdownSelector(
            label = stringResource(R.string.generate_sampler),
            selectedText = state.params.sampler.displayName,
            options = profile.availableSamplers(),
            optionLabel = { it.displayName },
            onSelect = viewModel::onSamplerSelected,
            modifier = Modifier.fillMaxWidth(),
        )

        // 只展示当前采样器真正支持的调度，避免构造已知无效请求（规划书 3.1）。
        val schedules: List<NoiseSchedule> =
            profile.availableSchedulesFor(state.params.sampler).toList()
        if (!state.params.isMediumEffort) DropdownSelector(
            label = stringResource(R.string.generate_noise_schedule),
            selectedText = state.params.noiseSchedule.displayName,
            options = schedules,
            optionLabel = { it.displayName },
            onSelect = viewModel::onNoiseScheduleSelected,
            modifier = Modifier.fillMaxWidth(),
        )

        Text(
            text = stringResource(R.string.generate_seed),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FilterChip(
                selected = state.params.seedMode == SeedMode.RANDOM,
                onClick = { viewModel.onSeedModeChange(SeedMode.RANDOM) },
                label = { Text(stringResource(R.string.generate_seed_random)) },
            )
            FilterChip(
                selected = state.params.seedMode == SeedMode.FIXED,
                onClick = { viewModel.onSeedModeChange(SeedMode.FIXED) },
                label = { Text(stringResource(R.string.generate_seed_fixed)) },
            )
        }
        if (state.params.seedMode == SeedMode.FIXED) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = state.params.baseSeed.toString(),
                    onValueChange = viewModel::onSeedChange,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = viewModel::onRandomizeSeed) {
                    Icon(Icons.Default.Casino, contentDescription = "随机生成一个 Seed")
                }
            }
        }

        OutlinedButton(
            onClick = viewModel::restoreModelDefaults,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.generate_restore_model_defaults))
        }

        }
    }
}

/**
 * 悬浮层的头部：第一行标题 + 参数摘要，第二行状态/余额，右侧是生成按钮。
 *
 * 收起状态下这就是用户看到的全部内容，所以压缩成两行（2026-09-21 界面减负）：
 * 摘要挪到标题同行的右侧；状态与余额共用第二行 —— 有状态（未连接/生成中/失败/
 * 提示词为空）时状态优先，没事要说是才轮到余额。"上拉展开"的教学文案删掉：
 * 拖把手本身就是展开 affordance。
 */
@Composable
private fun SheetHeader(
    expanded: Boolean,
    state: GenerateViewModel.UiState,
    connected: Boolean,
    credentialType: CredentialType?,
    costEstimate: GenerationCostEstimate,
    subscriptionStatus: SubscriptionStatus,
    onGenerate: () -> Unit,
    onRequestConnect: () -> Unit,
    onOpenBalance: () -> Unit,
    onOpenQueue: () -> Unit,
    onCancelAllQueued: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 12.dp, top = 4.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (!expanded) Text(
                    text = stringResource(R.string.generate_sheet_title),
                    style = MaterialTheme.typography.titleSmall,
                )
                // 摘要只放参数：提示词的内容属于编辑区，塞进来只会把这一行挤到截断。
                // 图生图必须在这里体现：否则收起悬浮层后用户看不出这次是在改图，
                // 会以为出图尺寸或风格出了错。
                // 注意 stringResource 只能调在 composable 作用域里，不能塞进 buildString。
                val img2imgMarker = stringResource(R.string.generate_mode_img2img)
                val preciseReferenceMarker = stringResource(R.string.generate_precise_reference_short)
                val vibeMarker = stringResource(R.string.generate_vibe_short)
                val inpaintMarker = stringResource(R.string.generate_mode_inpaint)
                Text(
                    text = buildString {
                        append(state.profile.model.shortDisplayName)
                        append(" · ")
                        append(state.params.size.label)
                        append(" · ")
                        append(state.params.qualityTags.displayName)
                        if (state.mode == GenerationMode.IMG2IMG) {
                            append(" · ")
                            append(img2imgMarker)
                        }
                        if (state.activeReferences.any { it.role == ReferenceRole.DIRECTOR }) {
                            append(" · ")
                            append(preciseReferenceMarker)
                        }
                        if (state.supportsVibeTransfer && state.vibeReferences.isNotEmpty()) {
                            append(" · ")
                            append(vibeMarker)
                        }
                        // 与其它三个标记一样跟随 mode，而不是只看蒙版存不存在：
                        // 只有蒙版没有底图的残缺状态不该挂"重绘"标记（那次的提交一定会 400）。
                        if (state.mode == GenerationMode.INPAINT) {
                            append(" · ")
                            append(inpaintMarker)
                        }
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = if (expanded) TextAlign.Start else TextAlign.End,
                    modifier = Modifier.weight(1f).padding(start = if (expanded) 0.dp else 8.dp),
                )
            }
            SheetStatusLine(
                state = state,
                subscriptionStatus = subscriptionStatus,
                connected = connected,
                credentialType = credentialType,
                onOpenBalance = onOpenBalance,
                onOpenQueue = onOpenQueue,
                onCancelAllQueued = onCancelAllQueued,
            )
        }

        GenerateButton(
            inFlight = state.inFlight && state.homeOutstanding == 0,
            enabled = connected && state.canGenerate,
            costLabel = costEstimate.shortLabel(),
            costDetail = costEstimate.detailLabel(),
            onClick = { if (connected) onGenerate() else onRequestConnect() },
        )
    }
}

/**
 * 表单中的费用说明行。
 *
 * 它承担的是费用状态的**展开态说明**：`预计不消耗 Anlas`、`将消耗 V5 免费额度`、
 * `本次预计 68 Anlas，平均约 17/张`、`当前组合的费用以 NovelAI 为准`。
 * 按钮上只放得下短文案，解释放在这里。
 */
@Composable
private fun CostDetailLine(costEstimate: GenerationCostEstimate) {
    Text(
        text = stringResource(R.string.cost_prefix) + costEstimate.detailLabel(),
        style = MaterialTheme.typography.bodySmall,
        color = if (costEstimate is GenerationCostEstimate.Unknown) {
            MaterialTheme.colorScheme.onSurfaceVariant
        } else {
            MaterialTheme.colorScheme.primary
        },
    )
}

/**
 * 头部第二行：状态与余额共用，只说一件事。
 *
 * 顺序是 未连接 → 生成中 → 失败 → 余额：任何状态都比余额紧急，
 * 余额不该把状态顶掉（余额规划 §11.1）；轮到余额时它可点击，打开余额详情。
 */
@Composable
private fun SheetStatusLine(
    state: GenerateViewModel.UiState,
    subscriptionStatus: SubscriptionStatus,
    connected: Boolean,
    credentialType: CredentialType?,
    onOpenBalance: () -> Unit,
    onOpenQueue: () -> Unit,
    onCancelAllQueued: () -> Unit,
) {
    val queuedCount = state.queuedTasks.size
    if (connected && queuedCount > 0) {
        val activeCount = (state.homeOutstanding - queuedCount).coerceAtLeast(0)
        val statusText = if (activeCount > 0) {
            "生成中 · $queuedCount 项排队"
        } else {
            "排队中 $queuedCount 项"
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = statusText,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f, fill = false)
                    .clickable(onClick = onOpenQueue),
            )
            TextButton(
                onClick = if (queuedCount == 1) onCancelAllQueued else onOpenQueue,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                modifier = Modifier.heightIn(min = 28.dp),
            ) {
                Text(
                    text = if (queuedCount == 1) "取消排队" else "管理/取消",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
        return
    }

    val text: String
    val color: Color
    var onClick: (() -> Unit)? = null
    when {
        !connected -> {
            text = stringResource(R.string.generate_no_token)
            color = MaterialTheme.colorScheme.error
        }

        state.homeOutstanding > 0 -> {
            text = if (state.homeOutstanding > 1) {
                "生成任务 ${state.homeOutstanding} 项 · 按顺序执行"
            } else {
                "生成中 · 请求已发送"
            }
            color = MaterialTheme.colorScheme.primary
        }

        state.inFlight -> {
            text = stringResource(
                R.string.generate_fab_in_progress,
                state.completedImages,
                state.params.sampleCount,
            )
            color = MaterialTheme.colorScheme.primary
        }

        state.error != null -> {
            text = stringResource(state.error.messageResFor(credentialType))
            color = MaterialTheme.colorScheme.error
        }

        else -> {
            text = state.balanceState.compactLabel(subscriptionStatus)
                ?: stringResource(R.string.balance_unavailable_short)
            color = MaterialTheme.colorScheme.onSurfaceVariant
            onClick = onOpenBalance
        }
    }

    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = color,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = onClick?.let { Modifier.clickable(onClick = it) } ?: Modifier,
    )
}

@Composable
private fun PendingQueueDialog(
    tasks: List<GenerateViewModel.QueuedHomeTask>,
    activeCount: Int,
    onCancelOne: (String) -> Unit,
    onCancelAll: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("待发送排队任务 (${tasks.size})") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 320.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (activeCount > 0) {
                    Text(
                        text = "当前有 $activeCount 项请求已发送至服务端，不可撤回；以下排队任务尚未发送，可随时取消且不会扣费。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                tasks.forEachIndexed { index, task ->
                    if (index > 0) HorizontalDivider()
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = task.title.ifBlank { "排队任务 ${index + 1}" },
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = "第 ${index + 1} 顺位 · ${task.sampleCount} 张",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        IconButton(onClick = { onCancelOne(task.generationId ?: task.localId) }) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "取消此排队任务",
                                tint = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onCancelAll) {
                Text("取消全部排队", color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("关闭")
            }
        },
    )
}

/**
 * 把强调语法作用在用户选中的片段上，并保持选中状态，方便连续点击叠加层级。
 * 所有改动都立刻写回编辑框，且只通过一次文本替换完成，用户可以正常撤销（规划书 8.2）。
 */
private fun applyEmphasis(
    field: TextFieldValue,
    viewModel: GenerateViewModel,
    transform: (String) -> String,
): TextFieldValue = applyEmphasisTo(field, transform, viewModel::onPromptChange)

private fun applyEmphasisTo(
    field: TextFieldValue,
    transform: (String) -> String,
    onChange: (String) -> Unit,
): TextFieldValue {
    val selection = field.selection
    if (selection.collapsed) return field
    val selected = field.text.substring(selection.start, selection.end)
    if (selected.isBlank()) return field

    val replaced = transform(selected)
    val newText = field.text.replaceRange(selection.start, selection.end, replaced)
    onChange(newText)
    return TextFieldValue(
        text = newText,
        selection = TextRange(selection.start, selection.start + replaced.length),
    )
}

@Composable
private fun NotConnectedCard(onRequestConnect: () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = stringResource(R.string.generate_no_token),
                style = MaterialTheme.typography.titleSmall,
            )
            TextButton(onClick = onRequestConnect) {
                Text(stringResource(R.string.connect_title))
            }
        }
    }
}

@Composable
private fun NoticeCard(
    text: String,
    onDismiss: () -> Unit,
    detail: String? = null,
    isError: Boolean = false,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = if (isError) {
                MaterialTheme.colorScheme.errorContainer
            } else {
                MaterialTheme.colorScheme.tertiaryContainer
            },
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = text,
                style = MaterialTheme.typography.bodyMedium,
                color = if (isError) {
                    MaterialTheme.colorScheme.onErrorContainer
                } else {
                    MaterialTheme.colorScheme.onTertiaryContainer
                },
            )
            // 服务端返回的具体说明。参数被拒绝时这是最有用的信息，
            // 只显示笼统文案会让人无从下手。
            if (!detail.isNullOrBlank()) {
                Text(
                    text = detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (isError) {
                        MaterialTheme.colorScheme.onErrorContainer
                    } else {
                        MaterialTheme.colorScheme.onTertiaryContainer
                    },
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (actionLabel != null && onAction != null) {
                    TextButton(onClick = onAction) {
                        Text(actionLabel)
                    }
                }
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.action_confirm))
                }
            }
        }
    }
}

/**
 * 错误文案：凭据失效要按凭据类型给不同引导，其余错误走通用映射。
 *
 * 放在这里而不是 ViewModel：ViewModel 只产出 [net.pocketnai.core.AppError]，
 * 不依赖 R，也不该知道"账号会话"和"PST"在界面上叫什么。
 */
@Composable
private fun AppError.messageResFor(credentialType: CredentialType?): Int =
    if (code == ErrorCode.TOKEN_INVALID) {
        credentialInvalidMessageRes(credentialType)
    } else {
        code.messageRes()
    }

/** 待保存的收藏内容；由输入框右上角的书签按钮构造，交给命名对话框确认。 */
private data class SaveRequest(
    val kind: PromptFavoriteKind,
    val content: String,
    val defaultName: String,
    val target: PromptTarget,
)

/**
 * 让 `TextFieldValue` 跟随外部的字符串状态。
 *
 * 需要 `TextFieldValue` 而不是普通字符串，是因为只有它带选区信息 ——
 * 而"有选中就存成标签、没选中就存整条"这条判断完全依赖选区。
 *
 * ## 为什么只在 [revision] 变化时重建
 * 不能"文本一变就同步"：每次按键都会把文本推给 ViewModel，再把它收回来写进输入框，
 * 就是拿自己刚写出去的东西覆盖自己；而快速输入时收回来的往往是**上一拍**的值。
 * 2026-09-16 实测到连续退格时 `LaunchedEffect` 带着旧文本执行，输入框被整体重置
 * ——文本回滚一个字、光标从删除点跳到文末，用户看到的就是"光标跳到别的行"。
 *
 * [revision]（`GenerateViewModel.UiState.textRevision`）只在外部**整体替换**文本时
 * 前进（复用历史参数 / 导入元数据 / 收藏夹填充），打字不会。于是：
 * - 打字：文本与光标全程留在输入框自己手里，外界一次都不碰；
 * - 外部替换：代数一变，输入框带着新文本重建，光标落到文末（用户接下来要改的多半是末尾）。
 */
@Composable
private fun rememberSyncedField(text: String, revision: Int): MutableState<TextFieldValue> =
    remember(revision) { mutableStateOf(TextFieldValue(text, TextRange(text.length))) }

/** 输入框右上角的收藏按钮：有选中就存标签，没选中就存整条提示词。 */
@Composable
private fun FavoriteSaveButton(
    field: TextFieldValue,
    target: PromptTarget,
    onRequest: (SaveRequest) -> Unit,
) {
    IconButton(
        onClick = {
            val selection = field.selection
            val selected = if (selection.collapsed) {
                ""
            } else {
                field.text.substring(selection.start, selection.end).trim()
            }
            onRequest(
                if (selected.isNotEmpty()) {
                    SaveRequest(
                        kind = PromptFavoriteKind.TAG,
                        content = selected,
                        defaultName = PromptComposition.defaultName(selected).orEmpty(),
                        target = target,
                    )
                } else {
                    SaveRequest(
                        kind = PromptFavoriteKind.PROMPT,
                        content = field.text,
                        defaultName = PromptTitle.titleFromPrompt(field.text).orEmpty(),
                        target = target,
                    )
                },
            )
        },
    ) {
        Icon(
            imageVector = Icons.Default.BookmarkAdd,
            contentDescription = stringResource(R.string.favorite_button_hint),
        )
    }
}

/**
 * 把收藏填回输入框：默认追加到末尾，[replace] 为真时整条替换。
 *
 * 追加是默认动作，因为它是"拼装提示词"时最常用的行为，也不会毁掉用户已经写好的内容。
 *
 * 填到哪个框由**打开收藏夹的入口**（[target]）决定，而不是收藏自己的 target：
 * 拿"从哪存的"当"填到哪去"，会出现"在负向框旁点了收藏夹、内容却进了正向框"
 * 这种看起来像没反应的行为。
 */
internal fun applyFavorite(
    favorite: PromptFavorite,
    replace: Boolean,
    target: PromptTarget,
    forArtist: Boolean = false,
    state: GenerateViewModel.UiState,
    viewModel: GenerateViewModel,
) {
    if (forArtist) {
        val next = if (replace) favorite.content else PromptComposition.append(state.artistPrompt, favorite.content)
        viewModel.replaceArtistPromptText(next)
        return
    }
    val splitEnabled = viewModel.artistPromptSplitEnabled.value
    val current = when (target) {
        PromptTarget.POSITIVE -> if (splitEnabled) state.positiveMainPrompt else state.promptTemplate
        PromptTarget.NEGATIVE -> state.negativeTemplate
    }
    val next = if (replace) {
        favorite.content
    } else {
        PromptComposition.append(current, favorite.content)
    }
    // 走 replacePromptText 而不是 onPromptChange：整体替换要 +1 textRevision，
    // 输入框才会带着新文本重建（见 rememberSyncedField）。
    viewModel.replacePromptText(target, next)
}

/**
 * 提示词输入框的桌面端权重快捷键：`Ctrl + ↑` 加权、`Ctrl + ↓` 减权。
 */
private fun Modifier.promptWeightShortcuts(
    currentValue: () -> TextFieldValue,
    onAdjusted: (TextFieldValue) -> Unit,
): Modifier = onPreviewKeyEvent { event ->
    if (event.type == KeyEventType.KeyDown &&
        (event.isCtrlPressed || event.isMetaPressed) &&
        (event.key == Key.DirectionUp || event.key == Key.DirectionDown)
    ) {
        val current = currentValue()
        val next = adjustPromptWeightAtCursor(
            value = current,
            increase = event.key == Key.DirectionUp,
        )
        if (next != current) {
            onAdjusted(next)
        }
        true
    } else {
        false
    }
}

/**
 * 拖拽图片进入生成面板时浮现的 3 槽位投放栏：
 * 图生图始终可用；Precise / Vibe 在 V5 等不支持模型下自动锁定提示。
 */
@Composable
private fun ReferenceDropSlotsOverlay(
    supportsDirector: Boolean,
    supportsVibe: Boolean,
    hoveredRole: ReferenceRole?,
    onHoverRoleChange: (ReferenceRole, Boolean) -> Unit,
    onDropLocalPath: (String, ReferenceRole) -> Unit,
    onDropUri: (String, ReferenceRole) -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.96f),
        tonalElevation = 8.dp,
        shadowElevation = 8.dp,
        border = BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = Icons.Default.AddPhotoAlternate,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = "松手投放至参考图槽位",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ReferenceDropSlotCard(
                    title = "图生图",
                    subtitle = "底图",
                    enabled = true,
                    hovered = hoveredRole == ReferenceRole.IMG2IMG,
                    onHoverChange = { onHoverRoleChange(ReferenceRole.IMG2IMG, it) },
                    onDropLocalPath = { onDropLocalPath(it, ReferenceRole.IMG2IMG) },
                    onDropUri = { onDropUri(it, ReferenceRole.IMG2IMG) },
                    modifier = Modifier.weight(1f),
                )
                ReferenceDropSlotCard(
                    title = "Precise",
                    subtitle = if (supportsDirector) "角色/画风" else "仅 V4.5",
                    enabled = supportsDirector,
                    hovered = hoveredRole == ReferenceRole.DIRECTOR,
                    onHoverChange = { onHoverRoleChange(ReferenceRole.DIRECTOR, it) },
                    onDropLocalPath = { onDropLocalPath(it, ReferenceRole.DIRECTOR) },
                    onDropUri = { onDropUri(it, ReferenceRole.DIRECTOR) },
                    modifier = Modifier.weight(1f),
                )
                ReferenceDropSlotCard(
                    title = "Vibe",
                    subtitle = if (supportsVibe) "风格迁移" else "仅 V4.5",
                    enabled = supportsVibe,
                    hovered = hoveredRole == ReferenceRole.VIBE,
                    onHoverChange = { onHoverRoleChange(ReferenceRole.VIBE, it) },
                    onDropLocalPath = { onDropLocalPath(it, ReferenceRole.VIBE) },
                    onDropUri = { onDropUri(it, ReferenceRole.VIBE) },
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun ReferenceDropSlotCard(
    title: String,
    subtitle: String,
    enabled: Boolean,
    hovered: Boolean,
    onHoverChange: (Boolean) -> Unit,
    onDropLocalPath: (String) -> Unit,
    onDropUri: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val containerColor = when {
        !enabled -> MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.45f)
        hovered -> MaterialTheme.colorScheme.primaryContainer
        else -> MaterialTheme.colorScheme.surface
    }
    val borderColor = when {
        !enabled -> MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
        hovered -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)
    }
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = containerColor,
        border = BorderStroke(if (hovered && enabled) 2.dp else 1.dp, borderColor),
        modifier = modifier.imageUriDropTarget(
            enabled = enabled,
            onDragStateChange = onHoverChange,
            onDropLocalPath = onDropLocalPath,
            onDropUri = onDropUri,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                if (!enabled) {
                    Icon(
                        imageVector = Icons.Default.Lock,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                        modifier = Modifier.size(13.dp),
                    )
                }
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelLarge,
                    color = if (enabled) {
                        if (hovered) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = if (enabled) {
                    if (hovered) MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.85f)
                    else MaterialTheme.colorScheme.onSurfaceVariant
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
