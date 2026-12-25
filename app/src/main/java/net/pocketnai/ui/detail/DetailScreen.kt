package net.pocketnai.ui.detail

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import net.pocketnai.ui.motion.LocalImageMotion
import net.pocketnai.ui.motion.sharedImage
import net.pocketnai.ui.motion.sharedImageRequest
import net.pocketnai.ui.motion.imageRouteIsMoving
import net.pocketnai.ui.motion.ImageOriginPreview
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.outlined.AddPhotoAlternate
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.AutoFixHigh
import androidx.compose.material.icons.outlined.Brush
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.FileDownload
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.ZoomOutMap
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.TextStyle
import net.pocketnai.ui.common.ImageShareManager
import net.pocketnai.ui.common.MotionButton as Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import net.pocketnai.ui.common.MotionIconButton as IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import net.pocketnai.ui.common.MotionOutlinedButton as OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import net.pocketnai.ui.common.MotionTextButton as TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import coil.compose.AsyncImage
import kotlin.math.abs
import kotlinx.coroutines.launch
import net.pocketnai.R
import net.pocketnai.domain.model.DirectorReferenceKind
import net.pocketnai.domain.model.CharacterPosition
import net.pocketnai.domain.model.shortDisplayName
import net.pocketnai.domain.model.GeneratedImage
import net.pocketnai.domain.model.Generation
import net.pocketnai.domain.model.ReferenceImage
import net.pocketnai.domain.model.ReferenceRole
import net.pocketnai.ui.LocalAppContainer
import net.pocketnai.ui.common.CenteredHint
import net.pocketnai.ui.common.labelRes
import net.pocketnai.ui.common.messageRes
import net.pocketnai.ui.common.onMouseWheel
import net.pocketnai.ui.generate.ReferenceRoleChooserDialog
import java.text.DateFormat
import java.util.Date
import java.util.Locale

/**
 * 图片详情页。
 *
 * 展示完整参数，并提供规划书 4.3 要求的四项操作：保存到相册、复制提示词、删除、复用参数。
 *
 * **左右滑动切换图片**：滑动顺序优先使用来源传入的快照，否则使用画廊列表的快照
 * （[net.pocketnai.ui.state.GalleryOrderSnapshot]），因此"下一张"就是用户在瀑布流里
 * 看到的下一张；快照只有一张时退化成旧行为（不能滑）。顶栏与操作按钮始终作用于
 * 当前页，超分产物会插到当前页后面。
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun DetailScreen(
    imageId: String,
    onBack: () -> Unit,
    onParamsReused: () -> Unit,
    onInpaint: (String) -> Unit,
    onAskAssistant: ((String, String) -> Unit)? = null,
    initialOrder: List<String>? = null,
    supportsDirectorReference: Boolean = false,
    supportsVibeTransfer: Boolean = false,
    onUseAsReference: ((String, ReferenceRole) -> Unit)? = null,
) {
    val container = LocalAppContainer.current
    val viewModel: DetailViewModel = viewModel(
        factory = viewModelFactory {
            initializer {
                DetailViewModel(
                    repository = container.generationRepository,
                    exporter = container.mediaStoreExporter,
                    draftStore = container.draftStore,
                    favorites = container.favoriteImageRepository,
                    accountBalanceRepository = container.accountBalanceRepository,
                    credentialStore = container.credentialStore,
                    anlasLedgerRepository = container.anlasLedgerRepository,
                )
            }
        },
    )
    val state by viewModel.state.collectAsStateWithLifecycle()
    val imageMotion = LocalImageMotion.current
    androidx.compose.runtime.DisposableEffect(imageMotion) {
        imageMotion?.enterDetail()
        onDispose { imageMotion?.exitDetail() }
    }
    val context = LocalContext.current

    // 顺序在打开时定死：详情页里新生成/删除不应让滑动顺序"自己跳走"。
    val pagerIds = remember(imageId) {
        initialOrder?.distinct()?.takeIf { imageId in it } ?: if (initialOrder != null) listOf(imageId)
        else container.galleryOrderSnapshot.orderAround(imageId)
    }
    LaunchedEffect(imageId) { viewModel.bind(imageId, pagerIds) }

    // 删除完成后立刻返回列表，避免停在已经不存在的记录上。
    LaunchedEffect(state.deleted) {
        if (state.deleted) onBack()
    }

    var pendingSave by remember { mutableStateOf(false) }
    var showUpscaleDialog by remember { mutableStateOf(false) }
    var confirmDelete by rememberSaveable { mutableStateOf(false) }
    var referenceDialogPath by remember { mutableStateOf<String?>(null) }
    var fullscreen by remember { mutableStateOf(false) }
    var fullscreenInitialScale by remember { mutableFloatStateOf(1f) }
    var lastWheelPageTurnAt by remember { mutableLongStateOf(0L) }
    val sfw = net.pocketnai.ui.safety.LocalSfwDisplay.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val rootFocusRequester = remember { FocusRequester() }
    val keyHaptics = net.pocketnai.ui.motion.rememberPocketHaptics()
    var revealedImageId by remember(state.currentId, sfw.enabled) { mutableStateOf<String?>(null) }

    LaunchedEffect(state.undoDeletedImageId) {
        if (state.undoDeletedImageId == null) return@LaunchedEffect
        val result = snackbarHostState.showSnackbar(
            message = "已删除 1 张图片",
            actionLabel = "撤销",
            withDismissAction = true,
        )
        if (result == SnackbarResult.ActionPerformed) {
            viewModel.undoDelete()
        } else {
            viewModel.commitPendingDelete()
        }
    }
    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted && pendingSave) viewModel.saveToSystemGallery()
        pendingSave = false
    }

    val displayedIds = state.pagerIds.ifEmpty { pagerIds }
    val pagerState = rememberDetailPager(imageId, pagerIds, state.pagerIds, state.currentId, viewModel::selectPage)
    val visibleImageId = displayedIds.getOrNull(pagerState.currentPage)
    LaunchedEffect(visibleImageId) { visibleImageId?.let { imageMotion?.prepareReturn(it) } }
    val returnFromCurrent = {
        revealedImageId = null
        displayedIds.getOrNull(pagerState.currentPage)?.let { imageMotion?.prepareReturn(it) }
        onBack()
    }
    val routeMoving = imageRouteIsMoving()
    // Warm the adjacent records, not two complete offscreen pages during the opening frame.
    LaunchedEffect(pagerState.settledPage, routeMoving) {
        if (!routeMoving) {
            listOf(pagerState.settledPage - 1, pagerState.settledPage + 1).forEach { page ->
                displayedIds.getOrNull(page)?.let(viewModel::ensureLoaded)
            }
        }
    }
    LaunchedEffect(fullscreen, showUpscaleDialog, confirmDelete, referenceDialogPath) {
        if (!fullscreen && !showUpscaleDialog && !confirmDelete && referenceDialogPath == null) {
            runCatching { rootFocusRequester.requestFocus() }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .focusRequester(rootFocusRequester)
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                if (showUpscaleDialog || confirmDelete || referenceDialogPath != null) return@onPreviewKeyEvent false
                if (event.key == Key.Escape) {
                    if (fullscreen) {
                        fullscreen = false
                        fullscreenInitialScale = 1f
                    } else {
                        returnFromCurrent()
                    }
                    return@onPreviewKeyEvent true
                }
                if (fullscreen) return@onPreviewKeyEvent false
                if (event.isCtrlPressed || event.isAltPressed || event.isMetaPressed) {
                    return@onPreviewKeyEvent false
                }
                when (event.key) {
                    Key.A, Key.DirectionLeft -> {
                        if (pagerState.currentPage > 0) {
                            scope.launch { pagerState.animateScrollToPage(pagerState.currentPage - 1) }
                        }
                        true
                    }
                    Key.D, Key.DirectionRight -> {
                        if (pagerState.currentPage < displayedIds.lastIndex) {
                            scope.launch { pagerState.animateScrollToPage(pagerState.currentPage + 1) }
                        }
                        true
                    }
                    Key.F -> {
                        if (!state.favorite) keyHaptics.confirm() else keyHaptics.tick()
                        viewModel.toggleFavorite()
                        true
                    }
                    Key.Spacebar -> {
                        val currentImage = state.image
                        val currentGeneration = state.generation
                        if (currentImage != null && currentGeneration != null) {
                            val file = container.fileStore.resolve(currentImage.privateFilePath)
                            val sensitive = net.pocketnai.domain.safety.SfwPolicy.isSensitive(currentGeneration)
                            if (sfw.masks(file, sensitive, revealedImageId == currentImage.id)) {
                                keyHaptics.confirm()
                                revealedImageId = currentImage.id
                            } else {
                                fullscreenInitialScale = 1f
                                fullscreen = true
                            }
                        }
                        true
                    }
                    else -> false
                }
            }
            .focusable(),
    ) {
    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.detail_title)) },
                navigationIcon = {
                    IconButton(onClick = returnFromCurrent) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.action_cancel),
                        )
                    }
                },
                actions = {
                    val currentImage = state.image
                    val currentGeneration = state.generation
                    if (currentImage != null && currentGeneration != null) {
                        IconButton(
                            onClick = {
                                val file = container.generationRepository.fileOfRelativePath(currentImage.privateFilePath)
                                ImageShareManager.shareSingle(
                                    context = context,
                                    file = file,
                                    title = currentGeneration.title,
                                )
                            },
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Share,
                                contentDescription = stringResource(R.string.action_share),
                            )
                        }
                    }
                    // 收藏放在顶栏：详情页是"这张图我喜不喜欢"的判断现场，
                    // 而收藏只是个开关，不值得在下面再占一整行按钮。
                    val haptics = net.pocketnai.ui.motion.rememberPocketHaptics()
                    IconButton(onClick = {
                        if (!state.favorite) haptics.confirm() else haptics.tick()
                        viewModel.toggleFavorite()
                    }) {
                        net.pocketnai.ui.common.FeedbackIcon(
                            icon = if (state.favorite) {
                                Icons.Filled.Favorite
                            } else {
                                Icons.Filled.FavoriteBorder
                            },
                            description = stringResource(
                                if (state.favorite) {
                                    R.string.action_unfavorite
                                } else {
                                    R.string.action_favorite
                                },
                            ),
                            tint = if (state.favorite) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                LocalContentColor.current
                            },
                        )
                    }
                },
            )
        },
    ) { padding ->
        val pageHaptics = net.pocketnai.ui.motion.rememberPocketHaptics()
        HorizontalPager(
            state = pagerState,
            beyondViewportPageCount = 0,
            key = { displayedIds[it] },
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) { page ->
            val pageId = displayedIds[page]
            LaunchedEffect(pageId) { viewModel.ensureLoaded(pageId) }
            val detail = state.details[pageId]
            val preview = imageMotion?.preview?.takeIf { it.imageId == pageId }
            when {
                detail != null || (preview != null && pageId !in state.failedIds) -> DetailPageContent(
                    image = detail?.image,
                    generation = detail?.generation,
                    preview = preview,
                    isCurrentPage = pageId == state.currentId,
                    animateMedia = pageId == visibleImageId && !fullscreen && !routeMoving,
                    errorCode = state.errorCode,
                    savedToGallery = state.savedToGallery,
                    savingToGallery = pageId in state.savingImageIds,
                    revealed = revealedImageId == pageId,
                    onOpenFullscreen = {
                        val file = detail?.image?.let { container.fileStore.resolve(it.privateFilePath) }
                        val sensitive = detail?.generation?.let(net.pocketnai.domain.safety.SfwPolicy::isSensitive)
                        if (sfw.masks(file, sensitive, revealedImageId == pageId)) {
                            pageHaptics.confirm()
                            revealedImageId = pageId
                        } else {
                            fullscreenInitialScale = 1f
                            fullscreen = true
                        }
                    },
                    onImageWheel = { deltaY, isCtrlPressed ->
                        if (isCtrlPressed) {
                            if (!fullscreen && abs(deltaY) > 0.01f) {
                                val file = detail?.image?.let { container.fileStore.resolve(it.privateFilePath) }
                                val sensitive = detail?.generation?.let(net.pocketnai.domain.safety.SfwPolicy::isSensitive)
                                if (sfw.masks(file, sensitive, revealedImageId == pageId)) {
                                    pageHaptics.confirm()
                                    revealedImageId = pageId
                                } else {
                                    fullscreenInitialScale = if (deltaY < 0f) 1.35f else 1f
                                    fullscreen = true
                                }
                            }
                        } else if (!fullscreen && !pagerState.isScrollInProgress && abs(deltaY) > 0.01f) {
                            val now = android.os.SystemClock.uptimeMillis()
                            if (now - lastWheelPageTurnAt >= 220L) {
                                val targetPage = if (deltaY > 0f) {
                                    (pagerState.currentPage + 1).coerceAtMost(displayedIds.lastIndex)
                                } else {
                                    (pagerState.currentPage - 1).coerceAtLeast(0)
                                }
                                if (targetPage != pagerState.currentPage) {
                                    lastWheelPageTurnAt = now
                                    scope.launch { pagerState.animateScrollToPage(targetPage) }
                                }
                            }
                        }
                    },
                    onSaveClick = {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ||
                            ContextCompat.checkSelfPermission(
                                context,
                                Manifest.permission.WRITE_EXTERNAL_STORAGE,
                            ) == PackageManager.PERMISSION_GRANTED
                        ) {
                            viewModel.saveToSystemGallery()
                        } else {
                            pendingSave = true
                            permissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                        }
                    },
                    onCopyPrompt = {
                        detail?.let {
                            pageHaptics.tick()
                            copyToClipboard(context, it.generation.params.prompt)
                        }
                    },
                    onReuseParams = {
                        detail?.generation?.let { generation ->
                            container.openAiImageSettings.setProvider(if (generation.openAi != null)
                                net.pocketnai.domain.openai.ImageProvider.OPEN_AI else net.pocketnai.domain.openai.ImageProvider.NOVEL_AI)
                        }
                        viewModel.reuseParams()
                        onParamsReused()
                    },
                    onInpaint = { detail?.let { current ->
                        val openAi = current.generation.openAi
                        if (openAi != null) {
                            container.openAiImageSettings.setProvider(net.pocketnai.domain.openai.ImageProvider.OPEN_AI)
                            container.openAiImageViewModel.restore(openAi.params, emptyList())
                            container.openAiImageViewModel.addReference(net.pocketnai.domain.image.ReferenceSource.LocalPath(current.image.privateFilePath))
                            onParamsReused()
                        } else onInpaint(current.image.privateFilePath)
                    } },
                    onOpenUpscaleDialog = { showUpscaleDialog = true },
                    onDelete = { confirmDelete = true },
                    onDismissError = viewModel::dismissError,
                    onAskAssistant = if (onAskAssistant != null && detail != null && !detail.image.privateFilePath.endsWith(".svg", true))
                        ({ onAskAssistant(detail.image.privateFilePath, detail.image.id) }) else null,
                    onUseAsReference = if (onUseAsReference != null && detail != null && !detail.image.privateFilePath.endsWith(".svg", true)) {
                        {
                            if (supportsDirectorReference || supportsVibeTransfer) {
                                referenceDialogPath = detail.image.privateFilePath
                            } else {
                                onUseAsReference(detail.image.privateFilePath, ReferenceRole.IMG2IMG)
                            }
                        }
                    } else null,
                )

                pageId in state.failedIds -> CenteredHint(
                    text = stringResource(R.string.error_unknown),
                    modifier = Modifier.fillMaxSize(),
                )

                else -> CenteredHint(text = "正在载入…", modifier = Modifier.fillMaxSize())
            }
        }

        val image = state.image
        val generation = state.generation

        if (showUpscaleDialog && image != null) {
            UpscaleConfirmationDialog(
                sourceWidth = image.width,
                sourceHeight = image.height,
                upscaling = state.upscaling,
                onConfirm = {
                    viewModel.upscaleImage { newImageId ->
                        showUpscaleDialog = false
                        viewModel.showUpscaleResult(newImageId)
                    }
                },
                onDismiss = { showUpscaleDialog = false },
            )
        }

        if (confirmDelete && image != null) {
            val siblings = state.detail?.liveSiblingCount ?: 1
            AlertDialog(
                onDismissRequest = { confirmDelete = false },
                title = { Text("删除这张本地图片？") },
                text = {
                    Text(
                        if (siblings > 1) {
                            "仅删除当前这一张，同批其余 ${siblings - 1} 张会保留。已保存到系统相册的图片不受影响。"
                        } else {
                            "删除只影响 PocketNAI 的本地副本与记录；已经保存到系统相册的图片不会被删除。"
                        },
                    )
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            confirmDelete = false
                            viewModel.deleteCurrentImage()
                        },
                    ) {
                        Text("删除", color = MaterialTheme.colorScheme.error)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { confirmDelete = false }) {
                        Text(stringResource(R.string.action_cancel))
                    }
                },
            )
        }

        referenceDialogPath?.let { path ->
            ReferenceRoleChooserDialog(
                supportsDirector = supportsDirectorReference,
                supportsVibe = supportsVibeTransfer,
                onSelect = { role ->
                    referenceDialogPath = null
                    onUseAsReference?.invoke(path, role)
                },
                onDismiss = { referenceDialogPath = null },
            )
        }

        if (fullscreen && image != null && generation != null) {
            FullscreenImageViewer(
                imageFile = container.generationRepository.fileOfRelativePath(image.privateFilePath),
                contentDescription = generation.title,
                imageWidth = image.width,
                imageHeight = image.height,
                onDismiss = {
                    fullscreen = false
                    fullscreenInitialScale = 1f
                },
                revealed = revealedImageId == image.id,
                initialScale = fullscreenInitialScale,
                canSwipePrev = pagerState.currentPage > 0,
                canSwipeNext = pagerState.currentPage < displayedIds.lastIndex,
                onSwipePage = if (displayedIds.size > 1) {
                    { delta ->
                        val nextPage = (pagerState.currentPage + delta).coerceIn(0, displayedIds.lastIndex)
                        if (nextPage != pagerState.currentPage) {
                            displayedIds.getOrNull(nextPage)?.let(viewModel::ensureLoaded)
                            scope.launch { pagerState.scrollToPage(nextPage) }
                        }
                    }
                } else null,
            )
        }
    }
    }
}

/**
 * 一页的正文：图片 + 摘要与操作 + 折叠参数 + 提示词。
 *
 * [isCurrentPage] 为假的页（滑动时露出的邻页）不显示错误卡与"已保存"提示 ——
 * 那两条属于当前页的状态，跟着邻页一起画会让用户以为"上一张保存失败了"。
 *
 * **宽屏分两栏**（≥720dp，与 HomeScreen 的"宽屏档"同一个阈值）：左列整幅大图、
 * 右列参数与操作可滚动。窄屏保持单列 —— 平板竖屏/横屏下把图压成半屏宽会让
 * 细节全丢，而参数列固定在 380dp 一行读起来才不费劲。
 */
@Composable
private fun DetailPageContent(
    image: GeneratedImage?,
    generation: Generation?,
    preview: ImageOriginPreview?,
    isCurrentPage: Boolean,
    animateMedia: Boolean,
    errorCode: net.pocketnai.core.ErrorCode?,
    savedToGallery: Boolean,
    savingToGallery: Boolean,
    onOpenFullscreen: () -> Unit,
    onSaveClick: () -> Unit,
    onCopyPrompt: () -> Unit,
    onReuseParams: () -> Unit,
    onInpaint: () -> Unit,
    onOpenUpscaleDialog: () -> Unit,
    onDelete: () -> Unit,
    onDismissError: () -> Unit,
    onAskAssistant: (() -> Unit)? = null,
    onUseAsReference: (() -> Unit)? = null,
    revealed: Boolean = false,
    onImageWheel: (deltaY: Float, isCtrlPressed: Boolean) -> Unit = { _, _ -> },
) {
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        if (maxWidth >= DETAIL_TWO_PANE_MIN_WIDTH) {
            Row(modifier = Modifier.fillMaxSize()) {
                DetailImagePane(
                    image = image,
                    generation = generation,
                    preview = preview,
                    onOpenFullscreen = onOpenFullscreen,
                    onImageWheel = onImageWheel,
                    revealed = revealed,
                    animateMedia = animateMedia,
                    // 宽屏交给 ContentScale.Fit 适配整块左栏，不再按宽高比撑高。
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .padding(16.dp),
                )
                VerticalDivider()
                LazyColumn(
                    modifier = Modifier
                        .width(DETAIL_INFO_PANE_WIDTH)
                        .fillMaxHeight(),
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (image != null && generation != null) detailInfoItems(
                        image = image,
                        generation = generation,
                        isCurrentPage = isCurrentPage,
                        errorCode = errorCode,
                        savedToGallery = savedToGallery,
                        savingToGallery = savingToGallery,
                        onSaveClick = onSaveClick,
                        onCopyPrompt = onCopyPrompt,
                        onReuseParams = onReuseParams,
                        onInpaint = onInpaint,
                        onOpenUpscaleDialog = onOpenUpscaleDialog,
                        onDelete = onDelete,
                        onDismissError = onDismissError,
                        onAskAssistant = onAskAssistant,
                        onUseAsReference = onUseAsReference,
                    )
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item(key = "image") {
                    DetailImagePane(
                        image = image,
                        generation = generation,
                        preview = preview,
                        onOpenFullscreen = onOpenFullscreen,
                        onImageWheel = onImageWheel,
                        revealed = revealed,
                        animateMedia = animateMedia,
                        modifier = Modifier
                            .fillMaxWidth()
                            .aspectRatio(
                                image?.let { if (it.height > 0) it.width.toFloat() / it.height else 1f }
                                    ?: preview?.aspectRatio ?: 1f,
                            ),
                    )
                }
                if (image != null && generation != null) detailInfoItems(
                    image = image,
                    generation = generation,
                    isCurrentPage = isCurrentPage,
                    errorCode = errorCode,
                    savedToGallery = savedToGallery,
                        savingToGallery = savingToGallery,
                    onSaveClick = onSaveClick,
                    onCopyPrompt = onCopyPrompt,
                    onReuseParams = onReuseParams,
                    onInpaint = onInpaint,
                    onOpenUpscaleDialog = onOpenUpscaleDialog,
                    onDelete = onDelete,
                    onDismissError = onDismissError,
                    onAskAssistant = onAskAssistant,
                    onUseAsReference = onUseAsReference,
                )
            }
        }
    }
}

/** 点图进入全屏查看（双指缩放 / 拖动），单击或返回键退出。 */
@Composable
private fun DetailImagePane(
    image: GeneratedImage?,
    generation: Generation?,
    preview: ImageOriginPreview?,
    onOpenFullscreen: () -> Unit,
    modifier: Modifier,
    revealed: Boolean = false,
    animateMedia: Boolean = false,
    onImageWheel: (deltaY: Float, isCtrlPressed: Boolean) -> Unit = { _, _ -> },
) {
    val container = LocalAppContainer.current
    val file = image?.let { container.generationRepository.fileOfRelativePath(it.privateFilePath) }
        ?: preview?.file ?: return
    val imageId = image?.id ?: preview?.imageId ?: return
    val sensitive = generation?.let(net.pocketnai.domain.safety.SfwPolicy::isSensitive) ?: preview?.sensitivePrompt
    val masked = net.pocketnai.ui.safety.LocalSfwDisplay.current.masks(file, sensitive, revealed)
    val aspectRatio = remember(image?.width, image?.height, preview?.aspectRatio) {
        val raw = image?.let { if (it.height > 0) it.width.toFloat() / it.height else 1f }
            ?: preview?.aspectRatio ?: 1f
        raw.coerceIn(0.25f, 4f)
    }
    BoxWithConstraints(
        modifier = modifier
            .onMouseWheel(enabled = image != null, onWheel = onImageWheel)
            .clickable(enabled = image != null, onClick = onOpenFullscreen),
        contentAlignment = Alignment.Center,
    ) {
        // 将共享元素边界精确贴合图片实际渲染宽高比，避免宽屏双栏返回画廊时 ContentScale.Crop 在第 0 帧突然放大。
        val containerAspect = if (maxHeight > 0.dp) maxWidth.value / maxHeight.value else aspectRatio
        val fittedModifier = if (containerAspect > aspectRatio) {
            Modifier.fillMaxHeight().aspectRatio(aspectRatio, matchHeightConstraintsFirst = true)
        } else {
            Modifier.fillMaxWidth().aspectRatio(aspectRatio, matchHeightConstraintsFirst = false)
        }
        Box(
            modifier = fittedModifier.clip(RoundedCornerShape(12.dp)),
            contentAlignment = Alignment.Center,
        ) {
            net.pocketnai.ui.safety.SfwAsyncImage(
                file = file,
                sensitive = sensitive,
                revealed = revealed,
                animate = animateMedia,
                revealTransition = true,
                contentDescription = generation?.title ?: preview?.title,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize().sharedImage(imageId, sensitive),
            )
            AnimatedVisibility(
                visible = masked,
                modifier = Modifier.align(Alignment.Center),
                enter = fadeIn(tween(120)),
                exit = fadeOut(tween(140)) + scaleOut(tween(140), targetScale = 0.92f),
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.9f),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text("SFW · 点击图片查看", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(12.dp))
                }
            }
        }
    }
}

/**
 * 摘要与操作优先，完整参数可展开，长提示词不会把按钮推到页面末尾。
 *
 * 按区块加入懒加载列表，屏幕外的长提示词和角色卡不参与首次展开排版。
 * 单列与双栏复用相同区块，操作始终位于提示词之前。
 */
internal fun LazyListScope.detailInfoItems(
    image: GeneratedImage,
    generation: Generation,
    isCurrentPage: Boolean,
    errorCode: net.pocketnai.core.ErrorCode?,
    savedToGallery: Boolean,
    savingToGallery: Boolean,
    onSaveClick: () -> Unit,
    onCopyPrompt: () -> Unit,
    onReuseParams: () -> Unit,
    onInpaint: () -> Unit,
    onOpenUpscaleDialog: () -> Unit,
    onDelete: () -> Unit,
    onDismissError: () -> Unit,
    onAskAssistant: (() -> Unit)? = null,
    onUseAsReference: (() -> Unit)? = null,
) {
    item(key = "actions") {
        val context = LocalContext.current
        val detailHaptics = net.pocketnai.ui.motion.rememberPocketHaptics()
        val cleanTitle = remember(generation.params.prompt, generation.title) {
            net.pocketnai.domain.prompt.PromptTitle.displayTitle(generation.params.prompt, generation.title)
        }
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                text = cleanTitle,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "${generation.displayModel} · ${image.width} × ${image.height} · " +
                    stringResource(generation.mode.labelRes()),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val seedValue = image.seed?.toString()
            if (generation.openAi == null) {
                var seedCopied by remember(image.id) { mutableStateOf(false) }
                LaunchedEffect(seedCopied) {
                    if (seedCopied) {
                        kotlinx.coroutines.delay(1400)
                        seedCopied = false
                    }
                }
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier
                        .clip(CircleShape)
                        .clickable(enabled = seedValue != null) {
                            seedValue?.let {
                                detailHaptics.tick()
                                copyToClipboard(context, it)
                                seedCopied = true
                            }
                        },
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = if (seedCopied) "已复制 Seed" else "Seed  ${seedValue ?: "未记录"}",
                            style = MaterialTheme.typography.labelMedium.merge(TextStyle(fontFeatureSettings = "tnum")),
                            color = if (seedCopied) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (seedValue != null) {
                            Icon(
                                imageVector = Icons.Outlined.ContentCopy,
                                contentDescription = "复制 Seed",
                                tint = if (seedCopied) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(14.dp),
                            )
                        }
                    }
                }
            }

            if (isCurrentPage && errorCode != null) {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                    ),
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(modifier = Modifier.padding(12.dp)) {
                        Text(
                            text = stringResource(errorCode.messageRes()),
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = onDismissError) {
                            Text(stringResource(R.string.action_confirm))
                        }
                    }
                }
            }

            val tonalColors = ButtonDefaults.filledTonalButtonColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                contentColor = MaterialTheme.colorScheme.onSurface,
            )
            val tonalShape = RoundedCornerShape(16.dp)

            // 操作分级：唯一实心主按钮是"复用参数"，次要高频操作采用无硬边柔和 tonal 按钮。
            Button(
                onClick = {
                    detailHaptics.tick()
                    onReuseParams()
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) {
                Icon(Icons.Outlined.AutoFixHigh, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.action_reuse_params))
            }
            onUseAsReference?.let { useAsRef ->
                FilledTonalButton(
                    onClick = {
                        detailHaptics.tick()
                        useAsRef()
                    },
                    shape = tonalShape,
                    colors = tonalColors,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp),
                ) {
                    Icon(Icons.Outlined.AddPhotoAlternate, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("用作参考图")
                }
            }
            onAskAssistant?.let { ask ->
                FilledTonalButton(
                    onClick = {
                        detailHaptics.tick()
                        ask()
                    },
                    shape = tonalShape,
                    colors = tonalColors,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp),
                ) {
                    Icon(Icons.Outlined.AutoAwesome, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("交给绘伴调整")
                }
            }

            net.pocketnai.ui.common.ActionPair(first = { actionModifier ->
                val saved = isCurrentPage && savedToGallery
                FilledTonalButton(
                    onClick = {
                        detailHaptics.tick()
                        onSaveClick()
                    },
                    enabled = !savingToGallery,
                    shape = tonalShape,
                    colors = tonalColors,
                    modifier = actionModifier.heightIn(min = 46.dp),
                ) {
                    net.pocketnai.ui.common.ActionStatusIcon(savingToGallery, saved, Icons.Outlined.FileDownload)
                    Spacer(Modifier.width(6.dp))
                    Text(when {
                        savingToGallery -> "保存中"
                        saved -> if (image.privateFilePath.endsWith(".svg", true)) "已存到下载" else "已存到相册"
                        image.privateFilePath.endsWith(".svg", true) -> "保存 SVG 文件"
                        else -> "保存到相册"
                    })
                }
            }, second = { actionModifier ->
                var copyRevision by remember(image.id) { mutableStateOf(0) }
                var copied by remember(image.id) { mutableStateOf(false) }
                LaunchedEffect(copyRevision) {
                    if (copyRevision > 0) {
                        copied = true
                        kotlinx.coroutines.delay(1600)
                        copied = false
                    }
                }
                FilledTonalButton(
                    onClick = { onCopyPrompt(); copyRevision++ },
                    shape = tonalShape,
                    colors = tonalColors,
                    modifier = actionModifier.heightIn(min = 46.dp),
                ) {
                    net.pocketnai.ui.common.ActionStatusIcon(false, copied, Icons.Outlined.ContentCopy)
                    Spacer(Modifier.width(6.dp))
                    Text(if (copied) "已复制" else if (generation.openAi != null) "复制图片描述" else "复制正向词")
                }
            })

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!image.privateFilePath.endsWith(".svg", ignoreCase = true)) {
                    FilledTonalButton(
                        onClick = {
                            detailHaptics.tick()
                            onInpaint()
                        },
                        shape = tonalShape,
                        colors = tonalColors,
                        modifier = Modifier.weight(1f).heightIn(min = 46.dp),
                    ) {
                        Icon(Icons.Outlined.Brush, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(if (image.privateFilePath.endsWith(".gif", ignoreCase = true)) "编辑首帧" else if (generation.openAi != null) "继续编辑" else stringResource(R.string.action_inpaint))
                    }
                }

                if (generation.openAi == null) {
                    FilledTonalButton(
                        onClick = {
                            detailHaptics.tick()
                            onOpenUpscaleDialog()
                        },
                        shape = tonalShape,
                        colors = tonalColors,
                        modifier = Modifier.weight(1f).heightIn(min = 46.dp),
                    ) {
                        Icon(Icons.Outlined.ZoomOutMap, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.action_upscale))
                    }
                }
            }

            var parametersExpanded by rememberSaveable(generation.id) { mutableStateOf(false) }
            TextButton(
                onClick = {
                    detailHaptics.tick()
                    parametersExpanded = !parametersExpanded
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("完整生成参数", modifier = Modifier.weight(1f))
                net.pocketnai.ui.common.ExpandingChevron(
                    expanded = parametersExpanded,
                    contentDescription = if (parametersExpanded) "收起参数" else "展开参数",
                )
            }
            net.pocketnai.ui.common.AnimatedDisclosure(parametersExpanded) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val time = DateFormat.getDateTimeInstance().format(Date(generation.createdAt))
                    DetailRow(stringResource(R.string.common_time), time)
                    DetailRow("生成用时", generation.generationDurationMillis?.let { elapsed ->
                        if (elapsed < 60_000) String.format(java.util.Locale.ROOT, "%.1f 秒", elapsed / 1000.0)
                        else "${elapsed / 60_000} 分 ${(elapsed % 60_000) / 1000} 秒"
                    } ?: "未记录")
                    val openAi = generation.openAi
                    if (openAi != null) {
                        DetailRow("服务", "OpenAI Platform")
                        DetailRow("模型", openAi.params.modelLabel)
                        DetailRow("请求尺寸", openAi.params.size)
                        DetailRow("图片尺寸", "${image.width} × ${image.height}")
                        DetailRow("质量", openAi.responseQuality ?: openAi.params.quality)
                        if (openAi.params.supportsComplexity) DetailRow("复杂度", openAi.params.complexityLabel)
                        DetailRow("背景", openAi.responseBackground ?: openAi.params.background)
                        DetailRow("格式", openAi.params.outputFormat.uppercase())
                        DetailRow("张数", "${openAi.params.count} 张（本张序号 ${image.ordinal}）")
                        if (openAi.params.hasCompression) DetailRow("压缩质量", openAi.params.compression.toString())
                        if (openAi.params.isAnimated) {
                            DetailRow("动画帧数", openAi.params.frameCount.toString())
                            DetailRow("每帧时长", "${openAi.params.frameDurationMs} ms")
                        }
                        DetailRow("内容审核", openAi.params.moderation)
                        openAi.usage?.let { usage ->
                            DetailRow("输入文本 token", usage.textInput.toString())
                            DetailRow("输入图片 token", usage.imageInput.toString())
                            DetailRow("输出图片 token", usage.imageOutput.toString())
                        }
                        openAi.estimatedUsd?.let { total ->
                            DetailRow("整次请求用量折算", String.format(java.util.Locale.US, "$%.6f USD", total))
                            openAi.returnedImageCount?.takeIf { it > 1 }?.let { returned ->
                                DetailRow("每张返回图平均", String.format(java.util.Locale.US, "$%.6f USD", total / returned))
                            }
                            DetailRow("费率依据", openAi.pricing?.source ?: "OpenAI · 2026-10-31")
                            DetailRow("费用说明", "按用量折算，实际扣费以账单为准")
                        } ?: DetailRow("费用", if (openAi.params.outputFormat == "svg")
                            "含矢量编写费用，请查看服务商账单" else "接口未返回完整有效用量，请查看服务商账单")
                        openAi.estimate?.let { estimate ->
                            DetailRow("提交前粗估", net.pocketnai.ui.openai.OpenAiCostLabels.summary(estimate))
                            if (estimate.referenceCount > 0) DetailRow("粗估说明", "含参考图预算，非官方按张定价")
                        }
                    } else {
                    DetailRow(stringResource(R.string.common_model), generation.params.model.displayName)
                    if (generation.params.model == net.pocketnai.domain.model.ImageModel.V5_FULL) {
                        DetailRow("Effort", generation.params.effort.label)
                    }
                    DetailRow("生成画布", generation.params.size.label)
                    DetailRow("图片尺寸", "${image.width} × ${image.height}")
                    DetailRow(stringResource(R.string.generate_count), "${generation.params.sampleCount} 张（本张序号 ${image.ordinal}）")
                    DetailRow(stringResource(R.string.generate_steps), generation.params.steps.toString())
                    DetailRow(stringResource(R.string.generate_guidance), generation.params.guidance.toString())
                    DetailRow(stringResource(R.string.generate_cfg_rescale), generation.params.cfgRescale.toString())
                    DetailRow(stringResource(R.string.generate_sampler), generation.params.sampler.displayName)
                    DetailRow(stringResource(R.string.generate_noise_schedule), generation.params.noiseSchedule.displayName)
                    }
                    if (generation.errorCode != null) {
                        DetailRow("错误", generation.errorMessage ?: generation.errorCode.name)
                    }
                    generation.references.forEach { reference -> ReferenceRow(reference = reference) }
                }
            }

        }
    }
    val galleryReferences = generation.references.filter { it.sourceImageId != null }.distinctBy { it.sourceImageId }
    if (galleryReferences.isNotEmpty()) item(key = "reference-origins") {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("来源参考图", style = MaterialTheme.typography.titleSmall)
            galleryReferences.forEach { net.pocketnai.ui.generate.ReferenceOriginLink(it) }
        }
    }
    item(key = "prompt") {
        Card(
            colors = detailPromptCardColors(),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(if (generation.openAi != null) "图片描述" else "基础提示词", style = MaterialTheme.typography.titleSmall)
                SelectionContainer {
                    Text(generation.params.prompt, style = MaterialTheme.typography.bodyMedium)
                }
                if (generation.params.negativePrompt.isNotBlank()) {
                    Text(
                        "Undesired Content",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    SelectionContainer {
                        Text(generation.params.negativePrompt, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        }
    }

    itemsIndexed(generation.params.characters, key = { index, _ -> "character-$index" }) { index, character ->
        Card(
            colors = detailPromptCardColors(),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val position = CharacterPosition.entries.firstOrNull {
                    it.x == character.centerX && it.y == character.centerY
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "独立角色 ${index + 1}",
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = if (!generation.params.useCharacterCoordinates) "AI 自动安排"
                            else position?.label ?: String.format(Locale.ROOT, "(%.2f, %.2f)", character.centerX, character.centerY),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                SelectionContainer {
                    Text(character.prompt.ifBlank { "正向提示词未设置" }, style = MaterialTheme.typography.bodyMedium)
                }
                if (character.negativePrompt.isNotBlank()) {
                    Text(
                        "角色专属排除词",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    SelectionContainer {
                        Text(character.negativePrompt, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        }
    }

    item(key = "delete") {
        TextButton(onClick = onDelete, modifier = Modifier.fillMaxWidth()) {
            Text(
                text = stringResource(R.string.action_delete),
                color = MaterialTheme.colorScheme.error,
            )
        }

        Text(
            text = "删除只影响 PocketNAI 的本地副本与记录；已经保存到系统相册的图片不会被删除。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun detailPromptCardColors() = CardDefaults.cardColors(
    containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.25f)
        .compositeOver(MaterialTheme.colorScheme.surface),
    contentColor = MaterialTheme.colorScheme.onSurface,
)

/** 详情页进入双栏的宽度阈值：与 HomeScreen 的"宽屏档"一致（屏幕约 800dp 起）。 */
private val DETAIL_TWO_PANE_MIN_WIDTH = 720.dp

/** 双栏时右侧参数列的宽度：够一行放"标签 + 值"，又不至于把图挤窄。 */
private val DETAIL_INFO_PANE_WIDTH = 380.dp

/**
 * 一条参考图：缩略图 + 它的逐条参数。
 *
 * 缩略图直接是**提交时用的那张本地文件**，因此用户看到的就是当时真正发出去的图
 * （图生图的起点图在提交时会被裁切，这里显示的是原始素材，两者的裁切关系在生成页已说明）。
 */
@Composable
private fun ReferenceRow(reference: ReferenceImage) {
    val container = LocalAppContainer.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AsyncImage(
            model = container.fileStore.resolve(reference.relativePath),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .size(56.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
        )
        Column(modifier = Modifier.padding(start = 8.dp)) {
            Text(
                text = when (reference.role) {
                    ReferenceRole.IMG2IMG -> stringResource(R.string.detail_reference_img2img)
                    ReferenceRole.VIBE -> stringResource(R.string.detail_reference_vibe)
                    ReferenceRole.DIRECTOR -> stringResource(R.string.detail_reference_director)
                    ReferenceRole.INPAINT_MASK -> stringResource(R.string.detail_reference_inpaint_mask)
                },
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = "${reference.width} × ${reference.height}",
                style = MaterialTheme.typography.bodyMedium,
            )
            reference.strength?.let { strength ->
                Text(
                    text = stringResource(R.string.generate_reference_strength) + "  $strength",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            reference.secondaryStrength?.let { fidelity ->
                Text(
                    text = stringResource(R.string.generate_reference_fidelity) + "  $fidelity",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            reference.directorKind?.let { kind ->
                Text(
                    text = stringResource(
                        when (kind) {
                            DirectorReferenceKind.CHARACTER -> R.string.generate_reference_kind_character
                            DirectorReferenceKind.CHARACTER_MAIN_OUTFIT ->
                                R.string.generate_reference_kind_character_main_outfit
                            DirectorReferenceKind.STYLE -> R.string.generate_reference_kind_style
                            DirectorReferenceKind.OUTFIT -> R.string.generate_reference_kind_outfit
                            DirectorReferenceKind.CHARACTER_AND_STYLE ->
                                R.string.generate_reference_kind_character_style
                            DirectorReferenceKind.CHARACTER_AND_STYLE_ANY_OUTFIT ->
                                R.string.generate_reference_kind_character_style_any_outfit
                        },
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun DetailRow(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        Text(text = value, style = MaterialTheme.typography.bodyMedium)
    }
}

private fun copyToClipboard(context: Context, text: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    clipboard.setPrimaryClip(ClipData.newPlainText("PocketNAI prompt", text))
}
