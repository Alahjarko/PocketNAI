package net.pocketnai.ui.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.geometry.Offset
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.CallSplit
import androidx.compose.material.icons.automirrored.filled.MenuOpen
import androidx.compose.material.icons.automirrored.filled.Reply
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.AutoAwesomeMosaic
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.window.Dialog
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import net.pocketnai.ui.common.imageUriDropTarget
import net.pocketnai.ui.common.onSecondaryClick
import net.pocketnai.ui.generate.HistoryImagePickerDialog
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import net.pocketnai.ui.motion.sharedImage
import net.pocketnai.ui.motion.sharedImageRequest
import net.pocketnai.ui.motion.LocalImageMotion
import net.pocketnai.ui.motion.ImageOriginPreview
import net.pocketnai.ui.motion.imageMotionChrome
import net.pocketnai.domain.chat.*
import net.pocketnai.ui.comic.ComicReview
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(viewModel: ChatViewModel, resolveImage: (String) -> File, onOpenImage: (String, List<String>) -> Unit,
    onOpenComic: (String) -> Unit = {}, onOpenSettings: (() -> Unit)? = null) {
    // Streaming chunks belong to their own lazy item, not the header/editor/history.
    val chrome = remember(viewModel) { viewModel.state.map { it.copy(partial = null) }.distinctUntilChanged() }
    val state by chrome.collectAsStateWithLifecycle(initialValue = viewModel.state.value.copy(partial = null))
    val config by viewModel.config.collectAsStateWithLifecycle()
    val catalog by viewModel.providers.collectAsStateWithLifecycle()
    val keyRevision by viewModel.credentialRevision.collectAsStateWithLifecycle()
    val hasKey = remember(catalog, keyRevision) { viewModel.hasKey() }
    var modelsOpen by remember { mutableStateOf(false) }
    var sessionsOpen by remember { mutableStateOf(false) }
    var imagesOpen by remember { mutableStateOf(false) }
    var contextSheetOpen by remember { mutableStateOf(false) }
    var skillsOpen by rememberSaveable { mutableStateOf(false) }
    var input by rememberSaveable(state.current?.id, stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(state.draftText, androidx.compose.ui.text.TextRange(state.draftSelectionStart, state.draftSelectionEnd)))
    }
    // Keep the live IME composition locally; storage only carries text and selection.
    LaunchedEffect(state.current?.id, state.draftText) {
        if (input.text != state.draftText) input = TextFieldValue(state.draftText,
            androidx.compose.ui.text.TextRange(state.draftSelectionStart, state.draftSelectionEnd))
    }
    var galleryPicker by remember { mutableStateOf(false) }
    var viewingAttachment by remember { mutableStateOf<ChatAttachment?>(null) }
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val context = LocalContext.current
    val photoPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri -> uri?.let { viewModel.addPhoto(it.toString()) } }
    var editingEntryId by rememberSaveable(state.current?.id) { mutableStateOf<String?>(null) }
    var revealedActionEntryId by remember(state.current?.id) { mutableStateOf<String?>(null) }
    var deleteId by remember { mutableStateOf<String?>(null) }
    var reading by remember { mutableStateOf<Pair<String, String>?>(null) }
    var anchorTurnRequested by remember(state.current?.id) { mutableStateOf(false) }
    var viewportHeightPx by remember { mutableIntStateOf(0) }
    val density = LocalDensity.current
    val scrollSession = rememberChatScrollSession(state.current?.id)
    var following by scrollSession.following
    val list = scrollSession.list
    var dragging by remember(list) { mutableStateOf(false) }
    val userScroll = remember(list) { object : NestedScrollConnection {
        override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
            if (source == NestedScrollSource.UserInput && available.y > 0f) following = false
            return Offset.Zero
        }
    } }
    val entries = state.current?.entries.orEmpty()
    val comicLinks = remember(entries) { entries.mapNotNull { e -> e.comicBookId?.let { it to e.id } }.toMap() }
    val systemPromptChars = remember(viewModel, state.current?.id, state.skills, state.pinnedSkillIds) {
        viewModel.estimatedSystemPromptChars()
    }
    val historyEstimate = remember(config, entries, systemPromptChars) {
        KnownModelCatalog.historyEstimate(config, entries, systemPromptChars)
    }
    val contextStatus = remember(historyEstimate, input.text, state.draftAttachments) {
        historyEstimate.withDraft(input.text, state.draftAttachments)
    }
    val timelineMeta = remember(entries) { computeTimelineMetadata(entries) }
    val anchorSpacerVisible = anchorTurnRequested && state.busy && state.pending == null && state.pendingLab == null && state.pendingComic == null && entries.size >= 3
    LaunchedEffect(state.busy, state.pending, state.pendingLab, state.pendingComic) {
        if (!state.busy || state.pending != null || state.pendingLab != null || state.pendingComic != null) anchorTurnRequested = false
    }
    val lastUserEntryId = entries.lastOrNull { it.role == "user" }?.id
    LaunchedEffect(lastUserEntryId, anchorSpacerVisible) {
        if (anchorSpacerVisible && lastUserEntryId != null && following && !dragging) {
            val targetIdx = entries.indexOfLast { it.id == lastUserEntryId }
            if (targetIdx >= 0) {
                withFrameNanos { }
                runCatching { list.animateScrollToItem(targetIdx, scrollOffset = 0) }
            }
        }
    }
    LaunchedEffect(state.current?.id) {
        launch { entries.takeLast(4).forEach { warmChatMarkdown(it.content) } }
        withFrameNanos { }
        if (following && list.layoutInfo.totalItemsCount > 0) list.scrollToItem(list.layoutInfo.totalItemsCount - 1)
    }
    LaunchedEffect(list) {
        list.interactionSource.interactions.collect { interaction ->
            when (interaction) {
                is DragInteraction.Start -> { dragging = true; following = false }
                is DragInteraction.Stop, is DragInteraction.Cancel -> dragging = false
            }
        }
    }
    LaunchedEffect(list) {
        snapshotFlow { !dragging && !list.isScrollInProgress && !list.canScrollForward && list.layoutInfo.totalItemsCount > 0 }
            .collect { settledAtBottom -> if (settledAtBottom) following = true }
    }
    // Follow actual layout changes, without a 160ms polling jump or token-triggered resets.
    LaunchedEffect(list) {
        snapshotFlow {
            val info = list.layoutInfo
            val activeAnchor = anchorSpacerVisible
            val contentEndIdx = if (activeAnchor) (info.totalItemsCount - 2).coerceAtLeast(0) else info.totalItemsCount - 1
            val distance = when {
                info.totalItemsCount == 0 || !list.canScrollForward -> 0
                activeAnchor -> {
                    val lastContent = info.visibleItemsInfo.lastOrNull { it.index <= contentEndIdx }
                    if (lastContent == null) 0
                    else if (lastContent.index < contentEndIdx) Int.MAX_VALUE
                    else (lastContent.offset + lastContent.size + 16 - info.viewportEndOffset).coerceAtLeast(0)
                }
                else -> {
                    val last = info.visibleItemsInfo.lastOrNull()
                    if (last == null) 0 else if (last.index < info.totalItemsCount - 1) Int.MAX_VALUE
                    else (last.offset + last.size + info.afterContentPadding - info.viewportEndOffset).coerceAtLeast(0)
                }
            }
            Triple(following && reading == null, info.totalItemsCount, distance)
        }.collect { (follow, count, distance) ->
            if (follow && count > 0 && distance > 0) {
                try {
                    // layoutInfo can publish while LazyColumn is still laying out its children.
                    // Defer the scroll to a new frame and use fresh bounds, never re-enter layout.
                    withFrameNanos { }
                    if (!following || reading != null || dragging) return@collect
                    val info = list.layoutInfo
                    val activeAnchor = anchorSpacerVisible
                    val targetIdx = if (activeAnchor) (info.totalItemsCount - 2).coerceAtLeast(0) else info.totalItemsCount - 1
                    val last = info.visibleItemsInfo.lastOrNull { it.index <= targetIdx } ?: return@collect
                    if (last.index < targetIdx) list.scrollToItem(targetIdx)
                    else {
                        val pad = if (activeAnchor) 16 else info.afterContentPadding
                        val remaining = last.offset + last.size + pad - info.viewportEndOffset
                        if (remaining > 0) list.scrollBy(remaining.toFloat())
                    }
                } catch (_: CancellationException) {
                    // User dragging wins the scroll mutex; the follow observer stays alive.
                    currentCoroutineContext().ensureActive()
                }
            }
        }
    }
    val sfw = net.pocketnai.ui.safety.LocalSfwDisplay.current
    val chatHaptics = net.pocketnai.ui.motion.rememberPocketHaptics()
    val enterToSendFlow = remember(context) {
        (context.applicationContext as? net.pocketnai.PocketNaiApplication)?.container?.settingsStore?.chatEnterToSend
    }
    val fallbackEnterToSendFlow = remember { MutableStateFlow(true) }
    val enterToSend by (enterToSendFlow ?: fallbackEnterToSendFlow).collectAsStateWithLifecycle()
    var sidebarOpen by rememberSaveable { mutableStateOf(true) }
    var dragOver by remember { mutableStateOf(false) }
    val openAttachment: (ChatAttachment) -> Unit = { attachment ->
        if (sfw.masks(resolveImage(attachment.relativePath), attachment.hasSensitivePrompt)) {
            chatHaptics.tick()
        }
        viewingAttachment = attachment
    }
    fun quoteIntoInput(raw: String) {
        val excerpt = raw.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .take(3)
            .joinToString("\n") { "> ${it.take(90)}" }
        if (excerpt.isBlank()) return
        chatHaptics.tick()
        val nextText = if (input.text.isBlank()) "$excerpt\n\n" else "${input.text.trimEnd()}\n\n$excerpt\n\n"
        val nextVal = TextFieldValue(nextText, androidx.compose.ui.text.TextRange(nextText.length))
        input = nextVal
        viewModel.updateDraft(nextVal.text, nextVal.selection.start, nextVal.selection.end)
    }
    val showStop = state.showStop(input.text)
    fun submit() {
        if (!hasKey || config.model.isBlank()) { modelsOpen = true; return }
        if (showStop || state.importingAttachment || (input.text.isBlank() && state.draftAttachments.isEmpty())) return
        editingEntryId = null
        revealedActionEntryId = null
        following = true
        anchorTurnRequested = true
        viewModel.send(input.text, state.approvalId)
    }
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown &&
                    (event.isCtrlPressed || event.isMetaPressed) &&
                    !event.isAltPressed &&
                    !event.isShiftPressed &&
                    event.key == Key.N
                ) {
                    if (!state.busy && !state.switchingConversation && !state.importingAttachment) {
                        chatHaptics.tick()
                        viewModel.newConversation()
                    }
                    true
                } else {
                    false
                }
            },
    ) {
        val deviceProfile = net.pocketnai.ui.common.rememberScopedDeviceProfile(maxWidth, maxHeight)
        val isWide = deviceProfile.useWideChatSidebar
        val compactComposerRow = maxWidth < 420.dp
        LaunchedEffect(isWide) {
            if (isWide) sessionsOpen = false
        }
        Row(Modifier.fillMaxSize()) {
            if (isWide) {
                AnimatedVisibility(
                    visible = sidebarOpen,
                    enter = expandHorizontally(tween(200, easing = FastOutSlowInEasing)) + fadeIn(tween(150)),
                    exit = shrinkHorizontally(tween(180, easing = FastOutSlowInEasing)) + fadeOut(tween(120)),
                ) {
                    Row(Modifier.fillMaxHeight()) {
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainerLowest,
                            modifier = Modifier.width(260.dp).fillMaxHeight().testTag("chat-history-sidebar"),
                        ) {
                            Column(
                                modifier = Modifier.fillMaxSize().padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
                                ) {
                                    Icon(
                                        Icons.Default.History,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(20.dp),
                                    )
                                    Text("历史对话", style = MaterialTheme.typography.titleMedium)
                                }
                                ChatHistorySidebarContent(
                                    state = state,
                                    vm = viewModel,
                                    onDelete = { deleteId = it },
                                    modifier = Modifier.weight(1f).fillMaxWidth(),
                                )
                            }
                        }
                        VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                    }
                }
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .imageUriDropTarget(
                        enabled = !state.busy && !state.importingAttachment && !state.switchingConversation && state.current != null,
                        onDragStateChange = { dragOver = it },
                        onDropLocalPath = { dropped ->
                            val filesRoot = runCatching { context.filesDir.canonicalPath }.getOrNull()
                            val relative = if (filesRoot != null && dropped.startsWith(filesRoot + File.separator)) {
                                dropped.removePrefix(filesRoot + File.separator)
                            } else {
                                dropped
                            }
                            viewModel.addGalleryImage(relative)
                        },
                        onDropUri = { uri -> viewModel.addPhoto(uri) },
                    ),
            ) {
                ChatPageLayout(header = {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (isWide) {
                            IconButton(
                                onClick = { chatHaptics.tick(); sidebarOpen = !sidebarOpen },
                                modifier = Modifier
                                    .testTag("chat-sidebar-toggle")
                                    .background(MaterialTheme.colorScheme.surfaceContainerHigh, CircleShape),
                            ) {
                                Icon(
                                    if (sidebarOpen) Icons.AutoMirrored.Filled.MenuOpen else Icons.Default.Forum,
                                    if (sidebarOpen) "收起历史对话" else "展开历史对话",
                                )
                            }
                        } else {
                            IconButton(
                                onClick = { chatHaptics.tick(); sessionsOpen = true },
                                modifier = Modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh, CircleShape),
                            ) {
                                Icon(Icons.Default.Forum, "历史对话")
                            }
                        }
                        Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Icon(Icons.Default.AutoAwesome, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                                Text(config.assistantName.ifBlank { "绘伴" }, style = MaterialTheme.typography.titleMedium, maxLines = 1)
                            }
                            TextButton(onClick = { modelsOpen = true }, enabled = !state.busy,
                                modifier = Modifier.testTag("chat-model-picker"), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) {
                                val providerName = catalog.providers.firstOrNull { it.id == catalog.activeProviderId }?.name
                                Text(if (config.model.isBlank()) "选择模型" else "${providerName.orEmpty()} · ${config.model}",
                                    modifier = Modifier.weight(1f, fill = false), style = MaterialTheme.typography.labelSmall,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Icon(Icons.Default.ArrowDropDown, "切换模型", Modifier.size(18.dp))
                            }
                        }
                        IconButton(onClick = { chatHaptics.tick(); imagesOpen = true }, modifier = Modifier.testTag("chat-image-history").background(MaterialTheme.colorScheme.surfaceContainerHigh, CircleShape)) {
                            Icon(Icons.Default.PhotoLibrary, "打开对话图片记录")
                        }
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f))
                }, messages = {
                    val boardPromptSnapshot = remember(entries.size, state.current?.id) {
                        if (entries.isEmpty()) runCatching { viewModel.promptSnapshot().beforePrompt }.getOrDefault("") else ""
                    }
                    LazyColumn(
                        state = list,
                        modifier = Modifier
                            .fillMaxSize()
                            .onSizeChanged { viewportHeightPx = it.height }
                            .nestedScroll(userScroll)
                            .testTag("chat-messages"),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 18.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        if (entries.isEmpty()) item(key = "zero-state") {
                            if (!hasKey || config.model.isBlank()) {
                                Column(
                                    Modifier.fillMaxWidth().padding(vertical = 48.dp, horizontal = 12.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    Surface(
                                        shape = RoundedCornerShape(24.dp),
                                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Column(
                                            Modifier.padding(horizontal = 24.dp, vertical = 28.dp),
                                            horizontalAlignment = Alignment.CenterHorizontally,
                                            verticalArrangement = Arrangement.spacedBy(10.dp),
                                        ) {
                                            Box(
                                                Modifier.size(48.dp).background(MaterialTheme.colorScheme.primaryContainer, CircleShape),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Icon(
                                                    Icons.Default.AutoAwesome,
                                                    contentDescription = null,
                                                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                                    modifier = Modifier.size(24.dp),
                                                )
                                            }
                                            Text("开始前先连接模型", style = MaterialTheme.typography.titleMedium)
                                            Text(
                                                "配置对话模型提供商与人格后即可开始协作创作",
                                                style = MaterialTheme.typography.bodyMedium,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                            if (onOpenSettings != null) {
                                                Spacer(Modifier.height(4.dp))
                                                FilledTonalButton(onClick = onOpenSettings) {
                                                    Icon(Icons.Default.Tune, null, Modifier.size(18.dp))
                                                    Spacer(Modifier.width(6.dp))
                                                    Text("前往连接与人格")
                                                }
                                            }
                                        }
                                    }
                                }
                            } else {
                                ChatZeroStateStarters(
                                    assistantName = config.assistantName,
                                    boardPrompt = boardPromptSnapshot,
                                    hasDraftAttachments = state.draftAttachments.isNotEmpty(),
                                    onSelectStarter = { promptText, skillId, openGallery ->
                                        chatHaptics.tick()
                                        skillId?.let(viewModel::pinSkill)
                                        val nextVal = TextFieldValue(promptText, androidx.compose.ui.text.TextRange(promptText.length))
                                        input = nextVal
                                        viewModel.updateDraft(nextVal.text, nextVal.selection.start, nextVal.selection.end)
                                        if (openGallery) galleryPicker = true
                                    },
                                )
                            }
                        }
                        items(entries, key = { it.id }, contentType = { it.role }) { entry ->
                            Box(
                                modifier = Modifier.animateItem(
                                    fadeInSpec = tween(160),
                                    fadeOutSpec = tween(100),
                                    placementSpec = androidx.compose.animation.core.spring(dampingRatio = 0.86f, stiffness = 540f),
                                ),
                            ) {
                                ChatTimelineEntry(
                                    entry = entry,
                                    openLinkedComic = onOpenComic,
                                    openComic = entry.comicBookId?.takeIf { comicLinks[it] == entry.id }?.let { id -> { onOpenComic(id) } },
                                    viewModel = viewModel,
                                    resolveImage = resolveImage,
                                    onOpenImage = onOpenImage,
                                    onRead = { title, text -> reading = title to text },
                                    onOpenAttachment = openAttachment,
                                    busy = state.busy || state.switchingConversation,
                                    isEditing = editingEntryId == entry.id,
                                    actionsPinnedVisible = entry.id in timelineMeta.latestActionEntryIds || revealedActionEntryId == entry.id,
                                    onToggleActions = {
                                        revealedActionEntryId = if (revealedActionEntryId == entry.id) null else entry.id
                                    },
                                    sibling = timelineMeta.siblingByEntryId[entry.id],
                                    onSwitchSibling = { userEntryId, targetIdx ->
                                        editingEntryId = null
                                        viewModel.switchTurnVariant(userEntryId, targetIdx)
                                    },
                                    toolStep = timelineMeta.toolStepByEntryId[entry.id],
                                    turnStartedAtMs = state.turnStartedAtMs,
                                    onEdit = { editingEntryId = it.id },
                                    onCancelEdit = { editingEntryId = null },
                                    onSaveEditOnly = { target, newText ->
                                        viewModel.editEntry(target.id, newText, resend = false)
                                        editingEntryId = null
                                    },
                                    onSaveEditAndResend = { target, newText ->
                                        if (!hasKey || config.model.isBlank()) {
                                            editingEntryId = null
                                            modelsOpen = true
                                        } else {
                                            editingEntryId = null
                                            following = true
                                            anchorTurnRequested = true
                                            viewModel.editEntry(target.id, newText, resend = true)
                                        }
                                    },
                                    onQuote = { target ->
                                        if (target.content.isNotBlank()) quoteIntoInput(target.content)
                                    },
                                    onRetry = {
                                        if (!hasKey || config.model.isBlank()) {
                                            modelsOpen = true
                                        } else {
                                            editingEntryId = null
                                            following = true
                                            anchorTurnRequested = true
                                            viewModel.retryEntry(it.id)
                                        }
                                    },
                                    onBranch = { viewModel.branchFrom(it.id) },
                                )
                            }
                        }
                        state.streamId?.let { responseId -> item(key = responseId, contentType = "assistant") {
                            ChatTimelineEntry(
                                entry = null,
                                viewModel = viewModel,
                                resolveImage = resolveImage,
                                onOpenImage = onOpenImage,
                                onRead = { title, text -> reading = title to text },
                                onOpenAttachment = openAttachment,
                                busy = true,
                                turnStartedAtMs = state.turnStartedAtMs,
                            )
                        } }
                        state.pending?.let { pending -> item(key = "pending-plan") {
                            ChatImagePlanCard(pending.plan, { viewModel.confirmImage(pending.callId, true) },
                                { viewModel.confirmImage(pending.callId, false) }, { title, text -> reading = title to text },
                                resolveImage = resolveImage, comicTitle = pending.comicTitle,
                                region = pending.region, reviewModel = pending.reviewModel,
                                onConfirmReview = { viewModel.confirmImage(pending.callId, true, inspect = true) })
                        } }
                        state.pendingComic?.let { pending -> item(key = pending.id) {
                            Card(Modifier.fillMaxWidth().testTag("comic-approval")) {
                                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    val change = pending.change
                                    if (pending.imagePath != null) {
                                        Text("发送 ${pending.title} 给 ${pending.model} 复核", style = MaterialTheme.typography.titleMedium)
                                        net.pocketnai.ui.safety.SfwAsyncImage(file = resolveImage(pending.imagePath),
                                            contentDescription = "待复核图片", modifier = Modifier.fillMaxWidth().height(148.dp),
                                            contentScale = androidx.compose.ui.layout.ContentScale.Fit)
                                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                            TextButton({ viewModel.confirmComic(pending.id, ComicReview.Cancel) }) { Text("取消") }
                                            Button({ viewModel.confirmComic(pending.id, ComicReview.Vision) },
                                                Modifier.testTag("image-approve")) { Text("本轮允许审图") }
                                        }
                                    } else if (change != null) {
                                        val batch = pending.changes.size > 1
                                        val slot = change.panel?.let { " · 第${it}格" }.orEmpty()
                                        val title = if (batch) "${change.title} · 替换 ${pending.changes.size} 处底图"
                                            else "${change.title} · 第${change.page}页$slot"
                                        Text(title, style = MaterialTheme.typography.titleMedium)
                                        if (batch) {
                                            Text(pending.changes.map { it.page }.distinct().joinToString("、", "第 ", " 页"),
                                                style = MaterialTheme.typography.bodySmall)
                                            LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                                items(pending.changes) { item ->
                                                    Column(Modifier.width(131.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                                        Text("第 ${item.page} 页" + (item.panel?.let { " · 第 $it 格" } ?: ""),
                                                            style = MaterialTheme.typography.labelMedium)
                                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                                            for (path in listOf(item.before, checkNotNull(item.after))) {
                                                                if (path != item.before) Text(" → ")
                                                                net.pocketnai.ui.safety.SfwAsyncImage(resolveImage(path),
                                                                    if (path == item.before) "原图" else item.refId,
                                                                    Modifier.weight(1f).height(88.dp), contentScale = ContentScale.Fit)
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        } else if (change.after == null) {
                                            Text("删除第 ${change.page} 页及文字图层？画廊原图保留。")
                                        } else {
                                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                                for ((label, path) in listOf("原图" to change.before, change.refId.orEmpty() to change.after)) {
                                                    Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                                                        net.pocketnai.ui.safety.SfwAsyncImage(resolveImage(path), label,
                                                            Modifier.fillMaxWidth().height(148.dp))
                                                        Text(label, style = MaterialTheme.typography.labelMedium)
                                                    }
                                                }
                                            }
                                        }
                                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                            TextButton({ viewModel.confirmReplacement(pending.id, false) }) { Text("取消") }
                                            if (change.after == null) {
                                                Button({ viewModel.confirmReplacement(pending.id, true) },
                                                    Modifier.testTag("comic-delete")) { Text("删除此页") }
                                            } else Button({ viewModel.confirmReplacement(pending.id, true) },
                                                Modifier.testTag("comic-replace")) { Text(if (batch) "全部替换" else "替换底图") }
                                        }
                                    } else if (pending.appendPages > 0) {
                                        Text("《${pending.title}》 · 追加 ${pending.appendPages} 页", style = MaterialTheme.typography.titleMedium)
                                        Text("使用已有图片组装页面，不消耗生图额度", style = MaterialTheme.typography.bodyMedium)
                                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                            TextButton({ viewModel.confirmComic(pending.id, ComicReview.Cancel) }) { Text("取消") }
                                            Button({ viewModel.confirmComic(pending.id, ComicReview.Text) },
                                                Modifier.testTag("comic-append")) { Text("允许追加") }
                                        }
                                    } else if (pending.outline) {
                                        Text("《${pending.title}》 · ${pending.pages} 页", style = MaterialTheme.typography.titleMedium)
                                        Text("本轮向 ${pending.model} 发送画风、分镜和台词节选", style = MaterialTheme.typography.bodyMedium)
                                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                            TextButton({ viewModel.confirmComic(pending.id, ComicReview.Cancel) }) { Text("取消") }
                                            Button({ viewModel.confirmComic(pending.id, ComicReview.Text) },
                                                Modifier.testTag("comic-outline")) { Text("发送剧本摘要") }
                                        }
                                    } else {
                                        Text("${pending.title} · ${pending.pages} 页", style = MaterialTheme.typography.titleMedium)
                                        Text(
                                            if (config.visionReviewEnabled) "审图会把本轮漫画校样发给 ${pending.model}"
                                            else "当前已关闭看图审图，仅向 ${pending.model} 发送文字与布局数据",
                                            style = MaterialTheme.typography.bodyMedium,
                                        )
                                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                            TextButton({ viewModel.confirmComic(pending.id, ComicReview.Cancel) }) { Text("取消") }
                                            if (config.visionReviewEnabled) {
                                                TextButton({ viewModel.confirmComic(pending.id, ComicReview.Text) }) { Text("仅排字") }
                                                Button({ viewModel.confirmComic(pending.id, ComicReview.Vision) },
                                                    Modifier.testTag("comic-approve")) { Text("审图排字") }
                                            } else {
                                                Button({ viewModel.confirmComic(pending.id, ComicReview.Text) },
                                                    Modifier.testTag("comic-approve")) { Text("仅排字") }
                                            }
                                        }
                                    }
                                }
                            }
                        } }
                        state.pendingLab?.let { pending -> item(key = pending.id) {
                            Card(Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text("抽卡实验室", style = MaterialTheme.typography.titleMedium)
                                    net.pocketnai.ui.artistlab.LabApprovalDetails(pending.approval)
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                        TextButton(onClick = { viewModel.confirmLab(pending.id, false) }) { Text("取消") }
                                        Button(onClick = { viewModel.confirmLab(pending.id, true) }) {
                                            Text("确认抽卡 ${pending.approval.remaining} 次")
                                        }
                                    }
                                }
                            }
                        } }
                        if (state.busy && state.pending == null && state.pendingLab == null && state.pendingComic == null) item(key = "activity", contentType = "activity") {
                            if (state.generating && entries.lastOrNull()?.comicQueue != null) {
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    Box(Modifier.weight(1f)) { ChatReplyIndicator(state.phase) }
                                    TextButton(onClick = viewModel::stop, enabled = !state.stoppingImages,
                                        modifier = Modifier.testTag("comic-pause")) { Text("暂停") }
                                }
                            } else ChatReplyIndicator(state.phase)
                        }
                        if (state.stoppingImages) item(key = "stopping") { Text("将在当前图片完成后停止，剩余图片不会发送", style = MaterialTheme.typography.bodySmall) }
                        state.error?.let { error -> item(key = "error-banner") {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(error, color = MaterialTheme.colorScheme.error, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                                IconButton(onClick = viewModel::dismissError) { Icon(Icons.Default.Close, "关闭错误提示") }
                            }
                        } }
                        if (anchorSpacerVisible) {
                            item(key = "turn-anchor-spacer", contentType = "spacer") {
                                val spacerHeight = with(density) { (viewportHeightPx * 0.50f).toDp().coerceIn(180.dp, 360.dp) }
                                Spacer(Modifier.height(spacerHeight))
                            }
                        }
                    }
                }, floating = {
                    ChatJumpToLatest(visible = !following && (entries.isNotEmpty() || state.busy), onClick = { following = true })
                }, composer = {
                    ChatComposer(value = input, onValueChange = { input = it; viewModel.updateDraft(it.text, it.selection.start, it.selection.end) }, assistantName = config.assistantName,
                        editingEnabled = !state.switchingConversation && state.current != null,
                        enterToSend = enterToSend,
                        busy = showStop, generating = state.generating, importing = state.importingAttachment || state.switchingConversation || state.current == null,
                        hasAttachments = state.draftAttachments.isNotEmpty(), onSend = { submit() }, onStop = viewModel::stop,
                        attachments = {
                        val activePinnedSkills = remember(state.skills, state.pinnedSkillIds) {
                            state.skills.filter { it.id in state.pinnedSkillIds }
                        }
                        if (activePinnedSkills.isNotEmpty()) {
                            LazyRow(
                                modifier = Modifier.fillMaxWidth().testTag("chat-pinned-skills-strip"),
                                contentPadding = PaddingValues(start = 14.dp, top = 10.dp, end = 14.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                items(activePinnedSkills, key = { "pinned:${it.id}" }) { skill ->
                                    InputChip(
                                        selected = true,
                                        onClick = { viewModel.togglePinnedSkill(skill.id) },
                                        leadingIcon = {
                                            Icon(Icons.Outlined.Extension, null, Modifier.size(14.dp))
                                        },
                                        label = { Text(if (skill.id == ComicTools.SKILL) "漫画 · ${state.comicMode.title}" else skill.name,
                                            style = MaterialTheme.typography.labelSmall) },
                                        trailingIcon = {
                                            Icon(Icons.Default.Close, "取消挂载 ${skill.name}", Modifier.size(14.dp))
                                        },
                                        modifier = Modifier.height(28.dp),
                                    )
                                }
                            }
                        }
                        if (state.selectedComics.isNotEmpty()) LazyRow(
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            items(state.selectedComics.keys.toList(), key = { it }) { id ->
                                InputChip(selected = true, enabled = !state.busy, onClick = {
                                    viewModel.selectComics(state.selectedComics.keys.filterNot { it == id })
                                }, label = {
                                    Text(state.selectedComics[id].orEmpty(), Modifier.widthIn(max = 150.dp), maxLines = 1,
                                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                                }, trailingIcon = { Icon(Icons.Default.Close, "移除漫画", Modifier.size(14.dp)) })
                            }
                        }
                        if (state.draftAttachments.isNotEmpty()) LazyRow(Modifier.fillMaxWidth().testTag("chat-attachment-strip"),
                            contentPadding = PaddingValues(start = 14.dp, top = 12.dp, end = 14.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            items(state.draftAttachments, key = { it.id }) { attachment ->
                                Box(Modifier.size(80.dp)) {
                                    net.pocketnai.ui.safety.SfwAsyncImage(resolveImage(attachment.relativePath), if (attachment.promptContext != null) "待发送图片，已附生成参数" else "待发送图片", sensitive = attachment.hasSensitivePrompt, contentScale = ContentScale.Crop,
                                        modifier = Modifier.fillMaxSize().clip(RoundedCornerShape(12.dp)).clickable { openAttachment(attachment) })
                                    if (attachment.promptContext != null) AttachmentParametersButton(Modifier.align(Alignment.BottomStart).padding(3.dp)) { openAttachment(attachment) }
                                    IconButton(onClick = { viewModel.removeAttachment(attachment.id) }, enabled = !state.busy && !state.importingAttachment,
                                        modifier = Modifier.align(Alignment.TopEnd).size(32.dp).background(MaterialTheme.colorScheme.surface.copy(alpha = 0.85f), CircleShape).testTag("chat-remove-attachment")) {
                                        Icon(Icons.Default.Close, "移除图片", modifier = Modifier.size(18.dp))
                                    }
                                }
                            }
                        }
                        net.pocketnai.ui.common.AnimatedDisclosure(state.importingAttachment) {
                            LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 20.dp))
                        }
                        }, leadingActions = {
                            val canAttach = !state.busy && !state.importingAttachment && !state.switchingConversation && state.current != null
                            val pinnedCount = state.pinnedSkillIds.size
                            Row(
                                modifier = Modifier.padding(start = 6.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Surface(
                                    onClick = {
                                        focus.clearFocus()
                                        keyboard?.hide()
                                        photoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                                    },
                                    enabled = canAttach,
                                    shape = CircleShape,
                                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier
                                        .then(if (compactComposerRow) Modifier.size(34.dp) else Modifier.height(34.dp))
                                        .testTag("chat-attach-button"),
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = if (compactComposerRow) 0.dp else 10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.Center,
                                    ) {
                                        Icon(
                                            imageVector = Icons.Outlined.PhotoLibrary,
                                            contentDescription = "从系统相册选择",
                                            modifier = Modifier.size(16.dp),
                                        )
                                        if (!compactComposerRow) {
                                            Spacer(Modifier.width(5.dp))
                                            Text("相册", style = MaterialTheme.typography.labelMedium)
                                        }
                                    }
                                }
                                Surface(
                                    onClick = {
                                        focus.clearFocus()
                                        keyboard?.hide()
                                        galleryPicker = true
                                    },
                                    enabled = canAttach,
                                    shape = CircleShape,
                                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier
                                        .then(if (compactComposerRow) Modifier.size(34.dp) else Modifier.height(34.dp))
                                        .testTag("chat-attach-gallery"),
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = if (compactComposerRow) 0.dp else 10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.Center,
                                    ) {
                                        Icon(
                                            imageVector = Icons.Outlined.AutoAwesomeMosaic,
                                            contentDescription = "从软件画廊选择",
                                            modifier = Modifier.size(16.dp),
                                        )
                                        if (!compactComposerRow) {
                                            Spacer(Modifier.width(5.dp))
                                            Text("画廊", style = MaterialTheme.typography.labelMedium)
                                        }
                                    }
                                }
                                Surface(
                                    onClick = {
                                        focus.clearFocus()
                                        keyboard?.hide()
                                        chatHaptics.tick()
                                        skillsOpen = true
                                    },
                                    enabled = !state.switchingConversation && state.current != null,
                                    shape = CircleShape,
                                    color = if (pinnedCount > 0) {
                                        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.85f)
                                    } else {
                                        MaterialTheme.colorScheme.surfaceContainerHigh
                                    },
                                    contentColor = if (pinnedCount > 0) {
                                        MaterialTheme.colorScheme.onPrimaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    modifier = Modifier.height(34.dp).testTag("chat-skills-button"),
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 9.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        Icon(
                                            imageVector = Icons.Outlined.Extension,
                                            contentDescription = "创作技能",
                                            modifier = Modifier.size(15.dp),
                                        )
                                        Text(
                                            text = if (pinnedCount > 0) "技能·$pinnedCount" else "技能",
                                            style = MaterialTheme.typography.labelSmall,
                                            maxLines = 1,
                                        )
                                    }
                                }
                            }
                        }, trailingActions = {
                            ChatComposerStatusControls(
                                config = config,
                                status = contextStatus,
                                enabled = !state.switchingConversation && state.current != null,
                                onOpenSheet = {
                                    focus.clearFocus()
                                    keyboard?.hide()
                                    chatHaptics.tick()
                                    contextSheetOpen = true
                                },
                            )
                        })
                })
                if (dragOver) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(12.dp)
                            .border(2.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(24.dp))
                            .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.2f), RoundedCornerShape(24.dp)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.primaryContainer,
                            shadowElevation = 4.dp,
                        ) {
                            Text(
                                "松手添加到对话附件",
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp),
                            )
                        }
                    }
                }
            }
        }
    }
    if (modelsOpen) ChatModelPicker(viewModel) { modelsOpen = false }
    if (skillsOpen) ChatSkillsSheet(viewModel) { skillsOpen = false }
    if (contextSheetOpen) {
        ChatContextAndThinkingSheet(
            config = config,
            status = contextStatus,
            busy = state.busy,
            hasModel = config.model.isNotBlank(),
            onSelectEffort = { effort -> viewModel.updateActiveModel(thinkingEffort = effort) },
            onUpdateContextTokens = { tokens -> viewModel.updateActiveModel(contextTokens = tokens) },
            onOpenModelPicker = { modelsOpen = true },
            onOpenSettings = onOpenSettings,
            onDismiss = { contextSheetOpen = false },
        )
    }
    if (sessionsOpen) ChatHistorySheet(state, viewModel, onDelete = { deleteId = it }) { sessionsOpen = false }
    if (imagesOpen) ModalBottomSheet(onDismissRequest = { imagesOpen = false }) {
        LaunchedEffect(Unit) { viewModel.loadImageHistory() }
        val images = state.historyImages
        Text("对话生成的图片", style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(20.dp))
        if (images.isEmpty()) Text("这里会显示聊天中生成的图片", modifier = Modifier.padding(20.dp))
        LazyVerticalGrid(columns = GridCells.Fixed(2), modifier = Modifier.fillMaxWidth().heightIn(max = 560.dp),
            contentPadding = PaddingValues(16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(images, key = { it.imageId }) { image ->
                val file = resolveImage(image.relativePath)
                net.pocketnai.ui.safety.SfwAsyncImage(file, "聊天生成的图片", contentScale = ContentScale.Crop,
                    modifier = Modifier.aspectRatio(0.85f).clip(RoundedCornerShape(18.dp)).clickable {
                        if (sfw.masks(file)) chatHaptics.tick()
                        imagesOpen = false
                        onOpenImage(image.imageId, availableChatImageOrder(images, resolveImage))
                    })
            }
        }
        Spacer(Modifier.height(32.dp))
    }
    deleteId?.let { id -> AlertDialog(onDismissRequest = { deleteId = null }, title = { Text("删除此对话？") },
        text = { Text("该对话的消息会被删除，图库中的图片仍会保留。") },
        confirmButton = { TextButton(onClick = { viewModel.deleteConversation(id); deleteId = null }) { Text("删除") } },
        dismissButton = { TextButton(onClick = { deleteId = null }) { Text("取消") } }) }
    reading?.let { (title, text) -> ChatTextReader(title, text) { reading = null } }
    if (galleryPicker) HistoryImagePickerDialog(
        onPick = { path -> viewModel.addGalleryImage(path); galleryPicker = false },
        onDismiss = { galleryPicker = false },
        onPickItem = { item -> viewModel.addGalleryImage(item.relativePath, item.imageId); galleryPicker = false },
    )
    viewingAttachment?.let { attachment -> Dialog(onDismissRequest = { viewingAttachment = null }) {
        Surface(shape = RoundedCornerShape(20.dp)) {
            Column(Modifier.fillMaxWidth().heightIn(max = 720.dp).padding(12.dp)) {
                Column(Modifier.weight(1f, fill = false).verticalScroll(androidx.compose.foundation.rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    net.pocketnai.ui.safety.SfwAsyncImage(resolveImage(attachment.relativePath), "图片附件", sensitive = attachment.hasSensitivePrompt, contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxWidth().heightIn(max = 340.dp))
                    attachment.promptContext?.let { ChatImageContextPanel(it) }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    if (attachment.promptContext != null && state.draftAttachments.any { it.id == attachment.id }) {
                        TextButton(enabled = !state.busy && !state.importingAttachment, onClick = {
                            viewModel.removeAttachmentContext(attachment.id)
                            viewingAttachment = attachment.copy(promptContext = null)
                        }) { Text("仅发送图片") }
                    }
                    TextButton(onClick = { viewingAttachment = null }) { Text("关闭图片") }
                }
            }
        }
    } }
}

/** Opaque foreground regions also cover shared images travelling in the root overlay. */
@Composable
internal fun ChatPageLayout(
    header: @Composable ColumnScope.() -> Unit,
    messages: @Composable () -> Unit,
    floating: @Composable BoxScope.() -> Unit = {},
    composer: @Composable ColumnScope.() -> Unit,
) {
    val background = MaterialTheme.colorScheme.background
    Column(Modifier.fillMaxSize().background(background)) {
        Column(Modifier.fillMaxWidth().imageMotionChrome(zIndex = 2f).background(background), content = header)
        Box(Modifier.weight(1f).fillMaxWidth().clipToBounds().testTag("chat-message-viewport")) {
            messages()
            floating()
        }
        // Include the gaps around the rounded editor, not just
        // the editor surface: offscreen message pixels must not show through those gaps.
        Column(Modifier.fillMaxWidth().testTag("chat-composer-region")
            .imageMotionChrome(zIndex = 2f).background(background), content = composer)
    }
}

private data class TimelineComputedMeta(
    val latestActionEntryIds: Set<String>,
    val siblingByEntryId: Map<String, TurnSiblingUi>,
    val toolStepByEntryId: Map<String, ToolStepDescriptor>,
)

private fun computeTimelineMetadata(entries: List<ChatEntry>): TimelineComputedMeta {
    if (entries.isEmpty()) return TimelineComputedMeta(emptySet(), emptyMap(), emptyMap())
    val lastUser = entries.lastOrNull { it.role == "user" }?.id
    val lastAssistant = entries.lastOrNull { it.role == "assistant" }?.id
    val latestIds = listOfNotNull(lastUser, lastAssistant).toSet()

    val activeCalls = mutableMapOf<String, ToolCall>()
    val fallbackCalls = mutableMapOf<String, ToolCall>()
    entries.forEach { e -> e.calls.forEach { call -> fallbackCalls.putIfAbsent(call.id, call) } }

    val toolSteps = mutableMapOf<String, ToolStepDescriptor>()
    entries.forEachIndexed { idx, entry ->
        if (entry.role == "assistant" && entry.calls.isNotEmpty()) {
            activeCalls.clear()
            entry.calls.forEach { call -> activeCalls[call.id] = call }
        } else if (entry.role == "tool") {
            val callId = entry.wire.string("tool_call_id")
            val call = callId?.let { activeCalls[it] ?: fallbackCalls[it] }
            val prevIsTool = entries.getOrNull(idx - 1)?.role == "tool"
            val nextIsTool = entries.getOrNull(idx + 1)?.role == "tool"
            describeToolStep(call, entry, prevIsTool, nextIsTool)?.let { toolSteps[entry.id] = it }
        }
    }

    val siblingsMap = mutableMapOf<String, TurnSiblingUi>()
    entries.forEachIndexed { idx, entry ->
        if (entry.role == "user" && entry.siblings.size > 1) {
            val nextUserIdx = (idx + 1 until entries.size).firstOrNull { entries[it].role == "user" } ?: entries.size
            val turnSlice = entries.subList(idx, nextUserIdx)
            val ui = TurnSiblingUi(
                userEntryId = entry.id,
                currentIndex = entry.siblingIndex.coerceIn(0, entry.siblings.lastIndex),
                totalCount = entry.siblings.size,
            )
            val lastAssistantInTurn = turnSlice.lastOrNull { it.role == "assistant" && (it.content.isNotBlank() || it.images.isNotEmpty() || it.promptEdit != null || it.skillProposals.isNotEmpty()) }
            val userTextVaried = entry.siblings.mapNotNull { it.entries.firstOrNull()?.content }.distinct().size > 1
            if (lastAssistantInTurn != null) {
                siblingsMap[lastAssistantInTurn.id] = ui
            }
            if (lastAssistantInTurn == null || userTextVaried) {
                siblingsMap[entry.id] = ui
            }
        }
    }
    return TimelineComputedMeta(latestIds, siblingsMap, toolSteps)
}

@Composable
private fun ChatTimelineEntry(
    openComic: (() -> Unit)? = null,
    openLinkedComic: (String) -> Unit = {},
    entry: ChatEntry?,
    viewModel: ChatViewModel,
    resolveImage: (String) -> File,
    onOpenImage: (String, List<String>) -> Unit,
    onRead: (String, String) -> Unit,
    onOpenAttachment: (ChatAttachment) -> Unit,
    busy: Boolean = false,
    isEditing: Boolean = false,
    actionsPinnedVisible: Boolean = true,
    onToggleActions: (() -> Unit)? = null,
    sibling: TurnSiblingUi? = null,
    onSwitchSibling: ((String, Int) -> Unit)? = null,
    toolStep: ToolStepDescriptor? = null,
    turnStartedAtMs: Long = 0L,
    onEdit: ((ChatEntry) -> Unit)? = null,
    onCancelEdit: (() -> Unit)? = null,
    onSaveEditOnly: ((ChatEntry, String) -> Unit)? = null,
    onSaveEditAndResend: ((ChatEntry, String) -> Unit)? = null,
    onQuote: ((ChatEntry) -> Unit)? = null,
    onRetry: ((ChatEntry) -> Unit)? = null,
    onBranch: ((ChatEntry) -> Unit)? = null,
) {
    val shown = if (entry != null) entry else {
        val partialFlow = remember(viewModel) { viewModel.state.map { state ->
            state.partial?.let { ChatEntry(state.streamId ?: "partial", it) }
        }.distinctUntilChanged() }
        val partial by partialFlow.collectAsStateWithLifecycle(initialValue = viewModel.state.value.partial?.let {
            ChatEntry(viewModel.state.value.streamId ?: "partial", it)
        })
        partial
    }
    if (shown != null) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            ChatMessageBubble(
                entry = shown,
                resolveImage = resolveImage,
                onOpenImage = onOpenImage,
                streaming = entry == null,
                onRead = onRead,
                onOpenAttachment = onOpenAttachment,
                busy = busy,
                isEditing = isEditing,
                actionsPinnedVisible = actionsPinnedVisible,
                onToggleActions = onToggleActions,
                sibling = sibling,
                onSwitchSibling = onSwitchSibling,
                toolStep = toolStep,
                turnStartedAtMs = turnStartedAtMs,
                onEdit = onEdit,
                onCancelEdit = onCancelEdit,
                onSaveEditOnly = onSaveEditOnly,
                onSaveEditAndResend = onSaveEditAndResend,
                onQuote = onQuote,
                onRetry = onRetry,
                onBranch = onBranch,
            )
            if (shown.linkedComicIds.isNotEmpty()) viewModel.comicShelf?.let { shelf ->
                val books by shelf.collectAsStateWithLifecycle()
                LazyRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End)) {
                    items(shown.linkedComicIds, key = { it }) { id ->
                        val book = books?.find { it.id == id }
                        AssistChip(onClick = { openLinkedComic(id) }, enabled = book != null, label = {
                            Text(book?.let { "${it.title} · ${it.pages.size} 页" } ?: "作品不可用",
                                Modifier.widthIn(max = 180.dp), maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                        }, modifier = Modifier.testTag("linked-comic-$id"))
                    }
                }
            }
            shown.comicQueue?.let { queue ->
                if (!busy && queue.work.chatId == viewModel.state.value.current?.id) {
                    Button({ viewModel.resumeComic(queue.work.bookId) },
                        Modifier.fillMaxWidth().testTag("comic-resume")) {
                        Text(if (queue.done == queue.total) "保存漫画" else "继续绘制 · ${queue.done}/${queue.total} 张")
                    }
                }
            }
            if (openComic != null) FilledTonalButton(openComic, Modifier.fillMaxWidth().testTag("open-comic")) {
                Text("打开漫画草稿")
            }
            shown.promptEdit?.let { ChatPromptEditCard(shown.id, it, viewModel) }
            shown.skillProposals.forEach { proposal ->
                ChatSkillProposalCard(shown.id, proposal, viewModel)
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ChatMessageBubble(
    entry: ChatEntry,
    resolveImage: (String) -> File,
    onOpenImage: (String, List<String>) -> Unit,
    streaming: Boolean = false,
    onRead: (String, String) -> Unit = { _, _ -> },
    onOpenAttachment: (ChatAttachment) -> Unit = {},
    busy: Boolean = false,
    isEditing: Boolean = false,
    actionsPinnedVisible: Boolean = true,
    onToggleActions: (() -> Unit)? = null,
    sibling: TurnSiblingUi? = null,
    onSwitchSibling: ((String, Int) -> Unit)? = null,
    toolStep: ToolStepDescriptor? = null,
    turnStartedAtMs: Long = 0L,
    onEdit: ((ChatEntry) -> Unit)? = null,
    onCancelEdit: (() -> Unit)? = null,
    onSaveEditOnly: ((ChatEntry, String) -> Unit)? = null,
    onSaveEditAndResend: ((ChatEntry, String) -> Unit)? = null,
    onQuote: ((ChatEntry) -> Unit)? = null,
    onRetry: ((ChatEntry) -> Unit)? = null,
    onBranch: ((ChatEntry) -> Unit)? = null,
) {
    if (!isEditing && entry.content.isBlank() && entry.reasoning.isBlank() && entry.images.isEmpty() && entry.attachments.isEmpty() && entry.notice == null && toolStep == null) return
    val imageMotion = LocalImageMotion.current
    val sfw = net.pocketnai.ui.safety.LocalSfwDisplay.current
    val bubbleHaptics = net.pocketnai.ui.motion.rememberPocketHaptics()
    val user = entry.role == "user"
    val hoverInteraction = remember { MutableInteractionSource() }
    val isHovered by hoverInteraction.collectIsHoveredAsState()
    val showFullActionButtons = actionsPinnedVisible || isHovered
    val actionRowAlpha by animateFloatAsState(
        targetValue = if (isHovered) 1f else 0.82f,
        animationSpec = tween(140),
        label = "bubble-actions-alpha",
    )
    val hoverElevation by animateDpAsState(
        targetValue = if (isHovered) 2.dp else 0.dp,
        animationSpec = tween(140),
        label = "bubble-hover-elevation",
    )
    var contextMenuOpen by remember(entry.id) { mutableStateOf(false) }
    var contextMenuOffset by remember(entry.id) { mutableStateOf(Offset.Zero) }
    var bubbleHeightPx by remember { mutableIntStateOf(0) }
    val density = LocalDensity.current
    val clipboard = LocalClipboardManager.current
    val canShowContextMenu = !streaming && !isEditing && entry.role != "tool" &&
        (entry.content.isNotBlank() || onEdit != null || onRetry != null || onBranch != null || onQuote != null)

    SwipeToQuoteBox(
        enabled = !streaming && !isEditing && !busy && entry.role != "tool" && entry.content.isNotBlank() && onQuote != null,
        onQuote = { onQuote?.invoke(entry) },
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .onSizeChanged { bubbleHeightPx = it.height }
                .hoverable(hoverInteraction)
                .onSecondaryClick(enabled = canShowContextMenu) { offset ->
                    contextMenuOffset = offset
                    contextMenuOpen = true
                },
        ) {
            Column(
                Modifier.fillMaxWidth(),
                horizontalAlignment = if (user) Alignment.End else Alignment.Start,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                entry.attachments.forEach { attachment ->
                    val file = resolveImage(attachment.relativePath)
                    if (file.isFile) Box(Modifier.fillMaxWidth(0.72f).aspectRatio(attachment.width.toFloat() / attachment.height.coerceAtLeast(1))) {
                        net.pocketnai.ui.safety.SfwAsyncImage(file, "发送的图片附件", sensitive = attachment.hasSensitivePrompt, contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxSize().clip(RoundedCornerShape(22.dp)).clickable { onOpenAttachment(attachment) })
                        if (attachment.promptContext != null) AttachmentParametersButton(Modifier.align(Alignment.BottomStart).padding(8.dp)) { onOpenAttachment(attachment) }
                    }
                    else Text("图片附件已丢失", style = MaterialTheme.typography.bodySmall)
                }
                val compact = entry.images.size > ImageChatTools.MAX_IMAGES ||
                    (entry.comicQueue != null && entry.images.size > 3)
                val shownImages = if (compact) entry.images.takeLast(1) else entry.images
                if (compact) Text("已保存 ${entry.images.size} 张", style = MaterialTheme.typography.labelMedium)
                shownImages.forEach { image ->
                    val file = resolveImage(image.relativePath)
                    if (file.isFile) net.pocketnai.ui.safety.SfwAsyncImage(file, "对话生成的图片", contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxWidth(0.78f).aspectRatio(image.width.toFloat() / image.height.coerceAtLeast(1))
                            .sharedImage(image.imageId).clip(RoundedCornerShape(22.dp)).testTag("chat-image-${image.imageId}").clickable {
                                if (sfw.masks(file)) bubbleHaptics.tick()
                                imageMotion?.preview = ImageOriginPreview(image.imageId, file, image.width.toFloat() / image.height.coerceAtLeast(1), "对话生成的图片")
                                onOpenImage(image.imageId, availableChatImageOrder(entry.images, resolveImage))
                            })
                    else Text("图片已从图库移除", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (entry.role == "tool") {
                    if (toolStep != null) {
                        ChatToolStepNode(toolStep, entry.sources)
                    } else {
                        entry.notice?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                        val uriHandler = androidx.compose.ui.platform.LocalUriHandler.current
                        entry.sources.forEach { source ->
                            if (ChatSearchTool.safeUrl(source.url) != null) TextButton(onClick = { runCatching { uriHandler.openUri(source.url) } }) {
                                Text(source.title.ifBlank { source.url }, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                } else {
                    if (entry.reasoning.isNotBlank()) {
                        ChatReasoningBlock(
                            entryId = entry.id,
                            reasoning = entry.reasoning,
                            streaming = streaming,
                            hasContentYet = entry.content.isNotBlank(),
                            thinkingSeconds = entry.thinkingSeconds,
                            turnStartedAtMs = turnStartedAtMs,
                            onRead = onRead,
                            onTickHaptic = bubbleHaptics::tick,
                        )
                    }
                    if (isEditing && onCancelEdit != null && onSaveEditOnly != null) {
                        ChatInlineEditCard(
                            entry = entry,
                            busy = busy,
                            onCancel = onCancelEdit,
                            onSaveOnly = { text -> onSaveEditOnly(entry, text) },
                            onSaveAndResend = { text -> onSaveEditAndResend?.invoke(entry, text) },
                        )
                    } else if (entry.content.isNotBlank()) {
                        if (user) Surface(
                            shape = RoundedCornerShape(22.dp),
                            color = MaterialTheme.colorScheme.primaryContainer,
                            shadowElevation = hoverElevation,
                            modifier = Modifier
                                .widthIn(max = 520.dp)
                                .fillMaxWidth(0.86f)
                                .combinedClickable(
                                    onClick = { onToggleActions?.invoke() },
                                    onLongClick = if (canShowContextMenu) {
                                        {
                                            bubbleHaptics.tick()
                                            contextMenuOffset = Offset.Zero
                                            contextMenuOpen = true
                                        }
                                    } else null,
                                ),
                        ) {
                            BoundedChatTextDisplay(
                                text = entry.content,
                                title = "我的消息",
                                streaming = streaming,
                                onRead = onRead,
                                entryKey = "${entry.id}:content",
                                markdown = false,
                                collapseChars = ChatTextLayout.USER_COLLAPSE_CHARS,
                                previewChars = ChatTextLayout.USER_PREVIEW_CHARS,
                            )
                        } else {
                            BoundedChatTextDisplay(
                                text = entry.content,
                                title = "回复全文",
                                streaming = streaming,
                                onRead = onRead,
                                entryKey = "${entry.id}:content",
                            )
                        }
                    }
                    val hasFooterContent = !streaming && !isEditing && (
                        sibling != null ||
                            (entry.content.isNotBlank() || entry.images.isNotEmpty() || entry.attachments.isNotEmpty())
                        )
                    if (hasFooterContent) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (sibling != null && onSwitchSibling != null) {
                                ChatSiblingSwitcher(
                                    sibling = sibling,
                                    busy = busy,
                                    onSwitch = { nextIdx -> onSwitchSibling(sibling.userEntryId, nextIdx) },
                                    onTickHaptic = bubbleHaptics::tick,
                                )
                            }
                            if (showFullActionButtons) {
                                Surface(
                                    shape = CircleShape,
                                    color = if (isHovered) MaterialTheme.colorScheme.surfaceContainerHigh else Color.Transparent,
                                    shadowElevation = hoverElevation,
                                    modifier = Modifier.alpha(actionRowAlpha),
                                ) {
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        modifier = Modifier.padding(horizontal = if (isHovered) 4.dp else 0.dp),
                                    ) {
                                        if (entry.content.isNotBlank()) {
                                            ChatCopyAction(entry.content)
                                        }
                                        if (entry.content.isNotBlank() && onQuote != null) {
                                            IconButton(
                                                onClick = { onQuote(entry) },
                                                enabled = !busy,
                                                modifier = Modifier.size(32.dp),
                                            ) {
                                                Icon(Icons.AutoMirrored.Filled.Reply, "引用追问", tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(17.dp))
                                            }
                                        }
                                        if (!user && onRetry != null) {
                                            IconButton(
                                                onClick = { bubbleHaptics.tick(); onRetry(entry) },
                                                enabled = !busy,
                                                modifier = Modifier.size(32.dp),
                                            ) {
                                                Icon(Icons.Default.Refresh, "重新生成", tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(17.dp))
                                            }
                                        }
                                        if (onEdit != null) {
                                            IconButton(
                                                onClick = { bubbleHaptics.tick(); onEdit(entry) },
                                                enabled = !busy,
                                                modifier = Modifier.size(32.dp),
                                            ) {
                                                Icon(Icons.Default.Edit, if (user) "编辑消息" else "编辑回复", tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(17.dp))
                                            }
                                        }
                                        if (onBranch != null) {
                                            IconButton(
                                                onClick = { bubbleHaptics.tick(); onBranch(entry) },
                                                enabled = !busy,
                                                modifier = Modifier.size(32.dp),
                                            ) {
                                                Icon(Icons.AutoMirrored.Filled.CallSplit, "从此开新分支", tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(17.dp))
                                            }
                                        }
                                    }
                                }
                            } else if (canShowContextMenu) {
                                IconButton(
                                    onClick = {
                                        bubbleHaptics.tick()
                                        if (onToggleActions != null) onToggleActions() else contextMenuOpen = true
                                    },
                                    modifier = Modifier.size(28.dp).alpha(0.62f),
                                ) {
                                    Icon(Icons.Default.MoreHoriz, "展开消息操作", tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(16.dp))
                                }
                            }
                        }
                    }
                    entry.notice?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
            }
            if (canShowContextMenu) {
                DropdownMenu(
                    expanded = contextMenuOpen,
                    onDismissRequest = { contextMenuOpen = false },
                    offset = with(density) {
                        DpOffset(
                            x = contextMenuOffset.x.toDp(),
                            y = (contextMenuOffset.y - bubbleHeightPx).toDp(),
                        )
                    },
                ) {
                    if (entry.content.isNotBlank() && onQuote != null) {
                        DropdownMenuItem(
                            text = { Text("引用追问") },
                            leadingIcon = { Icon(Icons.AutoMirrored.Filled.Reply, contentDescription = null, modifier = Modifier.size(18.dp)) },
                            enabled = !busy,
                            onClick = {
                                contextMenuOpen = false
                                onQuote(entry)
                            },
                        )
                    }
                    if (onEdit != null) {
                        DropdownMenuItem(
                            text = { Text("原地编辑") },
                            leadingIcon = { Icon(Icons.Default.Edit, contentDescription = null, modifier = Modifier.size(18.dp)) },
                            enabled = !busy,
                            onClick = {
                                contextMenuOpen = false
                                bubbleHaptics.tick()
                                onEdit(entry)
                            },
                        )
                    }
                    if (onRetry != null) {
                        DropdownMenuItem(
                            text = { Text("重试并对比") },
                            leadingIcon = { Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(18.dp)) },
                            enabled = !busy,
                            onClick = {
                                contextMenuOpen = false
                                bubbleHaptics.tick()
                                onRetry(entry)
                            },
                        )
                    }
                    if (onBranch != null) {
                        DropdownMenuItem(
                            text = { Text("从此开新分支") },
                            leadingIcon = { Icon(Icons.AutoMirrored.Filled.CallSplit, contentDescription = null, modifier = Modifier.size(18.dp)) },
                            enabled = !busy,
                            onClick = {
                                contextMenuOpen = false
                                bubbleHaptics.tick()
                                onBranch(entry)
                            },
                        )
                    }
                    if (entry.content.isNotBlank()) {
                        DropdownMenuItem(
                            text = { Text("复制正文") },
                            leadingIcon = { Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp)) },
                            onClick = {
                                contextMenuOpen = false
                                bubbleHaptics.tick()
                                runCatching { clipboard.setText(AnnotatedString(entry.content)) }
                            },
                        )
                    }
                    if (entry.content.length >= ChatTextLayout.FULL_READER_MENU_MIN_CHARS) {
                        DropdownMenuItem(
                            text = { Text("全屏阅读") },
                            leadingIcon = { Icon(Icons.Default.Fullscreen, contentDescription = null, modifier = Modifier.size(18.dp)) },
                            onClick = {
                                contextMenuOpen = false
                                bubbleHaptics.tick()
                                onRead(if (user) "我的消息" else "回复全文", entry.content)
                            },
                        )
                    }
                }
            }
        }
    }
}

/** Freeze the clicked group, in display order; deleted local files are not swipe destinations. */
private fun availableChatImageOrder(images: List<ChatImage>, resolveImage: (String) -> File): List<String> =
    images.filter { resolveImage(it.relativePath).isFile }.map { it.imageId }.distinct()

@Composable
private fun AttachmentParametersButton(modifier: Modifier = Modifier, onClick: () -> Unit) {
    IconButton(onClick = onClick, modifier = modifier.size(32.dp)
        .background(MaterialTheme.colorScheme.primaryContainer, CircleShape)) {
        Icon(Icons.Default.Tune, "查看图片参数", Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onPrimaryContainer)
    }
}

@Composable
private fun ChatCopyAction(text: String) {
    val clipboard = LocalClipboardManager.current
    var copied by remember(text) { mutableStateOf(false) }
    LaunchedEffect(copied) { if (copied) { delay(1600); copied = false } }
    IconButton(onClick = { copied = runCatching { clipboard.setText(AnnotatedString(text)) }.isSuccess }, modifier = Modifier.size(32.dp)) {
        Icon(if (copied) Icons.Default.Check else Icons.Default.ContentCopy, if (copied) "已复制" else "复制回复",
            tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(17.dp))
    }
}
