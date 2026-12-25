package net.pocketnai.ui.comic

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.isActive
import net.pocketnai.data.comic.ComicStore
import net.pocketnai.domain.comic.*
import net.pocketnai.ui.motion.rememberPocketHaptics

@Composable
internal fun TransferPage(book: ComicBook, index: Int, store: ComicStore, close: () -> Unit) {
    val source = remember { book }
    val from = remember { index }
    val page = source.pages[from]
    val books by store.books.collectAsStateWithLifecycle()
    val candidates = books.orEmpty().filter { it.canInsert(source, listOf(page)) }
    var choice by remember { mutableStateOf<String?>(null) }
    val target = candidates.find { it.id == choice }
    fun send(move: Boolean) {
        if (target == null || !store.transfer(source, from, target, move)) store.error.value = "作品已变更，请重新选择"
        else store.error.value = if (move) "已移至《${target.title}》" else "已复制到《${target.title}》"
        close()
    }
    AlertDialog(close, title = { Text("第 ${from + 1} 页 · 选择目标漫画") }, text = {
        LazyColumn(Modifier.heightIn(max = 340.dp)) {
            items(candidates, key = { it.id }) { item ->
                Row(Modifier.fillMaxWidth().clickable { choice = item.id }.padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    ComicPaper(item.pages.first(), Modifier.width(40.dp))
                    Text(item.title, Modifier.weight(1f).padding(horizontal = 10.dp))
                    RadioButton(choice == item.id, { choice = item.id })
                }
            }
        }
    }, confirmButton = {
        TextButton({ send(false) }, enabled = target != null) { Text("复制整页") }
        TextButton({ send(true) }, enabled = target != null && source.pages.size > 1) { Text("移动整页") }
    }, dismissButton = { TextButton(close) { Text("取消") } })
}

@Composable
internal fun PageStrip(
    book: ComicBook,
    index: Int,
    store: ComicStore,
    modifier: Modifier,
    select: (ComicPage) -> Unit,
    strip: LazyListState = rememberLazyListState(),
) {
    val haptics = rememberPocketHaptics()
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    var from by remember(book) { mutableIntStateOf(-1) }
    var to by remember(book) { mutableIntStateOf(-1) }
    var x by remember { mutableFloatStateOf(0f) }
    var grab by remember { mutableFloatStateOf(0f) }
    val held = book.pages.getOrNull(from)
    val preview = remember(book, from, to) {
        if (from < 0 || from == to) book.pages else book.pages.toMutableList().apply { add(to, removeAt(from)) }
    }
    fun updateTarget() {
        val visible = strip.layoutInfo.visibleItemsInfo
        val next = visible.minByOrNull { kotlin.math.abs(it.offset + it.size / 2f - (x - grab)) }?.index ?: return
        if (next != to && next in book.pages.indices) { to = next; haptics.tick() }
    }
    LaunchedEffect(index, book.id) {
        if (strip.layoutInfo.visibleItemsInfo.none { it.index == index }) strip.animateScrollToItem(index)
    }
    LaunchedEffect(held?.id) {
        if (held == null) return@LaunchedEffect
        while (isActive) {
            withFrameNanos { }
            val bounds = strip.layoutInfo
            val edge = (bounds.visibleItemsInfo.firstOrNull()?.size ?: continue) * .75f
            val distance = (x - edge).coerceAtMost(0f) + (x - bounds.viewportEndOffset + edge).coerceAtLeast(0f)
            if (distance != 0f && strip.scrollBy(distance.coerceIn(-edge, edge) * .22f) != 0f) updateTarget()
        }
    }
    // Keep gesture ownership on the row, even when the original thumbnail scrolls offscreen.
    LazyRow(modifier.testTag("comic-strip").pointerInput(book, rtl) {
        fun logical(position: Float) = if (rtl) size.width - position else position
        detectDragGesturesAfterLongPress(
            onDragStart = { point ->
                x = logical(point.x)
                val item = strip.layoutInfo.visibleItemsInfo.firstOrNull { x >= it.offset && x < it.offset + it.size }
                if (item != null && book.pages.size > 1) {
                    grab = x - item.offset - item.size / 2f
                    from = item.index
                    to = from
                    haptics.tick()
                }
            },
            onDragCancel = { from = -1; to = -1 },
            onDragEnd = {
                if (from >= 0 && from != to && !store.reorder(book, from, to)) store.error.value = "作品已变更，请重试"
                from = -1
                to = -1
            },
        ) { change, _ ->
            if (from >= 0) {
                change.consume()
                x = logical(change.position.x)
                updateTarget()
            }
        }
    }, state = strip, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        itemsIndexed(preview, key = { _, item -> item.id }) { n, item ->
            val shape = RoundedCornerShape(8.dp)
            val dragging = held?.id == item.id
            val selected = dragging || item.id == book.pages[index].id
            val animation = if (dragging) Modifier.zIndex(1f).graphicsLayer {
                val slot = strip.layoutInfo.visibleItemsInfo.firstOrNull { it.key == item.id }
                if (slot != null) translationX = (x - grab - slot.offset - slot.size / 2f) * (if (rtl) -1 else 1)
                scaleX = 1.07f
                scaleY = scaleX
            } else Modifier.animateItem()
            Box(animation.width(48.dp).clip(shape).testTag("comic-thumb-${item.id}").clickable { select(item) }
                .border(if (selected) 2.dp else 1.dp,
                    if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant, shape)
                .padding(4.dp)) {
                ComicPaper(item, Modifier.fillMaxWidth())
                Surface(Modifier.align(Alignment.BottomStart), color = MaterialTheme.colorScheme.inverseSurface,
                    shape = RoundedCornerShape(4.dp)) {
                    Text("${n + 1}", Modifier.padding(horizontal = 4.dp), style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}
