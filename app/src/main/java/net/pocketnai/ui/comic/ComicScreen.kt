package net.pocketnai.ui.comic

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*
import net.pocketnai.data.comic.ComicStore
import net.pocketnai.domain.comic.*
import net.pocketnai.ui.LocalAppContainer
import net.pocketnai.ui.generate.GenerateViewModel
import net.pocketnai.ui.generate.HistoryImagePickerDialog
import net.pocketnai.ui.motion.GenerationOrb
import net.pocketnai.ui.safety.LocalSfwDisplay

@Composable
internal fun ComicScreen(
    generate: GenerateViewModel, connected: Boolean, store: ComicStore = LocalAppContainer.current.comicStore,
    initialBook: String? = null, back: () -> Unit,
) {
    val books by store.books.collectAsStateWithLifecycle()
    val error by store.error.collectAsStateWithLifecycle()
    var selected by rememberSaveable { mutableStateOf(initialBook) }
    var creating by rememberSaveable { mutableStateOf(false) }
    val book = books?.find { it.id == selected }
    val notices = remember { SnackbarHostState() }
    LaunchedEffect(error) {
        error?.let { notices.showSnackbar(it); store.error.compareAndSet(it, null) }
    }
    BackHandler(book != null) { selected = null }
    Scaffold(snackbarHost = { SnackbarHost(notices) }) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
            if (books == null) {
                if (error == null) CircularProgressIndicator(Modifier.align(Alignment.Center))
                else TextButton(back, Modifier.align(Alignment.Center)) { Text("返回画廊") }
            } else if (book == null) {
                Column(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
                    ComicBar("漫画", back) {
                        FilledTonalButton({ creating = true }) {
                            Icon(Icons.Outlined.Add, null, Modifier.size(18.dp))
                            Text("新建漫画")
                        }
                    }
                    if (books.isNullOrEmpty()) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            OutlinedCard({ creating = true }, Modifier.width(186.dp).aspectRatio(.72f)) {
                                Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.Center) {
                                    Icon(Icons.AutoMirrored.Outlined.MenuBook, null, Modifier.size(52.dp))
                                    Text("创建第一本漫画", Modifier.padding(top = 12.dp))
                                }
                            }
                        }
                    } else LazyVerticalGrid(GridCells.Adaptive(144.dp), contentPadding = PaddingValues(8.dp),
                        horizontalArrangement = Arrangement.spacedBy(14.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        items(books.orEmpty(), key = { it.id }) { item ->
                            Column(Modifier.clip(MaterialTheme.shapes.medium).clickable { selected = item.id }) {
                                ComicPaper(item.pages.first(), Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium))
                                Text(item.title, Modifier.padding(top = 6.dp), maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.titleMedium)
                                Text("${item.pages.size} 页", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            } else key(book.id) {
                Editor(book, generate, connected, store) { selected = null }
            }
        }
    }
    if (creating) BookName("", { creating = false }) { title ->
        val new = ComicBook(title)
        store.save(new)
        selected = new.id
        creating = false
    }
}

@Composable
private fun ComicBar(title: String, back: () -> Unit, actions: @Composable RowScope.() -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(back) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "返回") }
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
        actions()
    }
}

@Composable
internal fun ImportComic(
    paths: List<String>, close: () -> Unit, store: ComicStore = LocalAppContainer.current.comicStore, open: (String) -> Unit,
) {
    val books by store.books.collectAsStateWithLifecycle()
    val notice by store.error.collectAsStateWithLifecycle()
    if (books != null) {
        BookName("", close) { title ->
            val book = ComicBook(title, pages = paths.map { ComicPage(fullArt = it) })
            store.save(book)
            open(book.id)
        }
    } else if (notice != null) {
        AlertDialog(close, text = { Text(notice.orEmpty()) }, confirmButton = { TextButton(close) { Text("关闭") } })
    }
}

@Composable
private fun BookName(initial: String, close: () -> Unit, save: (String) -> Unit) {
    var name by rememberSaveable { mutableStateOf(initial) }
    AlertDialog(close, title = { Text(if (initial.isEmpty()) "新建漫画" else "重命名") },
        text = { OutlinedTextField(name, { name = it }, Modifier.testTag("comic-name"), singleLine = true, label = { Text("作品名") }) },
        confirmButton = { TextButton({ save(name.trim()) }, enabled = name.isNotBlank()) { Text("确定") } },
        dismissButton = { TextButton(close) { Text("取消") } })
}

@Composable
private fun MergeComic(target: ComicBook, store: ComicStore, close: () -> Unit) {
    val books by store.books.collectAsStateWithLifecycle()
    val rendering by store.rendering.collectAsStateWithLifecycle()
    val candidates = books.orEmpty().filter(target::canAppend)
    var choice by rememberSaveable(target.id) { mutableStateOf<String?>(null) }
    val source = candidates.find { it.id == choice }
    AlertDialog(close, title = { Text("合并漫画") }, text = {
        Column {
            Text("追加到《${target.title}》末尾", maxLines = 2, overflow = TextOverflow.Ellipsis)
            LazyColumn(Modifier.padding(vertical = 12.dp).heightIn(max = 300.dp)) {
                items(candidates, key = { it.id }) { item ->
                    val selected = item.id == choice
                    Surface({ choice = item.id }, shape = MaterialTheme.shapes.medium,
                        color = if (selected) MaterialTheme.colorScheme.secondaryContainer else androidx.compose.ui.graphics.Color.Transparent,
                        enabled = item.pages.none { it.id == rendering }) {
                        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            ComicPaper(item.pages.first(), Modifier.width(42.dp).clip(MaterialTheme.shapes.small))
                            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                                Text(item.title, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Text("${item.pages.size} 页", style = MaterialTheme.typography.bodySmall)
                            }
                            RadioButton(selected, onClick = null)
                        }
                    }
                }
            }
            val range = source?.let { "第 ${target.pages.size + 1}–${target.pages.size + it.pages.size} 页 · " }.orEmpty()
            Text(range + "保留来源作品", style = MaterialTheme.typography.bodySmall)
        }
    }, confirmButton = {
        TextButton({
            if (source != null && !store.mergeBooks(target, source)) store.error.value = "作品已变更，请重新选择"
            close()
        }, enabled = source != null && source.pages.none { it.id == rendering } && target.pages.none { it.id == rendering }) {
            Text(if (source == null) "追加" else "追加 ${source.pages.size} 页")
        }
    }, dismissButton = { TextButton(close) { Text("取消") } })
}

private enum class Tool { Script, Cast, Render, Rename, Merge, DeletePage, DeleteBook }

@Composable
private fun Editor(book: ComicBook, generate: GenerateViewModel, connected: Boolean, store: ComicStore, back: () -> Unit) {
    val index = book.pages.indexOfFirst { it.id == book.lastPage }.coerceAtLeast(0)
    val page = book.pages[index]
    val rendering by store.rendering.collectAsStateWithLifecycle()
    val locked = rendering == page.id
    var reading by rememberSaveable { mutableStateOf(false) }
    var options by remember { mutableStateOf(false) }
    var tool by remember { mutableStateOf<Tool?>(null) }
    var lettering by remember { mutableStateOf<Letter?>(null) }
    var picking by remember { mutableStateOf<Int?>(null) }
    val close = { tool = null }
    fun change(value: ComicPage) = store.save(book.edit(value))
    fun select(value: ComicPage) = store.save(book.copy(lastPage = value.id))
    fun add(value: ComicPage) {
        val pages = book.pages.toMutableList().apply { add(index + 1, value) }
        store.save(book.copy(pages = pages, lastPage = value.id))
    }

    if (reading) {
        val pager = rememberPagerState(initialPage = index) { book.pages.size }
        fun finish() { select(book.pages[pager.currentPage]); reading = false }
        BackHandler { finish() }
        Column(Modifier.fillMaxSize()) {
            ComicBar(book.title, ::finish) { Text("${pager.currentPage + 1} / ${book.pages.size}", Modifier.padding(end = 16.dp)) }
            HorizontalPager(pager, modifier = Modifier.weight(1f), key = { book.pages[it].id }) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { ComicPaper(book.pages[it]) }
            }
        }
        return
    }
    val strip = rememberLazyListState()
    LaunchedEffect(index) { if (strip.layoutInfo.visibleItemsInfo.none { it.index == index }) strip.animateScrollToItem(index) }
    Column(Modifier.fillMaxSize()) {
        ComicBar(book.title, back) {
            IconButton({ reading = true }) { Icon(Icons.AutoMirrored.Outlined.MenuBook, "阅读") }
            ExportMenu(book, page, store)
            Box {
                IconButton({ options = true }) { Icon(Icons.Outlined.MoreVert, "作品菜单") }
                DropdownMenu(options, { options = false }) {
                    fun choose(action: Tool) { options = false; tool = action }
                    DropdownMenuItem({ Text("重命名") }, { choose(Tool.Rename) })
                    DropdownMenuItem({ Text("合并漫画") }, { choose(Tool.Merge) },
                        enabled = book.pages.none { it.id == rendering } && store.books.value.orEmpty().any(book::canAppend))
                    book.arrangement?.let { edit ->
                        if (edit.after == book.pages.map { it.id }) DropdownMenuItem({ Text("撤销上次${edit.action}") }, {
                            options = false
                            if (!store.undoArrangement(book)) store.error.value = "页面或来源作品已变更，无法安全撤销"
                        }, enabled = book.pages.none { it.id == rendering })
                    }
                    DropdownMenuItem({ Text("复制本页") }, {
                        options = false
                        add(page.copy(id = java.util.UUID.randomUUID().toString()))
                    })
                    DropdownMenuItem({ Text("前移一页") }, {
                        options = false; store.save(book.move(page, -1).copy(lastPage = page.id))
                    }, enabled = index > 0)
                    DropdownMenuItem({ Text("后移一页") }, {
                        options = false; store.save(book.move(page, 1).copy(lastPage = page.id))
                    }, enabled = index < book.pages.lastIndex)
                    if (page.fullArt != null) {
                        DropdownMenuItem({ Text("返回分格排版") }, {
                            options = false; change(page.copy(fullArt = null, bakedLetters = false))
                        }, enabled = !locked)
                    }
                    DropdownMenuItem({ Text("删除本页") }, { choose(Tool.DeletePage) },
                        enabled = book.pages.size > 1 && !locked)
                    DropdownMenuItem({ Text("删除作品") }, { choose(Tool.DeleteBook) },
                        enabled = book.pages.none { it.id == rendering })
                }
            }
        }
        Box(Modifier.fillMaxWidth().weight(1f).background(MaterialTheme.colorScheme.surfaceContainer)
            .padding(12.dp), contentAlignment = Alignment.Center) {
            AnimatedContent(page.id, label = "comic-page") { id ->
                val current = book.pages.find { it.id == id } ?: page
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    ComicPaper(current, Modifier.testTag("comic-paper"),
                        pick = if (locked) null else { i -> picking = i },
                        edit = if (locked) null else { value -> lettering = value },
                        move = { change(page.withLetter(it)) })
                }
            }
            if (locked) Surface(shape = MaterialTheme.shapes.extraLarge, tonalElevation = 6.dp) {
                GenerationOrb(Modifier.padding(18.dp).size(46.dp))
            }
        }
        Row(Modifier.padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("第 ${index + 1} / ${book.pages.size} 页", style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
            Text(if (page.fullArt == null) page.layout.title else if (page.bakedLetters) "V5 出字" else "整页底图",
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            LazyRow(Modifier.weight(1f), state = strip, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                itemsIndexed(book.pages, key = { _, item -> item.id }) { n, item ->
                    val shape = RoundedCornerShape(8.dp)
                    Box(Modifier.animateItem().width(48.dp).clip(shape).clickable { select(item) }
                        .border(if (n == index) 2.dp else 1.dp,
                            if (n == index) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant, shape)
                        .padding(4.dp)) {
                        ComicPaper(item, Modifier.fillMaxWidth())
                        Surface(Modifier.align(Alignment.BottomStart), color = MaterialTheme.colorScheme.inverseSurface,
                            shape = RoundedCornerShape(4.dp)) {
                            Text("${n + 1}", Modifier.padding(horizontal = 4.dp), style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }
            IconButton({ add(ComicPage(layout = page.layout, rightToLeft = page.rightToLeft, cast = page.cast)) }) {
                Icon(Icons.Outlined.Add, "添加页")
            }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            ToolButton(Icons.Outlined.Dashboard, "分镜", !locked) { tool = Tool.Script }
            ToolButton(Icons.Outlined.People, "角色", !locked) { tool = Tool.Cast }
            ToolButton(Icons.Outlined.ChatBubbleOutline, "排字", !locked && !page.bakedLetters) {
                lettering = Letter("", y = (.17f + page.letters.size * .16f) % .9f)
            }
            ToolButton(Icons.Outlined.PhotoLibrary, "画面", !locked) { picking = -1 }
            Button({ tool = Tool.Render }, enabled = !locked && page.hasScene && rendering == null,
                contentPadding = PaddingValues(horizontal = 16.dp)) { Text("生成") }
        }
    }
    when (tool) {
        Tool.Merge -> MergeComic(book, store, close)
        Tool.Script -> ScriptSheet(book, page, close, store::save)
        Tool.Cast -> CastSheet(page, close, ::change)
        Tool.Render -> RenderSheet(book, page, generate, connected, close)
        Tool.Rename -> BookName(book.title, close) { store.save(book.copy(title = it)); close() }
        Tool.DeleteBook, Tool.DeletePage -> {
            val whole = tool == Tool.DeleteBook
            AlertDialog(close, title = { Text(if (whole) "删除《${book.title}》？" else "删除第 ${index + 1} 页？") },
                confirmButton = { TextButton({
                    if (whole) { back(); store.delete(book.id) } else {
                        val rest = book.pages - page
                        store.save(book.copy(pages = rest, lastPage = rest[index.coerceAtMost(rest.lastIndex)].id))
                    }
                    close()
                }) { Text("删除", color = MaterialTheme.colorScheme.error) } },
                dismissButton = { TextButton(close) { Text("取消") } })
        }
        null -> Unit
    }
    lettering?.let { selected ->
        val existing = page.letters.any { it.id == selected.id }
        LetterDialog(selected, existing, { lettering = null }) {
            change(when {
                it == null -> page.copy(letters = page.letters - selected)
                existing -> page.withLetter(it)
                else -> page.copy(letters = page.letters + it)
            })
            lettering = null
        }
    }
    picking?.let { i ->
        HistoryImagePickerDialog(onPick = { path ->
            change(if (i < 0 || page.fullArt != null) page.copy(fullArt = path, bakedLetters = false)
                else page.copy(pictures = page.pictures.toMutableList().apply { set(i, path) }))
            picking = null
        }, onDismiss = { picking = null })
    }
}

@Composable
private fun RowScope.ToolButton(icon: ImageVector, label: String, enabled: Boolean, click: () -> Unit) {
    TextButton(click, Modifier.weight(1f), enabled = enabled, contentPadding = PaddingValues(2.dp)) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(icon, null, Modifier.size(22.dp))
            Text(label, style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
private fun ExportMenu(book: ComicBook, page: ComicPage, store: ComicStore) {
    val files = LocalAppContainer.current.fileStore
    val sfw = LocalSfwDisplay.current
    val resolver = LocalContext.current.contentResolver
    val scope = rememberCoroutineScope()
    var open by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    fun valid(item: ComicPage) = item.paths.all { it.isNotBlank() && !sfw.masks(files.resolve(it)) }
    fun write(uri: android.net.Uri?, pdf: Boolean) {
        if (uri == null) return
        val pages = if (pdf) book.pages else listOf(page)
        if (!pages.all(::valid)) return
        saving = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    requireNotNull(resolver.openOutputStream(uri)).use { exportComic(pages, pdf, files::resolve, it) }
                }
                store.error.value = "已导出"
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { store.error.value = "导出失败，请检查画面文件和存储空间" }
            finally { saving = false }
        }
    }
    val png = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("image/png")) { write(it, false) }
    val pdf = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")) { write(it, true) }
    Box {
        IconButton({ open = true }, enabled = !saving) { Icon(Icons.Outlined.FileDownload, "导出") }
        DropdownMenu(open, { open = false }) {
            DropdownMenuItem({ Text("本页 PNG") }, {
                open = false; png.launch("${book.title}-${book.pages.indexOf(page) + 1}.png")
            }, enabled = valid(page))
            DropdownMenuItem({ Text("整本 PDF") }, {
                open = false; pdf.launch("${book.title}.pdf")
            }, enabled = book.pages.all(::valid))
        }
    }
}
