package net.pocketnai.ui.comic

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.SwapHoriz
import androidx.compose.material.icons.outlined.ViewDay
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import net.pocketnai.domain.comic.ComicBook
import net.pocketnai.domain.comic.ComicPage
import net.pocketnai.domain.comic.ReadingDirection

private enum class ReaderMode { Pager, Strip }

@Composable
internal fun ComicReader(
    book: ComicBook,
    initialIndex: Int,
    onClose: (ComicPage) -> Unit,
) {
    val safeStart = initialIndex.coerceIn(0, book.pages.lastIndex)
    val isRtl = book.readingDirection == ReadingDirection.RTL
    var mode by rememberSaveable(book.id) { mutableStateOf(ReaderMode.Pager) }
    var chromeVisible by rememberSaveable(book.id) { mutableStateOf(true) }
    var activePage by rememberSaveable(book.id) { mutableIntStateOf(safeStart) }
    var pageZoomed by remember { mutableStateOf(false) }

    val pager = rememberPagerState(initialPage = safeStart) { book.pages.size }
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = safeStart)

    LaunchedEffect(pager.currentPage, mode) {
        if (mode == ReaderMode.Pager) {
            activePage = pager.currentPage.coerceIn(0, book.pages.lastIndex)
            pageZoomed = false
        }
    }
    LaunchedEffect(listState.firstVisibleItemIndex, mode) {
        if (mode == ReaderMode.Strip) {
            activePage = listState.firstVisibleItemIndex.coerceIn(0, book.pages.lastIndex)
        }
    }
    LaunchedEffect(mode) {
        if (mode == ReaderMode.Pager) pager.scrollToPage(activePage.coerceIn(0, book.pages.lastIndex))
        else listState.scrollToItem(activePage.coerceIn(0, book.pages.lastIndex))
        pageZoomed = false
    }

    fun finish() {
        onClose(book.pages[activePage.coerceIn(0, book.pages.lastIndex)])
    }
    BackHandler { finish() }

    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainerLowest)) {
        if (mode == ReaderMode.Pager) {
            HorizontalPager(
                state = pager,
                reverseLayout = isRtl,
                userScrollEnabled = !pageZoomed,
                modifier = Modifier.fillMaxSize().testTag("comic-reader-pager"),
                key = { book.pages[it].id },
            ) { pageIndex ->
                ZoomableComicPage(
                    page = book.pages[pageIndex],
                    onZoomChanged = { zoomed ->
                        if (pageIndex == pager.currentPage) pageZoomed = zoomed
                    },
                    onSingleTap = { chromeVisible = !chromeVisible },
                )
            }
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("comic-reader-strip")
                    .pointerInput(Unit) {
                        detectTapGestures(onTap = { chromeVisible = !chromeVisible })
                    },
                contentPadding = PaddingValues(vertical = 56.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                itemsIndexed(book.pages, key = { _, item -> item.id }) { _, page ->
                    ComicPaper(page, Modifier.fillMaxWidth())
                }
            }
        }

        AnimatedVisibility(
            visible = chromeVisible,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.TopCenter),
        ) {
            Surface(
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
                tonalElevation = 3.dp,
            ) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .padding(horizontal = 4.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = ::finish) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, "返回")
                    }
                    Column(Modifier.weight(1f)) {
                        Text(
                            book.title,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            if (mode == ReaderMode.Strip) "条漫连看"
                            else if (isRtl) "从右向左翻页" else "从左向右翻页",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    IconButton(onClick = {
                        mode = if (mode == ReaderMode.Pager) ReaderMode.Strip else ReaderMode.Pager
                    }) {
                        Icon(
                            if (mode == ReaderMode.Pager) Icons.Outlined.ViewDay else Icons.Outlined.SwapHoriz,
                            if (mode == ReaderMode.Pager) "切换条漫滚动" else "切换翻页阅读",
                        )
                    }
                    Text(
                        "${activePage + 1} / ${book.pages.size}",
                        style = MaterialTheme.typography.labelLarge,
                        modifier = Modifier.padding(end = 14.dp),
                    )
                }
            }
        }

        AnimatedVisibility(
            visible = !chromeVisible,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .navigationBarsPadding()
                .padding(14.dp),
        ) {
            Surface(
                color = Color.Black.copy(alpha = 0.56f),
                shape = RoundedCornerShape(50),
            ) {
                Text(
                    "${activePage + 1} / ${book.pages.size}",
                    color = Color.White,
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                )
            }
        }
    }
}

@Composable
private fun ZoomableComicPage(
    page: ComicPage,
    onZoomChanged: (Boolean) -> Unit,
    onSingleTap: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val scale = remember(page.id) { Animatable(1f) }
    var offset by remember(page.id) { mutableStateOf(Offset.Zero) }
    var containerSize by remember { mutableStateOf(IntSize.Zero) }

    fun clampOffset(target: Offset, currentScale: Float): Offset {
        if (currentScale <= 1.01f || containerSize == IntSize.Zero) return Offset.Zero
        val maxX = (containerSize.width * (currentScale - 1f)) / 2f
        val maxY = (containerSize.height * (currentScale - 1f)) / 2f
        return Offset(target.x.coerceIn(-maxX, maxX), target.y.coerceIn(-maxY, maxY))
    }

    LaunchedEffect(scale.value) {
        onZoomChanged(scale.value > 1.02f)
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .clipToBounds()
            .onSizeChanged { containerSize = it }
            .pointerInput(page.id) {
                detectTapGestures(
                    onTap = {
                        if (scale.value <= 1.02f) onSingleTap()
                    },
                    onDoubleTap = { tap ->
                        scope.launch {
                            if (scale.value > 1.05f) {
                                offset = Offset.Zero
                                scale.animateTo(1f, spring(stiffness = Spring.StiffnessMediumLow))
                                onZoomChanged(false)
                            } else {
                                val target = 2.4f
                                val center = Offset(containerSize.width / 2f, containerSize.height / 2f)
                                val delta = (center - tap) * (target - 1f)
                                offset = clampOffset(delta, target)
                                scale.animateTo(target, spring(stiffness = Spring.StiffnessMediumLow))
                                onZoomChanged(true)
                            }
                        }
                    },
                )
            }
            .pointerInput(page.id) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    do {
                        val event = awaitPointerEvent()
                        val pressed = event.changes.count { it.pressed }
                        val zoomChange = event.calculateZoom()
                        val panChange = event.calculatePan()
                        if (pressed >= 2 || scale.value > 1.02f) {
                            val nextScale = (scale.value * zoomChange).coerceIn(1f, 4f)
                            val nextOffset = clampOffset(offset + panChange, nextScale)
                            if (nextScale != scale.value) {
                                scope.launch { scale.snapTo(nextScale) }
                            }
                            offset = if (nextScale <= 1.01f) Offset.Zero else nextOffset
                            onZoomChanged(nextScale > 1.02f)
                            if (pressed >= 2 || scale.value > 1.02f) {
                                event.changes.forEach { if (it.positionChanged()) it.consume() }
                            }
                        }
                    } while (event.changes.any { it.pressed })
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        ComicPaper(
            page = page,
            modifier = Modifier
                .fillMaxWidth()
                .graphicsLayer {
                    scaleX = scale.value
                    scaleY = scale.value
                    translationX = offset.x
                    translationY = offset.y
                },
        )
    }
}
